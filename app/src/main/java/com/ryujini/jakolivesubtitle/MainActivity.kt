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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var overlayRow: TextView
    private lateinit var micRow: TextView
    private lateinit var hubRow: TextView
    private lateinit var statusText: TextView
    private lateinit var modelInfo: TextView
    private lateinit var engineSummary: TextView
    private lateinit var advancedToggle: TextView
    private lateinit var advancedSection: View
    private lateinit var engineGroup: RadioGroup
    private lateinit var offlineGroup: RadioGroup
    private lateinit var offlineNote: TextView
    private lateinit var subtitleStyleGroup: RadioGroup
    private lateinit var subtitleStyleNote: TextView
    private lateinit var keyRow: View
    private lateinit var apiKeyInput: EditText
    private lateinit var toggleKeyButton: Button
    private lateinit var keyHint: TextView
    private lateinit var keyState: TextView
    private lateinit var versionText: TextView
    private lateinit var updateState: TextView
    private lateinit var updateButton: Button
    private lateinit var modelDownloadButton: Button
    private lateinit var modelImportButton: Button

    private val modelStore by lazy { SharedModelStore(this) }
    private var sharedModelBusy = false

    private val modelPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importSharedModel(uri)
        }

    private var currentMode: Prefs.Mode = Prefs.Mode.OFFLINE
    private var currentBackend: Prefs.OfflineBackend = Prefs.OfflineBackend.SPEECH
    private var currentStyle: Prefs.SubtitleStyle = Prefs.SubtitleStyle.COMPLETE
    private var keyVisible = false
    private var advancedOpen = false
    private var waitingForOverlayPermission = false

    // v1.3.2 업데이트: 확인 -> 내려받기 -> 설치
    // v1.3.4: 내려받기는 UpdateService(포그라운드)가 맡고, 화면은 UpdateStatus 만 읽습니다.
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pendingUpdate: UpdateChecker.Release? = null
    private var updateBusy = false
    private var waitingForInstallPermission = false
    private var autoInstallPath: String? = null

    // v1.3.4: 앱을 켜면 새 버전을 조용히 미리 받아 두고, 다 받으면 "업데이트할까요?" 를 묻습니다.
    private var readyDialogVersion: String? = null
    private var pendingReadyApkPath: String? = null
    private var autoCheckedUpdate = false
    /** 이번 세션에서 사용자가 직접 '업데이트 설치'를 눌러 시작한 내려받기인지. */
    private var userStartedDownload = false

    private val captureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                toast("플로팅 자막을 시작합니다")
                SubtitleService.start(this, result.resultCode, data)
                statusText.text =
                    "자막이 켜졌습니다. 다른 앱을 열어 영어/일본어 소리를 재생해 보세요. " +
                        "화면에 뜨는 자막은 플로팅 창의 OCR 버튼을 누르면 그 자리 그대로 읽어 한글로 바꿉니다."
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

    // 포그라운드 서비스가 내려받기 상태를 바꿀 때마다 화면을 갱신합니다.
    private val updateStatusListener: () -> Unit = {
        runOnUiThread { onUpdateStatusChanged(autoInstall = true) }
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
        hubRow = findViewById(R.id.hubRow)
        statusText = findViewById(R.id.statusText)
        modelInfo = findViewById(R.id.modelInfo)
        engineSummary = findViewById(R.id.engineSummary)
        advancedToggle = findViewById(R.id.advancedToggle)
        advancedSection = findViewById(R.id.advancedSection)
        engineGroup = findViewById(R.id.engineGroup)
        offlineGroup = findViewById(R.id.offlineBackendGroup)
        offlineNote = findViewById(R.id.offlineNote)
        subtitleStyleGroup = findViewById(R.id.subtitleStyleGroup)
        subtitleStyleNote = findViewById(R.id.subtitleStyleNote)
        keyRow = findViewById(R.id.keyRow)
        apiKeyInput = findViewById(R.id.apiKeyInput)
        toggleKeyButton = findViewById(R.id.toggleKey)
        keyHint = findViewById(R.id.keyHint)
        keyState = findViewById(R.id.keyState)
        versionText = findViewById(R.id.versionText)
        updateState = findViewById(R.id.updateState)
        updateButton = findViewById(R.id.updateButton)
        modelDownloadButton = findViewById(R.id.modelDownloadButton)
        modelImportButton = findViewById(R.id.modelImportButton)

        findViewById<Button>(R.id.startButton).setOnClickListener { beginStart() }
        overlayRow.setOnClickListener { openOverlaySettings() }
        engineSummary.setOnClickListener { setAdvancedOpen(!advancedOpen) }
        advancedToggle.setOnClickListener { setAdvancedOpen(!advancedOpen) }
        hubRow.setOnClickListener { onSharedModelRowClick() }
        modelDownloadButton.setOnClickListener { confirmSharedModelDownload() }
        modelImportButton.setOnClickListener { pickSharedModelFile() }
        updateButton.setOnClickListener {
            val ready = UpdateStatus.apkPath?.let { File(it) }
            if (UpdateStatus.phase == UpdateStatus.Phase.READY && ready != null && ready.isFile) {
                installReadyApk(ready)
                return@setOnClickListener
            }
            val release = pendingUpdate
            if (release != null) installUpdate(release) else checkForUpdate()
        }
        versionText.text =
            "현재 버전 v${BuildConfig.VERSION_NAME} (versionCode ${BuildConfig.VERSION_CODE})"

        UpdateStatus.addListener(updateStatusListener)
        UpdateStatus.restore(this)

        // 첫 화면이 그려진 다음 조용히 확인합니다(인터넷이 느려도 화면은 바로 뜨게).
        updateState.post { autoCheckForUpdate() }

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
        currentBackend = Prefs.offlineBackend(this)
        currentStyle = Prefs.subtitleStyle(this)
        engineGroup.check(radioIdFor(currentMode))
        offlineGroup.check(backendRadioId(currentBackend))
        subtitleStyleGroup.check(styleRadioId(currentStyle))
        // Only the optional key field stays folded.
        setAdvancedOpen(false, fromUser = false)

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

        offlineGroup.setOnCheckedChangeListener { _, checkedId ->
            val backend = when (checkedId) {
                R.id.radioSenseVoice -> Prefs.OfflineBackend.SENSE_VOICE
                else -> Prefs.OfflineBackend.SPEECH
            }
            if (backend == currentBackend) return@setOnCheckedChangeListener
            currentBackend = backend
            Prefs.setOfflineBackend(this, backend)
            refreshEngineUi()
            if (backend == Prefs.OfflineBackend.SPEECH) adoptSharedModelIfAvailable()
            if (SubtitleService.isRunning && currentMode == Prefs.Mode.OFFLINE) {
                toast("바뀐 인식 방식은 자막을 다시 시작하면 적용됩니다")
            }
        }

        // v1.3.5: 자막 표시 방식 — 완성 문장만 보기(기본) / 실시간 스트리밍.
        // 자막 엔진이 문장마다 이 설정을 읽으므로, 켜 둔 상태에서도 다음 문장부터 바로 바뀝니다.
        subtitleStyleGroup.setOnCheckedChangeListener { _, checkedId ->
            val style = when (checkedId) {
                R.id.radioStream -> Prefs.SubtitleStyle.STREAM
                else -> Prefs.SubtitleStyle.COMPLETE
            }
            if (style == currentStyle) return@setOnCheckedChangeListener
            currentStyle = style
            Prefs.setSubtitleStyle(this, style)
            refreshStyleUi()
            if (SubtitleService.isRunning) {
                toast("바뀐 자막 표시 방식이 곧바로 적용됩니다")
            }
        }

        applyKeyVisibility()
        refreshEngineUi()
        refreshStyleUi()
    }

    private fun setAdvancedOpen(open: Boolean, fromUser: Boolean = true) {
        advancedOpen = open
        advancedSection.visibility = if (open) View.VISIBLE else View.GONE
        advancedToggle.text = if (open) {
            "고급 설정 (선택: 내 AI 키) ▾"
        } else {
            "고급 설정 (선택: 내 AI 키) ▸"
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

    private fun backendRadioId(backend: Prefs.OfflineBackend): Int = when (backend) {
        Prefs.OfflineBackend.SPEECH -> R.id.radioSpeech
        Prefs.OfflineBackend.SENSE_VOICE -> R.id.radioSenseVoice
    }

    private fun styleRadioId(style: Prefs.SubtitleStyle): Int = when (style) {
        Prefs.SubtitleStyle.COMPLETE -> R.id.radioComplete
        Prefs.SubtitleStyle.STREAM -> R.id.radioStream
    }

    private fun refreshStyleUi() {
        subtitleStyleNote.text = when (currentStyle) {
            Prefs.SubtitleStyle.COMPLETE ->
                "말이 끝난 문장만 번역해서 한 줄씩 또박또박 띄웁니다. 화면의 글자가 중간에 바뀌지 않습니다(문장이 끝난 뒤라 조금 늦게 나옵니다)."
            Prefs.SubtitleStyle.STREAM ->
                "말하는 동안에도 번역된 자막이 조금씩 먼저 뜹니다. 문장이 아직 완성되기 전이라 글자가 바뀔 수 있습니다."
        }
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

        // The recognition backend only means something for the on-device engine.
        val offline = currentMode == Prefs.Mode.OFFLINE
        offlineGroup.visibility = if (offline) View.VISIBLE else View.GONE
        offlineNote.visibility = if (offline) View.VISIBLE else View.GONE

        engineSummary.text = when (currentMode) {
            Prefs.Mode.OFFLINE ->
                "지금 엔진: 온디바이스 · 무료 (API 키 없음)"
            Prefs.Mode.GEMINI ->
                "지금 엔진: Google Gemini Live · 고품질 (키를 비우면 내장 키)"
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

        offlineNote.text = when (currentBackend) {
            Prefs.OfflineBackend.SPEECH ->
                "안드로이드 음성인식은 폰에 이미 있는 무료 인식 기능을 써서 바로 시작합니다. 이 폰이 재생 소리를 받지 못하면 내장 SenseVoice로 자동 전환됩니다."
            Prefs.OfflineBackend.SENSE_VOICE ->
                "내장 SenseVoice는 첫 시작 때 일본어 모델(약 239MB)을 한 번 내려받고, 그 뒤에는 인터넷 없이 동작합니다."
        }

        modelInfo.text = when (currentMode) {
            Prefs.Mode.GEMINI ->
                "Gemini 실시간 모드: WebSocket을 먼저 연결하고, 번역 모델은 뒤에서 준비합니다. 소리는 폰에서 말소리 구간만 골라 보내고, 받아쓴 문장을 폰 안의 ML Kit 모델로 한국어 자막으로 만듭니다."
            Prefs.Mode.OPENAI ->
                "AI 모드: 일본어 인식 모델을 받지 않습니다. 소리를 2~4초 단위로 잘라 AI에 보내 번역하므로 인터넷과 API 키가 필요합니다."
            Prefs.Mode.OFFLINE ->
                if (currentBackend == Prefs.OfflineBackend.SENSE_VOICE) {
                    if (ModelStore.isReady(this)) {
                        "고성능 일본어 모델(SenseVoice) 준비됨 — 이제 인터넷 없이 폰 안에서 인식·번역합니다."
                    } else {
                        "첫 시작 때 고성능 일본어 인식 모델(${ModelStore.downloadSummary()})을 한 번만 내려받습니다."
                    }
                } else {
                    "Android 음성인식 + ML Kit 번역 — 키도, 모델 다운로드도 없이 시작합니다. 일본어 음성 인식 모델이 없는 폰이면 내장 엔진으로 자동 전환합니다."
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

    // ------------------------------------------------------------- shared Gemma model

    /**
     * v1.3.2: the four 지니 apps share one on-device Gemma model through signature-protected
     * `*.modelshare` providers. This row says where the model is: here, in another 지니 app,
     * or nowhere yet.
     */
    private fun refreshSharedModel() {
        val local = modelStore.status()
        if (local.ready) {
            hubRow.text = local.summary() + "\n(다른 지니 앱이 이 모델을 함께 쓸 수 있습니다)"
            hubRow.setTextColor(ContextCompat.getColor(this, R.color.ok))
            return
        }
        hubRow.text = "다른 지니 앱에서 공유 모델을 찾는 중…"
        hubRow.setTextColor(ContextCompat.getColor(this, R.color.muted))
        uiScope.launch {
            val shared = ModelShare.findShared(applicationContext)
            runOnUiThread {
                if (shared != null) {
                    hubRow.text = "다른 지니 앱(${shared.peer.label})에 Gemma 4 모델이 있습니다 · " +
                        shared.status.sizeLabel + "\n(눌러서 이 앱으로 복사합니다)"
                    hubRow.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink))
                } else {
                    hubRow.text = "공유 모델 없음 — 다른 지니 앱에도 아직 없습니다. " +
                        "아래에서 한 번만 내려받으면 네 앱이 함께 씁니다."
                    hubRow.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                }
            }
        }
    }

    private fun onSharedModelRowClick() {
        if (modelStore.isReady()) {
            toast("모델이 준비되어 있습니다 — 같은 서명 키의 지니 앱과 공유 중")
            refreshSharedModel()
            return
        }
        if (sharedModelBusy) return
        hubRow.text = "다른 지니 앱에서 공유 모델을 찾는 중…"
        uiScope.launch {
            val shared = ModelShare.findShared(applicationContext)
            runOnUiThread {
                if (shared == null) {
                    toast("다른 지니 앱에도 모델이 없습니다 — '모델 내려받기'를 한 번만 눌러 주세요")
                    refreshSharedModel()
                } else {
                    copySharedModel(shared)
                }
            }
        }
    }

    /** Selecting the on-device engine quietly takes a copy from another 지니 app if it has one. */
    private fun adoptSharedModelIfAvailable() {
        if (modelStore.isReady() || sharedModelBusy) return
        uiScope.launch {
            val shared = ModelShare.findShared(applicationContext) ?: return@launch
            runOnUiThread { copySharedModel(shared) }
        }
    }

    private fun copySharedModel(shared: ModelShare.Shared) {
        if (sharedModelBusy) return
        sharedModelBusy = true
        setModelButtonsEnabled(false)
        hubRow.text = "${shared.peer.label}에서 모델 복사 중… 0%"
        uiScope.launch {
            val copied = ModelShare.copyFrom(applicationContext, shared, modelStore) { done, total ->
                val percent = if (total > 0) ((done * 100) / total).toInt() else 0
                runOnUiThread { hubRow.text = "${shared.peer.label}에서 모델 복사 중… $percent%" }
            }
            runOnUiThread {
                sharedModelBusy = false
                setModelButtonsEnabled(true)
                toast(if (copied != null) "모델을 공유받았습니다" else "모델 복사에 실패했습니다")
                refreshSharedModel()
            }
        }
    }

    private fun confirmSharedModelDownload() {
        if (sharedModelBusy) return
        if (modelStore.isReady()) {
            toast("이미 모델이 준비되어 있습니다")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Gemma 4 모델 내려받기")
            .setMessage(
                "${JiniModel.downloadSummary()} 모델을 한 번만 내려받고, 같은 서명 키의 지니 앱" +
                    "(지니브라우저·지니장기·지니포토)도 이 모델을 함께 씁니다. Wi-Fi 연결을 권장합니다."
            )
            .setPositiveButton("내려받기") { _, _ -> downloadSharedModel() }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun downloadSharedModel() {
        if (sharedModelBusy) return
        sharedModelBusy = true
        setModelButtonsEnabled(false)
        hubRow.text = "모델 내려받는 중… 0%"
        uiScope.launch {
            try {
                modelStore.download(JiniModel.DEFAULT_URL) { done, total ->
                    val percent = if (total > 0) ((done * 100) / total).toInt() else 0
                    val text = "모델 내려받는 중… $percent% (${done / 1048576}MB)"
                    runOnUiThread { hubRow.text = text }
                }
                runOnUiThread {
                    toast("모델 준비 완료 — 다른 지니 앱과 공유됩니다")
                    refreshSharedModel()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    hubRow.text = "⚠ 모델 내려받기 실패: ${e.message}"
                    toast("모델 내려받기에 실패했습니다")
                }
            } finally {
                sharedModelBusy = false
                runOnUiThread { setModelButtonsEnabled(true) }
            }
        }
    }

    private fun pickSharedModelFile() {
        if (sharedModelBusy) return
        try {
            modelPicker.launch(arrayOf("*/*"))
        } catch (e: Exception) {
            toast("파일 선택기를 열지 못했습니다")
        }
    }

    private fun importSharedModel(uri: Uri) {
        if (sharedModelBusy) return
        sharedModelBusy = true
        setModelButtonsEnabled(false)
        hubRow.text = "파일에서 모델 가져오는 중… 0%"
        uiScope.launch {
            try {
                modelStore.importFromUri(uri) { done, total ->
                    val percent = if (total > 0) ((done * 100) / total).toInt() else 0
                    runOnUiThread { hubRow.text = "파일에서 모델 가져오는 중… $percent%" }
                }
                runOnUiThread {
                    toast("모델을 가져왔습니다 — 다른 지니 앱과 공유됩니다")
                    refreshSharedModel()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    hubRow.text = "⚠ 모델 가져오기 실패: ${e.message}"
                    toast("모델 파일을 가져오지 못했습니다")
                }
            } finally {
                sharedModelBusy = false
                runOnUiThread { setModelButtonsEnabled(true) }
            }
        }
    }

    private fun setModelButtonsEnabled(enabled: Boolean) {
        modelDownloadButton.isEnabled = enabled
        modelImportButton.isEnabled = enabled
    }

    // ------------------------------------------------------------- update

    private fun checkForUpdate() {
        if (updateBusy) return
        updateBusy = true
        updateButton.isEnabled = false
        updateButton.text = "확인 중…"
        updateState.text = "GitHub 릴리스에서 최신 버전을 확인하는 중…"
        uiScope.launch {
            val result = UpdateChecker.check(BuildConfig.VERSION_NAME)
            runOnUiThread {
                updateBusy = false
                updateButton.isEnabled = true
                when (result) {
                    is UpdateChecker.Result.UpToDate -> {
                        pendingUpdate = null
                        updateButton.text = "다시 확인"
                        updateState.text = "최신 버전을 쓰고 있습니다 (v${result.current})."
                    }

                    is UpdateChecker.Result.Failed -> {
                        pendingUpdate = null
                        updateButton.text = "다시 확인"
                        updateState.text = "⚠ ${result.message}"
                    }

                    is UpdateChecker.Result.Available -> {
                        pendingUpdate = result.release
                        updateButton.text = "v${result.release.version} 업데이트 설치"
                        val size = result.release.sizeText()
                        updateState.text = "새 버전 v${result.release.version}" +
                            (if (size.isNotBlank()) " ($size)" else "") +
                            " 이 있습니다. 버튼을 누르면 내려받아 설치합니다."
                    }
                }
            }
        }
    }

    private fun installUpdate(release: UpdateChecker.Release) {
        // 이미 받아 둔 APK 가 있으면 내려받지 않고 바로 설치 화면을 엽니다.
        val cached = UpdateDownloader.cachedApk(this, release)
        if (cached != null) {
            launchInstaller(cached)
            return
        }
        if (!UpdateChecker.canInstall(this)) {
            waitingForInstallPermission = true
            updateState.text =
                "'출처를 알 수 없는 앱' 설치를 허용해야 합니다. 열리는 설정에서 이 앱을 허용한 뒤 돌아오세요."
            try {
                startActivity(UpdateChecker.installPermissionIntent(this))
            } catch (e: ActivityNotFoundException) {
                toast("설정 화면을 열지 못했습니다 — 설정 > 앱 > 특수 접근 권한에서 허용해 주세요")
            }
            return
        }
        if (updateBusy || UpdateStatus.phase == UpdateStatus.Phase.DOWNLOADING) return
        // 안드로이드 13+ 는 알림 권한이 있어야 진행률·완료 알림이 보입니다.
        requestNotificationPermissionIfNeeded()
        userStartedDownload = true
        updateBusy = true
        updateButton.isEnabled = false
        updateButton.text = "내려받는 중…"
        updateState.text =
            "v${release.version} 내려받는 중… 0% — 다른 앱으로 가거나 화면을 꺼도 계속됩니다."
        autoInstallPath = null
        try {
            UpdateService.start(this, release)
        } catch (e: Exception) {
            updateBusy = false
            updateButton.isEnabled = true
            updateButton.text = "다시 시도"
            updateState.text = "⚠ 백그라운드 내려받기를 시작하지 못했습니다: ${e.message}"
        }
    }

    /**
     * 서비스가 상태를 바꿨을 때. 내려받는 중이면 진행률을, 끝났으면 곧바로 설치 화면을 엽니다
     * (앱이 화면 앞에 있을 때만 — 백그라운드에서는 '준비 완료' 알림이 그 역할을 합니다).
     */
    private fun onUpdateStatusChanged(autoInstall: Boolean) {
        when (UpdateStatus.phase) {
            UpdateStatus.Phase.DOWNLOADING -> {
                updateBusy = true
                updateButton.isEnabled = false
                updateButton.text = "내려받는 중…"
                updateState.text = "v${UpdateStatus.version} 내려받는 중… ${UpdateStatus.percent}%" +
                    "\n다른 앱으로 가거나 화면을 꺼도 계속됩니다."
            }

            UpdateStatus.Phase.READY -> {
                updateBusy = false
                updateButton.isEnabled = true
                updateButton.text = "설치 화면 열기"
                val path = UpdateStatus.apkPath
                val file = path?.let { File(it) }
                if (file == null || !file.isFile) {
                    updateState.text = "⚠ 내려받은 파일을 찾지 못했습니다 — 다시 시도해 주세요."
                    updateButton.text = "다시 시도"
                    return
                }
                updateState.text = if (autoInstall) {
                    "내려받기 완료 — 설치 화면을 엽니다. '설치'를 눌러 마무리해 주세요."
                } else {
                    "내려받기 완료 — '설치 화면 열기'를 누르면 바로 설치합니다."
                }
                // 사용자가 직접 시작한 내려받기가 아니면(미리 받기·이전에 받아 둔 것) 먼저 물어봅니다.
                if (!userStartedDownload) {
                    offerReadyUpdate(file)
                    return
                }
                if (!autoInstall) return
                if (path == autoInstallPath) return
                if (UpdateChecker.canInstall(this)) {
                    autoInstallPath = path
                    launchInstaller(file)
                }
            }

            UpdateStatus.Phase.FAILED -> {
                updateBusy = false
                updateButton.isEnabled = true
                updateButton.text = "다시 시도"
                val why = UpdateStatus.message.ifBlank { "내려받기에 실패했습니다" }
                updateState.text = "⚠ $why — 잠시 뒤 다시 시도해 주세요."
            }

            UpdateStatus.Phase.IDLE -> Unit
        }
    }

    /**
     * v1.3.4: 앱을 켜자마자 최신 릴리스만 조용히 확인하고, 새 버전이 있으면 사용자 조작 없이
     * 백그라운드로 미리 받아 둡니다. 다 받으면 [offerReadyUpdate] 가 "지금 업데이트할까요?" 를 띄웁니다.
     */
    private fun autoCheckForUpdate() {
        if (autoCheckedUpdate) return
        autoCheckedUpdate = true
        when (UpdateStatus.phase) {
            UpdateStatus.Phase.DOWNLOADING -> {
                onUpdateStatusChanged(autoInstall = false)
                return
            }

            UpdateStatus.Phase.READY -> {
                val file = UpdateStatus.apkPath?.let { File(it) }
                if (file != null && file.isFile) offerReadyUpdate(file)
                return
            }

            else -> Unit
        }
        uiScope.launch {
            val result = UpdateChecker.check(BuildConfig.VERSION_NAME)
            runOnUiThread {
                if (result !is UpdateChecker.Result.Available) return@runOnUiThread
                val release = result.release
                if (!UpdateChecker.isNewer(release.version, BuildConfig.VERSION_NAME)) return@runOnUiThread
                // '나중에'를 눌러 둔 버전은 조용히 다시 받지 않습니다.
                if (release.version == Prefs.skippedUpdateVersion(this@MainActivity)) return@runOnUiThread
                if (UpdateStatus.phase == UpdateStatus.Phase.DOWNLOADING ||
                    UpdateStatus.phase == UpdateStatus.Phase.READY
                ) return@runOnUiThread
                pendingUpdate = release
                updateButton.text = "v${release.version} 준비 중…"
                updateState.text =
                    "새 버전 v${release.version}을 미리 내려받고 있습니다. 화면을 꺼도 계속됩니다."
                try {
                    UpdateService.start(this@MainActivity, release)
                } catch (e: Exception) {
                    updateState.text = "새 버전이 있지만 미리 내려받지 못했습니다: ${e.message}"
                }
            }
        }
    }

    /** 다 받은 APK 로 "지금 업데이트할까요?" 창을 띄웁니다. 같은 버전으로는 한 번만 묻습니다. */
    private fun offerReadyUpdate(file: File) {
        val version = UpdateStatus.version.ifBlank { UpdateDownloader.safeName(file.name, "") }
        if (version.isBlank() || isFinishing || isDestroyed) return
        // 이미 설치된 버전이면 묻지 않습니다(설치 뒤 예전 파일이 남아 있는 경우).
        if (!UpdateChecker.isNewer(version, BuildConfig.VERSION_NAME)) return
        if (readyDialogVersion == version) return
        if (Prefs.skippedUpdateVersion(this) == version) return
        readyDialogVersion = version
        AlertDialog.Builder(this)
            .setTitle("새 버전 v$version 준비 완료")
            .setMessage("새 버전(v$version)이 준비됐어요. 지금 바로 업데이트할까요?")
            .setPositiveButton("업데이트") { _, _ -> installReadyApk(file) }
            .setNegativeButton("나중에") { _, _ ->
                Prefs.setSkippedUpdateVersion(this, version)
                updateState.text = "v$version 업데이트는 다음에 할 수 있습니다."
                updateButton.text = "설치 화면 열기"
            }
            .show()
    }

    /** 이미 받아 둔 APK 의 설치 화면을 열거나, 설치 권한이 없으면 설정으로 안내합니다. */
    private fun installReadyApk(file: File) {
        if (!UpdateChecker.canInstall(this)) {
            waitingForInstallPermission = true
            pendingReadyApkPath = file.absolutePath
            updateState.text =
                "'출처를 알 수 없는 앱' 설치를 허용해야 합니다. 열리는 설정에서 이 앱을 허용한 뒤 돌아오세요."
            try {
                startActivity(UpdateChecker.installPermissionIntent(this))
            } catch (e: ActivityNotFoundException) {
                toast("설정 화면을 열지 못했습니다 — 설정 > 앱 > 특수 접근 권한에서 허용해 주세요")
            }
            return
        }
        autoInstallPath = file.absolutePath
        launchInstaller(file)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        try {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        } catch (e: Exception) {
            // 권한 창을 못 띄워도 내려받기는 계속되고, 완료되면 앱 화면에서 설치 화면을 엽니다.
        }
    }

    private fun launchInstaller(apk: File) {
        updateState.text = "설치 화면을 여는 중…"
        try {
            startActivity(UpdateChecker.installIntent(this, apk))
            updateState.text = "설치 화면이 열렸습니다. '설치'를 눌러 마무리해 주세요."
        } catch (e: Exception) {
            updateState.text = "⚠ 설치 화면을 열지 못했습니다: ${e.message}"
        }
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
        UpdateStatus.removeListener(updateStatusListener)
        UpdateStatus.activityVisible = false
        uiScope.cancel()
        super.onDestroy()
    }

    override fun onPause() {
        UpdateStatus.activityVisible = false
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        UpdateStatus.activityVisible = true
        UpdateStatus.restore(this)
        onUpdateStatusChanged(autoInstall = false)
        refreshPermissionRows()
        refreshEngineUi()
        refreshSharedModel()
        if (waitingForInstallPermission) {
            waitingForInstallPermission = false
            val readyPath = pendingReadyApkPath
            pendingReadyApkPath = null
            if (readyPath != null) {
                val file = File(readyPath)
                if (file.isFile && UpdateChecker.canInstall(this)) installReadyApk(file)
            } else {
                val release = pendingUpdate
                if (release != null && UpdateChecker.canInstall(this)) installUpdate(release)
            }
        }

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
        private const val REQ_NOTIFICATIONS = 9024
    }
}
