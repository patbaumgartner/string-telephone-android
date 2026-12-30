package com.patbaumgartner.android.stringtelephone.ui

import android.Manifest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.patbaumgartner.android.stringtelephone.R
import com.patbaumgartner.android.stringtelephone.core.CallState
import com.patbaumgartner.android.stringtelephone.stringTelephoneContainer
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Lab E2E against a live prototype stack (server/compose.yaml): signs in
 * through the real UI, sends a chat message, and completes a voice call
 * against the auto-answering SIP UA in integration-tests/sip.
 *
 * Credentials come from instrumentation arguments and are never committed;
 * without them the whole class skips itself, so CI stays hermetic:
 * ```
 * adb shell am instrument -w \
 *   -e labServerUrl http://…:8080 -e labUsername alice \
 *   -e labApiToken st_… -e labSipSecret … \
 *   com.patbaumgartner.android.stringtelephone.test/…AndroidJUnitRunner
 * ```
 */
@RunWith(AndroidJUnit4::class)
class LabE2eTest {

    @get:Rule
    val permission = GrantPermissionRule.grant(
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA,
    )

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private fun str(res: Int) = compose.activity.getString(res)
    private fun arg(name: String): String? =
        InstrumentationRegistry.getArguments().getString(name)

    private var serverUrl: String = ""
    private var username: String = ""
    private var apiToken: String = ""
    private var sipSecret: String = ""

    @Before
    fun requireLabConfig() {
        serverUrl = arg("labServerUrl").orEmpty()
        username = arg("labUsername").orEmpty()
        apiToken = arg("labApiToken").orEmpty()
        sipSecret = arg("labSipSecret").orEmpty()
        assumeTrue("lab credentials not provided; skipping", apiToken.isNotEmpty())
        compose.activity.stringTelephoneContainer.repository.clearSession()
        compose.waitForIdle()
    }

    private fun signInThroughUi() {
        compose.onNodeWithText(str(R.string.onboarding_server_url))
            .performTextReplacement(serverUrl)
        compose.onNodeWithText(str(R.string.onboarding_username))
            .performTextReplacement(username)
        compose.onNodeWithText(str(R.string.onboarding_password))
            .performTextReplacement(apiToken)
        compose.onNodeWithText(str(R.string.onboarding_sip_secret))
            .performTextReplacement(sipSecret)
        compose.onNodeWithText(str(R.string.onboarding_sign_in))
            .performScrollTo()
            .performClick()
        compose.waitUntil(60_000) {
            compose.activity.stringTelephoneContainer.repository.signIn.value.success
        }
    }

    @Test
    fun signIn_contactsChatAndVoiceCall() {
        val repository = compose.activity.stringTelephoneContainer.repository
        val engine = compose.activity.stringTelephoneContainer.callEngine

        signInThroughUi()

        // Contacts render once the server answers /v1/me + contacts.
        compose.waitUntil(60_000) {
            compose.onAllNodesWithText(username).fetchSemanticsNodes().isNotEmpty()
        }

        // --- 1:1 chat: send one message and watch it become SENT. ---
        compose.onNodeWithText(username).performClick()
        compose.onNodeWithText(str(R.string.chat_hint))
            .performTextInput("E2E voice-check from $username")
        compose.onNodeWithText(str(R.string.chat_send)).performClick()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithText(str(R.string.chat_sent))
                .fetchSemanticsNodes().isNotEmpty()
        }

        // Back to contacts, then start the voice call. The lab callee UA
        // auto-answers, so the engine reaches ACTIVE without further UI.
        compose.onNodeWithContentDescription(str(R.string.cd_back)).performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(username).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription(str(R.string.cd_call)).performClick()
        compose.waitUntil(30_000) { engine.state.value.state == CallState.ACTIVE }

        // Hang up cleanly from the call UI.
        compose.onNodeWithContentDescription(str(R.string.cd_hang_up)).performClick()
        compose.waitUntil(10_000) { engine.state.value.state !in ONGOING_CALL_STATES }
    }

    @Test
    fun incomingMessageRendersThroughRealtime() {
        signInThroughUi()
        // The peer message is injected from the lab driver between runs; the
        // realtime socket must render it without any manual refresh.
        compose.waitUntil(20_000) {
            compose.onAllNodesWithText(arg("labPeerMessage").orEmpty())
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    companion object {
        private val ONGOING_CALL_STATES = setOf(
            CallState.RINGING,
            CallState.OUTGOING,
            CallState.ACTIVE,
        )
    }
}
