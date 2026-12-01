// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Neo-Desktop
package org.dmodem.app.terminal

/**
 * Text from the clipboard, made safe to send to the remote as a paste.
 * The remote gets only printable text, tabs and line ends: no escape
 * sequences, and no bracketed paste markers that end the paste early.
 */
object PasteText {
    private const val PASTE_START = "\u001b[200~"
    private const val PASTE_END = "\u001b[201~"

    /**
     * Removes the bracketed paste markers (ESC [ 200 ~ and ESC [ 201 ~)
     * from [text], then all C0 control characters except TAB, LF and CR,
     * DEL, and all C1 control characters (U+0080 to U+009F).
     */
    fun clean(text: String): String {
        val s = text.replace(PASTE_START, "").replace(PASTE_END, "")
        val sb = StringBuilder(s.length)
        for (ch in s) {
            if (keep(ch.code)) sb.append(ch)
        }
        return sb.toString()
    }

    /** Returns true if the character [c] can stay in pasted text. */
    private fun keep(c: Int): Boolean = when {
        c == 0x09 || c == 0x0a || c == 0x0d -> true
        c < 0x20 -> false
        c == 0x7f -> false
        c in 0x80..0x9f -> false
        else -> true
    }
}

/** The links (OSC 8) that the remote can put on the screen. */
object Hyperlinks {
    private val ALLOWED = setOf("http", "https", "mailto")

    /**
     * Returns true if [uri] has a scheme that the terminal can open:
     * http, https or mailto. All other schemes (tel, sms, intent, file,
     * app links) are not opened.
     */
    fun openable(uri: String): Boolean {
        val colon = uri.indexOf(':')
        if (colon <= 0) return false
        val scheme = uri.substring(0, colon).lowercase()
        if (scheme !in ALLOWED) return false
        // (no control characters or spaces: the link that is shown is the link that opens)
        return uri.none { it.code < 0x21 || it.code == 0x7f || it.code in 0x80..0x9f }
    }
}
