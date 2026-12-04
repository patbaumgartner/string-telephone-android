package com.patbaumgartner.android.stringtelephone.voice

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VoiceRecorderTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `recording auto-stops at 600000 milliseconds with limit feedback`() {
        val scheduler = TestCoroutineScheduler()
        var now = 1_000L
        val recorder = recorder(scheduler) { now }
        var finished: VoiceRecording? = null
        assertTrue(recorder.start { finished = it })
        writeFakeAudio()
        scheduler.runCurrent()

        now += VoiceRecorder.MAX_DURATION_MS
        scheduler.advanceTimeBy(VoiceRecorder.SAMPLE_INTERVAL_MS)
        scheduler.runCurrent()

        assertEquals(VoiceRecordingState.LimitReached, recorder.state.value)
        assertEquals(VoiceRecorder.MAX_DURATION_MS, finished?.durationMs)
    }

    @Test
    fun `600001 millisecond race still produces a capped recording`() {
        val scheduler = TestCoroutineScheduler()
        var now = 1_000L
        val recorder = recorder(scheduler) { now }
        assertTrue(recorder.start())
        writeFakeAudio()
        scheduler.runCurrent()
        var finished: VoiceRecording? = null

        now += VoiceRecorder.MAX_DURATION_MS + 1
        recorder.finish { finished = it }

        assertEquals(VoiceRecorder.MAX_DURATION_MS, finished?.durationMs)
        assertFalse(recorder.state.value is VoiceRecordingState.Recording)
    }

    private fun recorder(scheduler: TestCoroutineScheduler, clock: () -> Long): MediaRecorderVoiceRecorder {
        val dir = File(context.cacheDir, "voice-cap-test")
        dir.deleteRecursively()
        dir.mkdirs()
        return MediaRecorderVoiceRecorder(
            context,
            dir,
            CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler)),
            clock,
        )
    }

    private fun writeFakeAudio() {
        // Robolectric records state but does not create encoder output.
        val file = File(context.cacheDir, "voice-cap-test/voice-1000.ogg")
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(file.readBytes().isNotEmpty())
    }
}
