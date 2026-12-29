package com.patbaumgartner.android.stringtelephone.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.patbaumgartner.android.stringtelephone.stringTelephoneContainer

/**
 * Handles the Decline action of the incoming-call notification without
 * opening the UI. The tap may land in a freshly restored process (the old
 * one was killed while ringing), where no SIP dialog exists yet; the peer is
 * recorded durably so the re-INVITE after re-registration is rejected too.
 */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_DECLINE) return
        val container = context.stringTelephoneContainer
        container.session.onCallDeclinedFromShade(intent.getStringExtra(EXTRA_PEER))
        // Best effort in a live process; a no-op while the engine boots, where
        // the recorded decline in SessionController takes over.
        container.callEngine.reject()
    }

    companion object {
        const val ACTION_DECLINE = "com.patbaumgartner.android.stringtelephone.action.DECLINE_CALL"
        const val EXTRA_PEER = "peer"
    }
}
