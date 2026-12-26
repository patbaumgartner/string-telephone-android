package com.patbaumgartner.stringtelephone

import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import kotlin.test.assertEquals

const val TEST_PASSPHRASE = "fixture-robin-maple-meadow-lantern-pebble-willow-scarlet-1234"

class FakePbx : PbxGateway {
    @Volatile var available = true
    @Volatile var destroyAvailable = true
    @Volatile var conferenceMembersStarted: CountDownLatch? = null
    @Volatile var conferenceMembersRelease: CountDownLatch? = null
    var applied = emptyList<PbxAccount>()
    var settings = PbxSettings()
    val disconnected = mutableListOf<String>()
    /** Asterisk DeviceState per endpoint; registered endpoints default to "Not in use". */
    val deviceStates = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Open confbridge bridges and their member lists (ADR-0014). */
    val conferences = java.util.concurrent.ConcurrentHashMap<String, MutableList<String>>()
    private fun checkAvailable() { if (!available) throw PbxUnavailable("Test PBX is unreachable") }
    override fun apply(accounts: List<PbxAccount>, settings: PbxSettings) {
        checkAvailable()
        AsteriskConfig.endpoints(accounts, settings)
        applied = accounts
        this.settings = settings
    }
    override fun disconnect(username: String) { checkAvailable(); disconnected += username }
    override fun isCurrent(accounts: List<PbxAccount>, settings: PbxSettings): Boolean {
        checkAvailable()
        return applied == accounts && this.settings == settings
    }
    override fun status(): PbxStatus {
        checkAvailable()
        return PbxStatus(applied.map { EndpointStatus(it.username, deviceStates[it.username] ?: "Not in use", 0) }, 0)
    }
    override fun openConference(bridgeId: String, withVideo: Boolean) {
        checkAvailable()
        conferences.computeIfAbsent(bridgeId) { mutableListOf() }
    }
    override fun destroyConference(bridgeId: String) {
        checkAvailable()
        if (!destroyAvailable) throw PbxUnavailable("Test PBX cannot destroy conferences")
        conferences.remove(bridgeId)
    }
    override fun conferenceMembers(bridgeId: String): List<String> {
        checkAvailable()
        conferenceMembersStarted?.countDown()
        if (conferenceMembersRelease?.await(5, TimeUnit.SECONDS) == false) {
            throw PbxUnavailable("Timed out waiting for the test participant snapshot")
        }
        return conferences[bridgeId]?.toList() ?: emptyList()
    }
}

@TestConfiguration(proxyBeanMethods = false)
class FakePbxConfiguration {
    @Bean @Primary fun fakePbx() = FakePbx()
}

class RunningServer(extra: Map<String, String> = emptyMap(), val http: HttpClient = HttpClient.newBuilder()
    .cookieHandler(CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)).connectTimeout(Duration.ofSeconds(5)).build()) : AutoCloseable {
    val context = SpringApplicationBuilder(StringTelephoneServer::class.java, FakePbxConfiguration::class.java).run(
        *(mapOf("server.port" to "0", "server.shutdown" to "immediate",
            "server.servlet.session.cookie.secure" to "false",
            "st.admin.username" to "operator", "st.admin.password" to TEST_PASSPHRASE, "st.pbx.password" to TEST_PASSPHRASE,
            "logging.level.root" to "ERROR") + TestPostgres.springArgs() + extra).map { "--${it.key}=${it.value}" }.toTypedArray(),
    )
    val base = "http://localhost:${context.environment.getProperty("local.server.port")}"
    val pbx = context.getBean(FakePbx::class.java)

    /** Direct SQL for assertions that must observe committed state, not a DTO. */
    val db: org.springframework.jdbc.core.simple.JdbcClient = context.getBean(org.springframework.jdbc.core.simple.JdbcClient::class.java)
    var csrf = ""

    fun get(path: String, bearer: String? = null, headers: Map<String, String> = emptyMap()): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("$base$path")).timeout(Duration.ofSeconds(15))
        bearer?.let { builder.header("Authorization", "Bearer $it") }
        headers.forEach(builder::header)
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    fun post(path: String, body: String, bearer: String? = null, csrf: Boolean = true, form: Boolean = false): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("$base$path")).timeout(Duration.ofSeconds(15))
            .header("Content-Type", if (form) "application/x-www-form-urlencoded" else "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        if (csrf && this.csrf.isNotEmpty()) builder.header("X-CSRF-TOKEN", this.csrf)
        bearer?.let { builder.header("Authorization", "Bearer $it") }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    fun put(path: String, body: String, bearer: String? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("$base$path")).timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(body))
        bearer?.let { builder.header("Authorization", "Bearer $it") }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    fun delete(path: String, bearer: String? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("$base$path")).timeout(Duration.ofSeconds(15))
            .DELETE()
        bearer?.let { builder.header("Authorization", "Bearer $it") }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    /** Multipart upload with raw bytes (used for media uploads); returns the raw body bytes. */
    fun postMultipart(path: String, peer: String, fileName: String, contentType: String, bytes: ByteArray, bearer: String): HttpResponse<ByteArray> =
        postMultipartFields(path, listOf("peer" to peer), fileName, contentType, bytes, bearer)

    /** Multipart upload scoped to a group (Phase 21): the form carries groupId instead of peer. */
    fun postMultipartGroup(path: String, groupId: String, fileName: String, contentType: String, bytes: ByteArray, bearer: String): HttpResponse<ByteArray> =
        postMultipartFields(path, listOf("groupId" to groupId), fileName, contentType, bytes, bearer)

    private fun postMultipartFields(path: String, fields: List<Pair<String, String>>, fileName: String, contentType: String, bytes: ByteArray, bearer: String): HttpResponse<ByteArray> {
        val boundary = "----stit" + System.nanoTime()
        val head = (fields.joinToString("") { "--$boundary\r\nContent-Disposition: form-data; name=\"${it.first}\"\r\n\r\n${it.second}\r\n" } +
            "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\n" +
            "Content-Type: $contentType\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
        val tail = "\r\n--$boundary--\r\n".toByteArray()
        val body = java.io.ByteArrayOutputStream().apply { write(head); write(bytes); write(tail) }.toByteArray()
        val builder = HttpRequest.newBuilder(URI("$base$path")).timeout(Duration.ofSeconds(30))
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
        builder.header("Authorization", "Bearer $bearer")
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    fun login() {
        csrf = csrfToken(get("/admin/login").body())
        val response = post("/admin/login", "username=operator&password=${URLEncoder.encode(TEST_PASSPHRASE, Charsets.UTF_8)}&_csrf=$csrf", form = true)
        assertEquals(302, response.statusCode())
        val page = get("/admin/")
        assertEquals(200, page.statusCode(), page.body())
        csrf = csrfToken(page.body())
    }

    fun create(username: String, displayName: String, sipPassword: String? = null): JsonObject {
        val body = buildJsonObject {
            put("username", username); put("displayName", displayName)
            sipPassword?.let { put("sipPassword", it) }
        }
        val response = post("/v1/admin/create-user", body.toString())
        assertEquals(201, response.statusCode(), response.body())
        return Json.parseToJsonElement(response.body()).jsonObject
    }

    override fun close() {
        context.close()
    }
}

fun csrfToken(html: String): String =
    Regex("""name="_csrf"[^>]*value="([^"]+)"""").find(html)?.groupValues?.get(1) ?: error("CSRF token missing from rendered form")
