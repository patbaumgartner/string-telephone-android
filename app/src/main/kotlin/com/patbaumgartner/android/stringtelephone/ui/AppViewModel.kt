package com.patbaumgartner.android.stringtelephone.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.patbaumgartner.android.stringtelephone.BuildConfig
import com.patbaumgartner.android.stringtelephone.call.AudioRoute
import com.patbaumgartner.android.stringtelephone.call.CallEngine
import com.patbaumgartner.android.stringtelephone.call.CallEvent
import com.patbaumgartner.android.stringtelephone.call.CallFailure
import com.patbaumgartner.android.stringtelephone.call.CallForegroundService
import com.patbaumgartner.android.stringtelephone.call.CallSessionInfo
import com.patbaumgartner.android.stringtelephone.chat.ChatMessage
import com.patbaumgartner.android.stringtelephone.chat.ImageDownscale
import com.patbaumgartner.android.stringtelephone.core.CallState
import com.patbaumgartner.android.stringtelephone.core.ContactDto
import com.patbaumgartner.android.stringtelephone.core.ConversationStateDto
import com.patbaumgartner.android.stringtelephone.core.GroupCallDto
import com.patbaumgartner.android.stringtelephone.core.GroupDto
import com.patbaumgartner.android.stringtelephone.core.RealtimeEvent
import com.patbaumgartner.android.stringtelephone.core.ServerUrlValidation
import com.patbaumgartner.android.stringtelephone.core.validateServerUrl
import com.patbaumgartner.android.stringtelephone.data.AccountState
import com.patbaumgartner.android.stringtelephone.data.ContactsState
import com.patbaumgartner.android.stringtelephone.data.SignInState
import com.patbaumgartner.android.stringtelephone.data.SignInError
import com.patbaumgartner.android.stringtelephone.data.StringTelephoneRepository
import com.patbaumgartner.android.stringtelephone.di.AppContainer
import com.patbaumgartner.android.stringtelephone.notify.IncomingCallAccess
import com.patbaumgartner.android.stringtelephone.voice.MediaPlayerVoicePlayer
import com.patbaumgartner.android.stringtelephone.voice.MediaRecorderVoiceRecorder
import com.patbaumgartner.android.stringtelephone.voice.PlaybackSpeed
import com.patbaumgartner.android.stringtelephone.voice.VoicePlayer
import com.patbaumgartner.android.stringtelephone.voice.VoicePlayerState
import com.patbaumgartner.android.stringtelephone.voice.VoiceRecording
import com.patbaumgartner.android.stringtelephone.voice.VoiceRecordingState
import com.patbaumgartner.android.stringtelephone.voice.VoiceRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Which screen is showing; navigation is a plain sealed list, not Navigation-Compose. */
sealed interface AppScreen {
    data object Onboarding : AppScreen
    data object Contacts : AppScreen
    data object Groups : AppScreen
    data class Chat(val peer: String) : AppScreen
    data class GroupChat(val groupId: String) : AppScreen
    data class GroupDetail(val groupId: String) : AppScreen
    data class Call(val peer: String, val incoming: Boolean) : AppScreen
    data object Settings : AppScreen
}

/**
 * Single ViewModel owning navigation state and user actions, following the
 * reference project's one-ViewModel convention. Screens take (state, this).
 */
class AppViewModel(
    private val container: AppContainer,
) : ViewModel() {

    private val repository = container.repository
    private val engine = container.callEngine
    private val session = container.session

    var serverUrlInput by mutableStateOf(BuildConfig.DEV_SERVER_URL)
        private set
    var usernameInput by mutableStateOf(BuildConfig.DEV_USERNAME)
        private set
    var passwordInput by mutableStateOf(BuildConfig.DEV_PASSWORD)
        private set
    var sipSecretInput by mutableStateOf(BuildConfig.DEV_SIP_SECRET)
        private set
    var chatInput by mutableStateOf("")
        private set
    var callRegistrationFailed by mutableStateOf(false)
        private set

    /** Whether Android lets a ringing call open the app; refreshed whenever the UI resumes. */
    var incomingCallAccess by mutableStateOf(IncomingCallAccess.READY)
        private set

    fun updateIncomingCallAccess(access: IncomingCallAccess) {
        incomingCallAccess = access
    }

    /** Whether the closed app is exempt from Doze; refreshed whenever the UI resumes. */
    var batteryExempt by mutableStateOf(true)
        private set

    fun updateBatteryExempt(exempt: Boolean) {
        batteryExempt = exempt
    }

    /** Set when the user tapped Answer in the notification; the UI runs the microphone gate. */
    var pendingAnswer by mutableStateOf(false)
    /** An Answer tap that landed before the engine knew about the ring (M-6). */
    private var deferredAnswer = false
    /** A notification tap the fresh process dropped while sign-in restored. */
    private var deferredLaunchAction: Triple<String, String?, Boolean>? = null
        private set

    /**
     * Set when the user tapped Answer on a group-call notification (Phase
     * 20): the group chat screen shows the join surface and runs the
     * microphone gate, then dials the bridge.
     */
    var pendingGroupAnswer by mutableStateOf(false)
        private set

    fun consumePendingGroupAnswer() {
        pendingGroupAnswer = false
    }

    /**
     * The message the user is replying to (ADR-0011, Phase 9); shown as a
     * banner above the composer and cleared when the reply is sent or dismissed.
     */
    private val _replyingTo = MutableStateFlow<ChatMessage?>(null)
    val replyingTo: StateFlow<ChatMessage?> = _replyingTo.asStateFlow()

    /**
     * The message being edited (Phase 17); null when no edit is in progress.
     * The compose box switches to edit mode: prefilled with the original
     * content, sending applies the edit instead of a new message.
     */
    private val _editingMessage = MutableStateFlow<ChatMessage?>(null)
    val editingMessage: StateFlow<ChatMessage?> = _editingMessage.asStateFlow()

    fun messagesFor(peer: String): StateFlow<List<ChatMessage>> = repository.chatFlow(peer)

    // ── In-chat search (Phase 16) ────────────────────────────────────────────

    private val _searchResults = MutableStateFlow<List<ChatMessage>>(emptyList())

    /** Newest-first search results for the open chat; empty until a search ran. */
    val searchResults: StateFlow<List<ChatMessage>> = _searchResults.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching.asStateFlow()

    private var searchJob: Job? = null

    /** Runs an in-chat search (Phase 16); a newer query cancels the older one. */
    fun searchInChat(peer: String, query: String) {
        _searchQuery.value = query
        searchJob?.cancel()
        if (query.isBlank()) {
            _searchResults.value = emptyList()
            _searching.value = false
            return
        }
        _searching.value = true
        searchJob = viewModelScope.launch {
            _searchResults.value = repository.search(peer, query)
            _searching.value = false
        }
    }

    /** Closes the in-chat search; query and results reset (Phase 16). */
    fun closeSearch() {
        searchJob?.cancel()
        _searchQuery.value = ""
        _searchResults.value = emptyList()
        _searching.value = false
    }

    // ── E2EE (ADR-0015, Phase 22) ───────────────────────────────────────────

    /** True in production (engine wired); false in previews/tests, so those UIs stay unchanged. */
    fun e2eeActive(): Boolean = repository.e2eeActive

    /** Peers whose identity key changed since it was last trusted; the chat shows a banner until acknowledged. */
    fun identityWarnings(): StateFlow<Set<String>> = repository.identityWarnings

    /** The 60-digit safety number with [peer], or null while no session exists yet (ADR-0015 §3). */
    fun e2eeSafetyNumber(peer: String): String? = repository.e2eeSafetyNumber(peer)

    /** Acknowledges the identity-change warning for [peer] after the user compared safety numbers. */
    fun acknowledgeIdentityChange(peer: String) = repository.acknowledgeIdentityChange(peer)

    /** Why the last outgoing call failed; the call screen explains it before returning. */
    var callFailure by mutableStateOf<CallFailure?>(null)
        private set
    private var failureDismissJob: Job? = null
    private var typingDebounceJob: Job? = null

    private val _screen = MutableStateFlow(currentStartScreen())
    val screen: StateFlow<AppScreen> = _screen.asStateFlow()

    private val _callState = MutableStateFlow(CallSessionInfo(remoteUser = "", state = CallState.IDLE))
    val callState: StateFlow<CallSessionInfo> = _callState.asStateFlow()

    // ── Group calls (Phase 20, ADR-0014) ────────────────────────────────────

    /**
     * The group call currently ringing on this device, or null. Navigation
     * is the ViewModel's job; the notification lives in the session layer.
     */
    val groupCallRing: StateFlow<RealtimeEvent.GroupCallInvite?> = session.groupCallRing

    /**
     * The group call this device is on, or the last one: keyed by bridge id
     * so the call screen can show the group while the SIP peer is the bridge.
     */
    var activeGroupCall by mutableStateOf<GroupCallDto?>(null)
        private set
    private var joinedGroupCallBridge: String? = null

    /** Joins a running call: dial the bridge, then record the join only once connected. */
    fun joinGroupCall(invite: RealtimeEvent.GroupCallInvite) {
        if (engine.state.value.state in ONGOING_CALL_STATES) return
        session.onGroupCallAnswered()
        activeGroupCall = GroupCallDto(
            bridgeId = invite.bridgeId,
            groupId = invite.groupId,
            starter = invite.starter,
            withVideo = invite.withVideo,
            startedAt = System.currentTimeMillis(),
        )
        // Navigate first, like startCall: a failing dial must find the screen.
        _screen.value = AppScreen.Call(invite.bridgeId, incoming = false)
        joinedGroupCallBridge = null
        engine.call(remoteUser = invite.bridgeId, withVideo = invite.withVideo)
        if (callFailure == null && engine.state.value.state == CallState.OUTGOING) startCallService(invite.bridgeId)
    }

    /** Starts (or joins-in-place) the group's call from the group chat screen. */
    fun startGroupCall(groupId: String, withVideo: Boolean) {
        if (engine.state.value.state in ONGOING_CALL_STATES) return
        repository.startGroupCall(groupId, withVideo) { call ->
            if (call == null) return@startGroupCall
            activeGroupCall = call
            joinedGroupCallBridge = null
            _screen.value = AppScreen.Call(call.bridgeId, incoming = false)
            engine.call(remoteUser = call.bridgeId, withVideo = withVideo)
            if (callFailure == null && engine.state.value.state == CallState.OUTGOING) startCallService(call.bridgeId)
        }
    }

    /** Group-call ended (or ringing stopped): clear the call surface state. */
    fun onGroupCallState(event: RealtimeEvent.GroupCallState) {
        val active = activeGroupCall ?: return
        if (event.bridgeId != active.bridgeId) return
        if (event.state == "ended") leaveActiveGroupCall()
    }

    private fun joinConnectedGroupCall(remoteUser: String) {
        val active = activeGroupCall ?: return
        if (active.bridgeId != remoteUser || joinedGroupCallBridge == remoteUser) return
        joinedGroupCallBridge = remoteUser
        repository.joinGroupCall(active.groupId, active.bridgeId)
    }

    private fun leaveActiveGroupCall() {
        val active = activeGroupCall ?: return
        activeGroupCall = null
        joinedGroupCallBridge = null
        repository.leaveGroupCall(active.groupId, active.bridgeId, container.credentialStore.apiToken())
    }

    /** The banner observes the ring; the session keeps the notification. */
    fun activeGroupCallState(): StateFlow<RealtimeEvent.GroupCallInvite?> = session.groupCallRing

    /** The user dismissed the ring from the banner; stop it here (state fan-out re-checks). */
    fun dismissGroupCallRing(ring: RealtimeEvent.GroupCallInvite) {
        session.dismissGroupCallRing(ring.bridgeId)
    }

    init {
        session.start()
        viewModelScope.launch {
            engine.events.collect { event -> onCallEvent(event) }
        }
        viewModelScope.launch {
            engine.state.collect { info -> _callState.value = info }
        }
        viewModelScope.launch {
            session.registrationFailed.collect { callRegistrationFailed = it }
        }
        viewModelScope.launch {
            repository.groupCallState.collect { onGroupCallState(it) }
        }
        viewModelScope.launch {
            _screen.collect { screen ->
                val chatPeer = when (screen) {
                    is AppScreen.Chat -> screen.peer
                    is AppScreen.GroupChat -> screen.groupId
                    else -> null
                }
                session.onChatShown(chatPeer)
            }
        }
        viewModelScope.launch {
            repository.signIn.collect { state ->
                if (state.success) {
                    if (_screen.value == AppScreen.Onboarding) _screen.value = currentStartScreen()
                } else if (state.error != null) {
                    _screen.value = AppScreen.Onboarding
                }
            }
        }
        if (isSignedIn() && repository.account.value.me == null) {
            serverUrlInput = container.credentialStore.serverUrl().orEmpty()
            usernameInput = container.credentialStore.username().orEmpty()
            passwordInput = container.credentialStore.apiToken().orEmpty()
            sipSecretInput = container.credentialStore.sipSecret().orEmpty()
        }
        session.resume()
    }

    /** Navigation only; notifications, missed calls and the call service live in the session. */
    private fun onCallEvent(event: CallEvent) {
        when (event) {
            is CallEvent.IncomingCall -> {
                clearCallFailure()
                _screen.value = AppScreen.Call(event.remoteUser, incoming = true)
                // An Answer tapped while the engine booted (M-6): apply it to
                // this ring instead of leaving the user staring at the banner.
                if (deferredAnswer) {
                    deferredAnswer = false
                    pendingAnswer = true
                }
            }
            is CallEvent.CallConnected -> joinConnectedGroupCall(event.remoteUser)
            is CallEvent.CallFailed -> {
                pendingAnswer = false
                deferredAnswer = false
                deferredLaunchAction = null
                val screen = _screen.value
                if (screen is AppScreen.Call && !screen.incoming) {
                    showCallFailure(event.failure)
                } else if (screen is AppScreen.Call) {
                    _screen.value = AppScreen.Contacts
                }
                leaveActiveGroupCall()
            }
            is CallEvent.CallEnded -> {
                pendingAnswer = false
                deferredAnswer = false
                deferredLaunchAction = null
                clearCallFailure()
                leaveActiveGroupCall()
                if (_screen.value is AppScreen.Call) _screen.value = AppScreen.Contacts
            }
            is CallEvent.Registered -> {
                // The session restore finished (fresh process): replay a
                // notification tap that arrived before the engine knew anything.
                val deferred = deferredLaunchAction ?: return
                deferredLaunchAction = null
                handleLaunchAction(deferred.first, deferred.second, deferred.third)
            }
            else -> Unit
        }
    }

    private fun showCallFailure(failure: CallFailure) {
        callFailure = failure
        failureDismissJob?.cancel()
        failureDismissJob = viewModelScope.launch {
            delay(CALL_FAILURE_VISIBLE_MS)
            dismissCallFailure()
        }
    }

    private fun clearCallFailure() {
        failureDismissJob?.cancel()
        failureDismissJob = null
        callFailure = null
    }

    /** Leaves the failed call screen now instead of waiting for it to close itself. */
    fun dismissCallFailure() {
        val wasShowing = callFailure != null
        clearCallFailure()
        if (wasShowing && _screen.value is AppScreen.Call) _screen.value = AppScreen.Contacts
    }

    /** Applies a notification tap delivered to [MainActivity]. */
    fun handleLaunchAction(action: String?, peer: String?, isGroup: Boolean = false) {
        if (!repository.signIn.value.success) {
            // Fresh process (M-6): the session restore has not landed yet, and
            // dropping the tap would strand an Answer behind the dead process.
            // Contacts is safe to drop — it is the default screen anyway.
            if (action != null && action != MainActivity.ACTION_OPEN_CONTACTS) {
                deferredLaunchAction = Triple(action, peer, isGroup)
            }
            return
        }
        when (action) {
            MainActivity.ACTION_SHOW_CALL, MainActivity.ACTION_ANSWER_CALL -> {
                // Group calls (Phase 20): the ring carries the group id; the
                // invite flow navigates to the group chat where Answer lives.
                val ring = session.groupCallRing.value
                if (isGroup && ring != null) {
                    openGroupChat(ring.groupId)
                    if (action == MainActivity.ACTION_ANSWER_CALL) pendingGroupAnswer = true
                    return
                }
                val call = engine.state.value
                if (call.state in ONGOING_CALL_STATES) {
                    val ringing = call.state == CallState.RINGING
                    _screen.value = AppScreen.Call(call.remoteUser, incoming = ringing)
                    if (ringing && action == MainActivity.ACTION_ANSWER_CALL) pendingAnswer = true
                } else if (action == MainActivity.ACTION_ANSWER_CALL) {
                    // Engine still booting (REGISTER in flight): answer the
                    // re-INVITE once it lands (see onCallEvent IncomingCall).
                    deferredAnswer = true
                }
            }
            MainActivity.ACTION_OPEN_CHAT -> if (!peer.isNullOrBlank()) {
                if (isGroup) openGroupChat(peer) else openChat(peer)
            }
            MainActivity.ACTION_OPEN_CONTACTS -> if (_screen.value !is AppScreen.Call) {
                _screen.value = AppScreen.Contacts
            }
        }
    }

    fun consumePendingAnswer() {
        pendingAnswer = false
    }

    override fun onCleared() {
        session.onChatShown(null)
        super.onCleared()
    }

    fun onServerUrlChanged(value: String) {
        serverUrlInput = value
    }

    fun onUsernameChanged(value: String) {
        usernameInput = value
    }

    fun onPasswordChanged(value: String) {
        passwordInput = value
    }

    fun onSipSecretChanged(value: String) {
        sipSecretInput = value
    }

    fun onChatInputChanged(value: String) {
        chatInput = value
    }

    fun signIn() {
        if (repository.signIn.value.inProgress) return
        val urlValidation = validateServerUrl(serverUrlInput)
        if (urlValidation !is ServerUrlValidation.Valid) {
            repository.reportSignInError(SignInError.INVALID_URL)
            return
        }
        if (!urlValidation.secure && !BuildConfig.DEBUG) {
            repository.reportSignInError(SignInError.INSECURE_URL)
            return
        }
        if (usernameInput.isBlank() || passwordInput.isBlank() || sipSecretInput.isBlank()) {
            repository.reportSignInError(SignInError.MISSING_CREDENTIALS)
            return
        }
        container.credentialStore.save(
            serverUrl = urlValidation.normalized,
            username = usernameInput.trim(),
            apiToken = passwordInput,
            sipSecret = sipSecretInput,
        )
        session.signInWithNewCredentials(expectedUsername = usernameInput.trim())
    }

    /** True when the address currently typed is a cleartext http:// URL. */
    fun serverUrlIsInsecure(): Boolean =
        (validateServerUrl(serverUrlInput) as? ServerUrlValidation.Valid)?.secure == false

    fun signInState(): StateFlow<SignInState> = repository.signIn

    fun accountState(): StateFlow<AccountState> = repository.account

    fun contactsState(): StateFlow<ContactsState> = repository.contacts

    /** Per-peer newest message for the conversation-list previews (Phase 15). */
    fun previewsState(): StateFlow<Map<String, ChatMessage>> = repository.previews

    /** Local contact filtering for the conversation list search (Phase 15). */
    fun filterContacts(contacts: List<ContactDto>, query: String): List<ContactDto> =
        repository.filterContacts(contacts, query)

    /**
     * Phase 18 list rules: pinned float to the top, archived move to the
     * "Archived" section. Returns (visible, archived).
     */
    fun orderedContacts(contacts: List<ContactDto>): Pair<List<ContactDto>, List<ContactDto>> =
        repository.orderedContacts(contacts, conversationStates().value)

    fun isSignedIn(): Boolean = container.credentialStore.hasCredentials()

    fun signedInUsername(): String? = container.credentialStore.username()

    fun signedInDisplayName(): String? = repository.account.value.me?.displayName

    /** The signed-in username; reaction toggles need it to spot "my" chips. */
    fun meUsername(): String? = repository.account.value.me?.username

    /** Toggles the signed-in user's reaction on a message (ADR-0011, Phase 8). */
    fun toggleReaction(peer: String, message: ChatMessage, emoji: String) {
        repository.toggleReaction(peer, message, emoji)
    }

    /** Sets the message being replied to; shown as a quoted banner (ADR-0011, Phase 9). */
    fun setReplyingTo(message: ChatMessage?) {
        if (message != null) _editingMessage.value = null
        _replyingTo.value = message
    }

    /**
     * Enters edit mode (Phase 17): the compose box is prefilled with the
     * message's current content; sending applies the edit. Starting an edit
     * cancels an in-progress reply, mirroring the other direction.
     */
    fun startEditing(message: ChatMessage) {
        _replyingTo.value = null
        _editingMessage.value = message
        peerOfEditingDraft = null
        chatInput = message.content
    }

    /**
     * Enters edit mode for a message in [peer]'s conversation (Phase 17).
     * Remembers the peer so cancelling restores that conversation's draft.
     */
    fun startEditing(peer: String, message: ChatMessage) {
        peerOfEditingDraft = peer
        startEditing(message)
    }

    /** Peer whose draft the compose box restores after an edit; set by [startEditing]. */
    private var peerOfEditingDraft: String? = null

    /** Leaves edit mode without applying anything; the preserved draft returns. */
    fun cancelEditing() {
        _editingMessage.value = null
        peerOfEditingDraft?.let { peer -> chatInput = repository.chatDraftFlow(peer).value }
        peerOfEditingDraft = null
    }

    /** Clears the current reply target (ADR-0011, Phase 9). */
    fun clearReplyTo() {
        _replyingTo.value = null
    }

    /** Deletes a message for both sides (ADR-0011, Phase 10). */
    fun deleteMessage(peer: String, message: ChatMessage) {
        repository.deleteMessage(peer, message)
        // A pending reply to a deleted message makes no sense; drop the banner.
        if (_replyingTo.value?.clientKey == message.clientKey) _replyingTo.value = null
        if (_editingMessage.value?.clientKey == message.clientKey) _editingMessage.value = null
    }

    /** Hides a message on this device only (ADR-0011, Phase 10). */
    fun deleteForMe(peer: String, message: ChatMessage) {
        repository.deleteForMe(peer, message)
        if (_replyingTo.value?.clientKey == message.clientKey) _replyingTo.value = null
    }

    fun unreadState(): StateFlow<Map<String, Int>> = repository.unread

    /**
     * The signed-in user's pin/mute/archive state per peer (Phase 18),
     * synced from the server through the contacts refresh.
     */
    fun conversationStates(): StateFlow<Map<String, ConversationStateDto>> = repository.conversationStates

    /** Applies one flag change (Phase 18); null leaves a flag untouched. */
    fun updateConversationState(peer: String, pinned: Boolean?, muted: Boolean?, archived: Boolean?) {
        repository.updateConversationState(peer, pinned, muted, archived)
    }

    /** The username of the peer currently composing, or null when the indicator is hidden. */
    fun typingPeerState(): StateFlow<String?> = repository.typingPeer

    // ── Groups (Phase 19, ADR-0012) ─────────────────────────────────────────

    /** The signed-in user's groups for the group list screen. */
    fun groupsState(): StateFlow<List<GroupDto>> = repository.groups

    /** Composing members per group id, for the group chat's typing line. */
    fun groupTypingState(): StateFlow<Map<String, Set<String>>> = repository.groupTyping

    fun refreshGroupsSilently() {
        repository.refreshGroups()
    }

    fun createGroup(name: String, members: List<String>, onResult: (GroupDto?) -> Unit) {
        repository.createGroup(name, members, onResult)
    }

    fun renameGroup(groupId: String, name: String, onResult: (GroupDto?) -> Unit) {
        repository.renameGroup(groupId, name, onResult)
    }

    fun addGroupMember(groupId: String, username: String, onResult: (GroupDto?) -> Unit) {
        repository.addGroupMember(groupId, username, onResult)
    }

    fun removeGroupMember(groupId: String, username: String, onResult: (GroupDto?) -> Unit) {
        repository.removeGroupMember(groupId, username, onResult)
    }

    fun disbandGroup(groupId: String, onResult: (Boolean) -> Unit) {
        repository.disbandGroup(groupId, onResult)
    }

    /** Finds a group by id from the loaded list; null when absent. */
    fun groupById(groupId: String): GroupDto? = repository.groups.value.firstOrNull { it.id == groupId }

    /** Display name of a group member; contacts first, fallback to the username. */
    fun memberDisplayName(username: String, contacts: List<ContactDto>): String = displayNameOf(username, contacts)

    /**
     * Title on the call screen (Phase 20): a group call's SIP peer is the
     * bridge id, so the screen shows the group's name instead of `conf-…`.
     */
    fun callTitleOf(peer: String, contacts: List<ContactDto>): String =
        activeGroupCall?.takeIf { it.bridgeId == peer }
            ?.let { repository.groups.value.firstOrNull { g -> g.id == it.groupId }?.name }
            ?: displayNameOf(peer, contacts)

    fun buildInfo(): com.patbaumgartner.android.stringtelephone.di.BuildInfo = container.buildInfo

    fun displayNameOf(username: String, contacts: List<ContactDto>): String =
        contacts.firstOrNull { it.username == username }
            ?.displayName
            ?.takeIf { it.isNotBlank() }
            ?: username

    fun historyErrorFor(peer: String): StateFlow<Boolean> = repository.historyErrorFlow(peer)

    fun chatDraftFor(peer: String): StateFlow<String> = repository.chatDraftFlow(peer)

    fun onChatInputChanged(peer: String, value: String) {
        chatInput = value
        // While editing (Phase 17) the compose box holds the edit text, not
        // the draft: the draft stays preserved, and no typing signal goes to
        // the peer — an edit is not a new composition.
        if (_editingMessage.value != null) return
        repository.saveChatDraft(peer, value)
        // Debounce: fire only after 500 ms of no typing.
        typingDebounceJob?.cancel()
        typingDebounceJob = viewModelScope.launch {
            delay(TYPING_DEBOUNCE_MS)
            typingDebounceJob = null
            repository.notifyTyping()
        }
    }

    fun attachImage(peer: String, uri: android.net.Uri) {
        val context = container.context
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    container.context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                } ?: return@launch
                val scaled = withContext(Dispatchers.IO) {
                    ImageDownscale.downscale(bytes)
                }
                sendImage(peer, scaled, "image/jpeg", "image.jpg")
            } catch (_: Exception) {
            }
        }
    }

    // ── Voice messages (Phase 11) ────────────────────────────────────────────

    private val voiceRecorder: VoiceRecorder by lazy {
        val dir = java.io.File(container.context.cacheDir, "voice")
        dir.mkdirs()
        MediaRecorderVoiceRecorder(container.context, dir, viewModelScope)
    }

    private val voicePlayer: VoicePlayer by lazy {
        MediaPlayerVoicePlayer(container.context, viewModelScope)
    }

    val voiceRecordingState: StateFlow<VoiceRecordingState>
        get() = voiceRecorder.state

    val voicePlayerState: StateFlow<VoicePlayerState>
        get() = voicePlayer.state

    val voicePlaybackSpeed: StateFlow<PlaybackSpeed>
        get() = voicePlayer.currentSpeed

    /** Starts recording; hitting the cap finishes and sends through the same path as the send button. */
    fun startVoiceRecording(peer: String): Boolean = voiceRecorder.start { recording ->
        handleFinishedRecording(recording, peer = peer, groupId = null)
    }

    fun startGroupVoiceRecording(groupId: String): Boolean = voiceRecorder.start { recording ->
        handleFinishedRecording(recording, peer = null, groupId = groupId)
    }

    /**
     * Finishes the held recording and sends it as a VOICE message. The reply
     * banner (if any) quotes the finished message. A delivery failure leaves
     * a failed bubble the user can retry; an upload failure discards the
     * recording, the same way a failed image upload is discarded.
     */
    fun finishVoiceRecording(peer: String) {
        voiceRecorder.finish { recording -> handleFinishedRecording(recording, peer = peer, groupId = null) }
    }

    /** Aborts the in-progress recording (cancel gesture); safe when idle. */
    fun cancelVoiceRecording() {
        voiceRecorder.cancel()
    }

    // ── Voice playback (Phase 11) ────────────────────────────────────────────

    /** Plays the message's media through the authenticated media endpoint. */
    fun playVoiceMessage(message: ChatMessage) {
        val mediaId = message.mediaId ?: return
        val baseUrl = repository.apiBaseUrl() ?: return
        val token = repository.apiToken()
        voicePlayer.play(mediaId, "$baseUrl/v1/media/$mediaId", token)
    }

    fun pauseVoicePlayback() = voicePlayer.pause()
    fun resumeVoicePlayback() = voicePlayer.resume()
    fun seekVoicePlayback(positionMs: Int) = voicePlayer.seekTo(positionMs)
    fun cycleVoicePlaybackSpeed() = voicePlayer.cycleSpeed()
    fun stopVoicePlayback() = voicePlayer.stop()

    fun sendCurrent(peer: String) {
        val content = chatInput.trim()
        if (content.isEmpty()) return
        // Edit mode (Phase 17): apply the edit to the pending message instead
        // of sending a new one. Leaving edit mode restores the previous draft.
        val editing = _editingMessage.value
        if (editing != null) {
            val previousDraft = repository.chatDraftFlow(peer).value
            _editingMessage.value = null
            chatInput = previousDraft
            if (content != editing.content) {
                repository.editMessage(peer, editing, content)
            }
            return
        }
        chatInput = ""
        val replyToId = _replyingTo.value?.serverId
        _replyingTo.value = null
        typingDebounceJob?.cancel()
        typingDebounceJob = null
        repository.saveChatDraft(peer, "")
        repository.sendTyping(false)
        repository.send(peer, content, replyToId) { }
    }

    fun sendImage(peer: String, bytes: ByteArray, contentType: String, fileName: String) {
        viewModelScope.launch {
            try {
                val media = withContext(Dispatchers.IO) { repository.uploadMedia(peer, bytes, contentType, fileName) }
                repository.sendImage(peer, media.id, media.width, media.height) { }
            } catch (_: Exception) {
                // Failed uploads surface as failed text-less bubbles is handled by sendImage's deliver path.
            }
        }
    }

    /** Tapping a message that was not delivered sends it again. */
    fun retrySend(peer: String, message: ChatMessage) {
        repository.resend(peer, message)
    }

    fun openChat(peer: String) {
        chatInput = repository.chatDraftFlow(peer).value
        _replyingTo.value = null
        _screen.value = AppScreen.Chat(peer)
        repository.account.value.me?.let { me -> repository.loadHistory(peer, me.username) }
    }

    /** Opens a group conversation (Phase 19): history loads under the group id key. */
    fun openGroupChat(groupId: String) {
        chatInput = repository.chatDraftFlow(groupId).value
        _replyingTo.value = null
        _screen.value = AppScreen.GroupChat(groupId)
        repository.account.value.me?.let { me -> repository.loadGroupHistory(groupId, me.username) }
    }

    /** Opens the group detail screen (members, admin actions). */
    fun openGroupDetail(groupId: String) {
        _screen.value = AppScreen.GroupDetail(groupId)
    }

    /**
     * Marks the peer's messages as read (ADR-0010).
     *
     * Only the chat screen calls this, and only while the messages are on
     * screen. A notification, a background sync or a cursor catch-up must
     * never mark a message read.
     */
    fun mediaBaseUrl(): String? = repository.apiBaseUrl()
    fun mediaToken(): String? = repository.apiToken()

    fun markConversationRead(peer: String, upToMessageId: String?) {
        repository.markConversationRead(peer, upToMessageId)
    }

    /**
     * Marks the group's messages read (Phase 19): only the foreground group
     * chat screen calls this, mirroring the pairwise ADR-0010 rule.
     */
    fun markGroupConversationRead(groupId: String, upToMessageId: String?) {
        repository.markGroupConversationRead(groupId, upToMessageId)
    }

    /**
     * Attaches a picked image to a group chat (Phase 21): read, downscale and
     * send exactly like the pairwise [attachImage], but the upload is scoped
     * to the group so every member may fetch it.
     */
    fun attachGroupImage(groupId: String, uri: android.net.Uri) {
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    container.context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                } ?: return@launch
                val scaled = withContext(Dispatchers.IO) {
                    ImageDownscale.downscale(bytes)
                }
                sendGroupImage(groupId, scaled, "image/jpeg", "image.jpg")
            } catch (_: Exception) {
            }
        }
    }

    /** Uploads the image scoped to the group, then sends the IMAGE message. */
    fun sendGroupImage(groupId: String, bytes: ByteArray, contentType: String, fileName: String) {
        viewModelScope.launch {
            try {
                val media = withContext(Dispatchers.IO) { repository.uploadGroupMedia(groupId, bytes, contentType, fileName) }
                repository.sendGroupImage(groupId, media.id, media.width, media.height) { }
            } catch (_: Exception) {
                // A failed upload discards the image, same as the pairwise path.
            }
        }
    }

    /**
     * Finishes the held recording and sends it as a group VOICE message
     * (Phase 21): the group twin of [finishVoiceRecording].
     */
    fun finishGroupVoiceRecording(groupId: String) {
        voiceRecorder.finish { recording -> handleFinishedRecording(recording, peer = null, groupId = groupId) }
    }

    private fun handleFinishedRecording(recording: VoiceRecording?, peer: String?, groupId: String?) {
        val replyToId = _replyingTo.value?.serverId
        _replyingTo.value = null
        if (recording == null) return
        viewModelScope.launch {
            withContext(Dispatchers.Main) {
                if (peer != null) {
                    repository.sendVoiceRecording(
                        peer, recording.bytes, recording.contentType, recording.fileName,
                        recording.durationMs, recording.waveform, replyToId,
                    ) { }
                } else if (groupId != null) {
                    repository.sendGroupVoiceRecording(
                        groupId, recording.bytes, recording.contentType, recording.fileName,
                        recording.durationMs, recording.waveform, replyToId,
                    ) { }
                }
            }
        }
    }

    /** Group message send (Phase 19): the composer path mirrors [sendMessage]. */
    fun sendGroupMessage(groupId: String, content: String) {
        val text = content.trim()
        if (text.isEmpty()) return
        val replyTo = _replyingTo.value
        val replyToId = replyTo?.serverId
        chatInput = ""
        repository.saveChatDraft(groupId, "")
        _replyingTo.value = null
        repository.sendGroupTypingStop(groupId)
        repository.sendGroup(groupId, text, replyToId) { }
    }

    /** Group typing signal (Phase 19): debounced like the pairwise composer. */
    fun onGroupChatInputChanged(groupId: String, value: String) {
        chatInput = value
        if (_editingMessage.value != null) return
        repository.saveChatDraft(groupId, value)
        typingDebounceJob?.cancel()
        typingDebounceJob = viewModelScope.launch {
            delay(TYPING_DEBOUNCE_MS)
            typingDebounceJob = null
            repository.notifyGroupTyping(groupId)
        }
    }

    /** Long-press actions on a group message (Phase 19). */
    fun toggleGroupReaction(groupId: String, message: ChatMessage, emoji: String) {
        repository.toggleGroupReaction(groupId, message, emoji)
    }

    fun deleteGroupMessage(groupId: String, message: ChatMessage) {
        repository.deleteGroupMessage(groupId, message)
        if (_replyingTo.value?.clientKey == message.clientKey) _replyingTo.value = null
    }

    fun backFromGroupDetail() {
        _screen.value = AppScreen.Contacts
    }

    fun backToContacts() {
        _screen.value = AppScreen.Contacts
    }

    fun openSettings() {
        _screen.value = AppScreen.Settings
    }

    /** Opens the group list (Phase 19); the list refreshes on entry. */
    fun openGroups() {
        repository.refreshGroups()
        _screen.value = AppScreen.Groups
    }

    fun refreshContactsSilently() {
        repository.refreshContacts()
    }

    fun retryCallRegistration() {
        callRegistrationFailed = false
        session.restartEngine()
    }

    /** Callers run the microphone permission gate first; the call service needs a visible app. */
    fun startCall(peer: String, withVideo: Boolean = false) {
        clearCallFailure()
        // Navigate first: a call that fails synchronously must find the call screen to explain itself.
        _screen.value = AppScreen.Call(peer, incoming = false)
        engine.call(remoteUser = peer, withVideo = withVideo)
        if (callFailure == null && engine.state.value.state == CallState.OUTGOING) startCallService(peer)
    }

    fun acceptCall(withVideo: Boolean = false) {
        pendingAnswer = false
        engine.accept(withVideo = withVideo)
        startCallService(_callState.value.remoteUser)
    }

    /** Camera on/off mid-call; the engine keeps the peer visible when the camera stops. */
    fun setVideoEnabled(enabled: Boolean) {
        engine.setVideoEnabled(enabled)
    }

    fun switchCamera() {
        engine.switchCamera()
    }

    /**
     * The app left the foreground: drop video, keep audio. Called from
     * MainActivity.onStop because a backgrounded app gets no camera frames.
     */
    fun onCallScreenHidden() {
        engine.releaseVideo()
    }

    /** The call screen hands its native surfaces to the engine and clears them on dispose. */
    fun attachVideoSurfaces(remote: Any?, preview: Any?) {
        engine.attachVideoSurfaces(remote, preview)
    }

    fun rejectCall() {
        session.onCallDeclined()
        engine.reject()
    }

    fun hangUp() {
        if (callFailure != null) {
            dismissCallFailure()
            return
        }
        if (_callState.value.state == CallState.RINGING) session.onCallDeclined()
        // A group call's SIP leg hangs up like any call; the leave record
        // tells the server so the bridge can end on the last member.
        leaveActiveGroupCall()
        engine.hangUp()
    }

    private fun startCallService(peer: String) {
        runCatching { CallForegroundService.start(container.context, peer) }
    }

    fun toggleMute() {
        engine.setMute(!_callState.value.muted)
    }

    fun setAudioRoute(route: AudioRoute) {
        engine.setAudioRoute(route)
    }

    fun logout() {
        leaveActiveGroupCall()
        session.signOut()
        serverUrlInput = ""
        usernameInput = ""
        passwordInput = ""
        sipSecretInput = ""
        chatInput = ""
        _replyingTo.value = null
        callRegistrationFailed = false
        pendingAnswer = false
        _screen.value = AppScreen.Onboarding
    }

    fun clearLocalData() {
        logout()
    }

    /** A UI opened during a call (e.g. from the incoming-call notification) lands on the call. */
    private fun currentStartScreen(): AppScreen {
        if (!repository.signIn.value.success) return AppScreen.Onboarding
        val call = engine.state.value
        return if (call.state in ONGOING_CALL_STATES) {
            AppScreen.Call(call.remoteUser, incoming = call.state == CallState.RINGING)
        } else {
            AppScreen.Contacts
        }
    }

    companion object {
        private val ONGOING_CALL_STATES = setOf(CallState.RINGING, CallState.OUTGOING, CallState.ACTIVE)
        internal const val CALL_FAILURE_VISIBLE_MS = 4_000L
        internal const val TYPING_DEBOUNCE_MS = 500L

        fun factory(context: android.content.Context) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val app = context.applicationContext as com.patbaumgartner.android.stringtelephone.StringTelephoneApp
                return AppViewModel(app.container) as T
            }
        }
    }
}
