package com.whisperglass.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.whisperglass.app.BuildConfig
import com.whisperglass.app.R
import com.whisperglass.app.audio.NeuralSpeakerVerifier
import com.whisperglass.app.audio.WearerVoiceEnrollmentSession
import com.whisperglass.app.config.ConfigStore
import com.whisperglass.app.config.WhisperConfig
import com.whisperglass.app.config.WhisperMode
import com.whisperglass.app.databinding.ActivityMainBinding
import com.whisperglass.app.history.HistoryRecorder
import com.whisperglass.app.history.HistoryStore
import com.whisperglass.app.prompt.PromptEngine
import com.whisperglass.app.service.ReplyState
import com.whisperglass.app.service.TranscriptEntry
import com.whisperglass.app.service.WhisperForegroundService
import com.whisperglass.app.service.WhisperStateBus
import com.whisperglass.app.usage.UsageMeter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var config: WhisperConfig = WhisperConfig()
    private var isPopulatingUi = false
    private var isEnrollingVoice = false
    private var activeEnrollSession: WearerVoiceEnrollmentSession? = null
    private var pendingVoiceAction: String = "enroll_replace" // enroll_replace | enroll_add | test
    private var settingsVisible = false

    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    @Volatile private var lastFrameSentAt = 0L
    @Volatile private var lastLumaSignature: IntArray? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var demoIndex = 0
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val startPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            launchContinuousService()
        } else {
            Toast.makeText(this, "Microphone permission is required for live translation.", Toast.LENGTH_LONG).show()
        }
    }

    private val enrollPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            executePendingVoiceAction()
        } else {
            Toast.makeText(this, "Microphone permission is required to enroll your voice.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        config = ConfigStore.load(this)
        initTts()
        setupSpinners()
        populateUiFromConfig()
        bindControls()
        observeServiceState()
        showFirstDialogs()
    }

    /**
     * Ensures the dedicated Top App Bar sits cleanly below the Android status bar / notification HUD
     * and camera cutout (including Android 15 edge-to-edge enforcement), while bottom scrolling clears
     * the navigation bar.
     */
    private fun applySystemBarInsets() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        val extraBottomPx = (14 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.appBarContainer.setPadding(
                bars.left,
                bars.top,
                bars.right,
                0
            )
            binding.mainScrollView.setPadding(
                bars.left,
                0,
                bars.right,
                bars.bottom + extraBottomPx
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.rootContainer)
    }

    /**
     * A new user gets the setup. After an app update there is a one-time "What's New" dialog, and the
     * privacy notice if it was not accepted yet.
     */
    private fun showFirstDialogs() {
        val currentVersion = BuildConfig.VERSION_CODE
        val lastSeen = ConfigStore.getLastSeenVersionCode(this)
        ConfigStore.setLastSeenVersionCode(this, maxOf(currentVersion, lastSeen))
        lifecycleScope.launch(Dispatchers.IO) { HistoryStore.of(this@MainActivity).dropOldDays(LocalDate.now()) }
        if (lastSeen in 1 until currentVersion) {
            ConfigStore.setSetupDone(this)
            showWhatsNewDialog(onClosed = { runSetup() })
        } else {
            runSetup()
        }
    }

    private val setup by lazy {
        SetupDialogs(
            activity = this,
            playTestSound = { speakDemo("If you can hear this, your earphones are ready.", "en-US") },
            enrollVoice = { requestVoiceAction("enroll_replace") }
        )
    }

    /** Shows the steps that are still open. A step that was not finished comes back later. */
    private fun runSetup(then: () -> Unit = {}) {
        if (!ConfigStore.isNoticeAccepted(this)) {
            setup.showNotice(keepHistory = config.keepHistory) { keepHistory ->
                ConfigStore.setNoticeAccepted(this)
                binding.swKeepHistory.isChecked = keepHistory
                runSetup(then)
            }
        } else if (!ConfigStore.isSetupDone(this)) {
            setup.showEarphoneCheck(onDone = { ConfigStore.setSetupDone(this) }, onLater = then)
        } else {
            then()
        }
    }

    private fun showWhatsNewDialog(onClosed: () -> Unit = {}) {
        val message = """
            • Reply in Turkish — Tap the button, speak English, and tap again. The phone says it in Turkish through its own speaker, also while you wear earphones or glasses.

            • History — Keep the text of your conversations on this phone for 30 days. It is off until you turn it on.

            • Last Translation Was Wrong — One tap saves the sentence, so that you can check it or share it later.

            • Connection sounds — Two falling notes mean that nobody is translated now. Two rising notes mean that it works again.

            • Minutes of use — Settings show how much sound went to Gemini today and this month.

            • Privacy notice — Read once what happens with the sound.
        """.trimIndent()

        AlertDialog.Builder(this)
            .setTitle("What's New in WhisperGlass v${BuildConfig.VERSION_NAME}")
            .setMessage(message)
            .setPositiveButton("Got It", null)
            .setOnDismissListener { if (!isChangingConfigurations && !isFinishing) onClosed() }
            .show()
    }

    private fun updateUsage() {
        binding.tvUsage.text = UsageMeter.summary(this)
    }

    override fun onResume() {
        super.onResume()
        updateUsage()
        updateBatteryOptButton()
        updateVoiceEnrollButton()
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                tts?.setSpeechRate(1.04f)
            }
        }
    }

    private fun setupSpinners() {
        fun makeAdapter(items: List<String>) = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            items
        )
        binding.spModel.adapter = makeAdapter(PromptEngine.SUPPORTED_MODELS)
        binding.spVoice.adapter = makeAdapter(PromptEngine.PRESET_VOICES)
    }

    private fun populateUiFromConfig() {
        isPopulatingUi = true

        binding.tvAppVersion.text = "v${BuildConfig.VERSION_NAME}"
        binding.tvSettingsVersion.text = "WhisperGlass v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE}) · Tap for What's New"

        binding.etContextNote.setText(config.contextNote)
        binding.spModel.setSelection(PromptEngine.SUPPORTED_MODELS.indexOf(config.model).coerceAtLeast(0))
        binding.spVoice.setSelection(PromptEngine.PRESET_VOICES.indexOf(config.voiceName).coerceAtLeast(0))

        when (config.mode) {
            WhisperMode.TR_TO_EN -> binding.chipModeTrToEn.isChecked = true
            WhisperMode.BILINGUAL -> binding.chipModeBilingual.isChecked = true
            WhisperMode.STRICT_GATE -> binding.chipModeStrict.isChecked = true
        }
        binding.tvHudMode.text = "${config.mode.shortLabel} WHISPER"

        val volPct = (config.whisperVolume * 100).toInt().coerceIn(0, 150)
        binding.sbVolume.progress = volPct
        binding.tvVolumeVal.text = "$volPct%"

        val gateProgress = (config.noiseGateDb + 64).coerceIn(0, 40)
        binding.sbNoiseGate.progress = gateProgress
        binding.tvNoiseGateVal.text = "${config.noiseGateDb} dB"

        // Neural CAM++ threshold range: 25% .. 60% (default 40%)
        val thresholdPct = (config.voiceMatchThreshold * 100).toInt().coerceIn(25, 60)
        binding.sbVoiceThreshold.progress = thresholdPct - 25
        binding.tvVoiceThresholdVal.text = "$thresholdPct%"

        binding.swMusicFilterEnabled.isChecked = config.musicFilterEnabled
        binding.swVoiceIdEnabled.isChecked = config.voiceIdEnabled
        binding.swBluetoothSco.isChecked = config.useBluetoothSco
        binding.swCameraEnabled.isChecked = config.cameraEnabled
        binding.swKeepHistory.isChecked = config.keepHistory
        binding.cameraContainer.visibility = if (config.cameraEnabled) View.VISIBLE else View.GONE

        updateApiKeyUi()
        updateVoiceEnrollButton()
        updateBatteryOptButton()
        isPopulatingUi = false
    }

    private fun updateApiKeyUi() {
        val hasKey = config.apiKey.isNotBlank()
        binding.cardApiKeyBanner.visibility = if (hasKey) View.GONE else View.VISIBLE
        if (hasKey) {
            val masked = if (config.apiKey.length > 8) {
                "${config.apiKey.take(6)}••••${config.apiKey.takeLast(4)}"
            } else "••••••••"
            binding.tvSettingsApiStatus.text = "API Key Saved ✓ ($masked)"
            binding.tvSettingsApiStatus.setTextColor(getColor(R.color.wg_emerald))
        } else {
            binding.tvSettingsApiStatus.text = "API Key: Not Set"
            binding.tvSettingsApiStatus.setTextColor(getColor(R.color.wg_amber))
        }
    }

    private fun updateBatteryOptButton() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            binding.btnBatteryOpt.text = "Battery Optimization Disabled ✓ (Sleep Ready)"
            binding.btnBatteryOpt.setTextColor(getColor(R.color.wg_emerald))
            binding.btnBatteryOpt.strokeColor = android.content.res.ColorStateList.valueOf(getColor(R.color.wg_emerald))
        } else {
            binding.btnBatteryOpt.text = "Disable Battery Optimization (Recommended)"
            binding.btnBatteryOpt.setTextColor(getColor(R.color.wg_amber))
            binding.btnBatteryOpt.strokeColor = android.content.res.ColorStateList.valueOf(getColor(R.color.wg_amber))
        }
    }

    private fun updateVoiceEnrollButton() {
        val sessions = NeuralSpeakerVerifier.getSavedSessionCount(this)
        val templates = NeuralSpeakerVerifier.getSavedTemplateCount(this)
        WhisperStateBus.update { it.copy(enrolledTemplates = templates) }
        if (templates > 0) {
            val check = if (sessions >= 2) "✓✓" else "✓"
            binding.btnEnrollVoice.text = "Voice ID $check ($sessions/3)"
            binding.btnEnrollVoice.setTextColor(getColor(R.color.wg_emerald))
            binding.btnEnrollVoice.strokeColor = android.content.res.ColorStateList.valueOf(getColor(R.color.wg_emerald))
        } else {
            binding.btnEnrollVoice.text = "Enroll My Voice"
            binding.btnEnrollVoice.setTextColor(getColor(R.color.wg_amber))
            binding.btnEnrollVoice.strokeColor = android.content.res.ColorStateList.valueOf(getColor(R.color.wg_amber))
        }
    }

    private fun handleEnrollButtonClick() {
        if (isEnrollingVoice) return
        val templates = NeuralSpeakerVerifier.getSavedTemplateCount(this)
        val sessions = NeuralSpeakerVerifier.getSavedSessionCount(this)
        if (templates > 0) {
            val items = arrayOf(
                "Live Voice Test (English / Turkish)",
                "Add Another Sample (Strengthen Profile)",
                "Re-Enroll From Scratch",
                "Delete Voice Profile"
            )
            AlertDialog.Builder(this)
                .setTitle("Neural Voice Profile ($sessions/3 · $templates vectors)")
                .setItems(items) { _, which ->
                    when (which) {
                        0 -> requestVoiceAction("test")
                        1 -> requestVoiceAction("enroll_add")
                        2 -> requestVoiceAction("enroll_replace")
                        3 -> {
                            NeuralSpeakerVerifier.clearSavedProfile(this)
                            updateVoiceEnrollButton()
                            Toast.makeText(this, "Voice profile deleted.", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        } else {
            requestVoiceAction("enroll_replace")
        }
    }

    private fun requestVoiceAction(action: String) {
        pendingVoiceAction = action
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            enrollPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            executePendingVoiceAction()
        }
    }

    private fun executePendingVoiceAction() {
        when (pendingVoiceAction) {
            "test" -> runLiveVoiceTest()
            "enroll_add" -> runAutoVadVoiceEnrollment(replaceExisting = false)
            else -> runAutoVadVoiceEnrollment(replaceExisting = true)
        }
    }

    private fun runAutoVadVoiceEnrollment(replaceExisting: Boolean) {
        if (isEnrollingVoice) return
        val wasRunning = WhisperStateBus.state.value.isRunning
        if (wasRunning) {
            WhisperForegroundService.stop(this)
            stopCameraPreview()
        }

        isEnrollingVoice = true
        binding.layoutEnrollProgress.visibility = View.VISIBLE
        binding.pbEnrollProgress.isIndeterminate = false
        binding.pbEnrollProgress.progress = 0
        binding.btnEnrollVoice.isEnabled = false
        binding.btnEnrollVoice.text = "Listening..."
        binding.tvEnrollHint.text = if (replaceExisting) {
            "Wearer speaks naturally: \"Hello, this is my voice. Please do not translate when I speak.\""
        } else {
            "Speak 1–2 natural sentences to strengthen your voice profile..."
        }

        val session = WearerVoiceEnrollmentSession(this)
        activeEnrollSession = session

        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                session.runAutoEnrollment(
                    useBluetoothSco = config.useBluetoothSco,
                    replaceExisting = replaceExisting
                ) { pct, statusText, hearingVoice ->
                    runOnUiThread {
                        binding.pbEnrollProgress.progress = pct
                        binding.tvEnrollHint.text = statusText
                        binding.pbEnrollProgress.progressTintList = android.content.res.ColorStateList.valueOf(
                            getColor(if (hearingVoice) R.color.wg_emerald else R.color.wg_amber)
                        )
                    }
                }
            }

            activeEnrollSession = null
            isEnrollingVoice = false
            binding.layoutEnrollProgress.visibility = View.GONE
            binding.btnEnrollVoice.isEnabled = true
            updateVoiceEnrollButton()

            if (outcome.success) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Voice Profile Saved ✓")
                    .setMessage(
                        "Saved ${outcome.templateCount} neural voice vectors (${outcome.speechDurationMs / 1000f}s clean speech).\n\n" +
                            "Want to run a quick 1-sentence live check right now?"
                    )
                    .setPositiveButton("Run Live Test") { _, _ ->
                        runLiveVoiceTest()
                    }
                    .setNegativeButton("Done") { _, _ ->
                        if (wasRunning && config.apiKey.isNotBlank()) {
                            launchContinuousService()
                        }
                    }
                    .show()
            } else if (outcome.message != "Cancelled.") {
                Toast.makeText(this@MainActivity, outcome.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun runLiveVoiceTest() {
        if (isEnrollingVoice) return
        if (NeuralSpeakerVerifier.getSavedTemplateCount(this) == 0) {
            Toast.makeText(this, "Please enroll your voice first.", Toast.LENGTH_SHORT).show()
            return
        }
        val wasRunning = WhisperStateBus.state.value.isRunning
        if (wasRunning) {
            WhisperForegroundService.stop(this)
            stopCameraPreview()
        }

        isEnrollingVoice = true
        binding.layoutEnrollProgress.visibility = View.VISIBLE
        binding.pbEnrollProgress.isIndeterminate = true
        binding.btnEnrollVoice.isEnabled = false
        binding.btnEnrollVoice.text = "Testing..."
        binding.tvEnrollHint.text = "Say one sentence in English or Turkish to test..."

        val session = WearerVoiceEnrollmentSession(this)
        activeEnrollSession = session

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                session.runSingleUtteranceTest(
                    useBluetoothSco = config.useBluetoothSco,
                    threshold = config.voiceMatchThreshold
                ) { statusText, hearingVoice ->
                    runOnUiThread {
                        binding.tvEnrollHint.text = statusText
                        binding.pbEnrollProgress.indeterminateTintList = android.content.res.ColorStateList.valueOf(
                            getColor(if (hearingVoice) R.color.wg_emerald else R.color.wg_amber)
                        )
                    }
                }
            }

            activeEnrollSession = null
            isEnrollingVoice = false
            binding.pbEnrollProgress.isIndeterminate = false
            binding.layoutEnrollProgress.visibility = View.GONE
            binding.btnEnrollVoice.isEnabled = true
            updateVoiceEnrollButton()

            if (!result.heardSpeech) {
                Toast.makeText(this@MainActivity, "No speech detected. Please try again.", Toast.LENGTH_SHORT).show()
                return@launch
            }

            val s = result.score
            if (s.isWearer) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("✓ Your Voice Recognized!")
                    .setMessage(
                        "Match Score: ${s.similarityPct}% (Threshold: ${s.effectiveThresholdPct}%)\n\n" +
                            "Result: BLOCKED — Your speech will stay muted."
                    )
                    .setPositiveButton("Test Again") { _, _ -> runLiveVoiceTest() }
                    .setNegativeButton("Awesome") { _, _ ->
                        if (wasRunning && config.apiKey.isNotBlank()) launchContinuousService()
                    }
                    .show()
            } else {
                val dlg = AlertDialog.Builder(this@MainActivity)
                    .setTitle("Other Speaker / Low Match (${s.similarityPct}%)")
                    .setMessage(
                        "Match Score: ${s.similarityPct}% (Threshold: ${s.effectiveThresholdPct}%)\n\n" +
                            "• If someone else spoke, this is PERFECT — their speech will be translated.\n" +
                            "• If THAT WAS YOU (e.g. different tone or Turkish words), tap below to add it to your profile!"
                    )
                    .setNegativeButton("Test Again") { _, _ -> runLiveVoiceTest() }
                    .setNeutralButton("Close", null)

                val cleanSpeech = result.capturedCleanSpeech
                if (cleanSpeech != null) {
                    dlg.setPositiveButton("That Was Me (+Add)") { _, _ ->
                        lifecycleScope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                val v = NeuralSpeakerVerifier(this@MainActivity)
                                try {
                                    v.enrollCleanSpeech(cleanSpeech, replaceExisting = false)
                                } finally {
                                    v.close()
                                }
                            }
                            updateVoiceEnrollButton()
                            Toast.makeText(
                                this@MainActivity,
                                if (ok) "Added to your voice profile ✓" else "Clip was too short — try a full sentence.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
                dlg.show()
            }
        }
    }

    private fun showApiKeyDialog(startAfterSave: Boolean = false) {
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }

        val info = android.widget.TextView(this).apply {
            text = "1) Open Google AI Studio below to get a free Gemini API key.\n2) Paste it here (stored securely on your phone)."
            setTextColor(getColor(R.color.wg_text_secondary))
            textSize = 12.5f
        }
        container.addView(info)

        val input = android.widget.EditText(this).apply {
            hint = "AIzaSy..."
            setText(config.apiKey)
            setTextColor(getColor(R.color.wg_text_primary))
            setHintTextColor(getColor(R.color.wg_text_muted))
            setSingleLine(true)
            setBackgroundResource(R.drawable.bg_inset)
            val pH = (12 * resources.displayMetrics.density).toInt()
            val pV = (10 * resources.displayMetrics.density).toInt()
            setPadding(pH, pV, pH, pV)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (12 * resources.displayMetrics.density).toInt()
            }
        }
        container.addView(input)

        val actionRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (10 * resources.displayMetrics.density).toInt()
            }
        }

        val pasteBtn = com.google.android.material.button.MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = "Paste Clipboard"
            textSize = 12f
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = (6 * resources.displayMetrics.density).toInt() }
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()?.trim()
                if (!clip.isNullOrBlank()) {
                    input.setText(clip)
                    input.setSelection(clip.length)
                } else {
                    Toast.makeText(this@MainActivity, "Clipboard is empty.", Toast.LENGTH_SHORT).show()
                }
            }
        }
        actionRow.addView(pasteBtn)

        val getKeyBtn = com.google.android.material.button.MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = "Get Free Key"
            textSize = 12f
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
                } catch (_: Throwable) {
                    Toast.makeText(this@MainActivity, "Open aistudio.google.com/apikey in your browser.", Toast.LENGTH_LONG).show()
                }
            }
        }
        actionRow.addView(getKeyBtn)
        container.addView(actionRow)

        AlertDialog.Builder(this)
            .setTitle("Gemini API Key")
            .setView(container)
            .setPositiveButton(if (startAfterSave) "Save & Start" else "Save") { _, _ ->
                val entered = input.text?.toString()?.trim() ?: ""
                if (entered.isBlank()) {
                    Toast.makeText(this, "API key cannot be empty.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                config = config.copy(apiKey = entered)
                saveConfig()
                updateApiKeyUi()
                Toast.makeText(this, "API key saved ✓", Toast.LENGTH_SHORT).show()
                if (startAfterSave) {
                    requestPermissionsAndStart()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveConfig(updateLiveTuning: Boolean = false) {
        if (isPopulatingUi) return
        ConfigStore.save(this, config)
        if (updateLiveTuning) {
            WhisperForegroundService.updateTuning(this)
        }
    }

    private fun bindControls() {
        binding.btnToggleSettings.setOnClickListener {
            settingsVisible = !settingsVisible
            binding.panelSettings.visibility = if (settingsVisible) View.VISIBLE else View.GONE
            binding.btnToggleSettings.text = if (settingsVisible) "Close" else "Settings"
            if (settingsVisible) {
                updateUsage()
                binding.mainScrollView.post {
                    binding.mainScrollView.smoothScrollTo(0, binding.panelSettings.top)
                }
            }
        }

        binding.btnOpenApiKeyDialog.setOnClickListener { showApiKeyDialog(startAfterSave = true) }
        binding.cardApiKeyBanner.setOnClickListener { showApiKeyDialog(startAfterSave = true) }
        binding.btnSettingsApiKey.setOnClickListener { showApiKeyDialog(startAfterSave = false) }

        binding.btnStartStop.setOnClickListener {
            if (WhisperStateBus.state.value.isRunning) {
                WhisperForegroundService.stop(this)
                stopCameraPreview()
            } else {
                requestPermissionsAndStart()
            }
        }

        binding.btnEnrollVoice.setOnClickListener { handleEnrollButtonClick() }
        binding.btnCancelEnroll.setOnClickListener { activeEnrollSession?.cancel() }
        binding.btnWearerSpeaking.setOnClickListener { WhisperForegroundService.toggleWearerSpeaking(this) }
        binding.btnTeachLastVoice.setOnClickListener {
            WhisperForegroundService.teachLastVoiceAsWearer(this)
        }

        binding.chipGroupMode.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val mode = when (id) {
                R.id.chipModeBilingual -> WhisperMode.BILINGUAL
                R.id.chipModeStrict -> WhisperMode.STRICT_GATE
                else -> WhisperMode.TR_TO_EN
            }
            if (config.mode == mode) return@setOnCheckedStateChangeListener
            config = config.copy(mode = mode)
            binding.tvHudMode.text = "${mode.shortLabel} WHISPER"
            saveConfig()
            if (WhisperStateBus.state.value.isRunning) {
                WhisperForegroundService.start(this)
                Toast.makeText(this, "Mode switched: ${mode.label}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnDemoWhisper.setOnClickListener {
            val sc = PromptEngine.DEMO_SCENARIOS[demoIndex % PromptEngine.DEMO_SCENARIOS.size]
            demoIndex++
            val ts = timeFmt.format(Date())
            WhisperStateBus.appendEntry(TranscriptEntry(isWhisper = false, label = "TEST", text = sc.ambient, timestamp = ts))
            if (sc.directedToWearer && sc.whisperText != null) {
                WhisperStateBus.appendEntry(TranscriptEntry(isWhisper = true, label = sc.verdict, text = sc.whisperText, timestamp = ts))
                WhisperStateBus.update { it.copy(latestWhisper = sc.whisperText) }
                speakDemo(sc.whisperText, sc.whisperLang)
            } else {
                WhisperStateBus.appendEntry(TranscriptEntry(isWhisper = false, label = sc.verdict, text = "Stayed muted (${sc.visualCue})", timestamp = ts))
                WhisperStateBus.update { it.copy(latestWhisper = "[MUTED] ${sc.verdict}") }
            }
        }

        binding.btnReply.setOnClickListener { WhisperForegroundService.toggleReply(this) }
        binding.btnHistory.setOnClickListener { HistoryDialogs(this).showDays(config.keepHistory) }
        binding.btnPrivacy.setOnClickListener { setup.showNoticeText() }
        binding.btnWrongTranslation.setOnClickListener { reportWrongTranslation() }
        binding.swKeepHistory.setOnCheckedChangeListener { _, checked ->
            config = config.copy(keepHistory = checked); saveConfig(updateLiveTuning = true)
        }

        binding.sbVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvVolumeVal.text = "$progress%"
                if (fromUser) {
                    config = config.copy(whisperVolume = progress / 100f)
                    saveConfig(updateLiveTuning = true)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.sbNoiseGate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val db = progress - 64
                binding.tvNoiseGateVal.text = "$db dB"
                if (fromUser) {
                    config = config.copy(noiseGateDb = db)
                    saveConfig(updateLiveTuning = true)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // Neural CAM++ threshold slider: 25% .. 60% (progress 0..35, default 40%)
        binding.sbVoiceThreshold.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = 25 + progress
                binding.tvVoiceThresholdVal.text = "$pct%"
                if (fromUser) {
                    config = config.copy(voiceMatchThreshold = pct / 100f)
                    saveConfig(updateLiveTuning = true)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.etContextNote.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isPopulatingUi) return
                config = config.copy(contextNote = s?.toString() ?: "")
                saveConfig()
            }
        })

        val spinnerListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isPopulatingUi) return
                config = config.copy(
                    model = PromptEngine.SUPPORTED_MODELS[binding.spModel.selectedItemPosition],
                    voiceName = PromptEngine.PRESET_VOICES[binding.spVoice.selectedItemPosition]
                )
                saveConfig()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        binding.spModel.onItemSelectedListener = spinnerListener
        binding.spVoice.onItemSelectedListener = spinnerListener

        binding.swMusicFilterEnabled.setOnCheckedChangeListener { _, checked ->
            config = config.copy(musicFilterEnabled = checked); saveConfig(updateLiveTuning = true)
        }
        binding.swVoiceIdEnabled.setOnCheckedChangeListener { _, checked ->
            config = config.copy(voiceIdEnabled = checked); saveConfig(updateLiveTuning = true)
        }
        binding.swBluetoothSco.setOnCheckedChangeListener { _, checked ->
            config = config.copy(useBluetoothSco = checked); saveConfig()
        }
        binding.swCameraEnabled.setOnCheckedChangeListener { _, checked ->
            config = config.copy(cameraEnabled = checked); saveConfig()
            binding.cameraContainer.visibility = if (checked) View.VISIBLE else View.GONE
            if (WhisperStateBus.state.value.isRunning) {
                if (checked) startCameraPreview() else stopCameraPreview()
            }
        }

        binding.btnBatteryOpt.setOnClickListener { requestIgnoreBatteryOptimization() }
        binding.tvSettingsVersion.setOnClickListener { showWhatsNewDialog() }
    }

    private fun speakDemo(text: String, lang: String) {
        if (!ttsReady) {
            Toast.makeText(this, "This phone has no speech output for the test.", Toast.LENGTH_SHORT).show()
            return
        }
        tts?.language = if (lang.startsWith("en")) Locale.US else Locale("tr", "TR")
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "demo_$demoIndex")
    }

    private fun reportWrongTranslation() {
        val line = HistoryRecorder().latest(WhisperStateBus.state.value.entries) ?: return
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { HistoryStore.of(this@MainActivity).reportWrong(LocalDate.now(), line) }.isSuccess
            }
            val text = if (saved) "Saved on this phone. Open History to see or share it." else "Could not save it."
            Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimization() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Battery optimization is already disabled ✓", Toast.LENGTH_SHORT).show()
            updateBatteryOptButton()
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {
                Toast.makeText(this, "Go to Settings > Battery and set WhisperGlass to Unrestricted.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun requestPermissionsAndStart() {
        if (!ConfigStore.isNoticeAccepted(this)) {
            runSetup(then = { requestPermissionsAndStart() })
            return
        }
        if (config.apiKey.isBlank()) {
            showApiKeyDialog(startAfterSave = true)
            return
        }

        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (config.cameraEnabled &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            config.useBluetoothSco &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }

        if (needed.isNotEmpty()) {
            startPermissionLauncher.launch(needed.toTypedArray())
        } else {
            launchContinuousService()
        }
    }

    private fun launchContinuousService() {
        ConfigStore.save(this, config)
        if (NeuralSpeakerVerifier.getSavedTemplateCount(this) == 0) {
            Toast.makeText(
                this,
                "English speech is auto-muted. Tip: tap 'Enroll My Voice' so your Turkish words stay muted too.",
                Toast.LENGTH_LONG
            ).show()
        }
        WhisperForegroundService.start(this)
        if (config.cameraEnabled &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            startCameraPreview()
        }
    }

    private fun startCameraPreview() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                provider.unbindAll()

                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(binding.cameraPreview.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { analyzer ->
                        analyzer.setAnalyzer(cameraExecutor) { image -> processCameraFrame(image) }
                    }

                val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }
                provider.bindToLifecycle(this, selector, preview, analysis)
            } catch (_: Throwable) {
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCameraPreview() {
        try { cameraProvider?.unbindAll() } catch (_: Throwable) {}
        cameraProvider = null
    }

    private fun processCameraFrame(image: ImageProxy) {
        try {
            if (!WhisperStateBus.state.value.isRunning || !config.cameraEnabled) return
            val now = SystemClock.elapsedRealtime()
            val minInterval = (1000f / config.cameraFps.coerceIn(0.25f, 2f)).toLong()
            if (now - lastFrameSentAt < minInterval) return

            val yPlane = image.planes[0]
            val yBuf = yPlane.buffer
            val w = image.width
            val h = image.height
            val rowStride = yPlane.rowStride
            val sig = IntArray(64)
            var idx = 0
            for (gy in 0 until 8) {
                val py = (gy * h) / 8
                for (gx in 0 until 8) {
                    val px = (gx * w) / 8
                    val pos = py * rowStride + px
                    sig[idx++] = if (pos < yBuf.limit()) (yBuf.get(pos).toInt() and 0xFF) else 0
                }
            }
            val prev = lastLumaSignature
            var avgDiff = 100
            if (prev != null) {
                var sum = 0
                for (i in sig.indices) sum += abs(sig[i] - prev[i])
                avgDiff = sum / sig.size
            }
            if (avgDiff < 5 && (now - lastFrameSentAt) <= 4200L) return

            lastLumaSignature = sig
            val rawBitmap = image.toBitmap()
            val rotation = image.imageInfo.rotationDegrees
            val scale = minOf(1f, 512f / maxOf(rawBitmap.width, rawBitmap.height).toFloat())
            val matrix = android.graphics.Matrix().apply {
                if (scale < 1f) postScale(scale, scale)
                if (rotation != 0) postRotate(rotation.toFloat())
            }
            val transformed = android.graphics.Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
            if (transformed !== rawBitmap) rawBitmap.recycle()
            val out = ByteArrayOutputStream()
            transformed.compress(android.graphics.Bitmap.CompressFormat.JPEG, 65, out)
            transformed.recycle()

            lastFrameSentAt = now
            WhisperForegroundService.sendCameraFrame(out.toByteArray())
        } catch (_: Throwable) {
        } finally {
            image.close()
        }
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WhisperStateBus.state.collect { st ->
                    if (st.isRunning) {
                        binding.btnStartStop.text = "STOP — LIVE TRANSLATING"
                        binding.btnStartStop.setBackgroundColor(getColor(R.color.wg_crimson))
                        binding.btnStartStop.setTextColor(getColor(R.color.wg_text_primary))
                        binding.btnTeachLastVoice.visibility = View.VISIBLE
                    } else {
                        binding.btnStartStop.text = "START — LIVE TRANSLATE"
                        binding.btnStartStop.setBackgroundColor(getColor(R.color.wg_amber))
                        binding.btnStartStop.setTextColor(getColor(R.color.wg_amber_dark))
                        binding.btnTeachLastVoice.visibility = View.GONE
                    }

                    binding.btnReply.visibility = if (st.isRunning) View.VISIBLE else View.GONE
                    binding.btnReply.text = when (st.replyState) {
                        ReplyState.IDLE -> "Reply in Turkish"
                        ReplyState.LISTENING -> "Done — Say It in Turkish"
                        ReplyState.SPEAKING -> "Stop the Turkish"
                    }
                    binding.btnWrongTranslation.visibility =
                        if (st.entries.any { it.isWhisper && it.turnId > 0L }) View.VISIBLE else View.GONE

                    val (badgeText, badgeColor) = if (st.connectionLost) {
                        "NO CONNECTION" to getColor(R.color.wg_crimson)
                    } else when (st.connectionState) {
                        "connected" -> "LIVE" to getColor(R.color.wg_emerald)
                        "connecting" -> "CONNECTING" to getColor(R.color.wg_amber)
                        "error" -> "ERROR" to getColor(R.color.wg_crimson)
                        else -> "READY" to getColor(R.color.wg_text_secondary)
                    }
                    binding.tvStatusBadge.text = badgeText
                    binding.tvStatusBadge.setTextColor(badgeColor)

                    val latStr = st.latencyMs?.let { "$it ms" } ?: "-- ms"
                    val simPart = if (st.voiceSimilarityPct > 0) " · ID ${st.voiceSimilarityPct}%" else ""
                    binding.tvTelemetry.text = "${st.statusDetail} · $latStr · ${st.rmsDb} dB$simPart"

                    binding.pbAudioLevel.progress = (st.rmsDb + 72).coerceIn(0, 72)
                    binding.tvWhisperText.text = st.latestWhisper

                    val distLabel = if (st.lastDistanceTag.isNotEmpty()) "RANGE: ${st.lastDistanceTag}" else "RANGE: --"
                    binding.tvDistancePill.text = distLabel
                    binding.tvDistancePill.setTextColor(
                        when (st.lastDistanceTag) {
                            "NEAR" -> getColor(R.color.wg_emerald)
                            "FAR" -> getColor(R.color.wg_amber)
                            else -> getColor(R.color.wg_text_muted)
                        }
                    )

                    binding.tvQueuePill.text = "QUEUE: ${st.queueDepth}"
                    binding.tvQueuePill.setTextColor(
                        if (st.queueDepth > 0) getColor(R.color.wg_amber) else getColor(R.color.wg_text_muted)
                    )

                    if (st.sleepProtectionActive) {
                        binding.tvSleepPill.text = "SLEEP GUARD ✓"
                        binding.tvSleepPill.setTextColor(getColor(R.color.wg_emerald))
                    } else {
                        binding.tvSleepPill.text = "SLEEP GUARD: READY"
                        binding.tvSleepPill.setTextColor(getColor(R.color.wg_text_muted))
                    }

                    val lastHeard = st.entries.lastOrNull { !it.isWhisper }?.text?.trim()
                    if (!lastHeard.isNullOrBlank()) {
                        binding.tvHeardPreview.visibility = View.VISIBLE
                        binding.tvHeardPreview.text = "Heard: $lastHeard"
                    } else {
                        binding.tvHeardPreview.visibility = View.GONE
                    }

                    val (gateText, gateColor) = when {
                        st.replyState == ReplyState.LISTENING -> "SPEAK ENGLISH NOW" to getColor(R.color.wg_emerald)
                        st.replyState == ReplyState.SPEAKING -> "SPEAKING TURKISH" to getColor(R.color.wg_amber)
                        st.connectionLost -> "NOBODY IS TRANSLATED" to getColor(R.color.wg_crimson)
                        st.wearerSpeaking -> "MUTED (SPEAKING)" to getColor(R.color.wg_crimson)
                        st.wearerVoiceAutoBlocked -> "YOUR VOICE (${st.voiceSimilarityPct}%) · MUTED" to getColor(R.color.wg_crimson)
                        st.questionForWearerAlert -> "QUESTION FOR YOU!" to getColor(R.color.wg_amber)
                        st.isWhispering && st.onPhoneSpeaker ->
                            "MIC PAUSED · USE EARPHONES" to getColor(R.color.wg_amber)
                        st.isWhispering -> "WHISPERING" to getColor(R.color.wg_amber)
                        st.isRunning && st.gateOpen -> "SPEECH DETECTED" to getColor(R.color.wg_emerald)
                        st.isRunning -> "LISTENING" to getColor(R.color.wg_text_secondary)
                        else -> "STANDBY" to getColor(R.color.wg_text_muted)
                    }
                    binding.tvGateState.text = gateText
                    binding.tvGateState.setTextColor(gateColor)

                    binding.btnWearerSpeaking.text = if (st.wearerSpeaking) "Resume Listening" else "I'm Speaking"

                    if (st.isRunning && config.cameraEnabled) {
                        binding.tvCamStats.text = "GAZE FRAMES: ${st.framesSent}"
                    }

                    if (st.entries.isNotEmpty()) {
                        val rendered = st.entries.takeLast(6).joinToString("\n\n") { e ->
                            val prefix = if (e.isWhisper) "▶ [${e.timestamp}] ${e.label}:" else "• [${e.timestamp}] ${e.label}:"
                            "$prefix\n${e.text}"
                        }
                        binding.tvFeedLog.text = rendered
                    } else if (st.logs.isNotEmpty()) {
                        binding.tvFeedLog.text = st.logs.take(8).joinToString("\n")
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        activeEnrollSession?.cancel()
        tts?.shutdown()
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}
