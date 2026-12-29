package com.patbaumgartner.android.stringtelephone.session

import android.content.Context
import com.patbaumgartner.android.stringtelephone.call.CallEngine
import com.patbaumgartner.android.stringtelephone.call.CallEvent
import com.patbaumgartner.android.stringtelephone.call.CallForegroundService
import com.patbaumgartner.android.stringtelephone.call.EngineConfig
import com.patbaumgartner.android.stringtelephone.core.CallState
import com.patbaumgartner.android.stringtelephone.core.RealtimeEvent
import com.patbaumgartner.android.stringtelephone.core.deriveSipTarget
import com.patbaumgartner.android.stringtelephone.data.IncomingMessage
import com.patbaumgartner.android.stringtelephone.data.SignInError
import com.patbaumgartner.android.stringtelephone.data.SignInState
import com.patbaumgartner.android.stringtelephone.data.StringTelephoneRepository
import com.patbaumgartner.android.stringtelephone.notify.AppNotifier
import com.patbaumgartner.android.stringtelephone.security.CredentialStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * App-scoped owner of the signed-in session. It lives as long as the process,
 * not the Activity, so SIP registration, the realtime socket, incoming-call
 * and message notifications keep working after the UI is closed (ADR-0006).
 * The ViewModel only navigates; every background side effect lives here.
 * All methods must be called on the main thread.
 */
class SessionController(
    private val context: Context,
    private val credentialStore: CredentialStore,
    private val repository: StringTelephoneRepository,
    private val engine: CallEngine,
    /**
     * Durable state for actions that must outlive the process. The shade's
     * Decline (M-3) is recorded here: a fresh process has no SIP dialog, and
     * the recorded peer rejects the re-INVITE after the engine re-registers.
     */
    private val stateStore: com.patbaumgartner.android.stringtelephone.security.KeyValueStore? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var started = false
    private var appVisible = false
    private var visibleChat: String? = null
    private var awaitingIncomingPeer: String? = null
    /** Peer of the most recent unanswered call; owns the missed-call shade entry. */
    private var lastMissedPeer: String? = null
    private var engineConfig: EngineConfig? = null
    private var credentialsPendingVerification = false
    private var retryJob: Job? = null
    private var retryAttempts = 0
    private val recentMessages = mutableMapOf<String, ArrayDeque<IncomingMessage>>()

    private val _registrationFailed = MutableStateFlow(false)

    /** True after SIP registration failed while the API session is fine. */
    val registrationFailed: StateFlow<Boolean> = _registrationFailed.asStateFlow()

    /**
     * The group call ringing on this device (Phase 20, ADR-0014); the
     * ViewModel navigates, the session owns the notification side effect.
     */
    private val _groupCallRing = MutableStateFlow<RealtimeEvent.GroupCallInvite?>(null)
    val groupCallRing: StateFlow<RealtimeEvent.GroupCallInvite?> = _groupCallRing.asStateFlow()

    /** Starts observing engine, sign-in and message events; safe to call repeatedly. */
    fun start() {
        if (started) return
        started = true
        scope.launch { engine.events.collect { onCallEvent(it) } }
        scope.launch { repository.signIn.collect { onSignInState(it) } }
        scope.launch { repository.incomingMessages.collect { onIncomingMessage(it) } }
        scope.launch { repository.readElsewhere.collect { onReadElsewhere(it) } }
        scope.launch { repository.groupCallRing.collect { onGroupCallRing(it) } }
        scope.launch { repository.groupCallState.collect { onGroupCallState(it) } }
    }

    /** Verifies freshly entered credentials; a rejection clears them. */
    fun signInWithNewCredentials(expectedUsername: String) {
        cancelRetry()
        credentialsPendingVerification = true
        repository.signInAndLoad(expectedUsername = expectedUsername)
    }

    /**
     * Restores the stored session if it is not already signed in or signing
     * in. Called when the UI opens and when the keep-alive service restarts.
     */
    fun resume() {
        if (!credentialStore.hasCredentials()) return
        val state = repository.signIn.value
        when {
            state.success -> startEngine(force = false)
            !state.inProgress -> repository.signInAndLoad(expectedUsername = credentialStore.username())
        }
    }

    fun restartEngine() {
        if (repository.signIn.value.success) startEngine(force = true)
    }

    fun signOut() {
        cancelRetry()
        stopEngine()
        KeepAliveService.stop(context)
        CallForegroundService.stop(context)
        repository.clearSession()
        credentialStore.clear()
        credentialsPendingVerification = false
        awaitingIncomingPeer = null
        _groupCallRing.value = null
        recentMessages.clear()
        _registrationFailed.value = false
        AppNotifier.cancelAll(context)
    }

    fun onAppVisible() {
        appVisible = true
        updateActiveConversation()
        AppNotifier.cancelIncomingCall(context)
        if (repository.signIn.value.success) {
            KeepAliveService.start(context)
            repository.refreshContacts()
        }
        resume()
    }

    fun onAppHidden() {
        appVisible = false
        updateActiveConversation()
        val call = engine.state.value
        if (call.state == CallState.RINGING) showIncomingCall(call.remoteUser, call.videoOffered)
    }

    /** The conversation shown by the UI, or null when no chat is open. */
    fun onChatShown(peer: String?) {
        visibleChat = peer
        updateActiveConversation()
    }

    /** The user declined deliberately, so the ended call is not "missed". */
    fun onCallDeclined() {
        awaitingIncomingPeer = null
        AppNotifier.cancelIncomingCall(context)
    }

    private fun persistDeclined(peer: String) {
        stateStore?.put(DECLINED_PEER_KEY, peer)
        stateStore?.put(DECLINED_AT_KEY, System.currentTimeMillis().toString())
    }

    private fun declinedPeer(): String? {
        val store = stateStore ?: return null
        val peer = store.get(DECLINED_PEER_KEY) ?: return null
        val at = store.get(DECLINED_AT_KEY)?.toLongOrNull() ?: return null
        if (System.currentTimeMillis() - at > DECLINE_VALIDITY_MS) {
            store.remove(DECLINED_PEER_KEY)
            store.remove(DECLINED_AT_KEY)
            return null
        }
        return peer
    }

    /**
     * Decline from the shade (CallActionReceiver). After process death this
     * process owns no SIP dialog, so the decline is recorded durably and the
     * engine's re-INVITE for the same peer is rejected on re-registration
     * instead of ringing again.
     */
    fun onCallDeclinedFromShade(peer: String?) {
        onCallDeclined()
        if (peer != null) persistDeclined(peer)
    }

    private fun onSignInState(state: SignInState) {
        if (state.success) {
            credentialsPendingVerification = false
            cancelRetry()
            startEngine(force = false)
            KeepAliveService.start(context)
            // Publish/top up the E2EE key bundle (ADR-0015 §4); a failed
            // attempt simply retries on the next sign-in.
            repository.publishE2eeKeys()
            return
        }
        val error = state.error ?: return
        if (!credentialStore.hasCredentials()) return
        stopEngine()
        val rejected = credentialsPendingVerification ||
            error == SignInError.AUTHENTICATION || error == SignInError.IDENTITY
        credentialsPendingVerification = false
        when {
            rejected -> {
                credentialStore.clear()
                KeepAliveService.stop(context)
            }
            error == SignInError.NETWORK || error == SignInError.SERVER -> scheduleRetry()
        }
    }

    private fun onCallEvent(event: CallEvent) {
        when (event) {
            CallEvent.Registered -> _registrationFailed.value = false
            CallEvent.RegistrationFailed -> _registrationFailed.value = true
            is CallEvent.IncomingCall -> {
                // A decline recorded from the shade survives process death:
                // reject the re-INVITE silently instead of ringing again.
                if (event.remoteUser == declinedPeer()) {
                    engine.reject()
                    AppNotifier.cancelIncomingCall(context)
                    return
                }
                awaitingIncomingPeer = event.remoteUser
                if (!appVisible) showIncomingCall(event.remoteUser, event.withVideo)
            }
            is CallEvent.CallConnected -> {
                val calledBack = awaitingIncomingPeer
                awaitingIncomingPeer = null
                AppNotifier.cancelIncomingCall(context)
                // A connected call (typically calling the person back) makes the
                // missed-call entry obsolete.
                if (calledBack == null || event.remoteUser == lastMissedPeer) {
                    lastMissedPeer = null
                    AppNotifier.cancelMissedCallNotification(context)
                }
                runCatching { CallForegroundService.start(context, event.remoteUser) }
            }
            is CallEvent.CallEnded, is CallEvent.CallFailed -> {
                AppNotifier.cancelIncomingCall(context)
                awaitingIncomingPeer?.let { peer ->
                    lastMissedPeer = peer
                    AppNotifier.notifyMissedCall(context, peer, displayNameOf(peer))
                }
                awaitingIncomingPeer = null
                CallForegroundService.stop(context)
            }
            is CallEvent.OutgoingRinging -> Unit
        }
    }

    private fun onIncomingMessage(message: IncomingMessage) {
        if (repository.isActiveConversation(message.peer)) return
        // Muted conversations (Phase 18) keep their unread badge but raise
        // no notification, mirroring WhatsApp's mute semantics.
        if (repository.isMuted(message.peer)) return
        val lines = recentMessages.getOrPut(message.peer) { ArrayDeque() }
        lines.addLast(message)
        while (lines.size > MAX_NOTIFICATION_LINES) lines.removeFirst()
        // Group messages (Phase 19) announce the group's name and carry the
        // sender in each line's person; pairwise keeps the peer's name.
        val isGroup = message.groupId != null
        val displayPeer = if (isGroup) {
            repository.groups.value.firstOrNull { it.id == message.peer }?.name ?: message.peer
        } else {
            displayNameOf(message.peer)
        }
        AppNotifier.notifyConversation(
            context = context,
            peer = message.peer,
            displayPeer = displayPeer,
            senderNames = if (isGroup) { sender -> displayNameOf(sender) } else null,
            messages = lines.map { Triple(it.sender, it.content, it.createdAtEpochMs) },
            unreadCount = repository.unread.value[message.peer] ?: lines.size,
        )
    }

    private fun updateActiveConversation() {
        val active = visibleChat.takeIf { appVisible }
        repository.setActiveConversation(active)
        if (active != null) {
            recentMessages.remove(active)
            AppNotifier.cancelConversation(context, active)
            // Opening the chat the user missed the call from reads as "seen":
            // leave the stale missed-call entry in the shade (M-2).
            if (active == lastMissedPeer) {
                lastMissedPeer = null
                AppNotifier.cancelMissedCallNotification(context)
            }
        }
    }

    /**
     * Another device of this account marked the conversation read (Phase
     * 13): drop this device's notification and buffered lines so the shade
     * matches what the user has already seen elsewhere.
     */
    private fun onReadElsewhere(peer: String) {
        if (repository.isActiveConversation(peer)) return
        recentMessages.remove(peer)
        AppNotifier.cancelConversation(context, peer)
    }

    private fun showIncomingCall(peer: String, withVideo: Boolean = false) {
        AppNotifier.notifyIncomingCall(context, peer, displayNameOf(peer), withVideo)
    }

    // ── Group calls (Phase 20, ADR-0014) ────────────────────────────────────

    /**
     * A member started a group call. Busy devices (any ongoing or ringing
     * call) auto-decline silently — the existing one-call policy (ADR-0006);
     * everyone else rings through the notification (the UI ring comes from
     * the ViewModel's navigation on the same flow).
     */
    private fun onGroupCallRing(invite: RealtimeEvent.GroupCallInvite) {
        if (engine.state.value.state != CallState.IDLE) return
        val group = repository.groups.value.firstOrNull { it.id == invite.groupId }
        val display = group?.name ?: invite.groupId
        _groupCallRing.value = invite
        if (!appVisible) {
            AppNotifier.notifyGroupCall(context, invite.groupId, display, invite.starter, invite.withVideo)
        }
    }

    /** The user answered in the UI: the ring is over. */
    fun onGroupCallAnswered() {
        _groupCallRing.value = null
        AppNotifier.cancelIncomingCall(context)
    }

    /** The user dismissed the ring from the banner; keep the notification consistent. */
    fun dismissGroupCallRing(bridgeId: String) {
        if (_groupCallRing.value?.bridgeId == bridgeId) {
            _groupCallRing.value = null
            AppNotifier.cancelIncomingCall(context)
        }
    }

    /**
     * Preview/test seeding (Phase 20): sets the ringing invite directly so
     * screenshots render the banner without any network or SIP involvement.
     */
    fun seedGroupCallRing(invite: RealtimeEvent.GroupCallInvite?) {
        _groupCallRing.value = invite
    }

    /**
     * Someone answered (stop ringing), left, or the call ended: the ring is
     * over on every device. `joined` with me as joiner is handled by
     * [onGroupCallAnswered].
     */
    private fun onGroupCallState(event: RealtimeEvent.GroupCallState) {
        if (_groupCallRing.value?.bridgeId != event.bridgeId) return
        if (event.state == "joined" && event.by == repository.account.value.me?.username) return
        _groupCallRing.value = null
        AppNotifier.cancelIncomingCall(context)
    }

    /**
     * Starts SIP registration against the registrar implied by the stored base
     * URL: an https server registers over TLS on 5061, an http server over UDP
     * on 5060. Provisioning supplies separate API and SIP credentials.
     */
    private fun startEngine(force: Boolean) {
        val serverUrl = credentialStore.serverUrl() ?: return
        val username = credentialStore.username() ?: return
        val secret = credentialStore.sipSecret() ?: return
        val target = deriveSipTarget(serverUrl) ?: return
        val config = EngineConfig(
            serverHost = target.host,
            serverPort = target.port,
            username = username,
            sipSecret = secret,
            transport = if (target.secure) EngineConfig.Transport.TLS else EngineConfig.Transport.UDP,
        )
        if (!force && config == engineConfig) return
        stopEngine()
        _registrationFailed.value = false
        try {
            engine.start(config)
            engineConfig = config
        } catch (_: IllegalArgumentException) {
            _registrationFailed.value = true
        } catch (_: IllegalStateException) {
            _registrationFailed.value = true
        }
    }

    private fun stopEngine() {
        engine.stop()
        engineConfig = null
    }

    private fun scheduleRetry() {
        retryJob?.cancel()
        val delayMs = RETRY_BASE_MS shl retryAttempts.coerceAtMost(RETRY_MAX_SHIFT)
        retryAttempts++
        retryJob = scope.launch {
            delay(delayMs)
            resume()
        }
    }

    private fun cancelRetry() {
        retryJob?.cancel()
        retryJob = null
        retryAttempts = 0
    }

    private fun displayNameOf(username: String): String =
        repository.contacts.value.contacts.firstOrNull { it.username == username }
            ?.displayName
            ?.takeIf { it.isNotBlank() }
            ?: username

    private companion object {
        const val DECLINED_PEER_KEY = "declined_call_peer"
        const val DECLINED_AT_KEY = "declined_call_at"
        /** A recorded decline stops matching re-INVITEs for ten minutes. */
        const val DECLINE_VALIDITY_MS = 10 * 60 * 1000L
        const val MAX_NOTIFICATION_LINES = 6
        const val RETRY_BASE_MS = 15_000L
        const val RETRY_MAX_SHIFT = 4
    }
}
