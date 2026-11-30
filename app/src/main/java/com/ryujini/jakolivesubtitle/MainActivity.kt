package com.ryujini.jakolivesubtitle

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged

class MainActivity : AppCompatActivity() {

    private lateinit var overlayRow: TextView
    private lateinit var micRow: TextView
    private lateinit var statusText: TextView
    private lateinit var modelInfo: TextView
    private lateinit var engineSummary: TextView
    private lateinit var advancedToggle: TextView
    private lateinit var advancedSection: View
    private lateinit var engineGroup: RadioGroup
    private lateinit var keyRow: View
    private lateinit var apiKeyInput: EditText
    private lateinit var toggleKeyButton: Button
    private lateinit var keyHint: TextView
    private lateinit var keyState: TextView

    private var currentMode: Prefs.Mode = Prefs.Mode.OFFLINE
    private var keyVisible = false
    private var advancedOpen = false
    private var waitingForOverlayPermission = false

    private val captureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                toast("플로팅 자막을 시작합니다")
                SubtitleService.start(this, result.resultCode, data)
                statusText.text = "자막이 켜졌습니다. 다른 앱을 열어 영어/일본어 소리를 재생해 보세요."
                moveTaskToBack(true)
            } else {
                statusText.text = "화면 캡처 허용이 필요합니다. '자막 시작'을 다시 눌러 주세요."
            }
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val denied = result.filterValues { granted -> !granted }.keys
            if (denied.isEmpty()) {
                requestScreenCapture()
            } else {
                statusText.text =
                    "권한이 거부되었습니다: " + denied.joinToString(", ") { it.substringAfterLast('.') }
            }
        }

    private val exitReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            finishAndRemoveTask()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        overlayRow = findViewById(R.id.overlayRow)
        micRow = findViewById(R.id.micRow)
        statusText = findViewById(R.id.statusText)
        modelInfo = findViewById(R.id.modelInfo)
        engineSummary = findViewById(R.id.engineSummary)
        advancedToggle = findViewById(R.id.advancedToggle)
        advancedSection = findViewById(R.id.advancedSection)
        engineGroup = findViewById(R.id.engineGroup)
        keyRow = findViewById(R.id.keyRow)
        apiKeyInput = findViewById(R.id.apiKeyInput)
        toggleKeyButton = findViewById(R.id.toggleKey)
        keyHint = findViewById(R.id.keyHint)
        keyState = findViewById(R.id.keyState)

        findViewById<Button>(R.id.startButton).setOnClickListener { beginStart() }
        overlayRow.setOnClickListener { openOverlaySettings() }
        engineSummary.setOnClickListener { setAdvancedOpen(!advancedOpen) }
        advancedToggle.setOnClickListener { setAdvancedOpen(!advancedOpen) }

        Prefs.migrateToKeyFreeDefault(this)
        setUpEngineSettings()

        if (intent?.getBooleanExtra(EXTRA_START_CAPTURE, false) == true) {
            statusText.text = "화면 캡처를 허용하면 자막이 다시 시작됩니다."
            window.decorView.post { beginStart() }
        }

        ContextCompat.registerReceiver(
            this,
            exitReceiver,
            IntentFilter(SubtitleService.ACTION_EXIT_APP),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    // ------------------------------------------------------------- engine settings

    private fun setUpEngineSettings() {
        currentMode = Prefs.mode(this)
        engineGroup.check(radioIdFor(currentMode))
        // The optional AI section stays folded unless the user already chose an AI engine.
        setAdvancedOpen(currentMode.isAi, fromUser = false)

        // Only the user's own key is shown; the built-in one never leaves BuildConfig.
        apiKeyInput.setText(Prefs.savedApiKey(this, currentMode))
        apiKeyInput.doAfterTextChanged { text ->
            Prefs.setApiKey(this, currentMode, text?.toString().orEmpty())
            refreshKeyState()
        }

        toggleKeyButton.setOnClickListener {
            keyVisible = !keyVisible
            applyKeyVisibility()
        }

        keyHint.setOnClickListener { openUrl("https://aistudio.google.com/app/apikey") }

        engineGroup.setOnCheckedChangeListener { _, checkedId ->
            val selected = when (checkedId) {
                R.id.radioGemini -> Prefs.Mode.GEMINI
                R.id.radioOpenai -> Prefs.Mode.OPENAI
                else -> Prefs.Mode.OFFLINE
            }
            if (selected == currentMode) return@setOnCheckedChangeListener
            currentMode = selected
            Prefs.setMode(this, selected)
            apiKeyInput.setText(Prefs.savedApiKey(this, selected))
            applyKeyVisibility()
            refreshEngineUi()
            if (SubtitleService.isRunning) {
                toast("바뀐 엔진은 자막을 다시 시작하면 적용됩니다")
            }
        }

        applyKeyVisibility()
        refreshEngineUi()
    }

    private fun setAdvancedOpen(open: Boolean, fromUser: Boolean = true) {
        advancedOpen = open
        advancedSection.visibility = if (open) View.VISIBLE else View.GONE
        advancedToggle.text = if (open) {
            "고급 설정 (선택: 개인 AI 키) ▾"
        } else {
            "고급 설정 (선택: 개인 AI 키) ▸"
        }
        if (fromUser && open) {
            apiKeyInput.clearFocus()
        }
    }

    private fun radioIdFor(mode: Prefs.Mode): Int = when (mode) {
        Prefs.Mode.GEMINI -> R.id.radioGemini
        Prefs.Mode.OPENAI -> R.id.radioOpenai
        Prefs.Mode.OFFLINE -> R.id.radioOffline
    }

    private fun applyKeyVisibility() {
        apiKeyInput.inputType = if (keyVisible) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        apiKeyInput.typeface = Typeface.MONOSPACE
        apiKeyInput.setSelection(apiKeyInput.text.length)
        toggleKeyButton.text = if (keyVisible) "숨기기" else "보기"
    }

    private fun refreshEngineUi() {
        val ai = currentMode.isAi
        keyRow.visibility = if (ai) View.VISIBLE else View.GONE
        keyHint.visibility = if (ai) View.VISIBLE else View.GONE
        keyState.visibility = if (ai) View.VISIBLE else View.GONE

        engineSummary.text = when (currentMode) {
            Prefs.Mode.OFFLINE -> "지금 엔진: 무료 오프라인 · Sherpa-ONNX SenseVoice (API 키 필요 없음)"
            Prefs.Mode.GEMINI -> "지금 엔진: Gemini 실시간 자막 (WebSocket · 키를 비우면 내장 키 자동 사용)"
            Prefs.Mode.OPENAI -> "지금 엔진: OpenAI (내 API 키 사용)"
        }

        keyHint.text = when (currentMode) {
            Prefs.Mode.GEMINI -> if (Prefs.hasBuiltInKey(Prefs.Mode.GEMINI)) {
                "비워 두면 앱에 내장된 Gemini 키로 바로 동작합니다. 내 키를 쓰고 싶으면 Google AI Studio(aistudio.google.com)에서 받아 여기에 붙여 넣으세요 — 여기를 누르면 열립니다. 입력한 키는 이 폰에만 저장됩니다."
            } else {
                "Gemini 키는 Google AI Studio(aistudio.google.com)에서 무료로 받을 수 있습니다. 여기를 누르면 열립니다. 키는 이 폰에만 저장됩니다."
            }
            Prefs.Mode.OPENAI ->
                "OpenAI 키는 platform.openai.com에서 발급합니다(유료). Whisper로 받아쓴 뒤 GPT가 자막으로 다듬습니다. 키는 이 폰에만 저장됩니다."
            Prefs.Mode.OFFLINE -> ""
        }

        modelInfo.text = if (ai) {
            if (currentMode == Prefs.Mode.GEMINI) {
                "Gemini 실시간 모드: 소리를 폰에서 음성 구간만 골라 WebSocket으로 흘려보내고, 받아쓴 문장을 폰 안의 번역 모델로 한국어 자막으로 만듭니다. 처음 한 번 번역 모델을 내려받고, 그 뒤에는 인터넷과 Gemini 키만 있으면 됩니다. (오프라인 엔진으로 돌아가려면 위에서 '무료 오프라인'을 고르세요.)"
            } else {
                "AI 모드: 일본어 인식 모델을 받지 않습니다. 소리를 2~4초 단위로 잘라 AI에 보내 번역하므로 인터넷과 API 키가 필요합니다. (오프라인 엔진으로 돌아가려면 위에서 '무료 오프라인'을 고르세요.)"
            }
        } else {
            val ready = ModelStore.isReady(this)
            val big = ModelStore.downloadSummary()
            if (ready) {
                "고성능 일본어 모델(SenseVoice) 준비됨 — 이제 인터넷 없이 폰 안에서 인식·번역합니다."
            } else {
                "첫 시작 때 고성능 일본어 인식 모델($big)을 한 번만 내려받습니다. 받은 뒤에는 인터넷 없이, API 키 없이 동작합니다."
            }
        }
        refreshKeyState()
    }

    private fun refreshKeyState() {
        if (!currentMode.isAi) return
        val key = apiKeyInput.text?.toString().orEmpty().trim()
        val builtIn = Prefs.hasBuiltInKey(currentMode)
        keyState.text = when {
            key.isEmpty() && builtIn -> "✅ 내장 키를 자동으로 사용합니다 (직접 넣으면 그 키를 씁니다)"
            key.isEmpty() -> "⚠ API 키가 비어 있습니다"
            key.length < 12 -> "⚠ 키가 너무 짧습니다 — 다시 확인해 주세요"
            else -> "✅ 키 저장됨 (" + key.take(4) + "…" + key.takeLast(4) + ")"
        }
        keyState.setTextColor(
            ContextCompat.getColor(
                this,
                if (key.length >= 12 || (key.isEmpty() && builtIn)) R.color.ok else R.color.warn
            )
        )
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            toast("브라우저를 열 수 없습니다: $url")
        }
    }

    // ------------------------------------------------------------- capture flow

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_START_CAPTURE, false)) {
            beginStart()
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(exitReceiver)
        } catch (e: Exception) {
            // not registered
        }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionRows()
        refreshEngineUi()
        if (waitingForOverlayPermission && Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = false
            beginStart()
        }
    }

    private fun beginStart() {
        if (!Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = true
            toast("'다른 앱 위에 표시' 권한을 켜 주세요")
            openOverlaySettings()
            return
        }
        if (currentMode.isAi && Prefs.apiKey(this, currentMode).length < 12) {
            statusText.text =
                "${currentMode.label} 모드는 API 키가 필요합니다. 아래 '고급 설정'에 키를 넣어 주세요."
            toast("API 키를 먼저 넣어 주세요")
            setAdvancedOpen(true)
            apiKeyInput.requestFocus()
            return
        }
        val missing = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
            return
        }
        requestScreenCapture()
    }

    private fun requestScreenCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            captureLauncher.launch(manager.createScreenCaptureIntent())
        } catch (e: Exception) {
            statusText.text = "화면 캡처를 열지 못했습니다: ${e.message}"
        }
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    private fun refreshPermissionRows() {
        val overlayOk = Settings.canDrawOverlays(this)
        overlayRow.text = if (overlayOk) {
            "✅ 다른 앱 위에 표시 — 허용됨"
        } else {
            "⚠️ 다른 앱 위에 표시 — 눌러서 허용"
        }
        overlayRow.setTextColor(ContextCompat.getColor(this, if (overlayOk) R.color.ok else R.color.warn))

        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val notifOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val allOk = micOk && notifOk
        micRow.text = if (allOk) {
            "✅ 마이크 · 알림 — 허용됨"
        } else {
            "⚠️ 마이크 · 알림 — '자막 시작'을 누르면 요청합니다"
        }
        micRow.setTextColor(ContextCompat.getColor(this, if (allOk) R.color.ok else R.color.warn))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_START_CAPTURE = "start_capture"
    }
}
