package com.patbaumgartner.android.stringtelephone.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import com.patbaumgartner.android.stringtelephone.ScreenshotTestApp
import com.patbaumgartner.android.stringtelephone.call.AudioRoute
import com.patbaumgartner.android.stringtelephone.call.CallSessionInfo
import com.patbaumgartner.android.stringtelephone.core.CallState
import com.patbaumgartner.android.stringtelephone.ui.theme.StringTelephoneTheme
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ScreenshotTestApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CallScreenSurfaceTest {
    @get:Rule
    val compose = createEmptyComposeRule()
    private lateinit var controller: ActivityController<ComponentActivity>

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
    }

    @Test
    fun `native windows are ready surfaces and detach when destroyed`() {
        val engine = FakeCallEngine(
            CallSessionInfo(
                remoteUser = "bob",
                state = CallState.ACTIVE,
                audioRoute = AudioRoute.SPEAKER,
                availableAudioRoutes = setOf(AudioRoute.SPEAKER),
                videoOffered = true,
                videoEnabled = true,
            ),
        )
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val viewModel = PreviewFactory.viewModel(controller.get(), engine)
        controller.get().setContent {
            StringTelephoneTheme {
                CallScreen(peer = "bob", isIncoming = false, viewModel = viewModel)
            }
        }
        compose.waitForIdle()
        val views = controller.get().findViewById<ViewGroup>(android.R.id.content).surfaceViews()
        assertEquals(2, views.size)

        val holders = views.associateWith { view ->
            val fakeHolder = shadowOf(view).fakeSurfaceHolder
            val surface = Surface(SurfaceTexture(0))
            object : SurfaceHolder by fakeHolder {
                override fun getSurface(): Surface = surface
            }
        }
        compose.runOnIdle {
            assertNull(engine.attachedSurfaces?.first)
            assertNull(engine.attachedSurfaces?.second)
            views.forEach { view ->
                val callbacks = shadowOf(view).fakeSurfaceHolder.callbacks
                assertEquals(1, callbacks.size)
                callbacks.forEach { callback -> callback.surfaceCreated(holders.getValue(view)) }
            }
        }
        compose.waitForIdle()

        val attached = assertNotNull(engine.attachedSurfaces)
        assertIs<Surface>(attached.first)
        assertIs<Surface>(attached.second)

        compose.runOnIdle {
            val previewView = views.last()
            val callbacks = shadowOf(previewView).fakeSurfaceHolder.callbacks
            callbacks.forEach { callback -> callback.surfaceDestroyed(holders.getValue(previewView)) }
        }
        compose.waitForIdle()
        assertIs<Surface>(engine.attachedSurfaces?.first)
        assertNull(engine.attachedSurfaces?.second)
    }

    private fun View.surfaceViews(): List<SurfaceView> = buildList {
        if (this@surfaceViews is SurfaceView) add(this@surfaceViews)
        if (this@surfaceViews is ViewGroup) {
            repeat(childCount) { index -> addAll(getChildAt(index).surfaceViews()) }
        }
    }
}
