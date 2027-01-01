// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Neo-Desktop
package org.dmodem.app.terminal

/**
 * A DEC terminal's printer port, for the interpreters that have one: what
 * the remote sends to the printer (printer controller mode: everything
 * until the sequence that ends it, not shown), the cursor's line as each
 * line feed leaves it (auto print), the screen or a line on request. What
 * would be printed goes to the listener's [TerminalEmulator.Listener.onPrint].
 */
internal class PrinterPort(
    private val t: TerminalEmulator,
    /** what ends controller mode (a VT102's CSI 4 i, a VT52's ESC X) */
    private val ends: List<String>,
) {
    /** printer controller mode: the remote's characters to the printer, not the screen */
    var controller = false
        private set
    /** auto print: each line printed as a line feed leaves it */
    var auto = false
    /** a form feed after each page printed (DECPFF) */
    var formFeed = false
    /** print page prints only the scrolling region (DECPEX reset) */
    var regionOnly = false

    private val buf = StringBuilder()
    private val longest = ends.maxOf { it.length }

    /** controller mode begun */
    fun startController() {
        controller = true
        buf.setLength(0)
    }

    /** a character in controller mode: for the printer, until the sequence that ends the mode */
    fun feed(cp: Int) {
        buf.appendCp(cp)
        for (e in ends) {
            if (buf.endsWith(e)) {
                buf.setLength(buf.length - e.length)
                flush(buf.length)
                controller = false
                return
            }
        }
        // (a long job sent on in parts, all but what could be the start of an end)
        if (buf.length >= 4096) flush(buf.length - longest)
    }

    /** the first [n] characters held to the printer */
    private fun flush(n: Int) {
        if (n <= 0) return
        t.listener?.onPrint(buf.substring(0, n))
        buf.deleteRange(0, n)
    }

    /** the screen's line [y] printed */
    fun printLine(y: Int) {
        t.listener?.onPrint(t.line(y).text() + "\n")
    }

    /** [lines] printed as a page */
    private fun printLines(lines: List<Line>) {
        val sb = StringBuilder()
        for (l in lines) sb.append(l.text()).append('\n')
        if (formFeed) sb.append('\u000c')
        t.listener?.onPrint(sb.toString())
    }

    /** the whole screen printed, whatever [regionOnly] is */
    fun printScreen() {
        printLines((0 until t.rows).map { t.line(it) })
    }

    /** the screen printed, or the scrolling region of it ([regionOnly]) */
    fun printPage() {
        if (regionOnly) printLines((t.top..t.bottom).map { t.line(it) }) else printScreen()
    }

    /** each page that was used printed, in order */
    fun printAllPages() {
        t.usedPages().forEach { printLines(it) }
    }

    /** the port as at power-up: no controller or auto print, nothing held */
    fun reset() {
        controller = false
        auto = false
        formFeed = false
        regionOnly = false
        buf.setLength(0)
    }
}
