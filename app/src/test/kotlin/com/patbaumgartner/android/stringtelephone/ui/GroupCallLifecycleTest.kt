package com.patbaumgartner.android.stringtelephone.ui

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.patbaumgartner.android.stringtelephone.ScreenshotTestApp
import com.patbaumgartner.android.stringtelephone.call.CallEvent
import com.patbaumgartner.android.stringtelephone.call.CallFailure
import com.patbaumgartner.android.stringtelephone.chat.ChatCache
import com.patbaumgartner.android.stringtelephone.core.RealtimeEvent
import com.patbaumgartner.android.stringtelephone.data.StringTelephoneRepository
import com.patbaumgartner.android.stringtelephone.di.AppContainer
import com.patbaumgartner.android.stringtelephone.network.CompanionApiClient
import com.patbaumgartner.android.stringtelephone.network.MeResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ScreenshotTestApp::class)
class GroupCallLifecycleTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val engine = FakeCallEngine()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val leaveAuthorizations = Collections.synchronizedList(mutableListOf<String>())
    private val viewModel: AppViewModel

    init {
        val store = FakeCredentialStore().apply {
            save("https://phone.example.com", "alice", "token", "sip-secret")
        }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += "${request.method} ${request.url.encodedPath}"
            when {
                request.url.encodedPath.endsWith("/join") -> response(
                    """{"bridgeId":"conf-1","groupId":"group-1","starter":"bob","startedAt":1}""",
                )
                request.url.encodedPath.endsWith("/leave") -> {
                    leaveAuthorizations += request.header("Authorization").orEmpty()
                    response("")
                }
                else -> error("unexpected ${request.method} ${request.url}")
            }
        }.build()
        val client = CompanionApiClient("https://phone.example.com", { store.apiToken().orEmpty() }, http)
        val repository = StringTelephoneRepository({ client }, ChatCache())
        repository.seedForPreviews(MeResult("alice", "Alice"), emptyList())
        viewModel = AppViewModel(
            AppContainer(
                context,
                credentialStoreOverride = store,
                callEngineOverride = engine,
                repositoryOverride = repository,
            ),
        )
        idle()
    }

    @Test
    fun `failed dial never falsely joins and still records leave`() = runBlocking {
        viewModel.joinGroupCall(invite)
        idle()
        delay(250)
        assertTrue(paths("join").isEmpty(), "REST join must wait for CallConnected")

        emit(CallEvent.CallFailed("Temporarily Unavailable", CallFailure.UNAVAILABLE))

        await { paths("leave").size == 1 }
        assertTrue(paths("join").isEmpty())
        assertNull(viewModel.activeGroupCall)
    }

    @Test
    fun `connected dial joins once and normal end leaves once`() = runBlocking {
        viewModel.joinGroupCall(invite)
        idle()
        delay(250)
        assertTrue(paths("join").isEmpty())

        emit(CallEvent.CallConnected(invite.bridgeId))
        await { paths("join").size == 1 }
        emit(CallEvent.CallConnected(invite.bridgeId))
        delay(200)
        assertEquals(1, paths("join").size)

        emit(CallEvent.CallEnded)
        await { paths("leave").size == 1 }
        assertNull(viewModel.activeGroupCall)
    }

    @Test
    fun `server ended fanout is also a terminal leave`() = runBlocking {
        viewModel.joinGroupCall(invite)
        emit(CallEvent.CallConnected(invite.bridgeId))
        await { paths("join").size == 1 }

        viewModel.onGroupCallState(
            RealtimeEvent.GroupCallState("group-1", invite.bridgeId, "ended", "bob", emptyList(), "last-member-left"),
        )

        await { paths("leave").size == 1 }
        assertNull(viewModel.activeGroupCall)
    }

    @Test
    fun `logout is a terminal leave and clears group state`() = runBlocking {
        viewModel.joinGroupCall(invite)
        emit(CallEvent.CallConnected(invite.bridgeId))
        await { paths("join").size == 1 }

        viewModel.logout()

        await { paths("leave").size == 1 }
        assertEquals(listOf("Bearer token"), leaveAuthorizations)
        assertNull(viewModel.activeGroupCall)
    }

    @Test
    fun `explicit hangup leaves exactly once`() = runBlocking {
        viewModel.joinGroupCall(invite)
        emit(CallEvent.CallConnected(invite.bridgeId))
        await { paths("join").size == 1 }

        viewModel.hangUp()
        emit(CallEvent.CallEnded)

        await { paths("leave").size == 1 }
        delay(200)
        assertEquals(1, paths("leave").size)
        assertTrue(engine.hungUp)
    }

    private val invite = RealtimeEvent.GroupCallInvite("group-1", "conf-1", "bob", false)

    private fun paths(action: String): List<String> = requests.filter { it.endsWith("/$action") }

    private suspend fun emit(event: CallEvent) {
        engine.events.emit(event)
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private suspend fun await(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) {
            idle()
            delay(10)
        }
    }

    private fun response(body: String): Response = Response.Builder()
        .request(okhttp3.Request.Builder().url("https://phone.example.com/test").build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody())
        .build()
}
