package com.patbaumgartner.android.stringtelephone.data

import com.patbaumgartner.android.stringtelephone.chat.ChatCache
import com.patbaumgartner.android.stringtelephone.chat.ChatMessage
import com.patbaumgartner.android.stringtelephone.chat.SendState
import com.patbaumgartner.android.stringtelephone.core.ContactDto
import com.patbaumgartner.android.stringtelephone.core.RealtimeEvent
import com.patbaumgartner.android.stringtelephone.network.CompanionApiClient
import com.patbaumgartner.android.stringtelephone.network.MeResult
import com.patbaumgartner.android.stringtelephone.network.RealtimeStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StringTelephoneRepositoryRealtimeTest {

    /** In-memory stand-in for the websocket; [replay] avoids subscribe races. */
    private class FakeRealtimeStream : RealtimeStream {
        private val flow = MutableSharedFlow<RealtimeEvent>(replay = 16)
        override val events: SharedFlow<RealtimeEvent> = flow
        val connectionFlow = MutableSharedFlow<Long>(replay = 16)
        override val connectionGenerations: SharedFlow<Long> = connectionFlow
        var connected = false
        var disconnected = false

        override fun connect() {
            connected = true
        }

        override fun disconnect() {
            disconnected = true
        }

        suspend fun emit(event: RealtimeEvent) = flow.emit(event)
        suspend fun emitConnection(generation: Long) = connectionFlow.emit(generation)
    }

    private fun repository(cache: ChatCache, stream: RealtimeStream): StringTelephoneRepository =
        StringTelephoneRepository(
            apiProvider = { null },
            chatCache = cache,
            realtimeFactory = { stream },
        )

    private fun repository(
        cache: ChatCache,
        stream: RealtimeStream,
        routes: (okhttp3.Request) -> okhttp3.Response,
    ): StringTelephoneRepository {
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain -> routes(chain.request()) }.build()
        val client = CompanionApiClient("https://phone.example.com", { "token" }, http)
        return StringTelephoneRepository({ client }, cache, { stream })
    }

    private fun response(body: String, code: Int = 200): okhttp3.Response =
        okhttp3.Response.Builder()
            .request(okhttp3.Request.Builder().url("https://phone.example.com/test").build())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(okhttp3.ResponseBody.create(null, body))
            .build()

    private fun messageJson(id: String, content: String = "message-$id", createdAt: Long = 1): String =
        """{"id":"$id","sender":"bob","recipient":"alice","content":"$content","createdAt":$createdAt,"clientKey":"key-$id"}"""

    @Test
    fun `an incoming frame lands in the peer chat cache`() = runBlocking {
        val cache = ChatCache()
        val fake = FakeRealtimeStream()
        val repo = repository(cache, fake)
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())

        repo.startRealtime()
        assertTrue(fake.connected)
        fake.emit(RealtimeEvent.NewMessage("m1", "bob", "alice", "hi there", 1_000, "k1"))

        val history = awaitCount(cache, "bob", 1)
        assertEquals("hi there", history.single().content)
        assertFalse(history.single().fromMe)

        repo.stopRealtime()
        assertTrue(fake.disconnected)
    }

    @Test
    fun `my own echoed frame does not duplicate the optimistic message`() = runBlocking {
        val cache = ChatCache()
        val fake = FakeRealtimeStream()
        val repo = repository(cache, fake)
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        cache.append(
            "bob",
            ChatMessage(
                serverId = null,
                clientKey = "k1",
                fromMe = true,
                sender = "alice",
                content = "hi",
                sentAtEpochMs = 1_000,
                state = SendState.PENDING,
            ),
        )

        repo.startRealtime()
        // The server echoes my own message with the same client key.
        fake.emit(RealtimeEvent.NewMessage("m1", "alice", "bob", "hi", 1_000, "k1"))
        delay(300)
        assertEquals(1, cache.history("bob").size, "own echo must not duplicate")

        // A later peer frame still arrives, proving the stream stayed live.
        fake.emit(RealtimeEvent.NewMessage("m2", "bob", "alice", "reply", 2_000, "k2"))
        val history = awaitCount(cache, "bob", 2)
        assertEquals("reply", history.last().content)
        repo.stopRealtime()
    }

    @Test
    fun `incoming messages count as unread unless their chat is open`() = runBlocking {
        val cache = ChatCache()
        val fake = FakeRealtimeStream()
        val repo = repository(cache, fake)
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        val incoming = mutableListOf<IncomingMessage>()
        val collector = launch(Dispatchers.Unconfined) { repo.incomingMessages.collect { incoming += it } }

        repo.startRealtime()
        fake.emit(RealtimeEvent.NewMessage("m1", "bob", "alice", "one", 1_000, "k1"))
        fake.emit(RealtimeEvent.NewMessage("m2", "bob", "alice", "two", 2_000, "k2"))
        // A repeated frame (e.g. after a reconnect) is neither counted nor re-notified.
        fake.emit(RealtimeEvent.NewMessage("m2", "bob", "alice", "two", 2_000, "k2"))
        fake.emit(RealtimeEvent.NewMessage("m3", "alice", "carol", "mine", 3_000, "k3"))
        awaitUntil { repo.unread.value["bob"] == 2 && incoming.size == 2 }
        delay(100)
        assertEquals(mapOf("bob" to 2), repo.unread.value)
        assertEquals(listOf("one", "two"), incoming.map { it.content })

        repo.setActiveConversation("bob")
        assertEquals(emptyMap(), repo.unread.value)
        fake.emit(RealtimeEvent.NewMessage("m4", "bob", "alice", "seen", 4_000, "k4"))
        awaitCount(cache, "bob", 3)
        assertEquals(emptyMap(), repo.unread.value)
        assertTrue(repo.isActiveConversation("bob"))

        repo.setActiveConversation(null)
        fake.emit(RealtimeEvent.NewMessage("m5", "bob", "alice", "later", 5_000, "k5"))
        awaitUntil { repo.unread.value["bob"] == 1 }

        repo.clearSession()
        assertEquals(emptyMap(), repo.unread.value)
        collector.cancel()
    }

    @Test
    fun `presence frames update the matching contact`() = runBlocking {
        val fake = FakeRealtimeStream()
        val repo = repository(ChatCache(), fake)
        repo.seedForPreviews(
            MeResult("alice", "Alice"),
            listOf(ContactDto("bob", "Bob", "offline"), ContactDto("carol", "Carol", "offline")),
        )

        repo.startRealtime()
        fake.emit(RealtimeEvent.Presence("bob", "online", 7_000))
        awaitUntil { repo.contacts.value.contacts.first { it.username == "bob" }.presence == "online" }
        val bob = repo.contacts.value.contacts.first { it.username == "bob" }
        assertEquals(7_000L, bob.presenceUpdatedAtEpochMs)
        assertEquals("offline", repo.contacts.value.contacts.first { it.username == "carol" }.presence)
        repo.stopRealtime()
    }

    @Test
    fun `typing indicator shows peer, expires after 5 seconds`() = runBlocking {
        val fake = FakeRealtimeStream()
        val repo = repository(ChatCache(), fake)
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        repo.startRealtime()

        assertEquals(null, repo.typingPeer.value)
        fake.emit(RealtimeEvent.Typing("bob", true))
        awaitUntil { repo.typingPeer.value == "bob" }

        // A refresh resets the expiry clock.
        fake.emit(RealtimeEvent.Typing("bob", true))
        assertEquals("bob", repo.typingPeer.value)

        // After the expiry window the indicator clears; await it with a wide
        // margin so a loaded test runner cannot flake a fixed 100 ms wait.
        withTimeout(StringTelephoneRepository.TYPING_EXPIRY_MS + 5_000) {
            while (repo.typingPeer.value != null) delay(10)
        }
        assertEquals(null, repo.typingPeer.value)
        repo.stopRealtime()
    }

    @Test
    fun `stop-typing signal clears indicator immediately`() = runBlocking {
        val fake = FakeRealtimeStream()
        val repo = repository(ChatCache(), fake)
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        repo.startRealtime()

        fake.emit(RealtimeEvent.Typing("bob", true))
        awaitUntil { repo.typingPeer.value == "bob" }
        fake.emit(RealtimeEvent.Typing("bob", false))
        awaitUntil { repo.typingPeer.value == null }
        repo.stopRealtime()
    }

    @Test
    fun `sendTyping(false) clears the indicator and cancels the expiry`() = runBlocking {
        val fake = FakeRealtimeStream()
        val repo = repository(ChatCache(), fake)
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        repo.startRealtime()

        fake.emit(RealtimeEvent.Typing("bob", true))
        awaitUntil { repo.typingPeer.value == "bob" }
        repo.sendTyping(false)
        assertEquals(null, repo.typingPeer.value)
        // Even after the expiry window nothing reappears.
        delay(StringTelephoneRepository.TYPING_EXPIRY_MS + 100)
        assertEquals(null, repo.typingPeer.value)
        repo.stopRealtime()
    }

    @Test
    fun `a reaction frame updates the cached message`() = runBlocking {
        val cache = ChatCache()
        val fake = FakeRealtimeStream()
        val repo = repository(cache, fake)
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        cache.append("bob", ChatMessage("m1", "k1", true, "", "hey", 1, SendState.SENT))

        repo.startRealtime()
        fake.emit(RealtimeEvent.MessageReaction("m1", "bob", "bob", "👍", added = true))
        awaitUntil { cache.history("bob").single().reactions.containsKey("bob") }
        assertEquals(mapOf("bob" to "👍"), cache.history("bob").single().reactions)

        fake.emit(RealtimeEvent.MessageReaction("m1", "bob", "bob", "👍", added = false))
        awaitUntil { cache.history("bob").single().reactions.isEmpty() }
        repo.stopRealtime()
    }

    @Test
    fun `a deletion frame tombstones the cached message`() = runBlocking {
        val cache = ChatCache()
        val fake = FakeRealtimeStream()
        val repo = repository(cache, fake)
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        cache.append("bob", ChatMessage("m1", "k1", false, "", "secret", 1, SendState.SENT))

        repo.startRealtime()
        fake.emit(RealtimeEvent.MessageDeleted("m1", "alice", "bob", 77))
        awaitUntil { cache.history("bob").single().deleted }
        val deleted = cache.history("bob").single()
        assertTrue(deleted.deleted)
        assertEquals(77L, deleted.deletedAtEpochMs)
        assertEquals("bob", deleted.deletedBy)
        repo.stopRealtime()
    }

    @Test
    fun `an edit frame replaces the content and stamps the edited hint`() = runBlocking {
        val cache = ChatCache()
        val fake = FakeRealtimeStream()
        val repo = repository(cache, fake)
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        cache.append("bob", ChatMessage("m1", "k1", false, "", "helo", 1, SendState.SENT, readAtEpochMs = 5L))

        repo.startRealtime()
        fake.emit(RealtimeEvent.MessageEdited("m1", "alice", "hello", 99))
        awaitUntil { cache.history("bob").single().editedAtEpochMs == 99L }
        val edited = cache.history("bob").single()
        assertEquals("hello", edited.content)
        assertEquals(99L, edited.editedAtEpochMs)
        assertTrue(edited.canEdit == false, "the peer's edit must not make the message editable here")
        // The read receipt survives the edit (ADR-0010).
        assertEquals(5L, edited.readAtEpochMs)
        repo.stopRealtime()
    }

    @Test
    fun `presence frames carry last-seen into the matching contact`() = runBlocking {
        val fake = FakeRealtimeStream()
        val repo = repository(ChatCache(), fake)
        repo.seedForPreviews(
            MeResult("alice", "Alice"),
            listOf(ContactDto("bob", "Bob", "offline")),
        )
        repo.startRealtime()
        fake.emit(RealtimeEvent.Presence("bob", "offline", 7_000, lastSeenEpochMs = 6_000))
        awaitUntil { repo.contacts.value.contacts.first { it.username == "bob" }.lastSeenEpochMs == 6_000L }
        val bob = repo.contacts.value.contacts.first { it.username == "bob" }
        assertEquals("offline", bob.presence)
        assertEquals(6_000L, bob.lastSeenEpochMs)
        repo.stopRealtime()
    }

    @Test
    fun `a message-read frame from another device clears the unread badge and emits read-elsewhere`() = runBlocking {
        val cache = ChatCache()
        val fake = FakeRealtimeStream()
        val repo = repository(cache, fake)
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        repo.startRealtime()

        // A message arrives on this device (unread, badge set).
        fake.emit(RealtimeEvent.NewMessage("m1", "bob", "alice", "hello", 1_000, "k1"))
        awaitUntil { repo.unread.value["bob"] == 1 }

        // Another device of alice marked it read; the frame reaches this one too.
        val readElsewhere = mutableListOf<String>()
        val collector = launch(Dispatchers.Unconfined) { repo.readElsewhere.collect { readElsewhere += it } }
        fake.emit(RealtimeEvent.MessageRead(listOf("m1"), 5_000))

        awaitUntil { repo.unread.value.isEmpty() && readElsewhere.toList() == listOf("bob") }
        assertEquals(SendState.READ, cache.history("bob").single().state)
        assertEquals(5_000L, cache.history("bob").single().readAtEpochMs)
        collector.cancel()
        repo.stopRealtime()
    }

    @Test
    fun `socket reconnect catches up pairwise and group history with unread and read state`() = runBlocking {
        val cache = ChatCache()
        val fake = FakeRealtimeStream()
        val historyRequests = mutableListOf<String>()
        val repo = repository(cache, fake) { request ->
            when (request.url.encodedPath) {
                "/v1/contacts" -> response("""{"contacts":[{"username":"bob","displayName":"Bob","presence":"offline"}]}""")
                "/v1/groups" -> response("""[{"id":"group-1","name":"Group","creator":"bob","createdAt":1,"updatedAt":1,"members":[{"username":"alice","role":"MEMBER","joinedAt":1},{"username":"bob","role":"ADMIN","joinedAt":1}]}]""")
                "/v1/conversations/bob/messages" -> {
                    historyRequests += request.url.toString()
                    response("""{"messages":[${messageJson("m1", "missed")},{"id":"m2","sender":"bob","recipient":"alice","content":"already read","createdAt":2,"clientKey":"key-m2","readAt":50}],"nextCursor":null}""")
                }
                "/v1/groups/group-1/messages" -> {
                    historyRequests += request.url.toString()
                    response("""{"messages":[${messageJson("gm1", "group missed")}],"nextCursor":null}""")
                }
                else -> error("unexpected ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        repo.startRealtime()

        fake.emitConnection(1)
        delay(200)
        assertTrue(historyRequests.isEmpty(), "initial connect does not count old history as new unread")

        fake.emitConnection(2)
        awaitUntil {
            cache.history("bob").size == 2 && cache.history("group-1").size == 1 &&
                repo.unread.value == mapOf("bob" to 1, "group-1" to 1)
        }
        assertEquals(SendState.READ, cache.history("bob").single { it.serverId == "m2" }.state)
        assertEquals(50L, cache.history("bob").single { it.serverId == "m2" }.readAtEpochMs)

        fake.emitConnection(3)
        awaitUntil { historyRequests.count { it.contains("/conversations/") } == 2 }
        delay(200)
        assertEquals(mapOf("bob" to 1, "group-1" to 1), repo.unread.value, "duplicate catch-up cannot double-count unread")
    }

    @Test
    fun `failed optimistic delete restores the complete prior message`() = runBlocking {
        val cache = ChatCache()
        val fake = FakeRealtimeStream()
        var deleteFinished = false
        val repo = repository(cache, fake) { request ->
            when {
                request.method == "DELETE" -> {
                    deleteFinished = true
                    response("failed", code = 500)
                }
                request.method == "GET" -> response("""{"messages":[],"nextCursor":null}""")
                else -> error("unexpected ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        val original = ChatMessage(
            "m1", "k1", true, "alice", "original", 10, SendState.READ, readAtEpochMs = 20,
            reactions = mapOf("bob" to "👍"), replyToId = "parent", editedAtEpochMs = 30,
        )
        cache.append("bob", original)

        repo.deleteMessage("bob", original)
        awaitUntil { deleteFinished }
        delay(200)

        assertEquals(original, cache.history("bob").single())
    }

    @Test
    fun `failed optimistic group delete restores the complete prior message`() = runBlocking {
        val cache = ChatCache()
        val fake = FakeRealtimeStream()
        var deleteFinished = false
        val repo = repository(cache, fake) { request ->
            when {
                request.method == "DELETE" -> {
                    deleteFinished = true
                    response("failed", code = 500)
                }
                request.method == "GET" -> response("""{"messages":[],"nextCursor":null}""")
                else -> error("unexpected ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        val original = ChatMessage(
            "gm1", "gk1", true, "alice", "group original", 10, SendState.SENT,
            reactions = mapOf("bob" to "❤️"), readCount = 2, readBy = setOf("bob", "carol"), groupId = "group-1",
        )
        cache.append("group-1", original)

        repo.deleteGroupMessage("group-1", original)
        awaitUntil { deleteFinished }
        delay(200)

        assertEquals(original, cache.history("group-1").single())
    }

    @Test
    fun `pairwise history follows the cursor beyond fifty rows and searches the older page`() = runBlocking {
        val cache = ChatCache()
        val fake = FakeRealtimeStream()
        val requests = mutableListOf<String>()
        val repo = repository(cache, fake) { request ->
            requests += request.url.toString()
            when (request.url.queryParameter("cursor")) {
                null -> response("""{"messages":[${(1..50).joinToString(",") { messageJson("m$it", createdAt = it.toLong()) }}],"nextCursor":"page-2"}""")
                "page-2" -> response("""{"messages":[${messageJson("m51", "needle on page two", 51)}],"nextCursor":null}""")
                else -> error("unexpected cursor in ${request.url}")
            }
        }
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())

        repo.loadHistory("bob", "alice")
        awaitUntil { cache.history("bob").size == 51 }

        assertEquals(2, requests.size)
        assertTrue(requests[1].contains("cursor=page-2"))
        assertEquals(listOf("m51"), repo.search("bob", "needle").map { it.serverId })
    }

    @Test
    fun `group history follows the cursor beyond fifty rows`() = runBlocking {
        val cache = ChatCache()
        val fake = FakeRealtimeStream()
        val requests = mutableListOf<String>()
        val repo = repository(cache, fake) { request ->
            requests += request.url.toString()
            when (request.url.queryParameter("cursor")) {
                null -> response("""{"messages":[${(1..50).joinToString(",") { messageJson("g$it", createdAt = it.toLong()) }}],"nextCursor":"group-page-2"}""")
                "group-page-2" -> response("""{"messages":[${messageJson("g51", createdAt = 51)}],"nextCursor":null}""")
                else -> error("unexpected cursor in ${request.url}")
            }
        }
        repo.seedForPreviews(MeResult("alice", "Alice"), emptyList())

        repo.loadGroupHistory("group-1", "alice")
        awaitUntil { cache.history("group-1").size == 51 }

        assertEquals(2, requests.size)
        assertTrue(requests[1].contains("cursor=group-page-2"))
    }

    private suspend fun awaitUntil(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) delay(10)
    }

    private suspend fun awaitCount(
        cache: ChatCache,
        peer: String,
        count: Int,
    ): List<ChatMessage> = withTimeout(5_000) {
        while (cache.history(peer).size < count) delay(10)
        cache.history(peer)
    }
}
