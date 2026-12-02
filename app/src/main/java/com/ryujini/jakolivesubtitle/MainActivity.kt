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
import android.widget.Switch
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
    private lateinit var statusText: TextView
    private lateinit var modelInfo: TextView
    private lateinit var engineSummary: TextView
    private lateinit var advancedToggle: TextView
    private lateinit var advancedSection: View
    private lateinit var engineGroup: RadioGroup
    private lateinit var subtitleStyleGroup: RadioGroup
    private lateinit var subtitleStyleNote: TextView
    private lateinit var internetSwitch: Switch
    private lateinit var internetNote: TextView
    private lateinit var keyRow: View
    private lateinit var apiKeyInput: EditText
    private lateinit var toggleKeyButton: Button
    private lateinit var keyHint: TextView
    private lateinit var keyState: TextView
    private lateinit var versionText: TextView
    private lateinit var updateState: TextView
    private lateinit var updateButton: Button

    private var currentMode: Prefs.Mode = Prefs.Mode.OFFLINE
    private var currentStyle: Prefs.SubtitleStyle = Prefs.SubtitleStyle.COMPLETE
    private var internetAllowed = true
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
        statusText = findViewById(R.id.statusText)
        modelInfo = findViewById(R.id.modelInfo)
        engineSummary = findViewById(R.id.engineSummary)
        advancedToggle = findViewById(R.id.advancedToggle)
        advancedSection = findViewById(R.id.advancedSection)
        engineGroup = findViewById(R.id.engineGroup)
        subtitleStyleGroup = findViewById(R.id.subtitleStyleGroup)
        subtitleStyleNote = findViewById(R.id.subtitleStyleNote)
        internetSwitch = findViewById(R.id.internetSwitch)
        internetNote = findViewById(R.id.internetNote)
        keyRow = findViewById(R.id.keyRow)
        apiKeyInput = findViewById(R.id.apiKeyInput)
        toggleKeyButton = findViewById(R.id.toggleKey)
        keyHint = findViewById(R.id.keyHint)
        keyState = findViewById(R.id.keyState)
        versionText = findViewById(R.id.versionText)
        updateState = findViewById(R.id.updateState)
        updateButton = findViewById(R.id.updateButton)

        findViewById<Button>(R.id.startButton).setOnClickListener { beginStart() }
        overlayRow.setOnClickListener { openOverlaySettings() }
        engineSummary.setOnClickListener { setAdvancedOpen(!advancedOpen) }
        advancedToggle.setOnClickListener { setAdvancedOpen(!advancedOpen) }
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
        setUpInternetSettings()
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
        currentStyle = Prefs.subtitleStyle(this)
        engineGroup.check(radioIdFor(currentMode))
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
        Prefs.Mode.OFFLINE -> R.id.radioOffline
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

    // ------------------------------------------------------------- internet switch

    /**
     * v1.5.0: '외부 인터넷 연결 허용' — 기본 ON.
     *
     * 앱이 바깥으로 연결을 여는 곳(제미나이 라이브, GitHub 업데이트 확인·APK 내려받기,
     * SenseVoice 모델, ML Kit 번역 모델)은 모두 이 값을 먼저 확인합니다. 끄면 진행 중인
     * 업데이트 내려받기를 바로 멈추고, 켜면 다시 자동 확인을 시작합니다.
     */
    private fun setUpInternetSettings() {
        internetAllowed = Prefs.internetAllowed(this)
        internetSwitch.isChecked = internetAllowed
        internetSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked == Prefs.internetAllowed(this)) return@setOnCheckedChangeListener
            Prefs.setInternetAllowed(this, checked)
            internetAllowed = checked
            if (!checked) {
                if (UpdateStatus.phase == UpdateStatus.Phase.DOWNLOADING) {
                    UpdateService.cancel(this)
                    updateState.text =
                        "외부 인터넷 연결을 껐습니다 — 진행 중이던 업데이트 내려받기를 멈췄습니다."
                }
                statusText.text = if (currentMode == Prefs.Mode.GEMINI) {
                    "외부 인터넷 연결이 꺼졌습니다 — 제미나이 라이브 API는 인터넷이 필요합니다. " +
                        "엔진을 '1. 기본(내장 SenseVoice)'으로 바꾸면 폰 안에서 계속 들을 수 있습니다."
                } else {
                    "외부 인터넷 연결을 껐습니다 — 앱이 바깥으로 연결하지 않고, 폰 안에 이미 있는 " +
                        "SenseVoice 모델과 번역 모델로만 자막을 만듭니다."
                }
                if (SubtitleService.isRunning && currentMode == Prefs.Mode.GEMINI) {
                    toast("제미나이 연결을 멈춥니다 — 엔진을 바꿔 다시 시작해 주세요")
                } else {
                    toast("외부 인터넷 연결을 껐습니다")
                }
            } else {
                statusText.text =
                    "외부 인터넷 연결을 켰습니다 — 제미나이 라이브 API, 자동 업데이트, 모델 내려받기를 쓸 수 있습니다."
                toast("외부 인터넷 연결을 켰습니다")
                // 꺼져 있던 동안 건너뛴 자동 확인을 지금 한 번 합니다.
                autoCheckedUpdate = false
                updateState.post { autoCheckForUpdate() }
            }
            refreshInternetUi()
            refreshEngineUi()
        }
        refreshInternetUi()
    }

    private fun refreshInternetUi() {
        internetAllowed = Prefs.internetAllowed(this)
        if (internetSwitch.isChecked != internetAllowed) internetSwitch.isChecked = internetAllowed
        internetNote.text = if (internetAllowed) {
            "켜짐 — 제미나이 라이브 API, 자동 업데이트 확인·내려받기, 일본어 모델과 번역 모델 내려받기를 쓸 수 있습니다."
        } else {
            "꺼짐 — 앱이 바깥으로 연결하지 않습니다. 제미나이·업데이트·모델 내려받기를 멈추고, " +
                "폰에 이미 있는 기본(내장 SenseVoice) 모델과 받아 둔 번역 모델로 자막을 만듭니다."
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

        engineSummary.text = when (currentMode) {
            Prefs.Mode.OFFLINE ->
                "지금 엔진: 1. 기본(내장 SenseVoice) · 무료 (API 키 없음)"
            Prefs.Mode.GEMINI ->
                "지금 엔진: 2. 제미나이 라이브 API · 고품질 (키를 비우면 내장 키)"
        }

        keyHint.text = when (currentMode) {
            Prefs.Mode.GEMINI -> if (Prefs.hasBuiltInKey(Prefs.Mode.GEMINI)) {
                "비워 두면 앱에 내장된 Gemini 키로 바로 동작합니다. 내 키를 쓰고 싶으면 Google AI Studio(aistudio.google.com)에서 받아 여기에 붙여 넣으세요 — 여기를 누르면 열립니다. 입력한 키는 이 폰에만 저장됩니다."
            } else {
                "Gemini 키는 Google AI Studio(aistudio.google.com)에서 무료로 받을 수 있습니다. 여기를 누르면 열립니다. 키는 이 폰에만 저장됩니다."
            }
            Prefs.Mode.OFFLINE -> ""
        }

        modelInfo.text = when (currentMode) {
            Prefs.Mode.GEMINI ->
                "제미나이 라이브: WebSocket을 먼저 연결하고, 번역 모델은 뒤에서 준비합니다. 소리는 폰에서 말소리 구간만 골라 보내고, 받아쓴 문장을 폰 안의 ML Kit 모델로 한국어 자막으로 만듭니다."
            Prefs.Mode.OFFLINE ->
                if (ModelStore.isReady(this)) {
                    "내장 SenseVoice: 일본어 모델이 준비되어 있어 인터넷 없이 폰 안에서 인식·번역합니다."
                } else if (internetAllowed) {
                    "내장 SenseVoice: 첫 시작 때 일본어 모델(${ModelStore.downloadSummary()})을 한 번만 내려받고, 그 뒤에는 인터넷 없이 동작합니다."
                } else {
                    "내장 SenseVoice: 일본어 모델(${ModelStore.downloadSummary()})이 아직 폰에 없습니다. '외부 인터넷 연결 허용'을 켜고 자막을 시작하면 한 번만 내려받습니다."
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

    // ------------------------------------------------------------- update

    private fun checkForUpdate() {
        if (updateBusy) return
        if (!internetAllowed) {
            pendingUpdate = null
            updateButton.text = "업데이트 확인"
            updateState.text =
                "외부 인터넷 연결이 꺼져 있어 업데이트를 확인하지 않았습니다. 위의 '외부 인터넷 연결 허용'을 켜면 확인합니다."
            return
        }
        updateBusy = true
        updateButton.isEnabled = false
        updateButton.text = "확인 중…"
        updateState.text = "GitHub 릴리스에서 최신 버전을 확인하는 중…"
        uiScope.launch {
            val result = UpdateChecker.check(BuildConfig.VERSION_NAME, internetAllowed)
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

                    is UpdateChecker.Result.Blocked -> {
                        pendingUpdate = null
                        updateButton.text = "업데이트 확인"
                        updateState.text = result.message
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
        // 이미 받아 둔 APK 가 있으면 인터넷 없이도 바로 설치 화면을 엽니다.
        val cached = UpdateDownloader.cachedApk(this, release)
        if (cached != null) {
            launchInstaller(cached)
            return
        }
        if (!internetAllowed) {
            updateState.text =
                "외부 인터넷 연결이 꺼져 있어 새 버전을 내려받지 않았습니다. 위의 '외부 인터넷 연결 허용'을 켠 뒤 다시 눌러 주세요."
            updateButton.text = "다시 시도"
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
        // v1.5.0: 인터넷을 꺼 두었으면 조용한 확인도 하지 않습니다.
        if (!internetAllowed) {
            if (UpdateStatus.phase == UpdateStatus.Phase.IDLE && pendingUpdate == null) {
                updateButton.text = "업데이트 확인"
                updateState.text =
                    "외부 인터넷 연결이 꺼져 있어 자동 업데이트 확인을 하지 않습니다. 위의 '외부 인터넷 연결 허용'을 켜면 시작합니다."
            }
            return
        }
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
            val result = UpdateChecker.check(BuildConfig.VERSION_NAME, internetAllowed)
            runOnUiThread {
                if (result is UpdateChecker.Result.Blocked) {
                    updateButton.text = "업데이트 확인"
                    updateState.text = result.message
                    return@runOnUiThread
                }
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
        refreshInternetUi()
        refreshEngineUi()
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
        if (currentMode == Prefs.Mode.GEMINI && !internetAllowed) {
            statusText.text =
                "제미나이 라이브 API는 외부 인터넷 연결이 필요합니다. 위의 '외부 인터넷 연결 허용'을 켜거나, " +
                    "인터넷 없이 쓰려면 엔진을 '1. 기본(내장 SenseVoice)'으로 바꿔 주세요."
            toast("외부 인터넷 연결이 꺼져 있습니다")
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
