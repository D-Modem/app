// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Neo-Desktop
package org.dmodem.app.android.ui

import android.content.ComponentName
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallActionsTest {

    private val main = MainActivity::class.java.name

    /** the call actions are acted on only through the alias, not through the exported activity */
    @Test
    fun callActionsOnlyThroughTheAlias() {
        for (a in listOf(MainActivity.ACTION_INCOMING, MainActivity.ACTION_ANSWER, MainActivity.ACTION_ANSWER_FAX)) {
            assertTrue(a, MainActivity.callActionAllowed(a, MainActivity.CALL_ACTIONS))
            assertFalse(a, MainActivity.callActionAllowed(a, main))
            assertFalse(a, MainActivity.callActionAllowed(a, null))
        }
    }

    /** the launcher and the other intents of the activity still pass */
    @Test
    fun otherIntentsPass() {
        assertTrue(MainActivity.callActionAllowed(android.content.Intent.ACTION_MAIN, main))
        assertTrue(MainActivity.callActionAllowed(null, main))
        assertTrue(MainActivity.callActionAllowed("android.hardware.usb.action.USB_DEVICE_ATTACHED", main))
    }

    /** the alias that the call's notification starts is not exported */
    @Test
    fun theAliasIsNotExported() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        @Suppress("DEPRECATION")
        val info = ctx.packageManager.getActivityInfo(ComponentName(ctx, MainActivity.CALL_ACTIONS), 0)
        assertFalse(info.exported)
    }
}
