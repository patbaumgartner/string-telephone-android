package com.patbaumgartner.stringtelephone

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.serialization.json.*

fun main(args: Array<String>) {
    val expected = mapOf("list-users" to 1, "create-user" to 3, "revoke-user" to 2, "enable-user" to 2, "reset-user" to 2, "reconcile" to 1)
    if (args.isEmpty() || expected[args[0]] != args.size) {
        println("Usage: stringtelephone-provision list-users | create-user <username> <display-name> | revoke-user <username> | enable-user <username> | reset-user <username> | reconcile")
        kotlin.system.exitProcess(2)
    }
    try {
        val admin = AdminClient(
            System.getenv("API_URL") ?: "http://localhost:8080",
            System.getenv("ADMIN_USERNAME").orEmpty(),
            System.getenv("ADMIN_PASSWORD").orEmpty(),
        )
        admin.login()
        when (args[0]) {
            "list-users" -> {
                val result = admin.request("list-users").jsonObject.getValue("users").jsonArray
                result.forEach { element ->
                    val user = element.jsonObject
                    println("${user.getValue("username").jsonPrimitive.content}\t${user.getValue("displayName").jsonPrimitive.content}\tactive=${user.getValue("active")}")
                }
            }
            "create-user", "reset-user" -> {
                val body = buildJsonObject {
                    put("username", args[1])
                    if (args[0] == "create-user") put("displayName", args[2])
                }
                val result = admin.request(args[0], body).jsonObject
                println("api_token=${result.getValue("apiToken").jsonPrimitive.content}")
                println("sip_secret=${result.getValue("sipSecret").jsonPrimitive.content}")
                if (!result.getValue("ready").jsonPrimitive.boolean) {
                    System.err.println("PBX provisioning is pending. Save these credentials and reconcile before using the account.")
                    kotlin.system.exitProcess(1)
                }
                println("PBX configured and verified")
            }
            "revoke-user" -> {
                admin.request("revoke-user", buildJsonObject { put("username", args[1]) })
                println("revoked ${args[1]}; API, SIP and calls disconnected")
            }
            "enable-user" -> {
                admin.request("set-enabled", buildJsonObject { put("username", args[1]); put("enabled", true) })
                println("enabled ${args[1]}")
            }
            "reconcile" -> {
                admin.request("pbx/reconcile", buildJsonObject {})
                println("PBX configured and verified")
            }
        }
    } catch (error: IllegalArgumentException) {
        System.err.println(error.message)
        kotlin.system.exitProcess(1)
    } catch (error: java.io.IOException) {
        System.err.println("Administration request failed. Check API_URL and server availability.")
        kotlin.system.exitProcess(1)
    }
}

private class AdminClient(private val base: String, private val username: String, private val password: String) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .build()
    private var csrf = ""
    private var sessionCookie = ""

    init {
        val uri = URI(base)
        require(uri.scheme == "https" || (uri.scheme == "http" && uri.host in setOf("localhost", "127.0.0.1", "::1"))) {
            "API_URL must use HTTPS except on loopback"
        }
        require(username.isNotBlank() && password.isNotBlank()) { "ADMIN_USERNAME and ADMIN_PASSWORD are required" }
    }

    fun login() {
        // First request to get CSRF token and session cookie
        var response = send("/admin/login")
        csrf = token(response.body())
        
        // Capture the JSESSIONID cookie from Set-Cookie header
        response.headers().allValues("Set-Cookie").filter { it.startsWith("JSESSIONID=") }
            .forEach { cookie ->
                sessionCookie = cookie.split(";")[0].split("=").let { if (it.size >= 2) "${it[0]}=${it[1]}" else cookie }
            }
        
        val form = mapOf("username" to username, "password" to password, "_csrf" to csrf)
            .entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, Charsets.UTF_8)}" }
        val login = send("/admin/login", form, "application/x-www-form-urlencoded")
        // Spring Security redirects a successful form login with 302; Spring Boot 4 /
        // Spring Security 7 answer 303 See Other. Both are success here; only a Location
        // carrying "error" (the failureUrl) means rejection.
        require(login.statusCode() == 302 || login.statusCode() == 303) {
            "Admin sign-in failed with status ${login.statusCode()}. Check ADMIN_USERNAME and ADMIN_PASSWORD."
        }
        require(!login.headers().firstValue("Location").orElse("").contains("error")) {
            "Admin sign-in failed. Check ADMIN_USERNAME and ADMIN_PASSWORD."
        }
        // Capture session cookie from login response
        login.headers().allValues("Set-Cookie").filter { it.startsWith("JSESSIONID=") }
            .forEach { cookie ->
                sessionCookie = cookie.split(";")[0].split("=").let { if (it.size >= 2) "${it[0]}=${it[1]}" else cookie }
            }
        
        val page = send("/admin/")
        require(page.statusCode() == 200) { "Unable to load administration after sign-in" }
        csrf = token(page.body())
    }

    fun request(action: String, body: JsonObject? = null): JsonElement {
        val response = send("/v1/admin/$action", body?.toString(), "application/json")
        require(response.statusCode() in 200..299) { "Administration request failed (${response.statusCode()}). Check the admin dashboard and server logs." }
        return Json.parseToJsonElement(response.body())
    }

    private fun send(path: String, body: String? = null, contentType: String = ""): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("$base$path")).timeout(Duration.ofSeconds(30))
        if (body != null) {
            builder.header("Content-Type", contentType).header("X-CSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(body))
        }
        // Attach session cookie explicitly to bypass Secure-flag filtering
        if (sessionCookie.isNotEmpty()) {
            builder.header("Cookie", sessionCookie)
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun token(page: String): String =
        Regex("""name="_csrf"[^>]*value="([^"]+)"""").find(page)?.groupValues?.get(1)
            ?: throw IllegalArgumentException("Server did not return a CSRF token")
}
