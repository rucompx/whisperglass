package com.whisperglass.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import com.whisperglass.app.config.ConfigStore
import com.whisperglass.app.history.HistoryStore
import com.whisperglass.app.network.GeminiEndpoint
import com.whisperglass.app.service.ReplyState
import com.whisperglass.app.service.WhisperForegroundService
import com.whisperglass.app.service.WhisperStateBus
import com.whisperglass.app.service.WhisperUiState
import com.whisperglass.app.ui.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Uses the real app on a phone, from the first start to the history. Only Gemini is replaced ([FakeGemini]),
 * so this shows that the parts work together. It says nothing about the quality of the translation.
 */
@RunWith(AndroidJUnit4::class)
class AppFlowTest {
    @get:Rule
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)

    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val shots = File(app.filesDir, "shots").apply { mkdirs() }
    private val gemini = FakeGemini()

    @Before
    fun start() {
        for (name in listOf("whisperglass_prefs", "whisperglass_usage")) {
            app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        HistoryStore.of(app).deleteAll()
        WhisperStateBus.update { WhisperUiState() }
        GeminiEndpoint.host = gemini.start()
    }

    @After
    fun stop() {
        WhisperForegroundService.stop(app)
        until("the session stops") { !it.isRunning }
        gemini.stop()
        GeminiEndpoint.host = GeminiEndpoint.DEFAULT_HOST
    }

    @Test
    fun newUserTranslatesRepliesLosesConnectionAndReadsHistory() {
        openApp()

        // 1. First start: notice, earphones, voice. No "What's New" for a new user.
        see(By.text("Before You Start"))
        assertFalse(device.hasObject(By.textStartsWith("What's New")))
        see(By.checkable(true)).click()
        shot("01-notice")
        tap("I Understand")
        see(By.text("Earphones"))
        shot("02-earphones")
        tap("Next")
        see(By.text("Your Voice"))
        shot("03-voice")
        tap("Later")
        see(By.text("Add Gemini API Key to Start"))
        shot("04-home")
        assertTrue(ConfigStore.load(app).keepHistory)

        // 2. The key goes in through the real dialog.
        see(By.text("Add Key")).click()
        see(By.clazz("android.widget.EditText")).text = "test-key"
        tap("Save & Start")
        until("connected") { it.connectionState == "connected" }

        // 3. A person speaks.
        gemini.sayToWearer()
        see(By.text(FakeGemini.ENGLISH))
        until("the whisper plays") { it.isWhispering }
        shot("05-whisper")
        until("the whisper is over and the track is paused") { !it.isWhispering }

        // 4. The wearer replies.
        see(By.text("Reply in Turkish")).click()
        see(By.text("SPEAK ENGLISH NOW"))
        shot("06-reply-listening")
        until("the reply goes out") { (gemini.audioChunks["tr"] ?: 0) >= 12 }
        val sentToEnglish = gemini.audioChunks["en"] ?: 0
        see(By.text("Done — Say It in Turkish")).click()
        see(By.text("SPEAKING TURKISH"))
        see(By.text(FakeGemini.REPLY_TURKISH))
        shot("07-reply-speaking")
        until("the reply is over") { it.replyState == ReplyState.IDLE }
        assertEquals("the reply must not go to the other translation", sentToEnglish, gemini.audioChunks["en"] ?: 0)
        assertEquals(
            "tr",
            gemini.setups.last().getJSONObject("generationConfig").getJSONObject("translationConfig")
                .getString("targetLanguageCode")
        )

        // 5. The network goes away and comes back.
        gemini.dropAll()
        see(By.text("NO CONNECTION"))
        shot("08-no-connection")
        gemini.offline = false
        until("connected again") { it.connectionState == "connected" && !it.connectionLost }

        // 6. Mark the translation, stop, and read everything again.
        UiScrollable(UiSelector().scrollable(true).resourceId("${app.packageName}:id/mainScrollView"))
            .scrollIntoView(UiSelector().text("Last Translation Was Wrong"))
        tap("Last Translation Was Wrong")
        shot("09-feed")
        waitFor("the report is saved") { HistoryStore.of(app).reports().size == 1 }
        WhisperForegroundService.stop(app)
        until("stopped") { !it.isRunning }
        waitFor("the history is saved") { HistoryStore.of(app).days().size == 1 }
        val lines = HistoryStore.of(app).read(HistoryStore.of(app).days().single())
        assertEquals(listOf(FakeGemini.TURKISH, FakeGemini.REPLY_ENGLISH), lines.map { it.heard })
        assertEquals(listOf(FakeGemini.ENGLISH, FakeGemini.REPLY_TURKISH), lines.map { it.translated })
        see(By.text("History")).click()
        see(By.text("Wrong translations (1)"))
        shot("10-history")
        see(By.textStartsWith("20")).click()
        see(By.textContains(FakeGemini.TURKISH))
        shot("11-history-day")
        tap("Close")

        // 7. Settings show the minutes.
        see(By.text("Settings")).click()
        UiScrollable(UiSelector().scrollable(true).resourceId("${app.packageName}:id/mainScrollView"))
            .scrollIntoView(UiSelector().textStartsWith("Sent to Gemini today"))
        shot("12-settings")
        assertNotNull(device.findObject(By.textContains("under 1 min")))
    }

    @Test
    fun secondSessionStartsNewLines() {
        ConfigStore.setNoticeAccepted(app)
        ConfigStore.setSetupDone(app)
        ConfigStore.save(app, ConfigStore.load(app).copy(apiKey = "test-key", keepHistory = true))
        openApp()
        repeat(2) {
            WhisperForegroundService.start(app)
            until("connected") { it.connectionState == "connected" }
            gemini.sayToWearer()
            until("translated") { s -> s.entries.lastOrNull()?.text?.contains("doctor") == true }
            WhisperForegroundService.stop(app)
            until("stopped") { !it.isRunning }
        }
        waitFor("two lines") { HistoryStore.of(app).days().singleOrNull()?.let { HistoryStore.of(app).read(it).size } == 2 }
        assertTrue(HistoryStore.of(app).read(HistoryStore.of(app).days().single()).all { it.translated == FakeGemini.ENGLISH })
    }

    private fun openApp() {
        app.startActivity(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
    }

    private fun see(what: BySelector): UiObject2 {
        var found: UiObject2? = null
        val end = SystemClock.elapsedRealtime() + 20_000L
        while (found == null && SystemClock.elapsedRealtime() < end) {
            // "Pixel Launcher isn't responding" of a slow emulator covers the app. A crash of the app itself still fails the test.
            if (device.hasObject(By.textContains("Launcher isn't responding"))) device.findObject(By.res("android:id/aerr_wait"))?.click()
            found = device.wait(Until.findObject(what), 1_000L)
        }
        if (found == null) {
            shot("failed")
            throw AssertionError("Not on the screen: $what. State: ${WhisperStateBus.state.value.copy(entries = emptyList())}")
        }
        return found
    }

    /** Buttons can show their text in capitals. */
    private fun tap(text: String) = see(By.text(java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(text), java.util.regex.Pattern.CASE_INSENSITIVE))).click()

    private fun until(what: String, check: (WhisperUiState) -> Boolean) = waitFor(what) { check(WhisperStateBus.state.value) }

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 30_000L
        while (!check()) {
            if (SystemClock.elapsedRealtime() > end) {
                shot("failed")
                throw AssertionError("Did not happen: $what. State: ${WhisperStateBus.state.value.copy(entries = emptyList())}")
            }
            Thread.sleep(50L)
        }
    }

    private fun shot(name: String) {
        device.waitForIdle(1_000L)
        device.takeScreenshot(File(shots, "$name.png"))
    }
}
