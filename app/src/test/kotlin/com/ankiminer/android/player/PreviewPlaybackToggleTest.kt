package com.ankiminer.android.player

import androidx.media3.common.Player
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewPlaybackToggleTest {
    @Test
    fun `an ended player replays from its last start on the first tap`() {
        val fake = FakePlayer(state = Player.STATE_ENDED, playWhenReady = true)

        fake.player.togglePlayback(replayFromMillis = 1_500L)

        assertEquals(listOf(1_500L), fake.seeks)
        assertTrue(fake.playWhenReady)
    }

    @Test
    fun `a buffering player still toggles without seeking`() {
        val fake = FakePlayer(state = Player.STATE_BUFFERING, playWhenReady = true)

        fake.player.togglePlayback(replayFromMillis = 1_500L)
        assertFalse(fake.playWhenReady)

        fake.player.togglePlayback(replayFromMillis = 1_500L)
        assertTrue(fake.playWhenReady)
        assertEquals(emptyList<Long>(), fake.seeks)
    }

    /** The four members the toggle touches; anything else is a test failure. */
    private class FakePlayer(
        private val state: Int,
        var playWhenReady: Boolean,
    ) {
        val seeks = mutableListOf<Long>()
        val player: Player =
            Proxy.newProxyInstance(
                Player::class.java.classLoader,
                arrayOf(Player::class.java),
                InvocationHandler { _, method, args ->
                    when (method.name) {
                        "getPlaybackState" -> state
                        "getPlayWhenReady" -> this@FakePlayer.playWhenReady
                        "setPlayWhenReady" -> {
                            this@FakePlayer.playWhenReady = args!![0] as Boolean
                            null
                        }
                        "seekTo" -> {
                            seeks += args!!.single() as Long
                            null
                        }
                        else -> error("Unexpected player call ${method.name}")
                    }
                },
            ) as Player
    }
}
