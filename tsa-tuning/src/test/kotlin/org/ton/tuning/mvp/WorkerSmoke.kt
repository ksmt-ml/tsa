package org.ton.tuning.mvp

import io.ksmt.ml.tuner.Cvc5TuningDecision
import io.ksmt.ml.tuner.configuration.Cvc5ConfigurationPatch
import io.ksmt.ml.tuner.configuration.Cvc5PatchValidation
import io.ksmt.ml.tuner.configuration.JsonCvc5ParameterSpace
import io.ksmt.ml.tuner.search.Cvc5CancellationToken
import io.ksmt.ml.tuner.search.Cvc5SearchAlgorithmConfig
import io.ksmt.ml.tuner.search.Cvc5SearchBudget
import io.ksmt.ml.tuner.search.Cvc5SearchEvaluationPolicy
import io.ksmt.ml.tuner.search.Cvc5SearchInstance
import io.ksmt.ml.tuner.search.Cvc5SearchRequest
import io.ksmt.ml.tuner.search.Cvc5TrialCorrectness
import io.ksmt.ml.tuner.search.Cvc5TrialEvaluator
import io.ksmt.ml.tuner.search.Cvc5TrialObservation
import io.ksmt.ml.tuner.search.Cvc5TrialRequest
import io.ksmt.ml.tuner.search.Cvc5TrialStatus
import io.ksmt.ml.tuner.search.ExternalCvc5ConfigurationSearch
import io.ksmt.profiling.KSolverConfigurationValue
import io.ksmt.profiling.KSolverDescriptor
import io.ksmt.profiling.KSolverProfile
import kotlinx.serialization.json.Json
import org.ton.tuning.TsaLaunchCancellation
import org.ton.tuning.TsaSolverProfileLaunchRequest
import org.ton.tuning.TsaSolverProfileLaunchStatus
import org.ton.tuning.TsaSolverProfileSink
import org.ton.tuning.TsaWorkloadReference
import org.ton.tuning.impl.FileSystemTsaAnalysisWorkloadCatalog
import org.ton.tuning.impl.TsaCvc5ProfileReplayWorkloadResolver
import org.ton.tuning.impl.TsaSolverProfileLauncherImpl
import org.usvm.machine.TsaCvc5ConfigurationDocument
import org.usvm.machine.TvmCvc5SolverFactory
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal fun runWorkerSmoke(
    config: MvpConfig,
    reference: TsaWorkloadReference,
    workerPython: String,
    parameterSpacePath: Path,
) {
    val space = JsonCvc5ParameterSpace.load(parameterSpacePath)
    val workload = TsaCvc5ProfileReplayWorkloadResolver(config.workDir, space.parameterSpaceId).resolve(reference)
    val profiles = workload.instances.filter { it.attributes["backendRole"] == space.backendRole }
    check(profiles.isNotEmpty()) { "No replayable profiles for ${space.backendRole}" }
    val defaults =
        space.validate(
            Cvc5ConfigurationPatch(space.parameterSpaceId, emptyMap()),
        ) as Cvc5PatchValidation.Accepted
    val timeout = config.trialTimeoutSeconds.seconds
    val baselineRequest =
        Cvc5TrialRequest(
            "smoke",
            "baseline",
            0,
            workload.solverVersion,
            defaults.configuration,
            reference.workloadId,
            config.seed,
            0,
            timeout,
        )

    fun measure(
        request: Cvc5TrialRequest,
        cancellation: Cvc5CancellationToken,
        baseline: Double,
    ): Cvc5TrialObservation {
        val time = TimeSource.Monotonic.markNow()
        var total = 0.0
        for (profile in profiles) {
            val observation =
                workload.evaluate(
                    request.copy(instanceId = profile.id, timeout = request.timeout - time.elapsedNow()),
                    cancellation,
                )
            if (observation.status != Cvc5TrialStatus.SUCCESS) return observation.copy(duration = time.elapsedNow())
            total += requireNotNull(observation.cost)
        }
        return Cvc5TrialObservation(
            request.requestId,
            Cvc5TrialStatus.SUCCESS,
            total / baseline,
            time.elapsedNow(),
            false,
            Cvc5TrialCorrectness.CORRECT,
        )
    }
    val baseline = measure(baselineRequest, Cvc5CancellationToken.NONE, 1.0)
    check(baseline.status == Cvc5TrialStatus.SUCCESS && requireNotNull(baseline.cost) > 0.0) {
        "Baseline failed: $baseline"
    }
    val evaluator =
        Cvc5TrialEvaluator {
            request,
            cancellation,
            ->
            measure(request, cancellation, requireNotNull(baseline.cost))
        }
    val host = ExternalCvc5ConfigurationSearch(listOf(workerPython, "-m", "ksmt_ml.worker"), config.workDir)
    val algorithms =
        listOf(
            Cvc5SearchAlgorithmConfig.RandomSearch(0.10),
            Cvc5SearchAlgorithmConfig.EvolutionarySearch(4, 0.25, 0.10, 0.15),
            Cvc5SearchAlgorithmConfig.Smac(3),
        )
    for (algorithm in algorithms) {
        val request =
            Cvc5SearchRequest(
                algorithm.algorithmId,
                workload.solverVersion,
                space,
                listOf(Cvc5SearchInstance(reference.workloadId)),
                Cvc5SearchEvaluationPolicy(1, timeoutCost = 10.0, failureCost = 100.0),
                algorithm,
                Cvc5SearchBudget(75.seconds, timeout, config.candidates),
                config.seed,
            )
        val result = host.start(request, evaluator).use { it.runToCompletion() }
        val decision = result.decision
        check(decision is Cvc5TuningDecision.UseConfiguration) { "Worker search failed: $result" }
        check(result.completedTrialCount == config.candidates) { "Unexpected trial count: $result" }
        val document =
            TsaCvc5ConfigurationDocument(
                parameterSpaceId = space.parameterSpaceId,
                backendRole = space.backendRole,
                options = decision.configuration.options,
            )
        val freshReference = reference.copy(revision = algorithm.algorithmId)
        writeDescriptor(config, freshReference)
        val documentPath = config.workDir.resolve("${algorithm.algorithmId}-configuration.json")
        documentPath.writeText(Json.encodeToString(TsaCvc5ConfigurationDocument.serializer(), document) + "\n")
        println(
            "external-worker ${algorithm.algorithmId}: trials=${result.completedTrialCount}, verifying=${document.options}",
        )
        verifyInFreshJvm(config, freshReference, parameterSpacePath, documentPath)
        println("external-worker ${algorithm.algorithmId}: fresh analysis verified")
    }
}

private fun verifyInFreshJvm(
    config: MvpConfig,
    reference: TsaWorkloadReference,
    parameterSpacePath: Path,
    documentPath: Path,
) {
    val java = Path.of(System.getProperty("java.home"), "bin", "java")
    val process =
        ProcessBuilder(
            java.toString(),
            "-cp",
            System.getProperty("java.class.path"),
            WorkerSmokeFreshAnalysis::class.java.name,
            config.workDir.toString(),
            reference.workloadId,
            reference.revision,
            parameterSpacePath.toString(),
            documentPath.toString(),
        ).inheritIO().start()
    try {
        check(process.waitFor(config.methodTimeoutSeconds * 2 + 15, TimeUnit.SECONDS)) { "Fresh TSA process timed out" }
        check(process.exitValue() == 0) { "Fresh TSA process exited with ${process.exitValue()} for $documentPath" }
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

internal object WorkerSmokeFreshAnalysis {
    @JvmStatic
    fun main(args: Array<String>) {
        val workDir = Path.of(args[0])
        val reference = TsaWorkloadReference(args[1], args[2])
        val space = JsonCvc5ParameterSpace.load(Path.of(args[3]))
        val document = TsaCvc5ConfigurationDocument.load(Path.of(args[4]))
        val applied = document.validate(space)
        val captured = mutableListOf<KSolverProfile>()
        val fresh =
            TsaSolverProfileLauncherImpl(FileSystemTsaAnalysisWorkloadCatalog(workDir), workDir, applied)
                .launch(
                    TsaSolverProfileLaunchRequest(reference.revision, reference, KSolverDescriptor("cvc5")),
                    TsaSolverProfileSink { captured += it },
                    TsaLaunchCancellation.NONE,
                )
        check(fresh.status == TsaSolverProfileLaunchStatus.COMPLETED && fresh.failedProfiles == 0L) {
            "Fresh analysis failed: $fresh"
        }
        val tuned = captured.filter { it.solver.attributes["backend-role"] == space.backendRole }
        val provenance = TvmCvc5SolverFactory.CVC5_PARAMETER_SPACE_ATTRIBUTE
        check(
            tuned.isNotEmpty() &&
                tuned.all { profile ->
                    profile.attributes[provenance] == space.parameterSpaceId &&
                        document.options.all { (key, value) ->
                            profile.initialConfiguration.overrides[key] == KSolverConfigurationValue.StringValue(value)
                        }
                },
        ) { "Fresh solver did not record the accepted configuration" }
        check(
            captured
                .filter {
                    it !in tuned
                }.none { provenance in it.attributes },
        ) { "Configuration leaked into another role" }
        println("fresh-analysis ${reference.revision}: applied=${document.options}, profiles=${tuned.size}")
    }
}
