package com.patbaumgartner.android.stringtelephone.chat

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Local delivery state of a message the user sent (ADR-0010). `PENDING` is
 * the optimistic state, `SENT` means the server stored it, `READ` means the
 * recipient read it in the conversation. `DELIVERED` is reserved for a future
 * durable delivery signal and is never produced today.
 */
enum class SendState { PENDING, SENT, READ, FAILED }

data class ChatMessage(
    val serverId: String?,
    val clientKey: String,
    val fromMe: Boolean,
    /** Username of the author (Phase 19): pairwise derives it from fromMe, groups render it. */
    val sender: String = "",
    val content: String,
    val sentAtEpochMs: Long,
    val state: SendState,
    /** Server-assigned read timestamp for messages the peer read; null while unread. */
    val readAtEpochMs: Long? = null,
    /** Message kind: TEXT (default), IMAGE or VOICE. */
    val type: String = "TEXT",
    /** Media id referenced by an IMAGE or VOICE message. */
    val mediaId: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    /** Reactions on this message (ADR-0011, Phase 8): one per author, keyed by username. */
    val reactions: Map<String, String> = emptyMap(),
    /** Message this one replies to; null when not a reply (ADR-0011, Phase 9). */
    val replyToId: String? = null,
    /** Tombstone (ADR-0011, Phase 10): non-null once deleted for both sides. */
    val deletedAtEpochMs: Long? = null,
    /** Who deleted the message; null while it exists. */
    val deletedBy: String? = null,
    /** Voice message duration in milliseconds (Phase 11); null for non-voice messages. */
    val durationMs: Int? = null,
    /** Comma-separated waveform amplitudes 0-100 (Phase 11); null for non-voice messages. */
    val waveform: String? = null,
    /** Epoch ms at which the author last edited the message (Phase 17); null when never edited. */
    val editedAtEpochMs: Long? = null,
    /** Group conversation this message belongs to (Phase 19); null for pairwise. */
    val groupId: String? = null,
    /** How many members read this group message (Phase 19); null for pairwise. */
    val readCount: Int? = null,
    /** Which members have read this group message, for the detail's "who read" (Phase 19). */
    val readBy: Set<String> = emptySet(),
) {
    /** True when deleted for both sides; the bubble renders a placeholder. */
    val deleted: Boolean get() = deletedAtEpochMs != null

    /**
     * True when the user may edit this message (Phase 17): only the author,
     * only text, never a tombstone. The server re-checks everything; this
     * only gates the UI affordance.
     */
    val canEdit: Boolean
        get() = fromMe && type == "TEXT" && !deleted

    companion object {
        fun fromServer(m: com.patbaumgartner.android.stringtelephone.network.MessageResult, myUsername: String): ChatMessage = ChatMessage(
            serverId = m.id,
            clientKey = m.clientKey,
            fromMe = m.sender == myUsername,
            sender = m.sender,
            content = m.content,
            sentAtEpochMs = m.createdAt,
            state = if (m.readAt != null) SendState.READ else SendState.SENT,
            readAtEpochMs = m.readAt,
            type = m.type,
            mediaId = m.mediaId,
            width = m.width,
            height = m.height,
            reactions = m.reactions.associate { it.authorUsername to it.emoji },
            replyToId = m.replyToId,
            deletedAtEpochMs = m.deletedAt,
            deletedBy = m.deletedBy,
            durationMs = m.durationMs,
            waveform = m.waveform,
            editedAtEpochMs = m.editedAt,
            groupId = m.groupId,
            readCount = m.readCount,
        )
    }
}
/**
 * In-memory conversation cache backed by server pagination on reconnect.
 * v1 keeps app-private in-memory state plus persisted server history; no
 * messages are written to shared or external storage.
 *
 * Mutations emit the affected peer on [changes] so repository-level
 * StateFlows can refresh; the cache itself stays framework-free.
 */
class ChatCache(
    /**
     * Optional at-rest persistence for "delete for me" (ADR-0011, Phase 10).
     * Hidden message server ids survive process death and are re-applied when
     * authoritative history rows replay through [append]. The ids are not
     * secrets; a plain preferences-backed store is appropriate.
     */
    private val storage: com.patbaumgartner.android.stringtelephone.security.KeyValueStore? = null,
) {
    private val byPeer = LinkedHashMap<String, MutableList<ChatMessage>>()

    // "Delete for me" (ADR-0011, Phase 10): the server record is untouched, so
    // the local hide must outlive the cache entry itself. History reloads
    // re-append the same row under its server id; without this set the hidden
    // message would resurrect on every conversation open.
    private val hiddenIds = HashSet<String>()

    init {
        storage?.let { store ->
            for (key in store.keys()) {
                if (key.startsWith(HIDDEN_KEY_PREFIX)) {
                    store.get(key)?.let { hiddenIds += it }
                }
            }
        }
    }

    // Replay so a collector that subscribes after the last mutation still
    // sees the affected peers (Phase 15 previews rely on this at startup).
    private val _changes = MutableSharedFlow<String>(
        replay = 64,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val changes: SharedFlow<String> = _changes.asSharedFlow()

    private fun emit(peer: String) {
        _changes.tryEmit(peer)
    }

    companion object {
        private const val HIDDEN_KEY_PREFIX = "hidden_message:"
    }

    @Synchronized
    fun history(peer: String): List<ChatMessage> = byPeer[peer].orEmpty().toList()

    /**
     * Finds a cached message by server id across all conversations
     * (ADR-0015: the personalized edit fan-out derives the author from the
     * cache, because the wire frame's `peer` is always the recipient).
     */
    @Synchronized
    fun findByServerId(serverId: String): ChatMessage? =
        byPeer.values.firstNotNullOfOrNull { list -> list.firstOrNull { it.serverId == serverId } }

    /**
     * The conversation preview (Phase 15): the last message regardless of
     * state — "message deleted" for tombstones (ADR-0011), media and replies
     * keep their own text. Null when nothing was exchanged yet. The UI maps
     * this to a localised label; the cache stays framework-free.
     */
    @Synchronized
    fun preview(peer: String): ChatMessage? = byPeer[peer]?.lastOrNull()

    /** Peers with at least one cached message, insertion-ordered. */
    @Synchronized
    fun peers(): List<String> = byPeer.keys.toList()

    /**
     * Adds an optimistic message or reconciles an authoritative history row.
     * Server ids are the primary identity. Client keys reconcile an optimistic
     * row only for the same sender in the same conversation, so two authors
     * that happen to choose the same key can never suppress each other.
     */
    @Synchronized
    fun append(peer: String, message: ChatMessage): Boolean = upsert(peer, message, authoritative = true)

    /** Merges a realtime row without discarding annotations absent from its frame. */
    @Synchronized
    fun appendRealtime(peer: String, message: ChatMessage): Boolean = upsert(peer, message, authoritative = false)

    private fun upsert(peer: String, message: ChatMessage, authoritative: Boolean): Boolean {
        // A locally hidden row never comes back through history replay or a
        // realtime annotation frame ("delete for me", ADR-0011, Phase 10).
        val hid = message.serverId
        if (hid != null && hid in hiddenIds) return false
        val list = byPeer.getOrPut(peer) { ArrayList() }
        val existing = list.indexOfFirst { candidate ->
            (message.serverId != null && candidate.serverId == message.serverId) ||
                (candidate.clientKey == message.clientKey && candidate.sender == message.sender &&
                    (candidate.serverId == null || message.serverId == null))
        }
        if (existing >= 0) {
            val current = list[existing]
            val merged = merge(current, message, authoritative)
            if (merged != current) {
                list[existing] = merged
                list.sortBy { it.sentAtEpochMs }
                emit(peer)
            }
            return false
        }
        list += message
        list.sortBy { it.sentAtEpochMs }
        emit(peer)
        return true
    }

    private fun merge(current: ChatMessage, incoming: ChatMessage, authoritative: Boolean): ChatMessage {
        // READ is monotonic. SENT clears FAILED only when authoritative
        // history supplies a server id; local and realtime duplicates cannot.
        val readAt = current.readAtEpochMs ?: incoming.readAtEpochMs
        val state = when {
            readAt != null || current.state == SendState.READ || incoming.state == SendState.READ -> SendState.READ
            current.state == SendState.FAILED && (!authoritative || incoming.serverId == null) -> SendState.FAILED
            else -> incoming.state
        }
        if (!authoritative) {
            return current.copy(
                serverId = incoming.serverId ?: current.serverId,
                state = state,
                readAtEpochMs = readAt,
            )
        }

        val deletedAt = current.deletedAtEpochMs ?: incoming.deletedAtEpochMs
        val currentEditIsNewer = current.editedAtEpochMs != null &&
            (incoming.editedAtEpochMs == null || current.editedAtEpochMs > incoming.editedAtEpochMs)
        val keepContent = deletedAt != null || currentEditIsNewer
        val readBy = current.readBy + incoming.readBy
        val hasGroupReadState = current.readCount != null || incoming.readCount != null || readBy.isNotEmpty()
        return current.copy(
            serverId = incoming.serverId ?: current.serverId,
            clientKey = incoming.clientKey,
            fromMe = incoming.fromMe,
            sender = incoming.sender,
            content = if (keepContent) current.content.ifEmpty { incoming.content } else incoming.content,
            sentAtEpochMs = incoming.sentAtEpochMs,
            state = state,
            readAtEpochMs = readAt,
            type = incoming.type,
            mediaId = incoming.mediaId,
            width = incoming.width,
            height = incoming.height,
            reactions = incoming.reactions,
            replyToId = incoming.replyToId,
            deletedAtEpochMs = deletedAt,
            deletedBy = if (current.deletedAtEpochMs != null) current.deletedBy else incoming.deletedBy,
            durationMs = incoming.durationMs,
            waveform = incoming.waveform,
            editedAtEpochMs = maxOf(current.editedAtEpochMs ?: Long.MIN_VALUE, incoming.editedAtEpochMs ?: Long.MIN_VALUE)
                .takeIf { it != Long.MIN_VALUE },
            groupId = incoming.groupId,
            readCount = if (hasGroupReadState) {
                maxOf(current.readCount ?: 0, incoming.readCount ?: 0, readBy.size)
            } else {
                null
            },
            readBy = readBy,
        )
    }

    /** Restores the exact pre-optimistic object after a failed destructive request. */
    @Synchronized
    fun restore(peer: String, message: ChatMessage): Boolean {
        val serverId = message.serverId ?: return false
        val list = byPeer[peer] ?: return false
        val index = list.indexOfFirst { it.serverId == serverId }
        if (index < 0) return false
        list[index] = message
        list.sortBy { it.sentAtEpochMs }
        emit(peer)
        return true
    }

    @Synchronized
    fun markSent(clientKey: String, serverId: String) {
        for (entry in byPeer) {
            val idx = entry.value.indexOfFirst { it.clientKey == clientKey }
            if (idx >= 0) {
                val m = entry.value[idx]
                val state = if (m.state == SendState.READ) SendState.READ else SendState.SENT
                entry.value[idx] = m.copy(serverId = serverId, state = state)
                emit(entry.key)
                return
            }
        }
    }

    @Synchronized
    fun markFailed(clientKey: String) = updateState(clientKey, SendState.FAILED)

    /** Puts a failed message back into the outbox; returns false unless it had failed. */
    @Synchronized
    fun markRetrying(clientKey: String): Boolean {
        val failed = byPeer.values.any { list -> list.any { it.clientKey == clientKey && it.state == SendState.FAILED } }
        if (failed) updateState(clientKey, SendState.PENDING)
        return failed
    }

    /**
     * Applies a read receipt (ADR-0010): the peer read the messages with the
     * given server ids, so the local sent messages turn into double ticks.
     * Returns whether anything changed.
     */
    @Synchronized
    fun applyReadReceipt(messageIds: Set<String>, readAtEpochMs: Long): Boolean {
        if (messageIds.isEmpty()) return false
        var anyChanged = false
        for (entry in byPeer) {
            var changed = false
            for (index in entry.value.indices) {
                val message = entry.value[index]
                val id = message.serverId
                if (id == null || id !in messageIds) continue
                if (message.state == SendState.READ && message.readAtEpochMs == readAtEpochMs) continue
                entry.value[index] = message.copy(state = SendState.READ, readAtEpochMs = readAtEpochMs)
                changed = true
            }
            if (changed) {
                anyChanged = true
                emit(entry.key)
            }
        }
        return anyChanged
    }

    /**
     * Applies a read receipt and returns the conversation peers whose cached
     * messages actually changed (Phase 13). Callers use it to converge
     * per-device state: clear the unread badge and cancel the shade
     * notification of a conversation another device just marked read.
     */
    fun applyReadReceiptForPeers(messageIds: Set<String>, readAtEpochMs: Long): Set<String> {
        if (messageIds.isEmpty()) return emptySet()
        val changedPeers = LinkedHashSet<String>()
        for (entry in byPeer) {
            var changed = false
            for (index in entry.value.indices) {
                val message = entry.value[index]
                val id = message.serverId
                if (id == null || id !in messageIds) continue
                if (message.state == SendState.READ && message.readAtEpochMs == readAtEpochMs) continue
                entry.value[index] = message.copy(state = SendState.READ, readAtEpochMs = readAtEpochMs)
                changed = true
            }
            if (changed) {
                changedPeers += entry.key
                emit(entry.key)
            }
        }
        return changedPeers
    }

    /**
     * Applies a reaction change (ADR-0011, Phase 8) to the message with the
     * given [serverId]. Returns the peer to re-emit the changes flow on, or
     * null if the message is not cached.
     *
     * When [added] is true, the emoji is set or replaced for [author].
     * When false, the entry for [author] is removed.
     */
    @Synchronized
    fun applyReaction(serverId: String, author: String, emoji: String, added: Boolean): String? {
        for (entry in byPeer) {
            val index = entry.value.indexOfFirst { it.serverId == serverId }
            if (index >= 0) {
                val current = entry.value[index]
                val updated = if (added) {
                    current.copy(reactions = current.reactions + (author to emoji))
                } else {
                    current.copy(reactions = current.reactions - author)
                }
                if (updated != current) {
                    entry.value[index] = updated
                    emit(entry.key)
                }
                return entry.key
            }
        }
        return null
    }

    /**
     * Applies a deletion tombstone (ADR-0011, Phase 10) to the message with
     * the given [serverId]. Content stays in the local record so the reply
     * quote can still render the cached copy (ADR-0011), but the bubble
     * renders the placeholder. Returns the peer to re-emit on, or null if
     * the message is not cached.
     */
    @Synchronized
    fun applyDeleted(serverId: String, deletedAtEpochMs: Long, deletedBy: String?): String? {
        for (entry in byPeer) {
            val index = entry.value.indexOfFirst { it.serverId == serverId }
            if (index >= 0) {
                val current = entry.value[index]
                if (current.deleted) return entry.key
                entry.value[index] = current.copy(deletedAtEpochMs = deletedAtEpochMs, deletedBy = deletedBy)
                emit(entry.key)
                return entry.key
            }
        }
        return null
    }

    /**
     * Applies an edit (Phase 17) to the message with the given [serverId]:
     * new content plus the `edited_at` timestamp. The read receipt and any
     * reactions stay untouched. Returns the peer to re-emit on, or null if
     * the message is not cached or already deleted.
     */
    @Synchronized
    fun applyEdited(serverId: String, content: String, editedAtEpochMs: Long): String? {
        for (entry in byPeer) {
            val index = entry.value.indexOfFirst { it.serverId == serverId }
            if (index >= 0) {
                val current = entry.value[index]
                if (current.deleted) return entry.key
                entry.value[index] = current.copy(content = content, editedAtEpochMs = editedAtEpochMs)
                emit(entry.key)
                return entry.key
            }
        }
        return null
    }

    /**
     * Applies a per-member group read (Phase 19): [reader] read the listed
     * messages, so the cached copy's read counter grows by one for each
     * message not already counted. Returns the group id whose cached list
     * changed, or null when nothing was cached or the reader had already
     * been counted.
     *
     * The reader's identity matters: the same frame arrives on every
     * member's devices, and applying it twice (once as the marking device,
     * once via the fan-out) must not double-count.
     */
    @Synchronized
    fun applyGroupRead(groupId: String, reader: String, messageIds: Set<String>, readAtEpochMs: Long): String? {
        if (messageIds.isEmpty()) return null
        var changed: String? = null
        for (entry in byPeer) {
            var touched = false
            for (index in entry.value.indices) {
                val message = entry.value[index]
                val id = message.serverId
                if (id == null || id !in messageIds) continue
                val counted = message.readBy + reader
                if (counted.size == message.readBy.size) continue
                entry.value[index] = message.copy(
                    readBy = counted,
                    // History exposes an aggregate count but not necessarily the
                    // reader identities. A new known reader adds to that
                    // authoritative baseline instead of resetting it to one.
                    readCount = maxOf((message.readCount ?: message.readBy.size) + 1, counted.size),
                    readAtEpochMs = message.readAtEpochMs ?: readAtEpochMs,
                )
                touched = true
            }
            if (touched) {
                changed = entry.key
                emit(entry.key)
            }
        }
        return changed
    }

    /** Local hide ("delete for me", ADR-0011, Phase 10): no server change. */
    @Synchronized
    fun hideLocally(peer: String, clientKey: String): Boolean {
        val list = byPeer[peer] ?: return false
        val index = list.indexOfFirst { it.clientKey == clientKey }
        if (index < 0) return false
        // Remember the server identity so a history replay cannot resurrect
        // the message; only persisted when a store is wired (app runtime).
        list[index].serverId?.let { id ->
            hiddenIds += id
            storage?.put(HIDDEN_KEY_PREFIX + id, id)
        }
        list.removeAt(index)
        emit(peer)
        return true
    }

    /**
     * The cached message a reply quotes (ADR-0011, Phase 9). The client
     * renders the quoted snapshot from the referenced message when it is in
     * the cache and renders nothing when it is not — no scroll-to-original
     * in this phase.
     */
    @Synchronized
    fun findQuotedMessage(peer: String, replyToId: String): ChatMessage? =
        byPeer[peer]?.firstOrNull { it.serverId == replyToId }

    private fun updateState(clientKey: String, state: SendState) {
        for (entry in byPeer) {
            val idx = entry.value.indexOfFirst { it.clientKey == clientKey }
            if (idx >= 0) {
                entry.value[idx] = entry.value[idx].copy(state = state)
                emit(entry.key)
                return
            }
        }
    }

    @Synchronized
    fun clear() {
        val peers = byPeer.keys.toList()
        byPeer.clear()
        for (peer in peers) emit(peer)
    }
}
