// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Neo-Desktop
package org.dmodem.app.android.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.animation.togetherWith
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.activity.SystemBarStyle
import android.app.UiModeManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.dmodem.app.android.settings.AppearanceStore
import org.dmodem.app.android.settings.DarkMode
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.graphicsLayer
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : ComponentActivity() {

    /** a tab to go to, from outside the content (a call answered from its notification) */
    private val goTo = kotlinx.coroutines.flow.MutableStateFlow<Int?>(null)

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    /** the app's screen: permissions asked, the internet host's service resumed, a call's notification handled, the tabs in the app's theme */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // (a fresh start: Settings at its menu)
        if (savedInstanceState == null) SettingsNav.open(null)
        enableEdgeToEdge()
        // notifications, and the LAN (a SIP server, an SSH host, a bridge's client there: Android 17 asks)
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) askPermissions.launch(wanted.toTypedArray())
        // the internet host's service, if it was on (the app in the foreground now: it may start)
        lifecycleScope.launch {
            val b = org.dmodem.app.android.settings.BridgeSettingsStore(applicationContext).current()
            if (b.internet && b.anyOn) runCatching { org.dmodem.app.android.bridge.HostService.update(applicationContext) }
        }
        val appearanceStore = AppearanceStore(applicationContext)
        handleCall(intent)
        // over the lock screen while a call rings (its full-screen notification), not after
        lifecycleScope.launch {
            org.dmodem.app.android.modem.ModemState.incoming.state.collect { c ->
                if (Build.VERSION.SDK_INT >= 27 && c == null) {
                    setShowWhenLocked(false)
                    setTurnScreenOn(false)
                }
            }
        }
        setContent {
            val appearance by appearanceStore.appearance.collectAsStateWithLifecycle(initialValue = null)
            val a = appearance ?: return@setContent
            val dark = isDark(a)
            LaunchedEffect(dark) {
                // the bars' icons for the app's background, not the system's mode
                val bars = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark }
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            LaunchedEffect(a.dark) { applyNightMode(a.dark) }
            DModemTheme(a) {
                var tab by rememberSaveable { mutableIntStateOf(TAB_MODEM) }
                // (the app fading in as it starts, from the window's background: once, not again as it's
                // recreated, as when turned)
                var appeared by rememberSaveable { mutableStateOf(false) }
                val appear = remember { androidx.compose.animation.core.Animatable(if (appeared) 1f else 0f) }
                LaunchedEffect(Unit) {
                    if (!appeared) {
                        appeared = true
                        appear.animateTo(
                            1f,
                            androidx.compose.animation.core.tween(400, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                        )
                    }
                }
                var fullscreen by rememberSaveable { mutableStateOf(false) }
                val full = fullscreen && tab == TAB_TERMINAL

                LaunchedEffect(full) { setSystemBars(!full) }
                LaunchedEffect(Unit) {
                    goTo.collect { t ->
                        if (t != null) {
                            tab = t
                            goTo.value = null
                        }
                    }
                }
                val mic = rememberMicrophone()
                // a call ringing in: the popup, over any tab
                val call by org.dmodem.app.android.modem.ModemState.incoming.state.collectAsStateWithLifecycle()
                call?.takeIf { !it.ignored }?.let { c ->
                    IncomingCallDialog(
                        c,
                        caller = callerOfLine(),
                        onAnswer = {
                            org.dmodem.app.android.modem.ModemState.answer()
                            tab = TAB_TERMINAL
                        },
                        onFax = { answerAsFax() },
                        onVoice = { mic { voice(org.dmodem.app.android.voice.Voice.answer(this@MainActivity)) } },
                        onMessage = { voice(org.dmodem.app.android.voice.Voice.takeMessage(this@MainActivity)) },
                        onIgnore = { org.dmodem.app.android.modem.ModemState.incoming.ignore() },
                        offerFax = !org.dmodem.app.android.modem.ModemState.adaptiveAnswer,
                    )
                }
                // back: Home from another tab; on Home the app to the background, as Home's button would
                // (the modem going on), not closed. (Screens' own back, and full screen's below, come first.)
                BackHandler { if (tab != TAB_MODEM) tab = TAB_MODEM else moveTaskToBack(true) }
                BackHandler(enabled = full) { fullscreen = false }

                PromptHost()
                Scaffold(
                    modifier = Modifier.graphicsLayer { alpha = appear.value },
                    bottomBar = {
                        if (!full) {
                            NavigationBar {
                                Item(tab == TAB_MODEM, "Home", { Icon(Icons.Filled.Home, null) }) { tab = TAB_MODEM }
                                Item(tab == TAB_TERMINAL, "Terminal", { Text(">_") }) { tab = TAB_TERMINAL }
                                Item(tab == TAB_DIRECTORY, "Dial", { Icon(Icons.Filled.Call, null) }) { tab = TAB_DIRECTORY }
                                Item(tab == TAB_SETTINGS, "Settings", { Icon(Icons.Filled.Settings, null) }) {
                                    // (Settings again from within it: its menu)
                                    if (tab == TAB_SETTINGS) SettingsNav.open(null)
                                    tab = TAB_SETTINGS
                                }
                                Item(tab == TAB_LOG, "Log", { Icon(Icons.AutoMirrored.Filled.List, null) }) { tab = TAB_LOG }
                            }
                        }
                    },
                ) { padding ->
                    val m = Modifier.padding(padding).consumeWindowInsets(padding)
                    // (a fade through from one tab to the next: the old one out in 100 ms, then the new one in
                    // over 300 ms, so the change shows even when the new tab's first frame is slow to draw)
                    androidx.compose.animation.AnimatedContent(
                        targetState = tab,
                        transitionSpec = {
                            androidx.compose.animation.fadeIn(
                                androidx.compose.animation.core.tween(300, delayMillis = 100, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                            ) togetherWith androidx.compose.animation.fadeOut(
                                androidx.compose.animation.core.tween(100, easing = androidx.compose.animation.core.FastOutLinearInEasing),
                            )
                        },
                        label = "tab",
                    ) { shown ->
                        when (shown) {
                            TAB_MODEM -> DashboardScreen(
                                m,
                                onOpenTerminal = { tab = TAB_TERMINAL },
                                onOpenDirectory = { tab = TAB_DIRECTORY },
                                onOpenSettings = { tab = TAB_SETTINGS },
                            )
                            TAB_TERMINAL -> TerminalScreen(m, fullscreen = full, onFullscreen = { fullscreen = it })
                            TAB_DIRECTORY -> DirectoryScreen(m, onDialed = { tab = TAB_TERMINAL })
                            TAB_SETTINGS -> SettingsScreen(m, onOpenTerminal = { tab = TAB_TERMINAL })
                            else -> LogScreen(m)
                        }
                    }
                }
            }
        }
    }

    /** a call's notification tapped while the app is open: handled as at the start */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleCall(intent)
    }

    /**
     * the incoming call's notification: opened (the popup), answered, or
     * answered as a fax. Only an intent to the alias [CALL_ACTIONS] (not
     * exported: only this app's notification) is acted on.
     */
    private fun handleCall(i: android.content.Intent?) {
        if (!callActionAllowed(i?.action, i?.component?.className)) {
            org.dmodem.app.android.modem.ModemState.log.add("app: a call action not from the call's notification: nothing done")
            i?.action = null
            return
        }
        when (i?.action) {
            ACTION_INCOMING, ACTION_ANSWER, ACTION_ANSWER_FAX -> {
                // (over the lock screen, screen on: as a phone's incoming call)
                if (Build.VERSION.SDK_INT >= 27 && org.dmodem.app.android.modem.ModemState.incoming.state.value != null) {
                    setShowWhenLocked(true)
                    setTurnScreenOn(true)
                }
            }
            else -> return
        }
        val ringing = org.dmodem.app.android.modem.ModemState.incoming.state.value != null
        val stale = !ringing || i.flags and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        org.dmodem.app.android.modem.ModemState.log.add(
            "app: the call's notification: ${i.action?.substringAfterLast('.')}" + if (stale) " (no call ringing: nothing done)" else "",
        )
        // (Android hands the intent that started the app back when it comes back from Recents: no answer
        // then, with no call ringing)
        if (stale) {
            i.action = null
            return
        }
        when (i.action) {
            ACTION_ANSWER -> {
                org.dmodem.app.android.modem.ModemState.answer()
                goTo.value = TAB_TERMINAL
            }
            ACTION_ANSWER_FAX -> answerAsFax()
        }
        // (once: a rotation's re-creation doesn't answer again)
        i.action = null
    }

    /** the incoming call answered as a fax: its ringing ended, the fax shown on the modem's tab (why not, in a toast) */
    private fun answerAsFax() {
        org.dmodem.app.android.modem.ModemState.incoming.end()
        val why = org.dmodem.app.android.fax.Fax.answer(this)
        if (why != null) android.widget.Toast.makeText(this, "Fax: $why", android.widget.Toast.LENGTH_LONG).show()
        goTo.value = TAB_MODEM
    }

    /** a voice call answered (or why not, in a toast): shown on the modem's tab */
    private fun voice(why: String?) {
        if (why != null) android.widget.Toast.makeText(this, "Voice: $why", android.widget.Toast.LENGTH_LONG).show()
        goTo.value = TAB_MODEM
    }

    /** the line's word for a caller it doesn't name */
    private fun callerOfLine(): String = when (org.dmodem.app.android.modem.ModemState.line) {
        org.dmodem.app.android.settings.ModemSettings.LINE_WIFI, org.dmodem.app.android.settings.ModemSettings.LINE_BLUETOOTH -> "The other phone"
        org.dmodem.app.android.settings.ModemSettings.LINE_CELL -> "A mobile call"
        org.dmodem.app.android.settings.ModemSettings.LINE_USB, org.dmodem.app.android.settings.ModemSettings.LINE_BT_MODEM,
        org.dmodem.app.android.settings.ModemSettings.LINE_SERIAL_MODEM -> "A call on the phone line"
        else -> "A SIP call"
    }

    /** the system's own UI for the app (its splash screen, its dialogs) in the app's mode, from Android 12 */
    private fun applyNightMode(mode: DarkMode) {
        if (Build.VERSION.SDK_INT < 31) return
        val ui = getSystemService(UiModeManager::class.java) ?: return
        val want = when (mode) {
            DarkMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
            DarkMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
            DarkMode.DARK -> UiModeManager.MODE_NIGHT_YES
        }
        runCatching { ui.setApplicationNightMode(want) }
    }

    /** the status and navigation bars shown, or hidden until a swipe (the terminal's full screen) */
    private fun setSystemBars(show: Boolean) {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        if (show) {
            c.show(WindowInsetsCompat.Type.systemBars())
        } else {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    companion object {
        /** the incoming call's notification: opened, answered, answered as a fax */
        const val ACTION_INCOMING = "org.dmodem.app.android.INCOMING_CALL"
        const val ACTION_ANSWER = "org.dmodem.app.android.ANSWER"
        const val ACTION_ANSWER_FAX = "org.dmodem.app.android.ANSWER_FAX"
        private val CALL_ACTION_NAMES = setOf(ACTION_INCOMING, ACTION_ANSWER, ACTION_ANSWER_FAX)

        /** the alias of this activity (not exported) that the call's notification starts */
        const val CALL_ACTIONS = "org.dmodem.app.android.ui.CallActions"

        /**
         * True if an intent with [action] that started [component] (the class
         * name of the activity or alias) may be acted on. A call action
         * (open, answer, answer as a fax) is acted on only through the alias
         * [CALL_ACTIONS], which is not exported: only this app's notification
         * can start it. Other actions (the launcher, a USB adapter) are not
         * call actions and always pass.
         */
        fun callActionAllowed(action: String?, component: String?): Boolean =
            action !in CALL_ACTION_NAMES || component == CALL_ACTIONS

        private const val TAB_MODEM = 0
        private const val TAB_TERMINAL = 1
        private const val TAB_DIRECTORY = 2
        private const val TAB_SETTINGS = 3
        private const val TAB_LOG = 4
    }
}

/** a tab of the navigation bar */
@androidx.compose.runtime.Composable
private fun androidx.compose.foundation.layout.RowScope.Item(
    selected: Boolean,
    label: String,
    icon: @androidx.compose.runtime.Composable () -> Unit,
    onClick: () -> Unit,
) {
    NavigationBarItem(selected = selected, onClick = onClick, icon = icon, label = { Text(label) })
}
