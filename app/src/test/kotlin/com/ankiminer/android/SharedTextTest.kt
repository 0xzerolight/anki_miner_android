package com.ankiminer.android

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedTextTest {
    @Test
    fun selectionMenuAndPlainTextShareAreAccepted() {
        assertEquals("猫", sharedTextFrom(Intent.ACTION_PROCESS_TEXT, "text/plain", "猫", null))
        assertEquals("犬", sharedTextFrom(Intent.ACTION_SEND, "text/plain", null, "犬"))
    }

    @Test
    fun otherIntentsAndBlankTextAreIgnored() {
        assertNull(sharedTextFrom(Intent.ACTION_SEND, "image/png", null, "x"))
        assertNull(sharedTextFrom(Intent.ACTION_MAIN, null, null, null))
        assertNull(sharedTextFrom(Intent.ACTION_PROCESS_TEXT, "text/plain", "  ", null))
    }

    @Test
    fun aSharedTextFileIsRecognisedInsteadOfDroppedSilently() {
        assertNull(sharedTextFrom(Intent.ACTION_SEND, "text/plain", null, null))
        assertTrue(isSharedTextFile(Intent.ACTION_SEND, "text/plain", hasStream = true))

        assertFalse(isSharedTextFile(Intent.ACTION_SEND, "text/plain", hasStream = false))
        assertFalse(isSharedTextFile(Intent.ACTION_SEND, "image/png", hasStream = true))
        assertFalse(isSharedTextFile(Intent.ACTION_MAIN, null, hasStream = true))
    }
}
