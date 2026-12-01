// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Neo-Desktop
package org.dmodem.app.android.settings

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import org.dmodem.app.android.ssh.KeystoreBox
import org.dmodem.app.android.ssh.SecretBox
import java.util.Base64

/**
 * The box that seals the secrets of the settings stores (the SIP password,
 * the peer PIN, the ISP's password): the Android Keystore. The JVM tests
 * set a [org.dmodem.app.android.ssh.PlainBox], because they have no Keystore.
 */
object SettingsSecrets {
    @Volatile
    var box: SecretBox = KeystoreBox()
}

/**
 * A secret in a Preferences store, kept sealed by a [SecretBox] under the
 * key "<name>_sealed" (base64). [legacy] is the key "<name>": an older
 * version kept the secret there in plain text.
 */
class SealedKey(name: String) {
    /** the plain-text key of an older version (read for the migration, then removed) */
    val legacy = stringPreferencesKey(name)

    /** the key of the sealed value */
    val sealed = stringPreferencesKey("${name}_sealed")

    /**
     * The secret in [p], opened with [box]. The sealed value wins. If there
     * is no sealed value, the plain value of an older version is used.
     * A sealed value that does not open (for example, the Keystore key is
     * gone) gives an empty secret: the user types it again.
     */
    fun read(p: Preferences, box: SecretBox): String {
        val s = p[sealed]
        if (!s.isNullOrEmpty()) {
            return try {
                String(box.open(Base64.getDecoder().decode(s)), Charsets.UTF_8)
            } catch (_: Exception) {
                ""
            }
        }
        return p[legacy] ?: ""
    }

    /**
     * [value] sealed with [box] into [p], and the plain copy removed. An
     * empty value removes both keys. If the seal fails, this throws and
     * [p] does not change.
     */
    fun write(p: MutablePreferences, value: String, box: SecretBox) {
        if (value.isEmpty()) {
            p.remove(sealed)
        } else {
            p[sealed] = Base64.getEncoder().encodeToString(box.seal(value.toByteArray(Charsets.UTF_8)))
        }
        p.remove(legacy)
    }
}

/**
 * The store's migration: each plain secret that an older version kept is
 * sealed with [box] and its plain copy is removed. It runs once, before the
 * first read of the store. If the seal fails, the plain copy stays and the
 * migration runs again at the next start of the app.
 */
class SealSecretsMigration(
    private val keys: List<SealedKey>,
    private val box: () -> SecretBox = { SettingsSecrets.box },
) : DataMigration<Preferences> {

    /** true if a plain secret of an older version is in [currentData] */
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        keys.any { currentData.contains(it.legacy) }

    /** [currentData] with each plain secret sealed and its plain copy removed */
    override suspend fun migrate(currentData: Preferences): Preferences {
        val p = currentData.toMutablePreferences()
        for (k in keys) {
            val plain = p[k.legacy] ?: continue
            // (a sealed value is there already: an older plain copy is not used)
            if (!p[k.sealed].isNullOrEmpty()) {
                p.remove(k.legacy)
                continue
            }
            try {
                k.write(p, plain, box())
            } catch (_: Exception) {
                // (no Keystore now: the plain copy stays until the next start)
            }
        }
        return p.toPreferences()
    }

    /** nothing to clean up */
    override suspend fun cleanUp() {}
}
