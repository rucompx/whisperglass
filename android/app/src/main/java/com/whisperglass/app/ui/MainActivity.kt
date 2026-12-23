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
import com.whisperglass.app.audio.WearerVoiceMatcher
import com.whisperglass.app.config.ConfigStore
import com.whisperglass.app.config.GateSensitivity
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var voiceMatcher: WearerVoiceMatcher
    private var config: WhisperConfig = WhisperConfig()
    private var isPopulatingUi = false
    private var isEnrollingVoice = false

    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    @Volatile private var lastFrameSentAt = 0L
    @Volatile private var lastLumaSignature: IntArray? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var demoIndex = 0
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val nativeLanguages = listOf("Türkçe", "İngilizce", "Almanca", "Fransızca", "İspanyolca", "Arapça")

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
            runVoiceEnrollment()
        } else {
            Toast.makeText(this, "Sesinizi tanıtmak için mikrofon izni gereklidir.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        voiceMatcher = WearerVoiceMatcher(this)
        config = ConfigStore.load(this)
        initTts()
        setupSpinners()
        populateUiFromConfig()
        bindControls()
        observeServiceState()
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                tts?.setSpeechRate(1.06f)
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
        binding.spSensitivity.adapter = makeAdapter(GateSensitivity.entries.map { it.label })
        binding.spNativeLang.adapter = makeAdapter(nativeLanguages)
    }

    private fun populateUiFromConfig() {
        isPopulatingUi = true

        binding.etApiKey.setText(config.apiKey)
        binding.etWearerName.setText(config.wearerName)
        binding.etWearerAliases.setText(config.wearerAliases)
        binding.etContextNote.setText(config.contextNote)

        binding.spModel.setSelection(PromptEngine.SUPPORTED_MODELS.indexOf(config.model).coerceAtLeast(0))
        binding.spVoice.setSelection(PromptEngine.PRESET_VOICES.indexOf(config.voiceName).coerceAtLeast(0))
        binding.spSensitivity.setSelection(GateSensitivity.entries.indexOf(config.sensitivity).coerceAtLeast(0))
        binding.spNativeLang.setSelection(nativeLanguages.indexOf(config.nativeLang).coerceAtLeast(0))

        when (config.mode) {
            WhisperMode.TR_TO_EN -> binding.chipModePrompter.isChecked = true
            WhisperMode.BILINGUAL -> binding.chipModeTranslate.isChecked = true
            WhisperMode.STRICT_GATE -> binding.chipModeStrict.isChecked = true
        }
        binding.tvHudMode.text = "MOD: ${config.mode.shortLabel}"

        val volPct = (config.whisperVolume * 100).toInt().coerceIn(0, 150)
        binding.sbVolume.progress = volPct
        binding.tvVolumeVal.text = "%$volPct"

        val gateProgress = (config.noiseGateDb + 64).coerceIn(0, 40)
        binding.sbNoiseGate.progress = gateProgress
        binding.tvNoiseGateVal.text = "${config.noiseGateDb} dB"

        val thresholdPct = (config.voiceMatchThreshold * 100).toInt().coerceIn(60, 92)
        binding.sbVoiceThreshold.progress = thresholdPct - 60
        binding.tvVoiceThresholdVal.text = "%$thresholdPct"

        binding.swOtherTrToEn.isChecked = config.translateOtherTurkishToEnglish
        binding.swVoiceIdEnabled.isChecked = config.voiceIdEnabled
        binding.swProactiveAudio.isChecked = config.proactiveAudio
        binding.swReplyInForeign.isChecked = config.replyInForeign
        binding.swCameraEnabled.isChecked = config.cameraEnabled
        binding.swBluetoothSco.isChecked = config.useBluetoothSco

        updateApiKeyBanner()
        updateVoiceEnrollCard()
        isPopulatingUi = false
    }

    private fun updateApiKeyBanner() {
        val hasKey = config.apiKey.isNotBlank()
        if (hasKey) {
            val masked = if (config.apiKey.length > 8) {
                "${config.apiKey.take(6)}••••${config.apiKey.takeLast(4)}"
            } else {
                "••••••••"
            }
            binding.tvApiKeyBannerTitle.text = "Gemini API Anahtarı Kayıtlı ✓"
            binding.tvApiKeyBannerTitle.setTextColor(getColor(R.color.wg_emerald))
            binding.tvApiKeyBannerSub.text = "Aktif anahtar: $masked (cihazda kayıtlı)"
            binding.btnOpenApiKeyDialog.text = "Değiştir"
            binding.btnOpenApiKeyDialog.setBackgroundColor(getColor(R.color.wg_elevated))
            binding.btnOpenApiKeyDialog.setTextColor(getColor(R.color.wg_text_primary))
        } else {
            binding.tvApiKeyBannerTitle.text = "Gemini API Anahtarı Gerekli"
            binding.tvApiKeyBannerTitle.setTextColor(getColor(R.color.wg_amber))
            binding.tvApiKeyBannerSub.text = "Başlamak için dokunup ücretsiz AI Studio anahtarı ekleyin"
            binding.btnOpenApiKeyDialog.text = "API Ekle"
            binding.btnOpenApiKeyDialog.setBackgroundColor(getColor(R.color.wg_amber))
            binding.btnOpenApiKeyDialog.setTextColor(getColor(R.color.wg_amber_dark))
        }
    }

    private fun updateVoiceEnrollCard() {
        val enrolled = voiceMatcher.hasProfile()
        if (enrolled) {
            val frames = voiceMatcher.getProfile()?.voicedFrames ?: 0
            binding.tvVoiceEnrollTitle.text = "Ses Profilin Kayıtlı ✓ (Kendi Sesin Çevrilmez)"
            binding.tvVoiceEnrollTitle.setTextColor(getColor(R.color.wg_emerald))
            binding.tvVoiceEnrollSub.text = "Ses izi aktif ($frames çerçeve) · Başkası Türkçe konuşursa İngilizce prompt fısıldar"
            binding.btnEnrollVoice.text = "Yenile"
            binding.btnEnrollVoice.setBackgroundColor(getColor(R.color.wg_elevated))
            binding.btnEnrollVoice.setTextColor(getColor(R.color.wg_text_primary))
        } else {
            binding.tvVoiceEnrollTitle.text = "Kendi Sesini Tanıt (5 sn)"
            binding.tvVoiceEnrollTitle.setTextColor(getColor(R.color.wg_amber))
            binding.tvVoiceEnrollSub.text = "Kendi sözlerin çevrilmesin, sadece başkaları konuşunca çevirsin"
            binding.btnEnrollVoice.text = "Sesimi Tanıt"
            binding.btnEnrollVoice.setBackgroundColor(getColor(R.color.wg_amber))
            binding.btnEnrollVoice.setTextColor(getColor(R.color.wg_amber_dark))
        }
    }

    private fun handleEnrollButtonClick() {
        if (isEnrollingVoice) return
        if (voiceMatcher.hasProfile()) {
            AlertDialog.Builder(this)
                .setTitle("Kişisel Ses Profili")
                .setMessage("Ses profiliniz kayıtlı. Yeniden 5 saniyelik kayıt almak mı yoksa profili silmek mi istersiniz?")
                .setPositiveButton("Yeniden Kaydet (5 sn)") { _, _ -> requestEnrollVoice() }
                .setNeutralButton("Profili Sil") { _, _ ->
                    voiceMatcher.clearProfile()
                    updateVoiceEnrollCard()
                    Toast.makeText(this, "Ses profili silindi.", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("İptal", null)
                .show()
        } else {
            requestEnrollVoice()
        }
    }

    private fun requestEnrollVoice() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            enrollPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            runVoiceEnrollment()
        }
    }

    @SuppressLint("MissingPermission")
    private fun runVoiceEnrollment() {
        if (isEnrollingVoice) return
        val wasRunning = WhisperStateBus.state.value.isRunning
        if (wasRunning) {
            WhisperForegroundService.stop(this)
            stopCameraPreview()
        }

        isEnrollingVoice = true
        binding.layoutEnrollProgress.visibility = View.VISIBLE
        binding.pbEnrollProgress.progress = 0
        binding.btnEnrollVoice.isEnabled = false
        binding.btnEnrollVoice.text = "Dinliyor..."

        lifecycleScope.launch {
            val enrolledProfile = withContext(Dispatchers.IO) {
                val sampleRate = 16000
                val durationSec = 5
                val totalBytes = sampleRate * 2 * durationSec
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val recBuf = maxOf(minBuf * 2, 6400)
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    recBuf
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    return@withContext null
                }

                val out = ByteArrayOutputStream(totalBytes)
                val chunk = ByteArray(3200) // 100 ms
                try {
                    recorder.startRecording()
                    while (out.size() < totalBytes) {
                        val read = recorder.read(chunk, 0, chunk.size)
                        if (read > 0) {
                            out.write(chunk, 0, read)
                            val pct = ((out.size() * 100L) / totalBytes).toInt().coerceIn(0, 100)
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
                voiceMatcher.enrollFromPcm16k(out.toByteArray())
            }

            isEnrollingVoice = false
            binding.layoutEnrollProgress.visibility = View.GONE
            binding.btnEnrollVoice.isEnabled = true
            updateVoiceEnrollCard()

            if (enrolledProfile != null) {
                Toast.makeText(
                    this@MainActivity,
                    "Sesiniz başarıyla tanımlandı! Artık kendi söyledikleriniz çevrilmeyecek.",
                    Toast.LENGTH_LONG
                ).show()
                if (wasRunning && config.apiKey.isNotBlank()) {
                    launchContinuousService()
                }
            } else {
                Toast.makeText(
                    this@MainActivity,
                    "Yeterli ses algılanamadı. Lütfen normal sesinizle 5 saniye boyunca konuşarak tekrar deneyin.",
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
            text = "1) Aşağıdan Google AI Studio'yu açıp ücretsiz API anahtarı oluşturun.\n2) Anahtarı kopyalayıp buraya yapıştırın (telefonda kalıcı saklanır)."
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
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply { marginEnd = (6 * resources.displayMetrics.density).toInt() }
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
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
                } catch (_: Throwable) {
                    Toast.makeText(this@MainActivity, "aistudio.google.com/apikey adresini tarayıcıda açın.", Toast.LENGTH_LONG).show()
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
                isPopulatingUi = true
                binding.etApiKey.setText(entered)
                isPopulatingUi = false
                config = config.copy(apiKey = entered)
                saveConfig()
                updateApiKeyBanner()
                Toast.makeText(this, "API anahtarı kaydedildi.", Toast.LENGTH_SHORT).show()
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
        updateApiKeyBanner()
        if (updateLiveTuning) {
            WhisperForegroundService.updateTuning(this)
        }
    }

    private fun bindControls() {
        binding.btnOpenApiKeyDialog.setOnClickListener {
            showApiKeyDialog(startAfterSave = config.apiKey.isBlank())
        }
        binding.cardApiKeyBanner.setOnClickListener {
            showApiKeyDialog(startAfterSave = config.apiKey.isBlank())
        }

        binding.btnEnrollVoice.setOnClickListener {
            handleEnrollButtonClick()
        }

        binding.btnStartStop.setOnClickListener {
            if (WhisperStateBus.state.value.isRunning) {
                WhisperForegroundService.stop(this)
                stopCameraPreview()
            } else {
                requestPermissionsAndStart()
            }
        }

        binding.btnWearerSpeaking.setOnClickListener {
            WhisperForegroundService.toggleWearerSpeaking(this)
        }

        binding.btnMuteMic.setOnClickListener {
            WhisperForegroundService.toggleMicMute(this)
        }

        binding.chipGroupMode.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val mode = when (id) {
                R.id.chipModeTranslate -> WhisperMode.BILINGUAL
                R.id.chipModeStrict -> WhisperMode.STRICT_GATE
                else -> WhisperMode.TR_TO_EN
            }
            config = config.copy(mode = mode)
            binding.tvHudMode.text = "MOD: ${mode.shortLabel}"
            saveConfig()
        }

        binding.btnDemoWhisper.setOnClickListener {
            val sc = PromptEngine.DEMO_SCENARIOS[demoIndex % PromptEngine.DEMO_SCENARIOS.size]
            demoIndex++
            val ts = timeFmt.format(Date())

            WhisperStateBus.appendEntry(
                TranscriptEntry(isWhisper = false, label = "DEMO ORTAM", text = sc.ambient, timestamp = ts)
            )

            if (sc.directedToWearer && sc.whisperText != null) {
                WhisperStateBus.appendEntry(
                    TranscriptEntry(
                        isWhisper = true,
                        label = "DEMO · ${sc.verdict}",
                        text = sc.whisperText,
                        timestamp = ts
                    )
                )
                WhisperStateBus.update {
                    it.copy(
                        latestWhisper = sc.whisperText,
                        statusDetail = "${sc.verdict} · ${sc.visualCue}"
                    )
                }
                if (ttsReady) {
                    val loc = if (sc.whisperLang.startsWith("en")) Locale.US else Locale("tr", "TR")
                    tts?.language = loc
                    tts?.speak(sc.whisperText, TextToSpeech.QUEUE_FLUSH, null, "demo_$demoIndex")
                }
            } else {
                WhisperStateBus.appendEntry(
                    TranscriptEntry(
                        isWhisper = false,
                        label = sc.verdict,
                        text = "Kulağa ses verilmedi (${sc.visualCue})",
                        timestamp = ts
                    )
                )
                WhisperStateBus.update {
                    it.copy(
                        latestWhisper = "[SESSİZ] ${sc.title} — ${sc.verdict}",
                        statusDetail = "${sc.verdict} · %${sc.confidencePct}"
                    )
                }
            }
        }

        val simpleWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isPopulatingUi) return
                config = config.copy(
                    apiKey = binding.etApiKey.text?.toString()?.trim() ?: "",
                    wearerName = binding.etWearerName.text?.toString()?.trim()?.ifEmpty { "Kullanıcı" } ?: "Kullanıcı",
                    wearerAliases = binding.etWearerAliases.text?.toString() ?: "",
                    contextNote = binding.etContextNote.text?.toString() ?: ""
                )
                saveConfig()
            }
        }
        binding.etApiKey.addTextChangedListener(simpleWatcher)
        binding.etWearerName.addTextChangedListener(simpleWatcher)
        binding.etWearerAliases.addTextChangedListener(simpleWatcher)
        binding.etContextNote.addTextChangedListener(simpleWatcher)

        val spinnerListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isPopulatingUi) return
                config = config.copy(
                    model = PromptEngine.SUPPORTED_MODELS[binding.spModel.selectedItemPosition],
                    voiceName = PromptEngine.PRESET_VOICES[binding.spVoice.selectedItemPosition],
                    sensitivity = GateSensitivity.entries[binding.spSensitivity.selectedItemPosition],
                    nativeLang = nativeLanguages[binding.spNativeLang.selectedItemPosition]
                )
                saveConfig()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        binding.spModel.onItemSelectedListener = spinnerListener
        binding.spVoice.onItemSelectedListener = spinnerListener
        binding.spSensitivity.onItemSelectedListener = spinnerListener
        binding.spNativeLang.onItemSelectedListener = spinnerListener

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

        binding.sbVoiceThreshold.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = 60 + progress
                binding.tvVoiceThresholdVal.text = "%$pct"
                if (fromUser) {
                    config = config.copy(voiceMatchThreshold = pct / 100f)
                    saveConfig(updateLiveTuning = true)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.swOtherTrToEn.setOnCheckedChangeListener { _, checked ->
            config = config.copy(translateOtherTurkishToEnglish = checked); saveConfig()
        }
        binding.swVoiceIdEnabled.setOnCheckedChangeListener { _, checked ->
            config = config.copy(voiceIdEnabled = checked); saveConfig(updateLiveTuning = true)
        }
        binding.swProactiveAudio.setOnCheckedChangeListener { _, checked ->
            config = config.copy(proactiveAudio = checked); saveConfig()
        }
        binding.swReplyInForeign.setOnCheckedChangeListener { _, checked ->
            config = config.copy(replyInForeign = checked); saveConfig()
        }
        binding.swCameraEnabled.setOnCheckedChangeListener { _, checked ->
            config = config.copy(cameraEnabled = checked); saveConfig()
            if (WhisperStateBus.state.value.isRunning) {
                if (checked) startCameraPreview() else stopCameraPreview()
            }
        }
        binding.swBluetoothSco.setOnCheckedChangeListener { _, checked ->
            config = config.copy(useBluetoothSco = checked); saveConfig()
        }

        binding.btnBatteryOpt.setOnClickListener {
            requestIgnoreBatteryOptimization()
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimization() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Pil optimizasyonu zaten kapalı — arka planda kesintisiz çalışır.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {
                Toast.makeText(this, "Ayarlar > Pil bölümünden WhisperGlass için kısıtlamasız seçin.", Toast.LENGTH_LONG).show()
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
                        analyzer.setAnalyzer(cameraExecutor) { image ->
                            processCameraFrame(image)
                        }
                    }

                val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }

                provider.bindToLifecycle(this, selector, preview, analysis)
                binding.viewfinderStandby.visibility = View.GONE
            } catch (_: Throwable) {
                binding.tvCamStats.text = "KAMERA: SADECE SES"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCameraPreview() {
        try {
            cameraProvider?.unbindAll()
        } catch (_: Throwable) {}
        cameraProvider = null
        binding.viewfinderStandby.visibility = View.VISIBLE
        binding.tvCamStats.text = "KAMERA: KAPALI"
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

            val stale = (now - lastFrameSentAt) > 4200L
            if (avgDiff < 5 && !stale) {
                WhisperStateBus.update { it.copy(framesSkipped = it.framesSkipped + 1) }
                return
            }

            lastLumaSignature = sig
            val jpeg = imageProxyToCompactJpeg(image, 512, 65) ?: return
            lastFrameSentAt = now
            WhisperForegroundService.sendCameraFrame(jpeg)
        } catch (_: Throwable) {
        } finally {
            image.close()
        }
    }

    private fun imageProxyToCompactJpeg(image: ImageProxy, maxDim: Int, quality: Int): ByteArray? {
        val rawBitmap = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        val scale = minOf(1f, maxDim.toFloat() / maxOf(rawBitmap.width, rawBitmap.height).toFloat())
        val matrix = android.graphics.Matrix().apply {
            if (scale < 1f) postScale(scale, scale)
            if (rotation != 0) postRotate(rotation.toFloat())
        }
        val transformed = android.graphics.Bitmap.createBitmap(
            rawBitmap,
            0,
            0,
            rawBitmap.width,
            rawBitmap.height,
            matrix,
            true
        )
        if (transformed !== rawBitmap) rawBitmap.recycle()
        val out = ByteArrayOutputStream()
        transformed.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, out)
        transformed.recycle()
        return out.toByteArray()
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WhisperStateBus.state.collect { st ->
                    if (st.isRunning) {
                        binding.btnStartStop.text = "DURDUR — AKTİF DİNLENİYOR"
                        binding.btnStartStop.setBackgroundColor(getColor(R.color.wg_crimson))
                        binding.btnStartStop.setTextColor(getColor(R.color.wg_text_primary))
                    } else {
                        binding.btnStartStop.text = "BAŞLAT — SÜREKLİ FISILTI"
                        binding.btnStartStop.setBackgroundColor(getColor(R.color.wg_amber))
                        binding.btnStartStop.setTextColor(getColor(R.color.wg_amber_dark))
                    }

                    binding.tvStatusDetail.text = st.statusDetail
                    val (badgeText, badgeColor) = when (st.connectionState) {
                        "connected" -> "CANLI" to getColor(R.color.wg_emerald)
                        "connecting" -> "BAĞLANIYOR" to getColor(R.color.wg_amber)
                        "error" -> "HATA" to getColor(R.color.wg_crimson)
                        else -> "HAZIR" to getColor(R.color.wg_text_secondary)
                    }
                    binding.tvStatusBadge.text = badgeText
                    binding.tvStatusBadge.setTextColor(badgeColor)

                    val latStr = st.latencyMs?.let { "$it ms" } ?: "-- ms"
                    val simPart = if (st.voiceSimilarityPct > 0) " · İZ %${st.voiceSimilarityPct}" else ""
                    binding.tvTelemetry.text = "$latStr · ${st.rmsDb} dB$simPart"

                    binding.pbAudioLevel.progress = (st.rmsDb + 72).coerceIn(0, 72)

                    binding.tvWhisperText.text = st.latestWhisper
                    val (gateText, gateColor) = when {
                        st.wearerSpeaking -> "MANUEL SUSTURMA" to getColor(R.color.wg_crimson)
                        st.wearerVoiceAutoBlocked -> "KENDİ SESİN (%${st.voiceSimilarityPct}) · ÇEVRİLMEDİ" to getColor(R.color.wg_crimson)
                        st.micMuted -> "MİK SESSİZ" to getColor(R.color.wg_text_muted)
                        st.isWhispering -> "FISILDANIYOR" to getColor(R.color.wg_amber)
                        st.isRunning && st.gateOpen -> "BAŞKA KONUŞMACI ALGILANDI" to getColor(R.color.wg_emerald)
                        st.isRunning -> "YÖNELİM & SES İZİ TARANIYOR" to getColor(R.color.wg_text_secondary)
                        else -> "BEKLEMEDE" to getColor(R.color.wg_text_muted)
                    }
                    binding.tvGateState.text = gateText
                    binding.tvGateState.setTextColor(gateColor)

                    binding.btnWearerSpeaking.text = if (st.wearerSpeaking) "Dinlemeye Dön" else "Ben Konuşuyorum"
                    binding.btnMuteMic.text = if (st.micMuted) "Mik Kapalı" else "Mikrofon"

                    if (st.isRunning && config.cameraEnabled) {
                        binding.tvCamStats.text = "GÖZ TEMASI: ${st.framesSent}"
                        if (cameraProvider == null &&
                            ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                        ) {
                            startCameraPreview()
                        }
                    } else if (!st.isRunning) {
                        binding.tvCamStats.text = "KAMERA: KAPALI"
                    }

                    if (st.entries.isNotEmpty()) {
                        val rendered = st.entries.takeLast(8).joinToString("\n\n") { e ->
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
