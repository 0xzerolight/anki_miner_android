package com.ankiminer.android

import android.content.Intent

/** Text another app hands over: the selection menu's "Mine words" or a plain-text share. */
internal fun sharedTextFrom(
    action: String?,
    type: String?,
    processText: CharSequence?,
    sendText: CharSequence?,
): String? {
    val text =
        when (action) {
            Intent.ACTION_PROCESS_TEXT -> processText
            Intent.ACTION_SEND -> sendText.takeIf { type == "text/plain" }
            else -> null
        }
    return text?.toString()?.takeIf { it.isNotBlank() }
}

/**
 * Whether a share that carried no text hands over a text file instead. The plain-text filter cannot
 * keep files off the share sheet, and Reading takes shared text only (D8), so the user is told.
 */
internal fun isSharedTextFile(
    action: String?,
    type: String?,
    hasStream: Boolean,
): Boolean = action == Intent.ACTION_SEND && type == "text/plain" && hasStream
