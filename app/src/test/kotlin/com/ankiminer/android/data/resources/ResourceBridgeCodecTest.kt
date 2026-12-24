package com.ankiminer.android.data.resources

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResourceBridgeCodecTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun frozenCatalogCarriesEveryRequiredIdentityAndAttribution() {
        val catalog = FrozenResourceCatalog.value

        assertEquals("unidic-lite-1.0.8", catalog.unidic.resourceId)
        assertEquals(260_467_176L, catalog.unidic.install.sizeBytes)
        assertEquals(
            listOf("jitendex-2026.07.09.0", "jmdict-en-2026-07-17"),
            catalog.dictionaries.map { it.resourceId },
        )

        val jitendex = catalog.dictionary("jitendex-2026.07.09.0")!!
        assertEquals("jitendex", jitendex.slotId)
        assertEquals(540_565_403L, jitendex.dictionary.uncompressedBytes)
        assertEquals(
            setOf("Jitendex", "JMdict", "Tatoeba example sentences", "Kanji alive pronunciation audio", "JmdictFurigana"),
            jitendex.attribution.mapTo(mutableSetOf()) { it.name },
        )

        val jmdict = catalog.dictionary("jmdict-en-2026-07-17")!!
        assertEquals("jmdict", jmdict.slotId)
        assertEquals(170_311_400L, jmdict.dictionary.uncompressedBytes)
        assertEquals(
            setOf("JMdict", "jmdict-yomitan"),
            jmdict.attribution.mapTo(mutableSetOf()) { it.name },
        )

        assertEquals(null, catalog.dictionary("not-in-catalog"))
    }

    @Test
    fun frozenCatalogPinsTheLocalResourcesAndTheRecommendedSet() {
        val catalog = FrozenResourceCatalog.value

        val frequency = catalog.frequencies.single()
        assertEquals("jpdb", frequency.sourceId)
        assertEquals(FrequencySourceFormat.YOMITAN_ZIP, frequency.sourceFormat)
        assertEquals(5_996_363L, frequency.archive.sizeBytes)

        val pitch = catalog.pitchSources.single()
        assertEquals("kanjium", pitch.sourceId)
        assertEquals(PitchAccentSourceFormat.TSV, pitch.sourceFormat)
        assertEquals(3_226_405L, pitch.archive.sizeBytes)
        assertEquals(
            setOf("Kanjium pitch accent data", "EDICT and KANJIDIC"),
            pitch.attribution.mapTo(mutableSetOf()) { it.name },
        )

        // JMdict, not Jitendex: the set matches the desktop recommendation.
        assertEquals(
            listOf("jmdict-en-2026-07-17", "jpdb-v2.2-kana-2024-10-13", "kanjium-pitch-8a0cdaa1"),
            catalog.recommended,
        )
        assertEquals(catalog.recommended, catalog.recommendedResources.map { it.resourceId })
    }

    @Test
    fun committedPythonCatalogJsonMatchesTheFrozenKotlinCatalog() {
        // decodeCatalog throws resource_catalog_mismatch on any divergence.
        assertEquals(FrozenResourceCatalog.all, ResourceBridgeCodec.decodeCatalogs(committedCatalogEnvelope()))
    }

    @Test
    fun everyLanguageHasOneCatalogAndResourceIdsAreUniqueAcrossThem() {
        val catalogs = FrozenResourceCatalog.all

        assertEquals("ja", catalogs.first().language)
        assertEquals(catalogs.map { it.language }.distinct(), catalogs.map { it.language })
        val ids = catalogs.flatMap { catalog -> catalog.resources.map { it.resourceId } }
        assertEquals(ids.distinct(), ids)
        catalogs.forEach { catalog ->
            assertEquals(3L, catalog.schemaVersion)
            assertEquals(catalog, FrozenResourceCatalog.forLanguage(catalog.language))
            catalog.resources.forEach { assertEquals(catalog, FrozenResourceCatalog.catalogOf(it.resourceId)) }
        }
    }

    @Test
    fun catalogRejectsAFileThatNamesAnotherLanguage() {
        val raw = committedCatalogEnvelope().replaceFirst(""""language": "ja"""", """"language": "xx"""")

        val failure =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeCatalogs(raw)
            }
        assertEquals("resource_catalog_mismatch", failure.code)
    }

    @Test
    fun languageDataInstallsByPinnedIdAndItsResponseMustNameThatPin() {
        val request = ResourceBridgeCodec.encodeLanguageDataInstallRequest("op-1", "ar-calima-msa", "/staged/a.zip")
        assertEquals(
            """{"schemaVersion":1,"type":"resource.languagedata.install","payload":{"operationId":"op-1","resourceId":"ar-calima-msa","archivePath":"/staged/a.zip"}}""",
            request,
        )

        fun installed(id: String, language: String, importName: String) =
            """{"schemaVersion":1,"type":"resource.languagedata.installed","payload":{"resourceId":"$id","language":"$language","importName":"$importName"}}"""

        assertEquals(
            InstalledLanguageData("ar-calima-msa", "ar", "calima_msa"),
            ResourceBridgeCodec.decodeInstalledLanguageData(installed("ar-calima-msa", "ar", "calima_msa"), "ar-calima-msa"),
        )
        for (raw in listOf(
            installed("fa-hazm-data", "fa", "hazm_data"),
            installed("ar-calima-msa", "fa", "calima_msa"),
            installed("ar-calima-msa", "ar", "hazm_data"),
        )) {
            val failure =
                assertThrows(ResourceBridgeException::class.java) {
                    ResourceBridgeCodec.decodeInstalledLanguageData(raw, "ar-calima-msa")
                }
            assertEquals("resource_identity_mismatch", failure.code)
        }
    }

    @Test
    fun theInventoryReportsOnlyPinnedLanguageData() {
        fun listed(languageData: String) =
            """{"schemaVersion":1,"type":"resource.local.listed","payload":{"frequencies":[],"pitchSources":[],"audioPacks":[],"knownWords":{"totalCount":0,"userCount":0,"ankiCount":0,"minedCount":0,"schemaOk":true},"wordsets":[],"languageData":$languageData}}"""

        assertEquals(setOf("fa-hazm-data"), ResourceBridgeCodec.decodeLocalResourceList(listed("""["fa-hazm-data"]""")).languageData)
        for (bad in listOf("""["jmdict-en-2026-07-17"]""", """["fa-hazm-data","fa-hazm-data"]""", """["unknown"]""")) {
            val failure =
                assertThrows(ResourceBridgeException::class.java) {
                    ResourceBridgeCodec.decodeLocalResourceList(listed(bad))
                }
            assertEquals("invalid_resource_response", failure.code)
        }
    }

    @Test
    fun everyInventoryCarriesEachSlotsLanguageStamp() {
        val listed =
            """{"schemaVersion":1,"type":"resource.local.listed","payload":{"frequencies":[{"sourceId":"opensubtitles-he","sourceName":"OS","format":"csv","entryCount":1,"schemaOk":true,"schemaVersion":3,"isCategorical":false,"rebuildSourcePath":null,"language":"he"}],"pitchSources":[],"audioPacks":[],"knownWords":{"totalCount":0,"userCount":0,"ankiCount":0,"minedCount":0,"schemaOk":true},"wordsets":[],"languageData":[]}}"""
        assertEquals("he", ResourceBridgeCodec.decodeLocalResourceList(listed).frequencies.single().language)

        for (bad in listOf("\"HE\"", "\"\"", "null")) {
            val failure =
                assertThrows(ResourceBridgeException::class.java) {
                    ResourceBridgeCodec.decodeLocalResourceList(listed.replace("\"language\":\"he\"", "\"language\":$bad"))
                }
            assertEquals("invalid_resource_response", failure.code)
        }
        // Exact keys: a Python inventory without the stamp is refused rather than guessed.
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeLocalResourceList(listed.replace(",\"language\":\"he\"", ""))
        }
    }

    @Test
    fun languageBearingRequestsSendTheirLanguage() {
        val requests =
            listOf(
                ResourceBridgeCodec.encodeLocalResourceListRequest("he"),
                ResourceBridgeCodec.encodeKnownWordsExportRequest("op", language = "he"),
                ResourceBridgeCodec.encodeKnownWordsResetRequest("op", KnownWordsResetScope.USER, language = "he"),
                ResourceBridgeCodec.encodeFrequencyImportRequest(
                    "op",
                    "/a.csv",
                    "freq",
                    "Freq",
                    FrequencySourceFormat.CSV,
                    overwrite = false,
                    language = "he",
                ),
                ResourceBridgeCodec.encodeDictionaryImportRequest("op", "/a.zip", "slot", false, null, language = "he"),
            )

        requests.forEach { assertTrue(it, it.contains("\"language\":\"he\"")) }
        assertTrue(ResourceBridgeCodec.encodeLocalResourceListRequest().contains("\"language\":\"ja\""))
        assertThrows(IllegalArgumentException::class.java) { ResourceBridgeCodec.encodeLocalResourceListRequest("Hebrew") }
    }

    @Test
    fun catalogRejectsALocalFormatOutsideTheImporterContract() {
        // "txt" is a legal frequency format and an illegal pitch one.
        val raw = committedCatalogEnvelope().replace(""""format": "tsv"""", """"format": "txt"""")

        val failure =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeCatalogs(raw)
            }
        assertEquals("invalid_resource_response", failure.code)
    }

    @Test
    fun catalogRejectsARecommendedIdThatNamesNoResource() {
        val raw =
            committedCatalogEnvelope()
                .replaceFirst(""""recommended": [""", """"recommended": ["not-in-the-catalog",""")

        // The Kotlin mirror is the authority here: an id the frozen copy does not list makes the
        // decoded catalog differ, which is the mismatch the equality check exists to catch.
        val failure =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeCatalogs(raw)
            }
        assertEquals("resource_catalog_mismatch", failure.code)
    }

    private fun committedCatalogEnvelope(): String = CommittedCatalogs.envelope()

    @Test
    fun lookupResponsePreservesEngineHtmlByteForByte() {
        val html = "<div class=\"dict-entry\"><b>猫</b> &amp; cat</div>"
        val raw =
            """{"schemaVersion":1,"type":"resource.dictionary.lookup.result","payload":{"slotId":"jitendex","term":"猫","html":"<div class=\"dict-entry\"><b>猫</b> &amp; cat</div>"}}"""

        assertEquals(html, ResourceBridgeCodec.decodeLookup(raw).html)
    }

    @Test
    fun dictionaryInventoryPreservesInvalidOccupiedSlots() {
        val raw =
            """{"schemaVersion":1,"type":"resource.dictionary.listed","payload":{"dictionaries":[{"slotId":"jitendex","occupied":true,"valid":false,"sourceName":"jitendex","sourceRevision":"","format":"unknown","entryCount":0,"schemaOk":false,"embeddedAttribution":{},"catalogResourceId":null,"attribution":[],"rebuildSourcePath":"/data/user/0/files/dicts/jitendex/source.zip","language":"ja","publisherUpdate":false}]}}"""

        val installed = ResourceBridgeCodec.decodeDictionaryList(raw).single()

        assertTrue(installed.occupied)
        assertTrue(!installed.valid)
        assertTrue(!installed.isUsable)
        assertEquals("/data/user/0/files/dicts/jitendex/source.zip", installed.rebuildSourcePath)
        val state =
            ResourceManagerState(
                catalog = FrozenResourceCatalog.value,
                dictionaries = listOf(installed),
            )
        val jitendexStatus = state.catalogDictionaries.single { it.resource.slotId == "jitendex" }
        assertTrue(jitendexStatus.slotOccupied)
        assertTrue(jitendexStatus.needsRepair)
        assertTrue(!jitendexStatus.installed)
        val jmdictStatus = state.catalogDictionaries.single { it.resource.slotId == "jmdict" }
        assertTrue(!jmdictStatus.slotOccupied)
        assertTrue(!jmdictStatus.installed)
    }

    @Test
    fun dictionaryInventoryRejectsInconsistentFlagsAndForgedAttribution() {
        val unoccupied =
            """{"schemaVersion":1,"type":"resource.dictionary.listed","payload":{"dictionaries":[{"slotId":"fixture","occupied":false,"valid":false,"sourceName":"fixture","sourceRevision":"","format":"unknown","entryCount":0,"schemaOk":false,"embeddedAttribution":{},"catalogResourceId":null,"attribution":[],"rebuildSourcePath":null,"language":"ja","publisherUpdate":false}]}}"""
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeDictionaryList(unoccupied)
        }

        val forgedAttribution =
            """{"schemaVersion":1,"type":"resource.dictionary.listed","payload":{"dictionaries":[{"slotId":"fixture","occupied":true,"valid":true,"sourceName":"Fixture","sourceRevision":"1","format":"yomitan","entryCount":1,"schemaOk":true,"embeddedAttribution":{},"catalogResourceId":null,"attribution":[{"name":"Fake","copyright":"Fake","license":"MIT","url":"https://example.com"}],"rebuildSourcePath":null,"language":"ja","publisherUpdate":false}]}}"""
        val forged =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeDictionaryList(forgedAttribution)
            }
        // The attribution check itself refused it, not the exact-key check before it.
        assertEquals("Uncatalogued dictionary cannot claim catalog attribution", forged.message)
    }

    @Test
    fun catalogDictionaryStatusRequiresUsableCatalogIdentity() {
        val expected = FrozenResourceCatalog.value.dictionary("jitendex-2026.07.09.0")!!
        val customInCatalogSlot =
            InstalledDictionary(
                slotId = expected.slotId,
                occupied = true,
                valid = true,
                sourceName = "Custom dictionary",
                sourceRevision = "1",
                format = "yomitan",
                entryCount = 1,
                schemaOk = true,
                embeddedAttribution = emptyMap(),
                catalogResourceId = null,
                attribution = emptyList(),
                rebuildSourcePath = null,
            )
        val customState =
            ResourceManagerState(
                catalog = FrozenResourceCatalog.value,
                dictionaries = listOf(customInCatalogSlot),
            )
        val customStatus = customState.catalogDictionaries.single { it.resource.slotId == "jitendex" }
        assertTrue(customStatus.slotOccupied)
        assertTrue(customStatus.needsRepair)
        assertTrue(!customStatus.installed)

        val installedCatalog =
            customInCatalogSlot.copy(
                sourceName = expected.dictionary.title,
                sourceRevision = expected.dictionary.revision,
                catalogResourceId = expected.resourceId,
                attribution = expected.attribution,
            )
        val installedState = customState.copy(dictionaries = listOf(installedCatalog))
        val installedStatus =
            installedState.catalogDictionaries.single { it.resource.slotId == "jitendex" }
        assertTrue(installedStatus.installed)
        assertTrue(!installedStatus.needsRepair)
    }

    @Test
    fun installedDictionaryWithUnknownCatalogIdentityIsRejected() {
        val unknownCatalogId =
            """{"schemaVersion":1,"type":"resource.dictionary.listed","payload":{"dictionaries":[{"slotId":"jitendex","occupied":true,"valid":true,"sourceName":"Jitendex.org [2026-07-09]","sourceRevision":"2026.07.09.0","format":"yomitan","entryCount":1,"schemaOk":true,"embeddedAttribution":{},"catalogResourceId":"not-in-catalog","attribution":[],"rebuildSourcePath":null,"language":"ja","publisherUpdate":false}]}}"""
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeDictionaryList(unknownCatalogId)
        }
    }

    /**
     * Review Focus 3. Catalog titles embed the date, so a publisher's update changes the title and
     * the revision; the slot keeps its catalog id and attribution. One rejected entry fails the
     * whole list, and the list is read at startup.
     */
    @Test
    fun publisherUpdatedCatalogDictionaryDecodesWithItsNewTitleAndRevision() {
        val jitendex = FrozenResourceCatalog.value.dictionary("jitendex-2026.07.09.0")!!

        val installed =
            ResourceBridgeCodec.decodeDictionaryList(updatedJitendexListing(publisherUpdate = true)).single()

        assertEquals(jitendex.resourceId, installed.catalogResourceId)
        assertEquals("Jitendex.org [2026-10-03]", installed.sourceName)
        assertEquals("2026.10.03.0", installed.sourceRevision)
        assertEquals(jitendex.attribution, installed.attribution)
        assertTrue(installed.publisherUpdate)
        val status =
            ResourceManagerState(catalog = FrozenResourceCatalog.value, dictionaries = listOf(installed))
                .catalogDictionaries
                .single { it.resource.slotId == "jitendex" }
        assertTrue(status.installed)
        assertTrue(!status.needsRepair)
    }

    @Test
    fun catalogDictionaryWithANewTitleAndRevisionIsRejectedUnlessPublisherUpdated() {
        val failure =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeDictionaryList(updatedJitendexListing(publisherUpdate = false))
            }
        assertEquals("Installed catalog dictionary identity is invalid", failure.message)
    }

    @Test
    fun publisherUpdatedCatalogDictionaryStillNeedsItsSlotAttributionAndLanguage() {
        val jitendex = FrozenResourceCatalog.value.dictionary("jitendex-2026.07.09.0")!!
        val jmdict = FrozenResourceCatalog.value.dictionary("jmdict-en-2026-07-17")!!
        val forged =
            listOf(
                updatedJitendexListing(publisherUpdate = true, attribution = "[]"),
                updatedJitendexListing(publisherUpdate = true, attribution = attributionJson(jmdict.attribution)),
                updatedJitendexListing(publisherUpdate = true, slotId = "jmdict"),
                updatedJitendexListing(publisherUpdate = true, language = "he"),
            )
        for (raw in forged) {
            val failure =
                assertThrows(ResourceBridgeException::class.java) {
                    ResourceBridgeCodec.decodeDictionaryList(raw)
                }
            assertEquals("Installed catalog dictionary identity is invalid", failure.message)
        }
        // The fixture itself is sound: only the forged field above is refused.
        assertEquals(
            jitendex.resourceId,
            ResourceBridgeCodec.decodeDictionaryList(updatedJitendexListing(publisherUpdate = true))
                .single()
                .catalogResourceId,
        )
    }

    @Test
    fun dictionaryListingRequiresThePublisherUpdateFlag() {
        val withoutFlag = updatedJitendexListing(publisherUpdate = false).replace(",\"publisherUpdate\":false", "")
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeDictionaryList(withoutFlag)
        }
    }

    private fun updatedJitendexListing(
        publisherUpdate: Boolean,
        slotId: String = "jitendex",
        language: String = "ja",
        attribution: String =
            attributionJson(FrozenResourceCatalog.value.dictionary("jitendex-2026.07.09.0")!!.attribution),
    ): String =
        """{"schemaVersion":1,"type":"resource.dictionary.listed","payload":{"dictionaries":[{"slotId":"$slotId","occupied":true,"valid":true,"sourceName":"Jitendex.org [2026-10-03]","sourceRevision":"2026.10.03.0","format":"yomitan","entryCount":1,"schemaOk":true,"embeddedAttribution":{},"catalogResourceId":"jitendex-2026.07.09.0","attribution":$attribution,"rebuildSourcePath":null,"language":"$language","publisherUpdate":$publisherUpdate}]}}"""

    private fun attributionJson(entries: List<ResourceAttribution>): String =
        entries.joinToString(prefix = "[", postfix = "]") { entry ->
            """{"name":"${entry.name}","copyright":"${entry.copyright}","license":"${entry.license}","url":"${entry.url}"}"""
        }

    @Test
    fun pythonBridgeErrorKeepsItsCodeWhateverOptionalFieldsItCarries() {
        // Every resource.* operation shares boundary.py's generic exception arm, so a Python crash
        // on this lane arrives with a faultId. Rejecting it would substitute invalid_resource_response
        // for the real code, and ResourceManager.userMessage formats that code into a user-visible
        // string -- the one thing this feature must not change.
        fun bridgeError(payload: String) = """{"schemaVersion":1,"type":"bridge.error","payload":$payload}"""

        val withFault =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeCleanup(
                    bridgeError(
                        """{"code":"internal_error","message":"Internal bridge failure","requestType":"resource.cleanup","faultId":"f0123abcd"}""",
                    ),
                )
            }
        assertEquals("internal_error", withFault.code)
        assertEquals("Internal bridge failure", withFault.message)
        assertEquals("f0123abcd", withFault.faultId)

        val withoutRequestType =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeCleanup(
                    bridgeError("""{"code":"internal_error","message":"Internal bridge failure","faultId":"f0123abcd"}"""),
                )
            }
        assertEquals("internal_error", withoutRequestType.code)
        assertEquals("f0123abcd", withoutRequestType.faultId)

        val withoutFault =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeCleanup(
                    bridgeError("""{"code":"resource_already_installed","message":"Slot is occupied","requestType":"resource.cleanup"}"""),
                )
            }
        assertEquals("resource_already_installed", withoutFault.code)
        assertEquals(null, withoutFault.faultId)

        val malformedFault =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeCleanup(
                    bridgeError("""{"code":"internal_error","message":"Internal bridge failure","faultId":"f0123abc"}"""),
                )
            }
        assertEquals("invalid_resource_response", malformedFault.code)

        val unknownField =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeCleanup(
                    bridgeError("""{"code":"internal_error","message":"Internal bridge failure","retryable":false}"""),
                )
            }
        assertEquals("invalid_resource_response", unknownField.code)
    }

    @Test
    fun duplicateOrUnknownResponseFieldsFailClosed() {
        val duplicate =
            """{"schemaVersion":1,"type":"resource.cleanup.result","payload":{"clean":true,"clean":true}}"""
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeCleanup(duplicate)
        }
        val unknown =
            """{"schemaVersion":1,"type":"resource.cleanup.result","payload":{"clean":true,"extra":false}}"""
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeCleanup(unknown)
        }
    }

    @Test
    fun resourceRequestsContainOnlyStrictOperationFields() {
        val raw =
            ResourceBridgeCodec.encodeDictionaryImportRequest(
                operation = "resource_0123456789abcdef",
                sourcePath = "/private/staged.zip",
                selectedSlotId = "jitendex",
                overwrite = true,
                catalogResourceId = "jitendex-2026.07.09.0",
            )
        assertTrue(raw.contains("\"type\":\"resource.dictionary.import\""))
        assertTrue(raw.contains("\"overwrite\":true"))
        assertTrue(!raw.contains("content://"))
    }

    @Test
    fun localResourceRequestsPreserveTypedFormatsAndPrivatePaths() {
        val dictionaryPreflight =
            ResourceBridgeCodec.encodeDictionaryPreflightRequest(
                operation = "resource_dictionary_preflight",
                sourcePath = "/private/dictionary.zip",
            )
        val frequency =
            ResourceBridgeCodec.encodeFrequencyImportRequest(
                operation = "resource_frequency",
                sourcePath = "/private/frequency.tsv",
                sourceId = "jpdb-frequency",
                sourceName = "JPDB Frequency",
                sourceFormat = FrequencySourceFormat.TSV,
                overwrite = false,
            )
        val pitch =
            ResourceBridgeCodec.encodePitchImportRequest(
                operation = "resource_pitch",
                sourcePath = "/private/pitch.zip",
                sourceId = "pitch-source",
                sourceName = "Pitch Source",
                sourceFormat = PitchAccentSourceFormat.YOMITAN_ZIP,
                overwrite = true,
            )
        val audio =
            ResourceBridgeCodec.encodeAudioPackImportRequest(
                operation = "resource_audio",
                sourcePath = "/private/audio.zip",
                packId = "nhk16",
                packPath = "user_files/nhk16_files",
                overwrite = false,
            )
        val audioPreflight =
            ResourceBridgeCodec.encodeAudioPackPreflightRequest(
                operation = "resource_audio_preflight",
                sourcePath = "/private/audio.zip",
                displayName = "NHK Audio.zip",
            )
        val known =
            ResourceBridgeCodec.encodeKnownWordsImportRequest(
                operation = "resource_known",
                sourcePath = "/private/known.json",
                sourceFormat = KnownWordsSourceFormat.JSON,
            )

        assertTrue(dictionaryPreflight.contains("\"type\":\"resource.dictionary.preflight\""))
        assertEquals(
            "fixture-dictionary-2026-08",
            ResourceBridgeCodec.decodeDictionaryPreflight(
                """{"schemaVersion":1,"type":"resource.dictionary.preflighted","payload":{"slotId":"fixture-dictionary-2026-08"}}""",
            ),
        )
        assertTrue(frequency.contains("\"sourceFormat\":\"tsv\""))
        assertTrue(pitch.contains("\"type\":\"resource.pitch.import\""))
        assertTrue(audio.contains("\"packId\":\"nhk16\""))
        assertTrue(audio.contains("\"packPath\":\"user_files/nhk16_files\""))
        assertTrue(audioPreflight.contains("\"displayName\":\"NHK Audio.zip\""))
        // The upstream collection is one archive of four packs, so the preflight
        // reports a list and the caller picks; the order the bridge sent survives.
        assertEquals(
            listOf(
                AudioPackCandidate("jpod", "user_files/jpod_files", "ajt"),
                AudioPackCandidate("nhk16", "user_files/nhk16_files", "nhk16"),
            ),
            ResourceBridgeCodec.decodeAudioPackPreflight(
                """{"schemaVersion":1,"type":"resource.audiopack.preflighted","payload":{"packs":[""" +
                    """{"packId":"jpod","packPath":"user_files/jpod_files","format":"ajt"},""" +
                    """{"packId":"nhk16","packPath":"user_files/nhk16_files","format":"nhk16"}]}}""",
            ),
        )
        // An archive whose root is the pack has no sub-path, which is a value here.
        assertEquals(
            "",
            ResourceBridgeCodec
                .decodeAudioPackPreflight(
                    """{"schemaVersion":1,"type":"resource.audiopack.preflighted","payload":{"packs":""" +
                        """[{"packId":"nhk16","packPath":"","format":"nhk16"}]}}""",
                ).single()
                .packPath,
        )
        for (rejected in
            listOf(
                """{"packs":[{"packId":"jpod101","packPath":"","format":"ajt"}]}""",
                """{"packs":[]}""",
                """{"packs":[{"packId":"jpod","packPath":"a","format":"ajt"},""" +
                    """{"packId":"jpod","packPath":"b","format":"ajt"}]}""",
            )
        ) {
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeAudioPackPreflight(
                    """{"schemaVersion":1,"type":"resource.audiopack.preflighted","payload":$rejected}""",
                )
            }
        }
        // A sub-path that climbs out of the archive must not reach the wire.
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.encodeAudioPackImportRequest(
                operation = "resource_audio",
                sourcePath = "/private/audio.zip",
                packId = "nhk16",
                packPath = "user_files/../../etc",
                overwrite = false,
            )
        }
        assertTrue(known.contains("\"sourceFormat\":\"json\""))
        assertTrue(
            listOf(dictionaryPreflight, frequency, pitch, audio, audioPreflight, known)
                .none { it.contains("content://") },
        )
    }

    @Test
    fun importedDictionaryAcceptsDesktopRevisionlessYomitanMetadata() {
        val imported =
            ResourceBridgeCodec.decodeImportedDictionary(
                """{"schemaVersion":1,"type":"resource.dictionary.imported","payload":{"slotId":"revisionless","catalogResourceId":null,"sourceName":"Revisionless","sourceRevision":"","entryCount":1,"skippedMalformed":0,"mediaWarnings":[],"archiveSha256":"${"0".repeat(64)}","attribution":[]}}""",
            )

        assertEquals("", imported.sourceRevision)
    }

    @Test
    fun importedDictionaryCarriesTheDeclaredLanguageReceipt() {
        val imported =
            ResourceBridgeCodec.decodeImportedDictionary(
                """{"schemaVersion":1,"type":"resource.dictionary.imported","payload":{"slotId":"jmdict-he","catalogResourceId":null,"sourceName":"JMdict","sourceRevision":"1","entryCount":1,"skippedMalformed":0,"mediaWarnings":[],"archiveSha256":"${"0".repeat(64)}","attribution":[],"sourceLanguage":"ja","sourceLanguageMismatch":true}}""",
            )

        assertEquals("ja", imported.sourceLanguage)
        assertTrue(imported.sourceLanguageMismatch)
        // An older bridge sends neither key: no receipt.
        val revisionless =
            ResourceBridgeCodec.decodeImportedDictionary(
                """{"schemaVersion":1,"type":"resource.dictionary.imported","payload":{"slotId":"revisionless","catalogResourceId":null,"sourceName":"Revisionless","sourceRevision":"","entryCount":1,"skippedMalformed":0,"mediaWarnings":[],"archiveSha256":"${"0".repeat(64)}","attribution":[]}}""",
            )
        assertTrue(!revisionless.sourceLanguageMismatch)
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeImportedDictionary(
                """{"schemaVersion":1,"type":"resource.dictionary.imported","payload":{"slotId":"x","catalogResourceId":null,"sourceName":"X","sourceRevision":"","entryCount":1,"skippedMalformed":0,"mediaWarnings":[],"archiveSha256":"${"0".repeat(64)}","attribution":[],"sourceLanguage":"<b>","sourceLanguageMismatch":true}}""",
            )
        }
    }

    @Test
    fun importedPitchAcceptsDesktopYomitanInstalledFormat() {
        val imported =
            ResourceBridgeCodec.decodeImportedPitch(
                """{"schemaVersion":1,"type":"resource.pitch.imported","payload":{"sourceId":"yomitan-pitch","sourceName":"Yomitan Pitch","sourceRevision":"1","sourceFormat":"yomitan-pitch","entryCount":1,"skippedDisplayOnly":0,"skippedMalformed":0,"archiveSha256":"${"0".repeat(64)}"}}""",
            )

        assertEquals("yomitan-pitch", imported.sourceFormat)
    }

    @Test
    fun frequencyArchiveRevisionIsBoundedBeforePythonCanPublishItsSlot() {
        ResourceBridgeCodec.validateFrequencyArchiveMetadata(
            frequencyArchive("a".repeat(4096)),
        )

        val failure =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.validateFrequencyArchiveMetadata(
                    frequencyArchive("a".repeat(4097)),
                )
            }

        assertEquals("frequency_import_failed", failure.code)
    }

    @Test
    fun insufficientStorageBridgeErrorMapsToTypedStorageFailure() {
        val failure =
            assertThrows(ResourceStorageException::class.java) {
                ResourceBridgeCodec.decodeImportedDictionary(
                    """{"schemaVersion":1,"type":"bridge.error","payload":{"code":"insufficient_storage","message":"Not enough free space for this resource operation"}}""",
                )
            }

        assertEquals(null, failure.requiredBytes)
        assertEquals(null, failure.availableBytes)
    }

    @Test
    fun knownWordManagementRequestsAndResponsesAreStrictAndBounded() {
        val previewRequest =
            ResourceBridgeCodec.encodeKnownWordsPreviewRequest(
                operation = "known_preview",
                sourcePath = "/private/known.txt",
                sourceFormat = KnownWordsSourceFormat.TEXT,
            )
        val listRequest =
            ResourceBridgeCodec.encodeKnownWordsListRequest(
                operation = "known_list",
                query = "猫",
                offset = 0,
                limit = 100,
            )
        val removeRequest =
            ResourceBridgeCodec.encodeKnownWordsRemoveRequest(
                operation = "known_remove",
                words = listOf("猫", "犬"),
            )
        val resetRequest =
            ResourceBridgeCodec.encodeKnownWordsResetRequest(
                operation = "known_reset",
                scope = KnownWordsResetScope.USER,
            )

        assertTrue(previewRequest.contains("\"type\":\"resource.knownwords.preview\""))
        assertTrue(listRequest.contains("\"query\":\"猫\""))
        assertTrue(removeRequest.contains("\"words\":[\"猫\",\"犬\"]"))
        assertTrue(resetRequest.contains("\"scope\":\"user\""))

        val preview =
            ResourceBridgeCodec.decodeKnownWordsPreview(
                """{"schemaVersion":1,"type":"resource.knownwords.previewed","payload":{"format":"generic","importedCount":2,"totalEntries":3,"isGeneric":true,"sampleWords":["犬","猫"]}}""",
            )
        assertEquals(listOf("犬", "猫"), preview.sampleWords)

        val page =
            ResourceBridgeCodec.decodeKnownWordsPage(
                """{"schemaVersion":1,"type":"resource.knownwords.listed","payload":{"query":"猫","offset":0,"totalCount":1,"words":["猫"],"hasMore":false}}""",
            )
        assertEquals(listOf("猫"), page.words)
        assertTrue(!page.hasMore)

        assertEquals(
            2L,
            ResourceBridgeCodec.decodeKnownWordsRemoved(
                """{"schemaVersion":1,"type":"resource.knownwords.removed","payload":{"removedCount":2}}""",
            ),
        )
        assertEquals(
            KnownWordsResetResult(KnownWordsResetScope.CACHE, 4L),
            ResourceBridgeCodec.decodeKnownWordsReset(
                """{"schemaVersion":1,"type":"resource.knownwords.reset","payload":{"scope":"cache","removedCount":4}}""",
            ),
        )
        assertEquals(
            KnownWordsExport("/private/export.txt", 2L, 14L),
            ResourceBridgeCodec.decodeKnownWordsExport(
                """{"schemaVersion":1,"type":"resource.knownwords.exported","payload":{"exportPath":"/private/export.txt","exportedCount":2,"sizeBytes":14}}""",
            ),
        )
    }

    @Test
    fun minedWordsRemovalRequestValidatesAndRoundTripsTheRemovedCount() {
        val request =
            ResourceBridgeCodec.encodeMinedWordsRemoveRequest(
                operation = "mined_remove",
                words = listOf("猫", "犬"),
            )

        assertTrue(request.contains("\"type\":\"resource.minedwords.remove\""))
        assertTrue(request.contains("\"words\":[\"猫\",\"犬\"]"))

        assertThrows(IllegalArgumentException::class.java) {
            ResourceBridgeCodec.encodeMinedWordsRemoveRequest("mined_remove", emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            ResourceBridgeCodec.encodeMinedWordsRemoveRequest("mined_remove", List(257) { "word$it" })
        }
        assertThrows(IllegalArgumentException::class.java) {
            ResourceBridgeCodec.encodeMinedWordsRemoveRequest("mined_remove", listOf("dup", "dup"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ResourceBridgeCodec.encodeMinedWordsRemoveRequest("mined_remove", listOf(""))
        }

        assertEquals(
            2L,
            ResourceBridgeCodec.decodeMinedWordsRemoved(
                """{"schemaVersion":1,"type":"resource.minedwords.removed","payload":{"removedCount":2}}""",
            ),
        )
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeMinedWordsRemoved(
                """{"schemaVersion":1,"type":"resource.minedwords.removed","payload":{"removedCount":2,"extra":1}}""",
            )
        }
    }

    @Test
    fun localResourceInventoryDecodesEveryInstalledClass() {
        val raw =
            """{"schemaVersion":1,"type":"resource.local.listed","payload":{"frequencies":[{"sourceId":"jpdb","sourceName":"JPDB","format":"yomitan-freq","entryCount":100,"schemaOk":true,"schemaVersion":2,"isCategorical":false,"rebuildSourcePath":null,"language":"ja"}],"pitchSources":[{"sourceId":"nhk","sourceName":"NHK","sourceRevision":"1","format":"csv","entryCount":20,"schemaOk":true,"schemaVersion":1,"rebuildSourcePath":null,"language":"ja"}],"audioPacks":[{"packId":"nhk16","sourceName":"nhk16","format":"nhk16","entryCount":30,"contentAvailable":true,"language":"ja"}],"knownWords":{"totalCount":12,"userCount":2,"ankiCount":9,"minedCount":1,"schemaOk":true},"wordsets":[{"wordsetId":"surnames","displayName":"Surnames","entryCount":98406}],"languageData":[]}}"""

        val inventory = ResourceBridgeCodec.decodeLocalResourceList(raw)

        assertEquals(listOf("jpdb"), inventory.frequencies.map { it.sourceId })
        assertEquals(listOf("NHK"), inventory.pitchSources.map { it.sourceName })
        assertEquals(listOf("nhk16"), inventory.audioPacks.map { it.packId })
        assertEquals(2L, inventory.knownWords.userCount)
        assertEquals(listOf("surnames"), inventory.wordsets.map { it.wordsetId })
    }

    @Test
    fun localResourceInventoryRejectsDuplicateIdsAndInconsistentCounts() {
        val duplicateFrequency =
            """{"schemaVersion":1,"type":"resource.local.listed","payload":{"frequencies":[{"sourceId":"same","sourceName":"One","format":"csv","entryCount":1,"schemaOk":true,"schemaVersion":2,"isCategorical":false,"rebuildSourcePath":null,"language":"ja"},{"sourceId":"same","sourceName":"Two","format":"csv","entryCount":1,"schemaOk":true,"schemaVersion":2,"isCategorical":false,"rebuildSourcePath":null,"language":"ja"}],"pitchSources":[],"audioPacks":[],"knownWords":{"totalCount":0,"userCount":0,"ankiCount":0,"minedCount":0,"schemaOk":true},"wordsets":[],"languageData":[]}}"""
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeLocalResourceList(duplicateFrequency)
        }

        val inconsistentKnownWords =
            """{"schemaVersion":1,"type":"resource.local.listed","payload":{"frequencies":[],"pitchSources":[],"audioPacks":[],"knownWords":{"totalCount":1,"userCount":1,"ankiCount":1,"minedCount":0,"schemaOk":true},"wordsets":[],"languageData":[]}}"""
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeLocalResourceList(inconsistentKnownWords)
        }
    }

    @Test
    fun dictionaryDeleteRequestCarriesTheSlot() {
        val encoded = ResourceBridgeCodec.encodeDictionaryDeleteRequest("resource-abc", "jmdict")

        assertTrue(encoded.contains(""""type":"resource.dictionary.delete""""))
        assertTrue(encoded.contains(""""slotId":"jmdict""""))
    }

    @Test
    fun localResourceDeleteRequestCarriesKindAndSlot() {
        val encoded =
            ResourceBridgeCodec.encodeLocalResourceDeleteRequest(
                "resource-abc",
                InstalledResourceKind.AUDIO_PACK,
                "jpod101",
            )

        assertTrue(encoded.contains(""""type":"resource.local.delete""""))
        assertTrue(encoded.contains(""""kind":"audio-pack""""))
        assertTrue(encoded.contains(""""slotId":"jpod101""""))
    }

    @Test
    fun localResourceDeleteRequestRejectsTheDictionaryKind() {
        assertThrows(IllegalArgumentException::class.java) {
            ResourceBridgeCodec.encodeLocalResourceDeleteRequest(
                "resource-abc",
                InstalledResourceKind.DICTIONARY,
                "jmdict",
            )
        }
    }

    @Test
    fun deleteResponseFromAnotherSlotIsRejected() {
        val raw =
            """{"schemaVersion":1,"type":"resource.dictionary.deleted","payload":{"slotId":"other","removed":true}}"""

        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeDictionaryDeleted(raw, "jmdict")
        }
    }

    @Test
    fun deleteResponseFromAnotherKindIsRejected() {
        val raw =
            """{"schemaVersion":1,"type":"resource.local.deleted","payload":{"kind":"frequency","slotId":"nhk","removed":true}}"""

        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeLocalResourceDeleted(raw, InstalledResourceKind.PITCH, "nhk")
        }
    }

    @Test
    fun deleteResponseWithAnExtraFieldIsRejected() {
        val raw =
            """{"schemaVersion":1,"type":"resource.local.deleted","payload":{"kind":"pitch","slotId":"nhk","removed":true,"extra":1}}"""

        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeLocalResourceDeleted(raw, InstalledResourceKind.PITCH, "nhk")
        }
    }

    @Test
    fun deleteResponsesReportWhetherAnythingWasRemoved() {
        val dictionary =
            """{"schemaVersion":1,"type":"resource.dictionary.deleted","payload":{"slotId":"jmdict","removed":false}}"""
        val local =
            """{"schemaVersion":1,"type":"resource.local.deleted","payload":{"kind":"pitch","slotId":"nhk","removed":true}}"""

        assertEquals(false, ResourceBridgeCodec.decodeDictionaryDeleted(dictionary, "jmdict"))
        assertEquals(
            true,
            ResourceBridgeCodec.decodeLocalResourceDeleted(local, InstalledResourceKind.PITCH, "nhk"),
        )
    }

    @Test
    fun resourceProgressDecodesImportingItemsEnvelope() {
        val raw =
            """{"schemaVersion":1,"type":"resource.progress","payload":{"operationId":"resource_1a2b3c4d","phase":"importing","kind":"items","current":3,"total":30}}"""

        val event = ResourceBridgeCodec.decodeResourceProgress(raw)

        assertEquals("resource_1a2b3c4d", event.operationId)
        assertEquals(ResourceOperationPhase.IMPORTING, event.phase)
        assertEquals(ResourceProgressUnit.ITEMS, event.unit)
        assertEquals(3L, event.current)
        assertEquals(30L, event.total)
    }

    @Test
    fun resourceProgressDecodesInstallingBytesEnvelope() {
        val raw =
            """{"schemaVersion":1,"type":"resource.progress","payload":{"operationId":"resource_1a2b3c4d","phase":"installing","kind":"bytes","current":1024,"total":2048}}"""

        val event = ResourceBridgeCodec.decodeResourceProgress(raw)

        assertEquals(ResourceOperationPhase.INSTALLING, event.phase)
        assertEquals(ResourceProgressUnit.BYTES, event.unit)
        assertEquals(1024L, event.current)
        assertEquals(2048L, event.total)
    }

    @Test
    fun resourceProgressDecodesFinalizingStageMarker() {
        val raw =
            """{"schemaVersion":1,"type":"resource.progress","payload":{"operationId":"resource_1a2b3c4d","phase":"finalizing","kind":"items","current":0,"total":0}}"""

        val event = ResourceBridgeCodec.decodeResourceProgress(raw)

        assertEquals(ResourceOperationPhase.FINALIZING, event.phase)
        assertEquals(0L, event.current)
        assertEquals(0L, event.total)
    }

    @Test
    fun resourceProgressRejectsMalformedEnvelopes() {
        fun progress(payload: String) = """{"schemaVersion":1,"type":"resource.progress","payload":$payload}"""

        val rejected =
            listOf(
                // unknown phase
                progress(
                    """{"operationId":"resource_1a2b3c4d","phase":"downloading","kind":"items","current":1,"total":2}""",
                ),
                // unknown kind
                progress(
                    """{"operationId":"resource_1a2b3c4d","phase":"importing","kind":"percent","current":1,"total":2}""",
                ),
                // missing field (total)
                progress("""{"operationId":"resource_1a2b3c4d","phase":"importing","kind":"items","current":1}"""),
                // negative current
                progress(
                    """{"operationId":"resource_1a2b3c4d","phase":"importing","kind":"items","current":-1,"total":2}""",
                ),
                // negative total
                progress(
                    """{"operationId":"resource_1a2b3c4d","phase":"importing","kind":"items","current":1,"total":-2}""",
                ),
                // unexpected extra field
                progress(
                    """{"operationId":"resource_1a2b3c4d","phase":"importing","kind":"items","current":1,"total":2,"message":"hi"}""",
                ),
            )
        for (raw in rejected) {
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeResourceProgress(raw)
            }
        }

        val wrongType =
            """{"schemaVersion":1,"type":"resource.progresss","payload":{"operationId":"resource_1a2b3c4d","phase":"importing","kind":"items","current":1,"total":2}}"""
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeResourceProgress(wrongType)
        }

        val wrongSchemaVersion =
            """{"schemaVersion":2,"type":"resource.progress","payload":{"operationId":"resource_1a2b3c4d","phase":"importing","kind":"items","current":1,"total":2}}"""
        assertThrows(ResourceBridgeException::class.java) {
            ResourceBridgeCodec.decodeResourceProgress(wrongSchemaVersion)
        }
    }

    @Test
    fun updatesCheckRequestCarriesTheChainsInOrderWithExactKeys() {
        val raw =
            ResourceBridgeCodec.encodeUpdatesCheckRequest(
                ResourceUpdateCheckRequest(
                    operationId = "resource_0123abcd",
                    language = "ja",
                    dictionaryIds = listOf("jmdict", "jitendex"),
                    frequencyIds = listOf("jpdb"),
                    pitchIds = emptyList(),
                ),
            )

        assertEquals(
            """{"schemaVersion":1,"type":"resource.updates.check","payload":{"operationId":"resource_0123abcd","language":"ja","dictionaryIds":["jmdict","jitendex"],"frequencyIds":["jpdb"],"pitchIds":[]}}""",
            raw,
        )
    }

    @Test
    fun updatesCheckRequestRefusesWhatPythonWouldRefuse() {
        val valid =
            ResourceUpdateCheckRequest("resource_0123abcd", "ja", listOf("jitendex"), emptyList(), emptyList())
        listOf(
            valid.copy(operationId = "Not An Id"),
            valid.copy(language = "japanese"),
            valid.copy(dictionaryIds = listOf("../escape")),
            valid.copy(pitchIds = List(129) { "slot$it" }),
        ).forEach { request ->
            assertThrows(IllegalArgumentException::class.java) {
                ResourceBridgeCodec.encodeUpdatesCheckRequest(request)
            }
        }
    }

    @Test
    fun updatesCheckedDecodesEveryKindAndTheCounts() {
        val decoded =
            ResourceBridgeCodec.decodeUpdatesChecked(
                updatesChecked(
                    """{"checked":3,"reached":true,"failedCount":1,"updates":[""" +
                        updateJson() + "," +
                        updateJson(kind = "frequency", slotId = "jpdb", currentRevision = "", maxArchiveBytes = 536870912) +
                        "]}",
                ),
            )

        assertEquals(3, decoded.checked)
        assertTrue(decoded.reached)
        assertEquals(1, decoded.failedCount)
        assertEquals(
            ResourceUpdate(
                kind = ResourceUpdateKind.DICTIONARY,
                slotId = "jitendex",
                currentRevision = "2026.07.09.0",
                latestRevision = "2026.10.03.0",
                title = "Jitendex.org [2026-10-03]",
                downloadUrl = "https://example.org/jitendex.zip",
                maxArchiveBytes = 1073741824,
            ),
            decoded.updates.first(),
        )
        assertEquals(ResourceUpdateKind.FREQUENCY, decoded.updates[1].kind)
        assertEquals("", decoded.updates[1].currentRevision)
    }

    @Test
    fun updatesCheckedRefusesAnAnswerOutsideTheBridgeContract() {
        listOf(
            """{"checked":1,"reached":true,"failedCount":0,"updates":[${updateJson(kind = "audio")}]}""",
            """{"checked":1,"reached":true,"failedCount":0,"updates":[${updateJson(slotId = "../x")}]}""",
            """{"checked":1,"reached":true,"failedCount":0,"updates":[${updateJson(title = " padded ")}]}""",
            """{"checked":1,"reached":true,"failedCount":0,"updates":[${updateJson(latestRevision = "")}]}""",
            """{"checked":1,"reached":true,"failedCount":0,"updates":[${updateJson(maxArchiveBytes = 1073741825)}]}""",
            """{"checked":1,"reached":true,"failedCount":0,"updates":[${updateJson(kind = "pitch", maxArchiveBytes = 1073741824)}]}""",
            """{"checked":1,"reached":true,"failedCount":2,"updates":[]}""",
            """{"checked":1,"reached":true,"failedCount":0,"updates":[],"extra":1}""",
        ).forEach { payload ->
            val failure =
                assertThrows(ResourceBridgeException::class.java) {
                    ResourceBridgeCodec.decodeUpdatesChecked(updatesChecked(payload))
                }
            assertEquals(payload, "invalid_resource_response", failure.code)
        }
    }

    @Test
    fun updatesCheckedFailsOnlyTheSlotWhoseDownloadUrlIsUnusable() {
        listOf(
            "http://example.org/x.zip",
            "https://example.org/[Freq] List.zip",
            "https://example.org/x.zip#latest",
            "https://user@example.org/x.zip",
        ).forEach { downloadUrl ->
            val unusable = updateJson(slotId = "broken-url", downloadUrl = downloadUrl)

            val mixed =
                ResourceBridgeCodec.decodeUpdatesChecked(
                    updatesChecked("""{"checked":3,"reached":true,"failedCount":1,"updates":[$unusable,${updateJson()}]}"""),
                )
            assertEquals(downloadUrl, listOf("jitendex"), mixed.updates.map { it.slotId })
            assertEquals(downloadUrl, 2, mixed.failedCount)
            assertTrue(downloadUrl, mixed.reached)

            // Nothing usable came back, so the check must not read as up to date.
            val alone =
                ResourceBridgeCodec.decodeUpdatesChecked(
                    updatesChecked("""{"checked":1,"reached":true,"failedCount":0,"updates":[$unusable]}"""),
                )
            assertTrue(downloadUrl, alone.updates.isEmpty())
            assertEquals(downloadUrl, 1, alone.failedCount)
            assertFalse(downloadUrl, alone.reached)
        }
    }

    @Test
    fun updatesCheckedRefusesMoreAnswersThanSlotsEvenWhenAUrlIsUnusable() {
        val unusable = updateJson(downloadUrl = "http://example.org/x.zip")

        val failure =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeUpdatesChecked(
                    updatesChecked("""{"checked":1,"reached":true,"failedCount":1,"updates":[$unusable]}"""),
                )
            }

        assertEquals("invalid_resource_response", failure.code)
    }

    @Test
    fun updatesCheckedSurfacesTheBridgeErrorCode() {
        val failure =
            assertThrows(ResourceBridgeException::class.java) {
                ResourceBridgeCodec.decodeUpdatesChecked(
                    """{"schemaVersion":1,"type":"bridge.error","payload":{"code":"resource_operation_cancelled","message":"cancelled"}}""",
                )
            }

        assertEquals("resource_operation_cancelled", failure.code)
    }

    @Test
    fun updateInstallRequestCarriesExactKeys() {
        val update =
            ResourceUpdate(
                ResourceUpdateKind.PITCH,
                "kanjium",
                "1",
                "2",
                "Kanjium",
                "https://example.org/kanjium.zip",
                536870912,
            )

        assertEquals(
            """{"schemaVersion":1,"type":"resource.update.install","payload":{"operationId":"resource_4567cdef","kind":"pitch","slotId":"kanjium","sourcePath":"/data/user/0/app/no_backup/resource-downloads/update-resource_4567cdef.zip","displayName":"Kanjium","language":"ja"}}""",
            ResourceBridgeCodec.encodeUpdateInstallRequest(
                "resource_4567cdef",
                update,
                "/data/user/0/app/no_backup/resource-downloads/update-resource_4567cdef.zip",
                "ja",
            ),
        )
    }

    private fun updatesChecked(payload: String): String =
        """{"schemaVersion":1,"type":"resource.updates.checked","payload":$payload}"""

    private fun updateJson(
        kind: String = "dictionary",
        slotId: String = "jitendex",
        currentRevision: String = "2026.07.09.0",
        latestRevision: String = "2026.10.03.0",
        title: String = "Jitendex.org [2026-10-03]",
        downloadUrl: String = "https://example.org/jitendex.zip",
        maxArchiveBytes: Long = 1073741824,
    ): String =
        """{"kind":"$kind","slotId":"$slotId","currentRevision":"$currentRevision","latestRevision":"$latestRevision","title":"$title","downloadUrl":"$downloadUrl","maxArchiveBytes":$maxArchiveBytes}"""

    private fun frequencyArchive(revision: String): File {
        val archive = File(temporary.root, "frequency-${revision.length}.zip")
        ZipOutputStream(archive.outputStream()).use { output ->
            output.putNextEntry(ZipEntry("index.json"))
            output.write(
                """{"title":"Fixture Frequency","revision":"$revision"}"""
                    .toByteArray(Charsets.UTF_8),
            )
            output.closeEntry()
        }
        return archive
    }
}
