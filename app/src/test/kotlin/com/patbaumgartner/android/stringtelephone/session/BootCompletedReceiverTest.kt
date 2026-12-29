package com.patbaumgartner.android.stringtelephone.session

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertTrue

/**
 * A reboot must restore SIP registration and the message socket without the
 * user opening the app (ADR-0006). These tests lock the manifest wiring of
 * [BootCompletedReceiver] — the class itself is a thin delegate to the
 * idempotent [SessionController.start], covered by SessionControllerTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.patbaumgartner.android.stringtelephone.ScreenshotTestApp::class)
class BootCompletedReceiverTest {

    @Test
    fun `manifest registers the boot receiver`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val receivers = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_RECEIVERS)
            .receivers
            .orEmpty()
            .map { it.name }
        assertTrue(
            BootCompletedReceiver::class.java.name in receivers,
            "BootCompletedReceiver must be a manifest-declared receiver",
        )
    }

    @Test
    fun `non-boot actions are ignored`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        // Must neither throw nor touch the session for an unrelated action.
        BootCompletedReceiver().onReceive(context, Intent("com.example.not.a.boot"))
    }
}
