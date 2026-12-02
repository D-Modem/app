// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Neo-Desktop
package org.dmodem.app.android.ppp

import org.dmodem.app.ppp.ChatScript
import org.dmodem.app.ppp.Ppp
import org.dmodem.app.android.NativeModem
import org.dmodem.app.android.bridge.Bridges
import org.dmodem.app.fax.Class1
import org.dmodem.app.android.fax.Fax
import org.dmodem.app.android.modem.ModemState
import org.dmodem.app.android.settings.IspSettings
import org.dmodem.app.android.terminal.TerminalLink
import org.dmodem.app.transfer.TransferCancelled
import org.dmodem.app.transfer.TransferIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Dial-up internet on the modem: the ISP dialled, PPP on the call
 * ([Ppp]), and once it has an address the phone's traffic through it
 * (a [Tunnel]: the VPN service's). The call has the modem's DTE to itself
 * while it lasts; the carrier lost, or PPP down, it all comes down.
 */
object Internet {
    /** where the link's packets go on the phone: the VPN's interface */
    interface Tunnel {
        /** a packet from the link */
        fun write(packet: ByteArray)
        /** the tunnel let go (the link's down) */
        fun close()
    }

    data class State(
        /** what it's doing; "" when connected */
        val phase: String,
        val config: Ppp.IpConfig? = null,
        /** the CONNECT the modem said ("CONNECT 52000/V92 …") */
        val connect: String = "",
        val since: Long = 0,
        val bytesIn: Long = 0,
        val bytesOut: Long = 0,
        /** why it ended (null while it goes) */
        val ended: String? = null,
    ) {
        val connected: Boolean get() = config != null && ended == null
        val running: Boolean get() = ended == null
    }

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()

    @Volatile private var ppp: Ppp? = null
    @Volatile private var line: TransferIo? = null
    @Volatile private var tunnel: Tunnel? = null
    @Volatile private var stopping = false
    /** the status has shown the call online (PPP's writes stop when it no longer does) */
    @Volatile private var seenOnline = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watch: Job? = null

    val running: Boolean get() = _state.value?.running == true

    /** the state changed by [f], if there is one */
    private fun set(f: (State) -> State) {
        _state.value = _state.value?.let(f)
    }

    /** why it can't start now, or null; [dial]: it dials (the modem on hook), else it takes the call there is (online) */
    fun busy(dial: Boolean = true): String? = when {
        ModemState.run.value != ModemState.Run.RUNNING -> "the modem is off"
        running -> "it's connected already"
        Fax.running -> "a fax call is going on"
        org.dmodem.app.android.voice.Voice.running -> "a voice call is going on"
        dial && ModemState.status.value.offhook -> "the modem is in a call"
        !dial && ModemState.status.value.link != NativeModem.Link.ONLINE -> "no call to start PPP on: dial and log in first"
        Bridges.serial.client.value != null -> "the modem is in use by ${Bridges.serial.client.value?.name}"
        else -> null
    }

    /**
     * the ISP dialled and PPP brought up; [openTunnel] gets the link's
     * address and DNS servers (its packets to [sendIp]): null when it
     * can't (the link comes down again). Null when it has started, else
     * why it can't. Not [dial]: PPP started on the call the modem has now
     * (dialled and logged in by hand in the terminal), the ISP's user and
     * password for PPP's own login if it asks; PPP's end hangs it up.
     */
    fun connect(isp: IspSettings, dial: Boolean = true, openTunnel: (Ppp.IpConfig) -> Tunnel?): String? {
        busy(dial)?.let { return it }
        if (dial && !isp.complete) return "no number for the ISP"
        val hub = ModemState.dte
        lateinit var listener: TerminalLink.Listener
        val io = TransferIo { b -> if (!hub.writeAs(listener, b)) throw IOException("the modem has gone") }
        // (the modem's octets: the AT commands' until CONNECT, then PPP's)
        listener = TerminalLink.Listener { d, n -> ppp?.input(d, 0, n) ?: io.feed(d, 0, n) }
        if (!hub.claim(listener)) return "the modem is in use"
        line = io
        stopping = false
        _state.value = if (dial) State("Dialling ${isp.number}") else State("Starting PPP", connect = "CONNECT")
        Thread({
            var why: String? = null
            var online = !dial
            try {
                if (dial) {
                    dialIsp(isp, io) { online = true }
                } else {
                    ModemState.log.add("internet: PPP on the call the modem has")
                }
                val done = java.util.concurrent.CountDownLatch(1)
                seenOnline = false
                val p = Ppp(
                    send = { b ->
                        // (the call over: the modem's command parser has the DTE, so nothing more is written)
                        if (lineUp() && !hub.writeAs(listener, b)) throw IOException("the modem has gone")
                    },
                    user = isp.user,
                    password = isp.password,
                    echoMs = ECHO_MS,
                    echoFails = ECHO_FAILS,
                    events = object : Ppp.Events {
                        /** the link has its address: the tunnel opened on it, or PPP stopped if it can't be */
                        override fun up(config: Ppp.IpConfig) {
                            val t = try { openTunnel(config) } catch (e: Exception) { null }
                            if (t == null) {
                                why = "the VPN couldn't start"
                                ppp?.stop(why!!)
                                return
                            }
                            tunnel = t
                            set { it.copy(phase = "", config = config, since = System.currentTimeMillis()) }
                        }
                        /** a packet from the link to the tunnel */
                        override fun ip(packet: ByteArray) { tunnel?.write(packet) }
                        /** PPP down: [reason] kept (unless there's one already), the call let end */
                        override fun down(reason: String) {
                            if (why == null) why = reason
                            done.countDown()
                        }
                        /** PPP's [line] to the log */
                        override fun log(line: String) { ModemState.log.add("ppp: $line") }
                    },
                )
                // (the octets that came after CONNECT, before PPP was there to take them)
                ppp = p
                val early = io.leftover()
                p.start()
                if (early.isNotEmpty()) p.input(early)
                watchCarrier()
                while (!done.await(1, java.util.concurrent.TimeUnit.SECONDS)) {
                    set { it.copy(bytesIn = p.bytesIn, bytesOut = p.bytesOut) }
                }
            } catch (e: TransferCancelled) {
                why = "disconnected"
            } catch (e: IOException) {
                why = e.message ?: e.toString()
            } catch (e: RuntimeException) {
                why = e.toString()
            } finally {
                watch?.cancel()
                runCatching { tunnel?.close() }
                tunnel = null
                ppp = null
                // the call hung up: the modem's own hang-up, else +++ between its guard times and ATH
                ModemState.hangUp(online) { b -> hub.writeAs(listener, b) }
                Thread.sleep(500)
                line = null
                hub.release(listener)
                set { it.copy(phase = "", ended = why ?: "disconnected") }
            }
        }, "internet").apply { isDaemon = true; start() }
        return null
    }

    /**
     * the ISP dialled on [io] (the modem's, claimed), [onConnect] told at its CONNECT, and its login script
     * (if any) run; an IOException saying why if it doesn't connect
     */
    private fun dialIsp(isp: IspSettings, io: TransferIo, onConnect: () -> Unit) {
        val c = Class1(io) { ModemState.log.add("internet: $it") }
        // (data mode; X3: a SIP line has no dial tone)
        if (c.command("E0V1X3+FCLASS=0") != "OK") throw IOException("the modem didn't answer")
        for (cmd in isp.initCommands.split(Regex("[\\r\\n;]+")).map { it.trim() }.filter { it.isNotEmpty() }) {
            c.command(cmd.removePrefix("AT").removePrefix("at"))
        }
        val r = c.command("D${isp.number}", 90_000)
        if (r == null || !r.startsWith("CONNECT")) throw IOException(dialResult(r))
        onConnect()
        set { it.copy(phase = "Logging in", connect = r) }
        // the ISP's login script first, if it has one (a text login before PPP)
        if (isp.script.isNotBlank()) {
            set { it.copy(phase = "Running the login script") }
            ChatScript(isp.script, isp.user, isp.password).run(io) { ModemState.log.add("script: $it") }
            set { it.copy(phase = "Logging in") }
        }
    }

    /** a packet from the phone (the VPN's) to the link */
    fun sendIp(packet: ByteArray): Boolean = ppp?.sendIp(packet) ?: false

    /** the link closed and the call hung up */
    fun disconnect() {
        if (stopping) return
        stopping = true
        val p = ppp
        if (p != null) p.stop("disconnected") else line?.cancel("disconnected")
    }

    /** (for the screenshots: a link's state shown) */
    internal fun show(s: State?) {
        _state.value = s
    }

    /** the last link's state cleared, unless one is going */
    fun dismiss() {
        if (!running) _state.value = null
    }

    /**
     * Tells if PPP may write to the modem. Not once the status has shown the call online and then not
     * online: the call is over, and the modem's command parser has its DTE again.
     */
    private fun lineUp(): Boolean {
        val online = ModemState.status.value.link == NativeModem.Link.ONLINE
        if (online) seenOnline = true
        return online || !seenOnline
    }

    /** the carrier gone (the modem back on hook): the link down */
    private fun watchCarrier() {
        watch?.cancel()
        var seen = false
        watch = scope.launch {
            // (the modem switched off: the link with it)
            launch { ModemState.run.collect { r -> if (r != ModemState.Run.RUNNING) ppp?.stop("the modem stopped") } }
            ModemState.status.collect { s ->
                if (s.link == NativeModem.Link.ONLINE) seen = true
                // (once the modem has said it's online: a modem that doesn't say isn't watched)
                if (seen && s.link != NativeModem.Link.ONLINE && ModemState.run.value == ModemState.Run.RUNNING) {
                    // (a moment: the status catches up with the CONNECT)
                    kotlinx.coroutines.delay(3000)
                    if (ModemState.status.value.link != NativeModem.Link.ONLINE) ppp?.stop("the line dropped")
                }
            }
        }
    }

    /** the LCP echo on the link: each 30 s, and the link stopped after 4 with no reply */
    private const val ECHO_MS = 30_000L
    private const val ECHO_FAILS = 4

    /** why a dial ended with result [r], in a word for the user */
    private fun dialResult(r: String?) = when (r) {
        null -> "no answer"
        "BUSY" -> "busy"
        "NO ANSWER" -> "no answer"
        "NO CARRIER" -> "no modem answered"
        "NO DIALTONE", "NO DIAL TONE" -> "no line"
        else -> r.lowercase()
    }
}
