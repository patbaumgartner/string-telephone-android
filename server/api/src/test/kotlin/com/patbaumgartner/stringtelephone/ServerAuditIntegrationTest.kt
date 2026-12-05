package com.patbaumgartner.stringtelephone

import com.patbaumgartner.stringtelephone.media.InMemoryMediaStore
import com.patbaumgartner.stringtelephone.media.MediaStore
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ServerAuditIntegrationTest {
    @Test
    fun `compose media defaults select in-memory store when credentials are blank`() {
        RunningServer(
            mapOf(
                "st.media.enabled" to "true",
                "st.media.bucket" to "garage",
                "st.media.endpoint" to "http://garage:3900",
                "st.media.region" to "garage",
                "st.media.path-style-access" to "true",
                "st.media.access-key" to "",
                "st.media.secret-key" to "",
            ),
        ).use { server ->
            assertIs<InMemoryMediaStore>(server.context.getBean(MediaStore::class.java))
        }
    }

    @Test
    fun `group creation rolls back when listed members exceed the cap`() {
        RunningServer().use { server ->
            server.login()
            val alice = server.create("alice", "Alice").getValue("apiToken").jsonPrimitive.content
            insertUsers(server, 32)
            val body = buildJsonObject {
                put("name", "Too large")
                putJsonArray("members") {
                    for (index in 0 until 32) add(kotlinx.serialization.json.JsonPrimitive(username(index)))
                }
            }

            val response = server.post("/v1/groups", body.toString(), alice)

            assertEquals(400, response.statusCode(), response.body())
            assertEquals(0, countRows(server, "groups"))
            assertEquals(0, countRows(server, "group_members"))
        }
    }

    @Test
    fun `concurrent member additions cannot exceed the cap`() {
        RunningServer().use { server ->
            server.login()
            val alice = server.create("alice", "Alice").getValue("apiToken").jsonPrimitive.content
            insertUsers(server, 32)
            val created = server.post("/v1/groups", """{"name":"Cap"}""", alice)
            assertEquals(201, created.statusCode(), created.body())
            val groupId = kotlinx.serialization.json.Json.parseToJsonElement(created.body())
                .jsonObject.getValue("id").jsonPrimitive.content
            val groups = server.context.getBean(Groups::class.java)
            for (index in 0 until 30) groups.addMember(groupId, username(index))
            pauseConcurrentCandidateInserts(server)

            val ready = CountDownLatch(2)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val futures = (30 until 32).map { index ->
                    pool.submit<Result<List<GroupMemberRecord>>> {
                        ready.countDown()
                        assertTrue(start.await(5, TimeUnit.SECONDS))
                        runCatching { groups.addMember(groupId, username(index)) }
                    }
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                start.countDown()
                val results = futures.map { it.get(15, TimeUnit.SECONDS) }

                assertEquals(1, results.count { it.isSuccess }, results.toString())
                assertEquals(1, results.count { it.exceptionOrNull() is IllegalArgumentException }, results.toString())
                assertEquals(Groups.MAX_MEMBERS, groups.members(groupId).size)
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `concurrent first starts keep exactly one active call`() {
        RunningServer().use { server ->
            server.login()
            val alice = server.create("alice", "Alice").getValue("apiToken").jsonPrimitive.content
            val bob = server.create("bob", "Bob").getValue("apiToken").jsonPrimitive.content
            val group = server.context.getBean(Groups::class.java).create("Race", "alice", listOf("bob"))
            val ready = CountDownLatch(2)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val futures = listOf(alice, bob).map { token ->
                    pool.submit<Int> {
                        ready.countDown()
                        assertTrue(start.await(5, TimeUnit.SECONDS))
                        server.post("/v1/groups/${group.group.id}/calls", "{}", token).statusCode()
                    }
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                start.countDown()
                val statuses = futures.map { it.get(15, TimeUnit.SECONDS) }
                assertEquals(setOf(200, 201), statuses.toSet(), statuses.toString())
                assertEquals(1, server.db.sql("SELECT count(*) FROM group_calls WHERE group_id = :id AND ended_at IS NULL")
                    .param("id", group.group.id).query(Int::class.java).single())
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `failed destroy stays pending until reconciliation succeeds`() {
        RunningServer().use { server ->
            server.login()
            val alice = server.create("alice", "Alice").getValue("apiToken").jsonPrimitive.content
            val group = server.context.getBean(Groups::class.java).create("Pending", "alice")
            val started = server.post("/v1/groups/${group.group.id}/calls", "{}", alice)
            val bridgeId = Json.parseToJsonElement(started.body()).jsonObject.getValue("bridgeId").jsonPrimitive.content
            val service = server.context.getBean(GroupCallService::class.java)
            server.pbx.destroyAvailable = false

            assertEquals(503, server.post("/v1/groups/${group.group.id}/calls/$bridgeId/leave", "", alice).statusCode())
            val pending = assertNotNull(service.activeCall(group.group.id, "alice"))
            assertNotNull(pending.endRequestedAt)
            assertTrue(server.pbx.conferences.containsKey(bridgeId))

            server.pbx.destroyAvailable = true
            service.reconcile()
            assertNull(service.activeCall(group.group.id, "alice"))
            assertFalse(server.pbx.conferences.containsKey(bridgeId))
        }
    }

    @Test
    fun `reconciliation reclaims an empty bridge after the dial grace`() {
        RunningServer().use { server ->
            server.login()
            val alice = server.create("alice", "Alice").getValue("apiToken").jsonPrimitive.content
            val group = server.context.getBean(Groups::class.java).create("Empty", "alice")
            val started = server.post("/v1/groups/${group.group.id}/calls", "{}", alice)
            assertEquals(201, started.statusCode(), started.body())
            server.db.sql("UPDATE group_calls SET started_at = 0 WHERE group_id = :id")
                .param("id", group.group.id).update()

            server.context.getBean(GroupCallService::class.java).reconcile()

            assertNull(server.context.getBean(GroupCallService::class.java).activeCall(group.group.id, "alice"))
        }
    }

    @Test
    fun `last leave restores an authorized PBX participant whose REST join was missed`() {
        RunningServer().use { server ->
            server.login()
            val alice = server.create("alice", "Alice").getValue("apiToken").jsonPrimitive.content
            server.create("bob", "Bob")
            val group = server.context.getBean(Groups::class.java).create("Missed join", "alice", listOf("bob"))
            val started = server.post("/v1/groups/${group.group.id}/calls", "{}", alice)
            assertEquals(201, started.statusCode(), started.body())
            val bridgeId = Json.parseToJsonElement(started.body()).jsonObject.getValue("bridgeId").jsonPrimitive.content
            server.pbx.conferences[bridgeId] = mutableListOf("alice", "bob")

            assertEquals(200, server.post("/v1/groups/${group.group.id}/calls/$bridgeId/leave", "", alice).statusCode())

            assertNotNull(server.context.getBean(GroupCallService::class.java).activeCall(group.group.id, "bob"))
            assertEquals(listOf("bob"), server.db.sql("SELECT username FROM group_call_participants WHERE bridge_id = :id AND left_at IS NULL ORDER BY username")
                .param("id", bridgeId).query(String::class.java).list())
            assertTrue(server.pbx.conferences.containsKey(bridgeId), "Bob's live SIP leg must not be kicked")
        }
    }

    @Test
    fun `reconciliation restores only authorized PBX participants missing from the database`() {
        RunningServer().use { server ->
            server.login()
            val alice = server.create("alice", "Alice").getValue("apiToken").jsonPrimitive.content
            server.create("bob", "Bob")
            server.create("mallory", "Mallory")
            val group = server.context.getBean(Groups::class.java).create("Restore", "alice", listOf("bob"))
            val started = server.post("/v1/groups/${group.group.id}/calls", "{}", alice)
            assertEquals(201, started.statusCode(), started.body())
            val bridgeId = Json.parseToJsonElement(started.body()).jsonObject.getValue("bridgeId").jsonPrimitive.content
            server.pbx.conferences[bridgeId] = mutableListOf("alice", "bob", "mallory")
            server.db.sql("UPDATE group_calls SET started_at = 0 WHERE bridge_id = :id").param("id", bridgeId).update()

            server.context.getBean(GroupCallService::class.java).reconcile()

            val participants = server.db.sql("SELECT username FROM group_call_participants WHERE bridge_id = :id AND left_at IS NULL ORDER BY username")
                .param("id", bridgeId).query(String::class.java).list()
            assertEquals(setOf("alice", "bob"), participants.toSet())
            assertFalse("mallory" in participants, "PBX presence must never restore a non-member")
            assertNotNull(server.context.getBean(GroupCallService::class.java).activeCall(group.group.id, "bob"))
        }
    }

    @Test
    fun `last leave does not revive an explicitly departed SIP leg`() {
        RunningServer().use { server ->
            server.login()
            val alice = server.create("alice", "Alice").getValue("apiToken").jsonPrimitive.content
            val bob = server.create("bob", "Bob").getValue("apiToken").jsonPrimitive.content
            val group = server.context.getBean(Groups::class.java).create("Departed", "alice", listOf("bob"))
            val started = server.post("/v1/groups/${group.group.id}/calls", "{}", alice)
            val bridgeId = Json.parseToJsonElement(started.body()).jsonObject.getValue("bridgeId").jsonPrimitive.content
            assertEquals(200, server.post("/v1/groups/${group.group.id}/calls/$bridgeId/join", "{}", bob).statusCode())
            server.pbx.conferences[bridgeId] = mutableListOf("alice", "bob")
            // Bob's explicit leave must remain authoritative even if his SIP BYE is still visible.
            assertEquals(200, server.post("/v1/groups/${group.group.id}/calls/$bridgeId/leave", "", bob).statusCode())

            assertEquals(200, server.post("/v1/groups/${group.group.id}/calls/$bridgeId/leave", "", alice).statusCode())

            assertNull(server.context.getBean(GroupCallService::class.java).activeCall(group.group.id, "alice"))
            assertFalse(server.pbx.conferences.containsKey(bridgeId))
            assertEquals(0, server.db.sql("SELECT count(*) FROM group_call_participants WHERE bridge_id = :id AND left_at IS NULL")
                .param("id", bridgeId).query(Int::class.java).single())
        }
    }

    @Test
    fun `scheduled reconciliation does not revive an explicitly departed SIP leg`() {
        RunningServer().use { server ->
            server.login()
            val alice = server.create("alice", "Alice").getValue("apiToken").jsonPrimitive.content
            val bob = server.create("bob", "Bob").getValue("apiToken").jsonPrimitive.content
            val group = server.context.getBean(Groups::class.java).create("No revival", "alice", listOf("bob"))
            val started = server.post("/v1/groups/${group.group.id}/calls", "{}", alice)
            val bridgeId = Json.parseToJsonElement(started.body()).jsonObject.getValue("bridgeId").jsonPrimitive.content
            assertEquals(200, server.post("/v1/groups/${group.group.id}/calls/$bridgeId/join", "{}", bob).statusCode())
            server.pbx.conferences[bridgeId] = mutableListOf("alice", "bob")
            assertEquals(200, server.post("/v1/groups/${group.group.id}/calls/$bridgeId/leave", "", bob).statusCode())
            server.db.sql("UPDATE group_calls SET started_at = 0 WHERE bridge_id = :id").param("id", bridgeId).update()

            server.context.getBean(GroupCallService::class.java).reconcile()

            assertNotNull(server.context.getBean(GroupCallService::class.java).activeCall(group.group.id, "alice"))
            assertEquals(listOf("alice"), server.db.sql(
                "SELECT username FROM group_call_participants WHERE bridge_id = :id AND left_at IS NULL",
            ).param("id", bridgeId).query(String::class.java).list())
        }
    }

    @Test
    fun `last leave orders its PBX snapshot against a concurrent join`() {
        RunningServer().use { server ->
            server.login()
            val alice = server.create("alice", "Alice").getValue("apiToken").jsonPrimitive.content
            server.create("bob", "Bob")
            val group = server.context.getBean(Groups::class.java).create("Ordered", "alice", listOf("bob"))
            val started = server.post("/v1/groups/${group.group.id}/calls", "{}", alice)
            val bridgeId = Json.parseToJsonElement(started.body()).jsonObject.getValue("bridgeId").jsonPrimitive.content
            val service = server.context.getBean(GroupCallService::class.java)
            server.pbx.conferences[bridgeId] = mutableListOf("alice")
            val snapshotStarted = CountDownLatch(1)
            val snapshotRelease = CountDownLatch(1)
            server.pbx.conferenceMembersStarted = snapshotStarted
            server.pbx.conferenceMembersRelease = snapshotRelease
            val pool = Executors.newFixedThreadPool(2)
            try {
                val leaving = pool.submit<Result<Unit>> { runCatching { service.leave(group.group.id, bridgeId, "alice") } }
                assertTrue(snapshotStarted.await(5, TimeUnit.SECONDS))
                val joining = pool.submit<Result<GroupCallRecord>> { runCatching { service.join(group.group.id, bridgeId, "bob") } }
                Thread.sleep(200)
                assertFalse(joining.isDone, "join must wait for the bridge's in-flight leave decision")

                snapshotRelease.countDown()

                assertTrue(leaving.get(15, TimeUnit.SECONDS).isSuccess)
                val joinError = assertIs<ApiFailure>(joining.get(15, TimeUnit.SECONDS).exceptionOrNull())
                assertEquals(HttpStatus.CONFLICT, joinError.status)
                assertFalse(server.pbx.conferences.containsKey(bridgeId))
                assertNull(service.activeCall(group.group.id, "alice"))
            } finally {
                snapshotRelease.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `SIP conference entrance rejects non-members and removed members`() {
        RunningServer().use { server ->
            server.login()
            val alice = server.create("alice", "Alice").getValue("apiToken").jsonPrimitive.content
            server.create("bob", "Bob")
            server.create("mallory", "Mallory")
            val groups = server.context.getBean(Groups::class.java)
            val group = groups.create("Callers", "alice", listOf("bob"))
            val started = server.post("/v1/groups/${group.group.id}/calls", "{}", alice)
            assertEquals(201, started.statusCode(), started.body())
            val bridgeId = Json.parseToJsonElement(started.body()).jsonObject
                .getValue("bridgeId").jsonPrimitive.content

            fun access(username: String, key: String = TEST_PASSPHRASE) = server.get(
                "/internal/pbx/conference-access?bridgeId=$bridgeId&username=$username",
                headers = mapOf("X-StringTelephone-PBX-Key" to key),
            )

            assertEquals("1", access("alice").body())
            assertEquals("1", access("bob").body(), "membership must not depend on a REST join record")
            assertEquals("0", access("mallory").body())
            assertEquals(401, access("alice", key = "wrong").statusCode())

            assertEquals(200, server.delete("/v1/groups/${group.group.id}/members/bob", alice).statusCode())
            assertEquals("0", access("bob").body(), "removal must revoke the next SIP entrance immediately")
            assertEquals("1", access("alice").body())
        }
    }

    @Test
    fun `migrated schema scopes one client key to each group`() {
        RunningServer().use { server ->
            server.login()
            server.create("alice", "Alice")
            server.create("bob", "Bob")
            val groups = server.context.getBean(Groups::class.java)
            val first = groups.create("First", "alice", listOf("bob"))
            val second = groups.create("Second", "alice", listOf("bob"))

            insertGroupMessage(server, "message-first", first.group.id, "shared-key")
            insertGroupMessage(server, "message-second", second.group.id, "shared-key")

            assertFailsWith<DataIntegrityViolationException> {
                insertGroupMessage(server, "message-duplicate", second.group.id, "shared-key")
            }
            val indexes = server.db.sql("SELECT indexname FROM pg_indexes WHERE tablename = 'messages'")
                .query(String::class.java).list()
            assertTrue("idx_messages_pair_client_key" in indexes)
            assertTrue("idx_messages_group_client_key" in indexes)
            val legacyConstraints = server.db.sql(
                "SELECT count(*) FROM pg_constraint WHERE conrelid = 'messages'::regclass " +
                    "AND conname = 'messages_sender_recipient_client_key_key'",
            ).query(Int::class.java).single()
            assertEquals(0, legacyConstraints)
        }
    }

    private fun insertGroupMessage(server: RunningServer, id: String, groupId: String, clientKey: String) {
        server.db.sql(
            "INSERT INTO messages(id, sender, recipient, content, created_at, client_key, group_id) " +
                "VALUES(:id, 'alice', '', '', 0, :clientKey, :groupId)",
        ).param("id", id).param("clientKey", clientKey).param("groupId", groupId).update()
    }

    private fun insertUsers(server: RunningServer, count: Int) {
        for (index in 0 until count) {
            val username = username(index)
            server.db.sql(
                "INSERT INTO users(id, username, display_name, active, api_token_hash, created_at) " +
                    "VALUES(:id, :username, :displayName, 1, 'unused', 0)",
            ).param("id", "user-$username").param("username", username)
                .param("displayName", username).update()
        }
    }

    private fun username(index: Int) = "member%02d".format(index)

    private fun countRows(server: RunningServer, table: String): Int {
        val sql = when (table) {
            "groups" -> "SELECT count(*) FROM groups"
            "group_members" -> "SELECT count(*) FROM group_members"
            else -> error("unsupported test table")
        }
        return server.db.sql(sql).query(Int::class.java).single()
    }

    private fun pauseConcurrentCandidateInserts(server: RunningServer) {
        server.db.sql(
            """
            CREATE FUNCTION st_pause_candidate_insert() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
            BEGIN
                PERFORM pg_sleep(0.5);
                RETURN NEW;
            END;
            ${'$'}${'$'}
            """.trimIndent(),
        ).update()
        server.db.sql(
            """
            CREATE TRIGGER st_pause_candidate_insert
            BEFORE INSERT ON group_members
            FOR EACH ROW WHEN (NEW.username IN ('member30', 'member31'))
            EXECUTE FUNCTION st_pause_candidate_insert()
            """.trimIndent(),
        ).update()
    }
}
