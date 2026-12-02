// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Neo-Desktop
package org.dmodem.app.android.terminal

import org.dmodem.app.terminal.Key
import org.dmodem.app.terminal.KeyEncoder
import org.dmodem.app.terminal.TermCharset
import org.dmodem.app.terminal.TerminalEmulator
import org.dmodem.app.terminal.TerminalProfile
import org.dmodem.app.transfer.Incoming
import org.dmodem.app.transfer.Outgoing
import org.dmodem.app.transfer.Protocol
import org.dmodem.app.transfer.Transfer
import org.dmodem.app.transfer.TransferState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A terminal on a link (the modem's DTE, an SSH channel, a Telnet
 * connection): what the far end sends goes into the emulator (and the
 * capture file, if one is open), what is typed goes to it in the
 * session's character set. It outlives the activity: the screen and its
 * scrollback are there when the app comes back.
 */
class TerminalSession(
    val link: TerminalLink,
    /** what the session's tab says */
    val label: String = "Modem",
    val kind: Kind = Kind.MODEM,
    /** the directory entry it was opened from (SSH, Telnet) */
    val entry: DialEntry? = null,
    /** the Linux system it runs in (LINUX): its id */
    val linuxId: String? = null,
    /** where captures go */
    private val captureDir: () -> File?,
) {
    enum class Kind { MODEM, SSH, TELNET, RLOGIN, LOCAL, LINUX }

    /** a program on this phone (Android's shell, or the Linux system's): not a connection */
    val isLocal: Boolean get() = kind == Kind.LOCAL || kind == Kind.LINUX

    val id: String = java.util.UUID.randomUUID().toString()

    /** the emulator; lock on it to read or change it */
    val emulator = TerminalEmulator(80, 25, 5000) { reply -> link.write(reply) }

    val keys = KeyEncoder()

    @Volatile
    var localEcho = false
    /** ZMODEM compresses with zstd where the other side can (the terminal's setting) */
    @Volatile var zmodemZstd = true

    /** the view's redraw (any thread) */
    @Volatile
    var onChange: (() -> Unit)? = null

    /** the bell (any thread) */
    @Volatile
    var onBell: (() -> Unit)? = null

    /** the remote put text on the clipboard (OSC 52) */
    var onClipboard: ((String) -> Unit)? = null

    private val _title = MutableStateFlow("")
    val title: StateFlow<String> = _title.asStateFlow()

    /** the status line below the screen (a VT320's, DECSSDT): "" for none */
    private val _statusLine = MutableStateFlow("")
    val statusLine: StateFlow<String> = _statusLine.asStateFlow()

    /** Ctrl and Alt latched (the extra keys' and the volume keys'): for the next key only */
    val ctrl = MutableStateFlow(false)
    val alt = MutableStateFlow(false)

    private val _capture = MutableStateFlow<File?>(null)
    /** the file the session is captured to, or null */
    val capture: StateFlow<File?> = _capture.asStateFlow()
    private var captureOut: FileOutputStream? = null
    private val captureLock = Any()

    /** the kind of terminal the session is (its sequences, its answers) */
    var profile: TerminalProfile
        get() = synchronized(emulator) { emulator.profile }
        set(v) {
            synchronized(emulator) { emulator.profile = v }
            _profileState.value = v
            onChange?.invoke()
        }
    private val _profileState = MutableStateFlow(emulator.profile)
    /** [profile], to watch (the key bar follows it) */
    val profileState: StateFlow<TerminalProfile> = _profileState.asStateFlow()

    var charset: TermCharset
        get() = emulator.decoder.charset
        set(v) {
            synchronized(emulator) { emulator.decoder.charset = v; emulator.decoder.reset() }
        }

    // file transfers

    @Volatile
    private var transfer: Transfer? = null
    private val transferLock = Any()
    private val _transferState = MutableStateFlow<TransferState?>(null)
    /** the transfer running, or the last one's end (until [dismissTransfer]) */
    val transferState: StateFlow<TransferState?> = _transferState.asStateFlow()

    /** where files the remote starts sending go (its sz, kermit -s): null, they aren't taken */
    @Volatile
    var incoming: (() -> Incoming?)? = null

    /** the remote's rz is waiting for files: pick some for [sendFiles] */
    @Volatile
    var onSendWanted: ((Protocol) -> Unit)? = null

    /** the remote's own starts (ZMODEM's, Kermit's) noticed */
    @Volatile
    var autoTransfers = true

    val transferRunning: Boolean get() = transfer != null

    private val listener = TerminalLink.Listener { data, length ->
        synchronized(captureLock) {
            try {
                captureOut?.write(data, 0, length)
            } catch (_: IOException) {
                stopCapture()
            }
        }
        transfer?.let {
            it.io.feed(data, 0, length)
            return@Listener
        }
        if (autoTransfers && length >= 4) {
            val d = Transfer.detect(data, length)
            when (d?.second) {
                Transfer.Detected.ZMODEM_SEND, Transfer.Detected.KERMIT_SEND -> {
                    val into = incoming?.invoke()
                    if (into != null) {
                        synchronized(emulator) { emulator.append(data, d.first) }
                        val proto = if (d.second == Transfer.Detected.KERMIT_SEND) Protocol.KERMIT else Protocol.ZMODEM
                        startTransfer(proto, sending = false)?.let { t ->
                            t.io.feed(data, d.first, length - d.first)
                            t.receive(into)
                            onChange?.invoke()
                            return@Listener
                        }
                    }
                }
                Transfer.Detected.ZMODEM_RECEIVE -> onSendWanted?.invoke(Protocol.ZMODEM)
                null -> {}
            }
        }
        show(data, 0, length)
    }

    /** ANSI music's notes, played as they come */
    private val music = MusicPlayer()

    /**
     * the remote's octets onto the screen: at once, or at the line speed
     * the remote asked to be shown at (CTerm's CSI * r, for ANSI
     * animations), a few at a time with a pause between (the link's
     * thread held meanwhile, so what comes next waits its turn)
     */
    private fun show(data: ByteArray, from: Int, length: Int) {
        var off = from
        val end = from + length
        while (off < end) {
            val bps = synchronized(emulator) { emulator.emulatedBps }
            val n = if (bps <= 0) end - off else minOf(end - off, maxOf(1, bps / 10 / (1000 / PACE_MS).toInt()))
            _statusLine.value = synchronized(emulator) {
                emulator.append(if (off == 0 && n == data.size) data else data.copyOfRange(off, off + n), n)
                emulator.statusText()
            }
            onChange?.invoke()
            off += n
            if (bps > 0) {
                try {
                    Thread.sleep(PACE_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    /** a transfer made the running one, over the link: null if one already is */
    private fun startTransfer(protocol: Protocol, sending: Boolean): Transfer? = synchronized(transferLock) {
        if (transfer != null) return null
        val t = Transfer(
            protocol, sending,
            send = { b -> if (!link.write(b)) throw IOException("the line is closed") },
            sendRaw = { b -> link.write(b) },
            onState = { s -> _transferState.value = s },
            onEnd = { s, rest -> endTransfer(s, rest) },
        ).also { it.zstd = zmodemZstd }
        transfer = t
        t
    }

    /** the transfer's end: it no longer running, its outcome on the screen and the bytes after it to the emulator */
    private fun endTransfer(s: TransferState, rest: ByteArray) {
        synchronized(transferLock) { transfer = null }
        val what = s.protocol.label
        val msg = when {
            s.result != "" -> "$what: ${s.result}"
            s.sending -> "$what: sent ${s.progress.files} file(s)"
            else -> "$what: received ${s.received.size} file(s)"
        }
        synchronized(emulator) {
            emulator.appendText("\r\n[$msg]\r\n")
            if (rest.isNotEmpty()) emulator.append(rest, rest.size)
        }
        onChange?.invoke()
    }

    /** files from the remote ([name]: XMODEM's, which has none): false if one is already running */
    fun receiveFiles(protocol: Protocol, into: Incoming, name: String = "received.bin"): Boolean {
        val t = startTransfer(protocol, sending = false) ?: return false
        t.receive(into, name)
        return true
    }

    /** [files] to the remote (which must be receiving: its rz, rb, rx, kermit -r) */
    fun sendFiles(protocol: Protocol, files: List<Outgoing>, lineDelayMs: Int = 0, charDelayMs: Int = 0): Boolean {
        if (files.isEmpty()) return false
        val t = startTransfer(protocol, sending = true) ?: return false
        // (the waits: a text file's only, HyperTerminal's ASCII Setup)
        t.send(files, lineDelayMs.toLong(), charDelayMs.toLong())
        return true
    }

    /** the file being received skipped, the transfer on to the next (ZMODEM, Kermit) */
    fun skipTransfer() {
        transfer?.skip()
    }

    /** a break to the far end (Telnet's IAC BRK): false when this link can't send one */
    fun sendBreak(): Boolean = link.sendBreak()

    /** the screen's text (its lines, their trailing blanks gone), to print */
    fun screenText(): String = synchronized(emulator) {
        emulator.text(0, 0, emulator.rows - 1, emulator.cols - 1)
    }.lines().joinToString("\n") { it.trimEnd() }.trimEnd('\n')

    /** the running transfer, if any, cancelled */
    fun cancelTransfer() {
        transfer?.cancel()
    }

    /** the last transfer's end no longer shown */
    fun dismissTransfer() {
        if (transfer == null) _transferState.value = null
    }

    init {
        emulator.listener = object : TerminalEmulator.Listener {
            /** the window's title (OSC 0/2) for [title] */
            override fun onTitle(title: String) {
                _title.value = title
            }

            /** the bell to [onBell] */
            override fun onBell() {
                onBell?.invoke()
            }

            /** the remote's clipboard text to [onClipboard] */
            override fun onClipboard(text: String) {
                onClipboard?.invoke(text)
            }

            /** what the remote printed, to the session's printer file */
            override fun onPrint(text: String) {
                print(text)
            }

            /** ANSI music to the player */
            override fun onMusic(notes: List<org.dmodem.app.terminal.MusicNote>) {
                music.play(notes)
            }
        }
        link.addListener(listener)
    }

    // to the modem

    /** octets to the modem as they are */
    fun sendBytes(b: ByteArray): Boolean = link.write(b)

    /** text to the modem in the session's set (and on the screen, with local echo) */
    fun send(text: String): Boolean {
        if (text.isEmpty()) return true
        // (nothing typed gets into a transfer's packets)
        if (transfer != null) return false
        if (localEcho) {
            synchronized(emulator) { emulator.appendText(text.replace("\r", "\r\n")) }
            onChange?.invoke()
        }
        return link.write(charset.encode(text))
    }

    /** a key, with the latched modifiers and those held */
    fun sendKey(k: Key, shift: Boolean = false, alt: Boolean = false, ctrl: Boolean = false) {
        val a = alt || this.alt.value
        val c = ctrl || this.ctrl.value
        releaseLatches()
        sendTerminal(synchronized(emulator) { emulator.keyOctets(keys, k, shift, a, c) })
    }

    /** a key's or a character's octets (the terminal's own, [TerminalEmulator.keyOctets]) to the modem, and on the screen with local echo */
    fun sendTerminal(b: ByteArray): Boolean {
        if (b.isEmpty()) return true
        if (transfer != null) return false
        if (localEcho) {
            synchronized(emulator) {
                // (a VT's Enter echoed as CR LF; a machine's own codes as they are)
                emulator.append(if (emulator.readsOctets) b else String(b, Charsets.ISO_8859_1).replace("\r", "\r\n").toByteArray(Charsets.ISO_8859_1))
            }
            onChange?.invoke()
        }
        return link.write(b)
    }

    /** a character typed, with the latched modifiers and those held */
    fun sendChar(cp: Int, alt: Boolean = false, ctrl: Boolean = false) {
        val a = alt || this.alt.value
        val c = ctrl || this.ctrl.value
        releaseLatches()
        sendTerminal(synchronized(emulator) { emulator.charOctets(keys, cp, a, c) })
    }

    /** text typed (the soft keyboard's): its first character takes the latched modifiers */
    fun sendTyped(text: String) {
        if (text.isEmpty()) return
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == '\n'.code) sendKey(Key.ENTER) else sendChar(cp)
        }
    }

    /** the latched Ctrl and Alt let go */
    private fun releaseLatches() {
        ctrl.value = false
        alt.value = false
    }

    /**
     * the clipboard's text: its control characters and paste markers removed
     * (PasteText.clean), its line ends as Enter's, in xterm's bracketed paste
     * if the remote asked
     */
    fun paste(text: String) {
        val t = org.dmodem.app.terminal.PasteText.clean(text).replace("\r\n", "\n").replace('\n', '\r')
        val bracketed = synchronized(emulator) { emulator.bracketedPaste }
        send(if (bracketed) "\u001b[200~$t\u001b[201~" else t)
    }

    /**
     * The modem on hook. On the app's modem, its own hang-up first (the engine's, or DTR off:
     * [org.dmodem.app.android.modem.ModemState.hangUp]). Else back in command mode (+++ with its
     * guard times) and ATH. The guard time is S12 (1 s by default): nothing for that long before
     * and after the +++.
     */
    suspend fun hangUp(online: Boolean) {
        if (link === org.dmodem.app.android.modem.ModemState.dte) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                org.dmodem.app.android.modem.ModemState.hangUp(online) { b -> link.write(b, 0, b.size) }
            }
            return
        }
        if (online) {
            delay(GUARD_MS)
            link.write("+++".toByteArray())
            delay(GUARD_MS)
        }
        link.write("ATH\r".toByteArray())
    }

    // the screen

    /** the screen's new size, and the far end told (SSH's window change, Telnet's NAWS) */
    fun resize(cols: Int, rows: Int) {
        val changed = synchronized(emulator) {
            val c = emulator.cols != cols || emulator.rows != rows
            emulator.resize(cols, rows)
            c
        }
        if (changed) link.resize(cols, rows)
    }

    /** the session over: its listener off the link, the link closed, the capture ended */
    fun close() {
        music.stop()
        cancelTransfer()
        link.removeListener(listener)
        stopCapture()
        if (kind != Kind.MODEM) link.close()
    }

    /** the emulator reset (RIS, the scrollback kept) and the view redrawn */
    fun reset() {
        synchronized(emulator) { emulator.reset() }
        onChange?.invoke()
    }

    /** the screen and the scrollback cleared and the view redrawn */
    fun clear() {
        synchronized(emulator) { emulator.clearAll() }
        onChange?.invoke()
    }

    // the capture

    /** everything the modem sends from now into a new file: the file, or null if it can't be made */
    fun startCapture(): File? {
        synchronized(captureLock) {
            stopCaptureLocked()
            val dir = captureDir() ?: return null
            dir.mkdirs()
            val name = "dmodem-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) +
                (emulator.profile.captureExtension ?: if (charset == TermCharset.CP437) ".ans" else ".log")
            val f = File(dir, name)
            return try {
                captureOut = FileOutputStream(f)
                _capture.value = f
                f
            } catch (_: IOException) {
                null
            }
        }
    }

    private val _printed = MutableStateFlow<File?>(null)
    /** the file what the remote printed went to (its printer port), once it has printed */
    val printed: StateFlow<File?> = _printed.asStateFlow()

    /** [text] appended to the session's printer file (made beside the captures on the first print) */
    private fun print(text: String) {
        val f = _printed.value ?: run {
            val dir = captureDir() ?: return
            dir.mkdirs()
            File(dir, "dmodem-print-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt")
        }
        try {
            f.appendText(text)
            _printed.value = f
        } catch (_: IOException) {
        }
    }

    /** the capture file closed: the file, or null if there was none */
    fun stopCapture(): File? = synchronized(captureLock) { stopCaptureLocked() }

    /** the capture closed, with [captureLock] held: its file, or null */
    private fun stopCaptureLocked(): File? {
        val f = _capture.value
        try {
            captureOut?.close()
        } catch (_: IOException) {
        }
        captureOut = null
        _capture.value = null
        return f
    }

    companion object {
        /** a little over the default guard time (S12 = 50: 1 s) */
        const val GUARD_MS = 1200L
        /** how often the screen gets the next few octets at an emulated line speed */
        private const val PACE_MS = 20L
    }
}
