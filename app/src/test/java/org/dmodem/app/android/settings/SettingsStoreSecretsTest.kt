// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Neo-Desktop
package org.dmodem.app.android.settings

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.dmodem.app.android.ssh.PlainBox
import org.dmodem.app.android.ssh.SecretBox
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsStoreSecretsTest {

    /** A box that changes each octet (Robolectric has no Keystore) */
    private class FlipBox : SecretBox {
        /** each octet of [plain] inverted */
        override fun seal(plain: ByteArray) = ByteArray(plain.size) { (plain[it].toInt() xor 0xff).toByte() }
        /** each octet of [sealed] inverted again */
        override fun open(sealed: ByteArray) = seal(sealed)
    }

    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

    /** the stores' secrets sealed with the test box */
    @Before
    fun sealWithTheTestBox() {
        SettingsSecrets.box = FlipBox()
    }

    /** the box that the other tests use */
    @After
    fun plainBoxAgain() {
        SettingsSecrets.box = PlainBox()
    }

    /** the SIP password and the peer PIN are kept sealed in the modem store */
    @Test
    fun theModemStoreKeepsItsSecretsSealed() = runBlocking {
        val s = SettingsStore(ctx)
        s.save(ModemSettings(user = "alice", password = "sip-pass-4711", domain = "sip.example.net", peerPin = "pin-8150"))
        val back = s.current()
        assertEquals("sip-pass-4711", back.password)
        assertEquals("pin-8150", back.peerPin)
        // (opened with no box, the stored values are not the plain secrets: they are kept sealed)
        SettingsSecrets.box = PlainBox()
        val raw = s.current()
        assertNotEquals("sip-pass-4711", raw.password)
        assertNotEquals("pin-8150", raw.peerPin)
    }

    /** the ISP's password is kept sealed in the ISP store */
    @Test
    fun theIspStoreKeepsItsPasswordSealed() = runBlocking {
        val s = IspSettingsStore(ctx)
        s.save(IspSettings("18005551000", "alice", "isp-pass-0815"))
        assertEquals("isp-pass-0815", s.current().password)
        // (opened with no box, the stored value is not the plain password: it is kept sealed)
        SettingsSecrets.box = PlainBox()
        assertNotEquals("isp-pass-0815", s.current().password)
    }
}
