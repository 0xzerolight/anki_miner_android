package com.ankiminer.android.ui.video

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasNoClickAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.ankiminer.android.R
import com.ankiminer.android.data.anki.UndoneRunReceipt
import com.ankiminer.android.dictionary.CurationDefinition
import com.ankiminer.android.engine.AudioTrackInfo
import com.ankiminer.android.engine.DefinitionEntry
import com.ankiminer.android.engine.SubtitleCue
import com.ankiminer.android.media.SafDocument
import com.ankiminer.android.mining.AnkiWriteState
import com.ankiminer.android.mining.CurationCandidate
import com.ankiminer.android.mining.CurationClipWindow
import com.ankiminer.android.mining.CurationLineExpansion
import com.ankiminer.android.mining.CurationPage
import com.ankiminer.android.mining.CurationRequest
import com.ankiminer.android.mining.CurationSentence
import com.ankiminer.android.mining.FakeMiningRunUndoManager
import com.ankiminer.android.mining.MiningFailure
import com.ankiminer.android.mining.MiningProgress
import com.ankiminer.android.mining.MiningRunState
import com.ankiminer.android.mining.ProcessingResult
import com.ankiminer.android.player.CurationPreviewPlayer
import com.ankiminer.android.player.FakeCurationPreviewPlayer
import com.ankiminer.android.ui.mining.ClipWindowSeconds
import com.ankiminer.android.ui.mining.ClipWindowUiState
import com.ankiminer.android.ui.mining.CurationPlayerTestTags
import com.ankiminer.android.ui.mining.ExpansionPreview
import com.ankiminer.android.ui.mining.CURATION_FILTER_TEST_TAG
import com.ankiminer.android.ui.mining.CURATION_SEARCH_TEST_TAG
import com.ankiminer.android.ui.mining.CURATION_SORT_TEST_TAG
import com.ankiminer.android.ui.mining.CURATION_TOOLS_TOGGLE_TEST_TAG
import com.ankiminer.android.ui.mining.MAX_SAVEABLE_QUERY_LENGTH
import com.ankiminer.android.ui.mining.MediaMiningLabels
import com.ankiminer.android.ui.mining.MINING_FAILURE_TEST_TAG
import com.ankiminer.android.ui.mining.MiningFieldAdvisories
import com.ankiminer.android.ui.mining.SentenceAudioAdvisory
import com.ankiminer.android.ui.theme.AnkiMinerTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class VideoMiningScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun setupUsesExplicitVideoAndSubtitleActionsBeforeStart() {
        var pickedVideo = false
        var pickedSubtitle = false
        var started = false
        val state =
            VideoMiningUiState(
                video = DocumentSlotState(document("video", "episode.mkv")),
                subtitle = DocumentSlotState(document("subtitle", "episode.srt")),
            )

        setScreen(
            state = state,
            onPickVideo = { pickedVideo = true },
            onPickSubtitle = { pickedSubtitle = true },
            onStart = { started = true },
        )

        composeRule.onNodeWithTag(VideoMiningTestTags.PICK_VIDEO).performClick()
        composeRule.onNodeWithTag(VideoMiningTestTags.PICK_SUBTITLE).performClick()
        composeRule.onNodeWithTag(VideoMiningTestTags.START).assertIsEnabled().performClick()

        composeRule.runOnIdle {
            assertTrue(pickedVideo)
            assertTrue(pickedSubtitle)
            assertTrue(started)
        }
    }

    @Test
    fun timingTestRequiresBothSourcesIdleRunAndValidOffset() {
        var opened = false
        setScreen(
            state =
                VideoMiningUiState(
                    video = DocumentSlotState(document("video", "episode.mkv")),
                    subtitle = DocumentSlotState(document("subtitle", "episode.srt")),
                ),
            onTestTiming = { opened = true },
            fontScale = 2f,
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.TEST_TIMING))
        // Large text is compact at any width: the button goes under the field, not into its label.
        val field =
            composeRule.onNodeWithTag(VideoMiningTestTags.SUBTITLE_OFFSET_FIELD).getUnclippedBoundsInRoot()
        val button = composeRule.onNodeWithTag(VideoMiningTestTags.TEST_TIMING).getUnclippedBoundsInRoot()
        assertTrue("Test timing must not take width from the field", button.top >= field.bottom)
        composeRule.onNodeWithTag(VideoMiningTestTags.TEST_TIMING).assertIsEnabled().performClick()

        composeRule.runOnIdle { assertTrue(opened) }
    }

    @Test
    fun invalidOffsetDisablesTimingTest() {
        setScreen(
            state =
                VideoMiningUiState(
                    video = DocumentSlotState(document("video", "episode.mkv")),
                    subtitle = DocumentSlotState(document("subtitle", "episode.srt")),
                    subtitleOffsetDraft = "invalid",
                    subtitleOffsetDraftInvalid = true,
                ),
        )
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.TEST_TIMING))
        composeRule.onNodeWithTag(VideoMiningTestTags.TEST_TIMING).assertIsNotEnabled()
    }

    @Test
    fun pendingStartFreezesEverySelectedDocumentAction() {
        setScreen(
            state =
                VideoMiningUiState(
                    video = DocumentSlotState(document("video", "episode.mkv")),
                    subtitle = DocumentSlotState(document("subtitle", "episode.srt")),
                    startPending = true,
                ),
        )

        composeRule.onNodeWithTag(VideoMiningTestTags.PICK_VIDEO).assertIsNotEnabled()
        composeRule.onNodeWithTag(VideoMiningTestTags.CLEAR_VIDEO).assertIsNotEnabled()
        composeRule.onNodeWithTag(VideoMiningTestTags.PICK_SUBTITLE).assertIsNotEnabled()
        composeRule.onNodeWithTag(VideoMiningTestTags.CLEAR_SUBTITLE).assertIsNotEnabled()
        // 320dp is compact: Replace and the trash icon still share one row instead of stacking.
        val pick = composeRule.onNodeWithTag(VideoMiningTestTags.PICK_VIDEO).getUnclippedBoundsInRoot()
        val clear = composeRule.onNodeWithTag(VideoMiningTestTags.CLEAR_VIDEO).getUnclippedBoundsInRoot()
        assertTrue("Replace and remove must share a row", clear.top < pick.bottom && pick.top < clear.bottom)
        // START is asserted last: scrolling to it can dispose the slot actions above.
        composeRule.onNodeWithTag(VideoMiningTestTags.START).assertIsNotEnabled()
    }

    @Test
    fun secondarySubtitleRowsStayHiddenWhileTheToggleIsOff() {
        setScreen(
            state =
                VideoMiningUiState(
                    video = DocumentSlotState(document("video", "episode.mkv")),
                    subtitle = DocumentSlotState(document("subtitle", "episode.srt")),
                    // A pick kept from before the toggle went off is neither shown nor editable.
                    secondarySubtitle = DocumentSlotState(document("translation", "episode.en.srt")),
                    secondarySubtitleOffsetDraft = "-1500",
                ),
        )

        composeRule.onNodeWithTag(VideoMiningTestTags.PICK_SUBTITLE).assertIsDisplayed()
        composeRule.onAllNodesWithTag(VideoMiningTestTags.PICK_SECONDARY_SUBTITLE).assertCountEquals(0)
        composeRule.onAllNodesWithText("episode.en.srt", substring = true).assertCountEquals(0)
        assertThrows(AssertionError::class.java) {
            composeRule
                .onNodeWithTag(VideoMiningTestTags.CONTENT)
                .performScrollToNode(hasTestTag(VideoMiningTestTags.SECONDARY_SUBTITLE_OFFSET_FIELD))
        }
    }

    @Test
    fun secondarySubtitleRowsPickClearAndValidateTheOffsetWhileTheToggleIsOn() {
        var picked = false
        var cleared = false
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    video = DocumentSlotState(document("video", "episode.mkv")),
                    subtitle = DocumentSlotState(document("subtitle", "episode.srt")),
                    secondarySubtitleEnabled = true,
                    secondarySubtitle = DocumentSlotState(document("translation", "episode.en.srt")),
                ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(
                    state = state,
                    onPickSecondarySubtitle = { picked = true },
                    onClearSecondarySubtitle = { cleared = true },
                    // Controlled like the real route: a field whose value never moves gets reset
                    // by the IME.
                    onSecondarySubtitleOffsetDraftChange = {
                        state = state.copy(secondarySubtitleOffsetDraft = it)
                    },
                )
            }
        }

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.PICK_SECONDARY_SUBTITLE))
        composeRule.onNodeWithTag(VideoMiningTestTags.PICK_SECONDARY_SUBTITLE).performClick()
        composeRule.onNodeWithTag(VideoMiningTestTags.CLEAR_SECONDARY_SUBTITLE).performClick()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.SECONDARY_SUBTITLE_OFFSET_FIELD))
        composeRule
            .onNodeWithTag(VideoMiningTestTags.SECONDARY_SUBTITLE_OFFSET_FIELD)
            .performTextReplacement("-1500")
        composeRule.runOnIdle {
            assertTrue(picked)
            assertTrue(cleared)
            assertEquals("-1500", state.secondarySubtitleOffsetDraft)
        }

        composeRule.runOnIdle {
            state = state.copy(secondarySubtitleOffsetDraft = "1.5", secondarySubtitleOffsetDraftInvalid = true)
        }
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.SECONDARY_SUBTITLE_OFFSET_FIELD))
        composeRule
            .onNodeWithText(
                InstrumentationRegistry.getInstrumentation().targetContext.getString(
                    R.string.video_secondary_subtitle_offset_error,
                ),
            ).assertIsDisplayed()
        composeRule.onNodeWithTag(VideoMiningTestTags.START).assertIsNotEnabled()
    }

    @Test
    fun idleWithNothingChosenShowsOnlyTheHintAndThePickers() {
        setScreen(state = VideoMiningUiState())

        // The empty slot is announced with its label, though nothing is drawn for it.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        composeRule
            .onNode(
                hasText(context.getString(MediaMiningLabels.VIDEO.fileLabel)) and
                    hasStateDescription(context.getString(R.string.no_file_selected)),
            ).assertExists()
        composeRule.onNodeWithTag(VideoMiningTestTags.SETUP_HINT).assertIsDisplayed()
        composeRule.onNodeWithTag(VideoMiningTestTags.SUBTITLE_OFFSET_FIELD).assertDoesNotExist()
        composeRule.onNodeWithTag(VideoMiningTestTags.TEST_TIMING).assertDoesNotExist()
        composeRule.onNodeWithTag(VideoMiningTestTags.AUDIO_TRACKS).assertDoesNotExist()
    }

    @Test
    fun theAudioLaneNeverOffersAudioTracks() {
        setScreen(
            state =
                VideoMiningUiState(
                    video = DocumentSlotState(document("audio", "episode.m4a")),
                    subtitle = DocumentSlotState(document("subtitle", "episode.srt")),
                ),
            labels = MediaMiningLabels.AUDIO,
        )

        composeRule.onNodeWithTag(VideoMiningTestTags.SUBTITLE_OFFSET_FIELD).assertExists()
        composeRule.onNodeWithTag(VideoMiningTestTags.AUDIO_TRACKS).assertDoesNotExist()
    }

    @Test
    fun audioTrackProbePendingDisablesTracksButtonAndStart() {
        setScreen(
            state =
                VideoMiningUiState(
                    video = DocumentSlotState(document("video", "episode.mkv")),
                    subtitle = DocumentSlotState(document("subtitle", "episode.srt")),
                    audioTrackProbePending = true,
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.AUDIO_TRACKS))
        composeRule.onNodeWithTag(VideoMiningTestTags.AUDIO_TRACKS).assertIsNotEnabled()
        composeRule.onNodeWithTag(VideoMiningTestTags.START).assertIsNotEnabled()
    }

    @Test
    fun audioTrackPickerStateRendersDialogWithPickerTag() {
        val tracks =
            listOf(
                audioTrack(audioIndex = 0, languageTag = "jpn"),
                audioTrack(audioIndex = 1, languageTag = "eng"),
            )
        setScreen(
            state = VideoMiningUiState(),
            audioTrackPicker =
                AudioTrackPickerState(tracks = tracks, autoAudioIndex = 0, selectedAudioIndex = null),
        )

        composeRule.onNodeWithTag(VideoMiningTestTags.AUDIO_TRACK_PICKER).assertIsDisplayed()
    }

    @Test
    fun audioTrackPickerErrorCardDismissFiresCallback() {
        var dismissed = false
        setScreen(
            state =
                VideoMiningUiState(
                    video = DocumentSlotState(document("video", "episode.mkv")),
                    audioTrackPickerError = AudioTrackPickerError.PROBE,
                ),
            onDismissAudioTrackPickerError = { dismissed = true },
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(MINING_FAILURE_TEST_TAG))
        composeRule.onNodeWithText("Audio tracks could not be read.").assertIsDisplayed()
        composeRule.onNodeWithText("Dismiss error").performClick()

        composeRule.runOnIdle { assertTrue(dismissed) }
    }

    @Test
    fun resolvingVideoShowsSafeValidatedFilename() {
        setScreen(
            state =
                VideoMiningUiState(
                    video =
                        DocumentSlotState(
                            document("video", "episode.mkv"),
                            isResolving = true,
                        ),
                ),
        )

        composeRule.onNodeWithText("Reading video: episode.mkv…").assertExists()
    }

    @Test
    fun resolvingVideoUsesGenericCopyForUntrustedFilename() {
        setScreen(
            state =
                VideoMiningUiState(
                    video =
                        DocumentSlotState(
                            document("video", "/private/provider/episode.mkv"),
                            isResolving = true,
                        ),
                ),
        )

        composeRule.onNodeWithText("Reading video…").assertExists()
        composeRule.onNodeWithText("/private/provider", substring = true).assertDoesNotExist()
    }

    @Test
    fun curationSupportsDeselectAllAlternateSentenceAndEmptyConfirmation() {
        val request = request()
        val alternate = request.candidates.first().sentences.last()
        var bulkChange: Pair<List<String>, Boolean>? = null
        var sentenceSelection: Pair<String, String>? = null
        var confirmed = false
        val state =
            VideoMiningUiState(
                runState = MiningRunState.Curating(request),
                curation = curationState(request),
            )

        setScreen(
            state = state,
            onSetSelectionForVisible = { ids, selected -> bulkChange = ids to selected },
            onSelectSentence = { candidateId, sentenceId ->
                sentenceSelection = candidateId to sentenceId
            },
            onConfirmCuration = { confirmed = true },
        )

        composeRule.onNodeWithTag(VideoMiningTestTags.SELECT_ALL).performClick()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(
                hasTestTag(
                    VideoMiningTestTags.sentence(
                        request.candidates.first().candidateId,
                        alternate.sentenceId,
                    ),
                ),
            )
        composeRule
            .onNodeWithTag(
                VideoMiningTestTags.sentence(
                    request.candidates.first().candidateId,
                    alternate.sentenceId,
                ),
            ).performClick()
        composeRule.onNodeWithTag(VideoMiningTestTags.CONFIRM_CURATION).performClick()

        composeRule.runOnIdle {
            // Scoped to the visible projection, not silently to the whole page. Compared as a set:
            // the projection is ordered by the active sort, which is not part of this contract.
            assertEquals(
                request.candidates.mapTo(mutableSetOf()) { it.candidateId },
                bulkChange?.first?.toSet(),
            )
            assertEquals(false, bulkChange?.second)
            assertEquals(
                request.candidates.first().candidateId to alternate.sentenceId,
                sentenceSelection,
            )
            assertTrue(confirmed)
        }
    }

    @Test
    fun expansionControlsRenderAndFireForFocusedCandidateWithPlayer() {
        val request = request()
        val pressed = mutableListOf<String>()
        val state =
            VideoMiningUiState(
                runState = MiningRunState.Curating(request),
                curation =
                    curationState(request).copy(
                        player = CurationPlayerUiState("/cache/episode.mkv", emptyList(), false),
                        expansionPreview =
                            ExpansionPreview(
                                sentence = "魚を食べる。",
                                startTime = 0.0,
                                endTime = 1.0,
                                duration = 1.0,
                                canExpandPrev = true,
                                canExpandNext = true,
                            ),
                    ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(
                    state = state,
                    onExpandSentencePrev = { pressed += "prev:$it" },
                    onExpandSentenceNext = { pressed += "next:$it" },
                )
            }
        }

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateExpandPrev("candidate-1")))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidateExpandPrev("candidate-1")).performClick()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateExpandNext("candidate-1")))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidateExpandNext("candidate-1")).performClick()

        composeRule.runOnIdle {
            assertEquals(listOf("prev:candidate-1", "next:candidate-1"), pressed)
        }
    }

    @Test
    fun expansionControlsAbsentWithoutPlayer() {
        val request = request()
        val state =
            VideoMiningUiState(
                runState = MiningRunState.Curating(request),
                curation = curationState(request),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(state = state)
            }
        }

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateKnown("candidate-1")))
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidateExpandPrev("candidate-1"))
            .assertDoesNotExist()
    }

    @Test
    fun expansionResetGatingAndPreviewText() {
        val request = request()
        val preview =
            ExpansionPreview(
                sentence = "前の文 魚を食べる。",
                startTime = 0.0,
                endTime = 2.0,
                duration = 2.0,
                canExpandPrev = true,
                canExpandNext = true,
            )
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(request).copy(
                            player = CurationPlayerUiState("/cache/episode.mkv", emptyList(), false),
                            lineExpansions = mapOf("candidate-1" to CurationLineExpansion(1, 0)),
                            expansionPreview = preview,
                        ),
                ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(state = state)
            }
        }

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.expansionPreview("candidate-1")))
        composeRule
            .onNodeWithTag(VideoMiningTestTags.expansionPreview("candidate-1"))
            .assertIsDisplayed()
        composeRule.onNodeWithText("前の文 魚を食べる。").assertIsDisplayed()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateExpandReset("candidate-1")))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidateExpandReset("candidate-1")).assertIsEnabled()

        composeRule.runOnIdle {
            state =
                state.copy(
                    curation =
                        requireNotNull(state.curation).copy(
                            lineExpansions = emptyMap(),
                            expansionPreview = preview.copy(sentence = "魚を食べる。"),
                        ),
                )
        }

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateExpandPrev("candidate-1")))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidateExpandReset("candidate-1")).assertDoesNotExist()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.expansionPreview("candidate-1"))
            .assertDoesNotExist()
    }

    private fun clipWindowState(
        startSeconds: Double = 1.0,
        endSeconds: Double = 3.0,
        travelStartSeconds: Double = 0.0,
        travelEndSeconds: Double = 6.0,
        overridden: Boolean = false,
    ): ClipWindowUiState =
        ClipWindowUiState(
            window = ClipWindowSeconds(startSeconds, endSeconds),
            travelStartSeconds = travelStartSeconds,
            travelEndSeconds = travelEndSeconds,
            overridden = overridden,
        )

    private fun clipReadoutText(candidateId: String): String =
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidateClipReadout(candidateId))
            .fetchSemanticsNode()
            .config[SemanticsProperties.Text]
            .first()
            .text

    @Test
    fun theClipRowShowsTheWindowTheCardWouldCutForTheFocusedCandidate() {
        val request = request()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(request).copy(
                            player = CurationPlayerUiState("/cache/episode.mkv", emptyList(), false),
                            clipWindow = clipWindowState(),
                        ),
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateClipReadout("candidate-1")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(
            context.getString(R.string.curation_clip_window, 1.0, 3.0, 2.0),
            clipReadoutText("candidate-1"),
        )
    }

    @Test
    fun draggingAClipHandleUpdatesTheReadoutAndEnablesReset() {
        val request = request()
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(request).copy(
                            player = CurationPlayerUiState("/cache/episode.mkv", emptyList(), false),
                            clipWindow = clipWindowState(),
                        ),
                ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(
                    state = state,
                    onSetClipWindow = { candidateId, window ->
                        val curation = requireNotNull(state.curation)
                        val current = requireNotNull(curation.clipWindow)
                        state =
                            state.copy(
                                curation =
                                    curation.copy(
                                        clipWindow =
                                            current.copy(
                                                window =
                                                    ClipWindowSeconds(
                                                        window.startSeconds,
                                                        window.endSeconds,
                                                    ),
                                                overridden = true,
                                            ),
                                    ),
                            )
                        assertEquals("candidate-1", candidateId)
                    },
                )
            }
        }

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateClipSlider("candidate-1")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val initialText = context.getString(R.string.curation_clip_window, 1.0, 3.0, 2.0)
        assertEquals(initialText, clipReadoutText("candidate-1"))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidateClipReset("candidate-1")).assertDoesNotExist()
        val sliderBefore =
            composeRule
                .onNodeWithTag(VideoMiningTestTags.candidateClipSlider("candidate-1"))
                .getUnclippedBoundsInRoot()

        composeRule.onNodeWithTag(VideoMiningTestTags.candidateClipSlider("candidate-1")).performTouchInput {
            down(Offset(right - 4f, centerY))
            moveBy(Offset(-60f, 0f))
            up()
        }

        composeRule.waitForIdle()
        val sliderAfter =
            composeRule
                .onNodeWithTag(VideoMiningTestTags.candidateClipSlider("candidate-1"))
                .getUnclippedBoundsInRoot()
        // Reset appearing must not take width from the slider or move the buttons beside it.
        assertEquals(sliderBefore.left.value, sliderAfter.left.value, 0.5f)
        assertEquals(sliderBefore.right.value, sliderAfter.right.value, 0.5f)
        assertNotEquals(initialText, clipReadoutText("candidate-1"))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidateClipReset("candidate-1")).assertIsEnabled()
    }

    @Test
    fun clipResetAppearsOnlyOnceTheWindowIsEdited() {
        val request = request()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(request).copy(
                            player = CurationPlayerUiState("/cache/episode.mkv", emptyList(), false),
                            clipWindow = clipWindowState(),
                        ),
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateClipSlider("candidate-1")))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidateClipReset("candidate-1")).assertDoesNotExist()
    }

    @Test
    fun theClipRowIsAbsentWhenTheLaneHasNoPlayer() {
        val request = request()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request).copy(clipWindow = clipWindowState()),
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateKnown("candidate-1")))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidateClipSlider("candidate-1")).assertDoesNotExist()
        composeRule.onNodeWithTag(VideoMiningTestTags.candidateClipReadout("candidate-1")).assertDoesNotExist()
    }

    @Test
    fun theClipPlayButtonPlaysExactlyTheTrimmedWindow() {
        val request = request()
        val fake = FakeCurationPreviewPlayer()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(request).copy(
                            player = CurationPlayerUiState("/cache/episode.mkv", emptyList(), false),
                            clipWindow = clipWindowState(),
                        ),
                ),
            playerFactory = { fake },
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateClipPlay("candidate-1")))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidateClipPlay("candidate-1")).performClick()

        composeRule.runOnIdle {
            assertEquals(1.0 to 3.0, fake.lastRange)
        }
    }

    @Test
    fun tapWithNoNetMovementCommitsNothingForAnOverLongSeed() {
        val request = request()
        var committed: CurationClipWindow? = null
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(request).copy(
                            player = CurationPlayerUiState("/cache/episode.mkv", emptyList(), false),
                            clipWindow =
                                clipWindowState(
                                    startSeconds = 0.0,
                                    endSeconds = 35.0,
                                    travelStartSeconds = 0.0,
                                    travelEndSeconds = 40.0,
                                ),
                        ),
                ),
            onSetClipWindow = { _, window -> committed = window },
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateClipSlider("candidate-1")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val seedText = context.getString(R.string.curation_clip_window, 0.0, 35.0, 35.0)
        assertEquals(seedText, clipReadoutText("candidate-1"))

        // A tap that lands exactly on a thumb's own rendered position drags through no net scaled
        // change - RangeSliderState's press handling still fires onValueChangeFinished
        // unconditionally right after. The seed is longer than CurationClipWindow's 30s ceiling
        // (an over-long subtitle line, which CurationClip.kt's own docs say is expected), so a
        // naive commit here would build an illegal CurationClipWindow and throw. Target the start
        // thumb's own semantics node so click()'s default (that node's own center) lands
        // pixel-exact, not an approximation of where it renders.
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidateClipSlider("candidate-1"))
            .onChildren()[0]
            .performTouchInput {
                down(center)
                up()
            }
        composeRule.waitForIdle()

        // Reaching this line at all is part of the assertion - the pre-fix code threw inside the
        // gesture coroutine here for this exact seed.
        assertEquals(null, committed)
        assertEquals(seedText, clipReadoutText("candidate-1"))
    }

    @Test
    fun draggingTheEndHandlePastTheMinimumBoundaryPushesTheStartHandle() {
        val request = request()
        var committed: CurationClipWindow? = null
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(request).copy(
                            player = CurationPlayerUiState("/cache/episode.mkv", emptyList(), false),
                            clipWindow =
                                clipWindowState(
                                    startSeconds = 5.3,
                                    endSeconds = 7.1,
                                    travelStartSeconds = 0.0,
                                    travelEndSeconds = 20.0,
                                ),
                        ),
                ),
            onSetClipWindow = { _, window -> committed = window },
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateClipSlider("candidate-1")))

        // Drag the end handle far past the start handle. RangeSliderState clamps the end's pixel
        // offset to the (unmoved) start's pixel offset internally, so both ends report back at
        // ~5.3s: almost no net change on the start axis, a large net change on the end axis. If
        // the end handle is correctly identified as the one that moved, coerceClipWindow anchors
        // the end and pushes the start down to hold the minimum length (5.1, 5.3). If it is
        // misidentified as the start handle - the float-equality bug the exact-inequality check
        // had - coerceClipWindow anchors the start instead and snaps the end back UP to (5.3,
        // 5.5), away from the direction the user actually dragged. Only a mid-range assertion
        // would miss this: the two branches agree everywhere except at this boundary.
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidateClipSlider("candidate-1"))
            .onChildren()[1]
            .performTouchInput {
                down(center)
                // A single enormous moveBy risks the injected coordinate landing off-screen and
                // being dropped, which would silently degrade this into another zero-movement
                // tap. Several moderate steps make a real, continuous drag that reliably
                // overshoots past the start handle on any device width.
                repeat(10) { moveBy(Offset(-100f, 0f)) }
                up()
            }
        composeRule.waitForIdle()

        val result = requireNotNull(committed)
        assertEquals(5.1, result.startSeconds, 0.05)
        assertEquals(5.3, result.endSeconds, 0.05)
    }

    @Test
    fun curationPlayerBindsBeforeSeekingAndReleasesWhenThePlayerStateDisappears() {
        val request = request()
        val fake = FakeCurationPreviewPlayer()
        val videoPath = "/cache/episode.mkv"
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(request).copy(
                            player = CurationPlayerUiState(videoPath, emptyList(), false),
                        ),
                ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(
                    state = state,
                    playerFactory = { fake },
                )
            }
        }

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(CurationPlayerTestTags.SURFACE))
        composeRule.onNodeWithTag(CurationPlayerTestTags.SURFACE).assertIsDisplayed()
        // The initial focus seek is debounced on the real clock; waitForIdle does not wait it out.
        composeRule.waitUntil(timeoutMillis = 5_000) {
            fake.events.any { it.startsWith("seekTo:") }
        }
        composeRule.runOnIdle {
            assertEquals(1, fake.boundUris.size)
            assertEquals(videoPath, fake.boundUris.single().path)
            val bindIndex = fake.events.indexOfFirst { it.startsWith("bind:") }
            val seekIndex = fake.events.indexOfFirst { it.startsWith("seekTo:") }
            assertTrue(bindIndex >= 0)
            assertTrue(seekIndex > bindIndex)
            state =
                state.copy(
                    curation = requireNotNull(state.curation).copy(player = null),
                )
        }

        composeRule.onNodeWithTag(CurationPlayerTestTags.SURFACE).assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(1, fake.releaseCount) }
    }

    @Test
    fun focusAndSentenceSelectionSeekThroughTheSamePlayer() {
        val base = request()
        val first =
            base.candidates.first().copy(
                sentences =
                    base.candidates.first().sentences.mapIndexed { index, sentence ->
                        sentence.copy(startTime = if (index == 0) 1.5 else 4.5)
                    },
            )
        val second =
            base.candidates.last().copy(
                sentences =
                    base.candidates.last().sentences.map { sentence ->
                        sentence.copy(startTime = 8.25)
                    },
            )
        val request = base.copy(candidates = listOf(first, second))
        val fake = FakeCurationPreviewPlayer()
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(request).copy(
                            player =
                                CurationPlayerUiState(
                                    "/cache/episode.mkv",
                                    emptyList(),
                                    false,
                                ),
                        ),
                ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(
                    state = state,
                    onFocusCandidate = { candidateId ->
                        state =
                            state.copy(
                                curation =
                                    requireNotNull(state.curation).copy(
                                        focusedCandidateId = candidateId,
                                    ),
                            )
                    },
                    onSelectSentence = { candidateId, sentenceId ->
                        val curation = requireNotNull(state.curation)
                        state =
                            state.copy(
                                curation =
                                    curation.copy(
                                        sentenceIds = curation.sentenceIds + (candidateId to sentenceId),
                                    ),
                            )
                    },
                    playerFactory = { fake },
                )
            }
        }
        // The seek is debounced, so idle is not enough: let the seek for the initially focused
        // candidate land before clearing, or it fires mid-assertion below and is read as this
        // click's seek.
        composeRule.waitUntil(timeoutMillis = 5_000) { fake.seekToCalls.isNotEmpty() }
        composeRule.runOnIdle { fake.seekToCalls.clear() }

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidate(second.candidateId)))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidate(second.candidateId)).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { fake.seekToCalls.isNotEmpty() }
        composeRule.runOnIdle {
            assertEquals(second.sentences.single().startTime, fake.seekToCalls.last(), 0.0)
            fake.seekToCalls.clear()
        }

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidate(first.candidateId)))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidate(first.candidateId)).performClick()
        // Let the focus seek land before clearing, or it would fire mid-assertion below.
        composeRule.waitUntil(timeoutMillis = 5_000) { fake.seekToCalls.isNotEmpty() }
        composeRule.runOnIdle { fake.seekToCalls.clear() }
        val alternate = first.sentences.last()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(
                hasTestTag(VideoMiningTestTags.sentence(first.candidateId, alternate.sentenceId)),
            )
        composeRule
            .onNodeWithTag(VideoMiningTestTags.sentence(first.candidateId, alternate.sentenceId))
            .performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { fake.seekToCalls.isNotEmpty() }

        composeRule.runOnIdle {
            assertEquals(listOf(alternate.startTime), fake.seekToCalls)
            assertEquals(1, fake.boundUris.size)
        }
    }

    @Test
    fun inlinePreviewFollowsFocusAndTogglesPlayback() {
        val request = request()
        val fake = FakeCurationPreviewPlayer()
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(request).copy(
                            player = CurationPlayerUiState("/cache/episode.mkv", emptyList(), false),
                        ),
                ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(state = state, playerFactory = { fake })
            }
        }

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(CurationPlayerTestTags.PLAY_PAUSE))
        composeRule.onNodeWithTag(CurationPlayerTestTags.PLAY_PAUSE).performClick()
        composeRule.runOnIdle { assertEquals(1, fake.togglePlayPauseCount) }
        composeRule.onNodeWithTag(CurationPlayerTestTags.COLLAPSE).assertDoesNotExist()

        composeRule.runOnIdle {
            state = state.copy(curation = requireNotNull(state.curation).copy(focusedCandidateId = null))
        }
        composeRule.onNodeWithTag(CurationPlayerTestTags.SURFACE).assertDoesNotExist()
    }

    @Test
    fun unavailableCuesShowANoticeWithoutDisablingPlayerControls() {
        val request = request()
        val fake = FakeCurationPreviewPlayer()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(request).copy(
                            player =
                                CurationPlayerUiState(
                                    videoPath = "/cache/episode.mkv",
                                    cues = listOf(SubtitleCue(0.0, 1.0, "unused")),
                                    cuesUnavailable = true,
                                ),
                        ),
                ),
            playerFactory = { fake },
            fontScale = 2f,
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.CUES_UNAVAILABLE))
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CUES_UNAVAILABLE)
            .assertIsDisplayed()
        // The end of the sentence is the part that says what is wrong: large text wraps it.
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CUES_UNAVAILABLE)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(layouts)
        assertFalse(layouts.single().multiParagraph.didExceedMaxLines)
        composeRule.onNodeWithText("unused").assertDoesNotExist()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(CurationPlayerTestTags.PLAY_PAUSE))
        composeRule
            .onNodeWithTag(CurationPlayerTestTags.PLAY_PAUSE)
            .assertIsEnabled()
            .performClick()
        composeRule.runOnIdle { assertEquals(1, fake.togglePlayPauseCount) }
    }

    @Test
    fun rowTapOpensDetailAndCheckboxAloneChangesInclusion() {
        val request = request()
        val candidate = request.candidates.first()
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request, focusedCandidateId = null),
                ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(
                    state = state,
                    onFocusCandidate = { candidateId ->
                        val curation = requireNotNull(state.curation)
                        state = state.copy(curation = curation.copy(focusedCandidateId = candidateId))
                    },
                    onSetCandidateSelected = { candidateId, selected ->
                        val curation = requireNotNull(state.curation)
                        state =
                            state.copy(
                                curation =
                                    curation.copy(
                                        selectedCandidateIds =
                                            if (selected) {
                                                curation.selectedCandidateIds + candidateId
                                            } else {
                                                curation.selectedCandidateIds - candidateId
                                            },
                                    ),
                            )
                    },
                )
            }
        }
        val sentenceTag =
            VideoMiningTestTags.sentence(candidate.candidateId, candidate.defaultSentenceId)

        // Every row and counter is scrolled to before it is read: on a short viewport the list
        // holds only part of the page, and an item scrolled away is disposed, not merely hidden.
        fun scrollTo(matcher: SemanticsMatcher) =
            composeRule.onNodeWithTag(VideoMiningTestTags.CONTENT).performScrollToNode(matcher)

        // Inspecting must not exclude: the row opens the detail and leaves the count alone.
        composeRule.onNodeWithTag(sentenceTag).assertDoesNotExist()
        scrollTo(hasTestTag(VideoMiningTestTags.candidate(candidate.candidateId)))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidate(candidate.candidateId)).performClick()
        scrollTo(hasTestTag(sentenceTag))
        composeRule.onNodeWithTag(sentenceTag).assertExists()

        composeRule.onNodeWithText("2 of 2 selected").assertExists()

        // The checkbox excludes, and the detail stays open.
        scrollTo(hasTestTag(VideoMiningTestTags.candidateToggle(candidate.candidateId)))
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidateToggle(candidate.candidateId))
            .performClick()
        composeRule.onNodeWithText("1 of 2 selected").assertExists()
        scrollTo(hasTestTag(sentenceTag))
        composeRule.onNodeWithTag(sentenceTag).assertExists()

        // Tapping the open header collapses its detail without changing inclusion.
        scrollTo(hasTestTag(VideoMiningTestTags.candidate(candidate.candidateId)))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidate(candidate.candidateId)).performClick()
        composeRule.onNodeWithTag(sentenceTag).assertDoesNotExist()
        composeRule.onNodeWithText("1 of 2 selected").assertExists()
    }

    @Test
    fun aCandidateWithOneSentenceShowsNoRadioButton() {
        val request = request()
        // candidate-2 has a single sentence, unlike candidate-1's two.
        val singleSentenceCandidate = request.candidates.single { it.sentences.size == 1 }
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(request, focusedCandidateId = singleSentenceCandidate.candidateId),
                ),
        )
        val sentenceTag =
            VideoMiningTestTags.sentence(
                singleSentenceCandidate.candidateId,
                singleSentenceCandidate.defaultSentenceId,
            )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(sentenceTag))
        composeRule
            .onNodeWithTag(sentenceTag)
            .assert(hasText(singleSentenceCandidate.sentences.single().sentence, substring = true))
            .assert(hasNoClickAction())
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))
    }

    @Test
    fun zeroSelectionCancelsImmediatelyButSelectedCurationRequiresConfirmation() {
        val request = request()
        var cancelCount = 0
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(
                            request = request,
                            selectedCandidateIds = emptySet(),
                            focusedCandidateId = null,
                        ),
                ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(
                    state = state,
                    onCancel = { cancelCount += 1 },
                )
            }
        }

        composeRule.onNodeWithTag(VideoMiningTestTags.CANCEL).performClick()
        composeRule.runOnIdle { assertEquals(1, cancelCount) }

        composeRule.runOnIdle { state = state.copy(curation = curationState(request)) }
        composeRule.onNodeWithTag(VideoMiningTestTags.CANCEL).performClick()
        composeRule.onNodeWithText("Cancel mining?").assertIsDisplayed()
        composeRule.onNodeWithText("Keep mining").performClick()
        composeRule.runOnIdle { assertEquals(1, cancelCount) }

        composeRule.onNodeWithTag(VideoMiningTestTags.CANCEL).performClick()
        composeRule.onNodeWithText("Cancel run").performClick()
        composeRule.runOnIdle { assertEquals(2, cancelCount) }
    }

    @Test
    fun priorPageSelectionRequiresCancellationConfirmationWhenCurrentPageIsEmpty() {
        val request = request().copy(page = CurationPage(1, 2, 2, 4))
        var cancelled = false
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(
                            request = request,
                            selectedCandidateIds = emptySet(),
                            focusedCandidateId = null,
                            previousPageSelectedCount = 1,
                        ),
                ),
            onCancel = { cancelled = true },
        )

        composeRule.onNodeWithTag(VideoMiningTestTags.CANCEL).performClick()

        composeRule.onNodeWithText("Cancel mining?").assertIsDisplayed()
        composeRule.runOnIdle { assertFalse(cancelled) }
    }

    @Test
    fun pendingCancellationFreezesCurationChoicesAndConfirmation() {
        val request = request()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request),
                    cancelPending = true,
                ),
        )

        composeRule.onNodeWithTag(VideoMiningTestTags.SELECT_ALL).assertIsNotEnabled()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidate(request.candidates.first().candidateId))
            .assertIsNotEnabled()
        composeRule.onNodeWithTag(VideoMiningTestTags.CONFIRM_CURATION).assertIsNotEnabled()
        composeRule.onNodeWithText("Cancelling…").assertIsDisplayed()
    }

    @Test
    fun pendingPageSubmissionKeepsCancelEnabled() {
        val request = request()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request, pageSubmissionPending = true),
                    curationPending = true,
                    curation = curationState(request),
                ),
        )

        composeRule.onNodeWithTag(VideoMiningTestTags.CANCEL).assertIsEnabled()
    }

    @Test
    fun longSentenceListIsVirtualizedAndTailSelectionKeepsCompositeIdentity() {
        val candidateId = "candidate-long"
        val sentences =
            (0 until 120).map { index ->
                sentence("sentence-$index", "Sentence number $index")
            }
        val candidate = candidate(candidateId, "長い", sentences)
        val request =
            CurationRequest(
                runId = "run",
                requestId = "request",
                candidates = listOf(candidate),
            )
        var selection: Pair<String, String>? = null
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request, focusedCandidateId = candidateId),
                ),
            onSelectSentence = { selectedCandidateId, sentenceId ->
                selection = selectedCandidateId to sentenceId
            },
        )
        val tailTag = VideoMiningTestTags.sentence(candidateId, sentences.last().sentenceId)
        val toggleTag = VideoMiningTestTags.alternativesToggle(candidateId)

        composeRule.onNodeWithTag(tailTag).assertDoesNotExist()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(toggleTag))
        composeRule.onNodeWithTag(toggleTag).performClick()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(tailTag))
        composeRule.onNodeWithTag(tailTag).performClick()
        composeRule.onNodeWithTag(VideoMiningTestTags.CONFIRM_CURATION).assertIsDisplayed()

        composeRule.runOnIdle {
            assertEquals(candidateId to sentences.last().sentenceId, selection)
        }
    }

    @Test
    fun exactlyThreeAlternativesRenderInlineWithoutDisclosure() {
        val candidateId = "candidate-inline"
        val sentences = (0 until 4).map { sentence("sentence-$it", "Sentence number $it") }
        val request =
            CurationRequest(
                runId = "run",
                requestId = "request",
                candidates = listOf(candidate(candidateId, "食べる", sentences)),
            )
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request, focusedCandidateId = candidateId),
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.alternativesToggle(candidateId))
            .assertDoesNotExist()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.chosenSentence(candidateId))
            .assertDoesNotExist()
        sentences.forEach { sentence ->
            val tag = VideoMiningTestTags.sentence(candidateId, sentence.sentenceId)
            composeRule
                .onNodeWithTag(VideoMiningTestTags.CONTENT)
                .performScrollToNode(hasTestTag(tag))
            composeRule.onNodeWithTag(tag).assertExists()
        }
    }

    @Test
    fun fourAlternativesFoldBehindACollapsedDisclosureWithTheChosenSentencePinnedFirst() {
        val candidateId = "candidate-folded"
        val sentences = (0 until 5).map { sentence("sentence-$it", "Sentence number $it") }
        val request =
            CurationRequest(
                runId = "run",
                requestId = "request",
                candidates = listOf(candidate(candidateId, "食べる", sentences)),
            )
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(
                            request,
                            sentenceIds = mapOf(candidateId to "sentence-2"),
                            focusedCandidateId = candidateId,
                        ),
                ),
        )
        val toggleTag = VideoMiningTestTags.alternativesToggle(candidateId)

        // The mined sentence is never hidden: it is pinned right below the actions.
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.chosenSentence(candidateId)))
        composeRule
            .onNodeWithTag(VideoMiningTestTags.chosenSentence(candidateId))
            .assert(hasText("Sentence number 2", substring = true))
        // Collapsed by default: no alternative rows, only the disclosure.
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(toggleTag))
        composeRule.onNodeWithText("Show 4 alternatives").assertExists()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.sentence(candidateId, "sentence-0"))
            .assertDoesNotExist()

        composeRule.onNodeWithTag(toggleTag).performClick()

        // Open: alternatives in source order, chosen excluded.
        composeRule.onNodeWithText("Hide alternatives").assertExists()
        listOf("sentence-0", "sentence-1", "sentence-3", "sentence-4").forEach { id ->
            val tag = VideoMiningTestTags.sentence(candidateId, id)
            composeRule
                .onNodeWithTag(VideoMiningTestTags.CONTENT)
                .performScrollToNode(hasTestTag(tag))
            composeRule.onNodeWithTag(tag).assertExists()
        }
        composeRule
            .onNodeWithTag(VideoMiningTestTags.sentence(candidateId, "sentence-2"))
            .assertDoesNotExist()
    }

    @Test
    fun tappingAnAlternativePromotesItToThePinnedChosenSlot() {
        val candidateId = "candidate-promote"
        val sentences = (0 until 5).map { sentence("sentence-$it", "Sentence number $it") }
        val request =
            CurationRequest(
                runId = "run",
                requestId = "request",
                candidates = listOf(candidate(candidateId, "食べる", sentences)),
            )
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request, focusedCandidateId = candidateId),
                ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(
                    state = state,
                    onSelectSentence = { id, sentenceId ->
                        val curation = requireNotNull(state.curation)
                        state =
                            state.copy(
                                curation =
                                    curation.copy(
                                        sentenceIds = curation.sentenceIds + (id to sentenceId),
                                    ),
                            )
                    },
                )
            }
        }
        val toggleTag = VideoMiningTestTags.alternativesToggle(candidateId)
        val promotedTag = VideoMiningTestTags.sentence(candidateId, "sentence-3")

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(toggleTag))
        composeRule.onNodeWithTag(toggleTag).performClick()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(promotedTag))
        composeRule.onNodeWithTag(promotedTag).performClick()

        // The tapped sentence owns the pinned slot; the disclosure stays open (neither requestId
        // nor focusedCandidateId changed); the previous chosen re-enters the alternatives.
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.chosenSentence(candidateId)))
        composeRule
            .onNodeWithTag(VideoMiningTestTags.chosenSentence(candidateId))
            .assert(hasText("Sentence number 3", substring = true))
        composeRule.onNodeWithTag(promotedTag).assertDoesNotExist()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(
                hasTestTag(VideoMiningTestTags.sentence(candidateId, "sentence-0")),
            )
        composeRule
            .onNodeWithTag(VideoMiningTestTags.sentence(candidateId, "sentence-0"))
            .assertExists()
    }

    @Test
    fun filterMenuNarrowsTheCandidateProjection() {
        val candidates =
            listOf(
                candidate("candidate-kept", "食べる", listOf(sentence("s-0", "Sentence 0"))),
                candidate("candidate-dropped", "斡旋", listOf(sentence("s-1", "Sentence 1"))),
            )
        val request = CurationRequest("run", "request-filter", candidates)
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(
                            request,
                            selectedCandidateIds = setOf("candidate-kept"),
                        ),
                ),
        )

        openCurationTools()
        composeRule.onNodeWithTag(CURATION_FILTER_TEST_TAG).performClick()
        composeRule.onNodeWithText("Excluded").performClick()

        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidate("candidate-dropped"))
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidate("candidate-kept"))
            .assertDoesNotExist()
    }

    @Test
    fun sortMenuReordersTheCandidateProjection() {
        // Frequency rank and occurrence count run in opposite directions, so the tail of one
        // ordering is the head of the other and a composed/not-composed check is enough.
        val candidates =
            (0 until 100).map { index ->
                candidate(
                    id = "candidate-$index",
                    form = "語彙$index",
                    sentences = listOf(sentence("sentence-$index", "Sentence $index")),
                ).copy(
                    frequencyRank = index.toLong(),
                    occurrenceCount = index.toLong(),
                )
            }
        val request = CurationRequest("run", "request-sort", candidates)
        lateinit var listState: LazyListState
        composeRule.setContent {
            AnkiMinerTheme {
                listState = rememberLazyListState()
                ScreenUnderTest(
                    state =
                        VideoMiningUiState(
                            runState = MiningRunState.Curating(request),
                            curation = curationState(request),
                        ),
                    listState = listState,
                )
            }
        }
        val tailTag = VideoMiningTestTags.candidate("candidate-99")

        composeRule.onNodeWithTag(tailTag).assertDoesNotExist()
        openCurationTools()
        composeRule.onNodeWithTag(CURATION_SORT_TEST_TAG).performClick()
        composeRule.onNodeWithText("Occurrences").performClick()

        composeRule.runOnIdle {
            assertEquals(
                "candidate:candidate-99",
                listState.layoutInfo.visibleItemsInfo.first().key,
            )
        }
    }

    @Test
    fun searchFiltersCandidateHeadersWithoutComposingOffscreenCandidates() {
        val candidates =
            (0 until 100).map { index ->
                candidate(
                    id = "candidate-$index",
                    form = if (index == 99) "懐かしい" else "語彙$index",
                    sentences = listOf(sentence("sentence-$index", "Sentence $index")),
                ).copy(frequencyRank = index.toLong())
            }
        val request = CurationRequest("run", "request-search", candidates)
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request),
                ),
        )
        val tailTag = VideoMiningTestTags.candidate(candidates.last().candidateId)

        composeRule.onNodeWithTag(tailTag).assertDoesNotExist()
        openCurationTools()
        composeRule.onNodeWithTag(CURATION_SEARCH_TEST_TAG).performTextInput("懐かしい")

        composeRule.onNodeWithTag(tailTag).assertIsDisplayed()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidate(candidates.first().candidateId))
            .assertDoesNotExist()
    }

    @Test
    fun oversizedCurationSearchIsBoundedBeforeEnteringSaveableState() {
        val request = request()
        val oversized = "x".repeat(MAX_SAVEABLE_QUERY_LENGTH + 100)
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request),
                ),
        )

        openCurationTools()
        composeRule
            .onNodeWithTag(CURATION_SEARCH_TEST_TAG)
            .performTextReplacement(oversized)

        val savedQuery =
            composeRule
                .onNodeWithTag(CURATION_SEARCH_TEST_TAG)
                .fetchSemanticsNode()
                .config[SemanticsProperties.EditableText]
                .text
        assertEquals(MAX_SAVEABLE_QUERY_LENGTH, savedQuery.length)
    }

    @Test
    fun headerCheckboxCountsAndSelectsOnlyEligibleCandidates() {
        val known =
            candidate("candidate-known", "match-known", listOf(sentence("s-known", "Known")))
        val visible =
            candidate(
                "candidate-visible",
                "match-visible",
                listOf(sentence("s-visible", "Visible")),
            )
        val hidden =
            candidate("candidate-hidden", "other", listOf(sentence("s-hidden", "Hidden")))
        val request = CurationRequest("run", "request-bulk-count", listOf(known, visible, hidden))
        var bulkChange: Pair<List<String>, Boolean>? = null
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(
                            request = request,
                            knownCandidateIds = setOf(known.candidateId),
                            selectedCandidateIds = emptySet(),
                            focusedCandidateId = null,
                        ),
                ),
            onSetSelectionForVisible = { ids, selected -> bulkChange = ids to selected },
        )

        openCurationTools()
        composeRule.onNodeWithTag(CURATION_SEARCH_TEST_TAG).performTextInput("match")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        composeRule
            .onNodeWithTag(VideoMiningTestTags.SELECT_ALL)
            .assertContentDescriptionEquals(context.getString(R.string.select_visible, 1))
            .performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(visible.candidateId) to true, bulkChange)
        }
    }

    @Test
    fun toolsStartFoldedOnASmallPageAndOpenOnDemand() {
        val request = request()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request),
                ),
        )

        composeRule.onNodeWithTag(CURATION_SEARCH_TEST_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(VideoMiningTestTags.SELECT_ALL).assertIsDisplayed()
        composeRule.onNodeWithTag(CURATION_TOOLS_TOGGLE_TEST_TAG).performClick()
        composeRule.onNodeWithTag(CURATION_SEARCH_TEST_TAG).assertExists()
        composeRule.onNodeWithTag(CURATION_FILTER_TEST_TAG).assertExists()
        composeRule.onNodeWithTag(CURATION_SORT_TEST_TAG).assertExists()
        composeRule.onNodeWithTag(VideoMiningTestTags.SELECT_ALL).assertIsDisplayed()
        composeRule.onNodeWithTag(CURATION_TOOLS_TOGGLE_TEST_TAG).performClick()
        composeRule.onNodeWithTag(CURATION_SEARCH_TEST_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(VideoMiningTestTags.SELECT_ALL).assertIsDisplayed()
    }

    @Test
    fun collapsingToolsKeepsTheActiveSearchQueryApplied() {
        val candidates =
            listOf(
                candidate("candidate-match", "懐かしい", listOf(sentence("s-0", "Sentence 0"))),
                candidate("candidate-other", "食べる", listOf(sentence("s-1", "Sentence 1"))),
            )
        val request = CurationRequest("run", "request-collapse", candidates)
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request),
                ),
        )

        openCurationTools()
        composeRule.onNodeWithTag(CURATION_SEARCH_TEST_TAG).performTextInput("懐かしい")
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidate("candidate-other"))
            .assertDoesNotExist()

        composeRule.onNodeWithTag(CURATION_TOOLS_TOGGLE_TEST_TAG).performClick()

        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidate("candidate-match"))
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidate("candidate-other"))
            .assertDoesNotExist()
    }

    @Test
    fun curationFooterActionsSitSideBySideOnNarrowScreens() {
        val request = request()
        composeRule.setContent {
            AnkiMinerTheme {
                Box(Modifier.width(320.dp)) {
                    ScreenUnderTest(
                        state =
                            VideoMiningUiState(
                                runState = MiningRunState.Curating(request),
                                curation = curationState(request),
                            ),
                    )
                }
            }
        }

        val confirm =
            composeRule
                .onNodeWithTag(VideoMiningTestTags.CONFIRM_CURATION)
                .fetchSemanticsNode()
                .boundsInRoot
        val cancel =
            composeRule
                .onNodeWithTag(VideoMiningTestTags.CANCEL)
                .fetchSemanticsNode()
                .boundsInRoot
        assertEquals(confirm.top, cancel.top, 1f)
        assertTrue("cancel should sit left of confirm", cancel.right <= confirm.left)
    }

    @Test
    fun aMiddlePageShowsTheRunTotalAndFinishBesideNext() {
        val request = request().copy(page = CurationPage(1, 3, 2, 6))
        var finished = false
        composeRule.setContent {
            // Large text is compact at any width: Finish goes under the count, never beside it.
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
            ) {
                AnkiMinerTheme {
                    ScreenUnderTest(
                        state =
                            VideoMiningUiState(
                                runState = MiningRunState.Curating(request),
                                curation = curationState(request, previousPageSelectedCount = 3),
                            ),
                        onFinishCuration = { finished = true },
                    )
                }
            }
        }
        val count = composeRule.onNodeWithText("5 selected · page 2 of 3").getUnclippedBoundsInRoot()
        val finish =
            composeRule.onNodeWithTag(VideoMiningTestTags.FINISH_CURATION).getUnclippedBoundsInRoot()
        assertTrue("Finish must not take width from the count", finish.top >= count.bottom)
        composeRule.onNodeWithText("Next (2)").assertExists()
        // Finish counts the whole run (3 earlier + 2 here); Next counts this page.
        composeRule
            .onNodeWithTag(VideoMiningTestTags.FINISH_CURATION)
            .assertTextEquals("Finish (5)")
            .performClick()
        composeRule.runOnIdle { assertTrue(finished) }
    }

    @Test
    fun everyOutcomeKeepsTheInputsWithMineOrCancelInTheBar() {
        var cancelled = false
        var mined = 0
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    video = DocumentSlotState(document("video", "episode.mkv")),
                    subtitle = DocumentSlotState(document("subtitle", "episode.srt")),
                    runState = MiningRunState.Starting(runId = null, progress = null),
                ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(state = state, onCancel = { cancelled = true }, onStart = { mined += 1 })
            }
        }

        composeRule.onNodeWithTag(VideoMiningTestTags.PROGRESS).assertExists()
        composeRule.onNodeWithTag(VideoMiningTestTags.CANCEL).assertDoesNotExist()
        composeRule.onNodeWithTag(VideoMiningTestTags.START).assertDoesNotExist()
        composeRule.runOnIdle {
            state = state.copy(runState = MiningRunState.Running("run", MiningProgress(0, 0, "Working")))
        }
        composeRule.onNodeWithTag(VideoMiningTestTags.CANCEL).performClick()
        composeRule.runOnIdle { assertTrue(cancelled) }

        listOf(
            MiningRunState.Success("run", result()),
            MiningRunState.Cancelled("run", result()),
            MiningRunState.Failed(
                runId = "run",
                failure = MiningFailure("Scripted failure", retryable = true),
                result = result(),
            ),
        ).forEach { outcome ->
            composeRule.runOnIdle { state = state.copy(runState = outcome) }
            composeRule
                .onNodeWithTag(VideoMiningTestTags.CONTENT)
                .performScrollToNode(hasTestTag(VideoMiningTestTags.RESULT))
            composeRule.onNodeWithTag(VideoMiningTestTags.START).assertIsEnabled()
        }
        composeRule.onNodeWithTag(VideoMiningTestTags.START).performClick()
        composeRule.runOnIdle { assertEquals(1, mined) }
        composeRule.onNodeWithText("Start over").assertDoesNotExist()
        composeRule.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun aFinishedRunBringsItsResultLineIntoView() {
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    video = DocumentSlotState(document("video", "episode.mkv")),
                    subtitle = DocumentSlotState(document("subtitle", "episode.srt")),
                    runState = MiningRunState.Running("run", MiningProgress(3, 10, "Parsing subtitles")),
                ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                // A short window: the inputs alone fill it, so the result line starts below the fold.
                Box(Modifier.requiredHeight(360.dp)) {
                    ScreenUnderTest(state = state)
                }
            }
        }

        composeRule.runOnIdle {
            state = state.copy(runState = MiningRunState.Success("run", result()), resultDeckName = "Anki Miner")
        }

        composeRule.onNodeWithText("2 notes added to Anki Miner").assertIsDisplayed()
        composeRule.onNodeWithTag(VideoMiningTestTags.UNDO).assertIsDisplayed()
    }

    @Test
    fun aFailedRunShowsItsCauseAboveTheInputs() {
        setScreen(
            state =
                VideoMiningUiState(
                    video = DocumentSlotState(document("video", "episode.mkv")),
                    subtitle = DocumentSlotState(document("subtitle", "episode.srt")),
                    runState =
                        MiningRunState.Failed(
                            runId = "run",
                            failure = MiningFailure("Protocol detail 37", retryable = true),
                            result = null,
                        ),
                ),
        )

        composeRule.onNodeWithText("Protocol detail 37").assertIsDisplayed()
        val cause = composeRule.onNodeWithText("Protocol detail 37").fetchSemanticsNode().boundsInRoot
        val picker = composeRule.onNodeWithTag(VideoMiningTestTags.PICK_VIDEO).fetchSemanticsNode().boundsInRoot
        assertTrue("the cause must sit above the inputs", cause.bottom <= picker.top)
        composeRule.onNodeWithText("Retry").assertDoesNotExist()
        composeRule.onNodeWithText("Start over").assertDoesNotExist()
    }

    @Test
    fun inputsStayOnScreenButLockedWhileARunIsActive() {
        setScreen(
            state =
                VideoMiningUiState(
                    video = DocumentSlotState(document("video", "episode.mkv")),
                    subtitle = DocumentSlotState(document("subtitle", "episode.srt")),
                    runState = MiningRunState.Running("run", MiningProgress(3, 10, "Parsing subtitles")),
                ),
        )

        composeRule.onNodeWithTag(VideoMiningTestTags.PICK_VIDEO).assertIsNotEnabled()
        composeRule.onNodeWithTag(VideoMiningTestTags.CLEAR_SUBTITLE).assertIsNotEnabled()
        composeRule.onNodeWithText("3 of 10").assertExists()
        composeRule.onNodeWithTag(VideoMiningTestTags.CANCEL).assertIsEnabled()
    }

    @Test
    fun curationCommandFailureStaysVisibleInFixedFooterWhileListIsDeep() {
        val candidates =
            (0 until 100).map { index ->
                candidate(
                    id = "candidate-$index",
                    form = "語彙$index",
                    sentences = listOf(sentence("sentence-$index", "Sentence $index")),
                )
            }
        val request = CurationRequest("run", "request-deep", candidates)
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request),
                    commandError = MiningCommandError.CURATION,
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(
                hasTestTag(VideoMiningTestTags.candidate(candidates.last().candidateId)),
            )

        composeRule.onAllNodesWithTag(MINING_FAILURE_TEST_TAG).assertCountEquals(1)
        composeRule
            .onNodeWithText("Selections could not be submitted.")
            .assertIsDisplayed()
    }

    @Test
    fun resultNeverShowsEnginePaths() {
        val rawVideoPath = "/proc/self/fd/41"
        val rawSubtitlePath = "/data/user/0/com.ankiminer.android/cache/run/subtitle.srt"
        val result =
            result().copy(
                videoFile = rawVideoPath,
                subtitleFile = rawSubtitlePath,
            )
        val state =
            VideoMiningUiState(
                video = DocumentSlotState(document("video", "Retained video.mkv")),
                subtitle = DocumentSlotState(document("subtitle", "Retained subtitles.srt")),
                runState = MiningRunState.Success("run", result),
            )

        setScreen(state = state)
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasText("Details"))
        composeRule.onNodeWithText("Details").performClick()

        composeRule.onNodeWithText(rawVideoPath, substring = true).assertDoesNotExist()
        composeRule.onNodeWithText(rawSubtitlePath, substring = true).assertDoesNotExist()
    }

    @Test
    fun blankTerminalProgressDescriptionIsOmittedWhileProgressRemainsVisible() {
        setScreen(
            state =
                VideoMiningUiState(
                    runState =
                        MiningRunState.Running(
                            "run",
                            MiningProgress(current = 100, total = 100, description = ""),
                        ),
                ),
        )

        composeRule.onNodeWithTag(VideoMiningTestTags.PROGRESS).assertExists()
        composeRule.onNodeWithText("100 of 100").assertExists()
    }

    @Test
    fun progressHasOneConciseLiveRegionAndOneContinuousCount() {
        setScreen(
            state =
                VideoMiningUiState(
                    runState =
                        MiningRunState.Running(
                            "run",
                            MiningProgress(
                                current = 47,
                                total = 100,
                                description = "Analyzing subtitles",
                            ),
                        ),
                ),
        )

        composeRule
            .onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion),
            ).assertCountEquals(1)
        composeRule.onNodeWithText("47 of 100").assertExists()
        composeRule.onNodeWithText("Mining in progress").assertDoesNotExist()
        composeRule
            .onAllNodes(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.PaneTitle,
                    "Mining in progress",
                ),
                useUnmergedTree = true,
            ).assertCountEquals(1)
    }

    @Test
    fun curationExposesPaneTitleAndOneSelectionAnnouncement() {
        val request = request()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request),
                ),
        )

        composeRule
            .onAllNodes(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.PaneTitle,
                    "Word Curation",
                ),
                useUnmergedTree = true,
            ).assertCountEquals(1)
        composeRule.onNodeWithText("Word Curation").assertDoesNotExist()
        composeRule
            .onAllNodes(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.LiveRegion,
                    LiveRegionMode.Polite,
                ),
                useUnmergedTree = true,
            ).assertCountEquals(1)
    }

    @Test
    fun pageAndFailureTransitionsResetDeepScrollToTheTopOfTheList() {
        val candidates =
            (0 until 100).map { index ->
                candidate(
                    id = "candidate-$index",
                    form = "語彙$index",
                    sentences = listOf(sentence("sentence-$index", "Sentence $index")),
                )
            }
        val firstRequest =
            CurationRequest(
                runId = "run",
                requestId = "request-scroll",
                candidates = candidates,
                page = CurationPage(0, 2, 0, 200),
            )
        lateinit var listState: LazyListState
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    runState = MiningRunState.Curating(firstRequest),
                    curation = curationState(firstRequest),
                ),
            )
        composeRule.setContent {
            AnkiMinerTheme {
                listState = rememberLazyListState()
                ScreenUnderTest(state = state, listState = listState)
            }
        }

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(
                hasTestTag(VideoMiningTestTags.candidate(candidates.last().candidateId)),
            )
        val secondRequest =
            firstRequest.copy(page = CurationPage(1, 2, 100, 200))
        composeRule.runOnIdle {
            state =
                state.copy(
                    runState = MiningRunState.Curating(secondRequest),
                    curation = curationState(secondRequest),
                )
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(0, listState.firstVisibleItemIndex) }
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidate(candidates.first().candidateId))
            .assertIsDisplayed()

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(
                hasTestTag(VideoMiningTestTags.candidate(candidates.last().candidateId)),
            )
        composeRule.runOnIdle {
            state =
                state.copy(
                    runState =
                        MiningRunState.Failed(
                            runId = "run",
                            failure = MiningFailure("details", retryable = false),
                            result = null,
                        ),
                    curation = null,
                )
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle { assertEquals(0, listState.firstVisibleItemIndex) }
        composeRule
            .onNodeWithText("details")
            .assertIsDisplayed()
    }

    @Test
    fun aResultLeadsWithTheNotesItAddedAndKeepsIdsOutOfSight() {
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Success("run", result()),
                    resultDeckName = "Anki Miner",
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.RESULT))
        composeRule.onNodeWithText("2 notes added to Anki Miner").assertExists()
        composeRule.onNodeWithText("Created").assertDoesNotExist()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasText("Details"))
        composeRule.onNodeWithText("Details").performClick()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasText("Comprehension: 75.0%"))
        composeRule.onNodeWithText("Anki note IDs", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Mined forms", substring = true).assertDoesNotExist()
    }

    @Test
    fun hugeProcessingResultIsCappedBySharedSummary() {
        val result = hugeResult()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Success("run", result),
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.RESULT))
        composeRule
            .onNodeWithText("• error-1")
            .assertExists()
        composeRule.onNodeWithText("• error-3").assertExists()
        composeRule.onNodeWithText("• error-4").assertDoesNotExist()
        composeRule
            .onNodeWithText("Mined forms:", substring = true)
            .assertDoesNotExist()
        composeRule.onNodeWithText("Anki note IDs:", substring = true).assertDoesNotExist()

        composeRule.onNodeWithText("Details").performClick()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasText("• error-50"))
        composeRule.onNodeWithText("• error-50").assertExists()
        composeRule.onNodeWithText("• error-51").assertDoesNotExist()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasText("+75 more"))
        composeRule.onNodeWithText("+75 more").assertExists()
    }

    @Test
    fun aCancelledRunSaysHowManyNotesItAdded() {
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Cancelled("run", result()),
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasText("2 notes added"))
        composeRule.onNodeWithText("2 notes added").assertExists()
    }

    @Test
    fun aUserCancelWithNothingAddedSaysSo() {
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Cancelled("run", null),
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasText("Run cancelled. Nothing was added."))
        composeRule.onNodeWithText("Run cancelled. Nothing was added.").assertExists()
    }

    @Test
    fun definitionPaneShowsForTheExpandedCandidate() {
        val request = request()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request, definition = CurationDefinition.Missing),
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.DEFINITION))
        composeRule.onNodeWithTag(VideoMiningTestTags.DEFINITION).assertExists()
    }

    @Test
    fun definitionPaneNamesTheWordItActuallyMatched() {
        val request = request()
        val firstMinedForm = request.candidates.first().minedForm
        val expected =
            InstrumentationRegistry.getInstrumentation().targetContext.getString(
                R.string.definition_fallback,
                firstMinedForm,
                "遣る",
            )
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(
                            request,
                            definition =
                                CurationDefinition.Loaded(
                                    "遣る",
                                    listOf(DefinitionEntry("Jitendex", "<div/>")),
                                ),
                        ),
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.DEFINITION))
        composeRule.onNodeWithText(expected).assertExists()
    }

    @Test
    fun definitionPaneIsAbsentWithoutADefinition() {
        val request = request()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request, definition = null),
                ),
        )

        composeRule.onNodeWithTag(VideoMiningTestTags.DEFINITION).assertDoesNotExist()
    }

    @Test
    fun markingKnownDisablesTheCandidateCheckbox() {
        val request = request()
        val firstCandidateId = request.candidates.first().candidateId
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(
                            request,
                            knownCandidateIds = setOf(firstCandidateId),
                        ),
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateToggle(firstCandidateId)))
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidateToggle(firstCandidateId))
            .assertIsNotEnabled()
    }

    @Test
    fun knownActionReportsTheMark() {
        val request = request()
        val firstCandidateId = request.candidates.first().candidateId
        var marked: Pair<String, Boolean>? = null
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request),
                ),
            onMarkCandidateKnown = { id, known -> marked = id to known },
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.candidateKnown(firstCandidateId)))
        composeRule.onNodeWithTag(VideoMiningTestTags.candidateKnown(firstCandidateId)).performClick()

        composeRule.runOnIdle { assertEquals(firstCandidateId to true, marked) }
    }

    @Test
    fun copySentenceCopiesTheSelectedAlternative() {
        val request = request()
        val first = request.candidates.first()
        val alternate = first.sentences.last()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation =
                        curationState(
                            request,
                            sentenceIds =
                                request.candidates.associate { candidate ->
                                    candidate.candidateId to
                                        if (candidate.candidateId == first.candidateId) {
                                            alternate.sentenceId
                                        } else {
                                            candidate.defaultSentenceId
                                        }
                                },
                        ),
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(
                hasTestTag(VideoMiningTestTags.candidateCopyMenu(first.candidateId)),
            )
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidateCopyMenu(first.candidateId))
            .performClick()
        composeRule
            .onNodeWithTag(VideoMiningTestTags.candidateCopySentence(first.candidateId))
            .performClick()
        composeRule.waitForIdle()

        assertEquals(alternate.sentence, clipboardText())
    }

    @Test
    fun success_result_undo_button_confirms_through_the_fake_manager() {
        val runId = "run"
        val runResult = result()
        val fakeUndo = FakeMiningRunUndoManager()
        var state by
            mutableStateOf(
                VideoMiningUiState(
                    runState = MiningRunState.Success(runId, runResult),
                    undoAvailable = true,
                ),
            )

        composeRule.setContent {
            AnkiMinerTheme {
                ScreenUnderTest(
                    state = state,
                    onRequestUndo = {
                        state = state.copy(undoConfirmationNoteCount = runResult.cardIds.size)
                    },
                    onConfirmUndo = {
                        state = state.copy(undoConfirmationNoteCount = null)
                        runBlocking {
                            fakeUndo.undoRun(runId, runResult.cardIds, runResult.minedForms, runResult.minedFormsLanguage)
                        }
                    },
                    onDismissUndoConfirmation = {
                        state = state.copy(undoConfirmationNoteCount = null)
                    },
                )
            }
        }

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.UNDO))
        composeRule.onNodeWithTag(VideoMiningTestTags.UNDO).assertIsEnabled()
        composeRule.onNodeWithText("Undo (${runResult.cardIds.size} notes)").assertIsDisplayed()
        composeRule.onNodeWithTag(VideoMiningTestTags.UNDO).performClick()

        composeRule.onNodeWithTag(VideoMiningTestTags.UNDO_CONFIRM).assertIsDisplayed()
        composeRule.onNodeWithTag(VideoMiningTestTags.UNDO_CONFIRM).performClick()

        composeRule.runOnIdle {
            assertEquals(1, fakeUndo.calls.size)
            val call = fakeUndo.calls.single()
            assertEquals(runId, call.runId)
            assertEquals(runResult.cardIds, call.noteIds)
            assertEquals(runResult.minedForms, call.minedForms)
        }
    }

    @Test
    fun a_one_note_run_offers_undo_for_one_note() {
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Success("run", result().copy(cardIds = listOf(10))),
                    undoAvailable = true,
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.UNDO))
        composeRule.onNodeWithText("Undo (1 note)").assertIsDisplayed()
    }

    @Test
    fun already_undone_run_shows_undone_text_and_hides_the_button() {
        val runId = "run"
        val runResult = result()
        val receipt =
            UndoneRunReceipt(
                runId = runId,
                deletedNotes = runResult.cardIds.size,
                knownWordsReverted = true,
            )
        val fakeUndo = FakeMiningRunUndoManager(initialUndoneRuns = mapOf(runId to receipt))

        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Success(runId, runResult),
                    undoneNoteCount = fakeUndo.undoneRuns.value.getValue(runId).deletedNotes,
                ),
        )

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.RESULT))
        composeRule
            .onNodeWithText("Undone (${runResult.cardIds.size} notes deleted)")
            .assertIsDisplayed()
        composeRule.onNodeWithTag(VideoMiningTestTags.UNDO).assertDoesNotExist()
    }

    @Test
    fun aWordSeenOnceReadsOneOccurrence() {
        val request = request()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request, focusedCandidateId = null),
                ),
        )
        composeRule.onAllNodesWithText("1 occurrence", substring = true).assertCountEquals(2)
        composeRule.onAllNodesWithText("1 occurrences", substring = true).assertCountEquals(0)
    }

    @Test
    fun expandedRowLeadsWithTheSentenceThenDefinitionThenTools() {
        val request = request()
        val candidateId = request.candidates.first().candidateId
        composeRule.setContent {
            AnkiMinerTheme {
                Box(Modifier.requiredHeight(2400.dp)) {
                    ScreenUnderTest(
                        state =
                            VideoMiningUiState(
                                runState = MiningRunState.Curating(request),
                                curation =
                                    curationState(request, definition = CurationDefinition.Missing).copy(
                                        player = CurationPlayerUiState("/cache/episode.mkv", emptyList(), false),
                                        clipWindow = clipWindowState(),
                                    ),
                            ),
                    )
                }
            }
        }

        fun top(tag: String) = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top
        val sentence =
            top(VideoMiningTestTags.sentence(candidateId, request.candidates.first().defaultSentenceId))
        val definition = top(VideoMiningTestTags.DEFINITION)
        val clip = top(VideoMiningTestTags.candidateClipSlider(candidateId))
        val known = top(VideoMiningTestTags.candidateKnown(candidateId))
        assertTrue(
            "sentence=$sentence definition=$definition clip=$clip known=$known",
            sentence < definition && definition < clip && clip < known,
        )
    }

    @Test
    fun aWrongSubtitleTypeNamesTheFormatsInsteadOfLostAccess() {
        setScreen(
            state =
                VideoMiningUiState(
                    video = DocumentSlotState(document("video", "episode.mkv")),
                    subtitle = DocumentSlotState(error = DocumentSelectionError.SUBTITLE_TYPE),
                ),
        )
        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(MINING_FAILURE_TEST_TAG))
        composeRule.onNodeWithText("Pick a subtitle file (.srt, .ass, .ssa, .vtt, .lrc).").assertIsDisplayed()
        composeRule.onNodeWithText("Access lost. Choose again.").assertDoesNotExist()
    }

    @Test
    fun neighbouringCandidateRowsSitFlushInOneList() {
        val request = request()
        setScreen(
            state =
                VideoMiningUiState(
                    runState = MiningRunState.Curating(request),
                    curation = curationState(request, focusedCandidateId = null),
                ),
        )
        val (upper, lower) =
            request.candidates
                .map {
                    composeRule
                        .onNodeWithTag(VideoMiningTestTags.candidate(it.candidateId))
                        .fetchSemanticsNode()
                        .boundsInRoot
                }.sortedBy { it.top }
        assertEquals(upper.bottom, lower.top, 1f)
    }

    private fun openCurationTools() {
        if (composeRule.onAllNodesWithTag(CURATION_SEARCH_TEST_TAG).fetchSemanticsNodes().isEmpty()) {
            composeRule.onNodeWithTag(CURATION_TOOLS_TOGGLE_TEST_TAG).performClick()
        }
    }

    @Test
    fun unmappedAudioIsOneQuietLineWithMapFields() {
        var mapped = false
        setScreen(
            state =
                VideoMiningUiState(
                    advisories =
                        MiningFieldAdvisories(
                            sentenceAudio = SentenceAudioAdvisory.UNMAPPED,
                            wordAudioUnmapped = true,
                        ),
                ),
            onMapFields = { mapped = true },
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        composeRule
            .onNodeWithTag(VideoMiningTestTags.CONTENT)
            .performScrollToNode(hasTestTag(VideoMiningTestTags.MAP_FIELDS))
        composeRule
            .onNodeWithText(context.getString(R.string.mining_advisory_sentence_and_word_audio))
            .assertIsDisplayed()
        composeRule.onAllNodesWithTag(MINING_FAILURE_TEST_TAG).assertCountEquals(0)
        composeRule.onNodeWithTag(VideoMiningTestTags.MAP_FIELDS).performClick()
        composeRule.runOnIdle { assertTrue(mapped) }
    }

    private fun setScreen(
        state: VideoMiningUiState,
        labels: MediaMiningLabels = MediaMiningLabels.VIDEO,
        onPickVideo: () -> Unit = {},
        onPickSubtitle: () -> Unit = {},
        onStart: () -> Unit = {},
        onTestTiming: () -> Unit = {},
        audioTrackPicker: AudioTrackPickerState? = null,
        onAudioTracks: () -> Unit = {},
        onSelectAudioTrack: (Long?) -> Unit = {},
        onApplyAudioTrackPicker: () -> Unit = {},
        onDismissAudioTrackPicker: () -> Unit = {},
        onDismissAudioTrackPickerError: () -> Unit = {},
        onMarkCandidateKnown: (String, Boolean) -> Unit = { _, _ -> },
        onSetSelectionForVisible: (List<String>, Boolean) -> Unit = { _, _ -> },
        onSelectSentence: (String, String) -> Unit = { _, _ -> },
        onConfirmCuration: () -> Unit = {},
        onCancel: () -> Unit = {},
        onSetClipWindow: (String, CurationClipWindow) -> Unit = { _, _ -> },
        onResetClipWindow: (String) -> Unit = {},
        onMapFields: () -> Unit = {},
        playerFactory: (Context) -> CurationPreviewPlayer = { FakeCurationPreviewPlayer() },
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                AnkiMinerTheme {
                    ScreenUnderTest(
                        state = state,
                        labels = labels,
                        onPickVideo = onPickVideo,
                        onPickSubtitle = onPickSubtitle,
                        onStart = onStart,
                        onTestTiming = onTestTiming,
                        audioTrackPicker = audioTrackPicker,
                        onAudioTracks = onAudioTracks,
                        onSelectAudioTrack = onSelectAudioTrack,
                        onApplyAudioTrackPicker = onApplyAudioTrackPicker,
                        onDismissAudioTrackPicker = onDismissAudioTrackPicker,
                        onDismissAudioTrackPickerError = onDismissAudioTrackPickerError,
                        onMarkCandidateKnown = onMarkCandidateKnown,
                        onSetSelectionForVisible = onSetSelectionForVisible,
                        onSelectSentence = onSelectSentence,
                        onConfirmCuration = onConfirmCuration,
                        onCancel = onCancel,
                        onSetClipWindow = onSetClipWindow,
                        onResetClipWindow = onResetClipWindow,
                        onMapFields = onMapFields,
                        playerFactory = playerFactory,
                    )
                }
            }
        }
    }

    @Suppress("LongParameterList")
    @androidx.compose.runtime.Composable
    private fun ScreenUnderTest(
        state: VideoMiningUiState,
        labels: MediaMiningLabels = MediaMiningLabels.VIDEO,
        onPickVideo: () -> Unit = {},
        onPickSubtitle: () -> Unit = {},
        onStart: () -> Unit = {},
        onTestTiming: () -> Unit = {},
        audioTrackPicker: AudioTrackPickerState? = null,
        onAudioTracks: () -> Unit = {},
        onSelectAudioTrack: (Long?) -> Unit = {},
        onApplyAudioTrackPicker: () -> Unit = {},
        onDismissAudioTrackPicker: () -> Unit = {},
        onDismissAudioTrackPickerError: () -> Unit = {},
        onMarkCandidateKnown: (String, Boolean) -> Unit = { _, _ -> },
        onSetSelectionForVisible: (List<String>, Boolean) -> Unit = { _, _ -> },
        onSelectSentence: (String, String) -> Unit = { _, _ -> },
        onExpandSentencePrev: (String) -> Unit = {},
        onExpandSentenceNext: (String) -> Unit = {},
        onResetSentenceExpansion: (String) -> Unit = {},
        onSetClipWindow: (String, CurationClipWindow) -> Unit = { _, _ -> },
        onResetClipWindow: (String) -> Unit = {},
        onConfirmCuration: () -> Unit = {},
        onFinishCuration: () -> Unit = {},
        onCancel: () -> Unit = {},
        onFocusCandidate: (String?) -> Unit = {},
        onSetCandidateSelected: (String, Boolean) -> Unit = { _, _ -> },
        onRequestUndo: () -> Unit = {},
        onConfirmUndo: () -> Unit = {},
        onDismissUndoConfirmation: () -> Unit = {},
        onPickSecondarySubtitle: () -> Unit = {},
        onClearSecondarySubtitle: () -> Unit = {},
        onSecondarySubtitleOffsetDraftChange: (String) -> Unit = {},
        onMapFields: () -> Unit = {},
        playerFactory: (Context) -> CurationPreviewPlayer = { FakeCurationPreviewPlayer() },
        listState: LazyListState = rememberLazyListState(),
    ) {
        VideoMiningScreen(
            state = state,
            labels = labels,
            onPickVideo = onPickVideo,
            onPickSubtitle = onPickSubtitle,
            onClearVideo = {},
            onClearSubtitle = {},
            onPickSecondarySubtitle = onPickSecondarySubtitle,
            onClearSecondarySubtitle = onClearSecondarySubtitle,
            onSecondarySubtitleOffsetDraftChange = onSecondarySubtitleOffsetDraftChange,
            onDismissDocumentError = {},
            onDismissCommandError = {},
            onStart = onStart,
            onTestTiming = onTestTiming,
            audioTrackPicker = audioTrackPicker,
            onAudioTracks = onAudioTracks,
            onSelectAudioTrack = onSelectAudioTrack,
            onApplyAudioTrackPicker = onApplyAudioTrackPicker,
            onDismissAudioTrackPicker = onDismissAudioTrackPicker,
            onDismissAudioTrackPickerError = onDismissAudioTrackPickerError,
            onFocusCandidate = onFocusCandidate,
            onSetCandidateSelected = onSetCandidateSelected,
            onMarkCandidateKnown = onMarkCandidateKnown,
            onSetSelectionForVisible = onSetSelectionForVisible,
            onReconcileFocus = { _, _ -> },
            onSelectSentence = onSelectSentence,
            onExpandSentencePrev = onExpandSentencePrev,
            onExpandSentenceNext = onExpandSentenceNext,
            onResetSentenceExpansion = onResetSentenceExpansion,
            onSetClipWindow = onSetClipWindow,
            onResetClipWindow = onResetClipWindow,
            onConfirmCuration = onConfirmCuration,
            onFinishCuration = onFinishCuration,
            onCancel = onCancel,
            onRequestUndo = onRequestUndo,
            onConfirmUndo = onConfirmUndo,
            onDismissUndoConfirmation = onDismissUndoConfirmation,
            onMapFields = onMapFields,
            playerFactory = playerFactory,
            modifier = Modifier.testTag(VideoMiningTestTags.SCREEN),
            listState = listState,
        )
    }

    private fun request(): CurationRequest {
        val firstSentences =
            listOf(
                sentence("sentence-1", "魚を食べる。"),
                sentence("sentence-2", "朝ご飯を食べる。"),
            )
        val secondSentences = listOf(sentence("sentence-3", "懐かしい歌だ。"))
        return CurationRequest(
            runId = "run",
            requestId = "request",
            candidates =
                listOf(
                    candidate("candidate-1", "食べる", firstSentences),
                    candidate("candidate-2", "懐かしい", secondSentences),
                ),
        )
    }

    private fun curationState(
        request: CurationRequest,
        knownCandidateIds: Set<String> = emptySet(),
        selectedCandidateIds: Set<String> =
            request.candidates.mapTo(linkedSetOf(), CurationCandidate::candidateId) -
                knownCandidateIds,
        sentenceIds: Map<String, String> =
            request.candidates.associate { it.candidateId to it.defaultSentenceId },
        focusedCandidateId: String? = selectedCandidateIds.firstOrNull(),
        previousPageSelectedCount: Int = 0,
        definition: CurationDefinition? = null,
    ): CurationUiState =
        CurationUiState(
            runId = request.runId,
            requestId = request.requestId,
            candidates = request.candidates,
            selectedCandidateIds = selectedCandidateIds,
            knownCandidateIds = knownCandidateIds,
            sentenceIds = sentenceIds,
            focusedCandidateId = focusedCandidateId,
            previousPageSelectedCount = previousPageSelectedCount,
            page = request.page,
            definition = definition,
        )

    private fun clipboardText(): String? =
        composeRule.runOnUiThread {
            InstrumentationRegistry.getInstrumentation().targetContext
                .getSystemService(ClipboardManager::class.java)
                .primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString()
        }

    private fun candidate(
        id: String,
        form: String,
        sentences: List<CurationSentence>,
    ): CurationCandidate =
        CurationCandidate(
            candidateId = id,
            minedForm = form,
            surface = form,
            lemma = form,
            reading = form,
            expressionReading = form,
            partOfSpeech = null,
            frequencyRank = null,
            occurrenceCount = 1,
            defaultSentenceId = sentences.first().sentenceId,
            sentences = sentences,
        )

    private fun sentence(
        id: String,
        text: String,
    ): CurationSentence =
        CurationSentence(
            sentenceId = id,
            sentence = text,
            sentenceFurigana = text,
            sentenceReading = text,
            startTime = 0.0,
            endTime = 1.0,
            duration = 1.0,
        )

    private fun document(
        id: String,
        displayName: String,
    ): SafDocument =
        SafDocument(
            uri = "content://test/$id",
            displayName = displayName,
            mimeType = null,
            sizeBytes = null,
        )

    private fun audioTrack(
        audioIndex: Long,
        languageTag: String?,
    ): AudioTrackInfo =
        AudioTrackInfo(
            audioIndex = audioIndex,
            globalIndex = audioIndex,
            languageTag = languageTag,
            title = null,
            codec = "aac",
            channels = 2,
            isDefault = false,
        )

    private fun result(): ProcessingResult =
        ProcessingResult(
            totalWordsFound = 12,
            newWordsFound = 2,
            cardsCreated = 2,
            errors = emptyList(),
            elapsedTime = 2.5,
            comprehensionPercentage = 75.0,
            cardIds = listOf(10, 11),
            videoFile = "episode.mkv",
            subtitleFile = "episode.srt",
            minedForms = listOf("食べる", "懐かしい"),
            ankiWriteState = AnkiWriteState.NOTE_WRITE_CONFIRMED,
            failureIsTransient = false,
        )

    private fun hugeResult(): ProcessingResult =
        result().copy(
            minedForms = (1..250).map { "form-$it" },
            ankiWriteState = AnkiWriteState.NOTE_WRITE_CONFIRMED,
            failureIsTransient = false,
            cardIds = (1L..250L).toList(),
            errors = (1..125).map { "error-$it" },
        )
}
