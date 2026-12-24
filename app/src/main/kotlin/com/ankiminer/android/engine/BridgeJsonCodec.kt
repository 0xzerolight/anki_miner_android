package com.ankiminer.android.engine

import com.ankiminer.android.anki.generated.UnicodeContractV151
import com.ankiminer.android.anki.protocol.AnkiTargetNames
import com.ankiminer.android.data.settings.AnimatedScreenshotLimits
import com.ankiminer.android.diagnostics.log.AppLog
import com.ankiminer.android.diagnostics.log.LogComponent
import com.ankiminer.android.mining.AnkiWriteState
import com.ankiminer.android.mining.CurationBlockBox
import com.ankiminer.android.mining.CurationCandidate
import com.ankiminer.android.mining.CurationLineExpansion
import com.ankiminer.android.mining.CurationPage
import com.ankiminer.android.mining.CurationPageContext
import com.ankiminer.android.mining.CurationRequest
import com.ankiminer.android.mining.CurationSelection
import com.ankiminer.android.mining.CurationSentence
import com.ankiminer.android.mining.CURATION_PAGE_MAX_CANDIDATES
import com.ankiminer.android.mining.NotMinedGroup
import com.ankiminer.android.mining.NotMinedReason
import com.ankiminer.android.mining.ProcessingResult
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonFactoryBuilder
import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonParseException
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadConstraints
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.core.exc.StreamConstraintsException
import com.fasterxml.jackson.core.io.CharacterEscapes
import com.fasterxml.jackson.core.io.SerializedString
import com.fasterxml.jackson.core.json.JsonReadFeature
import com.fasterxml.jackson.core.json.JsonWriteFeature
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.InvalidPathException
import java.nio.file.Paths

/** Strict JSON codec for every non-Anki message crossing the Chaquopy boundary. */
object BridgeJsonCodec {
    const val MAX_ENVELOPE_UTF8_BYTES = 32 * 1024 * 1024
    const val MAX_READING_RUN_UTF8_BYTES = 1024 * 1024
    const val MAX_READING_SERIES_NAME_UTF8_BYTES = 1024
    const val MAX_CURATION_PAGE_UTF8_BYTES = 512 * 1024
    // Matches the engine-events schema bound. The engine passes 5 today
    // (PIPELINE_STAGE_COUNT); the ceiling is deliberately well above it so an
    // added stage is not a runtime protocol error.
    private const val MAX_PIPELINE_STAGES = 32L
    private const val MAX_SUBTITLE_CUES = 20_000
    private const val MAX_AUDIO_TRACKS = 128
    // Mirrors _MAX_LINE_EXPANSION and the curation schema's lineExpansionCount bound.
    private const val MAX_LINE_EXPANSION = 100L
    private val SELECTION_KEYS = setOf("candidateId", "sentenceId", "linesBefore", "linesAfter", "clipStart", "clipEnd")
    private val SUBTITLE_SUFFIXES = setOf(".ass", ".lrc", ".srt", ".ssa", ".vtt")
    private const val MAX_JSON_DEPTH = 128
    private const val MAX_JSON_TOKENS = 1_000_000L
    private const val MAX_JSON_NUMBER_CHARS = 1000
    private val minimumSignedLong = BigInteger.valueOf(Long.MIN_VALUE)
    private val maximumSignedLong = BigInteger.valueOf(Long.MAX_VALUE)
    private const val POSITIVE_LONG_BOUNDARY_AS_DOUBLE = 9.223372036854776E18
    private const val NEGATIVE_LONG_BOUNDARY_AS_DOUBLE = -9.223372036854776E18

    private val messageTypePattern = Regex("[a-z][a-z0-9]*(?:\\.[a-z][a-z0-9]*)+")
    private val logLevelNames = setOf("info", "debug")
    private val runIdPattern = Regex("run_[0-9a-f]{32}")
    private val curationIdPattern = Regex("curation_[0-9a-f]{32}")
    private val candidateIdPattern = Regex("candidate_[0-9a-f]{32}")
    private val sentenceIdPattern = Regex("sentence_[0-9a-f]{32}")
    private val tokenizerResourceIdPattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9._-]{0,126}[A-Za-z0-9_-])?")
    private val configResourceIdPattern = Regex("(?!.*\\.\\.)[A-Za-z0-9](?:[A-Za-z0-9._-]{0,126}[A-Za-z0-9_-])?")
    private val sha256Pattern = Regex("[0-9a-f]{64}")
    // Mirrors android_bridge/faults.py: an id neither side can parse is a
    // protocol error, not a correlation key worth showing anyone.
    private val faultIdPattern = Regex("f[0-9a-f]{8}")
    private val errorCodePattern = Regex("[a-z][a-z0-9]*(?:_[a-z0-9]+)*")
    // Mining-language codes the vendored registry uses (ja, he, yue); whether one has a profile is
    // the bridge's call (`unsupported_language`), not the codec's.
    private val languageCodePattern = Regex("[a-z]{2,3}")
    private val logicalFieldKeyPattern = Regex("[a-z][a-z0-9_]*")

    private val factory: JsonFactory =
        JsonFactoryBuilder()
            .streamReadConstraints(
                StreamReadConstraints.builder()
                    .maxNestingDepth(MAX_JSON_DEPTH)
                    .maxDocumentLength(MAX_ENVELOPE_UTF8_BYTES.toLong())
                    .maxTokenCount(MAX_JSON_TOKENS)
                    .maxNumberLength(MAX_JSON_NUMBER_CHARS)
                    .maxStringLength(MAX_ENVELOPE_UTF8_BYTES)
                    .maxNameLength(MAX_ENVELOPE_UTF8_BYTES)
                    .build(),
            )
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
            .disable(JsonWriteFeature.ESCAPE_NON_ASCII)
            .also { builder -> JsonReadFeature.entries.forEach { builder.disable(it) } }
            .characterEscapes(PythonCanonicalEscapes)
            .build()

    fun decode(
        raw: String,
        expectedRunId: String? = null,
        expectedRequestId: String? = null,
    ): BridgeMessage =
        decode(raw, expectedRunId, expectedRequestId, logFailure = true)

    internal fun decodeCallback(
        raw: String,
        expectedRunId: String,
    ): BridgeMessage =
        decode(raw, expectedRunId, expectedRequestId = null, logFailure = false)

    private fun decode(
        raw: String,
        expectedRunId: String?,
        expectedRequestId: String?,
        logFailure: Boolean,
    ): BridgeMessage {
        if (raw.startsWith('\uFEFF')) fail(BridgeProtocolCategory.INVALID_JSON, "a leading BOM is not JSON whitespace")
        val bytes = strictUtf8(raw)
        rejectOversizedJsonNumbers(raw)
        val decoded =
            try {
                factory.createParser(bytes).use { parser -> readEnvelope(parser, raw) }
            } catch (error: BridgeProtocolException) {
                // Every classification raised inside readEnvelope funnels through this one clause,
                // so this record covers all of them and none of them needs a line of its own.
                if (logFailure) warnDecode(error.category, bytes.size, error)
                throw error
            } catch (error: StreamConstraintsException) {
                failDecode(BridgeProtocolCategory.INVALID_JSON, "bridge JSON exceeds a structural limit", bytes.size, error, logFailure)
            } catch (error: JsonParseException) {
                val duplicate = error.originalMessage.contains("Duplicate field", ignoreCase = true)
                val surrogate = error.originalMessage.contains("surrogate", ignoreCase = true)
                when {
                    duplicate -> failDecode(BridgeProtocolCategory.DUPLICATE_JSON_KEY, "bridge JSON contains a duplicate key", bytes.size, error, logFailure)
                    surrogate -> failDecode(BridgeProtocolCategory.INVALID_UTF8, "bridge JSON contains an invalid Unicode scalar", bytes.size, error, logFailure)
                    else -> failDecode(BridgeProtocolCategory.INVALID_JSON, "malformed bridge JSON", bytes.size, error, logFailure)
                }
            } catch (error: IOException) {
                failDecode(BridgeProtocolCategory.INVALID_JSON, "malformed bridge JSON", bytes.size, error, logFailure)
            } catch (error: IllegalArgumentException) {
                failDecode(BridgeProtocolCategory.INVALID_VALUE, "bridge payload violates its model invariants", bytes.size, error, logFailure)
            }
        val (runId, requestId) = identifiers(decoded)
        if (expectedRunId != null && runId != null && runId != expectedRunId) {
            fail(BridgeProtocolCategory.STALE_RUN, "bridge message belongs to a stale run")
        }
        if (expectedRequestId != null && requestId != null && requestId != expectedRequestId) {
            fail(BridgeProtocolCategory.STALE_REQUEST, "bridge message belongs to a stale request")
        }
        return decoded
    }

    fun encodeBootstrapInitialize(filesDir: String): String =
        encode("bootstrap.initialize") { generator -> generator.writeStringField("filesDir", filesDir) }

    fun encodeTokenizerConfigure(configuration: TokenizerConfiguration): String =
        encode("tokenizer.configure") { generator -> writeTokenizerConfiguration(generator, configuration) }

    fun encodeTokenizerReady(identity: TokenizerIdentity): String =
        encode("tokenizer.ready") { generator ->
            generator.writeStringField("backend", identity.backend)
            generator.writeStringField("resourceId", identity.resourceId)
            generator.writeStringField("dicDir", identity.dicDir)
            generator.writeStringField("treeSha256", identity.treeSha256)
            generator.writeNumberField("fileCount", identity.fileCount)
            generator.writeNumberField("totalBytes", identity.totalBytes)
        }

    fun encodeVideoRun(request: VideoMiningWireRequest): String =
        encode("mining.video.run") { generator -> writeVideoRequest(generator, request) }

    fun encodeReadingRun(request: ReadingMiningWireRequest): String =
        encode("mining.reading.run") { generator -> writeReadingRequest(generator, request) }

    fun encodeRegistrationAccepted(runId: String): String =
        encode("job.registration.accepted") { generator -> generator.writeStringField("runId", runId) }

    fun encodeJobCancel(runId: String): String =
        encode("job.cancel") { generator -> generator.writeStringField("runId", runId) }

    fun encodeDiagnosticsLogLevelSet(level: String): String =
        encode("diagnostics.loglevel.set") { generator -> generator.writeStringField("level", level) }

    /**
     * [partOfSpeech] is the focused candidate's tag; a profile that ranks senses by it (he, id)
     * otherwise leads the pane with another sense than the card. Null omits the key.
     */
    fun encodeDictionaryDefineRequest(
        runId: String,
        term: String,
        fallbackTerm: String?,
        partOfSpeech: String? = null,
    ): String =
        encode("dictionary.define") { generator ->
            generator.writeStringField("runId", runId)
            generator.writeStringField("term", term)
            generator.writeFieldName("fallbackTerm")
            if (fallbackTerm == null) generator.writeNull() else generator.writeString(fallbackTerm)
            partOfSpeech?.let { generator.writeStringField("partOfSpeech", it) }
        }

    /**
     * [language] is the active mining language. Null omits the key, which the bridge reads as ja:
     * a non-ja user's caller must pass it, or the cue view is cleaned and tokenized as Japanese.
     */
    fun encodeSubtitleCuesRequest(
        runId: String?,
        subtitlePath: String,
        language: String? = null,
    ): String =
        encode("subtitle.cues") { generator ->
            generator.writeFieldName("runId")
            writeNullableString(generator, runId)
            generator.writeStringField("subtitlePath", subtitlePath)
            language?.let { generator.writeStringField("language", it) }
        }

    fun encodeLanguageProfilesRequest(): String = encode("language.profiles") { }

    /** [language] as for [encodeSubtitleCuesRequest]: null picks the auto track by the ja codes. */
    fun encodeAudioTracksRequest(
        videoPath: String,
        nativeLibraryDir: String,
        language: String? = null,
    ): String =
        encode("media.audiotracks") { generator ->
            generator.writeStringField("videoPath", videoPath)
            generator.writeStringField("nativeLibraryDir", nativeLibraryDir)
            language?.let { generator.writeStringField("language", it) }
        }

    fun encodeCurationResponse(
        request: CurationRequest,
        selection: List<CurationSelection>?,
        knownCandidateIds: List<String> = emptyList(),
    ): String {
        validateSelection(request, selection)
        validateKnownCandidateIds(request, selection, knownCandidateIds)
        val type = if (request.page == null) "curation.response" else "curation.page.response"
        return encode(type) { generator ->
            generator.writeStringField("runId", request.runId)
            generator.writeStringField("requestId", request.requestId)
            request.page?.let { generator.writeNumberField("pageIndex", it.pageIndex) }
            generator.writeFieldName("selection")
            if (selection == null) {
                generator.writeNull()
            } else {
                generator.writeStartArray()
                selection.forEach { chosen ->
                    generator.writeStartObject()
                    generator.writeStringField("candidateId", chosen.candidateId)
                    chosen.sentenceId?.let { generator.writeStringField("sentenceId", it) }
                    if (chosen.linesBefore > 0) generator.writeNumberField("linesBefore", chosen.linesBefore)
                    if (chosen.linesAfter > 0) generator.writeNumberField("linesAfter", chosen.linesAfter)
                    chosen.clip?.let { clip ->
                        generator.writeNumberField("clipStart", clip.startSeconds)
                        generator.writeNumberField("clipEnd", clip.endSeconds)
                    }
                    generator.writeEndObject()
                }
                generator.writeEndArray()
            }
            if (knownCandidateIds.isNotEmpty()) {
                generator.writeArrayFieldStart("knownCandidateIds")
                knownCandidateIds.forEach(generator::writeString)
                generator.writeEndArray()
            }
        }
    }

    private fun readEnvelope(
        parser: JsonParser,
        raw: String,
    ): BridgeMessage {
        expectNext(parser, JsonToken.START_OBJECT, "bridge envelope must be an object", BridgeProtocolCategory.INVALID_ENVELOPE)
        val envelope = readObject(parser, "bridge envelope")
        if (parser.nextToken() != null) fail(BridgeProtocolCategory.INVALID_JSON, "bridge envelope has trailing JSON tokens")
        requireExact(envelope, setOf("schemaVersion", "type", "payload"), "bridge envelope", BridgeProtocolCategory.INVALID_ENVELOPE)
        if (integral(envelope.getValue("schemaVersion"), "schemaVersion") != 1L) {
            fail(BridgeProtocolCategory.UNSUPPORTED_SCHEMA_VERSION, "unsupported bridge schema version")
        }
        val type = text(envelope.getValue("type"), "message type")
        if (!messageTypePattern.matches(type)) fail(BridgeProtocolCategory.INVALID_MESSAGE_TYPE, "bridge message type is invalid")
        val payload = objectValue(envelope.getValue("payload"), "bridge payload")
        return readTyped(type, payload, raw)
    }

    private fun readTyped(
        type: String,
        payload: Map<String, BridgeJsonValue>,
        raw: String,
    ): BridgeMessage =
        when (type) {
            "bootstrap.initialize" -> {
                requireExact(payload, setOf("filesDir"), type)
                BridgeMessage.BootstrapInitialize(absolutePath(payload.getValue("filesDir"), "filesDir"))
            }
            "bootstrap.ready" -> {
                requireExact(payload, setOf("home"), type)
                BridgeMessage.BootstrapReady(absolutePath(payload.getValue("home"), "home"))
            }
            "tokenizer.configure" -> BridgeMessage.TokenizerConfigure(readTokenizerConfiguration(payload))
            "tokenizer.ready" -> BridgeMessage.TokenizerReady(readTokenizerIdentity(payload))
            "bridge.error" -> readBridgeError(payload)
            "mining.video.run" -> BridgeMessage.VideoRun(readVideoRequest(payload))
            "mining.reading.run" -> {
                if (strictUtf8(raw).size > MAX_READING_RUN_UTF8_BYTES) {
                    fail(BridgeProtocolCategory.INPUT_TOO_LARGE, "reading mining request is too large")
                }
                BridgeMessage.ReadingRun(readReadingRequest(payload))
            }
            "job.registration.request" -> BridgeMessage.JobRegistrationRequest(singleRunId(payload, type))
            "job.registration.accepted" -> BridgeMessage.JobRegistrationAccepted(singleRunId(payload, type))
            "progress.start" -> readProgressStart(payload)
            "progress.update" -> readProgressUpdate(payload)
            "progress.stage" -> readProgressStage(payload)
            "progress.complete" -> BridgeMessage.ProgressComplete(singleRunId(payload, type))
            "progress.error" -> readProgressError(payload)
            "presenter.event" -> BridgeMessage.Presenter(readPresenter(payload))
            "curation.request" -> {
                requireCurationEnvelopeBound(raw)
                BridgeMessage.CurationNeeded(readCurationRequest(payload, paged = false))
            }
            "curation.page.request" -> {
                requireCurationEnvelopeBound(raw)
                BridgeMessage.CurationNeeded(readCurationRequest(payload, paged = true))
            }
            "curation.response" -> readCurationResponse(payload)
            "curation.page.response" -> readCurationPageResponse(payload)
            "curation.accepted" -> readCurationAccepted(payload)
            "curation.page.accepted" -> readCurationPageAccepted(payload)
            "dictionary.define" -> readDictionaryDefineRequest(payload)
            "dictionary.define.result" -> readDictionaryDefineResult(payload)
            "subtitle.cues" -> readSubtitleCuesRequest(payload)
            "subtitle.cues.result" -> readSubtitleCuesResult(payload)
            "language.profiles" -> {
                requireExact(payload, emptySet(), type)
                BridgeMessage.LanguageProfilesRequest
            }
            "language.profiles.result" -> readLanguageProfilesResult(payload)
            "media.audiotracks" -> readAudioTracksRequest(payload)
            "media.audiotracks.result" -> readAudioTracksResult(payload)
            "diagnostics.loglevel.set" -> BridgeMessage.DiagnosticsLogLevelSet(logLevel(payload, type))
            "diagnostics.loglevel.applied" -> BridgeMessage.DiagnosticsLogLevelApplied(logLevel(payload, type))
            "job.cancel" -> BridgeMessage.JobCancel(singleRunId(payload, type))
            "job.cancelled" -> readJobCancelled(payload)
            "mining.terminal" -> readTerminal(payload, raw)
            else -> fail(BridgeProtocolCategory.UNSUPPORTED_MESSAGE_TYPE, "unsupported bridge message type")
        }

    private fun readBridgeError(payload: Map<String, BridgeJsonValue>): BridgeMessage.Error {
        val required = setOf("code", "message")
        // Both optional fields are independently present or absent: only a
        // decode that got far enough to know the request type carries one, and
        // only a collapsed non-protocol exception carries the other.
        val accepted =
            setOf(
                required,
                required + "requestType",
                required + "faultId",
                required + "requestType" + "faultId",
            )
        if (payload.keys !in accepted) {
            fail(BridgeProtocolCategory.INVALID_PAYLOAD, "bridge.error has missing or unknown fields")
        }
        val code = text(payload.getValue("code"), "bridge error code")
        if (!errorCodePattern.matches(code)) fail(BridgeProtocolCategory.INVALID_VALUE, "bridge error code is invalid")
        val requestType = payload["requestType"]?.let { text(it, "bridge error request type") }
        if (requestType != null && !messageTypePattern.matches(requestType)) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "bridge error request type is invalid")
        }
        return BridgeMessage.Error(
            code = code,
            message = text(payload.getValue("message"), "bridge error message"),
            requestType = requestType,
            faultId = payload["faultId"]?.let { opaque(it, faultIdPattern, "bridge error fault id") },
        )
    }

    private fun readProgressStart(payload: Map<String, BridgeJsonValue>): BridgeMessage.ProgressStart {
        requireExact(payload, setOf("runId", "total", "description"), "progress.start")
        val total = integral(payload.getValue("total"), "progress total")
        if (total < 0) fail(BridgeProtocolCategory.INVALID_VALUE, "progress total must be non-negative")
        return BridgeMessage.ProgressStart(runId(payload.getValue("runId")), total, text(payload.getValue("description"), "progress description"))
    }

    private fun readProgressUpdate(payload: Map<String, BridgeJsonValue>): BridgeMessage.ProgressUpdate {
        requireExact(payload, setOf("runId", "current", "description"), "progress.update")
        val current = integral(payload.getValue("current"), "progress current")
        if (current < 0) fail(BridgeProtocolCategory.INVALID_VALUE, "progress current must be non-negative")
        return BridgeMessage.ProgressUpdate(runId(payload.getValue("runId")), current, text(payload.getValue("description"), "progress description"))
    }

    private fun readProgressStage(payload: Map<String, BridgeJsonValue>): BridgeMessage.ProgressStage {
        requireExact(payload, setOf("runId", "index", "total", "name"), "progress.stage")
        val index = integral(payload.getValue("index"), "stage index")
        val total = integral(payload.getValue("total"), "stage total")
        // Bounded exactly like the schema: a stage pair outside this range is a
        // protocol error, not a UI curiosity.
        if (total !in 1..MAX_PIPELINE_STAGES) fail(BridgeProtocolCategory.INVALID_VALUE, "stage total is out of range")
        if (index !in 1..total) fail(BridgeProtocolCategory.INVALID_VALUE, "stage index is out of range")
        return BridgeMessage.ProgressStage(
            runId(payload.getValue("runId")),
            index.toInt(),
            total.toInt(),
            text(payload.getValue("name"), "stage name"),
        )
    }

    private fun readProgressError(payload: Map<String, BridgeJsonValue>): BridgeMessage.ProgressError {
        requireExact(payload, setOf("runId", "description", "message"), "progress.error")
        return BridgeMessage.ProgressError(
            runId(payload.getValue("runId")),
            text(payload.getValue("description"), "progress description"),
            text(payload.getValue("message"), "progress error message"),
        )
    }

    private fun readPresenter(payload: Map<String, BridgeJsonValue>): PresenterEvent {
        val runId = runId(payload["runId"] ?: missing("presenter runId"))
        return when (val kind = text(payload["kind"] ?: missing("presenter kind"), "presenter kind")) {
            "info", "success", "warning", "error" -> {
                requireExact(payload, setOf("runId", "kind", "message"), "presenter message")
                val typedKind = PresenterMessageKind.entries.single { it.wireName == kind }
                PresenterEvent.Message(runId, typedKind, text(payload.getValue("message"), "presenter message"))
            }
            "validation" -> {
                requireExact(payload, setOf("runId", "kind", "result"), "presenter validation")
                PresenterEvent.Validation(runId, readValidationResult(objectValue(payload.getValue("result"), "validation result")))
            }
            "processingResult" -> {
                requireExact(payload, setOf("runId", "kind", "result"), "presenter processing result")
                PresenterEvent.Processing(runId, readProcessingResult(objectValue(payload.getValue("result"), "processing result")))
            }
            else -> fail(BridgeProtocolCategory.INVALID_VALUE, "presenter kind is invalid")
        }
    }

    private fun readValidationResult(payload: Map<String, BridgeJsonValue>): ValidationResult {
        requireExact(
            payload,
            setOf("ankiconnectOk", "ffmpegOk", "deckExists", "noteTypeExists", "issues", "ffprobeOk"),
            "validation result",
        )
        val issues = array(payload.getValue("issues"), "validation issues").map { rawIssue ->
            val issue = objectValue(rawIssue, "validation issue")
            requireExact(issue, setOf("component", "severity", "message"), "validation issue")
            val severity =
                try {
                    ValidationSeverity.valueOf(text(issue.getValue("severity"), "validation severity"))
                } catch (failure: IllegalArgumentException) {
                    // Bound rather than discarded so the record warnDecode writes when this reaches
                    // the decode clause names the rejected constant; the message here cannot.
                    fail(BridgeProtocolCategory.INVALID_VALUE, "validation severity is invalid", failure)
                }
            ValidationIssue(
                text(issue.getValue("component"), "validation component"),
                severity,
                text(issue.getValue("message"), "validation issue message"),
            )
        }
        return ValidationResult(
            bool(payload.getValue("ankiconnectOk"), "ankiconnectOk"),
            bool(payload.getValue("ffmpegOk"), "ffmpegOk"),
            bool(payload.getValue("deckExists"), "deckExists"),
            bool(payload.getValue("noteTypeExists"), "noteTypeExists"),
            issues,
            bool(payload.getValue("ffprobeOk"), "ffprobeOk"),
        )
    }

    private fun readProcessingResult(payload: Map<String, BridgeJsonValue>): ProcessingResult {
        requireExact(
            payload,
            setOf(
                "totalWordsFound",
                "newWordsFound",
                "cardsCreated",
                "errors",
                "elapsedTime",
                "comprehensionPercentage",
                "cardIds",
                "videoFile",
                "subtitleFile",
                "minedForms",
                "minedFormsLanguage",
                "ankiWriteState",
                "failureIsTransient",
                "notMined",
            ),
            "processing result",
        )
        val totalWords = nonNegative(payload.getValue("totalWordsFound"), "totalWordsFound")
        val newWords = nonNegative(payload.getValue("newWordsFound"), "newWordsFound")
        val cardsCreated = nonNegative(payload.getValue("cardsCreated"), "cardsCreated")
        val comprehension = number(payload.getValue("comprehensionPercentage"), "comprehensionPercentage")
        if (comprehension !in 0.0..100.0) fail(BridgeProtocolCategory.INVALID_VALUE, "comprehensionPercentage is outside 0 through 100")
        val cardIds = array(payload.getValue("cardIds"), "cardIds").map { positive(it, "cardId") }
        if (cardIds.toSet().size != cardIds.size) fail(BridgeProtocolCategory.INVALID_VALUE, "cardIds must be unique")
        val minedFormsLanguage = text(payload.getValue("minedFormsLanguage"), "minedFormsLanguage")
        if (minedFormsLanguage.isNotEmpty() && !languageCodePattern.matches(minedFormsLanguage)) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "minedFormsLanguage is not a language code")
        }
        return ProcessingResult(
            totalWords,
            newWords,
            cardsCreated,
            stringArray(payload.getValue("errors"), "processing errors"),
            number(payload.getValue("elapsedTime"), "elapsedTime"),
            comprehension,
            cardIds,
            text(payload.getValue("videoFile"), "videoFile"),
            text(payload.getValue("subtitleFile"), "subtitleFile"),
            stringArray(payload.getValue("minedForms"), "minedForms"),
            AnkiWriteState.fromWire(text(payload.getValue("ankiWriteState"), "ankiWriteState"))
                ?: fail(BridgeProtocolCategory.INVALID_VALUE, "ankiWriteState is invalid"),
            bool(payload.getValue("failureIsTransient"), "failureIsTransient"),
            notMined = readNotMined(payload.getValue("notMined")),
            minedFormsLanguage = minedFormsLanguage,
        )
    }

    /** The engine's not-mined report: one group per reason, each reason once, never an empty group. */
    private fun readNotMined(value: BridgeJsonValue): List<NotMinedGroup>? {
        if (value is BridgeJsonValue.Null) return null
        val groups =
            array(value, "notMined").map { item ->
                val group = objectValue(item, "notMined group")
                requireExact(group, setOf("reason", "forms"), "notMined group")
                val reason =
                    NotMinedReason.fromWire(text(group.getValue("reason"), "notMined reason"))
                        ?: fail(BridgeProtocolCategory.INVALID_VALUE, "notMined reason is unknown")
                val forms = stringArray(group.getValue("forms"), "notMined forms")
                if (forms.isEmpty()) fail(BridgeProtocolCategory.INVALID_VALUE, "notMined group has no forms")
                NotMinedGroup(reason, forms)
            }
        if (groups.distinctBy { it.reason }.size != groups.size) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "notMined lists a reason twice")
        }
        return groups
    }

    private fun readTerminal(
        payload: Map<String, BridgeJsonValue>,
        raw: String,
    ): BridgeMessage.Terminal {
        requireExact(payload, setOf("runId", "outcome", "result", "error"), "mining.terminal")
        val runId = runId(payload.getValue("runId"))
        val outcome = MiningOutcome.entries.find { it.wireName == text(payload.getValue("outcome"), "terminal outcome") }
            ?: fail(BridgeProtocolCategory.INVALID_VALUE, "terminal outcome is invalid")
        val result = nullableObject(payload.getValue("result"), "terminal result")?.let(::readProcessingResult)
        val error = nullableObject(payload.getValue("error"), "terminal error")?.let(::readTerminalError)
        validateTerminal(outcome, result, error)
        return BridgeMessage.Terminal(runId, outcome, result, error, raw)
    }

    private fun readTerminalError(payload: Map<String, BridgeJsonValue>): TerminalError {
        // Deliberately not requireExact with faultId added: requireExact is set
        // equality, so that would make the id mandatory and reject every
        // cancelled and cleanup_failed terminal, which carry none.
        val required = setOf("code", "message")
        if (payload.keys !in setOf(required, required + "faultId")) {
            fail(BridgeProtocolCategory.INVALID_PAYLOAD, "terminal error has missing or unknown fields")
        }
        val code = text(payload.getValue("code"), "terminal error code")
        if (!errorCodePattern.matches(code)) fail(BridgeProtocolCategory.INVALID_VALUE, "terminal error code is invalid")
        return TerminalError(
            code = code,
            message = text(payload.getValue("message"), "terminal error message"),
            faultId = payload["faultId"]?.let { opaque(it, faultIdPattern, "terminal error fault id") },
        )
    }

    private fun validateTerminal(
        outcome: MiningOutcome,
        result: ProcessingResult?,
        error: TerminalError?,
    ) {
        val cancellationMarker = "Processing cancelled by user"
        when (outcome) {
            MiningOutcome.SUCCESS ->
                if (result == null || result.errors.isNotEmpty() || error != null) {
                    fail(BridgeProtocolCategory.INVALID_VALUE, "successful terminal has inconsistent result or error")
                }
            MiningOutcome.CANCELLED -> {
                val retained = result != null && cancellationMarker in result.errors && error == null
                val raised = result == null && error?.code == "cancelled"
                if (!retained && !raised) fail(BridgeProtocolCategory.INVALID_VALUE, "cancelled terminal has inconsistent result or error")
            }
            MiningOutcome.FAILED -> {
                if (error == null || error.code == "cancelled") {
                    fail(BridgeProtocolCategory.INVALID_VALUE, "failed terminal requires a non-cancellation error")
                }
                when (error.code) {
                    "processing_failed" -> {
                        if (result != null && (result.errors.isEmpty() || cancellationMarker in result.errors)) {
                            fail(BridgeProtocolCategory.INVALID_VALUE, "processing failure retained an invalid result")
                        }
                    }
                    "cleanup_failed" -> if (result == null) fail(BridgeProtocolCategory.INVALID_VALUE, "cleanup failure must retain its result")
                    else -> if (result != null) fail(BridgeProtocolCategory.INVALID_VALUE, "raised failure cannot retain a result")
                }
            }
        }
    }

    private fun requireCurationEnvelopeBound(raw: String) {
        if (strictUtf8(raw).size > MAX_CURATION_PAGE_UTF8_BYTES) {
            fail(BridgeProtocolCategory.INPUT_TOO_LARGE, "curation request page is too large")
        }
    }

    private fun readCurationRequest(
        payload: Map<String, BridgeJsonValue>,
        paged: Boolean,
    ): CurationRequest {
        val context = if (paged) "curation.page.request" else "curation.request"
        requireExact(
            payload,
            if (paged) {
                setOf(
                    "runId",
                    "requestId",
                    "audioIndex",
                    "pageIndex",
                    "pageCount",
                    "candidateStart",
                    "totalCandidates",
                    "candidates",
                )
            } else {
                setOf("runId", "requestId", "audioIndex", "candidates")
            },
            context,
        )
        val candidates = array(payload.getValue("candidates"), "curation candidates").map { rawCandidate ->
            readCurationCandidate(objectValue(rawCandidate, "curation candidate"))
        }
        if (candidates.size > CURATION_PAGE_MAX_CANDIDATES) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "curation request exceeds its candidate limit")
        }
        if (paged && candidates.isEmpty()) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "curation page must not be empty")
        }
        val page =
            if (paged) {
                CurationPage(
                    pageIndex = nonNegative(payload.getValue("pageIndex"), "curation page index"),
                    pageCount = positive(payload.getValue("pageCount"), "curation page count"),
                    candidateStart = nonNegative(payload.getValue("candidateStart"), "curation candidate start"),
                    totalCandidates = positive(payload.getValue("totalCandidates"), "curation total candidates"),
                )
            } else {
                null
            }
        return CurationRequest(
            runId(payload.getValue("runId")),
            opaque(payload.getValue("requestId"), curationIdPattern, "curation request ID"),
            candidates,
            page,
            nullableNonNegative(payload.getValue("audioIndex"), "audioIndex"),
        )
    }

    private fun readCurationCandidate(payload: Map<String, BridgeJsonValue>): CurationCandidate {
        requireExact(
            payload,
            setOf(
                "candidateId",
                "minedForm",
                "surface",
                "lemma",
                "reading",
                "expressionReading",
                "partOfSpeech",
                "frequencyRank",
                "occurrenceCount",
                "defaultSentenceId",
                "sentences",
            ),
            "curation candidate",
        )
        val sentences = array(payload.getValue("sentences"), "curation sentences").map { rawSentence ->
            readCurationSentence(objectValue(rawSentence, "curation sentence"))
        }
        return CurationCandidate(
            opaque(payload.getValue("candidateId"), candidateIdPattern, "candidate ID"),
            text(payload.getValue("minedForm"), "minedForm"),
            text(payload.getValue("surface"), "surface"),
            text(payload.getValue("lemma"), "lemma"),
            text(payload.getValue("reading"), "reading"),
            text(payload.getValue("expressionReading"), "expressionReading"),
            nullableText(payload.getValue("partOfSpeech"), "partOfSpeech"),
            nullableIntegral(payload.getValue("frequencyRank"), "frequencyRank"),
            nonNegative(payload.getValue("occurrenceCount"), "occurrenceCount"),
            opaque(payload.getValue("defaultSentenceId"), sentenceIdPattern, "default sentence ID"),
            sentences,
        )
    }

    private fun readCurationSentence(payload: Map<String, BridgeJsonValue>): CurationSentence {
        requireExactWithOptional(
            payload,
            setOf("sentenceId", "sentence", "sentenceFurigana", "sentenceReading", "startTime", "endTime", "duration"),
            setOf("imageEntry", "blockBox", "locationLabel", "linesBefore", "linesAfter", "translation"),
            "curation sentence",
        )
        val linesBefore = payload["linesBefore"]?.let { lineExpansionCount(it, "linesBefore") } ?: 0
        val linesAfter = payload["linesAfter"]?.let { lineExpansionCount(it, "linesAfter") } ?: 0
        return CurationSentence(
            opaque(payload.getValue("sentenceId"), sentenceIdPattern, "sentence ID"),
            text(payload.getValue("sentence"), "sentence"),
            text(payload.getValue("sentenceFurigana"), "sentenceFurigana"),
            text(payload.getValue("sentenceReading"), "sentenceReading"),
            number(payload.getValue("startTime"), "startTime"),
            number(payload.getValue("endTime"), "endTime"),
            number(payload.getValue("duration"), "duration"),
            readCurationPageContext(payload),
            autoExpansion =
                if (linesBefore > 0 || linesAfter > 0) CurationLineExpansion(linesBefore, linesAfter) else null,
            translation = payload["translation"]?.let { nonEmptyText(it, "translation") },
        )
    }

    /**
     * The optional mokuro page context on a curation sentence: `imageEntry`, `blockBox` and
     * `locationLabel` travel all-three-or-none, never as a partial set.
     */
    private fun readCurationPageContext(payload: Map<String, BridgeJsonValue>): CurationPageContext? {
        val keys = setOf("imageEntry", "blockBox", "locationLabel")
        val present = keys.filter { it in payload }
        if (present.isEmpty()) return null
        if (present.size != keys.size) {
            fail(BridgeProtocolCategory.INVALID_PAYLOAD, "curation sentence has a partial page context")
        }
        val box = array(payload.getValue("blockBox"), "blockBox")
        if (box.size != 4) {
            fail(BridgeProtocolCategory.INVALID_PAYLOAD, "blockBox must contain exactly 4 elements")
        }
        return CurationPageContext(
            nonEmptyText(payload.getValue("imageEntry"), "imageEntry"),
            CurationBlockBox(
                integral(box[0], "blockBox xMin"),
                integral(box[1], "blockBox yMin"),
                integral(box[2], "blockBox xMax"),
                integral(box[3], "blockBox yMax"),
            ),
            text(payload.getValue("locationLabel"), "locationLabel"),
        )
    }

    private fun readCurationResponse(payload: Map<String, BridgeJsonValue>): BridgeMessage.CurationResponse {
        requireExactWithOptional(
            payload,
            setOf("runId", "requestId", "selection"),
            setOf("knownCandidateIds"),
            "curation.response",
        )
        val selections = readSelections(payload.getValue("selection"))
        val knownCandidateIds = readKnownCandidateIds(payload)
        requireDisjointSelectionsAndKnownIds(selections, knownCandidateIds)
        return BridgeMessage.CurationResponse(
            runId(payload.getValue("runId")),
            opaque(payload.getValue("requestId"), curationIdPattern, "curation request ID"),
            selections,
            knownCandidateIds,
        )
    }

    private fun readDictionaryDefineRequest(
        payload: Map<String, BridgeJsonValue>,
    ): BridgeMessage.DictionaryDefineRequest {
        requireExactWithOptional(payload, setOf("runId", "term", "fallbackTerm"), setOf("partOfSpeech"), "dictionary.define")
        return BridgeMessage.DictionaryDefineRequest(
            runId(payload.getValue("runId")),
            text(payload.getValue("term"), "definition term"),
            nullableText(payload.getValue("fallbackTerm"), "definition fallback term"),
            payload["partOfSpeech"]?.let { nullableText(it, "definition part of speech") },
        )
    }

    private fun readDictionaryDefineResult(
        payload: Map<String, BridgeJsonValue>,
    ): BridgeMessage.DictionaryDefineResult {
        requireExact(
            payload,
            setOf("runId", "term", "matchedTerm", "entries"),
            "dictionary.define.result",
        )
        return BridgeMessage.DictionaryDefineResult(
            runId(payload.getValue("runId")),
            text(payload.getValue("term"), "definition term"),
            text(payload.getValue("matchedTerm"), "definition matched term"),
            array(payload.getValue("entries"), "definition entries").map { entry ->
                val fields = objectValue(entry, "definition entry")
                requireExact(fields, setOf("source", "html"), "definition entry")
                DefinitionEntry(
                    text(fields.getValue("source"), "definition source"),
                    text(fields.getValue("html"), "definition html"),
                )
            },
        )
    }

    private fun readSubtitleCuesRequest(
        payload: Map<String, BridgeJsonValue>,
    ): BridgeMessage.SubtitleCuesRequest {
        requireExactWithOptional(payload, setOf("runId", "subtitlePath"), setOf("language"), "subtitle.cues")
        return BridgeMessage.SubtitleCuesRequest(
            nullableRunId(payload.getValue("runId")),
            nonEmptyText(payload.getValue("subtitlePath"), "subtitlePath"),
            payload["language"]?.let(::miningLanguage),
        )
    }

    private fun readSubtitleCuesResult(
        payload: Map<String, BridgeJsonValue>,
    ): BridgeMessage.SubtitleCuesResult {
        requireExact(payload, setOf("runId", "subtitlePath", "cues"), "subtitle.cues.result")
        val cues = array(payload.getValue("cues"), "subtitle cues")
        if (cues.size > MAX_SUBTITLE_CUES) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "subtitle cues exceed their cue limit")
        }
        return BridgeMessage.SubtitleCuesResult(
            nullableRunId(payload.getValue("runId")),
            nonEmptyText(payload.getValue("subtitlePath"), "subtitlePath"),
            cues.map { cue ->
                val fields = objectValue(cue, "subtitle cue")
                requireExact(fields, setOf("start", "end", "text"), "subtitle cue")
                val start = number(fields.getValue("start"), "subtitle cue start")
                val end = number(fields.getValue("end"), "subtitle cue end")
                if (start < 0.0 || end < start) {
                    fail(
                        BridgeProtocolCategory.INVALID_VALUE,
                        "subtitle cue times must satisfy end >= start >= 0",
                    )
                }
                SubtitleCue(
                    startSeconds = start,
                    endSeconds = end,
                    text = text(fields.getValue("text"), "subtitle cue text"),
                )
            },
        )
    }

    private fun readAudioTracksRequest(
        payload: Map<String, BridgeJsonValue>,
    ): BridgeMessage.AudioTracksRequest {
        requireExactWithOptional(payload, setOf("videoPath", "nativeLibraryDir"), setOf("language"), "media.audiotracks")
        return BridgeMessage.AudioTracksRequest(
            absolutePath(payload.getValue("videoPath"), "videoPath"),
            absolutePath(payload.getValue("nativeLibraryDir"), "nativeLibraryDir"),
            payload["language"]?.let(::miningLanguage),
        )
    }

    private fun readAudioTracksResult(
        payload: Map<String, BridgeJsonValue>,
    ): BridgeMessage.AudioTracksResult {
        requireExact(payload, setOf("videoPath", "autoAudioIndex", "tracks"), "media.audiotracks.result")
        val tracks = array(payload.getValue("tracks"), "audio tracks")
        if (tracks.size > MAX_AUDIO_TRACKS) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "audio tracks exceed their track limit")
        }
        return BridgeMessage.AudioTracksResult(
            absolutePath(payload.getValue("videoPath"), "videoPath"),
            nullableNonNegative(payload.getValue("autoAudioIndex"), "autoAudioIndex"),
            tracks.map { track ->
                val fields = objectValue(track, "audio track")
                requireExact(
                    fields,
                    setOf("audioIndex", "globalIndex", "languageTag", "title", "codec", "channels", "isDefault"),
                    "audio track",
                )
                AudioTrackInfo(
                    audioIndex = nonNegative(fields.getValue("audioIndex"), "audioIndex"),
                    globalIndex = nonNegative(fields.getValue("globalIndex"), "globalIndex"),
                    languageTag = nullableText(fields.getValue("languageTag"), "languageTag"),
                    title = nullableText(fields.getValue("title"), "title"),
                    codec = nullableText(fields.getValue("codec"), "codec"),
                    channels = nullableIntegral(fields.getValue("channels"), "channels"),
                    isDefault = bool(fields.getValue("isDefault"), "isDefault"),
                )
            },
        )
    }

    private fun readLanguageProfilesResult(payload: Map<String, BridgeJsonValue>): BridgeMessage.LanguageProfilesResult {
        requireExact(payload, setOf("profiles"), "language.profiles.result")
        val profiles = array(payload.getValue("profiles"), "language profiles").map { readLanguageProfile(objectValue(it, "language profile")) }
        if (profiles.isEmpty() || profiles.size > MAX_LANGUAGE_PROFILES) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "language profile count is out of range")
        }
        if (profiles.map { it.code }.toSet().size != profiles.size) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "language profile codes must be unique")
        }
        return BridgeMessage.LanguageProfilesResult(profiles)
    }

    private fun readLanguageProfile(payload: Map<String, BridgeJsonValue>): LanguageProfileInfo {
        requireExact(
            payload,
            setOf(
                "code", "displayName", "englishName", "unavailableReason", "scriptVariants", "contentDirection",
                "contentLanguage", "speechLanguage", "audioTrackCodes", "capabilities", "requiresUnidic",
                "scopedDefaults", "extraCardFields",
            ),
            "language profile",
        )
        val code = miningLanguage(payload.getValue("code"))
        val reason =
            nullableText(payload.getValue("unavailableReason"), "language unavailable reason")?.let { wire ->
                LanguageUnavailableReason.entries.singleOrNull { it.wireName == wire }
                    ?: fail(BridgeProtocolCategory.INVALID_VALUE, "language unavailable reason is invalid")
            }
        val direction = text(payload.getValue("contentDirection"), "content direction")
        val scopedDefaults = objectValue(payload.getValue("scopedDefaults"), "scoped defaults")
        requireExact(scopedDefaults, SCOPED_DEFAULT_KEYS, "scoped defaults")
        scopedDefaults.forEach { (key, value) ->
            // Every profile leaves the note type blank for the user to pick.
            if (key == "anki_note_type" || key == "anki_deck_name") text(value, key) else validateSetting(key, value, code)
        }
        return LanguageProfileInfo(
            code = code,
            displayName = nonEmptyText(payload.getValue("displayName"), "language display name"),
            englishName = nonEmptyText(payload.getValue("englishName"), "language English name"),
            unavailableReason = reason,
            scriptVariants =
                uniqueStrings(payload.getValue("scriptVariants"), "script variants").onEach {
                    requireOneOf(it, SCRIPT_VARIANTS, "script variant")
                },
            contentDirection =
                ContentDirection.entries.singleOrNull { it.wireName == direction }
                    ?: fail(BridgeProtocolCategory.INVALID_VALUE, "content direction is invalid"),
            contentLanguage = miningLanguage(payload.getValue("contentLanguage")),
            speechLanguage = miningLanguage(payload.getValue("speechLanguage")),
            audioTrackCodes =
                uniqueStrings(payload.getValue("audioTrackCodes"), "audio track codes").also { codes ->
                    if (codes.isEmpty() || codes.any(String::isEmpty)) {
                        fail(BridgeProtocolCategory.INVALID_VALUE, "audio track codes must be non-empty")
                    }
                },
            capabilities =
                uniqueStrings(payload.getValue("capabilities"), "capabilities").onEach {
                    if (!logicalFieldKeyPattern.matches(it)) fail(BridgeProtocolCategory.INVALID_VALUE, "capability is invalid")
                }.toSet(),
            requiresUnidic = bool(payload.getValue("requiresUnidic"), "requiresUnidic"),
            scopedDefaults = scopedDefaults,
            extraCardFields =
                array(payload.getValue("extraCardFields"), "extra card fields").map { raw ->
                    val field = objectValue(raw, "extra card field")
                    // aliases is optional on the wire (absent = none); the bridge always sends it.
                    requireExactWithOptional(
                        field,
                        setOf("key", "capability", "placeholder", "rawHtml"),
                        setOf("aliases"),
                        "extra card field",
                    )
                    LanguageExtraCardField(
                        key = text(field.getValue("key"), "extra card field key").also {
                            if (!logicalFieldKeyPattern.matches(it)) fail(BridgeProtocolCategory.INVALID_VALUE, "extra card field key is invalid")
                        },
                        capability = text(field.getValue("capability"), "extra card field capability").also {
                            if (!logicalFieldKeyPattern.matches(it)) fail(BridgeProtocolCategory.INVALID_VALUE, "extra card field capability is invalid")
                        },
                        placeholder = nonEmptyText(field.getValue("placeholder"), "extra card field placeholder"),
                        rawHtml = bool(field.getValue("rawHtml"), "extra card field rawHtml"),
                        aliases =
                            field["aliases"]?.let { uniqueStrings(it, "extra card field aliases") }.orEmpty().onEach {
                                if (it.isEmpty()) fail(BridgeProtocolCategory.INVALID_VALUE, "extra card field alias is empty")
                            },
                    )
                },
        )
    }

    private fun uniqueStrings(
        value: BridgeJsonValue,
        context: String,
    ): List<String> =
        stringArray(value, context).also {
            if (it.toSet().size != it.size) fail(BridgeProtocolCategory.INVALID_VALUE, "$context must be unique")
        }

    private fun readCurationPageResponse(payload: Map<String, BridgeJsonValue>): BridgeMessage.CurationPageResponse {
        requireExactWithOptional(
            payload,
            setOf("runId", "requestId", "pageIndex", "selection"),
            setOf("knownCandidateIds"),
            "curation.page.response",
        )
        val selections = readSelections(payload.getValue("selection"))
        val knownCandidateIds = readKnownCandidateIds(payload)
        requireDisjointSelectionsAndKnownIds(selections, knownCandidateIds)
        return BridgeMessage.CurationPageResponse(
            runId(payload.getValue("runId")),
            opaque(payload.getValue("requestId"), curationIdPattern, "curation request ID"),
            nonNegative(payload.getValue("pageIndex"), "curation page index"),
            selections,
            knownCandidateIds,
        )
    }

    private fun readKnownCandidateIds(payload: Map<String, BridgeJsonValue>): List<String> {
        val value = payload["knownCandidateIds"] ?: return emptyList()
        val ids = array(value, "known candidate IDs").map { opaque(it, candidateIdPattern, "candidate ID") }
        if (ids.size > CURATION_PAGE_MAX_CANDIDATES) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "known candidate IDs exceed their candidate limit")
        }
        if (ids.toSet().size != ids.size) {
            fail(BridgeProtocolCategory.INVALID_PAYLOAD, "known candidate IDs contain duplicates")
        }
        return ids
    }

    private fun requireDisjointSelectionsAndKnownIds(
        selections: List<CurationSelection>?,
        knownCandidateIds: List<String>,
    ) {
        val selectedIds = selections?.mapTo(mutableSetOf()) { it.candidateId }.orEmpty()
        if (knownCandidateIds.any(selectedIds::contains)) {
            fail(
                BridgeProtocolCategory.INVALID_PAYLOAD,
                "a candidate cannot be both selected and marked known",
            )
        }
    }

    private fun readSelections(value: BridgeJsonValue): List<CurationSelection>? {
        val selections =
            when (value) {
                BridgeJsonValue.Null -> null
                else -> array(value, "curation selection").map { rawSelection -> readSelection(objectValue(rawSelection, "curation selection")) }
            }
        if (selections != null && selections.size > CURATION_PAGE_MAX_CANDIDATES) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "curation selection exceeds its candidate limit")
        }
        if (selections != null && selections.map { it.candidateId }.toSet().size != selections.size) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "a curation candidate may only be selected once")
        }
        return selections
    }

    private fun readSelection(payload: Map<String, BridgeJsonValue>): CurationSelection {
        if ("candidateId" !in payload.keys || !SELECTION_KEYS.containsAll(payload.keys)) {
            fail(BridgeProtocolCategory.INVALID_PAYLOAD, "curation selection has missing or unknown fields")
        }
        return CurationSelection(
            opaque(payload.getValue("candidateId"), candidateIdPattern, "candidate ID"),
            payload["sentenceId"]?.let { opaque(it, sentenceIdPattern, "sentence ID") },
            payload["linesBefore"]?.let { lineExpansionCount(it, "linesBefore") } ?: 0,
            payload["linesAfter"]?.let { lineExpansionCount(it, "linesAfter") } ?: 0,
        )
    }

    /** Present-on-wire count: 1..MAX_LINE_EXPANSION, mirroring the schema; zero is always omitted. */
    private fun lineExpansionCount(
        value: BridgeJsonValue,
        context: String,
    ): Int {
        val count = integral(value, context)
        if (count < 1 || count > MAX_LINE_EXPANSION) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "$context must be between 1 and $MAX_LINE_EXPANSION")
        }
        return count.toInt()
    }

    private fun readCurationAccepted(payload: Map<String, BridgeJsonValue>): BridgeMessage.CurationAccepted {
        requireExact(payload, setOf("runId", "requestId"), "curation.accepted")
        return BridgeMessage.CurationAccepted(
            runId(payload.getValue("runId")),
            opaque(payload.getValue("requestId"), curationIdPattern, "curation request ID"),
        )
    }

    private fun readCurationPageAccepted(payload: Map<String, BridgeJsonValue>): BridgeMessage.CurationPageAccepted {
        requireExact(
            payload,
            setOf("runId", "requestId", "pageIndex", "finalPage"),
            "curation.page.accepted",
        )
        return BridgeMessage.CurationPageAccepted(
            runId(payload.getValue("runId")),
            opaque(payload.getValue("requestId"), curationIdPattern, "curation request ID"),
            nonNegative(payload.getValue("pageIndex"), "curation page index"),
            bool(payload.getValue("finalPage"), "curation final page"),
        )
    }

    private fun readJobCancelled(payload: Map<String, BridgeJsonValue>): BridgeMessage.JobCancelled {
        requireExact(payload, setOf("runId", "newlyCancelled"), "job.cancelled")
        return BridgeMessage.JobCancelled(runId(payload.getValue("runId")), bool(payload.getValue("newlyCancelled"), "newlyCancelled"))
    }

    private fun readTokenizerConfiguration(payload: Map<String, BridgeJsonValue>): TokenizerConfiguration {
        requireExact(payload, setOf("dicDir", "resourceId", "treeSha256", "backend"), "tokenizer.configure")
        val configuration =
            TokenizerConfiguration(
                absolutePath(payload.getValue("dicDir"), "dicDir"),
                tokenizerResourceId(payload.getValue("resourceId")),
                sha256(payload.getValue("treeSha256")),
                text(payload.getValue("backend"), "tokenizer backend"),
            )
        if (configuration.backend != "s1a") fail(BridgeProtocolCategory.INVALID_VALUE, "Android tokenizer backend must be s1a")
        return configuration
    }

    private fun readTokenizerIdentity(payload: Map<String, BridgeJsonValue>): TokenizerIdentity {
        requireExact(
            payload,
            setOf("dicDir", "resourceId", "treeSha256", "backend", "fileCount", "totalBytes"),
            "tokenizer.ready",
        )
        val configuration = readTokenizerConfiguration(payload - setOf("fileCount", "totalBytes"))
        return TokenizerIdentity(
            configuration.dicDir,
            configuration.resourceId,
            configuration.treeSha256,
            configuration.backend,
            nonNegative(payload.getValue("fileCount"), "fileCount"),
            nonNegative(payload.getValue("totalBytes"), "totalBytes"),
        )
    }

    private fun readVideoRequest(payload: Map<String, BridgeJsonValue>): VideoMiningWireRequest {
        requireExact(
            payload,
            setOf(
                "videoPath",
                "subtitlePath",
                "secondarySubtitlePath",
                "secondarySubtitleOffsetMs",
                "episodeName",
                "seriesName",
                "sourceLabel",
                "audioTrackOverride",
                "audioOnly",
                "cacheDir",
                "nativeLibraryDir",
                "configSnapshot",
            ),
            "mining.video.run",
        )
        val secondaryPath = payload.getValue("secondarySubtitlePath")
        val secondaryOffsetMs = integral(payload.getValue("secondarySubtitleOffsetMs"), "secondarySubtitleOffsetMs")
        if (secondaryOffsetMs !in VideoMiningWireRequest.SECONDARY_SUBTITLE_OFFSET_MS) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "secondarySubtitleOffsetMs is outside -300000 through 300000")
        }
        return VideoMiningWireRequest(
            absolutePath(payload.getValue("videoPath"), "videoPath"),
            subtitleFilePath(payload.getValue("subtitlePath"), "subtitlePath"),
            emptyableCanonicalLabel(payload.getValue("episodeName"), "episodeName"),
            canonicalLabel(payload.getValue("seriesName"), "seriesName"),
            nullableCanonicalLabel(payload.getValue("sourceLabel"), "sourceLabel"),
            nullableNonNegative(payload.getValue("audioTrackOverride"), "audioTrackOverride"),
            bool(payload.getValue("audioOnly"), "audioOnly"),
            absolutePath(payload.getValue("cacheDir"), "cacheDir"),
            absolutePath(payload.getValue("nativeLibraryDir"), "nativeLibraryDir"),
            readConfigSnapshot(objectValue(payload.getValue("configSnapshot"), "configSnapshot")),
            secondarySubtitlePath =
                if (secondaryPath is BridgeJsonValue.Null) {
                    null
                } else {
                    subtitleFilePath(secondaryPath, "secondarySubtitlePath")
                },
            secondarySubtitleOffsetMs = secondaryOffsetMs,
        )
    }

    private fun subtitleFilePath(
        value: BridgeJsonValue,
        context: String,
    ): String =
        absolutePath(value, context).also { path ->
            if (SUBTITLE_SUFFIXES.none(path.lowercase()::endsWith)) {
                fail(BridgeProtocolCategory.INVALID_VALUE, "$context must preserve a supported suffix")
            }
        }

    private fun readReadingRequest(payload: Map<String, BridgeJsonValue>): ReadingMiningWireRequest {
        requireExact(
            payload,
            setOf(
                "sourceKind",
                "sourcePath",
                "imageArchivePath",
                "seriesName",
                "stagingRoot",
                "cacheDir",
                "nativeLibraryDir",
                "configSnapshot",
            ),
            "mining.reading.run",
        )
        val sourceKindText = text(payload.getValue("sourceKind"), "sourceKind")
        val sourceKind =
            ReadingMiningSourceKind.entries.singleOrNull { it.wireName == sourceKindText }
                ?: fail(BridgeProtocolCategory.INVALID_VALUE, "sourceKind is invalid")
        val sourcePath = boundedAbsolutePath(payload.getValue("sourcePath"), "sourcePath")
        val archivePath =
            payload.getValue("imageArchivePath").let { value ->
                if (value is BridgeJsonValue.Null) null else boundedAbsolutePath(value, "imageArchivePath")
            }
        val stagingRoot = boundedAbsolutePath(payload.getValue("stagingRoot"), "stagingRoot")
        val cacheDir = boundedAbsolutePath(payload.getValue("cacheDir"), "cacheDir")
        val nativeLibraryDir =
            boundedAbsolutePath(payload.getValue("nativeLibraryDir"), "nativeLibraryDir")
        val seriesName =
            payload.getValue("seriesName").let { value ->
                if (value is BridgeJsonValue.Null) {
                    null
                } else {
                    canonicalLabel(value, "seriesName").also {
                        if (strictUtf8(it).size > MAX_READING_SERIES_NAME_UTF8_BYTES) {
                            fail(
                                BridgeProtocolCategory.INVALID_VALUE,
                                "seriesName exceeds its UTF-8 byte limit",
                            )
                        }
                    }
                }
            }

        requireReadingPathInsideStagingRoot(sourcePath, stagingRoot, "sourcePath")
        requireReadingSuffix(sourcePath, sourceKind)
        when (sourceKind) {
            ReadingMiningSourceKind.MOKURO -> {
                if (seriesName != null) {
                    fail(BridgeProtocolCategory.INVALID_VALUE, "seriesName is only valid for subtitles")
                }
                archivePath?.let { archive ->
                    requireReadingPathInsideStagingRoot(archive, stagingRoot, "imageArchivePath")
                    if (!archive.lowercase().let { it.endsWith(".cbz") || it.endsWith(".zip") }) {
                        fail(
                            BridgeProtocolCategory.INVALID_VALUE,
                            "imageArchivePath must preserve a supported archive suffix",
                        )
                    }
                    requireMokuroCompanion(sourcePath, archive)
                }
            }
            ReadingMiningSourceKind.SUBTITLE -> {
                if (archivePath != null) {
                    fail(
                        BridgeProtocolCategory.INVALID_VALUE,
                        "imageArchivePath is only valid for a mokuro source",
                    )
                }
                if (seriesName == null) {
                    fail(BridgeProtocolCategory.INVALID_VALUE, "seriesName is required for subtitles")
                }
            }
            ReadingMiningSourceKind.TXT, ReadingMiningSourceKind.TEXT, ReadingMiningSourceKind.EPUB -> {
                if (archivePath != null) {
                    fail(
                        BridgeProtocolCategory.INVALID_VALUE,
                        "imageArchivePath is only valid for a mokuro source",
                    )
                }
                if (seriesName != null) {
                    fail(BridgeProtocolCategory.INVALID_VALUE, "seriesName is only valid for subtitles")
                }
            }
        }
        return ReadingMiningWireRequest(
            sourceKind = sourceKind,
            sourcePath = sourcePath,
            imageArchivePath = archivePath,
            seriesName = seriesName,
            stagingRoot = stagingRoot,
            cacheDir = cacheDir,
            nativeLibraryDir = nativeLibraryDir,
            configSnapshot =
                readConfigSnapshot(objectValue(payload.getValue("configSnapshot"), "configSnapshot")),
        )
    }

    private fun requireReadingSuffix(
        sourcePath: String,
        sourceKind: ReadingMiningSourceKind,
    ) {
        val suffixes =
            when (sourceKind) {
                ReadingMiningSourceKind.TXT -> setOf(".txt")
                ReadingMiningSourceKind.TEXT -> setOf(".text")
                ReadingMiningSourceKind.EPUB -> setOf(".epub")
                ReadingMiningSourceKind.SUBTITLE -> SUBTITLE_SUFFIXES
                ReadingMiningSourceKind.MOKURO -> setOf(".mokuro")
            }
        if (suffixes.none(sourcePath.lowercase()::endsWith)) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "sourcePath suffix does not match sourceKind")
        }
    }

    private fun requireReadingPathInsideStagingRoot(
        candidate: String,
        stagingRoot: String,
        context: String,
    ) {
        val candidatePath = normalizedPath(candidate, context)
        val rootPath = normalizedPath(stagingRoot, "stagingRoot")
        if (candidatePath == rootPath || !candidatePath.startsWith(rootPath)) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "$context must be inside stagingRoot")
        }
    }

    private fun requireMokuroCompanion(
        sourcePath: String,
        archivePath: String,
    ) {
        val source = normalizedPath(sourcePath, "sourcePath")
        val archive = normalizedPath(archivePath, "imageArchivePath")
        val sourceName = source.fileName.toString()
        val archiveName = archive.fileName.toString()
        if (
            source.parent != archive.parent ||
            sourceName.substringBeforeLast('.', sourceName) !=
            archiveName.substringBeforeLast('.', archiveName)
        ) {
            fail(
                BridgeProtocolCategory.INVALID_VALUE,
                "imageArchivePath must be a same-directory, same-stem mokuro companion",
            )
        }
    }

    private fun normalizedPath(
        value: String,
        context: String,
    ) =
        try {
            Paths.get(value).normalize()
        } catch (failure: InvalidPathException) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "$context is not a valid path", failure)
        }

    private fun readConfigSnapshot(payload: Map<String, BridgeJsonValue>): MiningConfigSnapshot {
        if (payload.keys !in setOf(setOf("settings"), setOf("settings", "androidTtsEnabled"))) {
            fail(BridgeProtocolCategory.INVALID_PAYLOAD, "configSnapshot has missing or unknown fields")
        }
        val settings = objectValue(payload.getValue("settings"), "config settings")
        validateSettings(settings)
        return MiningConfigSnapshot(
            settings,
            payload["androidTtsEnabled"]?.let { bool(it, "androidTtsEnabled") },
        )
    }

    private fun validateSettings(settings: Map<String, BridgeJsonValue>) {
        val known =
            setOf(
                "anki_deck_name", "anki_note_type", "anki_fields", "card_type", "card_type_marker_fields",
                "anki_tags", "excluded_decks", "audio_padding", "screenshot_offset", "audio_format", "audio_bitrate",
                "screenshot_animated", "screenshot_animated_format", "screenshot_animated_clip_duration",
                "screenshot_animated_quality", "screenshot_animated_match_audio",
                "screenshot_animated_fps", "screenshot_animated_height",
                "subtitle_offset", "allowed_pos", "excluded_subtypes", "excluded_wordsets",
                "dictionary_chain", "expression_audio_chain", "reading_tts_enabled", "pitch_category_format",
                "max_frequency_rank", "min_frequency_rank", "frequency_keep_unranked", "frequency_chain", "pitch_chain",
                "use_known_words_db", "known_words_match_kana_variants",
                "exclude_hiragana_only_words",
                "exclude_katakana_only_words", "blacklist_path", "whitelist_path", "use_blacklist", "use_whitelist",
                "subtitle_regex_filter", "subtitle_regex_replacement", "use_subtitle_regex_filter",
                "bold_target_in_sentence", "strict_card_order", "merge_incomplete_cues",
                "deduplicate_sentences", "use_i_plus_one_filter", "sentence_rule_max_unknown",
                "max_sentence_duration_seconds", "max_sentence_chars", "reading_min_occurrence", "max_parallel_workers",
                "language", "script_variant", "reading_tone_color",
                "pick_best_sentence", "skip_opening_ending", "normalize_audio_loudness", "crop_manga_to_text",
                "known_from_reviewed_cards", "ignore_suspended_cards", "mine_number_counters",
                "mine_grammar_points", "mine_interjections", "mine_te_auxiliaries",
            )
        if (!known.containsAll(settings.keys)) fail(BridgeProtocolCategory.INVALID_PAYLOAD, "config settings contain an unknown field")
        val language = settings["language"]?.let { miningLanguage(it) } ?: JAPANESE_LANGUAGE
        settings.forEach { (key, value) -> validateSetting(key, value, language) }
    }

    private fun validateSetting(
        key: String,
        value: BridgeJsonValue,
        language: String,
    ) {
        when (key) {
            "anki_deck_name", "anki_note_type" -> canonicalTargetName(value, key)
            // A non-ja profile adds its own card fields (he `transliteration`); config_map holds the
            // exact per-language key set, so this mirror only checks their shape.
            "anki_fields" -> validateMappedFields(value, ANKI_FIELDS, key, profileExtras = language != JAPANESE_LANGUAGE)
            "language" -> Unit
            "script_variant" -> requireOneOf(text(value, key), SCRIPT_VARIANTS, key)
            "reading_tone_color" -> bool(value, key)
            "card_type_marker_fields" -> validateMappedFields(value, MARKER_FIELDS, key)
            "card_type" -> requireOneOf(text(value, key), setOf("", "word_and_sentence", "click", "sentence", "audio"), key)
            "anki_tags", "subtitle_regex_filter", "subtitle_regex_replacement" -> text(value, key)
            "excluded_decks" -> {
                val items = array(value, key).map { canonicalTargetName(it, key) }
                if (items.toSet().size != items.size) fail(BridgeProtocolCategory.INVALID_VALUE, "$key must be unique")
            }
            "allowed_pos", "excluded_subtypes", "excluded_wordsets" -> stringArray(value, key)
            "audio_padding", "screenshot_offset", "max_sentence_duration_seconds" -> requireMinimum(number(value, key), 0.0, key)
            "subtitle_offset" -> number(value, key)
            "audio_format" -> requireOneOf(text(value, key), setOf("mp3", "opus"), key)
            "pitch_category_format" -> requireOneOf(text(value, key), setOf("jp", "romaji"), key)
            "audio_bitrate", "reading_min_occurrence", "screenshot_animated_fps", "screenshot_animated_height" ->
                if (integral(value, key) < 1) fail(BridgeProtocolCategory.INVALID_VALUE, "$key must be positive")
            "max_frequency_rank", "min_frequency_rank", "max_sentence_chars" -> nonNegative(value, key)
            "sentence_rule_max_unknown" ->
                if (integral(value, key) !in 1L..3L) fail(BridgeProtocolCategory.INVALID_VALUE, "$key is outside 1 through 3")
            "max_parallel_workers" -> if (integral(value, key) !in 1L..20L) fail(BridgeProtocolCategory.INVALID_VALUE, "$key is outside 1 through 20")
            "screenshot_animated", "screenshot_animated_match_audio" -> bool(value, key)
            "screenshot_animated_format" -> requireOneOf(text(value, key), setOf("avif", "webp"), key)
            "screenshot_animated_clip_duration" ->
                if (number(value, key) !in AnimatedScreenshotLimits.CLIP_DURATION_SECONDS) {
                    fail(BridgeProtocolCategory.INVALID_VALUE, "$key is outside 0.5 through 10.0")
                }
            "screenshot_animated_quality" ->
                if (integral(value, key) !in AnimatedScreenshotLimits.QUALITY_WIRE) {
                    fail(BridgeProtocolCategory.INVALID_VALUE, "$key is outside 0 through 100")
                }
            "reading_tts_enabled", "use_known_words_db",
            "exclude_hiragana_only_words", "exclude_katakana_only_words",
            "use_blacklist", "use_whitelist", "use_subtitle_regex_filter",
            "bold_target_in_sentence", "deduplicate_sentences", "use_i_plus_one_filter",
            "frequency_keep_unranked", "known_words_match_kana_variants", "strict_card_order", "merge_incomplete_cues",
            "pick_best_sentence", "skip_opening_ending", "normalize_audio_loudness", "crop_manga_to_text",
            "known_from_reviewed_cards", "ignore_suspended_cards", "mine_number_counters",
            "mine_grammar_points", "mine_interjections", "mine_te_auxiliaries",
            -> bool(value, key)
            "blacklist_path", "whitelist_path" -> if (value !is BridgeJsonValue.Null) absolutePath(value, key)
            // Desktop v3.8.0 removed Jisho: every dictionary is an indexed one.
            "dictionary_chain" -> validateProviderArray(value, key, "kind", setOf("indexed"))
            // The device voice stands in for another language's Google/Edge default; Japanese word
            // audio is packs only, as config_map enforces.
            "expression_audio_chain" ->
                validateProviderArray(
                    value,
                    key,
                    "kind",
                    if (language == JAPANESE_LANGUAGE) setOf("pack") else setOf("pack", "android_tts"),
                )
            "frequency_chain", "pitch_chain" -> validateSourceIdArray(value, key)
        }
    }

    private fun validateMappedFields(
        value: BridgeJsonValue,
        allowed: Set<String>,
        context: String,
        profileExtras: Boolean = false,
    ) {
        val fields = objectValue(value, context)
        val unknown = fields.keys - allowed
        if (unknown.isNotEmpty() && (!profileExtras || !unknown.all(logicalFieldKeyPattern::matches))) {
            fail(BridgeProtocolCategory.INVALID_PAYLOAD, "$context contains an unknown field")
        }
        fields.values.forEach { mapped ->
            val text = text(mapped, context)
            if (text.isNotEmpty()) requireCanonical(text, context)
        }
    }

    private fun validateProviderArray(
        value: BridgeJsonValue,
        context: String,
        discriminator: String,
        kinds: Set<String>,
    ) {
        val entries = array(value, context)
        if (entries.toSet().size != entries.size) fail(BridgeProtocolCategory.INVALID_VALUE, "$context must contain unique entries")
        entries.forEach { raw ->
            val entry = objectValue(raw, context)
            val kind = text(entry[discriminator] ?: missing("$context kind"), "$context kind")
            requireOneOf(kind, kinds, context)
            // android_tts (the device voice) is a bare kind: it names no resource.
            val required =
                when (kind) {
                    "android_tts" -> setOf("kind")
                    "pack" -> setOf("kind", "pack_id")
                    else -> setOf("kind", "dict_id")
                }
            val allowed = required + setOf("enabled")
            if (!entry.keys.containsAll(required) || !allowed.containsAll(entry.keys)) fail(BridgeProtocolCategory.INVALID_PAYLOAD, "$context entry fields are invalid")
            entry["enabled"]?.let { bool(it, "$context enabled") }
            if (kind != "android_tts") resourceId(entry.getValue(if (kind == "pack") "pack_id" else "dict_id"))
        }
    }

    /** Validates a source_id/enabled chain: frequency and pitch share the shape. */
    private fun validateSourceIdArray(
        value: BridgeJsonValue,
        context: String,
    ) {
        val entries = array(value, context)
        if (entries.toSet().size != entries.size) fail(BridgeProtocolCategory.INVALID_VALUE, "$context must contain unique entries")
        entries.forEach { raw ->
            val entry = objectValue(raw, context)
            if (!entry.keys.contains("source_id") || !setOf("source_id", "enabled").containsAll(entry.keys)) {
                fail(BridgeProtocolCategory.INVALID_PAYLOAD, "$context entry fields are invalid")
            }
            resourceId(entry.getValue("source_id"))
            entry["enabled"]?.let { bool(it, "$context enabled") }
        }
    }

    private fun readObject(
        parser: JsonParser,
        context: String,
    ): Map<String, BridgeJsonValue> {
        if (parser.currentToken() != JsonToken.START_OBJECT) fail(BridgeProtocolCategory.INVALID_PAYLOAD, "$context must be an object")
        val result = linkedMapOf<String, BridgeJsonValue>()
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            if (parser.currentToken() != JsonToken.FIELD_NAME) fail(BridgeProtocolCategory.INVALID_JSON, "$context has an invalid member")
            val name = parser.currentName()
            requireScalars(name, "$context object key")
            if (parser.nextToken() == null) fail(BridgeProtocolCategory.INVALID_JSON, "$context ends before a value")
            result[name] = readValue(parser, context)
        }
        return result
    }

    private fun readValue(
        parser: JsonParser,
        context: String,
    ): BridgeJsonValue =
        when (parser.currentToken()) {
            JsonToken.START_OBJECT -> BridgeJsonValue.ObjectValue(readObject(parser, context))
            JsonToken.START_ARRAY -> {
                val values = mutableListOf<BridgeJsonValue>()
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    if (parser.currentToken() == null) fail(BridgeProtocolCategory.INVALID_JSON, "$context array is unterminated")
                    values += readValue(parser, context)
                }
                BridgeJsonValue.ArrayValue(values)
            }
            JsonToken.VALUE_STRING -> BridgeJsonValue.Text(parser.text.also { requireScalars(it, context) })
            JsonToken.VALUE_TRUE -> BridgeJsonValue.Bool(true)
            JsonToken.VALUE_FALSE -> BridgeJsonValue.Bool(false)
            JsonToken.VALUE_NULL -> BridgeJsonValue.Null
            JsonToken.VALUE_NUMBER_INT -> {
                val value = parser.bigIntegerValue
                if (value < minimumSignedLong || value > maximumSignedLong) {
                    fail(BridgeProtocolCategory.INTEGER_OUT_OF_RANGE, "JSON integer is outside the signed-64 wire domain")
                }
                BridgeJsonValue.Integer(value.toLong())
            }
            JsonToken.VALUE_NUMBER_FLOAT -> {
                val value = parser.text.toDoubleOrNull() ?: fail(BridgeProtocolCategory.INVALID_JSON, "invalid JSON number")
                if (!value.isFinite()) fail(BridgeProtocolCategory.NON_FINITE_NUMBER, "JSON number is not finite")
                BridgeJsonValue.Decimal(value)
            }
            else -> fail(BridgeProtocolCategory.INVALID_JSON, "$context contains an invalid JSON value")
        }

    private fun encode(
        type: String,
        payloadWriter: (JsonGenerator) -> Unit,
    ): String {
        val output = ByteArrayOutputStream()
        try {
            factory.createGenerator(output).use { generator ->
                generator.writeStartObject()
                generator.writeNumberField("schemaVersion", 1)
                generator.writeStringField("type", type)
                generator.writeObjectFieldStart("payload")
                payloadWriter(generator)
                generator.writeEndObject()
                generator.writeEndObject()
            }
        } catch (error: IOException) {
            // Not a BridgeProtocolException, so warnDecode's clause never sees it, and every caller
            // maps the IllegalStateException onto a generic command failure.
            AppLog.w(LogComponent.BRIDGE, "codec.encode", error, "type" to type, "outcome" to "fail")
            throw IllegalStateException("failed to encode bridge message", error)
        }
        if (output.size() > MAX_ENVELOPE_UTF8_BYTES) fail(BridgeProtocolCategory.INPUT_TOO_LARGE, "encoded bridge message is too large")
        return output.toString(StandardCharsets.UTF_8.name()).also { decode(it) }
    }

    private fun writeTokenizerConfiguration(
        generator: JsonGenerator,
        configuration: TokenizerConfiguration,
    ) {
        generator.writeStringField("dicDir", configuration.dicDir)
        generator.writeStringField("resourceId", configuration.resourceId)
        generator.writeStringField("treeSha256", configuration.treeSha256)
        generator.writeStringField("backend", configuration.backend)
    }

    private fun writeVideoRequest(
        generator: JsonGenerator,
        request: VideoMiningWireRequest,
    ) {
        generator.writeStringField("videoPath", request.videoPath)
        generator.writeStringField("subtitlePath", request.subtitlePath)
        generator.writeFieldName("secondarySubtitlePath")
        writeNullableString(generator, request.secondarySubtitlePath)
        generator.writeNumberField("secondarySubtitleOffsetMs", request.secondarySubtitleOffsetMs)
        generator.writeStringField("episodeName", request.episodeName)
        generator.writeStringField("seriesName", request.seriesName)
        generator.writeFieldName("sourceLabel")
        writeNullableString(generator, request.sourceLabel)
        generator.writeFieldName("audioTrackOverride")
        request.audioTrackOverride?.let(generator::writeNumber) ?: generator.writeNull()
        generator.writeBooleanField("audioOnly", request.audioOnly)
        generator.writeStringField("cacheDir", request.cacheDir)
        generator.writeStringField("nativeLibraryDir", request.nativeLibraryDir)
        generator.writeObjectFieldStart("configSnapshot")
        generator.writeObjectFieldStart("settings")
        request.configSnapshot.settings.toSortedMap().forEach { (key, value) ->
            generator.writeFieldName(key)
            writeJsonValue(generator, value)
        }
        generator.writeEndObject()
        request.configSnapshot.androidTtsEnabled?.let { generator.writeBooleanField("androidTtsEnabled", it) }
        generator.writeEndObject()
    }

    private fun writeReadingRequest(
        generator: JsonGenerator,
        request: ReadingMiningWireRequest,
    ) {
        generator.writeStringField("sourceKind", request.sourceKind.wireName)
        generator.writeStringField("sourcePath", request.sourcePath)
        generator.writeFieldName("imageArchivePath")
        writeNullableString(generator, request.imageArchivePath)
        generator.writeFieldName("seriesName")
        writeNullableString(generator, request.seriesName)
        generator.writeStringField("stagingRoot", request.stagingRoot)
        generator.writeStringField("cacheDir", request.cacheDir)
        generator.writeStringField("nativeLibraryDir", request.nativeLibraryDir)
        writeConfigSnapshot(generator, request.configSnapshot)
    }

    private fun writeConfigSnapshot(
        generator: JsonGenerator,
        snapshot: MiningConfigSnapshot,
    ) {
        generator.writeObjectFieldStart("configSnapshot")
        generator.writeObjectFieldStart("settings")
        snapshot.settings.toSortedMap().forEach { (key, value) ->
            generator.writeFieldName(key)
            writeJsonValue(generator, value)
        }
        generator.writeEndObject()
        snapshot.androidTtsEnabled?.let { generator.writeBooleanField("androidTtsEnabled", it) }
        generator.writeEndObject()
    }

    private fun writeJsonValue(
        generator: JsonGenerator,
        value: BridgeJsonValue,
    ) {
        when (value) {
            BridgeJsonValue.Null -> generator.writeNull()
            is BridgeJsonValue.Bool -> generator.writeBoolean(value.value)
            is BridgeJsonValue.Integer -> generator.writeNumber(value.value)
            is BridgeJsonValue.Decimal -> generator.writeNumber(value.value)
            is BridgeJsonValue.Text -> generator.writeString(value.value)
            is BridgeJsonValue.ArrayValue -> {
                generator.writeStartArray()
                value.values.forEach { writeJsonValue(generator, it) }
                generator.writeEndArray()
            }
            is BridgeJsonValue.ObjectValue -> {
                generator.writeStartObject()
                value.values.toSortedMap().forEach { (key, child) ->
                    generator.writeFieldName(key)
                    writeJsonValue(generator, child)
                }
                generator.writeEndObject()
            }
        }
    }

    private fun writeNullableString(
        generator: JsonGenerator,
        value: String?,
    ) {
        if (value == null) generator.writeNull() else generator.writeString(value)
    }

    private fun validateSelection(
        request: CurationRequest,
        selection: List<CurationSelection>?,
    ) {
        if (selection == null) return
        if (selection.size > CURATION_PAGE_MAX_CANDIDATES) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "curation selection exceeds its candidate limit")
        }
        if (selection.map { it.candidateId }.toSet().size != selection.size) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "a curation candidate may only be selected once")
        }
        val candidates = request.candidates.associateBy { it.candidateId }
        selection.forEach { chosen ->
            val candidate = candidates[chosen.candidateId]
                ?: fail(BridgeProtocolCategory.STALE_REQUEST, "selection names an unknown candidate")
            if (chosen.sentenceId != null && candidate.sentences.none { it.sentenceId == chosen.sentenceId }) {
                fail(BridgeProtocolCategory.STALE_REQUEST, "selection names a sentence outside its candidate")
            }
        }
    }

    private fun validateKnownCandidateIds(
        request: CurationRequest,
        selection: List<CurationSelection>?,
        knownCandidateIds: List<String>,
    ) {
        if (knownCandidateIds.size > CURATION_PAGE_MAX_CANDIDATES) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "known candidate IDs exceed their candidate limit")
        }
        if (knownCandidateIds.toSet().size != knownCandidateIds.size) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "known candidate IDs contain duplicates")
        }
        val candidateIds = request.candidates.mapTo(mutableSetOf()) { it.candidateId }
        if (knownCandidateIds.any { it !in candidateIds }) {
            fail(BridgeProtocolCategory.STALE_REQUEST, "known candidate IDs name an unknown candidate")
        }
        val selectedIds = selection?.mapTo(mutableSetOf()) { it.candidateId }.orEmpty()
        if (knownCandidateIds.any(selectedIds::contains)) {
            fail(
                BridgeProtocolCategory.INVALID_VALUE,
                "a candidate cannot be both selected and marked known",
            )
        }
    }

    private fun identifiers(message: BridgeMessage): Pair<String?, String?> =
        when (message) {
            is BridgeMessage.JobRegistrationRequest -> message.runId to null
            is BridgeMessage.JobRegistrationAccepted -> message.runId to null
            is BridgeMessage.ProgressStart -> message.runId to null
            is BridgeMessage.ProgressUpdate -> message.runId to null
            is BridgeMessage.ProgressStage -> message.runId to null
            is BridgeMessage.ProgressComplete -> message.runId to null
            is BridgeMessage.ProgressError -> message.runId to null
            is BridgeMessage.Presenter -> message.event.runId to null
            is BridgeMessage.CurationNeeded -> message.request.runId to message.request.requestId
            is BridgeMessage.CurationResponse -> message.runId to message.requestId
            is BridgeMessage.CurationPageResponse -> message.runId to message.requestId
            is BridgeMessage.CurationAccepted -> message.runId to message.requestId
            is BridgeMessage.CurationPageAccepted -> message.runId to message.requestId
            is BridgeMessage.DictionaryDefineRequest -> message.runId to null
            is BridgeMessage.DictionaryDefineResult -> message.runId to null
            is BridgeMessage.SubtitleCuesRequest -> message.runId to null
            is BridgeMessage.SubtitleCuesResult -> message.runId to null
            is BridgeMessage.JobCancel -> message.runId to null
            is BridgeMessage.JobCancelled -> message.runId to null
            is BridgeMessage.Terminal -> message.runId to null
            else -> null to null
        }

    /** The wire vocabulary of the verbose-logging toggle: INFO is always on, DEBUG is the switch. */
    private fun logLevel(
        payload: Map<String, BridgeJsonValue>,
        context: String,
    ): String {
        requireExact(payload, setOf("level"), context)
        return text(payload.getValue("level"), "log level").also {
            if (it !in logLevelNames) fail(BridgeProtocolCategory.INVALID_VALUE, "log level is invalid")
        }
    }

    private fun singleRunId(
        payload: Map<String, BridgeJsonValue>,
        context: String,
    ): String {
        requireExact(payload, setOf("runId"), context)
        return runId(payload.getValue("runId"))
    }

    private fun requireExact(
        actual: Map<String, BridgeJsonValue>,
        expected: Set<String>,
        context: String,
        category: BridgeProtocolCategory = BridgeProtocolCategory.INVALID_PAYLOAD,
    ) {
        if (actual.keys != expected) fail(category, "$context has missing or unknown fields")
    }

    /**
     * Exact-field validation that additionally tolerates declared optional keys.
     *
     * Separate from [requireExact] so strictness for every other message stays untouched.
     */
    private fun requireExactWithOptional(
        actual: Map<String, BridgeJsonValue>,
        required: Set<String>,
        optional: Set<String>,
        context: String,
        category: BridgeProtocolCategory = BridgeProtocolCategory.INVALID_PAYLOAD,
    ) {
        require(required.intersect(optional).isEmpty())
        if (!actual.keys.containsAll(required) || !(required + optional).containsAll(actual.keys)) {
            fail(category, "$context has missing or unknown fields")
        }
    }

    private fun objectValue(
        value: BridgeJsonValue,
        context: String,
    ): Map<String, BridgeJsonValue> =
        (value as? BridgeJsonValue.ObjectValue)?.values
            ?: fail(BridgeProtocolCategory.INVALID_PAYLOAD, "$context must be an object")

    private fun nullableObject(
        value: BridgeJsonValue,
        context: String,
    ): Map<String, BridgeJsonValue>? =
        if (value is BridgeJsonValue.Null) null else objectValue(value, context)

    private fun array(
        value: BridgeJsonValue,
        context: String,
    ): List<BridgeJsonValue> =
        (value as? BridgeJsonValue.ArrayValue)?.values
            ?: fail(BridgeProtocolCategory.INVALID_PAYLOAD, "$context must be an array")

    private fun text(
        value: BridgeJsonValue,
        context: String,
    ): String =
        (value as? BridgeJsonValue.Text)?.value
            ?: fail(BridgeProtocolCategory.INVALID_PAYLOAD, "$context must be a string")

    private fun nullableText(
        value: BridgeJsonValue,
        context: String,
    ): String? = if (value is BridgeJsonValue.Null) null else text(value, context)

    private fun nonEmptyText(
        value: BridgeJsonValue,
        context: String,
    ): String =
        text(value, context).also {
            if (it.isEmpty()) fail(BridgeProtocolCategory.INVALID_VALUE, "$context must not be empty")
        }

    private fun bool(
        value: BridgeJsonValue,
        context: String,
    ): Boolean =
        (value as? BridgeJsonValue.Bool)?.value
            ?: fail(BridgeProtocolCategory.INVALID_PAYLOAD, "$context must be a boolean")

    private fun integral(
        value: BridgeJsonValue,
        context: String,
    ): Long =
        when (value) {
            is BridgeJsonValue.Integer -> value.value
            is BridgeJsonValue.Decimal -> {
                val number = value.value
                if (number % 1.0 != 0.0 || number < NEGATIVE_LONG_BOUNDARY_AS_DOUBLE || number >= POSITIVE_LONG_BOUNDARY_AS_DOUBLE) {
                    fail(BridgeProtocolCategory.INVALID_VALUE, "$context must be a signed-64 mathematical integer")
                }
                number.toLong()
            }
            else -> fail(BridgeProtocolCategory.INVALID_PAYLOAD, "$context must be an integer")
        }

    private fun nullableIntegral(
        value: BridgeJsonValue,
        context: String,
    ): Long? = if (value is BridgeJsonValue.Null) null else integral(value, context)

    private fun number(
        value: BridgeJsonValue,
        context: String,
    ): Double =
        when (value) {
            is BridgeJsonValue.Integer -> value.value.toDouble()
            is BridgeJsonValue.Decimal -> value.value
            else -> fail(BridgeProtocolCategory.INVALID_PAYLOAD, "$context must be a number")
        }.also { if (!it.isFinite()) fail(BridgeProtocolCategory.NON_FINITE_NUMBER, "$context must be finite") }

    private fun nonNegative(
        value: BridgeJsonValue,
        context: String,
    ): Long = integral(value, context).also { if (it < 0) fail(BridgeProtocolCategory.INVALID_VALUE, "$context must be non-negative") }

    private fun nullableNonNegative(
        value: BridgeJsonValue,
        context: String,
    ): Long? = if (value is BridgeJsonValue.Null) null else nonNegative(value, context)

    private fun positive(
        value: BridgeJsonValue,
        context: String,
    ): Long = integral(value, context).also { if (it <= 0) fail(BridgeProtocolCategory.INVALID_VALUE, "$context must be positive") }

    private fun stringArray(
        value: BridgeJsonValue,
        context: String,
    ): List<String> = array(value, context).map { text(it, "$context item") }

    private fun runId(value: BridgeJsonValue): String = opaque(value, runIdPattern, "run ID")

    private fun nullableRunId(value: BridgeJsonValue): String? =
        if (value is BridgeJsonValue.Null) null else runId(value)

    private fun opaque(
        value: BridgeJsonValue,
        pattern: Regex,
        context: String,
    ): String = text(value, context).also { if (!pattern.matches(it)) fail(BridgeProtocolCategory.INVALID_VALUE, "$context is invalid") }

    private fun resourceId(value: BridgeJsonValue): String =
        text(value, "resourceId").also { if (!configResourceIdPattern.matches(it)) fail(BridgeProtocolCategory.INVALID_VALUE, "resourceId is invalid") }

    private fun tokenizerResourceId(value: BridgeJsonValue): String =
        text(value, "resourceId").also { if (!tokenizerResourceIdPattern.matches(it)) fail(BridgeProtocolCategory.INVALID_VALUE, "resourceId is invalid") }

    private fun sha256(value: BridgeJsonValue): String =
        text(value, "treeSha256").also { if (!sha256Pattern.matches(it)) fail(BridgeProtocolCategory.INVALID_VALUE, "treeSha256 is invalid") }

    private fun absolutePath(
        value: BridgeJsonValue,
        context: String,
    ): String = text(value, context).also { if (it.isEmpty() || !it.startsWith('/') || '\u0000' in it) fail(BridgeProtocolCategory.INVALID_VALUE, "$context must be an absolute path") }

    private fun boundedAbsolutePath(
        value: BridgeJsonValue,
        context: String,
    ): String =
        absolutePath(value, context).also {
            if (strictUtf8(it).size > 4096) {
                fail(BridgeProtocolCategory.INVALID_VALUE, "$context exceeds its UTF-8 byte limit")
            }
        }

    private fun canonicalLabel(
        value: BridgeJsonValue,
        context: String,
    ): String = text(value, context).also { requireCanonical(it, context) }

    /** A deck or note-type name: [AnkiTargetNames] admits ZWNJ and ZWJ there, unlike run labels. */
    private fun canonicalTargetName(
        value: BridgeJsonValue,
        context: String,
    ): String = text(value, context).also { requireCanonical(it, context, allowNameJoiners = true) }

    /**
     * Canonical label that may also be empty. Only the video episode name uses
     * this: an unusable SAF display name deliberately travels as "", which the
     * engine honours and the bridge turns into a bare card source field.
     */
    private fun emptyableCanonicalLabel(
        value: BridgeJsonValue,
        context: String,
    ): String = text(value, context).also { if (it.isNotEmpty()) requireCanonical(it, context) }

    private fun nullableCanonicalLabel(
        value: BridgeJsonValue,
        context: String,
    ): String? = if (value is BridgeJsonValue.Null) null else canonicalLabel(value, context)

    private fun requireCanonical(
        value: String,
        context: String,
        allowNameJoiners: Boolean = false,
    ) {
        // isNfc is false for malformed UTF-16, so the code-point scans only see valid scalars.
        if (
            value.isEmpty() ||
            !UnicodeContractV151.isNfc(value) ||
            UnicodeContractV151.hasLeadingOrTrailingPythonWhitespace(value) ||
            (if (allowNameJoiners) AnkiTargetNames.containsRefused(value) else containsCategoryC(value))
        ) {
            fail(BridgeProtocolCategory.INVALID_VALUE, "$context is not a canonical non-empty string")
        }
    }

    private fun containsCategoryC(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val first = value[index]
            val codePoint =
                if (first.isHighSurrogate()) {
                    Character.toCodePoint(first, value[index + 1]).also { index += 2 }
                } else {
                    first.code.also { index += 1 }
                }
            if (UnicodeContractV151.isCategoryC(codePoint)) return true
        }
        return false
    }

    private fun requireOneOf(
        value: String,
        allowed: Set<String>,
        context: String,
    ) {
        if (value !in allowed) fail(BridgeProtocolCategory.INVALID_VALUE, "$context is invalid")
    }

    private fun miningLanguage(value: BridgeJsonValue): String =
        text(value, "language").also {
            if (!languageCodePattern.matches(it)) fail(BridgeProtocolCategory.INVALID_VALUE, "language is invalid")
        }

    private fun requireMinimum(
        value: Double,
        minimum: Double,
        context: String,
    ) {
        if (value < minimum) fail(BridgeProtocolCategory.INVALID_VALUE, "$context is below its minimum")
    }

    private fun strictUtf8(raw: String): ByteArray {
        requireScalars(raw, "bridge JSON")
        val encoder =
            StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        val capacity = minOf(MAX_ENVELOPE_UTF8_BYTES.toLong() + 1, maxOf(1L, raw.length.toLong() * 3)).toInt()
        val buffer = ByteBuffer.allocate(capacity)
        val input = CharBuffer.wrap(raw)
        val encoded = encoder.encode(input, buffer, true)
        if (encoded.isError) fail(BridgeProtocolCategory.INVALID_UTF8, "bridge JSON contains an invalid Unicode scalar")
        if (encoded.isOverflow) fail(BridgeProtocolCategory.INPUT_TOO_LARGE, "bridge JSON exceeds 32 MiB UTF-8")
        val flushed = encoder.flush(buffer)
        if (flushed.isError) fail(BridgeProtocolCategory.INVALID_UTF8, "bridge JSON contains an invalid Unicode scalar")
        if (flushed.isOverflow || input.hasRemaining() || buffer.position() > MAX_ENVELOPE_UTF8_BYTES) {
            fail(BridgeProtocolCategory.INPUT_TOO_LARGE, "bridge JSON exceeds 32 MiB UTF-8")
        }
        return ByteArray(buffer.position()).also { bytes ->
            buffer.flip()
            buffer.get(bytes)
        }
    }

    private fun requireScalars(
        value: String,
        context: String,
    ) {
        if (UnicodeContractV151.scalarCount(value) == null) {
            fail(BridgeProtocolCategory.INVALID_UTF8, "$context contains an invalid Unicode scalar")
        }
    }

    private fun rejectOversizedJsonNumbers(raw: String) {
        var index = 0
        var inString = false
        var escaped = false
        while (index < raw.length) {
            val current = raw[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    current == '\\' -> escaped = true
                    current == '"' -> inString = false
                }
                index += 1
                continue
            }
            if (current == '"') {
                inString = true
                index += 1
                continue
            }
            if (current != '-' && current !in '0'..'9') {
                index += 1
                continue
            }
            val start = index
            if (raw[index] == '-') {
                index += 1
                if (index == raw.length || raw[index] !in '0'..'9') continue
            }
            if (raw[index] == '0') {
                index += 1
            } else {
                while (index < raw.length && raw[index] in '0'..'9') index += 1
            }
            if (index < raw.length && raw[index] == '.') {
                val fraction = index
                index += 1
                if (index == raw.length || raw[index] !in '0'..'9') {
                    index = fraction
                } else {
                    while (index < raw.length && raw[index] in '0'..'9') index += 1
                }
            }
            if (index < raw.length && raw[index] in "eE") {
                val exponent = index
                index += 1
                if (index < raw.length && raw[index] in "+-") index += 1
                if (index == raw.length || raw[index] !in '0'..'9') {
                    index = exponent
                } else {
                    while (index < raw.length && raw[index] in '0'..'9') index += 1
                }
            }
            if (index - start > MAX_JSON_NUMBER_CHARS) {
                fail(BridgeProtocolCategory.NUMERIC_TOKEN_TOO_LONG, "JSON number exceeds 1000 characters")
            }
        }
    }

    private fun expectNext(
        parser: JsonParser,
        token: JsonToken,
        message: String,
        category: BridgeProtocolCategory,
    ) {
        if (parser.nextToken() != token) fail(category, message)
    }

    private fun missing(context: String): Nothing = fail(BridgeProtocolCategory.INVALID_PAYLOAD, "$context is missing")

    private fun fail(
        category: BridgeProtocolCategory,
        message: String,
        cause: Throwable? = null,
    ): Nothing = throw BridgeProtocolException(category, message, cause)

    /** [fail] with the classification recorded first. */
    private fun failDecode(
        category: BridgeProtocolCategory,
        message: String,
        bytes: Int,
        cause: Throwable,
        logFailure: Boolean,
    ): Nothing {
        if (logFailure) warnDecode(category, bytes, cause)
        fail(category, message, cause)
    }

    /**
     * Records why an envelope was rejected.
     *
     * Every caller collapses the whole [BridgeProtocolException] family onto one user string, so a
     * malformed envelope, a size-limit rejection and a duplicate key are indistinguishable in the
     * field without this. The envelope itself is never logged: it carries mined Japanese sentences
     * and curation candidate text, and its size is the only property of it that is safe to record.
     */
    private fun warnDecode(
        category: BridgeProtocolCategory,
        bytes: Int,
        cause: Throwable,
    ) {
        AppLog.w(
            LogComponent.BRIDGE,
            "codec.decode",
            cause,
            "category" to category.name,
            "bytes" to bytes,
            "outcome" to "fail",
        )
    }

    private val ANKI_FIELDS =
        setOf(
            "word", "sentence", "definition", "glossary", "picture", "audio", "expression_furigana",
            "expression_reading", "sentence_furigana", "sentence_reading", "pitch_position", "pitch_category",
            "pitch_graph", "pitch_text", "frequency", "frequency_sort", "source", "expression_audio",
            "sentence_translation", "language",
        )
    private val MARKER_FIELDS = setOf("word_and_sentence", "click", "sentence", "audio")
    private const val JAPANESE_LANGUAGE = "ja"
    private const val MAX_LANGUAGE_PROFILES = 64
    /**
     * `LANGUAGE_SCOPED_FIELDS` minus desktop's two downloader fields; pinned by
     * `tools/engine-sync/tests/test_language_scoped_fields_mirror.py`, as is [ANKI_FIELDS].
     */
    private val SCOPED_DEFAULT_KEYS =
        setOf(
            "dictionary_chain", "frequency_chain", "pitch_chain", "expression_audio_chain", "allowed_pos",
            "excluded_subtypes", "excluded_wordsets", "exclude_hiragana_only_words", "exclude_katakana_only_words",
            "known_words_match_kana_variants", "anki_fields", "anki_deck_name", "anki_note_type", "card_type",
            "blacklist_path", "whitelist_path", "use_blacklist", "use_whitelist", "excluded_decks", "script_variant",
            "reading_tone_color", "use_subtitle_regex_filter", "subtitle_regex_filter", "subtitle_regex_replacement",
            "min_frequency_rank", "max_frequency_rank", "frequency_keep_unranked", "pitch_category_format",
            "card_type_marker_fields", "max_sentence_chars",
        )
    /** `config.config._SCRIPT_VARIANT_IDS`; config_map narrows it to the active profile's offer. */
    private val SCRIPT_VARIANTS = setOf("", "simplified", "traditional", "br", "pt")

    private object PythonCanonicalEscapes : CharacterEscapes() {
        private val escapeCodes =
            standardAsciiEscapesForJSON().also { codes ->
                for (codePoint in 0..0x1f) {
                    if (!usesShortEscape(codePoint)) codes[codePoint] = ESCAPE_CUSTOM
                }
            }
        private const val HEX = "0123456789abcdef"

        override fun getEscapeCodesForAscii(): IntArray = escapeCodes

        override fun getEscapeSequence(codePoint: Int): SerializedString? =
            if (codePoint in 0..0x1f && !usesShortEscape(codePoint)) {
                SerializedString("\\u00${HEX[(codePoint ushr 4) and 0x0f]}${HEX[codePoint and 0x0f]}")
            } else {
                null
            }

        private fun usesShortEscape(codePoint: Int): Boolean =
            codePoint == 0x08 || codePoint == 0x09 || codePoint == 0x0a || codePoint == 0x0c || codePoint == 0x0d
    }
}
