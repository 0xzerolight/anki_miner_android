package com.ankiminer.android.anki.provider

import android.database.sqlite.SQLiteFullException
import com.ankiminer.android.anki.journal.ActiveNoteMaterialization
import com.ankiminer.android.anki.journal.ActiveNoteMaterializationRefused
import com.ankiminer.android.anki.journal.ActiveNoteTermination
import com.ankiminer.android.anki.journal.AlignedResult
import com.ankiminer.android.anki.journal.ChildState
import com.ankiminer.android.anki.journal.ChildlessRoutingOutcome
import com.ankiminer.android.anki.journal.JournalCorruptionException
import com.ankiminer.android.anki.journal.JournalRequest
import com.ankiminer.android.anki.journal.JournalResponse
import com.ankiminer.android.anki.journal.MutationCommand
import com.ankiminer.android.anki.journal.NoteRoutingPhase
import com.ankiminer.android.anki.journal.ParentKey
import com.ankiminer.android.anki.journal.ParentOperation
import com.ankiminer.android.anki.journal.ParentRecord
import com.ankiminer.android.anki.journal.ParentState
import com.ankiminer.android.anki.journal.PreparedRoutingFailure
import com.ankiminer.android.anki.journal.ProviderReceipt
import com.ankiminer.android.anki.journal.ReplayResult
import com.ankiminer.android.anki.journal.RoutingIntentDraft
import com.ankiminer.android.anki.journal.RoutingIntentRecord
import com.ankiminer.android.anki.journal.RoutingIntentState
import com.ankiminer.android.anki.protocol.AllowDuplicatesCreateDuplicateScope
import com.ankiminer.android.anki.protocol.AnkiErrorCode
import com.ankiminer.android.anki.protocol.CollectionCreateDuplicateScope
import com.ankiminer.android.anki.protocol.CommittedFailedNote
import com.ankiminer.android.anki.protocol.CreateDuplicateCandidate
import com.ankiminer.android.anki.protocol.CreateDuplicateScope
import com.ankiminer.android.anki.protocol.CreateNote
import com.ankiminer.android.anki.protocol.CreateNotesRequest
import com.ankiminer.android.anki.protocol.CreatedNote
import com.ankiminer.android.anki.protocol.DuplicateCandidate
import com.ankiminer.android.anki.protocol.DuplicateNote
import com.ankiminer.android.anki.protocol.FailedNote
import com.ankiminer.android.anki.protocol.MediaBinding
import com.ankiminer.android.anki.protocol.ReleaseState
import com.ankiminer.android.anki.protocol.UncertainNote
import com.ankiminer.android.anki.protocol.VerifyTargetRequest
import com.ankiminer.android.diagnostics.log.AppLog
import com.ankiminer.android.diagnostics.log.LogLevel
import com.ankiminer.android.diagnostics.log.NoOpSink
import com.ankiminer.android.diagnostics.log.RecordingLogSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class JournalBackedNoteMutationServiceTest {
    private val recorded = RecordingLogSink()

    @Before
    fun installRecordingSink() {
        AppLog.setMinLevel(LogLevel.INFO)
        AppLog.install(NoOpSink)
        AppLog.install(recorded)
    }

    @After
    fun detachRecordingSink() {
        AppLog.install(NoOpSink)
    }

    @Test
    fun `exact note receipt readback and card routing produce one durable created row`() =
        withHarness { harness ->
            harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, DEFAULT_DECK_ID))
            harness.provider.routeBlock = {
                harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, TARGET.deck.id))
                1
            }

            val outcome = harness.service.create(harness.owner, harness.request())

            assertEquals(listOf(CreatedNote(CLIENT_NOTE_ID, NOTE_ID)), outcome.result.results)
            assertNull(outcome.result.error)
            assertFalse(outcome.replayed)
            assertEquals(1, harness.provider.insertCalls)
            assertEquals(1, harness.provider.routeCalls)
            assertEquals(1, harness.journal.noteReceiptCalls)
            assertEquals(1, harness.journal.cardReceiptCalls)
            assertEquals(NoteRoutingPhase.POSTCHECK_VERIFIED, harness.journal.phases.last())
            assertTrue(harness.journal.readyResponse?.results?.single() is AlignedResult.NoteCreated)
        }

    @Test
    fun `tags AnkiDroid stored in an existing tag's case still verify the created note`() =
        withHarness { harness ->
            harness.reads.noteTagsWire = " Mined "
            harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, DEFAULT_DECK_ID))
            harness.provider.routeBlock = {
                harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, TARGET.deck.id))
                1
            }

            val outcome = harness.service.create(harness.owner, harness.request())

            assertEquals(listOf(CreatedNote(CLIENT_NOTE_ID, NOTE_ID)), outcome.result.results)
            assertNull(outcome.result.error)
            assertEquals(1, harness.provider.routeCalls)
        }

    @Test
    fun `createNotes naming the verified deck in another Anki spelling is accepted`() =
        withHarness { harness ->
            harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, DEFAULT_DECK_ID))
            harness.provider.routeBlock = {
                harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, TARGET.deck.id))
                1
            }

            val outcome = harness.service.create(harness.owner, harness.request().copy(deckName = "mining"))

            assertEquals(listOf(CreatedNote(CLIENT_NOTE_ID, NOTE_ID)), outcome.result.results)
        }

    @Test
    fun `stored tags with different content remain a committed write failure`() =
        withHarness { harness ->
            harness.reads.noteTagsWire = " other "

            val outcome = harness.service.create(harness.owner, harness.request())

            assertTrue(outcome.result.results.single() is CommittedFailedNote)
            assertEquals(AnkiErrorCode.WRITE_FAILED, outcome.result.error?.code)
            assertEquals(0, harness.provider.routeCalls)
        }

    @Test
    fun `configured tags that render alike are sent once and create the note`() =
        withHarness { harness ->
            harness.reads.noteTagsWire = " mined my_show "
            val original = harness.request()
            val note = original.notes.single().copy(tags = listOf("mined", "my show", "mined", "my_show"))

            val outcome = harness.service.create(harness.owner, original.copy(notes = listOf(note)))

            assertEquals(listOf(CreatedNote(CLIENT_NOTE_ID, NOTE_ID)), outcome.result.results)
            assertNull(outcome.result.error)
            assertEquals("mined my_show", harness.provider.insertedNote?.providerTagsWire)
        }

    @Test
    fun `field text Anki rewrites on save is sent in its stored form and verifies`() =
        withHarness { harness ->
            val stored = "\u03a9 caf\u00e9\n\tend"
            harness.reads.noteJoinedFields = "猫\u001f$stored"
            val original = harness.request()
            val note =
                original.notes.single().copy(
                    fields = mapOf("Expression" to "猫", "Meaning" to "\u2126 cafe\u0301\r\n\t\u007fend"),
                )

            val outcome = harness.service.create(harness.owner, original.copy(notes = listOf(note)))

            assertEquals(listOf(CreatedNote(CLIENT_NOTE_ID, NOTE_ID)), outcome.result.results)
            assertNull(outcome.result.error)
            assertEquals("猫\u001f$stored", harness.provider.insertedNote?.joinedFields)
        }

    @Test
    fun `a field separator inside a field is refused rather than stripped`() =
        withHarness { harness ->
            val original = harness.request()
            val note =
                original.notes.single().copy(fields = mapOf("Expression" to "猫", "Meaning" to "c\u001fat"))

            assertThrows(IllegalStateException::class.java) {
                harness.service.create(harness.owner, original.copy(notes = listOf(note)))
            }

            assertEquals(0, harness.provider.insertCalls)
        }

    @Test
    fun `initial normalized duplicate is durable and never inserts`() =
        withHarness(initialMatchingNoteIds = setOf(91L)) { harness ->
            val outcome = harness.service.create(harness.owner, harness.request())

            assertEquals(listOf(DuplicateNote(CLIENT_NOTE_ID)), outcome.result.results)
            assertEquals(0, harness.provider.insertCalls)
            assertEquals(1, harness.reads.duplicateReads)
            assertTrue(harness.journal.readyResponse?.results?.single() is AlignedResult.NoteDuplicate)
        }

    @Test
    fun `fresh normalized duplicate closes the baseline race without inserting`() =
        withHarness { harness ->
            harness.reads.freshMatchingNoteIds = setOf(92L)

            val outcome = harness.service.create(harness.owner, harness.request())

            assertEquals(listOf(DuplicateNote(CLIENT_NOTE_ID)), outcome.result.results)
            assertEquals(0, harness.provider.insertCalls)
            assertEquals(1, harness.reads.duplicateReads)
        }

    @Test
    fun `allowed duplicates are created without a duplicate read`() =
        withHarness(initialMatchingNoteIds = setOf(91L)) { harness ->
            harness.reads.freshMatchingNoteIds = setOf(92L)

            val outcome = harness.service.create(harness.owner, harness.request(AllowDuplicatesCreateDuplicateScope))

            assertEquals(listOf(CreatedNote(CLIENT_NOTE_ID, NOTE_ID)), outcome.result.results)
            assertEquals(1, harness.provider.insertCalls)
            assertEquals(0, harness.reads.duplicateReads)
            assertTrue(harness.journal.readyResponse?.results?.single() is AlignedResult.NoteCreated)
        }

    @Test
    fun `cancellation at the provider-entry boundary proves no note write`() {
        val cancellation = MutableAnkiCancellation()
        withHarness(cancellation = cancellation) { harness ->
            harness.provider.preflightBlock = { cancellation.cancel() }

            val outcome = harness.service.create(harness.owner, harness.request())

            assertEquals(listOf(FailedNote(CLIENT_NOTE_ID)), outcome.result.results)
            assertEquals("cancelled", outcome.result.error?.code?.wireName)
            assertEquals(0, harness.provider.insertCalls)
            assertEquals(ChildState.PROVEN_NOT_COMMITTED, harness.journal.noteChildState)
            assertTrue(harness.journal.terminations.single() is ActiveNoteTermination.StablePreEntryFailure)
        }
    }

    @Test
    fun `cancellation after durable note insert cannot revoke mandatory card reconciliation`() {
        val cancellation = MutableAnkiCancellation()
        withHarness(cancellation = cancellation) { harness ->
            harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, DEFAULT_DECK_ID))
            harness.provider.insertBlock = { cancellation.cancel() }
            harness.provider.routeBlock = {
                harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, TARGET.deck.id))
                1
            }

            val outcome = harness.service.create(harness.owner, harness.request())

            assertTrue(cancellation.isCancelled())
            assertEquals(listOf(CreatedNote(CLIENT_NOTE_ID, NOTE_ID)), outcome.result.results)
            assertNull(outcome.result.error)
            assertEquals(1, harness.provider.insertCalls)
            assertEquals(1, harness.provider.routeCalls)
            assertTrue(harness.journal.readyResponse?.results?.single() is AlignedResult.NoteCreated)
        }
    }

    @Test
    fun `routing preflight preserves typed access failure after note commit`() {
        listOf(
            com.ankiminer.android.anki.protocol.AnkiErrorCode.PERMISSION_REQUIRED to
                "AnkiDroid permission is required",
            com.ankiminer.android.anki.protocol.AnkiErrorCode.API_DISABLED to
                "The AnkiDroid API became disabled",
        ).forEach { (code, message) ->
            withHarness { harness ->
                var preflightCalls = 0
                harness.reads.cards =
                    listOf(CardIdentity(CARD_ID, NOTE_ID, 0, DEFAULT_DECK_ID))
                harness.provider.preflightBlock = {
                    preflightCalls += 1
                    if (preflightCalls == 2) {
                        throw AnkiReadFailure(
                            code = code,
                            retryable = true,
                            stableMessage = message,
                        )
                    }
                }

                val outcome = harness.service.create(harness.owner, harness.request())

                assertTrue(outcome.result.results.single() is CommittedFailedNote)
                assertEquals(code, outcome.result.error?.code)
                assertEquals(message, outcome.result.error?.message)
                assertEquals(false, outcome.result.error?.retryable)
                assertEquals(1, harness.provider.insertCalls)
                assertEquals(0, harness.provider.routeCalls)
                assertEquals(ChildState.PROVEN_NOT_COMMITTED, harness.journal.routingChildState)
            }
        }
    }

    @Test
    fun `entity escaped direct dictionary filename links durable acknowledgement to note`() =
        withHarness { harness ->
            val filename = "dict__a\";b.svg"
            val definition =
                "<img class=\"anki-miner-dict-media\" src=\"dict__a&quot;;b.svg\">"
            harness.registry.commitDurableMutationResponse(
                harness.owner,
                MEDIA_REQUEST_ID,
                listOf(MediaAcknowledgement(ASSET_ID, filename, durableClaimId = 77L)),
            )
            harness.reads.noteJoinedFields = "猫\u001f$definition"
            val original = harness.request()
            val note =
                original.notes.single().copy(
                    fields = mapOf("Expression" to "猫", "Meaning" to definition),
                    mediaBindings = listOf(MediaBinding(ASSET_ID, filename)),
                )

            val outcome =
                harness.service.create(
                    harness.owner,
                    original.copy(notes = listOf(note)),
                )

            assertEquals(listOf(CreatedNote(CLIENT_NOTE_ID, NOTE_ID)), outcome.result.results)
            assertNull(outcome.result.error)
        }

    @Test
    fun `release winning before note provider entry is reported as cancellation`() =
        withHarness { harness ->
            assertEquals(ReleaseState.DEFERRED, harness.registry.release(RUN_ID, true))

            val outcome = harness.service.create(harness.owner, harness.request())

            assertEquals(listOf(FailedNote(CLIENT_NOTE_ID)), outcome.result.results)
            assertEquals("cancelled", outcome.result.error?.code?.wireName)
            assertEquals(0, harness.provider.insertCalls)
            assertEquals(ChildState.PROVEN_NOT_COMMITTED, harness.journal.noteChildState)
        }

    @Test
    fun `missing and invalid note receipts are uncertain and never blindly retried`() {
        listOf<String?>(null, "content://untrusted.example/notes/$NOTE_ID").forEach { rawReceipt ->
            withHarness { harness ->
                harness.provider.noteReceipt = rawReceipt

                val outcome = harness.service.create(harness.owner, harness.request())

                assertEquals(listOf(UncertainNote(CLIENT_NOTE_ID)), outcome.result.results)
                assertEquals(1, harness.provider.insertCalls)
                assertEquals(0, harness.provider.routeCalls)
                assertEquals(ChildState.COMMIT_UNCERTAIN, harness.journal.noteChildState)
                assertTrue(harness.journal.terminations.single() is ActiveNoteTermination.EnteredReceiptlessUnknown)
            }
        }
    }

    @Test
    fun `note insert exception and genuine null receipt produce different records`() {
        withHarness { harness ->
            harness.provider.insertBlock = { throw IllegalStateException("insert fault") }
            harness.service.create(harness.owner, harness.request())
        }
        withHarness { harness ->
            harness.provider.noteReceipt = null
            harness.service.create(harness.owner, harness.request())
        }

        val records = recorded.records.filter { it.contains("op=note.insert") }
        assertEquals(2, records.size)
        assertTrue(
            records[0],
            records[0].contains(
                " E run=- c=journal op=note.insert outcome=fail entry_id=100 " +
                    "note_ordinal=0 receipt=exception",
            ),
        )
        assertTrue(records[0], records[0].contains("java.lang.IllegalStateException: insert fault"))
        assertTrue(
            records[1],
            records[1].contains(
                " W run=- c=journal op=note.insert outcome=fail entry_id=100 " +
                    "note_ordinal=0 receipt=null",
            ),
        )
        assertTrue(
            records[1],
            records[1].contains(
                "java.lang.Throwable: AnkiDroid returned a null note-insert receipt",
            ),
        )
        assertFalse(records[1], records[1].contains("IllegalStateException"))
        assertFalse(records.joinToString(), records.joinToString().contains("猫"))
    }

    @Test
    fun `conditional template subset already in target completes without a routing write`() =
        withHarness { harness ->
            harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 2, TARGET.deck.id))

            val outcome = harness.service.create(harness.owner, harness.request())

            assertEquals(listOf(CreatedNote(CLIENT_NOTE_ID, NOTE_ID)), outcome.result.results)
            assertEquals(0, harness.provider.routeCalls)
            assertEquals(1, harness.journal.childlessOutcomes.size)
            assertTrue(harness.journal.childlessOutcomes.single() is ChildlessRoutingOutcome.Verified)
            assertEquals(listOf(2), harness.journal.intents.map(RoutingIntentRecord::ordinal))
        }

    @Test
    fun `non count-one routing result is committed-failed uncertainty without retry`() =
        withHarness { harness ->
            harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, DEFAULT_DECK_ID))
            harness.provider.routeBlock = { 0 }

            val outcome = harness.service.create(harness.owner, harness.request())

            assertTrue(outcome.result.results.single() is CommittedFailedNote)
            assertEquals(1, harness.provider.routeCalls)
            assertEquals(ChildState.COMMIT_UNCERTAIN, harness.journal.routingChildState)
            assertEquals(RoutingIntentState.COMMIT_UNCERTAIN, harness.journal.intents.single().state)
            assertEquals("post_commit_uncertain", outcome.result.error?.code?.wireName)
        }

    @Test
    fun `card route exception and genuine count receipt produce different records`() {
        withHarness { harness ->
            harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, DEFAULT_DECK_ID))
            harness.provider.routeBlock = { throw IllegalStateException("route fault") }
            harness.service.create(harness.owner, harness.request())
        }
        withHarness { harness ->
            harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, DEFAULT_DECK_ID))
            harness.provider.routeBlock = { 0 }
            harness.service.create(harness.owner, harness.request())
        }

        val records = recorded.records.filter { it.contains("op=card.route") }
        assertEquals(2, records.size)
        assertTrue(
            records[0],
            records[0].contains(
                " E run=- c=journal op=card.route outcome=fail entry_id=101 " +
                    "note_ordinal=0 receipt=exception",
            ),
        )
        assertTrue(records[0], records[0].contains("java.lang.IllegalStateException: route fault"))
        assertTrue(
            records[1],
            records[1].contains(
                " W run=- c=journal op=card.route outcome=fail entry_id=101 " +
                    "note_ordinal=0 receipt=count affected=0",
            ),
        )
        assertTrue(
            records[1],
            records[1].contains(
                "java.lang.Throwable: AnkiDroid returned a non-one card-routing count",
            ),
        )
        assertFalse(records[1], records[1].contains("IllegalStateException"))
        assertFalse(records.joinToString(), records.joinToString().contains("猫"))
    }

    @Test
    fun `count-one routing with unreadable postcheck remains uncertain and is not reissued`() =
        withHarness { harness ->
            harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, DEFAULT_DECK_ID))
            harness.provider.routeBlock = {
                harness.reads.failNextCardRead = true
                1
            }

            val outcome = harness.service.create(harness.owner, harness.request())

            assertTrue(outcome.result.results.single() is CommittedFailedNote)
            assertEquals(1, harness.provider.routeCalls)
            assertEquals(1, harness.journal.cardReceiptCalls)
            assertEquals(ChildState.COMMIT_UNCERTAIN, harness.journal.routingChildState)
        }

    @Test
    fun `ready replay bypasses baseline provider reads and every write`() {
        val request = request()
        val durable =
            JournalResponse.CreateNotes(
                ParentKey(request.runId, request.requestId),
                listOf(AlignedResult.NoteCreated(0, CLIENT_NOTE_ID, NOTE_ID, "replayed exact postcheck")),
                null,
            )
        withHarness(installBaseline = false) { harness ->
            harness.journal.replayResult = ReplayResult.Ready(durable)

            val outcome = harness.service.create(harness.owner, request)

            assertTrue(outcome.replayed)
            assertEquals(listOf(CreatedNote(CLIENT_NOTE_ID, NOTE_ID)), outcome.result.results)
            assertEquals(0, harness.reads.duplicateReads)
            assertEquals(0, harness.provider.insertCalls)
            assertEquals(0, harness.journal.beginCalls)
        }
    }

    @Test
    fun `after-commit note receipt crash seam resumes from durable state without reinsertion`() =
        withHarness { harness ->
            harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, TARGET.deck.id))
            harness.journal.throwAfterNoteReceiptCommit = true

            val outcome = harness.service.create(harness.owner, harness.request())

            assertEquals(listOf(CreatedNote(CLIENT_NOTE_ID, NOTE_ID)), outcome.result.results)
            assertEquals(1, harness.provider.insertCalls)
            assertEquals(1, harness.journal.noteReceiptCalls)
        }

    @Test
    fun `after-created transaction crash seam returns the one durable created result`() =
        withHarness { harness ->
            harness.reads.cards = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, TARGET.deck.id))
            harness.journal.throwAfterVerifiedCompletion = true

            val outcome = harness.service.create(harness.owner, harness.request())

            assertEquals(listOf(CreatedNote(CLIENT_NOTE_ID, NOTE_ID)), outcome.result.results)
            assertEquals(1, harness.provider.insertCalls)
            assertTrue(harness.journal.results(harness.journal.parentRecord.key).single() is AlignedResult.NoteCreated)
        }

    @Test
    fun `uncommitted note receipt journal failure propagates with provider capability retained for recovery`() =
        withHarness { harness ->
            harness.journal.throwBeforeNoteReceiptCommit = true

            assertThrows(IllegalStateException::class.java) {
                harness.service.create(harness.owner, harness.request())
            }

            assertEquals(1, harness.provider.insertCalls)
            assertNull(harness.journal.parentRecord.activeNoteId)
            assertEquals(NoteRoutingPhase.NOTE_PENDING, harness.journal.parentRecord.routingPhase)
        }

    @Test
    fun `typed materialization refusal becomes a row failure before provider entry`() =
        withHarness { harness ->
            harness.journal.materializeFailure =
                ActiveNoteMaterializationRefused("Active note media binding differs from durable claim")

            val outcome = harness.service.create(harness.owner, harness.request())

            assertTrue(outcome.result.results.single() is FailedNote)
            assertEquals(0, harness.provider.insertCalls)
            assertNull(harness.journal.parentRecord.activeRequestIndex)
        }

    @Test
    fun `a rolled-back materialization fault stays one row failure`() =
        withHarness { harness ->
            // Materialization runs inside one write transaction that commits only on the
            // non-throwing path, so a full or locked database leaves nothing durable. Narrowing
            // the catch to the typed refusal made these end the whole batch instead of one note.
            harness.journal.materializeFailure = SQLiteFullException("database or disk is full")

            val outcome = harness.service.create(harness.owner, harness.request())

            assertTrue(outcome.result.results.single() is FailedNote)
            assertEquals(0, harness.provider.insertCalls)
            assertNull(harness.journal.parentRecord.activeRequestIndex)
        }

    @Test
    fun `materialization corruption propagates without writing an ordinary failed row`() =
        withHarness { harness ->
            val failure = JournalCorruptionException("materialization claim is missing")
            harness.journal.materializeFailure = failure

            assertEquals(
                failure,
                assertThrows(JournalCorruptionException::class.java) {
                    harness.service.create(harness.owner, harness.request())
                },
            )
            assertTrue(harness.journal.results(harness.journal.parentRecord.key).isEmpty())
            assertEquals(0, harness.provider.insertCalls)
        }

    private fun withHarness(
        initialMatchingNoteIds: Set<Long> = emptySet(),
        cancellation: MutableAnkiCancellation = MutableAnkiCancellation(),
        installBaseline: Boolean = true,
        block: (Harness) -> Unit,
    ) {
        val registry = AnkiRunStateRegistry()
        assertTrue(registry.register(RUN_ID, cancellation))
        registry.withOwner(RUN_ID) { owner ->
            installTarget(registry, owner)
            if (installBaseline) installBaseline(registry, owner, initialMatchingNoteIds)
            val journal = FakeNoteJournal()
            val reads = FakeNoteReads()
            val provider = FakeNoteProvider()
            block(
                Harness(
                    owner,
                    registry,
                    JournalBackedNoteMutationService(registry, journal, reads, provider),
                    journal,
                    reads,
                    provider,
                ),
            )
        }
    }

    private fun installTarget(
        registry: AnkiRunStateRegistry,
        owner: AnkiRunStateRegistry.RunOwner,
    ) {
        val request =
            VerifyTargetRequest(
                RUN_ID,
                TARGET_REQUEST_ID,
                TARGET.deck.name,
                TARGET.model.name,
                TARGET.model.fieldNames,
            )
        val reservation = registry.beginTargetVerification(owner, request)
        registry.commitDurableTargetResponse(owner, reservation, request.requestId, TARGET)
    }

    private fun installBaseline(
        registry: AnkiRunStateRegistry,
        owner: AnkiRunStateRegistry.RunOwner,
        initialMatchingNoteIds: Set<Long>,
    ) {
        val probe = registry.beginBaselineProbe(owner, null)
        registry.completeBaselineProbe(
            owner,
            probe,
            DuplicateBaseline(
                token = BASELINE_TOKEN,
                target = TARGET,
                firstFieldName = "Expression",
                candidates = listOf(DuplicateCandidate("猫", "猫")),
                occurrences = listOf(0),
                providerNoteIds = listOf(initialMatchingNoteIds),
                normalizedMatchingNoteIds = listOf(initialMatchingNoteIds),
            ),
        )
    }

    private data class Harness(
        val owner: AnkiRunStateRegistry.RunOwner,
        val registry: AnkiRunStateRegistry,
        val service: JournalBackedNoteMutationService,
        val journal: FakeNoteJournal,
        val reads: FakeNoteReads,
        val provider: FakeNoteProvider,
    ) {
        fun request(duplicateScope: CreateDuplicateScope = CollectionCreateDuplicateScope): CreateNotesRequest =
            JournalBackedNoteMutationServiceTest.request(duplicateScope)
    }

    private class FakeNoteReads : NoteMutationReads {
        var freshMatchingNoteIds: Set<Long> = emptySet()
        var cards: List<CardIdentity> = listOf(CardIdentity(CARD_ID, NOTE_ID, 0, TARGET.deck.id))
        var duplicateReads = 0
        var failNextCardRead = false
        var noteJoinedFields = "猫\u001fcat"
        var noteTagsWire = " mined "

        override fun readTargetBeforeEntry(
            owner: AnkiRunStateRegistry.RunOwner,
            expected: TargetSnapshot,
        ): TargetSnapshot = expected

        override fun readDuplicateBeforeEntry(
            owner: AnkiRunStateRegistry.RunOwner,
            target: TargetSnapshot,
            candidate: DuplicateCandidate,
        ): DuplicateRawSnapshot {
            duplicateReads += 1
            return DuplicateRawSnapshot(listOf(emptyList()), listOf(freshMatchingNoteIds))
        }

        override fun readTargetAfterEntry(expected: TargetSnapshot): TargetSnapshot = expected

        override fun readNoteAfterEntry(noteId: Long): NoteSnapshot =
            NoteSnapshot(noteId, TARGET.model.id, noteJoinedFields, noteTagsWire)

        override fun readCardsAfterEntry(noteId: Long, templateCount: Int): List<CardIdentity> = cards

        override fun readCardAfterEntry(cardId: Long): CardIdentity {
            if (failNextCardRead) {
                failNextCardRead = false
                throw AnkiReadFailure(
                    com.ankiminer.android.anki.protocol.AnkiErrorCode.QUERY_FAILED,
                    retryable = false,
                    stableMessage = "forced read failure",
                )
            }
            return cards.single { it.id == cardId }
        }
    }

    private class FakeNoteProvider : NoteMutationProvider {
        var noteReceipt: String? =
            "${NoteInsertReceiptValidator.NOTE_COLLECTION_URI}/$NOTE_ID"
        var insertCalls = 0
        var insertedNote: AnkiProviderMutationCommand.InsertNote? = null
        var routeCalls = 0
        var preflightBlock: () -> Unit = {}
        var insertBlock: () -> Unit = {}
        var routeBlock: (AnkiProviderMutationCommand.RouteCard) -> Int = { 1 }

        override fun preflight(cancellation: AnkiCancellation) = preflightBlock()

        override fun insert(command: AnkiProviderMutationCommand.InsertNote): String? {
            insertCalls += 1
            insertedNote = command
            insertBlock()
            return noteReceipt
        }

        override fun route(command: AnkiProviderMutationCommand.RouteCard): Int {
            routeCalls += 1
            return routeBlock(command)
        }
    }

    private class FakeNoteJournal : NoteMutationJournal {
        var replayResult: ReplayResult = ReplayResult.Missing
        var beginCalls = 0
        var noteReceiptCalls = 0
        var cardReceiptCalls = 0
        var noteChildState: ChildState? = null
        var routingChildState: ChildState? = null
        var throwAfterNoteReceiptCommit = false
        var throwBeforeNoteReceiptCommit = false
        var throwAfterVerifiedCompletion = false
        var materializeFailure: RuntimeException? = null
        val phases = mutableListOf<NoteRoutingPhase>()
        val terminations = mutableListOf<ActiveNoteTermination>()
        val childlessOutcomes = mutableListOf<ChildlessRoutingOutcome>()
        val intents = mutableListOf<RoutingIntentRecord>()
        var readyResponse: JournalResponse.CreateNotes? = null
        lateinit var parentRecord: ParentRecord
        private val rows = mutableListOf<AlignedResult>()
        private var materialization: ActiveNoteMaterialization? = null
        private var nextChildId = 100L

        override fun replay(request: JournalRequest): ReplayResult = replayResult

        override fun begin(request: JournalRequest, target: TargetSnapshot) {
            beginCalls += 1
            parentRecord =
                ParentRecord(
                    id = 1,
                    key = request.key,
                    operation = ParentOperation.CREATE_NOTES,
                    digestVersion = request.digest.digestVersion,
                    requestSha256 = request.digest.sha256,
                    state = ParentState.RUNNING,
                    activeRequestIndex = null,
                    activeNoteId = null,
                    routingPhase = null,
                    hasTargetExpectation = true,
                    createdAtMs = 1,
                    updatedAtMs = 1,
                )
        }

        override fun parent(key: ParentKey): ParentRecord? = parentRecord

        override fun append(key: ParentKey, row: AlignedResult) {
            rows += row
        }

        override fun materialize(key: ParentKey, note: ActiveNoteMaterialization) {
            materializeFailure?.let { throw it }
            materialization = note
            parentRecord = parentRecord.copy(
                activeRequestIndex = note.requestIndex,
                routingPhase = NoteRoutingPhase.NOTE_PENDING,
            )
        }

        override fun prepareNote(key: ParentKey, command: MutationCommand.InsertNote): Long = nextChildId++

        override fun recordProviderEntry(childId: Long, recoveryReissue: Boolean) = Unit

        override fun commitNoteReceipt(childId: Long, receipt: ProviderReceipt.Note, evidence: String) {
            noteReceiptCalls += 1
            if (throwBeforeNoteReceiptCommit) throw IllegalStateException("before note receipt commit")
            noteChildState = ChildState.COMMIT_KNOWN
            parentRecord = parentRecord.copy(
                activeNoteId = receipt.noteId,
                routingPhase = NoteRoutingPhase.NOTE_COMMIT_KNOWN,
            )
            if (throwAfterNoteReceiptCommit) throw IllegalStateException("after note receipt commit")
        }

        override fun advance(key: ParentKey, requestIndex: Int, phase: NoteRoutingPhase) {
            phases += phase
            parentRecord = parentRecord.copy(routingPhase = phase)
        }

        override fun createRoutingIntents(
            key: ParentKey,
            requestIndex: Int,
            drafts: List<RoutingIntentDraft>,
        ): List<RoutingIntentRecord> {
            intents +=
                drafts.mapIndexed { index, draft ->
                    RoutingIntentRecord(
                        id = index + 1L,
                        parentId = parentRecord.id,
                        requestIndex = requestIndex,
                        cardId = draft.cardId,
                        noteId = draft.noteId,
                        ordinal = draft.ordinal,
                        targetDeckId = draft.targetDeckId,
                        preUpdateDeckId = draft.preUpdateDeckId,
                        childId = null,
                        state = RoutingIntentState.PENDING,
                        terminalEvidence = null,
                        createdAtMs = 2,
                        updatedAtMs = 2,
                    )
                }
            parentRecord = parentRecord.copy(routingPhase = NoteRoutingPhase.ROUTING)
            return intents.toList()
        }

        override fun completeChildless(
            intentId: Long,
            outcome: ChildlessRoutingOutcome,
        ): RoutingIntentRecord {
            childlessOutcomes += outcome
            val state =
                when (outcome) {
                    is ChildlessRoutingOutcome.Verified -> RoutingIntentState.VERIFIED
                    is ChildlessRoutingOutcome.Failed -> RoutingIntentState.FAILED
                }
            return updateIntent(intentId, state, childId = null)
        }

        override fun prepareRoutingChild(intentId: Long): Long {
            val childId = nextChildId++
            updateIntent(intentId, RoutingIntentState.UPDATE_PREPARED, childId)
            return childId
        }

        override fun recordCardReceipt(childId: Long) {
            cardReceiptCalls += 1
        }

        override fun completeRouting(
            childId: Long,
            childState: ChildState,
            intentState: RoutingIntentState,
            evidence: String,
        ): RoutingIntentRecord {
            routingChildState = childState
            val intent = intents.single { it.childId == childId }
            return updateIntent(intent.id, intentState, childId)
        }

        override fun terminate(key: ParentKey, termination: ActiveNoteTermination) {
            terminations += termination
            when (termination) {
                is ActiveNoteTermination.StablePreEntryFailure -> {
                    noteChildState = ChildState.PROVEN_NOT_COMMITTED
                    rows += AlignedResult.NoteFailed(
                        termination.requestIndex,
                        CLIENT_NOTE_ID,
                        termination.error,
                        termination.compactEvidence,
                    )
                }
                is ActiveNoteTermination.EnteredReceiptlessUnknown -> {
                    noteChildState = ChildState.COMMIT_UNCERTAIN
                    rows += AlignedResult.NoteUncertain(
                        termination.requestIndex,
                        CLIENT_NOTE_ID,
                        termination.compactEvidence,
                    )
                }
                is ActiveNoteTermination.KnownNoteFailure -> {
                    when (val routing = termination.preparedRoutingFailure) {
                        is PreparedRoutingFailure.ProvenNotCommitted ->
                            routingChildState = ChildState.PROVEN_NOT_COMMITTED
                        is PreparedRoutingFailure.PostconditionFailed ->
                            routingChildState = ChildState.POSTCONDITION_FAILED
                        is PreparedRoutingFailure.CommitUncertain -> routingChildState = ChildState.COMMIT_UNCERTAIN
                        null -> Unit
                    }
                    rows += AlignedResult.NoteCommittedFailed(
                        termination.requestIndex,
                        CLIENT_NOTE_ID,
                        termination.noteId,
                        termination.error,
                        termination.compactEvidence,
                    )
                }
            }
            parentRecord = parentRecord.copy(activeRequestIndex = null, activeNoteId = null, routingPhase = null)
        }

        override fun completeVerified(key: ParentKey, requestIndex: Int, noteId: Long, evidence: String) {
            rows += AlignedResult.NoteCreated(requestIndex, CLIENT_NOTE_ID, noteId, evidence)
            parentRecord = parentRecord.copy(activeRequestIndex = null, activeNoteId = null, routingPhase = null)
            if (throwAfterVerifiedCompletion) throw IllegalStateException("after verified-note completion")
        }

        override fun results(key: ParentKey): List<AlignedResult> = rows.toList()

        override fun markReady(request: JournalRequest, response: JournalResponse.CreateNotes) {
            readyResponse = response
        }

        private fun updateIntent(
            intentId: Long,
            state: RoutingIntentState,
            childId: Long?,
        ): RoutingIntentRecord {
            val index = intents.indexOfFirst { it.id == intentId }
            val updated = intents[index].copy(
                childId = childId,
                state = state,
                terminalEvidence = if (state.isTerminal) "test evidence" else null,
                updatedAtMs = intents[index].updatedAtMs + 1,
            )
            intents[index] = updated
            if (intents.isNotEmpty() && intents.all { it.state == RoutingIntentState.VERIFIED }) {
                parentRecord = parentRecord.copy(routingPhase = NoteRoutingPhase.ROUTED)
            }
            return updated
        }
    }

    private companion object {
        const val RUN_ID = "run_00000000000000000000000000000001"
        const val TARGET_REQUEST_ID = "anki_00000000000000000000000000000001"
        const val REQUEST_ID = "anki_00000000000000000000000000000002"
        const val MEDIA_REQUEST_ID = "anki_00000000000000000000000000000003"
        const val BASELINE_TOKEN = "baseline_00000000000000000000000000000001"
        const val ASSET_ID = "asset_00000000000000000000000000000001"
        const val CLIENT_NOTE_ID = "note_00000000000000000000000000000001"
        const val NOTE_ID = 500L
        const val CARD_ID = 501L
        const val DEFAULT_DECK_ID = 1L

        val TARGET =
            TargetSnapshot(
                deck = DeckSnapshot(20, "Mining", dynamic = false),
                model =
                    ModelSnapshot(
                        id = 10,
                        name = "Mining Model",
                        type = 0,
                        fieldNames = listOf("Expression", "Meaning"),
                        cardCount = 3,
                        sortFieldIndex = 0,
                        effectiveDefaultDeckId = DEFAULT_DECK_ID,
                        css = "",
                        latexPre = null,
                        latexPost = null,
                        templates =
                            List(3) { ordinal ->
                                TemplateSnapshot(
                                    10,
                                    ordinal,
                                    "Card ${ordinal + 1}",
                                    "{{Expression}}",
                                    "{{Meaning}}",
                                    null,
                                    null,
                                )
                            },
                    ),
            )

        fun request(duplicateScope: CreateDuplicateScope = CollectionCreateDuplicateScope) =
            CreateNotesRequest(
                runId = RUN_ID,
                requestId = REQUEST_ID,
                deckName = TARGET.deck.name,
                modelName = TARGET.model.name,
                firstFieldName = "Expression",
                baselineToken = BASELINE_TOKEN,
                duplicateScope = duplicateScope,
                notes =
                    listOf(
                        CreateNote(
                            clientNoteId = CLIENT_NOTE_ID,
                            fields = mapOf("Expression" to "猫", "Meaning" to "cat"),
                            tags = listOf("mined"),
                            duplicateCandidate = CreateDuplicateCandidate("猫", "猫", 0),
                            mediaBindings = emptyList(),
                        ),
                    ),
            )
    }
}
