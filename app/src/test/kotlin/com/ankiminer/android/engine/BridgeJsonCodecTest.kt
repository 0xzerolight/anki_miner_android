package com.ankiminer.android.engine

import com.ankiminer.android.data.settings.AppSettings
import com.ankiminer.android.data.settings.EngineSettingsSnapshotMapper
import com.ankiminer.android.mining.CurationBlockBox
import com.ankiminer.android.mining.CurationCandidate
import com.ankiminer.android.mining.CurationClipWindow
import com.ankiminer.android.mining.CurationLineExpansion
import com.ankiminer.android.mining.CurationPage
import com.ankiminer.android.mining.CurationPageContext
import com.ankiminer.android.mining.CurationRequest
import com.ankiminer.android.mining.CurationSelection
import com.ankiminer.android.mining.CurationSentence
import com.ankiminer.android.mining.NotMinedGroup
import com.ankiminer.android.mining.NotMinedReason
import com.ankiminer.android.mining.ProcessingResult
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonToken
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val DEFINE_RUN_ID = "run_00000000000000000000000000000000"

class BridgeJsonCodecTest {
    @Test
    fun `all committed valid mining protocol fixtures decode`() {
        fixtures("contracts/mining_protocol_v1.json", "valid").forEach { fixture ->
            try {
                BridgeJsonCodec.decode(fixture.message)
            } catch (error: Throwable) {
                throw AssertionError("Valid fixture failed: ${fixture.name}", error)
            }
        }
    }

    @Test
    fun `all committed invalid mining protocol fixtures fail closed`() {
        fixtures("contracts/mining_protocol_v1.json", "invalid").forEach { fixture ->
            assertThrows("Invalid fixture decoded: ${fixture.name}", BridgeProtocolException::class.java) {
                BridgeJsonCodec.decode(fixture.message)
            }
        }
    }

    @Test
    fun `all committed valid engine event fixtures decode`() {
        fixtures("contracts/engine_events_v1.json", "valid").forEach { fixture ->
            try {
                BridgeJsonCodec.decode(fixture.message)
            } catch (error: Throwable) {
                throw AssertionError("Valid fixture failed: ${fixture.name}", error)
            }
        }
    }

    @Test
    fun `all committed invalid engine event fixtures fail closed`() {
        fixtures("contracts/engine_events_v1.json", "invalid").forEach { fixture ->
            assertThrows("Invalid fixture decoded: ${fixture.name}", BridgeProtocolException::class.java) {
                BridgeJsonCodec.decode(fixture.message)
            }
        }
    }

    @Test
    fun `all committed tokenizer protocol fixtures match the Kotlin codec`() {
        fixtures("contracts/tokenizer_protocol_v1.json", "valid").forEach { fixture ->
            try {
                BridgeJsonCodec.decode(fixture.message)
            } catch (error: Throwable) {
                throw AssertionError("Valid fixture failed: ${fixture.name}", error)
            }
        }
        fixtures("contracts/tokenizer_protocol_v1.json", "invalid").forEach { fixture ->
            assertThrows("Invalid fixture decoded: ${fixture.name}", BridgeProtocolException::class.java) {
                BridgeJsonCodec.decode(fixture.message)
            }
        }
    }

    @Test
    fun `fixed requests use compact deterministic envelopes`() {
        val runId = "run_${"a".repeat(32)}"
        val hash = "b".repeat(64)
        assertEquals(
            "{\"schemaVersion\":1,\"type\":\"bootstrap.initialize\",\"payload\":{\"filesDir\":\"/data/user/0/app/files\"}}",
            BridgeJsonCodec.encodeBootstrapInitialize("/data/user/0/app/files"),
        )
        assertEquals(
            "{\"schemaVersion\":1,\"type\":\"tokenizer.configure\",\"payload\":{\"dicDir\":\"/files/unidic\",\"resourceId\":\"unidic-lite-1\",\"treeSha256\":\"$hash\",\"backend\":\"s1a\"}}",
            BridgeJsonCodec.encodeTokenizerConfigure(
                TokenizerConfiguration("/files/unidic", "unidic-lite-1", hash),
            ),
        )
        assertEquals(
            "{\"schemaVersion\":1,\"type\":\"job.cancel\",\"payload\":{\"runId\":\"$runId\"}}",
            BridgeJsonCodec.encodeJobCancel(runId),
        )
        assertEquals(
            "{\"schemaVersion\":1,\"type\":\"job.registration.accepted\",\"payload\":{\"runId\":\"$runId\"}}",
            BridgeJsonCodec.encodeRegistrationAccepted(runId),
        )
    }

    @Test
    fun `video run encoder preserves subtitle suffix and typed nulls`() {
        val raw = BridgeJsonCodec.encodeVideoRun(videoRequest(audioOnly = false))
        assertEquals(
            "{\"schemaVersion\":1,\"type\":\"mining.video.run\",\"payload\":{\"videoPath\":\"/proc/self/fd/8\",\"subtitlePath\":\"/cache/subtitle.SRT\",\"secondarySubtitlePath\":null,\"secondarySubtitleOffsetMs\":0,\"episodeName\":\"Episode 1\",\"seriesName\":\"Series\",\"sourceLabel\":null,\"audioTrackOverride\":null,\"audioOnly\":false,\"cacheDir\":\"/cache\",\"nativeLibraryDir\":\"/native\",\"configSnapshot\":{\"settings\":{},\"androidTtsEnabled\":false}}}",
            raw,
        )
        assertTrue(BridgeJsonCodec.decode(raw) is BridgeMessage.VideoRun)
    }

    @Test
    fun `video run encoder writes audio only as a JSON boolean`() {
        val raw = BridgeJsonCodec.encodeVideoRun(videoRequest(audioOnly = true))
        var audioOnlyFound = false

        JsonFactory().createParser(raw).use { parser ->
            while (parser.nextToken() != null) {
                if (parser.currentToken() == JsonToken.FIELD_NAME && parser.currentName() == "audioOnly") {
                    assertEquals(JsonToken.VALUE_TRUE, parser.nextToken())
                    audioOnlyFound = true
                }
            }
        }

        assertTrue(audioOnlyFound)
    }

    @Test
    fun `video run encoder emits the exact payload key set`() {
        val raw = BridgeJsonCodec.encodeVideoRun(videoRequest(audioOnly = false))
        val payloadKeys = linkedSetOf<String>()

        JsonFactory().createParser(raw).use { parser ->
            assertEquals(JsonToken.START_OBJECT, parser.nextToken())
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                assertEquals(JsonToken.FIELD_NAME, parser.currentToken())
                val fieldName = parser.currentName()
                parser.nextToken()
                if (fieldName != "payload") {
                    parser.skipChildren()
                    continue
                }
                assertEquals(JsonToken.START_OBJECT, parser.currentToken())
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    assertEquals(JsonToken.FIELD_NAME, parser.currentToken())
                    payloadKeys += parser.currentName()
                    parser.nextToken()
                    parser.skipChildren()
                }
            }
        }

        assertEquals(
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
            payloadKeys,
        )
    }

    @Test
    fun `video run round trip preserves an empty episode name`() {
        val request = videoRequest(audioOnly = false).copy(episodeName = "")

        assertEquals(
            BridgeMessage.VideoRun(request),
            BridgeJsonCodec.decode(BridgeJsonCodec.encodeVideoRun(request)),
        )
    }

    @Test
    fun `video run encode decode round trip preserves both audio only values`() {
        listOf(true, false).forEach { audioOnly ->
            val request = videoRequest(audioOnly)

            assertEquals(
                BridgeMessage.VideoRun(request),
                BridgeJsonCodec.decode(BridgeJsonCodec.encodeVideoRun(request)),
            )
        }
    }

    @Test
    fun `video run settings carry the mining language and its profile card fields`() {
        val settings =
            mapOf(
                "language" to BridgeJsonValue.Text("he"),
                "script_variant" to BridgeJsonValue.Text(""),
                "reading_tone_color" to BridgeJsonValue.Bool(false),
                "anki_fields" to
                    BridgeJsonValue.ObjectValue(
                        mapOf("transliteration" to BridgeJsonValue.Text("Transliteration")),
                    ),
            )
        val request = videoRequest(audioOnly = false).copy(configSnapshot = MiningConfigSnapshot(settings))

        assertEquals(
            BridgeMessage.VideoRun(request),
            BridgeJsonCodec.decode(BridgeJsonCodec.encodeVideoRun(request)),
        )
    }

    @Test
    fun `a Japanese snapshot refuses another language's card field`() {
        val settings =
            mapOf(
                "anki_fields" to
                    BridgeJsonValue.ObjectValue(
                        mapOf("transliteration" to BridgeJsonValue.Text("Transliteration")),
                    ),
            )
        val request = videoRequest(audioOnly = false).copy(configSnapshot = MiningConfigSnapshot(settings))

        // The encoder self-checks through the decoder, so it already refuses to write this snapshot.
        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.encodeVideoRun(request) }
    }

    @Test
    fun `only another language's snapshot carries the device voice`() {
        val deviceVoice =
            BridgeJsonValue.ArrayValue(
                listOf(
                    BridgeJsonValue.ObjectValue(
                        mapOf(
                            "kind" to BridgeJsonValue.Text("pack"),
                            "pack_id" to BridgeJsonValue.Text("forvo-he"),
                        ),
                    ),
                    BridgeJsonValue.ObjectValue(
                        mapOf(
                            "kind" to BridgeJsonValue.Text("android_tts"),
                            "enabled" to BridgeJsonValue.Bool(true),
                        ),
                    ),
                ),
            )
        val hebrew =
            videoRequest(audioOnly = false).copy(
                configSnapshot =
                    MiningConfigSnapshot(
                        mapOf("language" to BridgeJsonValue.Text("he"), "expression_audio_chain" to deviceVoice),
                    ),
            )
        assertEquals(BridgeMessage.VideoRun(hebrew), BridgeJsonCodec.decode(BridgeJsonCodec.encodeVideoRun(hebrew)))

        val japanese =
            videoRequest(audioOnly = false).copy(
                configSnapshot = MiningConfigSnapshot(mapOf("expression_audio_chain" to deviceVoice)),
            )
        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.encodeVideoRun(japanese) }

        val namedVoice =
            BridgeJsonValue.ArrayValue(
                listOf(
                    BridgeJsonValue.ObjectValue(
                        mapOf(
                            "kind" to BridgeJsonValue.Text("android_tts"),
                            "pack_id" to BridgeJsonValue.Text("voice"),
                        ),
                    ),
                ),
            )
        val malformed =
            videoRequest(audioOnly = false).copy(
                configSnapshot =
                    MiningConfigSnapshot(
                        mapOf("language" to BridgeJsonValue.Text("he"), "expression_audio_chain" to namedVoice),
                    ),
            )
        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.encodeVideoRun(malformed) }
    }

    @Test
    fun `a snapshot carrying Jisho is refused now that desktop v3_8_0 removed it`() {
        val jishoEntry =
            BridgeJsonValue.ArrayValue(
                listOf(
                    BridgeJsonValue.ObjectValue(
                        mapOf(
                            "kind" to BridgeJsonValue.Text("jisho"),
                            "dict_id" to BridgeJsonValue.Null,
                            "enabled" to BridgeJsonValue.Bool(true),
                        ),
                    ),
                ),
            )
        listOf(
            mapOf("dictionary_chain" to jishoEntry),
            mapOf("jisho_delay" to BridgeJsonValue.Decimal(1.0)),
        ).forEach { settings ->
            val request = videoRequest(audioOnly = false).copy(configSnapshot = MiningConfigSnapshot(settings))
            assertThrows(settings.keys.single(), BridgeProtocolException::class.java) {
                BridgeJsonCodec.encodeVideoRun(request)
            }
        }
    }

    @Test
    fun `a Japanese snapshot maps the Language field`() {
        val settings =
            mapOf(
                "anki_fields" to BridgeJsonValue.ObjectValue(mapOf("language" to BridgeJsonValue.Text("Language"))),
            )
        val request = videoRequest(audioOnly = false).copy(configSnapshot = MiningConfigSnapshot(settings))

        assertEquals(BridgeMessage.VideoRun(request), BridgeJsonCodec.decode(BridgeJsonCodec.encodeVideoRun(request)))
    }

    @Test
    fun `video run decoder rejects a missing audio only field`() {
        val fixture =
            fixtures("contracts/mining_protocol_v1.json", "invalid")
                .first { it.name == "video request missing required audio only" }

        assertThrows(BridgeProtocolException::class.java) {
            BridgeJsonCodec.decode(fixture.message)
        }
    }

    @Test
    fun `video run round trip carries a secondary subtitle and its signed offset`() {
        listOf(-300_000L, -1_500L, 0L, 300_000L).forEach { offsetMs ->
            val request =
                videoRequest(audioOnly = false).copy(
                    secondarySubtitlePath = "/cache/secondary.Ass",
                    secondarySubtitleOffsetMs = offsetMs,
                )

            assertEquals(
                BridgeMessage.VideoRun(request),
                BridgeJsonCodec.decode(BridgeJsonCodec.encodeVideoRun(request)),
            )
        }
    }

    @Test
    fun `lrc lyrics cross the bridge as a primary and a secondary subtitle`() {
        val request =
            videoRequest(audioOnly = true).copy(
                subtitlePath = "/cache/song.lrc",
                secondarySubtitlePath = "/cache/translation.LRC",
            )

        assertEquals(
            BridgeMessage.VideoRun(request),
            BridgeJsonCodec.decode(BridgeJsonCodec.encodeVideoRun(request)),
        )
    }

    @Test
    fun `video run decoder accepts an integral offset spelled as a decimal`() {
        val decoded =
            BridgeJsonCodec.decode(videoRunWithSecondary(path = "\"/cache/secondary.vtt\"", offsetMs = "500.0"))
                as BridgeMessage.VideoRun

        assertEquals("/cache/secondary.vtt", decoded.request.secondarySubtitlePath)
        assertEquals(500L, decoded.request.secondarySubtitleOffsetMs)
    }

    @Test
    fun `video run decoder fails closed on a bad secondary subtitle`() {
        listOf(
            Triple("\"cache/secondary.srt\"", "0", BridgeProtocolCategory.INVALID_VALUE),
            Triple("\"/cache/secondary.txt\"", "0", BridgeProtocolCategory.INVALID_VALUE),
            Triple("\"\"", "0", BridgeProtocolCategory.INVALID_VALUE),
            Triple("7", "0", BridgeProtocolCategory.INVALID_PAYLOAD),
            Triple("null", "300001", BridgeProtocolCategory.INVALID_VALUE),
            Triple("null", "-300001", BridgeProtocolCategory.INVALID_VALUE),
            Triple("null", "1.5", BridgeProtocolCategory.INVALID_VALUE),
            Triple("null", "true", BridgeProtocolCategory.INVALID_PAYLOAD),
            Triple("null", "null", BridgeProtocolCategory.INVALID_PAYLOAD),
            // Both keys are required, like every other video run field.
            Triple(null, "0", BridgeProtocolCategory.INVALID_PAYLOAD),
            Triple("null", null, BridgeProtocolCategory.INVALID_PAYLOAD),
        ).forEach { (path, offsetMs, category) ->
            assertEquals(
                "$path / $offsetMs",
                category,
                protocolFailure { BridgeJsonCodec.decode(videoRunWithSecondary(path, offsetMs)) }.category,
            )
        }
    }

    /** A video run whose two secondary-subtitle values are raw JSON; null leaves the key out. */
    private fun videoRunWithSecondary(
        path: String?,
        offsetMs: String?,
    ): String {
        val secondary =
            buildString {
                path?.let { append(""""secondarySubtitlePath":$it,""") }
                offsetMs?.let { append(""""secondarySubtitleOffsetMs":$it,""") }
            }
        return """{"schemaVersion":1,"type":"mining.video.run","payload":{"videoPath":"/proc/self/fd/8",""" +
            """"subtitlePath":"/cache/subtitle.SRT",$secondary"episodeName":"Episode 1",""" +
            """"seriesName":"Series","sourceLabel":null,"audioTrackOverride":null,"audioOnly":false,""" +
            """"cacheDir":"/cache","nativeLibraryDir":"/native",""" +
            """"configSnapshot":{"settings":{},"androidTtsEnabled":false}}}"""
    }

    @Test
    fun `text reading run encoder preserves text suffix and typed nulls`() {
        val raw = BridgeJsonCodec.encodeReadingRun(readingRequest())

        assertEquals(
            "{\"schemaVersion\":1,\"type\":\"mining.reading.run\",\"payload\":{\"sourceKind\":\"text\",\"sourcePath\":\"/cache/pasted.text\",\"imageArchivePath\":null,\"seriesName\":null,\"stagingRoot\":\"/cache\",\"cacheDir\":\"/cache\",\"nativeLibraryDir\":\"/native\",\"configSnapshot\":{\"settings\":{},\"androidTtsEnabled\":false}}}",
            raw,
        )
    }

    @Test
    fun `text reading run encode decode round trip preserves request`() {
        val request = readingRequest()

        assertEquals(
            request,
            (BridgeJsonCodec.decode(BridgeJsonCodec.encodeReadingRun(request)) as BridgeMessage.ReadingRun).request,
        )
    }

    @Test
    fun `text reading run rejects a txt source suffix`() {
        assertThrows(BridgeProtocolException::class.java) {
            BridgeJsonCodec.encodeReadingRun(readingRequest(sourcePath = "/cache/pasted.txt"))
        }
    }

    @Test
    fun `txt reading run rejects a text source suffix`() {
        assertThrows(BridgeProtocolException::class.java) {
            BridgeJsonCodec.encodeReadingRun(
                readingRequest(
                    sourceKind = ReadingMiningSourceKind.TXT,
                    sourcePath = "/cache/pasted.text",
                ),
            )
        }
    }

    @Test
    fun `text reading run rejects subtitle and mokuro metadata`() {
        listOf(
            readingRequest(seriesName = "Series"),
            readingRequest(imageArchivePath = "/cache/pasted.zip"),
        ).forEach { request ->
            assertThrows(BridgeProtocolException::class.java) {
                BridgeJsonCodec.encodeReadingRun(request)
            }
        }
    }

    @Test
    fun `text reading run rejects a source outside the staging root`() {
        assertThrows(BridgeProtocolException::class.java) {
            BridgeJsonCodec.encodeReadingRun(readingRequest(sourcePath = "/outside/pasted.text"))
        }
    }

    @Test
    fun `curation request is typed and response validates candidate ownership`() {
        val request = curationRequest()
        val rawRequest =
            """{"schemaVersion":1,"type":"curation.request","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","audioIndex":null,"candidates":[{"candidateId":"${request.candidates.single().candidateId}","minedForm":"猫","surface":"猫","lemma":"猫","reading":"ネコ","expressionReading":"ねこ","partOfSpeech":null,"frequencyRank":12,"occurrenceCount":2,"defaultSentenceId":"${request.candidates.single().defaultSentenceId}","sentences":[{"sentenceId":"${request.candidates.single().defaultSentenceId}","sentence":"猫だ。","sentenceFurigana":"猫[ねこ]だ。","sentenceReading":"ねこだ。","startTime":1.0,"endTime":2.0,"duration":1.0}]}]}}"""
        assertEquals(request, (BridgeJsonCodec.decode(rawRequest) as BridgeMessage.CurationNeeded).request)

        val accepted = BridgeJsonCodec.encodeCurationResponse(request, listOf(CurationSelection(request.candidates.single().candidateId, null)))
        val response = BridgeJsonCodec.decode(accepted, request.runId, request.requestId)
        assertTrue(response is BridgeMessage.CurationResponse)

        assertThrows(BridgeProtocolException::class.java) {
            BridgeJsonCodec.encodeCurationResponse(
                request,
                listOf(CurationSelection("candidate_${"f".repeat(32)}", null)),
            )
        }
    }

    @Test
    fun `curation sentence decodes an optional mokuro page context`() {
        val request = curationRequest()
        val raw =
            curationRequestJson(
                request,
                ""","imageEntry":"page_003.jpg","blockBox":[10,20,30,40],"locationLabel":"Page 3, panel 2"""",
            )

        val decoded = (BridgeJsonCodec.decode(raw) as BridgeMessage.CurationNeeded).request
        assertEquals(
            CurationPageContext("page_003.jpg", CurationBlockBox(10, 20, 30, 40), "Page 3, panel 2"),
            decoded.candidates.single().sentences.single().pageContext,
        )
    }

    @Test
    fun `curation sentence page context is null without the optional keys`() {
        val request = curationRequest()
        val raw = curationRequestJson(request, "")

        val decoded = (BridgeJsonCodec.decode(raw) as BridgeMessage.CurationNeeded).request
        assertNull(decoded.candidates.single().sentences.single().pageContext)
    }

    @Test
    fun `curation sentence rejects a partial page context`() {
        val request = curationRequest()
        listOf(
            ""","imageEntry":"page_003.jpg"""",
            ""","blockBox":[10,20,30,40]""",
            ""","locationLabel":"Page 3, panel 2"""",
        ).forEach { extra ->
            assertEquals(
                extra,
                BridgeProtocolCategory.INVALID_PAYLOAD,
                protocolFailure { BridgeJsonCodec.decode(curationRequestJson(request, extra)) }.category,
            )
        }
    }

    @Test
    fun `curation sentence rejects a block box with the wrong element count`() {
        val request = curationRequest()
        val raw =
            curationRequestJson(
                request,
                ""","imageEntry":"page_003.jpg","blockBox":[10,20,30],"locationLabel":"Page 3"""",
            )

        assertEquals(
            BridgeProtocolCategory.INVALID_PAYLOAD,
            protocolFailure { BridgeJsonCodec.decode(raw) }.category,
        )
    }

    @Test
    fun `curation sentence rejects a non-integral block box value`() {
        val request = curationRequest()
        val raw =
            curationRequestJson(
                request,
                ""","imageEntry":"page_003.jpg","blockBox":[10.5,20,30,40],"locationLabel":"Page 3"""",
            )

        assertEquals(
            BridgeProtocolCategory.INVALID_VALUE,
            protocolFailure { BridgeJsonCodec.decode(raw) }.category,
        )
    }

    @Test
    fun `curation sentence rejects an empty image entry`() {
        val request = curationRequest()
        val raw =
            curationRequestJson(
                request,
                ""","imageEntry":"","blockBox":[10,20,30,40],"locationLabel":"Page 3"""",
            )

        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
    }

    @Test
    fun `curation sentence decodes its automatic merge and translation`() {
        val request = curationRequest()
        val raw = curationRequestJson(request, ""","linesAfter":2,"translation":"It's a cat."""")

        val sentence = (BridgeJsonCodec.decode(raw) as BridgeMessage.CurationNeeded).request.candidates.single()
            .sentences.single()
        assertEquals(CurationLineExpansion(0, 2), sentence.autoExpansion)
        assertEquals("It's a cat.", sentence.translation)
    }

    @Test
    fun `curation sentence without a merge or translation decodes both as absent`() {
        val sentence =
            (BridgeJsonCodec.decode(curationRequestJson(curationRequest(), "")) as BridgeMessage.CurationNeeded)
                .request.candidates.single().sentences.single()

        assertNull(sentence.autoExpansion)
        assertNull(sentence.translation)
    }

    @Test
    fun `curation sentence rejects an out-of-range merge count or an empty translation`() {
        val request = curationRequest()
        listOf(
            ""","linesBefore":0""",
            ""","linesAfter":101""",
            ""","linesAfter":1.5""",
            ""","translation":""""",
        ).forEach { extra ->
            assertEquals(
                extra,
                BridgeProtocolCategory.INVALID_VALUE,
                protocolFailure { BridgeJsonCodec.decode(curationRequestJson(request, extra)) }.category,
            )
        }
        assertEquals(
            BridgeProtocolCategory.INVALID_PAYLOAD,
            protocolFailure {
                BridgeJsonCodec.decode(curationRequestJson(request, ""","translation":null"""))
            }.category,
        )
    }

    @Test
    fun `null and empty curation selections remain distinct`() {
        val request = curationRequest()
        val cancelled = BridgeJsonCodec.encodeCurationResponse(request, null)
        val skipped = BridgeJsonCodec.encodeCurationResponse(request, emptyList())
        assertEquals(null, (BridgeJsonCodec.decode(cancelled) as BridgeMessage.CurationResponse).selection)
        assertEquals(emptyList<CurationSelection>(), (BridgeJsonCodec.decode(skipped) as BridgeMessage.CurationResponse).selection)
    }

    @Test
    fun `line expansion counts ride the selection wire and round-trip`() {
        val request = curationRequest()
        val candidate = request.candidates.single()

        val both =
            BridgeJsonCodec.encodeCurationResponse(
                request,
                listOf(CurationSelection(candidate.candidateId, candidate.defaultSentenceId, linesBefore = 2, linesAfter = 1)),
            )
        assertTrue(both.contains("\"linesBefore\":2"))
        assertTrue(both.contains("\"linesAfter\":1"))
        val decoded = (BridgeJsonCodec.decode(both) as BridgeMessage.CurationResponse).selection!!.single()
        assertEquals(2, decoded.linesBefore)
        assertEquals(1, decoded.linesAfter)

        val onlyBefore =
            BridgeJsonCodec.encodeCurationResponse(
                request,
                listOf(CurationSelection(candidate.candidateId, null, linesBefore = 1)),
            )
        assertTrue(onlyBefore.contains("\"linesBefore\":1"))
        assertFalse(onlyBefore.contains("linesAfter"))
        val decodedBefore = (BridgeJsonCodec.decode(onlyBefore) as BridgeMessage.CurationResponse).selection!!.single()
        assertEquals(1, decodedBefore.linesBefore)
        assertEquals(0, decodedBefore.linesAfter)
    }

    @Test
    fun `selection carries the clip window when one is set`() {
        val request = curationRequest()
        val candidate = request.candidates.single()

        val json =
            BridgeJsonCodec.encodeCurationResponse(
                request = request,
                selection =
                    listOf(
                        CurationSelection(
                            candidateId = candidate.candidateId,
                            sentenceId = candidate.defaultSentenceId,
                            clip = CurationClipWindow(12.4, 15.0),
                        ),
                    ),
                knownCandidateIds = emptyList(),
            )

        assertEquals(12.4, jsonDoubleField(json, "clipStart"), 1e-9)
        assertEquals(15.0, jsonDoubleField(json, "clipEnd"), 1e-9)
    }

    @Test
    fun `selection omits both clip keys when no window is set`() {
        val request = curationRequest()
        val candidate = request.candidates.single()

        val json =
            BridgeJsonCodec.encodeCurationResponse(
                request = request,
                selection = listOf(CurationSelection(candidateId = candidate.candidateId, sentenceId = candidate.defaultSentenceId)),
                knownCandidateIds = emptyList(),
            )

        // Never null, never a sentinel: the schema forbids the keys unless both are present.
        assertFalse(json.contains("clipStart"))
        assertFalse(json.contains("clipEnd"))
    }

    @Test
    fun `paged selection carries the clip window when one is set`() {
        val base = curationRequest()
        val page = CurationPage(pageIndex = 1, pageCount = 2, candidateStart = 1, totalCandidates = 2)
        val request = base.copy(page = page)
        val candidate = request.candidates.single()

        val json =
            BridgeJsonCodec.encodeCurationResponse(
                request = request,
                selection =
                    listOf(
                        CurationSelection(
                            candidateId = candidate.candidateId,
                            sentenceId = candidate.defaultSentenceId,
                            clip = CurationClipWindow(12.4, 15.0),
                        ),
                    ),
            )

        assertTrue(json.contains("\"type\":\"curation.page.response\""))
        assertEquals(12.4, jsonDoubleField(json, "clipStart"), 1e-9)
        assertEquals(15.0, jsonDoubleField(json, "clipEnd"), 1e-9)
    }

    @Test
    fun `paged selection omits both clip keys when no window is set`() {
        val base = curationRequest()
        val page = CurationPage(pageIndex = 1, pageCount = 2, candidateStart = 1, totalCandidates = 2)
        val request = base.copy(page = page)
        val candidate = request.candidates.single()

        val json =
            BridgeJsonCodec.encodeCurationResponse(
                request = request,
                selection = listOf(CurationSelection(candidateId = candidate.candidateId, sentenceId = candidate.defaultSentenceId)),
            )

        assertTrue(json.contains("\"type\":\"curation.page.response\""))
        assertFalse(json.contains("clipStart"))
        assertFalse(json.contains("clipEnd"))
    }

    @Test
    fun `zero line counts never reach the wire`() {
        val request = curationRequest()
        val raw =
            BridgeJsonCodec.encodeCurationResponse(
                request,
                listOf(CurationSelection(request.candidates.single().candidateId, null)),
            )

        assertFalse(raw.contains("linesBefore"))
        assertFalse(raw.contains("linesAfter"))
    }

    @Test
    fun `expansion without a sentence id round-trips`() {
        val request = curationRequest()
        val raw =
            BridgeJsonCodec.encodeCurationResponse(
                request,
                listOf(CurationSelection(request.candidates.single().candidateId, null, linesAfter = 3)),
            )

        val decoded = (BridgeJsonCodec.decode(raw) as BridgeMessage.CurationResponse).selection!!.single()
        assertEquals(null, decoded.sentenceId)
        assertEquals(3, decoded.linesAfter)
    }

    @Test
    fun `decode rejects out-of-range line expansion counts`() {
        val request = curationRequest()
        val candidateId = request.candidates.single().candidateId
        for (expansion in listOf("\"linesBefore\":0", "\"linesBefore\":-1", "\"linesAfter\":101", "\"linesAfter\":1.5")) {
            val raw =
                """{"schemaVersion":1,"type":"curation.response","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","selection":[{"candidateId":"$candidateId",$expansion}]}}"""
            assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
        }
    }

    @Test
    fun `encodes known candidate ids`() {
        val request = curationRequest()
        val candidateId = request.candidates.single().candidateId
        val raw =
            BridgeJsonCodec.encodeCurationResponse(
                request,
                emptyList(),
                knownCandidateIds = listOf(candidateId),
            )

        assertTrue(raw.contains("\"knownCandidateIds\":[\"$candidateId\"]"))
        val decoded = BridgeJsonCodec.decode(raw) as BridgeMessage.CurationResponse
        assertEquals(listOf(candidateId), decoded.knownCandidateIds)
    }

    @Test
    fun `omits known candidate ids when empty`() {
        val raw =
            BridgeJsonCodec.encodeCurationResponse(
                curationRequest(),
                emptyList(),
                knownCandidateIds = emptyList(),
            )

        assertFalse(raw.contains("knownCandidateIds"))
    }

    @Test
    fun `rejects a known candidate id outside the request`() {
        assertThrows(BridgeProtocolException::class.java) {
            BridgeJsonCodec.encodeCurationResponse(
                curationRequest(),
                emptyList(),
                knownCandidateIds = listOf("candidate_${"f".repeat(32)}"),
            )
        }
    }

    @Test
    fun `rejects a candidate that is both selected and known`() {
        val request = curationRequest()
        val candidateId = request.candidates.single().candidateId

        assertThrows(BridgeProtocolException::class.java) {
            BridgeJsonCodec.encodeCurationResponse(
                request,
                listOf(CurationSelection(candidateId, null)),
                knownCandidateIds = listOf(candidateId),
            )
        }
    }

    @Test
    fun `rejects duplicate known candidate ids`() {
        val request = curationRequest()
        val candidateId = request.candidates.single().candidateId

        assertThrows(BridgeProtocolException::class.java) {
            BridgeJsonCodec.encodeCurationResponse(
                request,
                emptyList(),
                knownCandidateIds = listOf(candidateId, candidateId),
            )
        }
    }

    @Test
    fun `decodes a curation response without known candidate ids`() {
        val request = curationRequest()
        val raw =
            """{"schemaVersion":1,"type":"curation.response","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","selection":[]}}"""

        assertEquals(
            emptyList<String>(),
            (BridgeJsonCodec.decode(raw) as BridgeMessage.CurationResponse).knownCandidateIds,
        )
    }

    @Test
    fun `decodes a curation response with known candidate ids`() {
        val request = curationRequest()
        val candidateId = request.candidates.single().candidateId
        val raw =
            """{"schemaVersion":1,"type":"curation.response","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","selection":[],"knownCandidateIds":["$candidateId"]}}"""

        assertEquals(
            listOf(candidateId),
            (BridgeJsonCodec.decode(raw) as BridgeMessage.CurationResponse).knownCandidateIds,
        )
    }

    @Test
    fun `rejects a curation response with duplicate known candidate ids`() {
        val request = curationRequest()
        val candidateId = request.candidates.single().candidateId
        val raw =
            """{"schemaVersion":1,"type":"curation.response","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","selection":[],"knownCandidateIds":["$candidateId","$candidateId"]}}"""

        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
    }

    @Test
    fun `rejects a decoded candidate that is both selected and known`() {
        val request = curationRequest()
        val candidateId = request.candidates.single().candidateId
        val raw =
            """{"schemaVersion":1,"type":"curation.response","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","selection":[{"candidateId":"$candidateId"}],"knownCandidateIds":["$candidateId"]}}"""

        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
    }

    @Test
    fun `still rejects an unknown field on a curation response`() {
        val request = curationRequest()
        val raw =
            """{"schemaVersion":1,"type":"curation.response","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","selection":[],"nope":1}}"""

        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
    }

    @Test
    fun `decodes a curation page response without known candidate ids`() {
        val request = curationRequest()
        val raw =
            """{"schemaVersion":1,"type":"curation.page.response","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","pageIndex":0,"selection":[]}}"""

        assertEquals(
            emptyList<String>(),
            (BridgeJsonCodec.decode(raw) as BridgeMessage.CurationPageResponse).knownCandidateIds,
        )
    }

    @Test
    fun `decodes a curation page response with known candidate ids`() {
        val request = curationRequest()
        val candidateId = request.candidates.single().candidateId
        val raw =
            """{"schemaVersion":1,"type":"curation.page.response","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","pageIndex":0,"selection":[],"knownCandidateIds":["$candidateId"]}}"""

        assertEquals(
            listOf(candidateId),
            (BridgeJsonCodec.decode(raw) as BridgeMessage.CurationPageResponse).knownCandidateIds,
        )
    }

    @Test
    fun `rejects a curation page response with duplicate known candidate ids`() {
        val request = curationRequest()
        val candidateId = request.candidates.single().candidateId
        val raw =
            """{"schemaVersion":1,"type":"curation.page.response","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","pageIndex":0,"selection":[],"knownCandidateIds":["$candidateId","$candidateId"]}}"""

        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
    }

    @Test
    fun `rejects a decoded page candidate that is both selected and known`() {
        val request = curationRequest()
        val candidateId = request.candidates.single().candidateId
        val raw =
            """{"schemaVersion":1,"type":"curation.page.response","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","pageIndex":0,"selection":[{"candidateId":"$candidateId"}],"knownCandidateIds":["$candidateId"]}}"""

        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
    }

    @Test
    fun `still rejects an unknown field on a curation page response`() {
        val request = curationRequest()
        val raw =
            """{"schemaVersion":1,"type":"curation.page.response","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","pageIndex":0,"selection":[],"nope":1}}"""

        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
    }

    @Test
    fun `paged curation preserves metadata and uses page-specific control messages`() {
        val base = curationRequest()
        val page = CurationPage(pageIndex = 1, pageCount = 2, candidateStart = 1, totalCandidates = 2)
        val request = base.copy(page = page)
        val candidate = request.candidates.single()
        val sentence = candidate.sentences.single()
        val rawRequest =
            """{"schemaVersion":1,"type":"curation.page.request","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","audioIndex":null,"pageIndex":1,"pageCount":2,"candidateStart":1,"totalCandidates":2,"candidates":[{"candidateId":"${candidate.candidateId}","minedForm":"猫","surface":"猫","lemma":"猫","reading":"ネコ","expressionReading":"ねこ","partOfSpeech":null,"frequencyRank":12,"occurrenceCount":2,"defaultSentenceId":"${candidate.defaultSentenceId}","sentences":[{"sentenceId":"${sentence.sentenceId}","sentence":"猫だ。","sentenceFurigana":"猫[ねこ]だ。","sentenceReading":"ねこだ。","startTime":1.0,"endTime":2.0,"duration":1.0}]}]}}"""

        assertEquals(request, (BridgeJsonCodec.decode(rawRequest) as BridgeMessage.CurationNeeded).request)
        val encoded =
            BridgeJsonCodec.encodeCurationResponse(
                request,
                listOf(CurationSelection(candidate.candidateId, null)),
            )
        val response = BridgeJsonCodec.decode(encoded) as BridgeMessage.CurationPageResponse
        assertEquals(page.pageIndex, response.pageIndex)
        assertEquals(candidate.candidateId, response.selection?.single()?.candidateId)

        val acknowledgement =
            BridgeJsonCodec.decode(
                """{"schemaVersion":1,"type":"curation.page.accepted","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","pageIndex":1,"finalPage":true}}""",
            ) as BridgeMessage.CurationPageAccepted
        assertEquals(1L, acknowledgement.pageIndex)
        assertTrue(acknowledgement.finalPage)
    }

    @Test
    fun `curation requests carry the run's audio index`() {
        val request = curationRequest()
        val withIndex = curationRequestJson(request, "").replace("\"audioIndex\":null", "\"audioIndex\":2")

        assertEquals(
            request.copy(audioIndex = 2L),
            (BridgeJsonCodec.decode(withIndex) as BridgeMessage.CurationNeeded).request,
        )
        assertNull(
            (BridgeJsonCodec.decode(curationRequestJson(request, "")) as BridgeMessage.CurationNeeded).request.audioIndex,
        )
    }

    @Test
    fun `a curation request with a negative or missing audio index is rejected`() {
        val raw = curationRequestJson(curationRequest(), "")

        assertEquals(
            BridgeProtocolCategory.INVALID_VALUE,
            protocolFailure {
                BridgeJsonCodec.decode(raw.replace("\"audioIndex\":null", "\"audioIndex\":-1"))
            }.category,
        )
        assertThrows(BridgeProtocolException::class.java) {
            BridgeJsonCodec.decode(raw.replace("\"audioIndex\":null,", ""))
        }
    }

    @Test
    fun `paged curation rejects inconsistent bounds and oversized envelopes`() {
        val request = curationRequest()
        val candidate = request.candidates.single()
        val sentence = candidate.sentences.single()
        val inconsistent =
            """{"schemaVersion":1,"type":"curation.page.request","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","audioIndex":null,"pageIndex":0,"pageCount":2,"candidateStart":1,"totalCandidates":2,"candidates":[{"candidateId":"${candidate.candidateId}","minedForm":"猫","surface":"猫","lemma":"猫","reading":"ネコ","expressionReading":"ねこ","partOfSpeech":null,"frequencyRank":12,"occurrenceCount":2,"defaultSentenceId":"${candidate.defaultSentenceId}","sentences":[{"sentenceId":"${sentence.sentenceId}","sentence":"猫だ。","sentenceFurigana":"","sentenceReading":"","startTime":1.0,"endTime":2.0,"duration":1.0}]}]}}"""
        assertEquals(
            BridgeProtocolCategory.INVALID_VALUE,
            protocolFailure { BridgeJsonCodec.decode(inconsistent) }.category,
        )

        val oversized =
            inconsistent.replace(
                "\"sentence\":\"猫だ。\"",
                "\"sentence\":\"${"猫".repeat(BridgeJsonCodec.MAX_CURATION_PAGE_UTF8_BYTES)}\"",
            )
        assertEquals(
            BridgeProtocolCategory.INPUT_TOO_LARGE,
            protocolFailure { BridgeJsonCodec.decode(oversized) }.category,
        )
    }

    @Test
    fun `expected opaque IDs reject stale control responses`() {
        val actualRun = "run_${"a".repeat(32)}"
        val staleRun = "run_${"b".repeat(32)}"
        val actualRequest = "curation_${"c".repeat(32)}"
        val staleRequest = "curation_${"d".repeat(32)}"
        val raw =
            """{"schemaVersion":1,"type":"curation.accepted","payload":{"runId":"$actualRun","requestId":"$actualRequest"}}"""

        assertEquals(BridgeProtocolCategory.STALE_RUN, protocolFailure { BridgeJsonCodec.decode(raw, staleRun, actualRequest) }.category)
        assertEquals(BridgeProtocolCategory.STALE_REQUEST, protocolFailure { BridgeJsonCodec.decode(raw, actualRun, staleRequest) }.category)
    }

    @Test
    fun `callback rejects a progress stage from another run`() {
        val currentRun = "run_${"a".repeat(32)}"
        val staleRun = "run_${"b".repeat(32)}"
        val raw =
            """{"schemaVersion":1,"type":"progress.stage","payload":{"runId":"$staleRun","index":4,"total":5,"name":"Creating cards"}}"""

        assertEquals(
            BridgeProtocolCategory.STALE_RUN,
            protocolFailure { BridgeJsonCodec.decodeCallback(raw, expectedRunId = currentRun) }.category,
        )
    }

    @Test
    fun `terminal keeps exact raw envelope for callback reconciliation`() {
        val fixture = fixtures("contracts/mining_protocol_v1.json", "valid").first { it.name == "successful terminal" }
        val terminal = BridgeJsonCodec.decode(fixture.message) as BridgeMessage.Terminal
        assertEquals(fixture.message, terminal.rawEnvelope)
    }

    @Test
    fun `terminal result carries the not-mined report and the run's language`() {
        val fixture = fixtures("contracts/mining_protocol_v1.json", "valid").first { it.name == "successful terminal" }
        val result = checkNotNull((BridgeJsonCodec.decode(fixture.message) as BridgeMessage.Terminal).result)

        assertEquals(
            listOf(
                NotMinedGroup(NotMinedReason.KNOWN, listOf("犬")),
                NotMinedGroup(NotMinedReason.NO_DEFINITION, listOf("𠮟る")),
            ),
            result.notMined,
        )
        assertEquals("ja", result.minedFormsLanguage)
    }

    @Test
    fun `a ten thousand form not-mined report with non-BMP forms decodes intact`() {
        val reasons = listOf(NotMinedReason.KNOWN, NotMinedReason.NO_DEFINITION, NotMinedReason.I_PLUS_ONE, NotMinedReason.ANKI_FAILED)
        val groups =
            reasons.mapIndexed { group, reason ->
                NotMinedGroup(reason, (0 until 2_500).map { index -> "𠮟${group}語$index😀" }.sorted())
            }
        val notMined =
            groups.joinToString(prefix = "[", postfix = "]") { group ->
                """{"reason":"${group.reason.wire}","forms":${group.forms.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }}}"""
            }

        val result = decodeResult(notMined = notMined, language = "\"de\"")

        assertEquals(groups, result.notMined)
        assertEquals(10_000, result.notMined.orEmpty().sumOf { it.forms.size })
        assertTrue("𠮟3語2499😀" in result.notMined.orEmpty().last().forms)
        assertEquals("de", result.minedFormsLanguage)
    }

    @Test
    fun `an unstamped result decodes a null report and a blank language`() {
        val result = decodeResult(notMined = "null", language = "\"\"")

        assertNull(result.notMined)
        assertEquals("", result.minedFormsLanguage)
        assertEquals(emptyList<NotMinedGroup>(), decodeResult(notMined = "[]", language = "\"\"").notMined)
    }

    @Test
    fun `processing result decoder rejects a malformed not-mined report or language`() {
        mapOf(
            """[{"reason":"typo","forms":["猫"]}]""" to "\"ja\"",
            """[{"reason":"known","forms":["猫"]},{"reason":"known","forms":["犬"]}]""" to "\"ja\"",
            """[{"reason":"known","forms":[]}]""" to "\"ja\"",
            """[{"reason":"known","forms":["猫"],"extra":1}]""" to "\"ja\"",
            """[{"reason":"known"}]""" to "\"ja\"",
            """{"known":["猫"]}""" to "\"ja\"",
            "null" to "\"JA\"",
            "null" to "\"japanese\"",
            "null" to "\"j\"",
            "null" to "null",
        ).forEach { (notMined, language) ->
            assertThrows("$notMined / $language", BridgeProtocolException::class.java) {
                decodeResult(notMined = notMined, language = language)
            }
        }
        // The pre-v3.8 result shape, without either key.
        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(terminalJson(resultFields = "")) }
    }

    @Test
    fun `not-mined reasons are the bridge schema's in declaration order`() {
        // test_schemas pins the same list to the vendored engine's NotMinedReason.
        val schema =
            checkNotNull(javaClass.getResourceAsStream("/schemas/mining.schema.json")) {
                "schemas/mining.schema.json missing from the test classpath"
            }
        val wires = mutableListOf<String>()
        JsonFactory().createParser(schema).use { parser ->
            // The first "enum" after the notMinedGroup key is its reason list.
            while (parser.nextToken() != null && parser.currentName() != "notMinedGroup") Unit
            while (parser.nextToken() != null && !(parser.currentToken() == JsonToken.FIELD_NAME && parser.currentName() == "enum")) Unit
            check(parser.nextToken() == JsonToken.START_ARRAY)
            while (parser.nextToken() == JsonToken.VALUE_STRING) wires += parser.text
        }

        assertEquals(wires, NotMinedReason.entries.map { it.wire })
        assertEquals(
            setOf(NotMinedReason.NO_DEFINITION, NotMinedReason.MEDIA_FAILED, NotMinedReason.ANKI_FAILED),
            NotMinedReason.entries.filter { it.failure }.toSet(),
        )
    }

    private fun decodeResult(
        notMined: String,
        language: String,
    ): ProcessingResult =
        checkNotNull(
            (
                BridgeJsonCodec.decode(
                    terminalJson(""","minedFormsLanguage":$language,"notMined":$notMined"""),
                ) as BridgeMessage.Terminal
            ).result,
        )

    private fun terminalJson(resultFields: String): String =
        """{"schemaVersion":1,"type":"mining.terminal","payload":{"runId":"run_${"a".repeat(32)}","outcome":"success","result":""" +
            """{"totalWordsFound":1,"newWordsFound":0,"cardsCreated":0,"errors":[],"elapsedTime":1.0,""" +
            """"comprehensionPercentage":100.0,"cardIds":[],"videoFile":"","subtitleFile":"","minedForms":[],""" +
            """"ankiWriteState":"no_note_write","failureIsTransient":false$resultFields},"error":null}}"""

    @Test
    fun `terminal error carries an optional fault id without making it mandatory`() {
        val runId = "run_${"a".repeat(32)}"
        fun terminal(error: String) =
            """{"schemaVersion":1,"type":"mining.terminal","payload":{"runId":"$runId","outcome":"failed","result":null,"error":$error}}"""

        val withFault =
            BridgeJsonCodec.decode(
                terminal("""{"code":"internal_error","message":"Internal mining failure","faultId":"f0123abcd"}"""),
            ) as BridgeMessage.Terminal
        assertEquals("f0123abcd", withFault.error?.faultId)

        val withoutFault =
            BridgeJsonCodec.decode(
                terminal("""{"code":"internal_error","message":"Internal mining failure"}"""),
            ) as BridgeMessage.Terminal
        assertEquals(null, withoutFault.error?.faultId)

        assertEquals(
            BridgeProtocolCategory.INVALID_VALUE,
            protocolFailure {
                BridgeJsonCodec.decode(terminal("""{"code":"internal_error","message":"x","faultId":"nope"}"""))
            }.category,
        )
        assertEquals(
            BridgeProtocolCategory.INVALID_PAYLOAD,
            protocolFailure {
                BridgeJsonCodec.decode(terminal("""{"code":"internal_error","message":"x","retryable":false}"""))
            }.category,
        )
    }

    @Test
    fun `terminals that are not faults still decode without a fault id`() {
        // The regression guard for the accepted-key-sets idiom: an exact key set including faultId
        // would make it mandatory and break cancel, a core shipping path.
        val runId = "run_${"a".repeat(32)}"
        val cancelled =
            """{"schemaVersion":1,"type":"mining.terminal","payload":{"runId":"$runId","outcome":"cancelled","result":null,"error":{"code":"cancelled","message":"Mining was cancelled"}}}"""
        val cleanupFailed =
            fixtures("contracts/mining_protocol_v1.json", "valid").first { it.name == "cleanup failure retains result" }

        val decodedCancel = BridgeJsonCodec.decode(cancelled) as BridgeMessage.Terminal
        assertEquals("cancelled", decodedCancel.error?.code)
        assertEquals(null, decodedCancel.error?.faultId)

        val decodedCleanup = BridgeJsonCodec.decode(cleanupFailed.message) as BridgeMessage.Terminal
        assertEquals("cleanup_failed", decodedCleanup.error?.code)
        assertEquals(null, decodedCleanup.error?.faultId)
    }

    @Test
    fun `bridge error accepts a fault id beside an optional request type`() {
        fun bridgeError(payload: String) = """{"schemaVersion":1,"type":"bridge.error","payload":$payload}"""

        val full =
            BridgeJsonCodec.decode(
                bridgeError(
                    """{"code":"internal_error","message":"Internal bridge failure","requestType":"job.cancel","faultId":"f0123abcd"}""",
                ),
            ) as BridgeMessage.Error
        assertEquals("f0123abcd", full.faultId)
        assertEquals("job.cancel", full.requestType)

        val withoutRequestType =
            BridgeJsonCodec.decode(
                bridgeError("""{"code":"internal_error","message":"Internal bridge failure","faultId":"f0123abcd"}"""),
            ) as BridgeMessage.Error
        assertEquals("f0123abcd", withoutRequestType.faultId)
        assertEquals(null, withoutRequestType.requestType)

        assertEquals(
            null,
            (BridgeJsonCodec.decode(bridgeError("""{"code":"internal_error","message":"x"}""")) as BridgeMessage.Error).faultId,
        )
        assertEquals(
            BridgeProtocolCategory.INVALID_VALUE,
            protocolFailure { BridgeJsonCodec.decode(bridgeError("""{"code":"x","message":"x","faultId":"f0123abc"}""")) }.category,
        )
    }

    @Test
    fun `malformed duplicate trailing BOM and surrogate inputs fail closed`() {
        val cases =
            listOf(
                """{"schemaVersion":1,"schemaVersion":1,"type":"progress.complete","payload":{"runId":"run_${"a".repeat(32)}"}}""",
                """{"schemaVersion":1,"type":"progress.complete","payload":{"runId":"run_${"a".repeat(32)}"}} true""",
                "\uFEFF{\"schemaVersion\":1,\"type\":\"bridge.error\",\"payload\":{\"code\":\"x\",\"message\":\"x\"}}",
                """{"schemaVersion":1,"type":"bridge.error","payload":{"code":"x","message":"\ud800"}}""",
                "{\"schemaVersion\":1,\"type\":\"bridge.error\",\"payload\":{\"code\":\"x\",\"message\":\"${'\uD800'}\"}}",
            )
        cases.forEach { raw -> assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) } }
    }

    @Test
    fun `wire numeric domain rejects overflow nonfinite and overlong tokens`() {
        val runId = "run_${"a".repeat(32)}"
        val overflow = """{"schemaVersion":1,"type":"progress.start","payload":{"runId":"$runId","total":9223372036854775808,"description":"x"}}"""
        val nonfinite = """{"schemaVersion":1,"type":"progress.start","payload":{"runId":"$runId","total":1e9999,"description":"x"}}"""
        val overlong = """{"schemaVersion":${"1".repeat(1001)},"type":"progress.complete","payload":{"runId":"$runId"}}"""
        assertEquals(BridgeProtocolCategory.INTEGER_OUT_OF_RANGE, protocolFailure { BridgeJsonCodec.decode(overflow) }.category)
        assertEquals(BridgeProtocolCategory.NON_FINITE_NUMBER, protocolFailure { BridgeJsonCodec.decode(nonfinite) }.category)
        assertEquals(BridgeProtocolCategory.NUMERIC_TOKEN_TOO_LONG, protocolFailure { BridgeJsonCodec.decode(overlong) }.category)

        val mathematical = """{"schemaVersion":1.0,"type":"progress.start","payload":{"runId":"$runId","total":2.0,"description":"x"}}"""
        assertEquals(2L, (BridgeJsonCodec.decode(mathematical) as BridgeMessage.ProgressStart).total)
    }

    @Test
    fun `diagnostics log level messages round-trip and reject levels outside the vocabulary`() {
        val request = BridgeJsonCodec.decode(BridgeJsonCodec.encodeDiagnosticsLogLevelSet("debug"))
        val applied =
            BridgeJsonCodec.decode(
                """{"schemaVersion":1,"type":"diagnostics.loglevel.applied","payload":{"level":"info"}}""",
            )

        assertEquals(BridgeMessage.DiagnosticsLogLevelSet("debug"), request)
        assertEquals(BridgeMessage.DiagnosticsLogLevelApplied("info"), applied)

        // Only reachable through decode: encode() self-validates its own output, so the encoder
        // can never present the codec with a level it did not write.
        val rejected =
            listOf(
                """{"schemaVersion":1,"type":"diagnostics.loglevel.set","payload":{"level":"trace"}}""",
                """{"schemaVersion":1,"type":"diagnostics.loglevel.set","payload":{"level":"DEBUG"}}""",
                """{"schemaVersion":1,"type":"diagnostics.loglevel.applied","payload":{"level":"warning"}}""",
                """{"schemaVersion":1,"type":"diagnostics.loglevel.set","payload":{"level":1}}""",
                """{"schemaVersion":1,"type":"diagnostics.loglevel.set","payload":{}}""",
                """{"schemaVersion":1,"type":"diagnostics.loglevel.set","payload":{"level":"info","extra":1}}""",
            )
        rejected.forEach { raw ->
            assertThrows(raw, BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
        }
    }

    @Test
    fun `encodes a dictionary define request`() {
        val raw = BridgeJsonCodec.encodeDictionaryDefineRequest(DEFINE_RUN_ID, "殺る", "遣る")
        assertEquals(
            BridgeMessage.DictionaryDefineRequest(DEFINE_RUN_ID, "殺る", "遣る"),
            BridgeJsonCodec.decode(raw),
        )
    }

    @Test
    fun `a dictionary define request carries the token's part of speech only when known`() {
        val raw = BridgeJsonCodec.encodeDictionaryDefineRequest(DEFINE_RUN_ID, "לבבות", "לב", partOfSpeech = "NOUN")
        assertEquals(
            """{"schemaVersion":1,"type":"dictionary.define","payload":{"runId":"$DEFINE_RUN_ID","term":"לבבות","fallbackTerm":"לב","partOfSpeech":"NOUN"}}""",
            raw,
        )
        assertEquals(
            BridgeMessage.DictionaryDefineRequest(DEFINE_RUN_ID, "לבבות", "לב", "NOUN"),
            BridgeJsonCodec.decode(raw),
        )
    }

    @Test
    fun `encodes a dictionary define request without a fallback`() {
        val raw = BridgeJsonCodec.encodeDictionaryDefineRequest(DEFINE_RUN_ID, "猫", null)
        assertEquals(
            BridgeMessage.DictionaryDefineRequest(DEFINE_RUN_ID, "猫", null),
            BridgeJsonCodec.decode(raw),
        )
    }

    @Test
    fun `decodes a dictionary define result`() {
        val raw =
            """{"schemaVersion":1,"type":"dictionary.define.result","payload":{"runId":"$DEFINE_RUN_ID","term":"殺る","matchedTerm":"遣る","entries":[{"source":"Jitendex","html":"<div>to do</div>"}]}}"""
        assertEquals(
            BridgeMessage.DictionaryDefineResult(
                runId = DEFINE_RUN_ID,
                term = "殺る",
                matchedTerm = "遣る",
                entries = listOf(DefinitionEntry("Jitendex", "<div>to do</div>")),
            ),
            BridgeJsonCodec.decode(raw),
        )
    }

    @Test
    fun `decodes an empty dictionary define result`() {
        val raw =
            """{"schemaVersion":1,"type":"dictionary.define.result","payload":{"runId":"$DEFINE_RUN_ID","term":"ぬぬぬ","matchedTerm":"ぬぬぬ","entries":[]}}"""
        val decoded = BridgeJsonCodec.decode(raw) as BridgeMessage.DictionaryDefineResult
        assertTrue(decoded.entries.isEmpty())
    }

    @Test
    fun `rejects a dictionary define result with an unknown field`() {
        val raw =
            """{"schemaVersion":1,"type":"dictionary.define.result","payload":{"runId":"$DEFINE_RUN_ID","term":"猫","matchedTerm":"猫","entries":[],"extra":1}}"""
        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
    }

    @Test
    fun `rejects a dictionary define result for another run`() {
        val other = "run_${"1".repeat(32)}"
        val raw =
            """{"schemaVersion":1,"type":"dictionary.define.result","payload":{"runId":"$other","term":"猫","matchedTerm":"猫","entries":[]}}"""
        assertEquals(
            BridgeProtocolCategory.STALE_RUN,
            protocolFailure { BridgeJsonCodec.decode(raw, DEFINE_RUN_ID) }.category,
        )
    }

    @Test
    fun `encodes a subtitle cues request with a null run id`() {
        val raw = BridgeJsonCodec.encodeSubtitleCuesRequest(null, "/cache/subtitle.srt")
        assertEquals(
            """{"schemaVersion":1,"type":"subtitle.cues","payload":{"runId":null,"subtitlePath":"/cache/subtitle.srt"}}""",
            raw,
        )
        assertEquals(
            BridgeMessage.SubtitleCuesRequest(null, "/cache/subtitle.srt"),
            BridgeJsonCodec.decode(raw),
        )
    }

    @Test
    fun `decodes a subtitle cues result`() {
        val raw =
            """{"schemaVersion":1,"type":"subtitle.cues.result","payload":{"runId":"$DEFINE_RUN_ID","subtitlePath":"/cache/subtitle.srt","cues":[{"start":1.25,"end":2.5,"text":"猫だ。"},{"start":3,"end":3,"text":"犬だ。"}]}}"""
        assertEquals(
            BridgeMessage.SubtitleCuesResult(
                runId = DEFINE_RUN_ID,
                subtitlePath = "/cache/subtitle.srt",
                cues =
                    listOf(
                        SubtitleCue(1.25, 2.5, "猫だ。"),
                        SubtitleCue(3.0, 3.0, "犬だ。"),
                    ),
            ),
            BridgeJsonCodec.decode(raw),
        )
    }

    @Test
    fun `rejects a subtitle cue without an end time`() {
        val raw =
            """{"schemaVersion":1,"type":"subtitle.cues.result","payload":{"runId":null,"subtitlePath":"/cache/subtitle.srt","cues":[{"start":1.25,"text":"猫だ。"}]}}"""
        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
    }

    @Test
    fun `rejects subtitle cues with non-finite times`() {
        val rejected =
            listOf(
                """{"schemaVersion":1,"type":"subtitle.cues.result","payload":{"runId":null,"subtitlePath":"/cache/subtitle.srt","cues":[{"start":1e9999,"end":2.5,"text":"猫だ。"}]}}""",
                """{"schemaVersion":1,"type":"subtitle.cues.result","payload":{"runId":null,"subtitlePath":"/cache/subtitle.srt","cues":[{"start":1.25,"end":1e9999,"text":"猫だ。"}]}}""",
            )
        rejected.forEach { raw ->
            assertEquals(
                BridgeProtocolCategory.NON_FINITE_NUMBER,
                protocolFailure { BridgeJsonCodec.decode(raw) }.category,
            )
        }
    }

    @Test
    fun `rejects a subtitle cue ending before it starts`() {
        val raw =
            """{"schemaVersion":1,"type":"subtitle.cues.result","payload":{"runId":null,"subtitlePath":"/cache/subtitle.srt","cues":[{"start":2.5,"end":1.25,"text":"猫だ。"}]}}"""
        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
    }

    @Test
    fun `encodes a language profiles request with an empty payload`() {
        val raw = BridgeJsonCodec.encodeLanguageProfilesRequest()
        assertEquals("""{"schemaVersion":1,"type":"language.profiles","payload":{}}""", raw)
        assertEquals(BridgeMessage.LanguageProfilesRequest, BridgeJsonCodec.decode(raw))
    }

    @Test
    fun `decodes the committed language profiles result into typed profiles`() {
        val fixture =
            fixtures("contracts/mining_protocol_v1.json", "valid").first { it.name == "language profiles result" }
        val profiles = (BridgeJsonCodec.decode(fixture.message) as BridgeMessage.LanguageProfilesResult).profiles

        assertEquals(listOf("ja", "he", "ar"), profiles.map { it.code })
        val (japanese, hebrew, arabic) = profiles
        assertNull(japanese.unavailableReason)
        assertTrue(japanese.requiresUnidic)
        assertTrue("pitch" in japanese.capabilities)
        assertEquals(ContentDirection.RTL, hebrew.contentDirection)
        assertEquals("he", hebrew.speechLanguage)
        assertEquals(
            LanguageExtraCardField("transliteration", "hebrew_transliteration", "Transliteration", rawHtml = false),
            hebrew.extraCardFields.first(),
        )
        assertEquals(LanguageUnavailableReason.DATA_REQUIRED, arabic.unavailableReason)
        // Desktop v3.8.0 scoped three more fields and gave every note a Language field.
        assertEquals(BridgeJsonValue.Text("jp"), japanese.scopedDefaults["pitch_category_format"])
        assertEquals(BridgeJsonValue.Integer(0), japanese.scopedDefaults["max_sentence_chars"])
        assertEquals(
            BridgeJsonValue.Text("IsClickCard"),
            (japanese.scopedDefaults["card_type_marker_fields"] as BridgeJsonValue.ObjectValue).values["click"],
        )
        assertEquals(
            BridgeJsonValue.Text(""),
            (japanese.scopedDefaults["anki_fields"] as BridgeJsonValue.ObjectValue).values["language"],
        )
        assertEquals(BridgeJsonValue.Text(""), japanese.scopedDefaults["anki_note_type"])
    }

    @Test
    fun `a profile card field carries the other field names that map to it`() {
        val message =
            fixtures("contracts/mining_protocol_v1.json", "valid").first { it.name == "language profiles result" }.message
        val pos = """"key":"pos","capability":"pos_tag","placeholder":"POS","rawHtml":false"""
        assertTrue(pos in message)
        fun hebrew(raw: String) =
            (BridgeJsonCodec.decode(raw) as BridgeMessage.LanguageProfilesResult).profiles.single { it.code == "he" }

        val decoded = hebrew(message.replace(pos, "$pos,\"aliases\":[\"PartOfSpeech\"]"))
        assertEquals(listOf("PartOfSpeech"), decoded.extraCardFields.single { it.key == "pos" }.aliases)
        // Absent reads as none: the committed fixture predates the field.
        assertEquals(emptyList<String>(), hebrew(message).extraCardFields.single { it.key == "pos" }.aliases)
        listOf("[\"\"]", "[\"POS\",\"POS\"]", "\"POS\"", "[1]").forEach { aliases ->
            assertThrows(BridgeProtocolException::class.java) {
                BridgeJsonCodec.decode(message.replace(pos, "$pos,\"aliases\":$aliases"))
            }
        }
    }

    @Test
    fun `a language profile with an engine sentence for its reason fails closed`() {
        val fixture =
            fixtures("contracts/mining_protocol_v1.json", "invalid")
                .first { it.name == "language profile reason is an Android code, never engine text" }

        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(fixture.message) }
    }

    @Test
    fun `cue and track requests carry the mining language only when one is given`() {
        val cues = BridgeJsonCodec.encodeSubtitleCuesRequest(null, "/cache/subtitle.srt", language = "he")
        assertEquals(
            """{"schemaVersion":1,"type":"subtitle.cues","payload":{"runId":null,"subtitlePath":"/cache/subtitle.srt","language":"he"}}""",
            cues,
        )
        assertEquals(BridgeMessage.SubtitleCuesRequest(null, "/cache/subtitle.srt", "he"), BridgeJsonCodec.decode(cues))

        val tracks = BridgeJsonCodec.encodeAudioTracksRequest("/cache/v.mkv", "/native", language = "he")
        assertEquals(
            """{"schemaVersion":1,"type":"media.audiotracks","payload":{"videoPath":"/cache/v.mkv","nativeLibraryDir":"/native","language":"he"}}""",
            tracks,
        )
        assertEquals(BridgeMessage.AudioTracksRequest("/cache/v.mkv", "/native", "he"), BridgeJsonCodec.decode(tracks))

        assertThrows(BridgeProtocolException::class.java) {
            BridgeJsonCodec.encodeAudioTracksRequest("/cache/v.mkv", "/native", language = "Hebrew")
        }
    }

    @Test
    fun `encodes an audio tracks request with an exact JSON pin`() {
        val raw = BridgeJsonCodec.encodeAudioTracksRequest("/cache/v.mkv", "/native")
        assertEquals(
            """{"schemaVersion":1,"type":"media.audiotracks","payload":{"videoPath":"/cache/v.mkv","nativeLibraryDir":"/native"}}""",
            raw,
        )
        assertEquals(
            BridgeMessage.AudioTracksRequest("/cache/v.mkv", "/native"),
            BridgeJsonCodec.decode(raw),
        )
    }

    @Test
    fun `decodes an audio tracks result with a full track and an all null metadata track`() {
        val raw =
            """{"schemaVersion":1,"type":"media.audiotracks.result","payload":{"videoPath":"/cache/v.mkv","autoAudioIndex":0,"tracks":[""" +
                """{"audioIndex":0,"globalIndex":1,"languageTag":"jpn","title":"Japanese","codec":"aac","channels":2,"isDefault":true},""" +
                """{"audioIndex":1,"globalIndex":2,"languageTag":null,"title":null,"codec":null,"channels":null,"isDefault":false}""" +
                """]}}"""
        assertEquals(
            BridgeMessage.AudioTracksResult(
                videoPath = "/cache/v.mkv",
                autoAudioIndex = 0,
                tracks =
                    listOf(
                        AudioTrackInfo(0, 1, "jpn", "Japanese", "aac", 2, true),
                        AudioTrackInfo(1, 2, null, null, null, null, false),
                    ),
            ),
            BridgeJsonCodec.decode(raw),
        )
    }

    @Test
    fun `rejects an audio tracks result exceeding its track limit`() {
        val track =
            """{"audioIndex":0,"globalIndex":0,"languageTag":null,"title":null,"codec":null,"channels":null,"isDefault":false}"""
        val tracks = (0 until 129).joinToString(",") { track }
        val raw =
            """{"schemaVersion":1,"type":"media.audiotracks.result","payload":{"videoPath":"/cache/v.mkv","autoAudioIndex":null,"tracks":[$tracks]}}"""
        assertEquals(
            BridgeProtocolCategory.INVALID_VALUE,
            protocolFailure { BridgeJsonCodec.decode(raw) }.category,
        )
    }

    @Test
    fun `rejects an audio tracks result with missing or unknown payload fields`() {
        val missingField =
            """{"schemaVersion":1,"type":"media.audiotracks.result","payload":{"videoPath":"/cache/v.mkv","tracks":[]}}"""
        val extraField =
            """{"schemaVersion":1,"type":"media.audiotracks.result","payload":{"videoPath":"/cache/v.mkv","autoAudioIndex":null,"tracks":[],"extra":1}}"""
        listOf(missingField, extraField).forEach { raw ->
            assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(raw) }
        }
    }

    @Test
    fun `rejects an audio tracks result with a negative audio index`() {
        val raw =
            """{"schemaVersion":1,"type":"media.audiotracks.result","payload":{"videoPath":"/cache/v.mkv","autoAudioIndex":null,"tracks":[""" +
                """{"audioIndex":-1,"globalIndex":0,"languageTag":null,"title":null,"codec":null,"channels":null,"isDefault":false}""" +
                """]}}"""
        assertEquals(
            BridgeProtocolCategory.INVALID_VALUE,
            protocolFailure { BridgeJsonCodec.decode(raw) }.category,
        )
    }

    @Test
    fun `nesting and UTF-8 envelope ceilings are enforced before routing`() {
        val deep =
            """{"schemaVersion":1,"type":"bridge.error","payload":{"code":"x","message":${"[".repeat(130)}null${"]".repeat(130)}}}"""
        assertThrows(BridgeProtocolException::class.java) { BridgeJsonCodec.decode(deep) }

        val oversized = "x".repeat(BridgeJsonCodec.MAX_ENVELOPE_UTF8_BYTES + 1)
        assertEquals(BridgeProtocolCategory.INPUT_TOO_LARGE, protocolFailure { BridgeJsonCodec.decode(oversized) }.category)
    }

    private fun curationRequest(): CurationRequest {
        val runId = "run_${"a".repeat(32)}"
        val requestId = "curation_${"b".repeat(32)}"
        val candidateId = "candidate_${"c".repeat(32)}"
        val sentenceId = "sentence_${"d".repeat(32)}"
        return CurationRequest(
            runId,
            requestId,
            listOf(
                CurationCandidate(
                    candidateId = candidateId,
                    minedForm = "猫",
                    surface = "猫",
                    lemma = "猫",
                    reading = "ネコ",
                    expressionReading = "ねこ",
                    partOfSpeech = null,
                    frequencyRank = 12,
                    occurrenceCount = 2,
                    defaultSentenceId = sentenceId,
                    sentences =
                        listOf(
                            CurationSentence(
                                sentenceId,
                                "猫だ。",
                                "猫[ねこ]だ。",
                                "ねこだ。",
                                1.0,
                                2.0,
                                1.0,
                            ),
                        ),
                ),
            ),
        )
    }

    /** Reads the first field named [field] anywhere in a raw envelope, without an org.json dependency. */
    private fun jsonDoubleField(
        raw: String,
        field: String,
    ): Double {
        JsonFactory().createParser(raw).use { parser ->
            while (parser.nextToken() != null) {
                if (parser.currentToken() == JsonToken.FIELD_NAME && parser.currentName() == field) {
                    parser.nextToken()
                    return parser.doubleValue
                }
            }
        }
        throw AssertionError("field \"$field\" not found in: $raw")
    }

    /** [curationRequest]'s single sentence, re-encoded with [sentenceFields] appended to its JSON object. */
    private fun curationRequestJson(
        request: CurationRequest,
        sentenceFields: String,
    ): String {
        val candidate = request.candidates.single()
        val sentence = candidate.sentences.single()
        return """{"schemaVersion":1,"type":"curation.request","payload":{"runId":"${request.runId}","requestId":"${request.requestId}","audioIndex":null,"candidates":[{"candidateId":"${candidate.candidateId}","minedForm":"猫","surface":"猫","lemma":"猫","reading":"ネコ","expressionReading":"ねこ","partOfSpeech":null,"frequencyRank":12,"occurrenceCount":2,"defaultSentenceId":"${candidate.defaultSentenceId}","sentences":[{"sentenceId":"${sentence.sentenceId}","sentence":"猫だ。","sentenceFurigana":"猫[ねこ]だ。","sentenceReading":"ねこだ。","startTime":1.0,"endTime":2.0,"duration":1.0$sentenceFields}]}]}}"""
    }

    @Test
    fun `accepts animated screenshot settings within the supported ranges`() {
        val decoded =
            BridgeJsonCodec.decode(
                videoRunWithSettings(
                    """"screenshot_animated":true,"screenshot_animated_format":"webp",""" +
                        """"screenshot_animated_clip_duration":2.0,"screenshot_animated_quality":30""",
                ),
            ) as BridgeMessage.VideoRun

        assertEquals(
            setOf(
                "screenshot_animated",
                "screenshot_animated_format",
                "screenshot_animated_clip_duration",
                "screenshot_animated_quality",
            ),
            decoded.request.configSnapshot.settings.keys,
        )
    }

    @Test
    fun `rejects animated screenshot settings outside the supported ranges`() {
        val rejected =
            listOf(
                """"screenshot_animated_format":"gif"""",
                """"screenshot_animated_clip_duration":12.0""",
                """"screenshot_animated_clip_duration":0.1""",
                """"screenshot_animated_quality":101""",
                """"screenshot_animated_quality":-1""",
            )
        rejected.forEach { setting ->
            assertEquals(
                setting,
                BridgeProtocolCategory.INVALID_VALUE,
                protocolFailure { BridgeJsonCodec.decode(videoRunWithSettings(setting)) }.category,
            )
        }
    }

    @Test
    fun `accepts the animated size pair and rejects a non-positive one`() {
        val decoded =
            BridgeJsonCodec.decode(
                videoRunWithSettings(""""screenshot_animated_fps":12,"screenshot_animated_height":480"""),
            ) as BridgeMessage.VideoRun

        assertEquals(
            BridgeJsonValue.Integer(12L),
            decoded.request.configSnapshot.settings["screenshot_animated_fps"],
        )
        assertEquals(
            BridgeJsonValue.Integer(480L),
            decoded.request.configSnapshot.settings["screenshot_animated_height"],
        )
        listOf(
            """"screenshot_animated_fps":0""",
            """"screenshot_animated_fps":1.5""",
            """"screenshot_animated_height":0""",
            """"screenshot_animated_height":-720""",
        ).forEach { setting ->
            assertEquals(
                setting,
                BridgeProtocolCategory.INVALID_VALUE,
                protocolFailure { BridgeJsonCodec.decode(videoRunWithSettings(setting)) }.category,
            )
        }
    }

    @Test
    fun `accepts the wave B engine settings the snapshot mapper emits`() {
        val snapshot =
            EngineSettingsSnapshotMapper.map(
                AppSettings(
                    noteType = "Lapis",
                    mergeIncompleteCues = true,
                    strictCardOrder = false,
                    minFrequencyRank = 500,
                    frequencyKeepUnranked = true,
                    knownWordsMatchKanaVariants = false,
                    secondarySubtitleEnabled = true,
                ),
                emptyList(),
            )
        val request = videoRequest(audioOnly = false).copy(configSnapshot = snapshot)

        assertEquals(
            BridgeMessage.VideoRun(request),
            BridgeJsonCodec.decode(BridgeJsonCodec.encodeVideoRun(request)),
        )
    }

    @Test
    fun `rejects malformed wave B settings and the Kotlin-only secondary subtitle toggle`() {
        mapOf(
            """"min_frequency_rank":-1""" to BridgeProtocolCategory.INVALID_VALUE,
            """"merge_incomplete_cues":1""" to BridgeProtocolCategory.INVALID_PAYLOAD,
            """"known_words_match_kana_variants":"yes"""" to BridgeProtocolCategory.INVALID_PAYLOAD,
            """"secondary_subtitle_enabled":true""" to BridgeProtocolCategory.INVALID_PAYLOAD,
            """"use_sentence_length_filter":true""" to BridgeProtocolCategory.INVALID_PAYLOAD,
        ).forEach { (setting, category) ->
            assertEquals(
                setting,
                category,
                protocolFailure { BridgeJsonCodec.decode(videoRunWithSettings(setting)) }.category,
            )
        }
    }

    @Test
    fun `the feature batch switches the snapshot mapper emits survive the run encoder`() {
        val snapshot =
            EngineSettingsSnapshotMapper.map(
                AppSettings(
                    noteType = "Lapis",
                    pickBestSentence = false,
                    skipOpeningEnding = false,
                    normalizeAudioLoudness = false,
                    cropMangaToText = false,
                    knownFromReviewedCards = true,
                ),
                emptyList(),
            )
        val request = videoRequest(audioOnly = false).copy(configSnapshot = snapshot)

        val decoded = BridgeJsonCodec.decode(BridgeJsonCodec.encodeVideoRun(request))

        assertEquals(BridgeMessage.VideoRun(request), decoded)
        assertEquals(
            BridgeJsonValue.Bool(true),
            (decoded as BridgeMessage.VideoRun).request.configSnapshot.settings["known_from_reviewed_cards"],
        )
    }

    @Test
    fun `accepts the feature batch switches and rejects a non-boolean one`() {
        val switches =
            listOf(
                "pick_best_sentence",
                "skip_opening_ending",
                "normalize_audio_loudness",
                "crop_manga_to_text",
                "known_from_reviewed_cards",
            )
        val decoded =
            BridgeJsonCodec.decode(
                videoRunWithSettings(switches.joinToString(",") { """"$it":false""" }),
            ) as BridgeMessage.VideoRun

        assertEquals(
            switches.associateWith { BridgeJsonValue.Bool(false) },
            decoded.request.configSnapshot.settings,
        )
        switches.forEach { key ->
            assertEquals(
                key,
                BridgeProtocolCategory.INVALID_PAYLOAD,
                protocolFailure { BridgeJsonCodec.decode(videoRunWithSettings(""""$key":"no"""")) }.category,
            )
        }
    }

    @Test
    fun `accepts the suspended and counter switches and rejects a non-boolean one`() {
        val switches = listOf("ignore_suspended_cards", "mine_number_counters")
        val decoded =
            BridgeJsonCodec.decode(
                videoRunWithSettings(switches.joinToString(",") { """"$it":true""" }),
            ) as BridgeMessage.VideoRun

        assertEquals(
            switches.associateWith { BridgeJsonValue.Bool(true) },
            decoded.request.configSnapshot.settings,
        )
        switches.forEach { key ->
            assertEquals(
                key,
                BridgeProtocolCategory.INVALID_PAYLOAD,
                protocolFailure { BridgeJsonCodec.decode(videoRunWithSettings(""""$key":1""")) }.category,
            )
        }
    }

    @Test
    fun `accepts a sentence rule of i+1 to i+3 and rejects any other`() {
        listOf(1L, 2L, 3L).forEach { maxUnknown ->
            val decoded =
                BridgeJsonCodec.decode(
                    videoRunWithSettings(""""sentence_rule_max_unknown":$maxUnknown"""),
                ) as BridgeMessage.VideoRun

            assertEquals(
                mapOf("sentence_rule_max_unknown" to BridgeJsonValue.Integer(maxUnknown)),
                decoded.request.configSnapshot.settings,
            )
        }
        listOf(0, 4).forEach { outside ->
            assertEquals(
                BridgeProtocolCategory.INVALID_VALUE,
                protocolFailure {
                    BridgeJsonCodec.decode(videoRunWithSettings(""""sentence_rule_max_unknown":$outside"""))
                }.category,
            )
        }
    }

    @Test
    fun `accepts the Grammar switches and rejects a non-boolean one`() {
        val switches = listOf("mine_grammar_points", "mine_interjections", "mine_te_auxiliaries")
        val decoded =
            BridgeJsonCodec.decode(
                videoRunWithSettings(switches.joinToString(",") { """"$it":true""" }),
            ) as BridgeMessage.VideoRun

        assertEquals(
            switches.associateWith { BridgeJsonValue.Bool(true) },
            decoded.request.configSnapshot.settings,
        )
        switches.forEach { key ->
            assertEquals(
                key,
                BridgeProtocolCategory.INVALID_PAYLOAD,
                protocolFailure { BridgeJsonCodec.decode(videoRunWithSettings(""""$key":1""")) }.category,
            )
        }
    }

    private fun videoRunWithSettings(settings: String): String =
        """{"schemaVersion":1,"type":"mining.video.run","payload":{"videoPath":"/proc/self/fd/8",""" +
            """"subtitlePath":"/cache/subtitle.SRT","secondarySubtitlePath":null,"secondarySubtitleOffsetMs":0,""" +
            """"episodeName":"Episode 1","seriesName":"Series",""" +
            """"sourceLabel":null,"audioTrackOverride":null,"audioOnly":false,"cacheDir":"/cache",""" +
            """"nativeLibraryDir":"/native","configSnapshot":{"settings":{$settings},""" +
            """"androidTtsEnabled":false}}}"""

    private fun videoRequest(audioOnly: Boolean): VideoMiningWireRequest =
        VideoMiningWireRequest(
            videoPath = "/proc/self/fd/8",
            subtitlePath = "/cache/subtitle.SRT",
            episodeName = "Episode 1",
            seriesName = "Series",
            sourceLabel = null,
            audioTrackOverride = null,
            audioOnly = audioOnly,
            cacheDir = "/cache",
            nativeLibraryDir = "/native",
            configSnapshot = MiningConfigSnapshot(emptyMap(), androidTtsEnabled = false),
        )

    private fun readingRequest(
        sourceKind: ReadingMiningSourceKind = ReadingMiningSourceKind.TEXT,
        sourcePath: String = "/cache/pasted.text",
        imageArchivePath: String? = null,
        seriesName: String? = null,
    ): ReadingMiningWireRequest =
        ReadingMiningWireRequest(
            sourceKind = sourceKind,
            sourcePath = sourcePath,
            imageArchivePath = imageArchivePath,
            seriesName = seriesName,
            stagingRoot = "/cache",
            cacheDir = "/cache",
            nativeLibraryDir = "/native",
            configSnapshot = MiningConfigSnapshot(emptyMap(), androidTtsEnabled = false),
        )

    private fun protocolFailure(block: () -> Unit): BridgeProtocolException =
        assertThrows(BridgeProtocolException::class.java) { block() }

    private data class Fixture(
        val name: String,
        val message: String,
    )

    private fun fixtures(
        resource: String,
        section: String,
    ): List<Fixture> {
        val input = checkNotNull(javaClass.classLoader?.getResourceAsStream(resource))
        val parser = JsonFactory().createParser(input)
        parser.use {
            check(parser.nextToken() == JsonToken.START_OBJECT)
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                check(parser.currentToken() == JsonToken.FIELD_NAME)
                val field = parser.currentName()
                parser.nextToken()
                if (field != section) {
                    parser.skipChildren()
                    continue
                }
                check(parser.currentToken() == JsonToken.START_ARRAY)
                return buildList {
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        check(parser.currentToken() == JsonToken.START_OBJECT)
                        var name: String? = null
                        var message: String? = null
                        while (parser.nextToken() != JsonToken.END_OBJECT) {
                            val caseField = parser.currentName()
                            parser.nextToken()
                            when (caseField) {
                                "name" -> name = parser.text
                                "message" -> {
                                    val output = ByteArrayOutputStream()
                                    JsonFactory().createGenerator(output).use { generator ->
                                        generator.copyCurrentStructure(parser)
                                    }
                                    message = output.toString(StandardCharsets.UTF_8.name())
                                }
                                else -> parser.skipChildren()
                            }
                        }
                        add(Fixture(checkNotNull(name), checkNotNull(message)))
                    }
                }
            }
        }
        error("Fixture section not found: $section")
    }
}
