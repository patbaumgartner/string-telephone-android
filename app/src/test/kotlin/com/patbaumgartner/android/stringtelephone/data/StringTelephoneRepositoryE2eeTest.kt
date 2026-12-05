package com.patbaumgartner.android.stringtelephone.data

import com.patbaumgartner.android.stringtelephone.chat.ChatCache
import com.patbaumgartner.android.stringtelephone.chat.ChatMessage
import com.patbaumgartner.android.stringtelephone.chat.SendState
import com.patbaumgartner.android.stringtelephone.core.KyberPreKeyDto
import com.patbaumgartner.android.stringtelephone.core.KeyBundleDto
import com.patbaumgartner.android.stringtelephone.core.OneTimePreKeyDto
import com.patbaumgartner.android.stringtelephone.core.PeerKeyBundleDto
import com.patbaumgartner.android.stringtelephone.core.RealtimeEvent
import com.patbaumgartner.android.stringtelephone.core.SignedPreKeyDto
import com.patbaumgartner.android.stringtelephone.core.e2ee.E2eeEngine
import com.patbaumgartner.android.stringtelephone.network.CompanionApiClient
import com.patbaumgartner.android.stringtelephone.network.RealtimeStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

private val dummySigned = SignedPreKeyDto(1, "signed-pub", "signed-sig")
private val dummyKyber = KyberPreKeyDto(2, "kyber-pub", "kyber-sig")

/** End-to-end encryption seam tests (ADR-0015, Phase 22): the repository encrypts outgoing TEXT, decrypts incoming TEXT, fails honestly when a peer has no keys, and searches client-side over decrypted cache. */
class StringTelephoneRepositoryE2eeTest {

    /** Stand-in engine: encrypt returns a reversible marker envelope; `setChanged` flips identity-change warnings. */
    private class FakeE2eeEngine : E2eeEngine {
        override val identityKeyPublicBase64 = "fake-identity-base64"
        override val registrationId = 5
        private val sessions = mutableSetOf<String>()
        private val changed = mutableSetOf<String>()
        private val processCounts = mutableMapOf<String, Int>()
        private val savedIdentities = mutableMapOf<String, String>()
        var clearCount = 0
            private set

        fun processCount(peer: String): Int = processCounts[peer] ?: 0
        fun savedIdentity(peer: String): String? = savedIdentities[peer]

        override fun clear() {
            clearCount += 1
            sessions.clear()
            changed.clear()
            savedIdentities.clear()
        }

        fun setChanged(peer: String, changed: Boolean) {
            if (changed) this.changed += peer else this.changed.remove(peer)
        }

        override fun hasSession(peer: String) = sessions.contains(peer)
        override fun buildKeyBundle(oneTimePreKeyCount: Int): KeyBundleDto =
            KeyBundleDto(registrationId, identityKeyPublicBase64, dummySigned, dummyKyber, emptyList())
        override fun processPeerBundle(peer: String, bundle: PeerKeyBundleDto, oneTimePreKey: OneTimePreKeyDto?): kotlin.Result<Unit> {
            // Mirrors libsignal: a replaced identity key makes SessionBuilder
            // throw UntrustedIdentityException until the new key is accepted.
            if (peer in changed) return kotlin.Result.failure(IllegalStateException("untrusted identity for $peer"))
            sessions += peer
            savedIdentities[peer] = bundle.identityKey
            processCounts[peer] = (processCounts[peer] ?: 0) + 1
            return kotlin.Result.success(Unit)
        }
        override fun encrypt(peer: String, plaintext: String): kotlin.Result<String> =
            kotlin.Result.success("2:ok:$plaintext")
        override fun decrypt(peer: String, envelope: String): String? =
            if (envelope.startsWith("2:ok:")) envelope.substringAfter("2:ok:") else null
        override fun isIdentityTrusted(peer: String, identityKeyBase64: String) = !changed.contains(peer)
        override fun trustIdentity(peer: String, identityKeyBase64: String) {
            savedIdentities[peer] = identityKeyBase64
            changed.remove(peer)
        }
        override fun safetyNumber(peer: String): String? =
            "12345 67890 12345 67890 12345 67890 12345 67890 12345 67890"
        override fun identityChanged(peer: String): Boolean = changed.contains(peer)
        override fun clearIdentityChange(peer: String) { changed.remove(peer) }
    }

    /** In-memory stand-in for the websocket; [replay] avoids subscribe races. */
    private class FakeRealtimeStream : RealtimeStream {
        private val flow = kotlinx.coroutines.flow.MutableSharedFlow<RealtimeEvent>(replay = 16)
        override val events: kotlinx.coroutines.flow.SharedFlow<RealtimeEvent> = flow
        override val connectionGenerations = kotlinx.coroutines.flow.MutableSharedFlow<Long>()
        override fun connect() {}
        override fun disconnect() {}
        suspend fun emit(event: RealtimeEvent) = flow.emit(event)
    }

    private val me = com.patbaumgartner.android.stringtelephone.network.MeResult("alice", "Alice")

    private fun repository(
        cache: ChatCache,
        engine: E2eeEngine,
        stream: RealtimeStream,
        baseUrl: String = "https://phone.example.com",
        routes: (request: okhttp3.Request) -> okhttp3.Response?,
    ): StringTelephoneRepository {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            routes(chain.request()) ?: fail("unrouted request: ${chain.request().method} ${chain.request().url}")
        }.build()
        val client = CompanionApiClient(baseUrl, { "test-token" }, http)
        return StringTelephoneRepository(
            apiProvider = { client },
            chatCache = cache,
            realtimeFactory = { stream },
            e2ee = engine,
        )
    }

    private fun ok(body: String, code: Int = 200, message: String = "OK"): okhttp3.Response =
        okhttp3.Response.Builder()
            .request(okhttp3.Request.Builder().url("https://phone.example.com/x").get().build())
            .code(code)
            .message(message)
            .protocol(Protocol.HTTP_1_1)
            .body(body.toResponseBody())
            .build()

    private suspend fun awaitState(cache: ChatCache, peer: String, state: SendState) = withTimeout(5_000) {
        while (cache.history(peer).singleOrNull()?.state != state) delay(10)
        cache.history(peer)
    }

    private fun encryptedNewMessage(id: String, content: String, envelope: String?): RealtimeEvent.NewMessage =
        RealtimeEvent.NewMessage(id, "bob", "alice", content, 1_000, "$id-key", encrypted = true, envelope = envelope)

    @Test
    fun `sending encrypts for peer plus self, blanks content, and marks sent`() = runBlocking {
        val cache = ChatCache()
        val engine = FakeE2eeEngine()
        val stream = FakeRealtimeStream()
        val bodies = mutableListOf<String>()
        val repo = repository(cache, engine, stream) { request ->
            when {
                request.url.toString() == "https://phone.example.com/v1/keys/bob" -> ok(
                    """{"username":"bob","registrationId":7,"identityKey":"identity-bob","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":3}""")
                request.url.toString() == "https://phone.example.com/v1/keys/bob/one-time" -> ok(
                    """{"id":4,"publicKey":"otk-4"}""")
                request.url.toString() == "https://phone.example.com/v1/keys/me" -> ok(
                    """{"registrationId":7,"identityKey":"fake-identity-base64","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":3}""")
                request.url.toString().contains("/v1/conversations/bob/messages") && request.method == "POST" -> {
                    bodies.add(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                    ok(
                        """{"id":"srv-1","sender":"alice","recipient":"bob","content":"","createdAt":1,"clientKey":"k1"}""",
                        code = 201,
                        message = "Created",
                    )
                }
                else -> fail("unrouted: ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(me, emptyList())
        repo.startRealtime()

        repo.send("bob", "hello") {}
        awaitState(cache, "bob", SendState.SENT)

        val stored = cache.history("bob").single()
        assertEquals("srv-1", stored.serverId)
        assertEquals(SendState.SENT, stored.state)
        // Encrypt happened for both participants; envelopes present for both.
        assertTrue(engine.hasSession("bob") && engine.hasSession("alice"))
        assertEquals("fake-identity-base64", engine.savedIdentity("alice"))
        assertEquals(1, bodies.size)
        val body = bodies.single()
        // `content` defaults to "" so the serializer omits it entirely when
        // blanked — its absence proves plaintext never left the device.
        assertFalse(body.contains("\"content\""), "content field must be omitted when E2EE envelopes are present: $body")
        assertTrue(body.contains("\"bob\":\"2:ok:hello\"") && body.contains("\"alice\":\"2:ok:hello\""), "envelopes for both participants: $body")
        assertTrue(engine.decrypt("bob", "2:ok:hello") == "hello")
        repo.stopRealtime()
    }

    @Test
    fun `stale self bundle cannot create a session or save the old identity`() = runBlocking {
        val cache = ChatCache()
        val engine = FakeE2eeEngine()
        val stream = FakeRealtimeStream()
        var posted = false
        var sendResult: Boolean? = null
        val repo = repository(cache, engine, stream) { request ->
            when {
                request.url.encodedPath == "/v1/keys/bob" -> ok(
                    """{"username":"bob","registrationId":7,"identityKey":"identity-bob","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":3}""")
                request.url.encodedPath == "/v1/keys/bob/one-time" -> ok("""{"id":4,"publicKey":"otk-4"}""")
                request.url.encodedPath == "/v1/keys/me" -> ok(
                    """{"registrationId":7,"identityKey":"old-install-identity","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":3}""")
                request.url.encodedPath.endsWith("/messages") && request.method == "POST" -> {
                    posted = true
                    ok("""{"id":"srv-1","sender":"alice","recipient":"bob","content":"","createdAt":1,"clientKey":"k1"}""", code = 201)
                }
                else -> fail("unrouted: ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(me, emptyList())

        repo.send("bob", "hello") { sendResult = it }
        withTimeout(5_000) { while (sendResult == null) delay(10) }

        assertEquals(false, sendResult)
        assertFalse(posted)
        assertEquals(SendState.FAILED, cache.history("bob").single().state)
        assertEquals(0, engine.processCount("alice"))
        assertFalse(engine.hasSession("alice"))
        assertEquals(null, engine.savedIdentity("alice"))
    }

    @Test
    fun `send fails honestly when the peer has no keys and nothing is POSTed`() = runBlocking {
        val cache = ChatCache()
        val engine = FakeE2eeEngine()
        val stream = FakeRealtimeStream()
        var posted = false
        val repo = repository(cache, engine, stream) { request ->
            if (request.url.toString().startsWith("https://phone.example.com/v1/keys/")) {
                ok("", code = 404, message = "Not Found")
            } else {
                posted = true
                fail("must not POST when peer keys are missing: ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(me, emptyList())

        repo.send("bob", "hello") {}
        awaitState(cache, "bob", SendState.FAILED)
        assertFalse(posted)
        assertEquals(SendState.FAILED, cache.history("bob").single().state)
        repo.stopRealtime()
    }

    @Test
    fun `encrypted incoming frame decrypts into cache and the incoming message`() = runBlocking {
        val cache = ChatCache()
        val engine = FakeE2eeEngine()
        val stream = FakeRealtimeStream()
        val repo = repository(cache, engine, stream) { _ -> null }
        repo.seedForPreviews(me, emptyList())
        val incoming = mutableListOf<IncomingMessage>()
        val collector = launch(Dispatchers.Unconfined) { repo.incomingMessages.collect { incoming += it } }

        repo.startRealtime()
        stream.emit(encryptedNewMessage("m1", "", "2:ok:secret from bob"))

        val history = withTimeout(5_000) {
            while (cache.history("bob").isEmpty()) delay(10)
            cache.history("bob")
        }
        assertEquals(1, history.size)
        assertEquals("secret from bob", history.single().content)
        // The cache write and the flow emission are separate steps; await the
        // emission instead of racing it.
        val emitted = withTimeout(5_000) {
            while (incoming.isEmpty()) delay(10)
            incoming.single()
        }
        assertEquals("secret from bob", emitted.content)
        collector.cancel()
        repo.stopRealtime()
    }

    @Test
    fun `undecryptable envelope shows the placeholder, never garbage`() = runBlocking {
        val cache = ChatCache()
        val engine = FakeE2eeEngine()
        val stream = FakeRealtimeStream()
        val repo = repository(cache, engine, stream) { _ -> null }
        repo.seedForPreviews(me, emptyList())
        repo.startRealtime()

        stream.emit(encryptedNewMessage("m2", "", "not-an-envelope"))

        val history = withTimeout(5_000) {
            while (cache.history("bob").isEmpty()) delay(10)
            cache.history("bob")
        }
        assertEquals(StringTelephoneRepository.UNDECRYPTABLE_CONTENT, history.single().content)
        repo.stopRealtime()
    }

    @Test
    fun `identity change surfaces a warning and acknowledge clears it and accepts the new key`() = runBlocking {
        val cache = ChatCache()
        val engine = FakeE2eeEngine()
        val stream = FakeRealtimeStream()
        val repo = repository(cache, engine, stream) { request ->
            when {
                request.url.toString() == "https://phone.example.com/v1/keys/bob" -> ok(
                    """{"username":"bob","registrationId":7,"identityKey":"identity-bob-rotated","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":3}""")
                request.url.toString() == "https://phone.example.com/v1/keys/bob/one-time" -> ok(
                    """{"id":4,"publicKey":"otk-4"}""")
                else -> fail("unrouted: ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(me, emptyList())
        repo.startRealtime()

        engine.setChanged("bob", true)
        stream.emit(encryptedNewMessage("m3", "", "2:ok:changed-key text"))

        withTimeout(5_000) { while (repo.identityWarnings.value.isEmpty()) delay(10) }
        assertTrue(repo.identityWarnings.value.contains("bob"))
        assertFalse(engine.isIdentityTrusted("bob", "identity-bob-rotated"))

        repo.acknowledgeIdentityChange("bob")
        // "I verified it" accepts the published key and completes a fresh
        // handshake through the repository before the warning is cleared.
        withTimeout(5_000) {
            while (repo.identityWarnings.value.isNotEmpty() || !engine.isIdentityTrusted("bob", "identity-bob-rotated")) delay(10)
        }
        assertEquals(1, engine.processCount("bob"))
        assertTrue(engine.hasSession("bob"))
        repo.stopRealtime()
    }

    @Test
    fun `send to a peer whose identity changed fails honestly and still raises the warning`() = runBlocking {
        val cache = ChatCache()
        val engine = FakeE2eeEngine()
        val stream = FakeRealtimeStream()
        var posted = false
        val repo = repository(cache, engine, stream) { request ->
            when {
                request.url.toString() == "https://phone.example.com/v1/keys/bob" -> ok(
                    """{"username":"bob","registrationId":7,"identityKey":"identity-bob-rotated","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":3}""")
                request.url.toString() == "https://phone.example.com/v1/keys/bob/one-time" -> ok(
                    """{"id":4,"publicKey":"otk-4"}""")
                request.url.toString().contains("/v1/conversations/bob/messages") -> {
                    posted = true
                    fail("must not POST when the changed identity makes the handshake fail")
                }
                else -> fail("unrouted: ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(me, emptyList())
        repo.startRealtime()
        // The stored identity differs from the freshly published one.
        engine.setChanged("bob", true)

        repo.send("bob", "hello") {}
        awaitState(cache, "bob", SendState.FAILED)
        assertFalse(posted, "no plaintext may leave the device")
        assertEquals(SendState.FAILED, cache.history("bob").single().state)
        // ADR-0015 §3: the banner surfaces even though the send failed —
        // libsignal refuses the handshake for the untrusted identity.
        assertTrue(repo.identityWarnings.value.contains("bob"))
        repo.stopRealtime()
    }

    @Test
    fun `stale self bundle cannot be acknowledged into a trusted identity`() = runBlocking {
        val engine = FakeE2eeEngine()
        var ownKeysReads = 0
        val repo = repository(ChatCache(), engine, FakeRealtimeStream()) { request ->
            when (request.url.encodedPath) {
                "/v1/keys/me" -> {
                    ownKeysReads += 1
                    ok("""{"registrationId":7,"identityKey":"old-install-identity","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":3}""")
                }
                else -> fail("unrouted: ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(me, emptyList())
        engine.setChanged("alice", true)

        repo.acknowledgeIdentityChange("alice")
        withTimeout(5_000) { while (ownKeysReads == 0) delay(10) }
        delay(300)

        assertEquals(null, engine.savedIdentity("alice"))
        assertEquals(0, engine.processCount("alice"))
        assertFalse(engine.hasSession("alice"))
        assertTrue(engine.identityChanged("alice"))
    }

    @Test
    fun `established session observes rotation blocks and acknowledgement rebuilds through repository`() = runBlocking {
        val cache = ChatCache()
        val engine = FakeE2eeEngine()
        val stream = FakeRealtimeStream()
        var publishedIdentity = "identity-bob-original"
        var consumedPrekeys = 0
        val repo = repository(cache, engine, stream) { request ->
            when {
                request.url.toString() == "https://phone.example.com/v1/keys/bob" -> ok(
                    """{"username":"bob","registrationId":7,"identityKey":"$publishedIdentity","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":3}""")
                request.url.toString() == "https://phone.example.com/v1/keys/bob/one-time" -> {
                    consumedPrekeys += 1
                    ok("""{"id":$consumedPrekeys,"publicKey":"otk-$consumedPrekeys"}""")
                }
                request.url.toString() == "https://phone.example.com/v1/keys/me" -> ok(
                    """{"registrationId":7,"identityKey":"fake-identity-base64","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":3}""")
                request.url.toString().contains("/v1/conversations/bob/messages") && request.method == "POST" ->
                    ok("""{"id":"srv-$consumedPrekeys","sender":"alice","recipient":"bob","content":"","createdAt":1,"clientKey":"k1"}""", code = 201)
                else -> fail("unrouted: ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(me, emptyList())

        repo.send("bob", "before rotation") {}
        withTimeout(5_000) { while (cache.history("bob").singleOrNull()?.state != SendState.SENT) delay(10) }
        assertEquals(1, engine.processCount("bob"))
        assertEquals(1, consumedPrekeys)

        publishedIdentity = "identity-bob-rotated"
        engine.setChanged("bob", true)
        repo.send("bob", "must stay blocked") {}
        withTimeout(5_000) { while (cache.history("bob").lastOrNull()?.state != SendState.FAILED) delay(10) }
        assertTrue(repo.identityWarnings.value.contains("bob"))
        assertEquals(1, consumedPrekeys, "an unacknowledged rotation must not consume a fresh prekey")

        repo.acknowledgeIdentityChange("bob")
        withTimeout(5_000) {
            while (engine.processCount("bob") != 2 || repo.identityWarnings.value.isNotEmpty()) delay(10)
        }
        assertEquals(2, consumedPrekeys, "acknowledgement runs a fresh PQXDH handshake")

        val blocked = cache.history("bob").last()
        repo.resend("bob", blocked)
        withTimeout(5_000) { while (cache.history("bob").lastOrNull()?.state != SendState.SENT) delay(10) }
        repo.stopRealtime()
    }

    @Test
    fun `reinstall retires colliding prekeys and publishes a different identity even above the floor`() = runBlocking {
        val cache = ChatCache()
        val engine = FakeE2eeEngine()
        val stream = FakeRealtimeStream()
        var retired = 0
        var published = false
        val repo = repository(cache, engine, stream) { request ->
            when {
                request.url.toString() == "https://phone.example.com/v1/keys/me" -> ok(
                    """{"registrationId":7,"identityKey":"old-install-identity","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":12}""")
                request.url.toString() == "https://phone.example.com/v1/keys/alice/one-time" -> {
                    retired += 1
                    ok("""{"id":$retired,"publicKey":"old-key-$retired"}""")
                }
                request.url.toString() == "https://phone.example.com/v1/keys" && request.method == "PUT" -> {
                    published = true
                    ok("", code = 204)
                }
                else -> fail("unrouted: ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(me, emptyList())

        repo.publishE2eeKeys()
        withTimeout(5_000) { while (!published) delay(10) }

        assertEquals(12, retired)
        assertTrue(published)
    }

    @Test
    fun `sign out wipes protocol state before the same peer is used on another account and server`() = runBlocking {
        val cache = ChatCache()
        val engine = FakeE2eeEngine()
        val stream = FakeRealtimeStream()
        val routes: (okhttp3.Request) -> okhttp3.Response = { request ->
            when {
                request.url.encodedPath == "/v1/keys/bob" -> ok(
                    """{"username":"bob","registrationId":7,"identityKey":"identity-bob","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":3}""")
                request.url.encodedPath == "/v1/keys/bob/one-time" -> ok("""{"id":4,"publicKey":"otk-4"}""")
                request.url.encodedPath == "/v1/keys/me" -> ok(
                    """{"registrationId":7,"identityKey":"fake-identity-base64","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":3}""")
                request.url.encodedPath.endsWith("/messages") && request.method == "POST" ->
                    ok("""{"id":"srv-1","sender":"alice","recipient":"bob","content":"","createdAt":1,"clientKey":"k1"}""", code = 201)
                else -> fail("unrouted: ${request.method} ${request.url}")
            }
        }
        val first = repository(cache, engine, stream, routes = routes)
        first.seedForPreviews(me, emptyList())
        first.send("bob", "first account") {}
        withTimeout(5_000) { while (cache.history("bob").singleOrNull()?.state != SendState.SENT) delay(10) }
        assertTrue(engine.hasSession("bob"))

        first.clearSession()
        assertEquals(1, engine.clearCount)
        assertFalse(engine.hasSession("bob"))

        val second = repository(cache, engine, stream, baseUrl = "https://other.example.com", routes = routes)
        second.seedForPreviews(com.patbaumgartner.android.stringtelephone.network.MeResult("carol", "Carol"), emptyList())
        second.send("bob", "second account") {}
        withTimeout(5_000) { while (cache.history("bob").singleOrNull()?.state != SendState.SENT) delay(10) }
        assertEquals(2, engine.processCount("bob"), "the second account must run a new handshake, not reuse the old ratchet")
    }

    @Test
    fun `search runs client-side over decrypted cache`() = runBlocking {
        val cache = ChatCache()
        val engine = FakeE2eeEngine()
        val stream = FakeRealtimeStream()
        val repo = repository(cache, engine, stream) { _ -> null }
        repo.seedForPreviews(me, emptyList())

        cache.append("bob", ChatMessage("m1", "k1", false, "", "hello world", 1, SendState.SENT))
        cache.append("bob", ChatMessage("m2", "k2", true, "", "goodbye world", 2, SendState.SENT))
        cache.append("carol", ChatMessage("m3", "k3", false, "", "hello carol", 3, SendState.SENT))

        val results = repo.search("bob", "world")
        assertEquals(2, results.size)
        assertTrue(results.all { it.content.contains("world", ignoreCase = true) })
        assertTrue(results.all { it.serverId in listOf("m1", "m2") })
    }

    @Test
    fun `reinstall also replaces a different identity below the prekey floor`() = runBlocking {
        val engine = FakeE2eeEngine()
        var retired = 0
        var published = false
        val repo = repository(ChatCache(), engine, FakeRealtimeStream()) { request ->
            when {
                request.url.toString() == "https://phone.example.com/v1/keys/me" -> ok(
                    """{"registrationId":7,"identityKey":"old-install-identity","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":2}""")
                request.url.toString() == "https://phone.example.com/v1/keys/alice/one-time" -> {
                    retired += 1
                    ok("""{"id":$retired,"publicKey":"old-key-$retired"}""")
                }
                request.url.toString() == "https://phone.example.com/v1/keys" && request.method == "PUT" -> {
                    published = true
                    ok("", code = 204)
                }
                else -> fail("unrouted: ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(me, emptyList())
        repo.publishE2eeKeys()
        withTimeout(5_000) { while (!published) delay(10) }
        assertEquals(2, retired)
    }

    @Test
    fun `matching identity above the floor does not retire or republish valid keys`() = runBlocking {
        val requests = mutableListOf<String>()
        val repo = repository(ChatCache(), FakeE2eeEngine(), FakeRealtimeStream()) { request ->
            requests += "${request.method} ${request.url.encodedPath}"
            ok("""{"registrationId":7,"identityKey":"fake-identity-base64","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":12}""")
        }
        repo.seedForPreviews(me, emptyList())
        repo.publishE2eeKeys()
        delay(300)
        assertEquals(listOf("GET /v1/keys/me"), requests)
    }

    @Test
    fun `publishE2eeKeys publishes the bundle when one-time prekeys are below the floor`() = runBlocking {
        val cache = ChatCache()
        val engine = FakeE2eeEngine()
        val stream = FakeRealtimeStream()
        var published = false
        val repo = repository(cache, engine, stream) { request ->
            when {
                request.url.toString() == "https://phone.example.com/v1/keys/me" -> ok(
                    """{"registrationId":7,"identityKey":"fake-identity-base64","signedPreKey":{"id":1,"publicKey":"signed-pub","signature":"signed-sig"},"kyberPreKey":{"id":2,"publicKey":"kyber-pub","signature":"kyber-sig"},"oneTimePrekeyCount":3}""")
                request.url.toString() == "https://phone.example.com/v1/keys" && request.method == "PUT" -> {
                    published = true
                    ok("", code = 204, message = "No Content")
                }
                else -> fail("unrouted: ${request.method} ${request.url}")
            }
        }
        repo.seedForPreviews(me, emptyList())
        repo.publishE2eeKeys()
        withTimeout(5_000) { while (!published) delay(10) }
        assertTrue(published)
        repo.stopRealtime()
    }
}
