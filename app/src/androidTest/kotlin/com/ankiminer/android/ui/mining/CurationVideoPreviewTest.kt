package com.ankiminer.android.ui.mining

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.ankiminer.android.engine.SubtitleCue
import com.ankiminer.android.player.FakeCurationPreviewPlayer
import com.ankiminer.android.player.PreviewFailure
import com.ankiminer.android.ui.theme.AnkiMinerTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CurationVideoPreviewTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun audioOnlyIsOneSlimBarWithTheCurrentLine() {
        setPreview(audioOnly = true)

        composeRule.onNodeWithTag(CurationPlayerTestTags.SURFACE).assertDoesNotExist()
        composeRule.onNodeWithTag(CurationPlayerTestTags.VIDEO_FRAME).assertDoesNotExist()
        composeRule.onNodeWithTag(CurationPlayerTestTags.COLLAPSE).assertDoesNotExist()
        scrollTo(CurationPlayerTestTags.PLAY_PAUSE)
        composeRule.onNodeWithTag(CurationPlayerTestTags.PLAY_PAUSE).assertIsEnabled()
        composeRule.onNodeWithContentDescription("Play audio").assertExists()
        composeRule.onNodeWithText(CUE_TEXT).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun videoShowsVideoFrameByDefault() {
        setPreview()

        scrollTo(CurationPlayerTestTags.VIDEO_FRAME)
        composeRule.onNodeWithTag(CurationPlayerTestTags.VIDEO_FRAME).assertIsDisplayed()
    }

    @Test
    fun withoutACollapseActionThePreviewShowsNoCollapseButton() {
        composeRule.setContent {
            AnkiMinerTheme {
                CurationVideoPreview(
                    player = FakeCurationPreviewPlayer(),
                    videoUri = VIDEO_URI,
                    cues = emptyList(),
                    overlayOffsetSeconds = 0.0,
                )
            }
        }

        composeRule.onNodeWithTag(CurationPlayerTestTags.PLAY_PAUSE).assertExists()
        composeRule.onNodeWithTag(CurationPlayerTestTags.COLLAPSE).assertDoesNotExist()
    }

    @Test
    fun theSubtitlesButtonHidesTheOverlayAndReportsTheChoice() {
        val choices = mutableListOf<Boolean>()
        composeRule.setContent {
            AnkiMinerTheme {
                var shown by remember { mutableStateOf(true) }
                CurationVideoPreview(
                    player = FakeCurationPreviewPlayer(),
                    videoUri = VIDEO_URI,
                    cues = listOf(SubtitleCue(0.0, 2.0, CUE_TEXT)),
                    overlayOffsetSeconds = 0.0,
                    subtitlesShown = shown,
                    onSubtitlesShownChange = { value ->
                        shown = value
                        choices += value
                    },
                )
            }
        }
        composeRule.onNodeWithTag(CurationPlayerTestTags.OVERLAY).assertExists()

        composeRule.onNodeWithContentDescription("Show subtitles over the video").performClick()

        composeRule.onNodeWithTag(CurationPlayerTestTags.OVERLAY).assertDoesNotExist()
        composeRule.onNodeWithText(CUE_TEXT).assertDoesNotExist()
        assertEquals(listOf(false), choices)

        composeRule.onNodeWithTag(CurationPlayerTestTags.SUBTITLES).performClick()

        composeRule.onNodeWithTag(CurationPlayerTestTags.OVERLAY).assertExists()
        assertEquals(listOf(false, true), choices)
    }

    @Test
    fun withoutASubtitlesActionThePreviewShowsNoSubtitlesButton() {
        // The timing preview passes none: its overlay is what the user is there to check.
        setPreview()

        composeRule.onNodeWithTag(CurationPlayerTestTags.SUBTITLES).assertDoesNotExist()
        composeRule.onNodeWithTag(CurationPlayerTestTags.OVERLAY).assertExists()
    }

    @Test
    fun videoTrackFailureRendersNoticeWithCodecLabel() {
        val fake = setPreview()

        composeRule.runOnUiThread {
            fake.emitFailure(PreviewFailure.VideoTrackUnsupported("av01.0.05M.08"))
        }

        scrollTo(CurationPlayerTestTags.FAILURE_NOTICE)
        composeRule.onNodeWithTag(CurationPlayerTestTags.FAILURE_NOTICE).assertIsDisplayed()
        composeRule.onNodeWithText("av01.0.05M.08", substring = true).assertIsDisplayed()
    }

    @Test
    fun audioTrackFailureRendersNotice() {
        val fake = setPreview()

        composeRule.runOnUiThread { fake.emitFailure(PreviewFailure.AudioTrackUnsupported("dts")) }

        scrollTo(CurationPlayerTestTags.FAILURE_NOTICE)
        composeRule.onNodeWithTag(CurationPlayerTestTags.FAILURE_NOTICE).assertIsDisplayed()
    }

    @Test
    fun playbackFailureRendersNotice() {
        val fake = setPreview()

        composeRule.runOnUiThread {
            fake.emitFailure(PreviewFailure.PlaybackFailed("ERROR_CODE_DECODER_INIT_FAILED"))
        }

        scrollTo(CurationPlayerTestTags.FAILURE_NOTICE)
        composeRule.onNodeWithTag(CurationPlayerTestTags.FAILURE_NOTICE).assertIsDisplayed()
        composeRule
            .onNode(
                hasTestTag(CurationPlayerTestTags.FAILURE_NOTICE) and
                    hasAnyAncestor(hasTestTag(CurationPlayerTestTags.VIDEO_FRAME)),
            ).assertDoesNotExist()
    }

    @Test
    fun audioOnlyPlaybackFailureRendersNoticeAndRetry() {
        val fake = setPreview(audioOnly = true)

        composeRule.runOnUiThread {
            fake.emitFailure(PreviewFailure.AudioTrackUnsupported("wmav2"))
        }

        scrollTo(CurationPlayerTestTags.FAILURE_NOTICE)
        composeRule.onNodeWithTag(CurationPlayerTestTags.FAILURE_NOTICE).assertIsDisplayed()
        scrollTo(CurationPlayerTestTags.RETRY)
        composeRule.onNodeWithTag(CurationPlayerTestTags.RETRY).performClick()

        composeRule.waitForIdle()
        assertEquals(1, fake.retryCount)
        composeRule.onNodeWithTag(CurationPlayerTestTags.FAILURE_NOTICE).assertDoesNotExist()
    }

    @Test
    fun retryButtonInvokesPlayerRetryAndClearsNotice() {
        val fake = setPreview()

        composeRule.runOnUiThread {
            fake.emitFailure(PreviewFailure.PlaybackFailed("ERROR_CODE_TIMEOUT"))
        }

        scrollTo(CurationPlayerTestTags.RETRY)
        composeRule.onNodeWithTag(CurationPlayerTestTags.RETRY).performClick()

        composeRule.waitForIdle()
        assertEquals(1, fake.retryCount)
        composeRule.onNodeWithTag(CurationPlayerTestTags.FAILURE_NOTICE).assertDoesNotExist()
    }

    @Test
    fun noFailureRendersNoNotice() {
        setPreview()

        composeRule.onNodeWithTag(CurationPlayerTestTags.FAILURE_NOTICE).assertDoesNotExist()
        composeRule.onNodeWithTag(CurationPlayerTestTags.RETRY).assertDoesNotExist()
    }

    @Test
    fun bindForwardsTheAudioTrackOverrideToThePlayer() {
        val fake = setPreview(audioTrackOverride = 1L)

        assertEquals(listOf(1L), fake.boundOverrides)
    }

    @Test
    fun videoSurfaceNeverExceedsItsHeightCap() {
        composeRule.setContent {
            AnkiMinerTheme {
                CurationVideoPreview(
                    player = FakeCurationPreviewPlayer(),
                    videoUri = VIDEO_URI,
                    cues = emptyList(),
                    overlayOffsetSeconds = 0.0,
                    collapsed = false,
                    onToggleCollapsed = {},
                    maxSurfaceHeight = 120.dp,
                )
            }
        }
        val height =
            composeRule.onNodeWithTag(CurationPlayerTestTags.SURFACE).getUnclippedBoundsInRoot()
                .let { it.bottom - it.top }
        assertTrue("surface is $height", height <= 120.dp)
    }

    private fun setPreview(
        audioOnly: Boolean = false,
        audioTrackOverride: Long? = null,
    ): FakeCurationPreviewPlayer {
        val fake = FakeCurationPreviewPlayer()
        composeRule.setContent {
            AnkiMinerTheme {
                var collapsed by remember { mutableStateOf(false) }
                Column(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .testTag(SCROLL_ROOT),
                ) {
                    Spacer(Modifier.height(640.dp))
                    CurationVideoPreview(
                        player = fake,
                        videoUri = VIDEO_URI,
                        cues = listOf(SubtitleCue(0.0, 2.0, CUE_TEXT)),
                        overlayOffsetSeconds = 0.0,
                        collapsed = collapsed,
                        onToggleCollapsed = { collapsed = !collapsed },
                        audioOnly = audioOnly,
                        audioTrackOverride = audioTrackOverride,
                    )
                }
            }
        }
        return fake
    }

    private fun scrollTo(tag: String) {
        composeRule.onNodeWithTag(tag).performScrollTo()
    }

    private companion object {
        const val SCROLL_ROOT = "curation_preview_test_scroll_root"
        const val CUE_TEXT = "猫だ。"
        val VIDEO_URI: Uri = Uri.parse("content://test/episode.media")
    }
}
