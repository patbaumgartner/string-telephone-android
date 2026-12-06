package com.patbaumgartner.android.stringtelephone.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteImageTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun loadingAndFailureAreVisibleAndAccessible() {
        StubHttpServer().use { server ->
            compose.setContent {
                RemoteImage(url = server.url("/missing"), token = "test-token")
            }
            compose.onNodeWithContentDescription("Loading image…").assertIsDisplayed()

            server.respond()
            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodesWithText("Couldn’t load image").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Couldn’t load image").assertIsDisplayed()
            compose.onNodeWithContentDescription("Loading image…").assertDoesNotExist()
        }
    }
}

/** A single real HTTP response whose timing is controlled by the test. */
private class StubHttpServer : AutoCloseable {
    private val socket = ServerSocket(0)
    private val responseReady = CountDownLatch(1)
    private val worker = Thread {
        runCatching {
            socket.accept().use { client ->
                val input = client.getInputStream().bufferedReader()
                while (input.readLine()?.isNotEmpty() == true) {
                    // Consume the request headers before responding.
                }
                responseReady.await(5, TimeUnit.SECONDS)
                client.getOutputStream().bufferedWriter().use { output ->
                    output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                    output.flush()
                }
            }
        }
    }.apply { start() }

    fun url(path: String): String = "http://127.0.0.1:${socket.localPort}$path"

    fun respond() = responseReady.countDown()

    override fun close() {
        respond()
        socket.close()
        worker.join(5_000)
    }
}
