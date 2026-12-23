package com.whisperglass.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.whisperglass.app.R
import com.whisperglass.app.audio.NeuralSpeakerVerifier
import com.whisperglass.app.config.ConfigStore
import com.whisperglass.app.config.WhisperConfig
import com.whisperglass.app.config.WhisperMode
import com.whisperglass.app.databinding.ActivityMainBinding
import com.whisperglass.app.prompt.PromptEngine
import com.whisperglass.app.service.TranscriptEntry
import com.whisperglass.app.service.WhisperForegroundService
import com.whisperglass.app.service.WhisperStateBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var config: WhisperConfig = WhisperConfig()
    private var isPopulatingUi = false
    private var isEnrollingVoice = false
    private var pendingEnrollReplace = true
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
            Toast.makeText(this, "Canlı çeviri için mikrofon izni gereklidir.", Toast.LENGTH_LONG).show()
        }
    }

    private val enrollPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            runVoiceEnrollment(replaceExisting = pendingEnrollReplace)
        } else {
            Toast.makeText(this, "Sesinizi tanıtmak için mikrofon izni gereklidir.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        config = ConfigStore.load(this)
        initTts()
        setupSpinners()
        populateUiFromConfig()
        bindControls()
        observeServiceState()
    }

    override fun onResume() {
        super.onResume()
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

        binding.etContextNote.setText(config.contextNote)
        binding.spModel.setSelection(PromptEngine.SUPPORTED_MODELS.indexOf(config.model).coerceAtLeast(0))
        binding.spVoice.setSelection(PromptEngine.PRESET_VOICES.indexOf(config.voiceName).coerceAtLeast(0))

        when (config.mode) {
            WhisperMode.TR_TO_EN -> binding.chipModeTrToEn.isChecked = true
            WhisperMode.BILINGUAL -> binding.chipModeBilingual.isChecked = true
            WhisperMode.STRICT_GATE -> binding.chipModeStrict.isChecked = true
        }
        binding.tvHudMode.text = "${config.mode.shortLabel} FISILTI"

        val volPct = (config.whisperVolume * 100).toInt().coerceIn(0, 150)
        binding.sbVolume.progress = volPct
        binding.tvVolumeVal.text = "%$volPct"

        val gateProgress = (config.noiseGateDb + 64).coerceIn(0, 40)
        binding.sbNoiseGate.progress = gateProgress
        binding.tvNoiseGateVal.text = "${config.noiseGateDb} dB"

        // Neural CAM++ threshold range: 40% .. 75% (default 54%)
        val thresholdPct = (config.voiceMatchThreshold * 100).toInt().coerceIn(40, 75)
        binding.sbVoiceThreshold.progress = thresholdPct - 40
        binding.tvVoiceThresholdVal.text = "%$thresholdPct"

        binding.swVoiceIdEnabled.isChecked = config.voiceIdEnabled
        binding.swBluetoothSco.isChecked = config.useBluetoothSco
        binding.swCameraEnabled.isChecked = config.cameraEnabled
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
            binding.tvSettingsApiStatus.text = "API Anahtarı Kayıtlı ✓ ($masked)"
            binding.tvSettingsApiStatus.setTextColor(getColor(R.color.wg_emerald))
        } else {
            binding.tvSettingsApiStatus.text = "API Anahtarı: Girilmemiş"
            binding.tvSettingsApiStatus.setTextColor(getColor(R.color.wg_amber))
        }
    }

    private fun updateBatteryOptButton() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            binding.btnBatteryOpt.text = "Pil Optimizasyonu Kapalı ✓ (Uyku Modu Hazır)"
            binding.btnBatteryOpt.setTextColor(getColor(R.color.wg_emerald))
            binding.btnBatteryOpt.strokeColor = android.content.res.ColorStateList.valueOf(getColor(R.color.wg_emerald))
        } else {
            binding.btnBatteryOpt.text = "Pil Optimizasyonunu Kapat (Uyku Modu İçin Önerilir)"
            binding.btnBatteryOpt.setTextColor(getColor(R.color.wg_amber))
            binding.btnBatteryOpt.strokeColor = android.content.res.ColorStateList.valueOf(getColor(R.color.wg_amber))
        }
    }

    private fun updateVoiceEnrollButton() {
        val count = NeuralSpeakerVerifier.getSavedTemplateCount(this)
        WhisperStateBus.update { it.copy(enrolledTemplates = count) }
        if (count > 0) {
            val check = if (count >= 3) "✓✓" else "✓"
            binding.btnEnrollVoice.text = "Ses İzi $check ($count/3)"
            binding.btnEnrollVoice.setTextColor(getColor(R.color.wg_emerald))
            binding.btnEnrollVoice.strokeColor = android.content.res.ColorStateList.valueOf(getColor(R.color.wg_emerald))
        } else {
            binding.btnEnrollVoice.text = "Sesimi Tanıt (3 sn)"
            binding.btnEnrollVoice.setTextColor(getColor(R.color.wg_amber))
            binding.btnEnrollVoice.strokeColor = android.content.res.ColorStateList.valueOf(getColor(R.color.wg_amber))
        }
    }

    private fun handleEnrollButtonClick() {
        if (isEnrollingVoice) return
        val count = NeuralSpeakerVerifier.getSavedTemplateCount(this)
        if (count > 0) {
            val builder = AlertDialog.Builder(this)
                .setTitle("Nöral Ses Profili (CAM++ · $count/3)")
            if (count < 3) {
                builder
                    .setMessage(
                        "Kayıtlı $count ses örneğiniz var. Farklı bir ton veya mesafede 1 örnek daha ekleyerek " +
                            "(en fazla 3) her koşulda sıfır hata ile tanınmasını sağlayabilirsiniz."
                    )
                    .setPositiveButton("Profili Güçlendir (+3 sn)") { _, _ -> requestEnrollVoice(replaceExisting = false) }
                    .setNeutralButton("Sıfırdan Kaydet") { _, _ -> requestEnrollVoice(replaceExisting = true) }
                    .setNegativeButton("Profili Sil") { _, _ ->
                        NeuralSpeakerVerifier.clearSavedProfile(this)
                        updateVoiceEnrollButton()
                        Toast.makeText(this, "Ses profili silindi.", Toast.LENGTH_SHORT).show()
                    }
            } else {
                builder
                    .setMessage("Maksimum 3/3 nöral ses örneğiniz kayıtlı. Sıfırdan kaydetmek veya profili silmek ister misiniz?")
                    .setPositiveButton("Sıfırdan Kaydet (3 sn)") { _, _ -> requestEnrollVoice(replaceExisting = true) }
                    .setNeutralButton("Profili Sil") { _, _ ->
                        NeuralSpeakerVerifier.clearSavedProfile(this)
                        updateVoiceEnrollButton()
                        Toast.makeText(this, "Ses profili silindi.", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Kapat", null)
            }
            builder.show()
        } else {
            requestEnrollVoice(replaceExisting = true)
        }
    }

    private fun requestEnrollVoice(replaceExisting: Boolean) {
        pendingEnrollReplace = replaceExisting
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            enrollPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            runVoiceEnrollment(replaceExisting = replaceExisting)
        }
    }

    @SuppressLint("MissingPermission")
    private fun runVoiceEnrollment(replaceExisting: Boolean) {
        if (isEnrollingVoice) return
        val wasRunning = WhisperStateBus.state.value.isRunning
        if (wasRunning) {
            WhisperForegroundService.stop(this)
            stopCameraPreview()
        }

        isEnrollingVoice = true
        binding.layoutEnrollProgress.visibility = View.VISIBLE
        binding.tvEnrollHint.text = if (replaceExisting) {
            "Normal sesle 3 saniye konuşun: \"Merhaba, bu benim sesim. Kendi söylediklerimi çevirme.\""
        } else {
            "3 saniye daha doğal konuşun (farklı ses tonu veya hafifçe kısık/yüksek olabilir)..."
        }
        binding.pbEnrollProgress.progress = 0
        binding.btnEnrollVoice.isEnabled = false
        binding.btnEnrollVoice.text = "Konuşun (3 sn)..."

        lifecycleScope.launch {
            val enrollResult = withContext(Dispatchers.IO) {
                val sampleRate = 16000
                val totalBytes = sampleRate * 2 * 3 // 3.0 seconds
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val recBuf = maxOf(minBuf * 2, 6400)
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    recBuf
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    return@withContext Pair(false, 0)
                }

                val out = ByteArrayOutputStream(totalBytes)
                val chunk = ByteArray(3200)
                try {
                    recorder.startRecording()
                    while (out.size() < totalBytes) {
                        val read = recorder.read(chunk, 0, chunk.size)
                        if (read > 0) {
                            out.write(chunk, 0, read)
                            val pct = ((out.size() * 90L) / totalBytes).toInt().coerceIn(0, 90)
                            withContext(Dispatchers.Main) {
                                binding.pbEnrollProgress.progress = pct
                            }
                        } else {
                            break
                        }
                    }
                } finally {
                    try {
                        recorder.stop()
                        recorder.release()
                    } catch (_: Throwable) {}
                }

                withContext(Dispatchers.Main) {
                    binding.tvEnrollHint.text = "Nöral ses izi çıkarılıyor (WeSpeaker CAM++)..."
                    binding.pbEnrollProgress.progress = 95
                }

                // Convert 16-bit LE PCM to FloatArray [-1, 1] and extract 512-dim CAM++ embedding
                val pcmBytes = out.toByteArray()
                val numSamples = pcmBytes.size / 2
                val floatAudio = FloatArray(numSamples)
                val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until numSamples) {
                    floatAudio[i] = bb.short / 32768f
                }

                val verifier = NeuralSpeakerVerifier(this@MainActivity)
                try {
                    val ok = verifier.enrollSample(floatAudio, replaceExisting = replaceExisting)
                    val newCount = verifier.templateCount()
                    Pair(ok, newCount)
                } finally {
                    verifier.close()
                }
            }

            isEnrollingVoice = false
            binding.pbEnrollProgress.progress = 100
            binding.layoutEnrollProgress.visibility = View.GONE
            binding.btnEnrollVoice.isEnabled = true
            updateVoiceEnrollButton()

            val (ok, newCount) = enrollResult
            if (ok) {
                Toast.makeText(
                    this@MainActivity,
                    "Nöral ses iziniz kaydedildi ✓ ($newCount/3) — Artık kendi sesiniz çevrilmez.",
                    Toast.LENGTH_LONG
                ).show()
                if (wasRunning && config.apiKey.isNotBlank()) {
                    launchContinuousService()
                }
            } else {
                Toast.makeText(
                    this@MainActivity,
                    "Ses çok kısık kaldı. Normal sesle 3 sn konuşarak tekrar deneyin.",
                    Toast.LENGTH_LONG
                ).show()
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
            text = "1) Aşağıdan Google AI Studio'yu açıp ücretsiz API anahtarı oluşturun.\n2) Kopyalayıp buraya yapıştırın (telefonda kalıcı saklanır)."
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
            text = "Panodan Yapıştır"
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
                    Toast.makeText(this@MainActivity, "Pano boş.", Toast.LENGTH_SHORT).show()
                }
            }
        }
        actionRow.addView(pasteBtn)

        val getKeyBtn = com.google.android.material.button.MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = "Anahtar Al"
            textSize = 12f
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
                } catch (_: Throwable) {
                    Toast.makeText(this@MainActivity, "aistudio.google.com/apikey adresini açın.", Toast.LENGTH_LONG).show()
                }
            }
        }
        actionRow.addView(getKeyBtn)
        container.addView(actionRow)

        AlertDialog.Builder(this)
            .setTitle("Gemini API Anahtarı")
            .setView(container)
            .setPositiveButton(if (startAfterSave) "Kaydet ve Başlat" else "Kaydet") { _, _ ->
                val entered = input.text?.toString()?.trim() ?: ""
                if (entered.isBlank()) {
                    Toast.makeText(this, "API anahtarı boş bırakıldı.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                config = config.copy(apiKey = entered)
                saveConfig()
                updateApiKeyUi()
                Toast.makeText(this, "API anahtarı kaydedildi ✓", Toast.LENGTH_SHORT).show()
                if (startAfterSave) {
                    requestPermissionsAndStart()
                }
            }
            .setNegativeButton("İptal", null)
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
            binding.btnToggleSettings.text = if (settingsVisible) "Kapat" else "Ayarlar"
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
        binding.btnWearerSpeaking.setOnClickListener { WhisperForegroundService.toggleWearerSpeaking(this) }

        binding.chipGroupMode.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val mode = when (id) {
                R.id.chipModeBilingual -> WhisperMode.BILINGUAL
                R.id.chipModeStrict -> WhisperMode.STRICT_GATE
                else -> WhisperMode.TR_TO_EN
            }
            if (config.mode == mode) return@setOnCheckedStateChangeListener
            config = config.copy(mode = mode)
            binding.tvHudMode.text = "${mode.shortLabel} FISILTI"
            saveConfig()
            if (WhisperStateBus.state.value.isRunning) {
                WhisperForegroundService.start(this)
                Toast.makeText(this, "Mod güncellendi: ${mode.label}", Toast.LENGTH_SHORT).show()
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
                if (ttsReady) {
                    tts?.language = if (sc.whisperLang.startsWith("en")) Locale.US else Locale("tr", "TR")
                    tts?.speak(sc.whisperText, TextToSpeech.QUEUE_FLUSH, null, "demo_$demoIndex")
                }
            } else {
                WhisperStateBus.appendEntry(TranscriptEntry(isWhisper = false, label = sc.verdict, text = "Sessiz kaldı (${sc.visualCue})", timestamp = ts))
                WhisperStateBus.update { it.copy(latestWhisper = "[SESSİZ] ${sc.verdict}") }
            }
        }

        binding.sbVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvVolumeVal.text = "%$progress"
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

        // Neural CAM++ threshold slider: 40% .. 75% (progress 0..35)
        binding.sbVoiceThreshold.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = 40 + progress
                binding.tvVoiceThresholdVal.text = "%$pct"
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
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimization() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Pil optimizasyonu zaten kapalı ✓", Toast.LENGTH_SHORT).show()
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
                Toast.makeText(this, "Ayarlar > Pil kısmından WhisperGlass için kısıtlamasız seçin.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun requestPermissionsAndStart() {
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
                        binding.btnStartStop.text = "DURDUR — AKTİF ÇEVİRİYOR"
                        binding.btnStartStop.setBackgroundColor(getColor(R.color.wg_crimson))
                        binding.btnStartStop.setTextColor(getColor(R.color.wg_text_primary))
                    } else {
                        binding.btnStartStop.text = "BAŞLAT — ETRAFI ÇEVİR"
                        binding.btnStartStop.setBackgroundColor(getColor(R.color.wg_amber))
                        binding.btnStartStop.setTextColor(getColor(R.color.wg_amber_dark))
                    }

                    val (badgeText, badgeColor) = when (st.connectionState) {
                        "connected" -> "CANLI" to getColor(R.color.wg_emerald)
                        "connecting" -> "BAĞLANIYOR" to getColor(R.color.wg_amber)
                        "error" -> "HATA" to getColor(R.color.wg_crimson)
                        else -> "HAZIR" to getColor(R.color.wg_text_secondary)
                    }
                    binding.tvStatusBadge.text = badgeText
                    binding.tvStatusBadge.setTextColor(badgeColor)

                    val latStr = st.latencyMs?.let { "$it ms" } ?: "-- ms"
                    val simPart = if (st.voiceSimilarityPct > 0) " · CAM++ %${st.voiceSimilarityPct}" else ""
                    binding.tvTelemetry.text = "${st.statusDetail} · $latStr · ${st.rmsDb} dB$simPart"

                    binding.pbAudioLevel.progress = (st.rmsDb + 72).coerceIn(0, 72)
                    binding.tvWhisperText.text = st.latestWhisper

                    // Live Distance / Queue / Sleep pills
                    val distLabel = if (st.lastDistanceTag.isNotEmpty()) "MESAFE: ${st.lastDistanceTag}" else "MESAFE: --"
                    binding.tvDistancePill.text = distLabel
                    binding.tvDistancePill.setTextColor(
                        when (st.lastDistanceTag) {
                            "YAKIN" -> getColor(R.color.wg_emerald)
                            "UZAK" -> getColor(R.color.wg_amber)
                            else -> getColor(R.color.wg_text_muted)
                        }
                    )

                    binding.tvQueuePill.text = "KUYRUK: ${st.queueDepth}"
                    binding.tvQueuePill.setTextColor(
                        if (st.queueDepth > 0) getColor(R.color.wg_amber) else getColor(R.color.wg_text_muted)
                    )

                    if (st.sleepProtectionActive) {
                        binding.tvSleepPill.text = "UYKU KORUMASI ✓"
                        binding.tvSleepPill.setTextColor(getColor(R.color.wg_emerald))
                    } else {
                        binding.tvSleepPill.text = "UYKU KORUMASI: HAZIR"
                        binding.tvSleepPill.setTextColor(getColor(R.color.wg_text_muted))
                    }

                    val lastHeard = st.entries.lastOrNull { !it.isWhisper }?.text?.trim()
                    if (!lastHeard.isNullOrBlank()) {
                        binding.tvHeardPreview.visibility = View.VISIBLE
                        binding.tvHeardPreview.text = "Duyulan: $lastHeard"
                    } else {
                        binding.tvHeardPreview.visibility = View.GONE
                    }

                    val (gateText, gateColor) = when {
                        st.wearerSpeaking -> "MANUEL SUSTURULDU" to getColor(R.color.wg_crimson)
                        st.wearerVoiceAutoBlocked -> "KENDİ SESİN (%${st.voiceSimilarityPct}) · ENGELLENDİ" to getColor(R.color.wg_crimson)
                        st.questionForWearerAlert -> "SANA SORU YÖNELTİLDİ!" to getColor(R.color.wg_amber)
                        st.isWhispering -> "İNGİLİZCE FISILDANIYOR" to getColor(R.color.wg_amber)
                        st.isRunning && st.gateOpen -> "KONUŞMA ALGILANDI" to getColor(R.color.wg_emerald)
                        st.isRunning -> "ETRAF DİNLENİYOR" to getColor(R.color.wg_text_secondary)
                        else -> "BEKLEMEDE" to getColor(R.color.wg_text_muted)
                    }
                    binding.tvGateState.text = gateText
                    binding.tvGateState.setTextColor(gateColor)

                    binding.btnWearerSpeaking.text = if (st.wearerSpeaking) "Dinlemeye Dön" else "Ben Konuşuyorum"

                    if (st.isRunning && config.cameraEnabled) {
                        binding.tvCamStats.text = "GÖZ TEMASI: ${st.framesSent}"
                    }

                    if (st.entries.isNotEmpty()) {
                        val rendered = st.entries.takeLast(6).joinToString("\n\n") { e ->
                            val prefix = if (e.isWhisper) "▶ [${e.timestamp}] ${e.label}:" else "• [${e.timestamp}] ${e.label}:"
                            "$prefix\n${e.text}"
                        }
                        binding.tvFeedLog.text = rendered
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        tts?.shutdown()
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}
