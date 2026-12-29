package com.patbaumgartner.android.stringtelephone.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * "Delete for me" (ADR-0011, Phase 10): the hide must survive a history
 * reload within the session and process death when a persistence store is
 * wired. The pre-fix bug re-added the hidden row whenever the authoritative
 * history replayed through [ChatCache.append].
 */
class ChatCacheHideLocallyTest {

    private fun serverMessage(id: String?, key: String, content: String, at: Long) =
        ChatMessage(
            serverId = id,
            clientKey = key,
            fromMe = false,
            content = content,
            sentAtEpochMs = at,
            state = SendState.SENT,
        )

    @Test
    fun `hidden message does not resurrect when history replays`() {
        val cache = ChatCache()
        cache.append("bob", serverMessage("srv-1", "k1", "secret", 100))

        assertTrue(cache.hideLocally("bob", "k1"))
        assertTrue(cache.history("bob").isEmpty())

        // The next conversation open reloads the same server row.
        cache.append("bob", serverMessage("srv-1", "k1", "secret", 100))
        assertTrue(cache.history("bob").isEmpty(), "hidden message must stay hidden")
    }

    @Test
    fun `hidden message does not resurrect via realtime frame`() {
        val cache = ChatCache()
        cache.append("bob", serverMessage("srv-1", "k1", "secret", 100))
        cache.hideLocally("bob", "k1")

        assertFalse(cache.appendRealtime("bob", serverMessage("srv-1", "k1", "secret", 100)))
        assertTrue(cache.history("bob").isEmpty())
    }

    @Test
    fun `hide persists across cache recreation when storage is wired`() {
        val store = FakeKeyValueStore()
        val cache = ChatCache(store)
        cache.append("bob", serverMessage("srv-7", "k1", "secret", 100))
        cache.hideLocally("bob", "k1")

        // Simulates process death: a fresh cache replays the same history row.
        val reborn = ChatCache(store)
        reborn.append("bob", serverMessage("srv-7", "k1", "secret", 100))
        assertTrue(reborn.history("bob").isEmpty(), "hidden id must survive restart")
    }

    @Test
    fun `hide without storage still holds within the session`() {
        val cache = ChatCache()
        cache.append("bob", serverMessage("srv-2", "k1", "hello", 100))
        cache.hideLocally("bob", "k1")
        cache.append("bob", serverMessage("srv-2", "k1", "hello", 100))
        assertTrue(cache.history("bob").isEmpty())
    }

    @Test
    fun `hideLocally returns false for unknown key`() {
        val cache = ChatCache()
        cache.append("bob", serverMessage("srv-3", "k1", "hello", 100))
        assertFalse(cache.hideLocally("bob", "missing"))
        assertFalse(cache.hideLocally("carol", "k1"))
        assertEquals(1, cache.history("bob").size)
    }

    @Test
    fun `messages without server id are hidden without persistence`() {
        val store = FakeKeyValueStore()
        val cache = ChatCache(store)
        cache.append("bob", serverMessage(null, "k1", "pending", 100))
        assertTrue(cache.hideLocally("bob", "k1"))
        assertTrue(cache.history("bob").isEmpty())
        assertTrue(store.map.isEmpty(), "nothing to persist for unsent rows")
    }
}

/** Minimal in-memory KeyValueStore fake for unit tests. */
private class FakeKeyValueStore : com.patbaumgartner.android.stringtelephone.security.KeyValueStore {
    val map = HashMap<String, String>()

    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String) {
        map[key] = value
    }

    override fun remove(key: String) {
        map.remove(key)
    }

    override fun keys(): Set<String> = map.keys.toSet()
    override fun clear() = map.clear()
}
