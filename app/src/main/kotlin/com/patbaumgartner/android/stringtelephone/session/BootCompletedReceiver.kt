package com.patbaumgartner.android.stringtelephone.session

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.patbaumgartner.android.stringtelephone.stringTelephoneContainer

/**
 * Restarts session background work after a reboot (ADR-0006). Without this,
 * a family member who reboots their phone stays unreachable — no SIP
 * registration, no message socket — until they manually open the app.
 *
 * [com.patbaumgartner.android.stringtelephone.StringTelephoneApp.onCreate]
 * builds the container and starts the session whenever the process comes up,
 * so this receiver only has to wake the process; the sign-in restore inside
 * [SessionController] then brings up the engine and the keep-alive service
 * if credentials are stored. Calling start() again is explicitly safe.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        context.stringTelephoneContainer.session.start()
    }
}
