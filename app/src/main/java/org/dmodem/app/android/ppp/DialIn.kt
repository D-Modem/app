// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Neo-Desktop
package org.dmodem.app.android.ppp

import org.dmodem.app.ppp.Ppp
import android.content.Context
import org.dmodem.app.android.bridge.Bridges
import org.dmodem.app.android.fax.Fax
import org.dmodem.app.android.modem.ModemState
import org.dmodem.app.android.settings.FaxSettingsStore
import org.dmodem.app.android.settings.IspSettingsStore
import org.dmodem.app.android.terminal.TerminalLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dial-in internet: the phone as an ISP for whoever calls the modem (on
 * SIP, or any line), as [PppHost] is for a computer on a serial bridge.
 * With it on, a call that rings is answered; once it's a data call
 * (CONNECT, after a RING) the modem's DTE is taken, and a PPP server on
 * the call gives the caller [peer], the DNS at [local] and the phone's
 * network through its NAT ([NatStack]). The caller's PPP over (or none
 * started), the call is hung up; the call over, PPP too.
 */
object DialIn {
    data class State(
        val phase: String,
        /** the modem's CONNECT line */
        val connect: String = "",
        /** the caller has its address */
        val online: Boolean = false,
        val since: Long = 0,
        /** why it ended (null while it goes) */
        val ended: String? = null,
    ) {
        val running: Boolean get() = ended == null
    }

    private val _state = MutableStateFlow<State?>(null)
    /** the last dial-in call: going, or how it ended (null: none yet) */
    val state: StateFlow<State?> = _state.asStateFlow()

    /** callers get the internet (the settings' dial-in) */
    @Volatile var enabled = false
    /** answer each call that rings (unless the fax settings answer them already) */
    @Volatile var answers: () -> Boolean = { true }

    /** the phone's DNS servers, its network's sockets: the app's (the tests' own) */
    @Volatile var dnsServers: () -> List<InetAddress> = { emptyList() }
    @Volatile var dnsPort = 53
    @Volatile var connect: (InetSocketAddress) -> Socket = { a -> Socket().apply { connect(a, 15_000) } }

    val local: Inet4Address = InetAddress.getByName("10.64.64.1") as Inet4Address
    val peer: Inet4Address = InetAddress.getByName("10.64.64.2") as Inet4Address

    /** the LCP echo while a caller is on: each 10 s, and the link stopped after 3 with no reply */
    private const val ECHO_MS = 10_000L
    private const val ECHO_FAILS = 3

    /** a call rang since the modem was last idle: a CONNECT now is a caller's */
    @Volatile private var rang = false
    @Volatile private var answered = false
    @Volatile private var call: Call? = null
    private var watching = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** [s] to the app's log, as dial-in's */
    private fun log(s: String) = ModemState.log.add("dial-in: $s")

    /** the settings watched, the modem's calls too (the app's start) */
    fun init(context: Context) {
        val app = context.applicationContext
        dnsServers = { Bridges.phoneDns(app) }
        answers = {
            // (the fax settings' answering does it, adaptively: fax or data as each call turns out)
            runCatching { runBlocking { FaxSettingsStore(app).current() } }.getOrNull()?.answer != true
        }
        scope.launch { IspSettingsStore(app).settings.collect { enabled = it.dialIn } }
        watch()
    }

    /** the modem's text watched for its calls (without the app's context: the tests') */
    @Synchronized
    fun watch() {
        if (watching) return
        watching = true
        ModemState.dte.addListener(TerminalLink.Listener { data, n -> modemText(data, n) })
        scope.launch {
            ModemState.status.collect { st ->
                if (!st.offhook) {
                    rang = false
                    answered = false
                    // (no more data written now; the rest off this coroutine, as it may wait)
                    call?.let { c ->
                        c.lineDown = true
                        Thread { c.gone("the call ended") }.start()
                    }
                }
            }
        }
    }

    /** whether a call may be taken now: nothing else has the modem */
    private fun free(): Boolean = call == null && !ModemState.dte.claimed && !Internet.running && !Fax.running &&
        !org.dmodem.app.android.voice.Voice.running &&
        Bridges.serial.client.value == null

    /** the modem's line being read (its results come in pieces) */
    private val line = StringBuilder()

    /** the modem's [n] octets of [data], read a line at a time: at a caller's CONNECT, its PPP started on what follows */
    private fun modemText(data: ByteArray, n: Int) {
        if (!enabled) {
            line.setLength(0)
            return
        }
        for (i in 0 until n) {
            val ch = (data[i].toInt() and 0xff).toChar()
            if (ch != '\n') {
                if (ch != '\r' && line.length < 128) line.append(ch)
                continue
            }
            val l = line.toString().trim()
            line.setLength(0)
            if (modemLine(l)) {
                // (what came after the CONNECT's line: the caller's PPP, perhaps)
                start(l, data.copyOfRange(i + 1, n))
                return
            }
        }
    }

    /** a line of the modem's: whether it's a caller's CONNECT to take */
    private fun modemLine(l: String): Boolean {
        when {
            l == "NO CARRIER" -> {
                rang = false
                answered = false
            }
            l == "RING" -> {
                rang = true
                if (!answered && free() && answers()) {
                    answered = true
                    log("a call rings: answered")
                    Thread { ModemState.answer() }.start()
                }
            }
            // (a fax call's CONNECTs are the fax receiver's: it has the modem from its FAX)
            l == "FAX" -> rang = false
            l.startsWith("CONNECT") -> return rang && free()
        }
        return false
    }

    /** the call's PPP server started, the DTE taken (what came after the CONNECT its first) */
    private fun start(connectLine: String, first: ByteArray) {
        val c = Call(connectLine)
        if (!c.begin(first)) return
        log("$connectLine: PPP for the caller")
    }

    /** a call rang (the tests' line has no ring signal: its modems answer at once) */
    internal fun rings() {
        rang = true
    }

    /** the caller's link given up (the app's Disconnect): the call hung up */
    fun disconnect() {
        call?.end("disconnected")
    }

    /** the caller's bytes so far, each way (in, out) */
    fun bytes(): Pair<Long, Long> = call?.ppp?.let { it.bytesIn to it.bytesOut } ?: (0L to 0L)

    /** the last call's state cleared, unless one is going */
    fun dismiss() {
        if (call == null) _state.value = null
    }

    private class Call(val connectLine: String) {
        val over = AtomicBoolean(false)
        lateinit var listener: TerminalLink.Listener
        var ppp: Ppp? = null
        var nat: NatStack? = null
        /** the call's data has ended (a NO CARRIER line, or the status): nothing more is written as data */
        @Volatile var lineDown = false
        /** the status has shown the call online */
        @Volatile var seenOnline = false
        /** the line of the modem's octets being read, for a NO CARRIER line */
        private val text = StringBuilder()

        /**
         * Tells if PPP may write to the modem now. Not after the call's data has ended, and not once the
         * status has shown the call online and then not online: the modem's command parser has its DTE
         * again, so PPP's octets would be commands.
         */
        fun canWrite(): Boolean {
            if (lineDown) return false
            val online = ModemState.status.value.link == org.dmodem.app.android.NativeModem.Link.ONLINE
            if (online) seenOnline = true
            return online || !seenOnline
        }

        /** The modem's [n] octets of [d]: to PPP while the call's data lasts; a NO CARRIER line ends it. */
        fun input(d: ByteArray, n: Int) {
            if (lineDown) return
            ppp?.input(d, 0, n)
            for (i in 0 until n) {
                val c = (d[i].toInt() and 0xff).toChar()
                if (c != '\r' && c != '\n') {
                    if (text.length < 16) text.append(c)
                    continue
                }
                val l = text.toString()
                text.setLength(0)
                if (l == "NO CARRIER") {
                    // (the modem's command mode, or the caller's data that says so: no more data written
                    // either way, and the call hung up)
                    lineDown = true
                    Thread { end("the modem said NO CARRIER") }.start()
                    return
                }
            }
        }

        /** the DTE claimed and the call's PPP server and NAT started ([first] its first input): false if the modem is someone else's */
        fun begin(first: ByteArray): Boolean {
            val hub = ModemState.dte
            listener = TerminalLink.Listener { d, n -> input(d, n) }
            if (!hub.claim(listener)) return false
            call = this
            rang = false
            lateinit var n: NatStack
            val p = Ppp(
                send = { b -> if (canWrite()) hub.writeAs(listener, b) },
                events = object : Ppp.Events {
                    /** the caller online: the NAT's MSS from the link's MTU, the state Online */
                    override fun up(config: Ppp.IpConfig) {
                        n.mss = config.mtu - 40
                        DialIn.log("the caller is online: ${peer.hostAddress}")
                        _state.value = State("Online", connectLine, online = true, since = System.currentTimeMillis())
                    }
                    /** the caller's IP packet to the NAT */
                    override fun ip(packet: ByteArray) = n.input(packet)
                    /** PPP down: the call ended (off PPP's thread) */
                    override fun down(reason: String) {
                        // (off PPP's thread: the hang-up waits out the guard times)
                        Thread { end(reason) }.start()
                    }
                    /** PPP's [line] to the log */
                    override fun log(line: String) = DialIn.log("ppp: $line")
                },
                server = Ppp.Server(local, peer, local),
                echoMs = ECHO_MS,
                echoFails = ECHO_FAILS,
            )
            n = NatStack({ pk -> p.sendIp(pk) }, local, dnsServers, connect, ::log, dnsPort)
            ppp = p
            nat = n
            _state.value = State("Starting PPP", connectLine)
            p.start()
            if (first.isNotEmpty()) p.input(first, 0, first.size)
            return true
        }

        /**
         * the link over: the call hung up (the modem's own hang-up, else +++ and ATH:
         * [ModemState.hangUp]), the DTE given back
         */
        fun end(why: String) {
            if (!over.compareAndSet(false, true)) return
            ppp?.stop(why)
            nat?.close()
            lineDown = true
            ModemState.hangUp(true) { b -> ModemState.dte.writeAs(listener, b) }
            finish(why)
        }

        /**
         * the call already over (the status says the caller hung up): PPP stopped, the DTE given back. When
         * the status comes only from the modem's text, the far end can send that text too: the call is
         * hung up as well (+++ and ATH), which does no harm when it is over.
         */
        fun gone(why: String) {
            if (!over.compareAndSet(false, true)) return
            lineDown = true
            ppp?.stop(why)
            nat?.close()
            if (ModemState.statusFromText) ModemState.hangUp(true) { b -> ModemState.dte.writeAs(listener, b) }
            finish(why)
        }

        /** the call's end logged and shown, the DTE released */
        private fun finish(why: String) {
            log("over: $why")
            ModemState.dte.release(listener)
            call = null
            answered = false
            _state.value = (_state.value ?: State("")).copy(phase = "", online = false, ended = why)
        }
    }
}
