package com.ankiminer.android.mining

import com.ankiminer.android.R
import com.ankiminer.android.anki.protocol.AnkiErrorCode
import com.ankiminer.android.anki.protocol.ReleaseState
import com.ankiminer.android.anki.provider.AnkiCancellation
import com.ankiminer.android.anki.provider.AnkiReadFailure
import com.ankiminer.android.data.RuntimeWorkCoordinator
import com.ankiminer.android.diagnostics.log.AppLog
import com.ankiminer.android.diagnostics.log.LogLevel
import com.ankiminer.android.diagnostics.log.NoOpSink
import com.ankiminer.android.diagnostics.log.RecordingLogSink
import com.ankiminer.android.engine.BridgeJsonCodec
import com.ankiminer.android.engine.BridgeJsonValue
import com.ankiminer.android.engine.BridgeMessage
import com.ankiminer.android.engine.ContentDirection
import com.ankiminer.android.engine.EngineCallbacks
import com.ankiminer.android.engine.MiningConfigSnapshot
import com.ankiminer.android.engine.PyBridge
import com.ankiminer.android.engine.TokenizerIdentity
import com.ankiminer.android.engine.VideoMiningWireRequest
import com.ankiminer.android.media.FileCopyCancelledException
import com.ankiminer.android.media.SafCopyProgress
import com.ankiminer.android.media.SafCopyProgressListener
import com.ankiminer.android.media.SafCopyRole
import com.ankiminer.android.localization.testStringResourceResolver
import com.ankiminer.android.service.ForegroundSessionRegistry
import com.ankiminer.android.service.MiningForegroundCancellationReason
import com.ankiminer.android.service.MiningForegroundLease
import com.ankiminer.android.service.MiningForegroundProgress
import com.ankiminer.android.service.MiningForegroundProgressUnit
import com.ankiminer.android.service.MiningForegroundSessionIdentity
import com.ankiminer.android.service.MiningForegroundSessionListener
import com.ankiminer.android.tts.SentenceAudioSynthesis
import com.ankiminer.android.tts.SentenceAudioSynthesizer
import com.ankiminer.android.tts.SentenceAudioSynthesizerFactory
import java.io.File
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BridgeMiningRepositoryTest {
    private val executors = mutableListOf<ExecutorService>()
    private val recorded = RecordingLogSink()

    @Before
    fun installRecordingSink() {
        AppLog.setMinLevel(LogLevel.INFO)
        // Two installs: the first discards whatever a previous test class left in the pre-install
        // buffer, so the second starts from a known-empty recorder.
        AppLog.install(NoOpSink)
        AppLog.install(recorded)
    }

    @After
    fun stopExecutors() {
        executors.forEach(ExecutorService::shutdownNow)
        executors.forEach { executor ->
            assertTrue(
                "executor did not terminate after shutdown",
                executor.awaitTermination(2, TimeUnit.SECONDS),
            )
        }
        AppLog.install(NoOpSink)
    }

    @Test
    fun `the fake bridge answers language profiles with the runtime lane's ja and he entries`() {
        val raw = FakePyBridge(mismatchedTerminal = false).dispatch(BridgeJsonCodec.encodeLanguageProfilesRequest(), null)
        val profiles = (BridgeJsonCodec.decode(raw) as BridgeMessage.LanguageProfilesResult).profiles

        assertEquals(listOf("ja", "he"), profiles.map { it.code })
        val hebrew = profiles.last()
        assertEquals(ContentDirection.RTL, hebrew.contentDirection)
        assertFalse(hebrew.requiresUnidic)
        assertEquals(BridgeJsonValue.Text(""), hebrew.scopedDefaults["anki_note_type"])
        assertEquals(BridgeJsonValue.ArrayValue(emptyList()), hebrew.scopedDefaults["expression_audio_chain"])
        assertTrue(profiles.first().requiresUnidic)
    }

    @Test
    fun `every phase the run passes through is logged, in order, with its trigger`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        harness.bridge.runCallbacks!!.onStage(PROGRESS_STAGE)
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)

        assertEquals(
            listOf(
                "c=mining op=phase from=PREPARING to=REGISTERED outcome=ok detail=registration",
                "c=mining op=phase from=REGISTERED to=CURATING outcome=ok detail=curation_needed",
                "c=mining op=phase from=CURATING to=PROMOTING outcome=ok detail=curation_final",
                "c=mining op=phase from=PROMOTING to=RUNNING outcome=ok detail=foreground_started",
                "c=mining op=phase from=RUNNING to=FINALIZING outcome=ok detail=terminal",
            ),
            recordsFor("op=phase"),
        )

        // The ambient run id, on both threads that emit these records: the run executor, which
        // registerJob installs it on, and the control executor, which has to carry it across.
        val onRunThread = recorded.records.single { it.contains("detail=terminal") }
        val onControlThread = recorded.records.single { it.contains("detail=foreground_started") }
        assertTrue(onRunThread, onRunThread.contains(" run=$RUN_ID c=mining op=phase"))
        assertTrue(onControlThread, onControlThread.contains(" run=$RUN_ID c=mining op=phase"))
        assertTrue(
            recorded.records.single { it.contains("op=engine_stage") }
                .contains("outcome=ok"),
        )
    }

    @Test
    fun `line expansion counts survive the wire into the bridge`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                listOf(CurationSelection(CANDIDATE_ID, SENTENCE_ID, linesBefore = 2, linesAfter = 1)),
            )
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)

        val decoded = requireNotNull(harness.bridge.selection).single()
        assertEquals(2, decoded.linesBefore)
        assertEquals(1, decoded.linesAfter)
    }

    @Test
    fun `session state with expansions round-trips and clears on terminal`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        val session =
            CurationSessionState(
                runId = curating.request.runId,
                requestId = curating.request.requestId,
                pageIndex = null,
                selectedCandidateIds = setOf(CANDIDATE_ID),
                sentenceIds = mapOf(CANDIDATE_ID to SENTENCE_ID),
                focusedCandidateId = CANDIDATE_ID,
                previousPageSelectedCount = 0,
                lineExpansions = mapOf(CANDIDATE_ID to CurationLineExpansion(1, 2)),
            )
        harness.repository.saveCurationSessionState(session)
        assertEquals(session, harness.repository.curationSessionState())

        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)

        assertNull(harness.repository.curationSessionState())
    }

    @Test
    fun `stage start and update retain the whole run progress band`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        harness.bridge.runCallbacks!!.onProgress(HOSTILE_PROGRESS)
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        awaitState(harness.repository) { it is MiningRunState.Running }

        val callbacks = requireNotNull(harness.bridge.runCallbacks)
        callbacks.onStage(PROGRESS_STAGE)
        val entered = harness.repository.state.value as MiningRunState.Running
        assertEquals(0L, entered.progress.current)
        assertEquals(0L, entered.progress.total)
        assertEquals(MiningStage(2, 5, "Extracting media"), entered.progress.stage)
        assertEquals(0.2f, entered.progress.fraction)

        callbacks.onStart(PROGRESS_STAGE_START)
        val started = harness.repository.state.value as MiningRunState.Running
        assertEquals(MiningStage(2, 5, "Extracting media"), started.progress.stage)
        assertEquals(0.2f, started.progress.fraction)

        callbacks.onProgress(PROGRESS_STAGE_UPDATE)
        val updated = harness.repository.state.value as MiningRunState.Running
        assertEquals(MiningStage(2, 5, "Extracting media"), updated.progress.stage)
        assertEquals(0.3f, updated.progress.fraction)

        // One stage counts several inner cycles: the next cycle restarts the count at zero and the
        // band carries the reached fraction as its floor.
        callbacks.onStart(PROGRESS_STAGE_START)
        val recycled = harness.repository.state.value as MiningRunState.Running
        assertEquals(0L, recycled.progress.current)
        assertEquals(0.3f, recycled.progress.fraction)

        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `a second progress cycle inside a stage never moves the bar backward`() {
        val harness = harness()
        val callbacks = runToRunning(harness)

        callbacks.onStage(PROGRESS_STAGE_THIRD)
        callbacks.onStart(PROGRESS_THIRD_CYCLE_START)
        callbacks.onProgress(PROGRESS_THIRD_CYCLE_DONE)
        val filled = harness.repository.state.value as MiningRunState.Running
        assertEquals(0.6f, requireNotNull(filled.progress.fraction), FRACTION_DELTA)

        callbacks.onStart(PROGRESS_THIRD_CYCLE_RESTART)
        val restarted = harness.repository.state.value as MiningRunState.Running
        assertEquals(0.6f, requireNotNull(restarted.progress.fraction), FRACTION_DELTA)

        callbacks.onProgress(PROGRESS_THIRD_CYCLE_RESTART_UPDATE)
        val advanced = harness.repository.state.value as MiningRunState.Running
        assertEquals(0.6f, requireNotNull(advanced.progress.fraction), FRACTION_DELTA)

        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `a progress update exceeding its declared total clamps instead of failing the run`() {
        val harness = harness()
        val callbacks = runToRunning(harness)

        callbacks.onStage(PROGRESS_STAGE)
        callbacks.onStart(PROGRESS_STAGE_START)
        callbacks.onProgress(PROGRESS_STAGE_OVERRUN)
        val clamped = harness.repository.state.value as MiningRunState.Running
        assertEquals(10L, clamped.progress.current)
        assertEquals(0.4f, requireNotNull(clamped.progress.fraction), FRACTION_DELTA)

        // An engine counting slip is display noise: the run survives it.
        harness.bridge.allowTerminal.countDown()
        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Success)
    }

    @Test
    fun `progress complete drives an uncounted stage to its band end`() {
        val harness = harness()
        val callbacks = runToRunning(harness)

        callbacks.onStage(PROGRESS_STAGE)
        assertEquals(
            0.2f,
            requireNotNull((harness.repository.state.value as MiningRunState.Running).progress.fraction),
            FRACTION_DELTA,
        )

        callbacks.onComplete(PROGRESS_COMPLETE)
        val completed = harness.repository.state.value as MiningRunState.Running
        assertTrue(completed.progress.stageComplete)
        assertEquals(0.4f, requireNotNull(completed.progress.fraction), FRACTION_DELTA)

        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `staging byte progress does not floor the engine run`() {
        val harness =
            harness(
                copyProgress =
                    listOf(SafCopyProgress(SafCopyRole.VIDEO, 4L * 1024 * 1024, 4L * 1024 * 1024)),
            )
        val callbacks = runToRunning(harness)

        callbacks.onStage(PROGRESS_STAGE_FIRST)
        val entered = harness.repository.state.value as MiningRunState.Running
        assertEquals(0f, requireNotNull(entered.progress.fraction), FRACTION_DELTA)

        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `staging byte progress clamps to the size the picker reported`() {
        val harness =
            harness(
                copyProgress =
                    listOf(SafCopyProgress(SafCopyRole.VIDEO, 5L * 1024 * 1024, 4L * 1024 * 1024)),
                blockRegistration = true,
            )

        runBlocking { harness.repository.startVideo(INPUT) }
        assertTrue(harness.bridge.registrationReached.await(2, TimeUnit.SECONDS))
        val staging = requireNotNull((harness.repository.state.value as MiningRunState.Starting).progress)
        assertEquals(4L * 1024 * 1024, staging.current)
        assertEquals(4L * 1024 * 1024, staging.total)

        harness.bridge.allowRegistration.countDown()
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking { harness.repository.cancel(curating.request.runId) }
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `progress racing finalizing still patches a visible running state`() {
        val harness = harness(pauseAfterTerminalCallback = true)
        val callbacks = runToRunning(harness)

        harness.bridge.allowTerminal.countDown()
        assertTrue(harness.bridge.terminalCallbackDelivered.await(2, TimeUnit.SECONDS))

        // The engine's last stage completes after the terminal callback has already moved the run
        // to FINALIZING, and the panel is still the one the user is looking at.
        callbacks.onStage(PROGRESS_STAGE_LAST)
        callbacks.onComplete(PROGRESS_COMPLETE)
        val finalizing = harness.repository.state.value as MiningRunState.Running
        assertEquals(1f, requireNotNull(finalizing.progress.fraction), FRACTION_DELTA)

        harness.bridge.allowDispatchReturn.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `the terminal mapping is logged with its outcome, code and notice count`() {
        val harness = harness(raisedFailure = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
        awaitWorkerCompletion(harness)

        assertEquals(
            listOf("c=mining op=run.terminal outcome=fail code=engine_error retryable=true notices=0"),
            recordsFor("op=run.terminal"),
        )
    }

    @Test
    fun `a setup failure is terminal rather than something to retry`() {
        // A tester with no dictionary installed pressed Retry on this failure and got the
        // identical failure two seconds later. The prerequisite cannot change mid-run, so the
        // code is deliberately absent from RETRYABLE_TERMINAL_ERRORS.
        val harness = harness(raisedFailure = true, raisedFailureCode = "setup_incomplete")

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(curating.request.runId, curating.request.requestId, emptyList())
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        val failed = awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Failed
        assertEquals("setup_incomplete", failed.failure.diagnostic)
        assertFalse(failed.failure.retryable)
    }

    @Test
    fun `a stale resource failure is said from the catalogs, not the engine's desktop path`() {
        val harness = harness(raisedFailure = true, raisedFailureCode = "resources_stale")

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(curating.request.runId, curating.request.requestId, emptyList())
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        val failed = awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Failed
        // The bridge sends only the stale names in the message; the fake's is "Mining failed".
        assertEquals("resource:${R.string.mining_failure_resources_stale}:Mining failed", failed.failure.message)
        assertEquals("resources_stale", failed.failure.diagnostic)
        assertFalse(failed.failure.retryable)
    }

    @Test
    fun `a protocol violation names the callback that raised it`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        awaitState(harness.repository) { it is MiningRunState.Curating }

        // A progress.start envelope arriving on onStage: one of the ~24 messages that all resolve to
        // the same user string, and the callback name is the only thing that separates them.
        assertThrows(IllegalStateException::class.java) {
            harness.bridge.runCallbacks!!.onStage(PROGRESS_START)
        }
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)

        val record = recorded.records.single { it.contains("op=onStage") }
        assertTrue(record, record.contains(" E run=- c=mining op=onStage outcome=fail"))
        assertTrue(record, record.contains("Unexpected onStage message"))
    }

    @Test
    fun `a malformed callback has one owner with its callback and category`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        awaitState(harness.repository) { it is MiningRunState.Curating }

        assertThrows(IllegalStateException::class.java) {
            harness.bridge.runCallbacks!!.onStage(
                """{"schemaVersion":2,"type":"progress.stage","payload":{}}""",
            )
        }
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)

        val records =
            recorded.records.filter { record ->
                record.contains("op=codec.decode") || record.contains("op=onStage")
            }
        assertEquals(1, records.size)
        val record = records.single()
        assertTrue(
            record,
            record.contains(
                " E run=- c=mining op=onStage outcome=fail " +
                    "category=UNSUPPORTED_SCHEMA_VERSION",
            ),
        )
    }

    @Test
    fun `an Anki callback failure carries the provider code and its cause`() {
        val harness =
            harness(
                ankiFailure =
                    AnkiReadFailure(
                        AnkiErrorCode.PROVIDER_UNAVAILABLE,
                        retryable = true,
                        stableMessage = "AnkiDroid is unavailable",
                        cause = IllegalStateException("provider died"),
                    ),
            )

        runBlocking { harness.repository.startVideo(INPUT) }
        awaitState(harness.repository) { it is MiningRunState.Curating }

        assertThrows(AnkiReadFailure::class.java) {
            harness.bridge.runCallbacks!!.ankiVerifyTarget(ANKI_VERIFY_REQUEST)
        }
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)

        val record = recorded.records.single { it.contains("op=ankiVerifyTarget") }
        assertTrue(record, record.contains(" E run=- c=mining op=ankiVerifyTarget outcome=fail code=PROVIDER_UNAVAILABLE"))
        assertTrue(record, record.contains("Caused by: java.lang.IllegalStateException: provider died"))
    }

    @Test
    fun `engine progress descriptions never reach the foreground notification`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        assertEquals(1, harness.foreground.startCount.get())

        harness.bridge.runCallbacks!!.onProgress(HOSTILE_PROGRESS)

        val published = harness.foreground.lease.published
        assertTrue("expected the hostile progress event to be published", published.isNotEmpty())
        assertEquals(2 to 3, published.last().let { it.completed to it.total })
        assertEquals(666, published.last().runPermille)
        published.forEach { progress ->
            assertFalse(
                "mined term leaked into foreground progress: $progress",
                progress.toString().contains(MINED_TERM),
            )
        }

        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `curation waits without foreground and confirmation acquires it`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        assertEquals(0, harness.foreground.startCount.get())
        assertEquals(emptyList<Boolean>(), harness.foreground.lease.cpuWakeEvents)
        assertEquals(0, harness.foreground.lease.closeCount.get())

        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }

        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        assertEquals(1, harness.foreground.startCount.get())
        assertEquals(emptyList<Boolean>(), harness.foreground.lease.cpuWakeEvents)
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `finish answers every later page with an empty selection and never shows it`() {
        val harness = harness(pagedCuration = true)
        runBlocking { harness.repository.startVideo(INPUT) }
        val first =
            awaitState(harness.repository) {
                (it as? MiningRunState.Curating)?.request?.page?.pageIndex == 0L
            } as MiningRunState.Curating
        // Unconfined: each state is recorded on the thread that sets it, so a page shown even
        // briefly before its auto-answer is caught.
        val shownPages = CopyOnWriteArrayList<Long?>()
        val recorder =
            CoroutineScope(Dispatchers.Unconfined).launch {
                harness.repository.state.collect { state ->
                    (state as? MiningRunState.Curating)?.let { shownPages += it.request.page?.pageIndex }
                }
            }

        runBlocking {
            harness.repository.finishCuration(
                first.request.runId,
                first.request.requestId,
                FIRST_SELECTION,
                pageIndex = 0,
            )
        }

        assertTrue(harness.bridge.intermediateCurationSubmitted.await(2, TimeUnit.SECONDS))
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        // The final page went back as [] (zero selected), not null (cancel).
        assertEquals(emptyList<CurationSelection>(), harness.bridge.selection)
        recorder.cancel()
        assertEquals(listOf<Long?>(0L), shownPages.distinct())
        assertEquals(1, harness.foreground.startCount.get())
        harness.bridge.allowTerminal.countDown()
        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Success)
    }

    @Test
    fun `an earlier page over the selection limit ends with Python's reason`() {
        val harness = harness(pagedCuration = true, firstPageOverLimit = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val first =
            awaitState(harness.repository) {
                (it as? MiningRunState.Curating)?.request?.page?.pageIndex == 0L
            } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                first.request.runId,
                first.request.requestId,
                FIRST_SELECTION,
                pageIndex = 0,
            )
        }
        // The acknowledgement is judged before the terminal arrives.
        assertTrue(harness.controlTaskCompleted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        val failed = awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Failed
        assertEquals("The create call contains too many source cards", failed.failure.message)
        assertEquals("create_call_too_large", failed.failure.diagnostic)
        assertEquals(0, harness.bridge.cancellationAttempts.get())
    }

    @Test
    fun `intermediate curation page does not start foreground ownership`() {
        val harness = harness(pagedCuration = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val first =
            awaitState(harness.repository) {
                (it as? MiningRunState.Curating)?.request?.page?.pageIndex == 0L
            } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                first.request.runId,
                first.request.requestId,
                FIRST_SELECTION,
                pageIndex = 0,
            )
        }
        assertTrue(harness.bridge.intermediateCurationSubmitted.await(2, TimeUnit.SECONDS))
        val second =
            awaitState(harness.repository) {
                (it as? MiningRunState.Curating)?.request?.page?.pageIndex == 1L
            } as MiningRunState.Curating

        assertEquals(0, harness.foreground.startCount.get())
        assertEquals(emptyList<Boolean>(), harness.foreground.lease.cpuWakeEvents)

        runBlocking { harness.repository.cancel(second.request.runId) }
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `cancelling during curation owns no foreground lease`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        assertEquals(0, harness.foreground.startCount.get())

        runBlocking { harness.repository.cancel(curating.request.runId) }
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)

        assertEquals(emptyList<Boolean>(), harness.foreground.lease.cpuWakeEvents)
        assertEquals(0, harness.foreground.lease.closeCount.get())
    }

    @Test
    fun `pre-curation staging stays out of foreground notification and engine counts use items`() {
        val harness =
            harness(
                copyProgress =
                    listOf(SafCopyProgress(SafCopyRole.VIDEO, 1L * 1024 * 1024, 4L * 1024 * 1024)),
            )

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.runCallbacks!!.onProgress(HOSTILE_PROGRESS)

        val published = harness.foreground.lease.published
        assertFalse(
            published.toString(),
            published.any { it.unit == MiningForegroundProgressUnit.BYTES },
        )
        assertEquals(2 to 3, published.last().let { it.completed to it.total })
        assertEquals(MiningForegroundProgressUnit.ITEMS, published.last().unit)

        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `confirmed nonempty curation promotes foreground before unblocking Python`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }

        assertTrue(harness.repository.state.value is MiningRunState.Running)
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        assertEquals(1, harness.foreground.startCount.get())
        assertEquals(FIRST_SELECTION, harness.bridge.selection)
        harness.bridge.allowTerminal.countDown()

        val success = awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Success
        assertEquals(RUN_ID, success.runId)
        // The terminal's not-mined report and run language reach the finished state intact.
        assertEquals(listOf(NotMinedGroup(NotMinedReason.KNOWN, listOf("犬"))), success.result.notMined)
        assertEquals("ja", success.result.minedFormsLanguage)
        assertEquals(1, harness.inputOwner.closeCount.get())
        assertEquals(1, harness.foreground.lease.closeCount.get())
        assertEquals(listOf(RUN_ID), harness.anki.fallbackRuns)
    }

    @Test
    fun `opening curation does not start foreground ownership`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        assertEquals(0, harness.inputOwner.foregroundStartsAtOpen.get())
        assertEquals(0, harness.foreground.startCount.get())
        runBlocking { harness.repository.cancel(curating.request.runId) }
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `process recreation surfaces an interrupted video run`() {
        val interruptionStore = FakeMiningRunInterruptionStore()
        val activeHarness = harness(interruptionStore = interruptionStore)

        runBlocking { activeHarness.repository.startVideo(INPUT) }
        val curating =
            awaitState(activeHarness.repository) { it is MiningRunState.Curating } as
                MiningRunState.Curating
        interruptionStore.simulateProcessRestart()
        val recreated = harness(interruptionStore = interruptionStore)

        val interrupted = recreated.repository.state.value as MiningRunState.Failed
        assertEquals(RUN_ID, interrupted.runId)
        assertEquals(
            "Android closed Anki Miner while it was in the background, so this run stopped.",
            interrupted.failure.message,
        )

        runBlocking { activeHarness.repository.cancel(curating.request.runId) }
        activeHarness.bridge.allowTerminal.countDown()
        awaitState(activeHarness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `failed video interruption cleanup is retried by reset`() {
        val interruptionStore = FakeMiningRunInterruptionStore(failCompletions = 1)
        val harness = harness(interruptionStore = interruptionStore)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as
                MiningRunState.Curating
        runBlocking { harness.repository.cancel(curating.request.runId) }
        harness.bridge.allowTerminal.countDown()

        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Failed)
        assertTrue(interruptionStore.hasBlockedRecord())
        runBlocking { harness.repository.reset() }
        assertTrue(harness.repository.state.value is MiningRunState.Idle)
        assertFalse(interruptionStore.hasBlockedRecord())
    }

    @Test
    fun `reset clears an unrecognized interruption record`() {
        val interruptionStore = FakeMiningRunInterruptionStore(invalidRecord = true)
        val harness = harness(interruptionStore = interruptionStore)

        assertTrue(harness.repository.state.value is MiningRunState.Failed)
        runBlocking { harness.repository.reset() }

        assertTrue(harness.repository.state.value is MiningRunState.Idle)
        assertFalse(interruptionStore.hasBlockedRecord())
    }

    @Test
    fun `video reset clears an interrupted reading run`() {
        val interruptionStore = FakeMiningRunInterruptionStore(durableRecord = READING_INTERRUPTION)
        val harness = harness(interruptionStore = interruptionStore)

        val interrupted = harness.repository.state.value as MiningRunState.Failed
        assertEquals(
            "Android closed Anki Miner while it was in the background, so this run stopped.",
            interrupted.failure.message,
        )
        // The other lane's run id has no meaning on this screen.
        assertNull(interrupted.runId)

        runBlocking { harness.repository.reset() }
        assertTrue(harness.repository.state.value is MiningRunState.Idle)
        assertFalse(interruptionStore.hasBlockedRecord())

        runVideoToTerminal(harness)
    }

    @Test
    fun `both lanes constructed before a cross-lane clear can still start`() {
        val interruptionStore = FakeMiningRunInterruptionStore(durableRecord = READING_INTERRUPTION)
        val first = harness(interruptionStore = interruptionStore)
        val second = harness(interruptionStore = interruptionStore)

        runBlocking { first.repository.reset() }
        assertFalse(interruptionStore.hasBlockedRecord())

        // The second repository cached the record the first one already cleared.
        runBlocking { second.repository.reset() }
        assertTrue(second.repository.state.value is MiningRunState.Idle)
        runVideoToTerminal(second)
    }

    @Test
    fun `reset succeeds without removing the record of a run started since`() {
        val interruptionStore = FakeMiningRunInterruptionStore(durableRecord = READING_INTERRUPTION)
        val first = harness(interruptionStore = interruptionStore)
        val second = harness(interruptionStore = interruptionStore)

        runBlocking { first.repository.reset() }
        runBlocking { first.repository.startVideo(INPUT) }
        val curating =
            awaitState(first.repository) { it is MiningRunState.Curating } as
                MiningRunState.Curating

        // The record `second` cached is gone, replaced by the live run's own.
        runBlocking { second.repository.reset() }
        assertTrue(second.repository.state.value is MiningRunState.Idle)
        assertTrue(interruptionStore.hasBlockedRecord())

        runBlocking { first.repository.cancel(curating.request.runId) }
        first.bridge.allowTerminal.countDown()
        awaitState(first.repository, MiningRunState::isTerminal)
        assertFalse(interruptionStore.hasBlockedRecord())
    }

    @Test
    fun `a lane constructed after a cross-lane clear starts idle`() {
        val interruptionStore = FakeMiningRunInterruptionStore(durableRecord = READING_INTERRUPTION)
        val first = harness(interruptionStore = interruptionStore)
        runBlocking { first.repository.reset() }

        val second = harness(interruptionStore = interruptionStore)
        assertTrue(second.repository.state.value is MiningRunState.Idle)
        runVideoToTerminal(second)
    }

    @Test
    fun `an interrupted video run blocks a new video run until reset`() {
        val interruptionStore = FakeMiningRunInterruptionStore(durableRecord = VIDEO_INTERRUPTION)
        val harness = harness(interruptionStore = interruptionStore)

        val interrupted = harness.repository.state.value as MiningRunState.Failed
        assertEquals(VIDEO_INTERRUPTION.runId, interrupted.runId)
        assertThrows(MiningCommandException::class.java) {
            runBlocking { harness.repository.startVideo(INPUT) }
        }
        assertTrue(interruptionStore.hasBlockedRecord())

        runBlocking { harness.repository.reset() }
        assertFalse(interruptionStore.hasBlockedRecord())
        runVideoToTerminal(harness)
    }

    @Test
    fun `cancelling pending foreground start does not wait for control timeout`() {
        val harness = harness(pendingForegroundStart = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        assertTrue(harness.foreground.started.await(2, TimeUnit.SECONDS))

        runBlocking { harness.repository.cancel(curating.request.runId) }

        // Either thread may cancel the pending future: cancel() snapshots
        // run.foregroundStart, which the control thread only assigns after
        // startSession() returns (and it trips the started latch inside that
        // call), so an instant isCancelled check races the assignment. The
        // bounded get() proves promptness — a regression that leaves the future
        // to the 15s control timeout surfaces as a TimeoutException here.
        assertThrows(CancellationException::class.java) {
            harness.foreground.future.get(2, TimeUnit.SECONDS)
        }
        harness.bridge.allowTerminal.countDown()
        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Cancelled)
        assertEquals(1, harness.inputOwner.openCount.get())
    }

    @Test
    fun `video request keeps episode filename and uses stable local series label`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        val request = requireNotNull(harness.bridge.videoRequest.get())

        assertEquals("episode", request.episodeName)
        assertEquals("Local video", request.seriesName)
        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Cancelled)
    }

    @Test
    fun `video request sends an empty episode when filename has no usable stem`() {
        val input =
            INPUT.copy(video = MiningSource("content://test/unnamed-video", ".mkv"))
        val harness = harness()

        runBlocking { harness.repository.startVideo(input) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        val request = requireNotNull(harness.bridge.videoRequest.get())

        // The bridge strips "<series> — " off the card source field, so an empty
        // episode leaves a bare "@ 00:12:34" rather than a repeated lane label.
        assertEquals("", request.episodeName)
        assertEquals("Local video", request.seriesName)
        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `audio lane request marks audio only and uses stable local series label`() {
        val harness = harness(lane = MiningLane.AUDIO)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        val request = requireNotNull(harness.bridge.videoRequest.get())

        assertTrue(request.audioOnly)
        assertEquals("Local audio", request.seriesName)
        runBlocking { harness.repository.cancel(curating.request.runId) }
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `audio lane curation media binding is audio only`() {
        val harness = harness(lane = MiningLane.AUDIO)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        assertTrue(requireNotNull(curating.media).audioOnly)
        runBlocking { harness.repository.cancel(curating.request.runId) }
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `audio lane uses audio interruption and foreground identities`() {
        val interruptionStore = FakeMiningRunInterruptionStore()
        val harness =
            harness(
                lane = MiningLane.AUDIO,
                interruptionStore = interruptionStore,
            )

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        assertEquals(listOf(MiningRunKind.AUDIO), interruptionStore.beganKinds)
        assertEquals(listOf(MiningRunKind.AUDIO), interruptionStore.registeredKinds)
        assertTrue(harness.foreground.startedRunIds.isEmpty())
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        assertTrue(harness.foreground.startedRunIds.single().startsWith("audio-"))
        runBlocking { harness.repository.cancel(curating.request.runId) }
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)

        assertEquals(listOf(MiningRunKind.AUDIO), interruptionStore.completedKinds)
    }

    @Test
    fun `video and audio lanes sharing one runtime coordinator are mutually exclusive`() {
        val coordinator = RuntimeWorkCoordinator()
        val video =
            harness(
                lane = MiningLane.VIDEO,
                runtimeWorkCoordinator = coordinator,
            )
        val audio =
            harness(
                lane = MiningLane.AUDIO,
                runtimeWorkCoordinator = coordinator,
            )

        runBlocking { video.repository.startVideo(INPUT) }
        val curating =
            awaitState(video.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        assertThrows(MiningCommandException::class.java) {
            runBlocking { audio.repository.startVideo(INPUT) }
        }

        runBlocking { video.repository.cancel(curating.request.runId) }
        video.bridge.allowTerminal.countDown()
        awaitState(video.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `empty single-page selection completes without foreground ownership`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                emptyList(),
            )
        }

        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        assertEquals(0, harness.foreground.startCount.get())
        assertEquals(emptyList<CurationSelection>(), harness.bridge.selection)
        harness.bridge.allowTerminal.countDown()

        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Success)
        assertEquals(0, harness.foreground.lease.closeCount.get())
    }

    @Test
    fun `cancelling curation does not acquire foreground and stays cancelled`() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking { harness.repository.cancel(curating.request.runId) }

        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        assertEquals(0, harness.foreground.startCount.get())
        assertTrue((harness.repository.state.value as MiningRunState.Curating).cancellationPending)
        assertTrue(harness.anki.cancellation?.isCancelled() == true)
        harness.bridge.allowTerminal.countDown()

        val cancelled = awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Cancelled
        assertEquals(RUN_ID, cancelled.runId)
        assertNull(cancelled.result)
    }

    @Test
    fun `earlier page selection and empty final page promote foreground once`() {
        val harness = harness(pagedCuration = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val first = awaitState(harness.repository) {
            (it as? MiningRunState.Curating)?.request?.page?.pageIndex == 0L
        } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                first.request.runId,
                first.request.requestId,
                FIRST_SELECTION,
                pageIndex = 0,
            )
        }

        assertTrue(harness.bridge.intermediateCurationSubmitted.await(2, TimeUnit.SECONDS))
        val second = awaitState(harness.repository) {
            (it as? MiningRunState.Curating)?.request?.page?.pageIndex == 1L
        } as MiningRunState.Curating
        assertEquals(0, harness.foreground.startCount.get())
        assertFalse(second.pageSubmissionPending)

        runBlocking {
            harness.repository.confirmCuration(
                second.request.runId,
                second.request.requestId,
                emptyList(),
                pageIndex = 1,
            )
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        assertEquals(1, harness.foreground.startCount.get())
        assertEquals(emptyList<CurationSelection>(), harness.bridge.selection)
        harness.bridge.allowTerminal.countDown()
        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Success)
    }

    @Test
    fun `stale curation page index is rejected and page can still be cancelled`() {
        val harness = harness(pagedCuration = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val first = awaitState(harness.repository) {
            (it as? MiningRunState.Curating)?.request?.page?.pageIndex == 0L
        } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                first.request.runId,
                first.request.requestId,
                emptyList(),
                pageIndex = 0,
            )
        }
        val second = awaitState(harness.repository) {
            (it as? MiningRunState.Curating)?.request?.page?.pageIndex == 1L
        } as MiningRunState.Curating

        var stale: RuntimeException? = null
        try {
            runBlocking {
                harness.repository.confirmCuration(
                    second.request.runId,
                    second.request.requestId,
                    emptyList(),
                    pageIndex = 0,
                )
            }
        } catch (failure: RuntimeException) {
            stale = failure
        }
        assertTrue(stale is MiningCommandException)
        assertEquals(0, harness.foreground.startCount.get())

        runBlocking { harness.repository.cancel(second.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Cancelled)
    }

    @Test
    fun `per-run subtitle offset override replaces the resolved snapshot value`() {
        val harness =
            harness(
                configSnapshotResolver =
                    MiningConfigSnapshotResolver {
                        MiningConfigSnapshot(
                            mapOf("subtitle_offset" to BridgeJsonValue.Decimal(-2.0)),
                            false,
                        )
                    },
            )

        runBlocking { harness.repository.startVideo(INPUT.copy(subtitleOffsetOverride = 1.5)) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        assertEquals(
            BridgeJsonValue.Decimal(1.5),
            harness.bridge.videoRequest.get()!!.configSnapshot.settings["subtitle_offset"],
        )

        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `null subtitle offset override keeps the resolved snapshot untouched`() {
        val harness =
            harness(
                configSnapshotResolver =
                    MiningConfigSnapshotResolver {
                        MiningConfigSnapshot(
                            mapOf("subtitle_offset" to BridgeJsonValue.Decimal(-2.0)),
                            false,
                        )
                    },
            )

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        assertEquals(
            BridgeJsonValue.Decimal(-2.0),
            harness.bridge.videoRequest.get()!!.configSnapshot.settings["subtitle_offset"],
        )

        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `curating publishes the staged media paths and keeps them across pages`() {
        val harness = harness(pagedCuration = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val first = awaitState(harness.repository) {
            (it as? MiningRunState.Curating)?.request?.page?.pageIndex == 0L
        } as MiningRunState.Curating
        assertEquals(CurationMediaBinding("/tmp/video.mkv", "/tmp/subtitle.srt"), first.media)

        runBlocking {
            harness.repository.confirmCuration(
                first.request.runId,
                first.request.requestId,
                emptyList(),
                pageIndex = 0,
            )
        }
        // Whichever Curating state is current now — the transient pageSubmissionPending
        // one from confirmCuration or the already-accepted next page — must still carry
        // the binding; the pending state is constructed fresh, not copied.
        val afterConfirm = harness.repository.state.value as MiningRunState.Curating
        assertEquals(first.media, afterConfirm.media)
        val second = awaitState(harness.repository) {
            (it as? MiningRunState.Curating)?.request?.page?.pageIndex == 1L
        } as MiningRunState.Curating
        assertEquals(first.media, second.media)

        runBlocking { harness.repository.cancel(second.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun startVideoDispatchesTheAudioTrackOverride() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT.copy(audioTrackOverride = 2)) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        assertEquals(2L, harness.bridge.videoRequest.get()!!.audioTrackOverride)

        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun startVideoDefaultsTheAudioTrackOverrideToNull() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        assertNull(harness.bridge.videoRequest.get()!!.audioTrackOverride)

        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun startVideoStagesTheSecondarySubtitleAndSendsItsOffset() {
        val harness = harness()

        runBlocking {
            harness.repository.startVideo(
                INPUT.copy(secondarySubtitle = TRANSLATION, secondarySubtitleOffsetMs = -5000),
            )
        }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        val request = harness.bridge.videoRequest.get()!!
        assertEquals("/tmp/translation.srt", request.secondarySubtitlePath)
        assertEquals(-5000L, request.secondarySubtitleOffsetMs)
        assertEquals(listOf(INPUT.subtitle, TRANSLATION), harness.inputOwner.materializedSubtitles)
        // The curation preview keeps cueing from the primary track.
        assertEquals("/tmp/subtitle.srt", curating.media?.subtitlePath)

        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun startVideoWithoutASecondarySubtitleSendsNone() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        val request = harness.bridge.videoRequest.get()!!
        assertNull(request.secondarySubtitlePath)
        assertEquals(0L, request.secondarySubtitleOffsetMs)
        assertEquals(listOf(INPUT.subtitle), harness.inputOwner.materializedSubtitles)

        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `detached sources include the secondary subtitle`() {
        val releases = Collections.synchronizedList(mutableListOf<String>())
        val input = INPUT.copy(secondarySubtitle = TRANSLATION)
        val harness = harness(releases = releases)

        runBlocking { harness.repository.startVideo(input) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        // A ViewModel whose input lost the track does not match the run it started.
        assertFalse(harness.repository.detachActiveSources(INPUT))
        assertTrue(harness.repository.detachActiveSources(input))
        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)

        assertEquals(
            listOf(INPUT.video.uri, INPUT.subtitle.uri, TRANSLATION.uri),
            releases,
        )
    }

    @Test
    fun curationMediaBindingSnapshotsTheRunsAudioTrackOverride() {
        val harness = harness()

        runBlocking { harness.repository.startVideo(INPUT.copy(audioTrackOverride = 1)) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        assertEquals(1L, curating.media?.audioTrackOverride)

        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `foreground promotion execution failure keeps its cause and distinct fault`() {
        val (harness, failed) = foregroundFailure(ForegroundStartFailure.EXECUTION)

        assertEquals("Background mining did not start safely", failed.failure.message)
        assertFalse(failed.failure.retryable)
        assertEquals("foreground_start_failed", failed.failure.diagnostic)
        val record = recorded.records.single { it.contains("op=foreground.start") }
        assertTrue(record, record.contains("java.util.concurrent.ExecutionException"))
        assertTrue(record, record.contains("Caused by: java.lang.IllegalStateException: test promotion failure"))
    }

    @Test
    fun `foreground promotion timeout has a distinct fault`() {
        val (_, failed) = foregroundFailure(ForegroundStartFailure.TIMEOUT)

        assertEquals("Background mining did not start safely", failed.failure.message)
        assertFalse(failed.failure.retryable)
        assertEquals("foreground_start_timeout", failed.failure.diagnostic)
        val record = recorded.records.single { it.contains("op=foreground.start") }
        assertTrue(record, record.contains("java.util.concurrent.TimeoutException: test promotion timeout"))
    }

    @Test
    fun `foreground promotion interruption restores the thread interrupt`() {
        val (harness, failed) = foregroundFailure(ForegroundStartFailure.INTERRUPTION)

        assertEquals("Background mining did not start safely", failed.failure.message)
        assertFalse(failed.failure.retryable)
        assertEquals("foreground_start_interrupted", failed.failure.diagnostic)
        assertTrue(harness.foreground.cancelObservedInterrupt.get())
        val record = recorded.records.single { it.contains("op=foreground.start") }
        assertTrue(record, record.contains("java.lang.InterruptedException: test promotion interruption"))
    }

    @Test
    fun `abandoned foreground start ends the run without propagating or logging an error`() {
        val harness = harness(foregroundFailure = ForegroundStartFailure.ABANDONED)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        harness.bridge.allowTerminal.countDown()

        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Cancelled)
        assertFalse(recorded.records.any { it.substringBefore('\n').contains(" E run=") })
    }

    @Test
    fun `foreground ownership failure stops before final curation submission`() {
        val harness = harness(foregroundFailure = ForegroundStartFailure.EXECUTION)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        harness.bridge.allowTerminal.countDown()
        val failed = awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Failed

        assertEquals("Background mining did not start safely", failed.failure.message)
        assertFalse(failed.failure.retryable)
        assertEquals(1, harness.bridge.videoRuns.get())
        assertNull(harness.bridge.selection)
    }

    @Test
    fun `terminal callback and return must be byte identical`() {
        val harness = harness(mismatchedTerminal = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                emptyList(),
            )
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        val failed = awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Failed
        assertEquals("Python terminal callback and return value disagreed", failed.failure.message)
        assertNotNull(failed.result)
    }

    @Test
    fun `detached equal URIs release two owned references`() {
        val releases = Collections.synchronizedList(mutableListOf<String>())
        val sameInput =
            VideoMiningInput(
                video = MiningSource("content://test/same", "video.mkv"),
                subtitle = MiningSource("content://test/same", "subtitle.srt"),
            )
        val harness = harness(releases = releases)

        runBlocking { harness.repository.startVideo(sameInput) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        assertTrue(harness.repository.detachActiveSources(sameInput))
        assertFalse(harness.repository.detachActiveSources(sameInput))
        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)

        assertEquals(listOf("content://test/same", "content://test/same"), releases)
    }

    @Test
    fun `deferred Anki cleanup quarantines future admission until process restart`() {
        val harness = harness(fallbackState = ReleaseState.DEFERRED)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                emptyList(),
            )
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        val cleanupFailure = awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Failed
        assertEquals("Anki cleanup remained incomplete", cleanupFailure.failure.message)

        runBlocking { harness.repository.reset() }
        runBlocking { harness.repository.startVideo(INPUT) }
        val restartFailure = harness.repository.state.value as MiningRunState.Failed
        assertEquals("Restart the app before starting another mining run", restartFailure.failure.message)
        assertEquals(1, harness.bridge.videoRuns.get())
    }

    @Test
    fun `installed resource inspection stays on the mining worker and fails before SAF`() {
        val callerThread = Thread.currentThread()
        val inspectedOn = AtomicReference<Thread>()
        val harness =
            harness(
                tokenizerResourceProvider =
                    InstalledTokenizerResourceProvider {
                        inspectedOn.set(Thread.currentThread())
                        null
                    },
            )

        runBlocking { harness.repository.startVideo(INPUT) }
        val failed = awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Failed

        assertTrue(inspectedOn.get() !== callerThread)
        assertEquals("Install the Japanese tokenizer resource before mining", failed.failure.message)
        assertTrue(failed.failure.retryable)
        assertEquals(0, harness.bridge.videoRuns.get())
        assertEquals(0, harness.inputOwner.closeCount.get())
    }

    @Test
    fun `a run in a language without UniDic reaches the engine with no tokenizer installed`() {
        val harness =
            harness(
                tokenizerResourceProvider = InstalledTokenizerResourceProvider { null },
                configSnapshotResolver =
                    MiningConfigSnapshotResolver {
                        MiningConfigSnapshot(mapOf("language" to BridgeJsonValue.Text("he")), false)
                    },
            )

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating

        assertEquals(1, harness.bridge.videoRuns.get())
        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    @Test
    fun `settings snapshot is captured only after mining excludes resource publication`() {
        val coordinator = RuntimeWorkCoordinator()
        val resolverReached = CountDownLatch(1)
        val allowResolver = CountDownLatch(1)
        val harness =
            harness(
                runtimeWorkCoordinator = coordinator,
                configSnapshotResolver =
                    MiningConfigSnapshotResolver {
                        resolverReached.countDown()
                        check(allowResolver.await(2, TimeUnit.SECONDS))
                        MiningConfigSnapshot(emptyMap(), false)
                    },
            )

        runBlocking { harness.repository.startVideo(INPUT) }
        assertTrue(resolverReached.await(2, TimeUnit.SECONDS))
        assertNull(coordinator.tryAcquire(RuntimeWorkCoordinator.Kind.RESOURCE))
        allowResolver.countDown()
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking { harness.repository.cancel(curating.request.runId) }
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
        awaitWorkerCompletion(harness)

        val resourceLease = coordinator.tryAcquire(RuntimeWorkCoordinator.Kind.RESOURCE)
        assertNotNull(resourceLease)
        requireNotNull(resourceLease).close()
    }

    @Test
    fun `opaque token cancels accepted work before any expensive preparation`() {
        val queuedRun = AtomicReference<(() -> Unit)?>()
        val controlExecutor = Executors.newSingleThreadExecutor().also(executors::add)
        val bridge = FakePyBridge(mismatchedTerminal = false)
        val inputOwner = FakeInputOwner()
        val repository =
            BridgeMiningRepository(
                pyBridge = bridge,
                anki = FakeAnkiCallbacks(ReleaseState.ABSENT),
                inputOwnerFactory = MiningInputOwnerFactory { inputOwner },
                tokenizerResourceProvider = InstalledTokenizerResourceProvider { error("must not inspect") },
                runtimePaths = MiningRuntimePaths(File("/tmp/cache"), File("/tmp/native")),
                sourceGrantReleaser = SourceGrantReleaser { },
                foregroundStarter = FakeForegroundStarter(failure = null),
                runExecutor = MiningTaskExecutor { task -> queuedRun.set(task) },
                controlExecutor = controlExecutor.asMiningTaskExecutor(),
                strings = testStringResourceResolver,
            )

        runBlocking { repository.startVideo(INPUT) }
        val starting = repository.state.value as MiningRunState.Starting
        val token = requireNotNull(starting.cancellationToken)
        runBlocking { repository.cancel(token) }
        requireNotNull(queuedRun.get()).invoke()

        val cancelled = repository.state.value as MiningRunState.Cancelled
        assertNull(cancelled.runId)
        assertEquals(0, bridge.videoRuns.get())
        assertEquals(0, inputOwner.closeCount.get())
    }

    @Test
    fun `cancel during media preparation terminates as cancelled without fault`() {
        val copyStarted = CountDownLatch(1)
        val allowCopyFailure = CountDownLatch(1)
        val runExecutor = Executors.newSingleThreadExecutor().also(executors::add)
        val controlExecutor = Executors.newSingleThreadExecutor().also(executors::add)
        val repository =
            BridgeMiningRepository(
                pyBridge = FakePyBridge(mismatchedTerminal = false),
                anki = FakeAnkiCallbacks(ReleaseState.ABSENT),
                inputOwnerFactory =
                    MiningInputOwnerFactory {
                        object : MiningInputOwner {
                            override fun openVideo(source: MiningSource): String {
                                copyStarted.countDown()
                                check(allowCopyFailure.await(2, TimeUnit.SECONDS))
                                throw FileCopyCancelledException()
                            }

                            override fun materializeSubtitle(source: MiningSource): String =
                                error("subtitle must not be reached after a cancelled video copy")

                            override fun close() {}
                        }
                    },
                tokenizerResourceProvider =
                    InstalledTokenizerResourceProvider {
                        InstalledTokenizerResource(
                            File("/tmp/test-unidic"),
                            TOKENIZER_RESOURCE_ID,
                            TOKENIZER_SHA,
                        )
                    },
                runtimePaths = MiningRuntimePaths(File("/tmp/cache"), File("/tmp/native")),
                sourceGrantReleaser = SourceGrantReleaser { },
                foregroundStarter = FakeForegroundStarter(failure = null),
                runExecutor = runExecutor.asMiningTaskExecutor(),
                controlExecutor = controlExecutor.asMiningTaskExecutor(),
                strings = testStringResourceResolver,
            )

        runBlocking { repository.startVideo(INPUT) }
        assertTrue(copyStarted.await(2, TimeUnit.SECONDS))
        val token =
            requireNotNull((repository.state.value as MiningRunState.Starting).cancellationToken)
        runBlocking { repository.cancel(token) }
        allowCopyFailure.countDown()

        val terminal = awaitState(repository, MiningRunState::isTerminal)
        assertTrue("expected Cancelled, was $terminal", terminal is MiningRunState.Cancelled)
    }

    @Test
    fun `token cancellation racing Python registration is forwarded by run identity`() {
        val harness = harness(blockRegistration = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        assertTrue(harness.bridge.registrationReached.await(2, TimeUnit.SECONDS))
        val token =
            requireNotNull((harness.repository.state.value as MiningRunState.Starting).cancellationToken)
        runBlocking { harness.repository.cancel(token) }
        harness.bridge.allowRegistration.countDown()

        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        assertTrue(harness.anki.cancellation?.isCancelled() == true)
        harness.bridge.allowTerminal.countDown()
        val cancelled = awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Cancelled
        assertEquals(RUN_ID, cancelled.runId)
    }

    @Test
    fun `terminal callback atomically closes video cancellation admission`() {
        val harness = harness(pauseAfterTerminalCallback = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                emptyList(),
            )
        }
        harness.bridge.allowTerminal.countDown()
        assertTrue(harness.bridge.terminalCallbackDelivered.await(2, TimeUnit.SECONDS))

        var rejected: RuntimeException? = null
        try {
            runBlocking { harness.repository.cancel(curating.request.runId) }
        } catch (failure: RuntimeException) {
            rejected = failure
        }
        harness.bridge.allowDispatchReturn.countDown()

        assertTrue(rejected is MiningCommandException)
        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Success)
        assertEquals(0, harness.bridge.cancellationAttempts.get())
    }

    @Test
    fun `service loss after terminal callback cannot replace success`() {
        val harness = harness(pauseAfterTerminalCallback = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        assertTrue(harness.bridge.terminalCallbackDelivered.await(2, TimeUnit.SECONDS))

        harness.foreground.cancel(MiningForegroundCancellationReason.SERVICE_LOST)
        harness.bridge.allowDispatchReturn.countDown()

        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Success)
    }

    @Test
    fun `failed video cancellation dispatch retries and releases curating run`() {
        val harness = harness(cancelFailuresBeforeSuccess = 1)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking { harness.repository.cancel(curating.request.runId) }

        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        assertEquals(2, harness.bridge.cancellationAttempts.get())
        harness.bridge.allowTerminal.countDown()
        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Cancelled)
    }

    @Test
    fun `local video cancellation releases curation after all dispatches fail`() {
        val harness = harness(cancelFailuresBeforeSuccess = Int.MAX_VALUE)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking { harness.repository.cancel(curating.request.runId) }

        assertTrue(harness.bridge.localCancellationObserved.await(2, TimeUnit.SECONDS))
        assertTrue(waitUntil(2, TimeUnit.SECONDS) { harness.bridge.cancellationAttempts.get() == 2 })
        assertEquals(2, harness.bridge.cancellationAttempts.get())
        harness.bridge.allowTerminal.countDown()

        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Cancelled)
        assertEquals(1, harness.inputOwner.closeCount.get())
        assertEquals(0, harness.foreground.lease.closeCount.get())
    }

    @Test
    fun `rejected video control task falls back to cancellation worker`() {
        val harness = harness(rejectControlTasks = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking { harness.repository.cancel(curating.request.runId) }

        assertTrue(harness.bridge.cancellationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()
        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Cancelled)
    }

    @Test
    fun `late video cancellation no-active acknowledgement cannot replace success`() {
        val harness = harness(pauseCancellationUntilTerminal = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                emptyList(),
            )
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        runBlocking { harness.repository.cancel(curating.request.runId) }
        assertTrue(harness.bridge.cancellationDispatchReached.await(2, TimeUnit.SECONDS))

        harness.bridge.allowTerminal.countDown()

        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Success)
        assertEquals(1, harness.bridge.cancellationAttempts.get())
    }

    @Test
    fun `presenter warning emitted before terminal is retained in successful result`() {
        val harness = harness(presenterWarning = PRESENTER_WARNING_MESSAGE)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                emptyList(),
            )
        }

        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        val success =
            awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Success
        assertEquals(listOf(PRESENTER_WARNING_MESSAGE), success.result.errors)
    }

    @Test
    fun `nonfatal progress error is retained in successful result`() {
        val harness = harness(progressError = PROGRESS_ERROR)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }

        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        val success =
            awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Success
        assertEquals(listOf("猫: Audio extraction failed"), success.result.errors)
    }

    @Test
    fun `engine no-definition warning reaches the result restated`() {
        val harness = harness(presenterWarning = NO_DEFINITION_WARNING)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                emptyList(),
            )
        }

        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        val success =
            awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Success
        assertEquals(
            listOf("No dictionary entry for 2 word(s): 本好き, 編み"),
            success.result.errors,
        )
    }

    @Test
    fun `engine receipt warning never reaches the result`() {
        val harness = harness(presenterWarning = RECEIPT_WARNING)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                emptyList(),
            )
        }

        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        val success =
            awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Success
        assertEquals(emptyList<String>(), success.result.errors)
    }

    @Test
    fun `presenter warning survives the retained terminal error cap`() {
        val harness =
            harness(
                presenterWarning = PRESENTER_WARNING_MESSAGE,
                terminalErrorCount = MAX_RESULT_ERRORS,
            )

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                emptyList(),
            )
        }

        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        val failed =
            awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Failed
        val errors = requireNotNull(failed.result).errors
        assertEquals(MAX_RESULT_ERRORS, errors.size)
        assertEquals(PRESENTER_WARNING_MESSAGE, errors.first())
        assertEquals("terminal error 254", errors.last())
        assertFalse("terminal error 255" in errors)
    }

    @Test
    fun `last-resort failure carries a message-free exception digest in the fault`() {
        val harness =
            harness(
                videoRunFailure = IllegalStateException("secret /storage/emulated/0/episode.mkv"),
            )

        runBlocking { harness.repository.startVideo(INPUT) }

        val failed =
            awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Failed
        val message = failed.failure.message
        assertTrue(message, "IllegalStateException" in message)
        assertFalse(message, "secret" in message)
        assertFalse(message, "episode.mkv" in message)
    }

    @Test
    fun `python fault id reaches the failure state without changing its message`() {
        val harness = harness(raisedFailure = true)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(curating.request.runId, curating.request.requestId, emptyList())
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        val failed = awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Failed
        assertEquals("Mining failed", failed.failure.message)
        assertEquals(TERMINAL_FAULT_ID, failed.failure.faultId)
        // The engine's terminal code, kept beside the localized message it cannot replace.
        assertEquals("engine_error", failed.failure.diagnostic)
    }

    @Test
    fun `a Kotlin fault wins the message but keeps the Python fault id`() {
        val harness = harness(raisedFailure = true, fallbackState = ReleaseState.DEFERRED)

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating = awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(curating.request.runId, curating.request.requestId, emptyList())
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        val failed = awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Failed
        assertEquals("Anki cleanup remained incomplete", failed.failure.message)
        assertEquals(TERMINAL_FAULT_ID, failed.failure.faultId)
        // The Kotlin fault owns the message, so it owns the code too. This site has no code of its
        // own, and inheriting the engine's would claim a Python origin the failure does not have.
        assertNull(failed.failure.diagnostic)
    }

    private fun harness(
        foregroundFailure: ForegroundStartFailure? = null,
        mismatchedTerminal: Boolean = false,
        fallbackState: ReleaseState = ReleaseState.ABSENT,
        releases: MutableList<String> = Collections.synchronizedList(mutableListOf()),
        blockRegistration: Boolean = false,
        pagedCuration: Boolean = false,
        firstPageOverLimit: Boolean = false,
        presenterWarning: String? = null,
        progressError: String? = null,
        terminalErrorCount: Int = 0,
        videoRunFailure: RuntimeException? = null,
        raisedFailure: Boolean = false,
        raisedFailureCode: String = "engine_error",
        ankiFailure: RuntimeException? = null,
        pendingForegroundStart: Boolean = false,
        pauseAfterTerminalCallback: Boolean = false,
        cancelFailuresBeforeSuccess: Int = 0,
        pauseCancellationUntilTerminal: Boolean = false,
        rejectControlTasks: Boolean = false,
        interruptionStore: MiningRunInterruptionStore = NoOpMiningRunInterruptionStore,
        tokenizerResourceProvider: InstalledTokenizerResourceProvider =
            InstalledTokenizerResourceProvider {
                InstalledTokenizerResource(
                    File("/tmp/test-unidic"),
                    TOKENIZER_RESOURCE_ID,
                    TOKENIZER_SHA,
                )
            },
        runtimeWorkCoordinator: RuntimeWorkCoordinator = RuntimeWorkCoordinator(),
        configSnapshotResolver: MiningConfigSnapshotResolver =
            MiningConfigSnapshotResolver { MiningConfigSnapshot(emptyMap(), false) },
        copyProgress: List<SafCopyProgress> = emptyList(),
        lane: MiningLane = MiningLane.VIDEO,
        wordAudioFactory: SentenceAudioSynthesizerFactory? = null,
        wordAudioRequest: String? = null,
    ): Harness {
        val runExecutor = Executors.newSingleThreadExecutor().also(executors::add)
        val runTaskCompleted = CountDownLatch(1)
        val controlExecutor = Executors.newSingleThreadExecutor().also(executors::add)
        val controlFailure = AtomicReference<Throwable?>()
        val controlTaskCompleted = CountDownLatch(1)
        val bridge =
            FakePyBridge(
                mismatchedTerminal = mismatchedTerminal,
                blockRegistration = blockRegistration,
                pagedCuration = pagedCuration,
                firstPageOverLimit = firstPageOverLimit,
                presenterWarning = presenterWarning,
                progressError = progressError,
                terminalErrorCount = terminalErrorCount,
                videoRunFailure = videoRunFailure,
                raisedFailure = raisedFailure,
                raisedFailureCode = raisedFailureCode,
                pauseAfterTerminalCallback = pauseAfterTerminalCallback,
                cancelFailuresBeforeSuccess = cancelFailuresBeforeSuccess,
                pauseCancellationUntilTerminal = pauseCancellationUntilTerminal,
                wordAudioRequest = wordAudioRequest,
            )
        val anki = FakeAnkiCallbacks(fallbackState, ankiFailure)
        val foreground = FakeForegroundStarter(foregroundFailure, pendingForegroundStart)
        val inputOwner = FakeInputOwner(foreground.startCount, copyProgress)
        val repository =
            BridgeMiningRepository(
                pyBridge = bridge,
                anki = anki,
                inputOwnerFactory =
                    object : MiningInputOwnerFactory {
                        override fun create(): MiningInputOwner = inputOwner

                        override fun create(
                            cancellation: AnkiCancellation,
                            progressListener: SafCopyProgressListener,
                        ): MiningInputOwner {
                            inputOwner.progressListener = progressListener
                            return inputOwner
                        }
                    },
                tokenizerResourceProvider = tokenizerResourceProvider,
                runtimePaths = MiningRuntimePaths(File("/tmp/cache"), File("/tmp/native")),
                sourceGrantReleaser = SourceGrantReleaser(releases::add),
                foregroundStarter = foreground,
                runExecutor =
                    MiningTaskExecutor { task ->
                        runExecutor.execute {
                            try {
                                task()
                            } finally {
                                runTaskCompleted.countDown()
                            }
                        }
                    },
                controlExecutor =
                    if (rejectControlTasks) {
                        MiningTaskExecutor { throw IllegalStateException("test control rejection") }
                    } else {
                        MiningTaskExecutor { task ->
                            controlExecutor.execute {
                                try {
                                    task()
                                } catch (failure: Throwable) {
                                    controlFailure.compareAndSet(null, failure)
                                } finally {
                                    controlTaskCompleted.countDown()
                                }
                            }
                        }
                    },
                runtimeWorkCoordinator = runtimeWorkCoordinator,
                configSnapshotResolver = configSnapshotResolver,
                strings = testStringResourceResolver,
                foregroundStartTimeoutSeconds = 2,
                interruptionStore = interruptionStore,
                lane = lane,
                wordAudioSynthesizerFactory = wordAudioFactory,
            )
        return Harness(
            repository,
            bridge,
            anki,
            inputOwner,
            foreground,
            controlFailure,
            controlTaskCompleted,
            runTaskCompleted,
        )
    }

    @Test
    fun `a run whose chain names the device voice speaks its words through it`() {
        val audio =
            File(java.nio.file.Files.createTempDirectory("word-tts").toFile(), "android_tts_v1_${"d".repeat(64)}.wav")
                .apply { writeBytes(byteArrayOf(1, 2)) }
        val spoken = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val closed = AtomicBoolean()
        val opened = AtomicInteger()
        val synthesizer =
            object : SentenceAudioSynthesizer {
                override fun synthesize(
                    sentence: String,
                    cancellationCheck: () -> Boolean,
                ): SentenceAudioSynthesis = error("word audio names its language")

                override fun synthesize(
                    sentence: String,
                    language: String,
                    cancellationCheck: () -> Boolean,
                ): SentenceAudioSynthesis {
                    spoken += sentence to language
                    return SentenceAudioSynthesis.ready(audio)
                }

                override fun close() {
                    closed.set(true)
                }
            }
        val harness =
            harness(
                configSnapshotResolver = MiningConfigSnapshotResolver { DEVICE_VOICE_SNAPSHOT },
                wordAudioFactory =
                    SentenceAudioSynthesizerFactory {
                        opened.incrementAndGet()
                        synthesizer
                    },
                wordAudioRequest = WORD_AUDIO_REQUEST,
            )

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(curating.request.runId, curating.request.requestId, FIRST_SELECTION)
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Success)
        assertEquals(1, opened.get())
        assertEquals(listOf("ספר" to "he"), spoken.toList())
        assertTrue(requireNotNull(harness.bridge.wordAudioResult.get()).contains("\"outcome\":\"ready\""))
        assertTrue(closed.get())
    }

    @Test
    fun `a run without the device voice opens none and refuses the callback`() {
        val opened = AtomicInteger()
        val harness =
            harness(
                wordAudioFactory =
                    SentenceAudioSynthesizerFactory {
                        opened.incrementAndGet()
                        error("no device voice in this run")
                    },
                wordAudioRequest = WORD_AUDIO_REQUEST,
            )

        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(curating.request.runId, curating.request.requestId, FIRST_SELECTION)
        }
        assertTrue(harness.bridge.curationSubmitted.await(2, TimeUnit.SECONDS))
        harness.bridge.allowTerminal.countDown()

        assertTrue(awaitState(harness.repository, MiningRunState::isTerminal) is MiningRunState.Failed)
        assertEquals(0, opened.get())
    }

    private fun foregroundFailure(
        failure: ForegroundStartFailure,
    ): Pair<Harness, MiningRunState.Failed> {
        val harness = harness(foregroundFailure = failure)
        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        harness.bridge.allowTerminal.countDown()
        val failed =
            awaitState(harness.repository, MiningRunState::isTerminal) as MiningRunState.Failed
        return harness to failed
    }

    /** Record heads from `c=` onward: the timestamp, level and run id are not what these assert. */
    private fun recordsFor(op: String): List<String> =
        recorded.records
            .map { it.substringBefore('\n') }
            .filter { it.contains(op) }
            .map { it.substring(it.indexOf("c=")) }

    /** Drive a run past curation so the engine progress callbacks land on a Running state. */
    private fun runToRunning(harness: Harness): EngineCallbacks {
        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as MiningRunState.Curating
        runBlocking {
            harness.repository.confirmCuration(
                curating.request.runId,
                curating.request.requestId,
                FIRST_SELECTION,
            )
        }
        awaitState(harness.repository) { it is MiningRunState.Running }
        return requireNotNull(harness.bridge.runCallbacks)
    }

    /** Start a run and cancel it out again, so the lane is proven usable and leaves no record. */
    private fun runVideoToTerminal(harness: Harness) {
        runBlocking { harness.repository.startVideo(INPUT) }
        val curating =
            awaitState(harness.repository) { it is MiningRunState.Curating } as
                MiningRunState.Curating
        runBlocking { harness.repository.cancel(curating.request.runId) }
        harness.bridge.allowTerminal.countDown()
        awaitState(harness.repository, MiningRunState::isTerminal)
    }

    private fun awaitState(
        repository: MiningRepository,
        predicate: (MiningRunState) -> Boolean,
    ): MiningRunState {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            val state = repository.state.value
            if (predicate(state)) return state
            Thread.sleep(5)
        }
        throw AssertionError("Timed out waiting for repository state; current=${repository.state.value}")
    }

    private fun awaitWorkerCompletion(harness: Harness) {
        assertTrue(
            "run worker did not complete after terminal state publication",
            harness.runTaskCompleted.await(2, TimeUnit.SECONDS),
        )
    }

    private data class Harness(
        val repository: BridgeMiningRepository,
        val bridge: FakePyBridge,
        val anki: FakeAnkiCallbacks,
        val inputOwner: FakeInputOwner,
        val foreground: FakeForegroundStarter,
        val controlFailure: AtomicReference<Throwable?>,
        val controlTaskCompleted: CountDownLatch,
        val runTaskCompleted: CountDownLatch,
    )

    private class FakeInputOwner(
        private val foregroundStarts: AtomicInteger? = null,
        private val copyProgress: List<SafCopyProgress> = emptyList(),
    ) : MiningInputOwner {
        val closeCount = AtomicInteger()
        val openCount = AtomicInteger()
        val foregroundStartsAtOpen = AtomicInteger(-1)
        var progressListener: SafCopyProgressListener = SafCopyProgressListener.NONE

        override fun openVideo(source: MiningSource): String {
            openCount.incrementAndGet()
            foregroundStartsAtOpen.set(foregroundStarts?.get() ?: -1)
            copyProgress.forEach(progressListener::onProgress)
            return "/tmp/video.mkv"
        }

        val materializedSubtitles: MutableList<MiningSource> = Collections.synchronizedList(mutableListOf())

        override fun materializeSubtitle(source: MiningSource): String {
            materializedSubtitles += source
            return if (source == TRANSLATION) "/tmp/translation.srt" else "/tmp/subtitle.srt"
        }

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class FakeAnkiCallbacks(
        private val fallbackState: ReleaseState,
        private val failure: RuntimeException? = null,
    ) : CoordinatorAnkiCallbacks {
        var cancellation: AnkiCancellation? = null
        val fallbackRuns = Collections.synchronizedList(mutableListOf<String>())

        override fun registerRun(
            runId: String,
            cancellation: AnkiCancellation,
        ): Boolean {
            assertEquals(RUN_ID, runId)
            this.cancellation = cancellation
            return true
        }

        override fun verifyTarget(rawRequest: String): String = throw (failure ?: error("not called"))

        override fun scanFirstFields(rawRequest: String): String = error("not called")

        override fun storeMedia(rawRequest: String): String = error("not called")

        override fun createNotes(rawRequest: String): String = error("not called")

        override fun releaseRunState(rawRequest: String): String = error("not called")

        override fun releaseRunStateFallback(runId: String): ReleaseState {
            fallbackRuns += runId
            return fallbackState
        }
    }

    private enum class ForegroundStartFailure {
        ABANDONED,
        EXECUTION,
        TIMEOUT,
        INTERRUPTION,
    }

    private class FakeForegroundStarter(
        private val failure: ForegroundStartFailure?,
        private val pending: Boolean = false,
    ) : MiningForegroundStarter {
        val startCount = AtomicInteger()
        val lease = FakeForegroundLease()
        val started = CountDownLatch(1)
        val future = CompletableFuture<MiningForegroundLease>()
        val cancelObservedInterrupt = AtomicBoolean()
        val startedRunIds = CopyOnWriteArrayList<String>()
        private val listener = AtomicReference<MiningForegroundSessionListener?>()

        override fun startSession(
            runId: String,
            generation: Long,
            listener: MiningForegroundSessionListener,
        ): CompletableFuture<MiningForegroundLease> {
            startCount.incrementAndGet()
            startedRunIds += runId
            this.listener.set(listener)
            started.countDown()
            when (failure) {
                ForegroundStartFailure.ABANDONED -> {
                    val identity =
                        MiningForegroundSessionIdentity(
                            runId,
                            generation,
                            "00000000-0000-0000-0000-000000000001",
                        )
                    val registry =
                        ForegroundSessionRegistry(
                            java.util.concurrent.Executor { command -> command.run() },
                        )
                    val registration = registry.register(identity, listener)
                    check(!registry.cancelAbandonedStart(identity))
                    @Suppress("UNCHECKED_CAST")
                    return registration.started as CompletableFuture<MiningForegroundLease>
                }

                ForegroundStartFailure.EXECUTION -> {
                    return CompletableFuture<MiningForegroundLease>().also {
                        it.completeExceptionally(IllegalStateException("test promotion failure"))
                    }
                }

                ForegroundStartFailure.TIMEOUT ->
                    return ThrowingForegroundFuture(
                        java.util.concurrent.TimeoutException("test promotion timeout"),
                        cancelObservedInterrupt,
                    )

                ForegroundStartFailure.INTERRUPTION ->
                    return ThrowingForegroundFuture(
                        InterruptedException("test promotion interruption"),
                        cancelObservedInterrupt,
                    )

                null -> Unit
            }
            lease.sessionIdentity =
                MiningForegroundSessionIdentity(
                    runId,
                    generation,
                    "00000000-0000-0000-0000-000000000001",
                )
            if (pending) return future
            return CompletableFuture.completedFuture(lease)
        }

        fun cancel(reason: MiningForegroundCancellationReason) {
            requireNotNull(listener.get()).onCancellationRequested(lease.identity, reason)
        }
    }

    private class ThrowingForegroundFuture(
        private val failure: Exception,
        private val cancelObservedInterrupt: AtomicBoolean,
    ) : CompletableFuture<MiningForegroundLease>() {
        override fun get(
            timeout: Long,
            unit: TimeUnit,
        ): MiningForegroundLease = throw failure

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            cancelObservedInterrupt.set(Thread.currentThread().isInterrupted)
            return super.cancel(mayInterruptIfRunning)
        }
    }

    private class FakeForegroundLease : MiningForegroundLease {
        lateinit var sessionIdentity: MiningForegroundSessionIdentity
        override val identity: MiningForegroundSessionIdentity
            get() = sessionIdentity
        val closeCount = AtomicInteger()
        val published = CopyOnWriteArrayList<MiningForegroundProgress>()

        /** True for a park, false for a resume, in call order. */
        val cpuWakeEvents = CopyOnWriteArrayList<Boolean>()

        override fun updateProgress(progress: MiningForegroundProgress): Boolean {
            published += progress
            return true
        }

        override fun parkCpuWake(): Boolean {
            cpuWakeEvents += true
            return true
        }

        override fun resumeCpuWake(): Boolean {
            cpuWakeEvents += false
            return true
        }

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class FakeMiningRunInterruptionStore(
        private var failCompletions: Int = 0,
        private var invalidRecord: Boolean = false,
        durableRecord: InterruptedMiningRun? = null,
    ) : MiningRunInterruptionStore {
        private var current: InterruptedMiningRun? = durableRecord
        private var startup: StartupInterruption = sample()
        val beganKinds = CopyOnWriteArrayList<MiningRunKind>()
        val registeredKinds = CopyOnWriteArrayList<MiningRunKind>()
        val completedKinds = CopyOnWriteArrayList<MiningRunKind>()

        fun hasBlockedRecord(): Boolean = current != null || invalidRecord

        /** Re-sample the durable state the way a fresh process would. */
        fun simulateProcessRestart() {
            startup = sample()
        }

        override fun startupInterruption(): StartupInterruption = startup

        override fun clearUnrecognizedRecord(): Boolean {
            if (current != null) return true
            invalidRecord = false
            startup = StartupInterruption.None
            return true
        }

        override fun begin(
            kind: MiningRunKind,
            ownerId: String,
        ): Boolean {
            beganKinds += kind
            if (hasBlockedRecord()) return false
            current = InterruptedMiningRun(kind, ownerId, runId = null)
            startup = StartupInterruption.None
            return true
        }

        override fun registered(
            kind: MiningRunKind,
            ownerId: String,
            runId: String,
        ): Boolean {
            registeredKinds += kind
            if (current != InterruptedMiningRun(kind, ownerId, runId = null)) return false
            current = InterruptedMiningRun(kind, ownerId, runId)
            return true
        }

        override fun complete(
            kind: MiningRunKind,
            ownerId: String,
        ): Boolean {
            completedKinds += kind
            if (failCompletions > 0) {
                failCompletions -= 1
                return false
            }
            val active = current
            if (active == null && invalidRecord) return false
            if (active != null && (active.kind == kind && active.ownerId == ownerId)) {
                current = null
            }
            // Anything else is already gone: the other lane cleared it, or a later run replaced it.
            startup = StartupInterruption.None
            return true
        }

        private fun sample(): StartupInterruption {
            val record = current
            return when {
                record != null -> StartupInterruption.Interrupted(record)
                invalidRecord -> StartupInterruption.Unrecognized
                else -> StartupInterruption.None
            }
        }
    }

    private class FakePyBridge(
        private val mismatchedTerminal: Boolean,
        blockRegistration: Boolean = false,
        private val pagedCuration: Boolean = false,
        private val firstPageOverLimit: Boolean = false,
        private val presenterWarning: String? = null,
        private val progressError: String? = null,
        private val terminalErrorCount: Int = 0,
        private val videoRunFailure: RuntimeException? = null,
        private val raisedFailure: Boolean = false,
        private val raisedFailureCode: String = "engine_error",
        private val pauseAfterTerminalCallback: Boolean = false,
        private val cancelFailuresBeforeSuccess: Int = 0,
        private val pauseCancellationUntilTerminal: Boolean = false,
        private val wordAudioRequest: String? = null,
    ) : PyBridge {
        val videoRuns = AtomicInteger()
        val wordAudioResult = AtomicReference<String?>()
        val videoRequest = AtomicReference<VideoMiningWireRequest?>()
        val curationSubmitted = CountDownLatch(1)
        val intermediateCurationSubmitted = CountDownLatch(1)
        val cancellationSubmitted = CountDownLatch(1)
        val allowTerminal = CountDownLatch(1)
        val registrationReached = CountDownLatch(1)
        val allowRegistration = CountDownLatch(if (blockRegistration) 1 else 0)
        val terminalCallbackDelivered = CountDownLatch(if (pauseAfterTerminalCallback) 1 else 0)
        val allowDispatchReturn = CountDownLatch(if (pauseAfterTerminalCallback) 1 else 0)
        val cancellationDispatchReached =
            CountDownLatch(if (pauseCancellationUntilTerminal) 1 else 0)
        val localCancellationObserved = CountDownLatch(1)
        val cancellationAttempts = AtomicInteger()
        private val terminalDelivered = AtomicBoolean()
        private val cancelled = AtomicBoolean()
        @Volatile
        var runCallbacks: EngineCallbacks? = null
        @Volatile
        var selection: List<CurationSelection>? = null

        override fun dispatch(
            rawRequest: String,
            callbacks: EngineCallbacks?,
        ): String =
            when (val request = BridgeJsonCodec.decode(rawRequest)) {
                is BridgeMessage.TokenizerConfigure ->
                    BridgeJsonCodec.encodeTokenizerReady(
                        TokenizerIdentity(
                            dicDir = request.configuration.dicDir,
                            resourceId = request.configuration.resourceId,
                            treeSha256 = request.configuration.treeSha256,
                            backend = request.configuration.backend,
                            fileCount = 6,
                            totalBytes = 1024,
                        ),
                    )
                is BridgeMessage.LanguageProfilesRequest -> LANGUAGE_PROFILES_RESULT
                is BridgeMessage.VideoRun -> {
                    videoRunFailure?.let { throw it }
                    runVideo(request.request, requireNotNull(callbacks))
                }
                is BridgeMessage.CurationResponse -> {
                    selection = request.selection
                    curationSubmitted.countDown()
                    CURATION_ACCEPTED
                }
                is BridgeMessage.CurationPageResponse -> {
                    selection = request.selection
                    if (firstPageOverLimit) {
                        curationSubmitted.countDown()
                        CURATION_PAGE_1_ENDED
                    } else if (request.pageIndex == 0L) {
                        requireNotNull(runCallbacks).onCurationNeeded(CURATION_PAGE_2_REQUEST)
                        intermediateCurationSubmitted.countDown()
                        CURATION_PAGE_1_ACCEPTED
                    } else {
                        curationSubmitted.countDown()
                        CURATION_PAGE_2_ACCEPTED
                    }
                }
                is BridgeMessage.JobCancel -> {
                    val attempt = cancellationAttempts.incrementAndGet()
                    cancellationDispatchReached.countDown()
                    if (pauseCancellationUntilTerminal) {
                        check(waitUntil(3, TimeUnit.SECONDS) { terminalDelivered.get() })
                    }
                    if (attempt <= cancelFailuresBeforeSuccess) {
                        throw IllegalStateException("test cancellation transport failure")
                    }
                    if (terminalDelivered.get()) {
                        NO_ACTIVE_JOB
                    } else {
                        cancelled.set(true)
                        cancellationSubmitted.countDown()
                        JOB_CANCELLED
                    }
                }
                else -> error("Unexpected request: $request")
            }

        private fun runVideo(
            request: VideoMiningWireRequest,
            callbacks: EngineCallbacks,
        ): String {
            runCallbacks = callbacks
            videoRequest.set(request)
            videoRuns.incrementAndGet()
            registrationReached.countDown()
            check(allowRegistration.await(3, TimeUnit.SECONDS))
            BridgeJsonCodec.decode(callbacks.registerJob(JOB_REGISTRATION), expectedRunId = RUN_ID)
            callbacks.onStart(PROGRESS_START)
            presenterWarning?.let {
                callbacks.onPresenterEvent(
                    PRESENTER_WARNING.replace(PRESENTER_WARNING_PLACEHOLDER, it),
                )
            }
            callbacks.onCurationNeeded(if (pagedCuration) CURATION_PAGE_1_REQUEST else CURATION_REQUEST)
            while (curationSubmitted.count > 0 && cancellationSubmitted.count > 0) {
                if (callbacks.cancellationRequested()) {
                    cancelled.set(true)
                    localCancellationObserved.countDown()
                    break
                }
                Thread.sleep(2)
            }
            check(allowTerminal.await(3, TimeUnit.SECONDS))
            if (cancelled.get()) {
                callbacks.onComplete(CANCELLED_TERMINAL)
                return CANCELLED_TERMINAL
            }
            // Phase 3: the device voice speaking one word through the run's callbacks.
            wordAudioRequest?.let { wordAudioResult.set(callbacks.synthesizeSentenceAudio(it)) }
            progressError?.let { callbacks.onError(it) }
            val terminal = terminalPayload()
            val callbackTerminal =
                if (mismatchedTerminal) {
                    terminal.replace("\"elapsedTime\":1.0", "\"elapsedTime\":2.0")
                } else {
                    terminal
                }
            if (terminalErrorCount > 0 || raisedFailure || firstPageOverLimit) {
                callbacks.onError(callbackTerminal)
            } else {
                callbacks.onComplete(callbackTerminal)
            }
            terminalDelivered.set(true)
            terminalCallbackDelivered.countDown()
            check(allowDispatchReturn.await(3, TimeUnit.SECONDS))
            return terminal
        }

        private fun terminalPayload(): String {
            if (firstPageOverLimit) return OVER_LIMIT_TERMINAL
            if (raisedFailure) {
                return RAISED_FAILURE_TERMINAL
                    .replace("\"code\":\"engine_error\"", "\"code\":\"$raisedFailureCode\"")
            }
            if (terminalErrorCount == 0) return SUCCESS_TERMINAL
            val errors =
                (0 until terminalErrorCount).joinToString(prefix = "[", postfix = "]") {
                    "\"terminal error $it\""
                }
            return SUCCESS_TERMINAL
                .replace("\"outcome\":\"success\"", "\"outcome\":\"failed\"")
                .replace("\"errors\":[]", "\"errors\":$errors")
                .replace(
                    "\"error\":null",
                    "\"error\":{\"code\":\"processing_failed\",\"message\":\"Processing failed\"}",
                )
        }
    }

    private companion object {
        val DEVICE_VOICE_SNAPSHOT =
            MiningConfigSnapshot(
                mapOf(
                    "language" to BridgeJsonValue.Text("he"),
                    "anki_fields" to
                        BridgeJsonValue.ObjectValue(mapOf("expression_audio" to BridgeJsonValue.Text("WordAudio"))),
                    "expression_audio_chain" to
                        BridgeJsonValue.ArrayValue(
                            listOf(BridgeJsonValue.ObjectValue(mapOf("kind" to BridgeJsonValue.Text("android_tts")))),
                        ),
                ),
                false,
            )
        val WORD_AUDIO_REQUEST =
            "{\"schemaVersion\":1,\"type\":\"tts.sentence.request\",\"payload\":{" +
                "\"runId\":\"run_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\"," +
                "\"requestId\":\"tts_${"0".repeat(32)}\",\"sentence\":\"ספר\",\"language\":\"he\"}}"
        const val RUN_ID = "run_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val REQUEST_ID = "curation_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val CANDIDATE_ID = "candidate_cccccccccccccccccccccccccccccccc"
        const val SENTENCE_ID = "sentence_dddddddddddddddddddddddddddddddd"
        const val NEXT_CANDIDATE_ID = "candidate_eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
        const val NEXT_SENTENCE_ID = "sentence_ffffffffffffffffffffffffffffffff"
        const val TOKENIZER_RESOURCE_ID = "unidic-lite-1"
        const val TOKENIZER_SHA = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
        const val MAX_RESULT_ERRORS = 256
        const val PRESENTER_WARNING_MESSAGE = "Offline sentence audio is unavailable"
        const val NO_DEFINITION_WARNING = "Skipped 2 words with no definition found: 本好き, 編み"
        const val RECEIPT_WARNING = "3 word(s) have more than one reading — the parsed reading was kept."
        const val PRESENTER_WARNING_PLACEHOLDER = "__WARNING__"
        val FIRST_SELECTION = listOf(CurationSelection(CANDIDATE_ID, SENTENCE_ID))

        /** A crash in the reading lane leaves this behind for the video lane to find. */
        val READING_INTERRUPTION =
            InterruptedMiningRun(
                MiningRunKind.READING,
                ownerId = "cancel_11111111111111111111111111111111",
                runId = "run_22222222222222222222222222222222",
            )
        val VIDEO_INTERRUPTION =
            InterruptedMiningRun(
                MiningRunKind.VIDEO,
                ownerId = "cancel_33333333333333333333333333333333",
                runId = "run_44444444444444444444444444444444",
            )
        val INPUT =
            VideoMiningInput(
                video = MiningSource("content://test/video", "episode.mkv"),
                subtitle = MiningSource("content://test/subtitle", "episode.srt"),
            )
        val TRANSLATION = MiningSource("content://test/translation", "episode.en.srt")
        val JOB_REGISTRATION =
            """{"schemaVersion":1,"type":"job.registration.request","payload":{"runId":"$RUN_ID"}}"""
        val PROGRESS_START =
            """{"schemaVersion":1,"type":"progress.start","payload":{"runId":"$RUN_ID","total":3,"description":"Preparing curation"}}"""
        val PROGRESS_STAGE =
            """{"schemaVersion":1,"type":"progress.stage","payload":{"runId":"$RUN_ID","index":2,"total":5,"name":"Extracting media"}}"""
        val PROGRESS_STAGE_START =
            """{"schemaVersion":1,"type":"progress.start","payload":{"runId":"$RUN_ID","total":10,"description":"Extracting media"}}"""
        val PROGRESS_STAGE_UPDATE =
            """{"schemaVersion":1,"type":"progress.update","payload":{"runId":"$RUN_ID","current":5,"description":"Extracting media: 猫"}}"""
        val PROGRESS_STAGE_OVERRUN =
            """{"schemaVersion":1,"type":"progress.update","payload":{"runId":"$RUN_ID","current":12,"description":"Extracting media: 猫"}}"""
        val PROGRESS_STAGE_FIRST =
            """{"schemaVersion":1,"type":"progress.stage","payload":{"runId":"$RUN_ID","index":1,"total":5,"name":"Reading subtitles"}}"""
        val PROGRESS_STAGE_THIRD =
            """{"schemaVersion":1,"type":"progress.stage","payload":{"runId":"$RUN_ID","index":3,"total":5,"name":"Building media"}}"""
        val PROGRESS_STAGE_LAST =
            """{"schemaVersion":1,"type":"progress.stage","payload":{"runId":"$RUN_ID","index":5,"total":5,"name":"Creating notes"}}"""

        /** Stage 3 counts media extraction, then audio: two cycles, one band. */
        val PROGRESS_THIRD_CYCLE_START =
            """{"schemaVersion":1,"type":"progress.start","payload":{"runId":"$RUN_ID","total":40,"description":"Extracting media"}}"""
        val PROGRESS_THIRD_CYCLE_DONE =
            """{"schemaVersion":1,"type":"progress.update","payload":{"runId":"$RUN_ID","current":40,"description":"Extracting media"}}"""
        val PROGRESS_THIRD_CYCLE_RESTART =
            """{"schemaVersion":1,"type":"progress.start","payload":{"runId":"$RUN_ID","total":10,"description":"Fetching audio"}}"""
        val PROGRESS_THIRD_CYCLE_RESTART_UPDATE =
            """{"schemaVersion":1,"type":"progress.update","payload":{"runId":"$RUN_ID","current":2,"description":"Fetching audio"}}"""
        val PROGRESS_COMPLETE =
            """{"schemaVersion":1,"type":"progress.complete","payload":{"runId":"$RUN_ID"}}"""

        /** Whole-run fractions are composed from float bands; compare them with a tolerance. */
        const val FRACTION_DELTA = 1e-6f
        const val MINED_TERM = "猫"
        const val ANKI_VERIFY_REQUEST =
            """{"schemaVersion":1,"type":"anki.verify.request","payload":{}}"""

        /** Shaped like a real phase-4 event: the engine names the term it just looked up. */
        val HOSTILE_PROGRESS =
            """{"schemaVersion":1,"type":"progress.update","payload":{"runId":"$RUN_ID","current":2,"description":"Definition found: $MINED_TERM"}}"""
        val PRESENTER_WARNING =
            """{"schemaVersion":1,"type":"presenter.event","payload":{"runId":"$RUN_ID","kind":"warning","message":"$PRESENTER_WARNING_PLACEHOLDER"}}"""
        val PROGRESS_ERROR =
            """{"schemaVersion":1,"type":"progress.error","payload":{"runId":"$RUN_ID","description":"猫","message":"Audio extraction failed"}}"""
        val CURATION_REQUEST =
            """{"schemaVersion":1,"type":"curation.request","payload":{"runId":"$RUN_ID","requestId":"$REQUEST_ID","audioIndex":null,"candidates":[{"candidateId":"$CANDIDATE_ID","minedForm":"猫","surface":"猫","lemma":"猫","reading":"ネコ","expressionReading":"ねこ","partOfSpeech":null,"frequencyRank":12,"occurrenceCount":1,"defaultSentenceId":"$SENTENCE_ID","sentences":[{"sentenceId":"$SENTENCE_ID","sentence":"猫だ。","sentenceFurigana":"猫[ねこ]だ。","sentenceReading":"ねこだ。","startTime":1.0,"endTime":2.0,"duration":1.0}]}]}}"""
        val CURATION_PAGE_1_REQUEST =
            """{"schemaVersion":1,"type":"curation.page.request","payload":{"runId":"$RUN_ID","requestId":"$REQUEST_ID","audioIndex":null,"pageIndex":0,"pageCount":2,"candidateStart":0,"totalCandidates":2,"candidates":[{"candidateId":"$CANDIDATE_ID","minedForm":"猫","surface":"猫","lemma":"猫","reading":"ネコ","expressionReading":"ねこ","partOfSpeech":null,"frequencyRank":12,"occurrenceCount":1,"defaultSentenceId":"$SENTENCE_ID","sentences":[{"sentenceId":"$SENTENCE_ID","sentence":"猫だ。","sentenceFurigana":"猫[ねこ]だ。","sentenceReading":"ねこだ。","startTime":1.0,"endTime":2.0,"duration":1.0}]}]}}"""
        val CURATION_PAGE_2_REQUEST =
            """{"schemaVersion":1,"type":"curation.page.request","payload":{"runId":"$RUN_ID","requestId":"$REQUEST_ID","audioIndex":null,"pageIndex":1,"pageCount":2,"candidateStart":1,"totalCandidates":2,"candidates":[{"candidateId":"$NEXT_CANDIDATE_ID","minedForm":"犬","surface":"犬","lemma":"犬","reading":"イヌ","expressionReading":"いぬ","partOfSpeech":null,"frequencyRank":13,"occurrenceCount":1,"defaultSentenceId":"$NEXT_SENTENCE_ID","sentences":[{"sentenceId":"$NEXT_SENTENCE_ID","sentence":"犬だ。","sentenceFurigana":"犬[いぬ]だ。","sentenceReading":"いぬだ。","startTime":2.0,"endTime":3.0,"duration":1.0}]}]}}"""
        val CURATION_ACCEPTED =
            """{"schemaVersion":1,"type":"curation.accepted","payload":{"runId":"$RUN_ID","requestId":"$REQUEST_ID"}}"""
        val CURATION_PAGE_1_ACCEPTED =
            """{"schemaVersion":1,"type":"curation.page.accepted","payload":{"runId":"$RUN_ID","requestId":"$REQUEST_ID","pageIndex":0,"finalPage":false}}"""
        /** Python ended curation at page 0: jobs.py answers finalPage when its gate has failed. */
        val CURATION_PAGE_1_ENDED =
            """{"schemaVersion":1,"type":"curation.page.accepted","payload":{"runId":"$RUN_ID","requestId":"$REQUEST_ID","pageIndex":0,"finalPage":true}}"""
        val CURATION_PAGE_2_ACCEPTED =
            """{"schemaVersion":1,"type":"curation.page.accepted","payload":{"runId":"$RUN_ID","requestId":"$REQUEST_ID","pageIndex":1,"finalPage":true}}"""
        val JOB_CANCELLED =
            """{"schemaVersion":1,"type":"job.cancelled","payload":{"runId":"$RUN_ID","newlyCancelled":true}}"""
        val NO_ACTIVE_JOB =
            """{"schemaVersion":1,"type":"bridge.error","payload":{"code":"no_active_job","message":"There is no active Python mining job","requestType":"job.cancel"}}"""
        val SUCCESS_TERMINAL =
            """{"schemaVersion":1,"type":"mining.terminal","payload":{"runId":"$RUN_ID","outcome":"success","result":{"totalWordsFound":1,"newWordsFound":0,"cardsCreated":0,"errors":[],"elapsedTime":1.0,"comprehensionPercentage":100.0,"cardIds":[],"videoFile":"episode.mkv","subtitleFile":"episode.srt","minedForms":[],"minedFormsLanguage":"ja","ankiWriteState":"no_note_write","failureIsTransient":false,"notMined":[{"reason":"known","forms":["犬"]}]},"error":null}}"""
        val CANCELLED_TERMINAL =
            """{"schemaVersion":1,"type":"mining.terminal","payload":{"runId":"$RUN_ID","outcome":"cancelled","result":null,"error":{"code":"cancelled","message":"Mining was cancelled"}}}"""
        val OVER_LIMIT_TERMINAL =
            """{"schemaVersion":1,"type":"mining.terminal","payload":{"runId":"$RUN_ID","outcome":"failed","result":null,"error":{"code":"create_call_too_large","message":"The create call contains too many source cards"}}}"""
        const val TERMINAL_FAULT_ID = "f0123abcd"
        /** What `language.profiles` answers on the runtime lane for ja and he, verbatim. */
        val LANGUAGE_PROFILES_RESULT =
            """{"schemaVersion":1,"type":"language.profiles.result","payload":{"profiles":[{"code":"ja","displayName":"日本語","englishName":"Japanese","unavailableReason":null,"scriptVariants":[],"contentDirection":"ltr","contentLanguage":"ja","speechLanguage":"ja","audioTrackCodes":["ja","japanese","jp","jpn"],"capabilities":["deinflection","furigana","kana_filters","manga_ocr","name_wordsets","note_presets","pitch","video_ocr"],"requiresUnidic":true,"scopedDefaults":{"dictionary_chain":[{"kind":"indexed","dict_id":"jmdict-english","enabled":true}],"frequency_chain":[],"pitch_chain":[],"expression_audio_chain":[],"allowed_pos":["名詞","動詞","形容詞","副詞","形状詞","代名詞"],"excluded_subtypes":["非自立","数詞","接尾","助動詞","接頭","固有名詞"],"excluded_wordsets":["surnames","given-names","place-names","org-product"],"exclude_hiragana_only_words":false,"exclude_katakana_only_words":false,"known_words_match_kana_variants":true,"anki_fields":{"word":"Expression","sentence":"Sentence","definition":"MainDefinition","glossary":"","picture":"Picture","audio":"SentenceAudio","expression_furigana":"ExpressionFurigana","expression_reading":"","sentence_furigana":"SentenceFurigana","sentence_reading":"","pitch_position":"","pitch_category":"","pitch_graph":"","pitch_text":"","frequency":"","frequency_sort":"","source":"","expression_audio":"","sentence_translation":"","language":""},"anki_deck_name":"Anki Miner","anki_note_type":"","card_type":"","blacklist_path":null,"whitelist_path":null,"use_blacklist":false,"use_whitelist":false,"excluded_decks":[],"script_variant":"","reading_tone_color":false,"use_subtitle_regex_filter":false,"subtitle_regex_filter":"","subtitle_regex_replacement":"","min_frequency_rank":0,"max_frequency_rank":0,"frequency_keep_unranked":false,"pitch_category_format":"jp","card_type_marker_fields":{"word_and_sentence":"IsWordAndSentenceCard","click":"IsClickCard","sentence":"IsSentenceCard","audio":"IsAudioCard"},"max_sentence_chars":0},"extraCardFields":[]},{"code":"he","displayName":"עברית","englishName":"Hebrew","unavailableReason":null,"scriptVariants":[],"contentDirection":"rtl","contentLanguage":"he","speechLanguage":"he","audioTrackCodes":["he","heb","hebrew","iw"],"capabilities":["hebrew_binyan","hebrew_transliteration","noun_gender","noun_plural","pos_tag","rtl","vocalised_reading","word_root"],"requiresUnidic":false,"scopedDefaults":{"dictionary_chain":[],"frequency_chain":[],"pitch_chain":[],"expression_audio_chain":[],"allowed_pos":["WORD","NOUN","VERB","ADJ","ADV"],"excluded_subtypes":["stopword"],"excluded_wordsets":[],"exclude_hiragana_only_words":false,"exclude_katakana_only_words":false,"known_words_match_kana_variants":false,"anki_fields":{"word":"Expression","sentence":"Sentence","definition":"MainDefinition","glossary":"","picture":"Picture","audio":"SentenceAudio","expression_furigana":"","expression_reading":"Reading","sentence_furigana":"","sentence_reading":"","pitch_position":"","pitch_category":"","pitch_graph":"","pitch_text":"","frequency":"","frequency_sort":"","source":"","expression_audio":"","sentence_translation":"","language":"","transliteration":"","root":"","binyan":"","noun_gender":"","noun_plural":"","pos":""},"anki_deck_name":"Anki Miner","anki_note_type":"","card_type":"","blacklist_path":null,"whitelist_path":null,"use_blacklist":false,"use_whitelist":false,"excluded_decks":[],"script_variant":"","reading_tone_color":false,"use_subtitle_regex_filter":true,"subtitle_regex_filter":"\\[[^\\]]*\\]|\\([^)]*\\)|[♪♫♬]+|(?:^|(?<=[.!?…׃]\\s))[-–—]\\s+","subtitle_regex_replacement":"","min_frequency_rank":0,"max_frequency_rank":0,"frequency_keep_unranked":false,"pitch_category_format":"jp","card_type_marker_fields":{"word_and_sentence":"IsWordAndSentenceCard","click":"IsClickCard","sentence":"IsSentenceCard","audio":"IsAudioCard"},"max_sentence_chars":0},"extraCardFields":[{"key":"transliteration","capability":"hebrew_transliteration","placeholder":"Transliteration","rawHtml":false,"aliases":[]},{"key":"root","capability":"word_root","placeholder":"Root","rawHtml":false,"aliases":[]},{"key":"binyan","capability":"hebrew_binyan","placeholder":"Binyan","rawHtml":false,"aliases":[]},{"key":"noun_gender","capability":"noun_gender","placeholder":"Gender","rawHtml":false,"aliases":[]},{"key":"noun_plural","capability":"noun_plural","placeholder":"Plural","rawHtml":false,"aliases":[]},{"key":"pos","capability":"pos_tag","placeholder":"PartOfSpeech","rawHtml":false,"aliases":["POS"]}]}]}}"""
        val RAISED_FAILURE_TERMINAL =
            """{"schemaVersion":1,"type":"mining.terminal","payload":{"runId":"$RUN_ID","outcome":"failed","result":null,"error":{"code":"engine_error","message":"Mining failed","faultId":"$TERMINAL_FAULT_ID"}}}"""
    }
}

/** Polls [predicate] until it holds or [timeout] elapses. Shared by the tests and the fakes. */
private fun waitUntil(
    timeout: Long,
    unit: TimeUnit,
    predicate: () -> Boolean,
): Boolean {
    val deadline = System.nanoTime() + unit.toNanos(timeout)
    while (System.nanoTime() < deadline) {
        if (predicate()) return true
        Thread.sleep(2)
    }
    return predicate()
}
