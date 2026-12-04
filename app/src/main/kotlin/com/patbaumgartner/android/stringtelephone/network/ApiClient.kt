package com.patbaumgartner.android.stringtelephone.network

import com.patbaumgartner.android.stringtelephone.core.AddGroupMemberRequest
import com.patbaumgartner.android.stringtelephone.core.ContactDto
import com.patbaumgartner.android.stringtelephone.core.ContactsDto
import com.patbaumgartner.android.stringtelephone.core.ConversationStateDto
import com.patbaumgartner.android.stringtelephone.core.CreateGroupRequest
import com.patbaumgartner.android.stringtelephone.core.GroupDto
import com.patbaumgartner.android.stringtelephone.core.GroupCallDto
import com.patbaumgartner.android.stringtelephone.core.GroupMessagesPageDto
import com.patbaumgartner.android.stringtelephone.core.KeyBundleDto
import com.patbaumgartner.android.stringtelephone.core.MarkReadRequest
import com.patbaumgartner.android.stringtelephone.core.MarkReadResponseDto
import com.patbaumgartner.android.stringtelephone.core.MeDto
import com.patbaumgartner.android.stringtelephone.core.MessageDto
import com.patbaumgartner.android.stringtelephone.core.MessagesPageDto
import com.patbaumgartner.android.stringtelephone.core.OneTimePreKeyDto
import com.patbaumgartner.android.stringtelephone.core.OwnKeyBundleDto
import com.patbaumgartner.android.stringtelephone.core.PeerKeyBundleDto
import com.patbaumgartner.android.stringtelephone.core.RenameGroupRequest
import com.patbaumgartner.android.stringtelephone.core.SendGroupMessageRequest
import com.patbaumgartner.android.stringtelephone.core.StartGroupCallRequest
import com.patbaumgartner.android.stringtelephone.core.SendMessageRequest
import com.patbaumgartner.android.stringtelephone.core.SetReactionRequest
import com.patbaumgartner.android.stringtelephone.core.UpdateConversationStateRequest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import java.io.IOException
import kotlinx.serialization.SerializationException

/** Typed failure kinds so the UI can render precise, honest error states. */
sealed class ApiException(message: String) : Exception(message) {
    object Auth : ApiException("authentication failed")
    object Forbidden : ApiException("forbidden")
    object Server : ApiException("server error")
    object Network : ApiException("network error")
    data class Unexpected(val status: Int) : ApiException("unexpected status")
    data class Protocol(val detail: String) : ApiException("protocol error")
}

data class MeResult(val username: String, val displayName: String)

data class MessageResult(
    val id: String,
    val sender: String,
    val recipient: String,
    val content: String,
    val createdAt: Long,
    val clientKey: String,
    /** Epoch millisecond at which the recipient read the message; null while unread (ADR-0010). */
    val readAt: Long? = null,
    val type: String = "TEXT",
    val mediaId: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    /** Reactions on this message (ADR-0011, Phase 8). */
    val reactions: List<com.patbaumgartner.android.stringtelephone.core.ReactionDto> = emptyList(),
    /** Message this one replies to; null when not a reply (ADR-0011, Phase 9). */
    val replyToId: String? = null,
    /** Tombstone (ADR-0011, Phase 10): non-null once deleted for both sides. */
    val deletedAt: Long? = null,
    /** Who deleted the message; null while it exists. */
    val deletedBy: String? = null,
    /** Voice message duration in milliseconds (Phase 11); null for non-voice messages. */
    val durationMs: Int? = null,
    /** Comma-separated waveform amplitudes 0-100 (Phase 11); null for non-voice messages. */
    val waveform: String? = null,
    /** Epoch ms at which the author last edited the message (Phase 17); null when never edited. */
    val editedAt: Long? = null,
    /** Group conversation this message belongs to (Phase 19); null for pairwise. */
    val groupId: String? = null,
    /** How many members read this group message (Phase 19); null for pairwise. */
    val readCount: Int? = null,
    /**
     * True when end-to-end encrypted (ADR-0015, Phase 22): `content` is then
     * empty server-side and the plaintext lives only inside [envelope].
     */
    val encrypted: Boolean = false,
    /**
     * The caller's own ciphertext envelope for an encrypted message
     * (`"<type>:<base64>"`), personalized per requester; null otherwise.
     */
    val envelope: String? = null,
)

data class MessagesPage(val messages: List<MessageResult>, val nextCursor: String?)

/** Maps a wire message onto the app-side result, keeping every field in sync in one place. */
private fun toMessageResult(m: MessageDto) = MessageResult(
    m.id, m.sender, m.recipient, m.content, m.createdAt, m.clientKey, m.readAt, m.type, m.mediaId,
    m.width, m.height, m.reactions ?: emptyList(), m.replyToId, m.deletedAt, m.deletedBy, m.durationMs, m.waveform, m.editedAt,
    m.groupId, m.readCount, m.encrypted, m.envelope,
)

class CompanionApiClient(
    private val baseUrl: String,
    private val tokenProvider: () -> String,
    client: OkHttpClient? = null,
) {
    init {
        requireAllowedServerUrl(baseUrl)
    }

    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    private val jsonMedia = "application/json".toMediaType()

    private val http: OkHttpClient = (client ?: OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()).withTransportSecurity()

    private inline fun <T> request(block: () -> T): T = try {
        block()
    } catch (_: IOException) {
        throw ApiException.Network
    } catch (_: SerializationException) {
        throw ApiException.Protocol("invalid response")
    }

    /** Base URL of the companion API (for building media URLs). */
    fun baseUrl(): String = baseUrl

    /** Current bearer token (for authenticated media fetches). */
    fun authToken(): String = tokenProvider()

    fun me(): MeResult = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/me")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .get()
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> {
                    val me = json.decodeFromString(MeDto.serializer(), r.body.string())
                    return@request MeResult(me.username, me.displayName)
                }
            }
        }
    }

    fun contacts(): List<ContactDto> = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/contacts")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .get()
                .build(),
        ).execute()
        response.use { r ->
            if (r.code == 401 || r.code == 403) throw ApiException.Auth
            if (!r.isSuccessful) throw ApiException.Unexpected(r.code)
            json.decodeFromString(ContactsDto.serializer(), r.body.string()).contacts
        }
    }

    /**
     * Reads the signed-in user's pin/mute/archive state for one conversation
     * (Phase 18); absent state comes back all-false.
     */
    fun conversationState(peer: String): ConversationStateDto = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/conversations/$peer/state")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .get()
                .build(),
        ).execute()
        response.use { r ->
            if (r.code == 401 || r.code == 403) throw ApiException.Auth
            if (r.code == 404) throw ApiException.Protocol("no such user")
            if (!r.isSuccessful) throw ApiException.Unexpected(r.code)
            json.decodeFromString(ConversationStateDto.serializer(), r.body.string())
        }
    }

    /**
     * Updates any subset of pin/mute/archive for one conversation (Phase 18);
     * the response is the full state after the change.
     */
    fun updateConversationState(peer: String, pinned: Boolean?, muted: Boolean?, archived: Boolean?): ConversationStateDto = request {
        val payload = json.encodeToString(
            UpdateConversationStateRequest.serializer(),
            UpdateConversationStateRequest(pinned, muted, archived),
        )
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/conversations/$peer/state")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .put(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            if (r.code == 401 || r.code == 403) throw ApiException.Auth
            if (r.code == 404) throw ApiException.Protocol("no such user")
            if (r.code == 400) throw ApiException.Protocol("state update rejected")
            if (!r.isSuccessful) throw ApiException.Unexpected(r.code)
            json.decodeFromString(ConversationStateDto.serializer(), r.body.string())
        }
    }

    fun sendMessage(recipient: String, content: String, clientKey: String, replyToId: String? = null, envelopes: Map<String, String>? = null): MessageResult = sendText(recipient, content, clientKey, replyToId, envelopes)

    /**
     * Sends one pairwise message. When [envelopes] is given (ADR-0015, Phase
     * 22) the body carries an empty `content` plus one ciphertext envelope
     * per recipient — the plaintext never leaves the device.
     */
    fun sendText(recipient: String, content: String, clientKey: String, replyToId: String? = null, envelopes: Map<String, String>? = null): MessageResult = request {
        val payload = json.encodeToString(
            SendMessageRequest.serializer(),
            SendMessageRequest(recipient, if (envelopes != null) "" else content, clientKey, replyToId = replyToId, envelopes = envelopes),
        )
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/conversations/$recipient/messages")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when (r.code) {
                401, 403 -> throw ApiException.Auth
                404 -> throw ApiException.Protocol("peer unknown")
                413 -> throw ApiException.Protocol("content too large")
                in 200..299 -> { val m = json.decodeFromString(MessageDto.serializer(), r.body.string()); return@request toMessageResult(m) }
                else -> throw ApiException.Unexpected(r.code)
            }
        }
    }

    fun sendMedia(recipient: String, mediaId: String, clientKey: String, width: Int? = null, height: Int? = null, replyToId: String? = null): MessageResult = request {
        val payload = json.encodeToString(
            SendMessageRequest.serializer(),
            SendMessageRequest(recipient, "", clientKey, "IMAGE", mediaId, replyToId),
        )
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/conversations/$recipient/messages")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when (r.code) {
                401, 403 -> throw ApiException.Auth
                404 -> throw ApiException.Protocol("peer unknown")
                in 200..299 -> { val m = json.decodeFromString(MessageDto.serializer(), r.body.string()); return@request toMessageResult(m) }
                else -> throw ApiException.Unexpected(r.code)
            }
        }
    }

    /**
     * Sends a VOICE message (Phase 11): the uploaded audio media plus the
     * recorded duration and waveform, so the receiver renders the player
     * without decoding the file first.
     */
    fun sendVoice(recipient: String, mediaId: String, clientKey: String, durationMs: Int, waveform: String, replyToId: String? = null): MessageResult = request {
        val payload = json.encodeToString(
            SendMessageRequest.serializer(),
            SendMessageRequest(recipient, "", clientKey, "VOICE", mediaId, replyToId, durationMs, waveform),
        )
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/conversations/$recipient/messages")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when (r.code) {
                401, 403 -> throw ApiException.Auth
                404 -> throw ApiException.Protocol("peer unknown")
                in 200..299 -> { val m = json.decodeFromString(MessageDto.serializer(), r.body.string()); return@request toMessageResult(m) }
                else -> throw ApiException.Unexpected(r.code)
            }
        }
    }

    /**
     * Uploads a media blob (image) to the companion API. Returns the server
     * record, whose [MediaRecord.id] is referenced when sending the message.
     */
    fun uploadMedia(peer: String, bytes: ByteArray, contentType: String, fileName: String): com.patbaumgartner.android.stringtelephone.core.MediaRecordDto =
        uploadMediaFor(peer = peer, groupId = null, bytes, contentType, fileName)

    /**
     * Uploads a media blob scoped to a group (Phase 21): the form carries
     * `groupId` instead of `peer`, so every member may later fetch the bytes.
     */
    fun uploadGroupMedia(groupId: String, bytes: ByteArray, contentType: String, fileName: String): com.patbaumgartner.android.stringtelephone.core.MediaRecordDto =
        uploadMediaFor(peer = null, groupId = groupId, bytes, contentType, fileName)

    private fun uploadMediaFor(peer: String?, groupId: String?, bytes: ByteArray, contentType: String, fileName: String): com.patbaumgartner.android.stringtelephone.core.MediaRecordDto = request {
        val boundary = "----StringTelephone" + System.currentTimeMillis()
        val body = okhttp3.MultipartBody.Builder(boundary)
            .setType(okhttp3.MultipartBody.FORM)
            .apply { if (peer != null) addFormDataPart("peer", peer) else addFormDataPart("groupId", groupId.orEmpty()) }
            .addFormDataPart("file", fileName, bytes.toRequestBody(contentType.toMediaType()))
            .build()
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/media")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post(body)
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 413 -> throw ApiException.Protocol("media too large")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(com.patbaumgartner.android.stringtelephone.core.MediaRecordDto.serializer(), r.body.string())
            }
        }
    }

    fun messages(peer: String, cursor: String?, limit: Int = 50): MessagesPage = request {
        val url = buildString {
            append("$baseUrl/v1/conversations/$peer/messages?limit=$limit")
            if (cursor != null) append("&cursor=").append(java.net.URLEncoder.encode(cursor, "UTF-8"))
        }
        val response = http.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${tokenProvider()}").get().build()).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("unknown peer")
                r.code == 400 -> throw ApiException.Protocol("invalid cursor")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> {
                    val page = json.decodeFromString(MessagesPageDto.serializer(), r.body.string())
                    return@request MessagesPage(
                        messages = page.messages.map { toMessageResult(it) },
                        nextCursor = page.nextCursor,
                    )
                }
            }
        }
    }

    // ── E2EE key directory (ADR-0015, Phase 22) ────────────────────────────
    //
    // The server-side search endpoint is gone with E2EE: it could only ever
    // search plaintext rows, so in-chat search moved client-side over the
    // decrypted local cache (see StringTelephoneRepository.search).

    /** Publishes (or tops up) the caller's key bundle; idempotent server-side. */
    fun publishKeys(bundle: KeyBundleDto): Unit = request {
        val payload = json.encodeToString(KeyBundleDto.serializer(), bundle)
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/keys")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .put(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 400 -> throw ApiException.Protocol("invalid key bundle")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> Unit
            }
        }
    }

    /** The caller's own published bundle; null when never published. */
    fun ownKeys(): OwnKeyBundleDto? = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/keys/me")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .get()
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> null
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(OwnKeyBundleDto.serializer(), r.body.string())
            }
        }
    }

    /** Another user's published bundle; null when the peer never published (pre-E2EE peer). */
    fun peerKeys(peer: String): PeerKeyBundleDto? = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/keys/$peer")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .get()
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> null
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(PeerKeyBundleDto.serializer(), r.body.string())
            }
        }
    }

    /**
     * Atomically consumes one of the peer's one-time prekeys (server-side
     * DELETE ... RETURNING); null when none remain — the sender then falls
     * back to the signed + Kyber prekeys alone.
     */
    fun consumeOneTimePreKey(peer: String): OneTimePreKeyDto? = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/keys/$peer/one-time")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .get()
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> null
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(OneTimePreKeyDto.serializer(), r.body.string())
            }
        }
    }

    /**
     * Adds or replaces the caller's reaction on a message (ADR-0011, Phase 8).
     * The response carries the full reaction list for the message after the
     * change, so the caller can update the chips without a history refresh.
     */
    fun setReaction(peer: String, messageId: String, emoji: String): List<com.patbaumgartner.android.stringtelephone.core.ReactionDto> = request {
        val payload = json.encodeToString(
            com.patbaumgartner.android.stringtelephone.core.SetReactionRequest.serializer(),
            com.patbaumgartner.android.stringtelephone.core.SetReactionRequest(emoji),
        )
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/conversations/$peer/messages/$messageId/reactions")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .put(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such message")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> decodeReactions(r.body.string())
            }
        }
    }

    /** Removes the caller's reaction; idempotent (ADR-0011, Phase 8). */
    fun removeReaction(peer: String, messageId: String): List<com.patbaumgartner.android.stringtelephone.core.ReactionDto> = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/conversations/$peer/messages/$messageId/reactions")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .delete()
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such message")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> decodeReactions(r.body.string())
            }
        }
    }

    /**
     * Deletes a message for both sides (ADR-0011, Phase 10): the server
     * tombstones it and clears the content. The response carries the
     * tombstone so the caller can render the placeholder immediately.
     */
    fun deleteMessage(peer: String, messageId: String): MessageResult = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/conversations/$peer/messages/$messageId")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .delete()
                .build(),
        ).execute()
        response.use { r ->
            val body = r.body.string()
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such message")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(MessageDto.serializer(), body).let { m ->
                    toMessageResult(m)
                }
            }
        }
    }

    /**
     * Re-stores the content of one message (Phase 17): PUT with the new
     * text. The server enforces author-only, no time window, and 409 for
     * tombstones; the response is the updated record. For an encrypted
     * message (ADR-0015, Phase 22) [envelopes] carries the new ciphertext
     * and [content] stays blank.
     */
    fun editMessage(peer: String, messageId: String, content: String, envelopes: Map<String, String>? = null): MessageResult = request {
        val payload = json.encodeToString(
            com.patbaumgartner.android.stringtelephone.core.EditMessageRequest.serializer(),
            com.patbaumgartner.android.stringtelephone.core.EditMessageRequest(if (envelopes != null) "" else content, envelopes),
        )
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/conversations/$peer/messages/$messageId")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .put(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such message")
                r.code == 409 -> throw ApiException.Protocol("message cannot be edited")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(MessageDto.serializer(), r.body.string()).let { m ->
                    toMessageResult(m)
                }
            }
        }
    }

    private fun decodeReactions(body: String): List<com.patbaumgartner.android.stringtelephone.core.ReactionDto> =
        json.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(com.patbaumgartner.android.stringtelephone.core.ReactionDto.serializer()),
            body,
        )

    /**
     * Marks the peer's messages as read (ADR-0010). The caller must be the
     * foreground chat screen: a notification, a background sync or a cursor
     * catch-up must never send this.
     */
    fun markRead(peer: String, upToMessageId: String? = null): MarkReadResponseDto = request {
        val payload = json.encodeToString(
            MarkReadRequest.serializer(),
            MarkReadRequest(upToMessageId),
        )
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/conversations/$peer/read")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("unknown peer")
                r.code == 400 -> throw ApiException.Protocol("invalid read mark")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(MarkReadResponseDto.serializer(), r.body.string())
            }
        }
    }

    // ── Group chats (Phase 19, ADR-0012) ────────────────────────────────────

    /** Lists the groups the signed-in user belongs to. */
    fun groups(): List<GroupDto> = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .get()
                .build(),
        ).execute()
        response.use { r ->
            if (r.code == 401 || r.code == 403) throw ApiException.Auth
            if (!r.isSuccessful) throw ApiException.Unexpected(r.code)
            val page = json.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(GroupDto.serializer()),
                r.body.string(),
            )
            page
        }
    }

    /** Creates a group; the creator becomes its ADMIN. */
    fun createGroup(name: String, members: List<String>): GroupDto = request {
        val payload = json.encodeToString(
            CreateGroupRequest.serializer(),
            CreateGroupRequest(name, members),
        )
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 400 -> throw ApiException.Protocol("invalid group name")
                r.code == 404 -> throw ApiException.Protocol("unknown member")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(GroupDto.serializer(), r.body.string())
            }
        }
    }

    /** Group details incl. members; non-members get 404 (mapped to Protocol). */
    fun groupDetails(groupId: String): GroupDto = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .get()
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such group")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(GroupDto.serializer(), r.body.string())
            }
        }
    }

    /** Renames a group (ADMIN only). */
    fun renameGroup(groupId: String, name: String): GroupDto = request {
        val payload = json.encodeToString(RenameGroupRequest.serializer(), RenameGroupRequest(name))
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .put(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such group")
                r.code == 400 -> throw ApiException.Protocol("invalid group name")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(GroupDto.serializer(), r.body.string())
            }
        }
    }

    /** Adds one member (ADMIN only). */
    fun addGroupMember(groupId: String, username: String): GroupDto = request {
        val payload = json.encodeToString(AddGroupMemberRequest.serializer(), AddGroupMemberRequest(username))
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/members")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such user")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(GroupDto.serializer(), r.body.string())
            }
        }
    }

    /** Removes one member (ADMIN removes others; a MEMBER removes themselves = leave). */
    fun removeGroupMember(groupId: String, username: String): GroupDto = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/members/$username")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .delete()
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such group")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(GroupDto.serializer(), r.body.string())
            }
        }
    }

    /** Disbands the group (ADMIN only); membership and messages cascade server-side. */
    fun disbandGroup(groupId: String) = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .delete()
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such group")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> Unit
            }
        }
    }

    // ── Group calls (Phase 20, ADR-0014) ────────────────────────────────────

    /**
     * Starts (or joins-in-place) the group's call: `201` created, `200` when
     * a call already runs (same bridge). The response's bridgeId is what the
     * call engine dials (`conf-<uuid>`).
     */
    fun startGroupCall(groupId: String, withVideo: Boolean): GroupCallDto = request {
        val payload = json.encodeToString(StartGroupCallRequest.serializer(), StartGroupCallRequest(withVideo))
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/calls")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such group")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(GroupCallDto.serializer(), r.body.string())
            }
        }
    }

    /** The group's active call, when one is running. */
    fun activeGroupCall(groupId: String): GroupCallDto? = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/calls/active")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .get()
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such group")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> r.body.string().takeIf { it != "null" }?.let {
                    json.decodeFromString(GroupCallDto.serializer(), it)
                }
            }
        }
    }

    /** Records the join after the engine dialled the bridge. */
    fun joinGroupCall(groupId: String, bridgeId: String): GroupCallDto = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/calls/$bridgeId/join")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post("{}".toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such call")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(GroupCallDto.serializer(), r.body.string())
            }
        }
    }

    /** Records the leave; the server destroys the bridge on the last leave. */
    fun leaveGroupCall(groupId: String, bridgeId: String, authToken: String? = null) = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/calls/$bridgeId/leave")
                .header("Authorization", "Bearer ${authToken ?: tokenProvider()}")
                .post("{}".toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such call")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> Unit
            }
        }
    }

    /**
     * Sends one group text message; authorship comes from the server
     * principal. With [envelopes] (ADR-0015, Phase 22) the body carries an
     * empty `content` plus one ciphertext per group member including the
     * author.
     */
    fun sendGroupMessage(groupId: String, content: String, clientKey: String, replyToId: String? = null, envelopes: Map<String, String>? = null): MessageResult = request {
        val payload = json.encodeToString(
            SendGroupMessageRequest.serializer(),
            SendGroupMessageRequest(if (envelopes != null) "" else content, clientKey, replyToId, envelopes = envelopes),
        )
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/messages")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when (r.code) {
                401, 403 -> throw ApiException.Auth
                404 -> throw ApiException.Protocol("no such group")
                413 -> throw ApiException.Protocol("content too large")
                400 -> throw ApiException.Protocol("invalid message")
                in 200..299 -> {
                    val m = json.decodeFromString(MessageDto.serializer(), r.body.string())
                    return@request toMessageResult(m)
                }
                else -> throw ApiException.Unexpected(r.code)
            }
        }
    }

    /**
     * Sends a group IMAGE message (Phase 21): the media must have been
     * uploaded with this group's id; the server re-checks that binding.
     */
    fun sendGroupMedia(groupId: String, mediaId: String, clientKey: String, width: Int? = null, height: Int? = null, replyToId: String? = null): MessageResult = request {
        val payload = json.encodeToString(
            SendGroupMessageRequest.serializer(),
            SendGroupMessageRequest("", clientKey, replyToId, type = "IMAGE", mediaId = mediaId),
        )
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/messages")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when (r.code) {
                401, 403 -> throw ApiException.Auth
                404 -> throw ApiException.Protocol("no such group or media")
                400 -> throw ApiException.Protocol("invalid message")
                in 200..299 -> {
                    val m = json.decodeFromString(MessageDto.serializer(), r.body.string())
                    return@request toMessageResult(m)
                }
                else -> throw ApiException.Unexpected(r.code)
            }
        }
    }

    /** Sends a group VOICE message (Phase 21) with duration and waveform. */
    fun sendGroupVoice(groupId: String, mediaId: String, clientKey: String, durationMs: Int, waveform: String, replyToId: String? = null): MessageResult = request {
        val payload = json.encodeToString(
            SendGroupMessageRequest.serializer(),
            SendGroupMessageRequest("", clientKey, replyToId, type = "VOICE", mediaId = mediaId, durationMs = durationMs, waveform = waveform),
        )
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/messages")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when (r.code) {
                401, 403 -> throw ApiException.Auth
                404 -> throw ApiException.Protocol("no such group or media")
                400 -> throw ApiException.Protocol("invalid message")
                in 200..299 -> {
                    val m = json.decodeFromString(MessageDto.serializer(), r.body.string())
                    return@request toMessageResult(m)
                }
                else -> throw ApiException.Unexpected(r.code)
            }
        }
    }

    /** Group message history; cursor semantics identical to pairwise. */
    fun groupMessages(groupId: String, cursor: String?, limit: Int = 50): MessagesPage = request {
        val cursorQuery = if (cursor != null) "?cursor=${java.net.URLEncoder.encode(cursor, "UTF-8")}&limit=$limit" else "?limit=$limit"
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/messages$cursorQuery")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .get()
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such group")
                r.code == 400 -> throw ApiException.Protocol("invalid cursor")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> {
                    val page = json.decodeFromString(GroupMessagesPageDto.serializer(), r.body.string())
                    MessagesPage(page.messages.map { toMessageResult(it) }, page.nextCursor)
                }
            }
        }
    }

    /**
     * Marks group messages read (Phase 19). Foreground chat screen only —
     * the same rule as the pairwise mark (ADR-0010).
     */
    fun markGroupRead(groupId: String, upToMessageId: String? = null): MarkReadResponseDto = request {
        val payload = json.encodeToString(
            MarkReadRequest.serializer(),
            MarkReadRequest(upToMessageId),
        )
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/read")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .post(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such group")
                r.code == 400 -> throw ApiException.Protocol("invalid read mark")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> json.decodeFromString(MarkReadResponseDto.serializer(), r.body.string())
            }
        }
    }

    /** Adds or replaces the caller's reaction on a group message (Phase 19). */
    fun setGroupReaction(groupId: String, messageId: String, emoji: String): List<com.patbaumgartner.android.stringtelephone.core.ReactionDto> = request {
        val payload = json.encodeToString(SetReactionRequest.serializer(), SetReactionRequest(emoji))
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/messages/$messageId/reactions")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .put(payload.toRequestBody(jsonMedia))
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such message")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> decodeReactions(r.body.string())
            }
        }
    }

    /** Removes the caller's reaction on a group message (Phase 19). */
    fun removeGroupReaction(groupId: String, messageId: String) = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/messages/$messageId/reactions")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .delete()
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such message")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> decodeReactions(r.body.string())
            }
        }
    }

    /** Deletes a group message for all members (author or admin). */
    fun deleteGroupMessage(groupId: String, messageId: String): MessageResult = request {
        val response = http.newCall(
            Request.Builder()
                .url("$baseUrl/v1/groups/$groupId/messages/$messageId")
                .header("Authorization", "Bearer ${tokenProvider()}")
                .delete()
                .build(),
        ).execute()
        response.use { r ->
            when {
                r.code == 401 || r.code == 403 -> throw ApiException.Auth
                r.code == 404 -> throw ApiException.Protocol("no such message")
                !r.isSuccessful -> throw ApiException.Unexpected(r.code)
                else -> {
                    val m = json.decodeFromString(MessageDto.serializer(), r.body.string())
                    return@request toMessageResult(m)
                }
            }
        }
    }
}
