package com.whisperglass.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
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
import com.whisperglass.app.config.ConfigStore
import com.whisperglass.app.config.GateSensitivity
import com.whisperglass.app.config.WhisperConfig
import com.whisperglass.app.config.WhisperMode
import com.whisperglass.app.databinding.ActivityMainBinding
import com.whisperglass.app.prompt.PromptEngine
import com.whisperglass.app.service.TranscriptEntry
import com.whisperglass.app.service.WhisperForegroundService
import com.whisperglass.app.service.WhisperStateBus
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var config: WhisperConfig = WhisperConfig()
    private var isPopulatingUi = false

    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    @Volatile private var lastFrameSentAt = 0L
    @Volatile private var lastLumaSignature: IntArray? = null
    @Volatile private var latestJpegFrame: ByteArray? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var demoIndex = 0
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val nativeLanguages = listOf("Türkçe", "İngilizce", "Almanca", "Fransızca", "İspanyolca", "Arapça")

    private val permissionLauncher = registerForActivityResult(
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

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale("tr", "TR"))
                ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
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
            WhisperMode.PROMPTER -> binding.chipModePrompter.isChecked = true
            WhisperMode.TRANSLATE -> binding.chipModeTranslate.isChecked = true
            WhisperMode.STRICT_GATE -> binding.chipModeStrict.isChecked = true
            WhisperMode.VISUAL_GUIDE -> binding.chipModeVisual.isChecked = true
        }
        binding.tvHudMode.text = "MOD: ${config.mode.shortLabel}"

        val volPct = (config.whisperVolume * 100).toInt().coerceIn(0, 150)
        binding.sbVolume.progress = volPct
        binding.tvVolumeVal.text = "%$volPct"

        val gateProgress = (config.noiseGateDb + 64).coerceIn(0, 40)
        binding.sbNoiseGate.progress = gateProgress
        binding.tvNoiseGateVal.text = "${config.noiseGateDb} dB"

        binding.swProactiveAudio.isChecked = config.proactiveAudio
        binding.swReplyInForeign.isChecked = config.replyInForeign
        binding.swCameraEnabled.isChecked = config.cameraEnabled
        binding.swBluetoothSco.isChecked = config.useBluetoothSco

        updateApiKeyBanner()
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

        androidx.appcompat.app.AlertDialog.Builder(this)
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
        // Top API Key Banner & Button
        binding.btnOpenApiKeyDialog.setOnClickListener {
            showApiKeyDialog(startAfterSave = config.apiKey.isBlank())
        }
        binding.cardApiKeyBanner.setOnClickListener {
            showApiKeyDialog(startAfterSave = config.apiKey.isBlank())
        }

        // Primary Start / Stop continuous service
        binding.btnStartStop.setOnClickListener {
            if (WhisperStateBus.state.value.isRunning) {
                WhisperForegroundService.stop(this)
                stopCameraPreview()
            } else {
                requestPermissionsAndStart()
            }
        }

        // Wearer Speaking (suppresses own-voice loop)
        binding.btnWearerSpeaking.setOnClickListener {
            WhisperForegroundService.toggleWearerSpeaking(this)
        }

        // Instant camera snap & translate
        binding.btnSnapTranslate.setOnClickListener {
            if (!WhisperStateBus.state.value.isRunning) {
                Toast.makeText(this, "Önce Başlat tuşuna basıp servisi açın.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            WhisperForegroundService.snapAndTranslate(latestJpegFrame)
            Toast.makeText(this, "Görsel taranıyor, kulağa fısıldanacak...", Toast.LENGTH_SHORT).show()
        }

        // Mic mute toggle
        binding.btnMuteMic.setOnClickListener {
            WhisperForegroundService.toggleMicMute(this)
        }

        // Mode chips
        binding.chipGroupMode.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val mode = when (id) {
                R.id.chipModeTranslate -> WhisperMode.TRANSLATE
                R.id.chipModeStrict -> WhisperMode.STRICT_GATE
                R.id.chipModeVisual -> WhisperMode.VISUAL_GUIDE
                else -> WhisperMode.PROMPTER
            }
            config = config.copy(mode = mode)
            binding.tvHudMode.text = "MOD: ${mode.shortLabel}"
            saveConfig()
        }

        // Built-in offline Demo Whisper Simulator (uses Android TextToSpeech)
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
                        label = "DEMO FISILTI (%${sc.confidencePct})",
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
                    tts?.speak(sc.whisperText, TextToSpeech.QUEUE_FLUSH, null, "demo_${demoIndex}")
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

        // Text watchers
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

        // Spinner listeners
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

        // Volume slider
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

        // Noise gate slider (-64 dB .. -24 dB)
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

        // Switches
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

        // Battery optimization exemption for uninterrupted always-on background use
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
            permissionLauncher.launch(needed.toTypedArray())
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

            // Fast 8x8 luma diff on Y plane to skip static scenes and save tokens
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
            latestJpegFrame = jpeg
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
                    // Start / Stop button visual state
                    if (st.isRunning) {
                        binding.btnStartStop.text = "DURDUR — AKTİF DİNLENİYOR"
                        binding.btnStartStop.setBackgroundColor(getColor(R.color.wg_crimson))
                        binding.btnStartStop.setTextColor(getColor(R.color.wg_text_primary))
                    } else {
                        binding.btnStartStop.text = "BAŞLAT — SÜREKLİ FISILTI"
                        binding.btnStartStop.setBackgroundColor(getColor(R.color.wg_amber))
                        binding.btnStartStop.setTextColor(getColor(R.color.wg_amber_dark))
                    }

                    // Status badge & telemetry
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
                    binding.tvTelemetry.text = "$latStr · ${st.rmsDb} dB"

                    // Audio meter bar
                    binding.pbAudioLevel.progress = (st.rmsDb + 72).coerceIn(0, 72)

                    // Gate state & Whisper ribbon
                    binding.tvWhisperText.text = st.latestWhisper
                    binding.tvGateState.text = when {
                        st.wearerSpeaking -> "KENDİ SESİN · SUSTURULDU"
                        st.micMuted -> "MİK SESSİZ"
                        st.isWhispering -> "FISILDANIYOR"
                        st.isRunning && st.gateOpen -> "SES ALGILANDI"
                        st.isRunning -> "YÖNELİM TARANIYOR"
                        else -> "BEKLEMEDE"
                    }

                    // Wearer Speaking & Mic buttons
                    binding.btnWearerSpeaking.text = if (st.wearerSpeaking) "Dinlemeye Dön" else "Ben Konuşuyorum"
                    binding.btnMuteMic.text = if (st.micMuted) "Kapalı" else "Mik"

                    // Camera stats
                    if (st.isRunning && config.cameraEnabled) {
                        binding.tvCamStats.text = "POV: ${st.framesSent} KARE"
                        if (cameraProvider == null &&
                            ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                        ) {
                            startCameraPreview()
                        }
                    } else if (!st.isRunning) {
                        binding.tvCamStats.text = "KAMERA: KAPALI"
                    }

                    // Feed transcript text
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
