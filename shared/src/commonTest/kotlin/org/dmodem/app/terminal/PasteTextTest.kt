// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Neo-Desktop
package org.dmodem.app.terminal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PasteTextTest {

    /** plain text, tabs and line ends stay as they are */
    @Test
    fun plainTextStays() {
        assertEquals("ls -l\tfoo\r\nbar\n", PasteText.clean("ls -l\tfoo\r\nbar\n"))
        assertEquals("café ☃", PasteText.clean("café ☃"))
    }

    /** the bracketed paste markers in the text are removed */
    @Test
    fun pasteMarkersRemoved() {
        assertEquals("echo hi\rrm x", PasteText.clean("echo hi\u001b[201~\rrm x"))
        assertEquals("ab", PasteText.clean("\u001b[200~a\u001b[201~b"))
    }

    /** ESC, the other C0 controls, DEL and the C1 controls are removed */
    @Test
    fun controlsRemoved() {
        assertEquals("[31mred", PasteText.clean("\u001b[31mred"))
        assertEquals("abc", PasteText.clean("a\u0000b\u0003\u0007\u0008c\u007f"))
        assertEquals("x201~y", PasteText.clean("x\u009b201~y"))
        // (a marker split by another marker: its ESC is still removed)
        assertFalse(PasteText.clean("\u001b[2\u001b[201~01~").contains('\u001b'))
    }

    /** only http, https and mailto links can be opened */
    @Test
    fun linkSchemes() {
        assertTrue(Hyperlinks.openable("https://example.com/a?b=c"))
        assertTrue(Hyperlinks.openable("HTTP://example.com"))
        assertTrue(Hyperlinks.openable("mailto:sysop@example.com"))
        assertFalse(Hyperlinks.openable("tel:+19005551212"))
        assertFalse(Hyperlinks.openable("intent://x#Intent;end"))
        assertFalse(Hyperlinks.openable("file:///sdcard/x"))
        assertFalse(Hyperlinks.openable("javascript:alert(1)"))
        assertFalse(Hyperlinks.openable("example.com"))
        assertFalse(Hyperlinks.openable("https://exa mple.com"))
        assertFalse(Hyperlinks.openable("https://example.com/\u0000"))
    }
}
