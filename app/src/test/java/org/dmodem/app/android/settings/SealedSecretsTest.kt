// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Neo-Desktop
package org.dmodem.app.android.settings

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.runBlocking
import org.dmodem.app.android.ssh.SecretBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SealedSecretsTest {

    /** A box that changes each octet (not the Keystore, but the sealed value is not the plain text) */
    private class FlipBox : SecretBox {
        /** each octet of [plain] inverted */
        override fun seal(plain: ByteArray) = ByteArray(plain.size) { (plain[it].toInt() xor 0xff).toByte() }
        /** each octet of [sealed] inverted again */
        override fun open(sealed: ByteArray) = seal(sealed)
    }

    /** A box with no Keystore: each seal and each open fails */
    private class BrokenBox : SecretBox {
        /** always fails */
        override fun seal(plain: ByteArray): ByteArray = throw IllegalStateException("no Keystore")
        /** always fails */
        override fun open(sealed: ByteArray): ByteArray = throw IllegalStateException("no Keystore")
    }

    private val key = SealedKey("password")

    /** a written secret is kept only sealed, and reads back the same */
    @Test
    fun aSecretIsKeptSealed() {
        val p = mutablePreferencesOf()
        key.write(p, "s3cret@sip", FlipBox())
        assertNull(p[key.legacy])
        assertFalse(p[key.sealed]!!.contains("s3cret"))
        assertEquals("s3cret@sip", key.read(p, FlipBox()))
    }

    /** an empty secret removes both keys */
    @Test
    fun anEmptySecretRemovesBothKeys() {
        val p = mutablePreferencesOf(stringPreferencesKey("password") to "old")
        key.write(p, "x", FlipBox())
        key.write(p, "", FlipBox())
        assertNull(p[key.legacy])
        assertNull(p[key.sealed])
        assertEquals("", key.read(p, FlipBox()))
    }

    /** a sealed value that does not open gives an empty secret, not an error */
    @Test
    fun aSealedValueThatDoesNotOpenIsEmpty() {
        val p = mutablePreferencesOf()
        key.write(p, "s3cret", FlipBox())
        assertEquals("", key.read(p, BrokenBox()))
    }

    /** an older version's plain secret is sealed once, and its plain copy removed */
    @Test
    fun thePlainSecretOfAnOlderVersionIsMigrated() = runBlocking {
        val m = SealSecretsMigration(listOf(key)) { FlipBox() }
        val old = mutablePreferencesOf(
            stringPreferencesKey("password") to "s3cret",
            stringPreferencesKey("user") to "alice",
        ).toPreferences()
        assertTrue(m.shouldMigrate(old))
        val new = m.migrate(old)
        assertNull(new[key.legacy])
        assertEquals("alice", new[stringPreferencesKey("user")])
        assertEquals("s3cret", key.read(new, FlipBox()))
        assertFalse(m.shouldMigrate(new))
    }

    /** with no Keystore, the migration keeps the plain secret (it tries again at the next start) */
    @Test
    fun aFailedMigrationKeepsThePlainSecret() = runBlocking {
        val m = SealSecretsMigration(listOf(key)) { BrokenBox() }
        val old = mutablePreferencesOf(stringPreferencesKey("password") to "s3cret").toPreferences()
        val new = m.migrate(old)
        assertEquals("s3cret", new[key.legacy])
        assertNull(new[key.sealed])
        assertEquals("s3cret", key.read(new, BrokenBox()))
        assertTrue(m.shouldMigrate(new))
    }

    /** a sealed value wins over a plain copy that is still there */
    @Test
    fun theSealedValueWins() = runBlocking {
        val p = mutablePreferencesOf()
        key.write(p, "new", FlipBox())
        p[key.legacy] = "old"
        assertEquals("new", key.read(p, FlipBox()))
        val migrated = SealSecretsMigration(listOf(key)) { FlipBox() }.migrate(p.toPreferences())
        assertNull(migrated[key.legacy])
        assertEquals("new", key.read(migrated, FlipBox()))
    }
}
