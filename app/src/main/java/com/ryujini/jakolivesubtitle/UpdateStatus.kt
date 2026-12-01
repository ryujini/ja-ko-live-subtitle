package com.ryujini.jakolivesubtitle

import android.content.Context
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * v1.3.4: 앱과 [UpdateService] 가 함께 보는 업데이트 내려받기 상태.
 *
 * 예전(v1.3.3 이하)에는 `MainActivity` 안의 코루틴이 APK 를 받았기 때문에 다른 앱으로 가거나
 * 화면이 꺼지면 내려받기가 멈췄습니다. 이제는 포그라운드 서비스가 받고, 화면 쪽은 이 객체를
 * 통해 진행률과 완료 상태를 읽습니다(같은 프로세스라 메모리 공유로 충분합니다).
 *
 * 프로세스가 죽었다 살아나도 "이미 받아 둔 APK" 를 놓치지 않도록 완료된 파일 경로만
 * SharedPreferences 에 남겨 둡니다.
 */
object UpdateStatus {

    enum class Phase { IDLE, DOWNLOADING, READY, FAILED }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    /** 0..100 */
    @Volatile
    var percent: Int = 0
        private set

    @Volatile
    var version: String = ""
        private set

    /** 완료된 APK (READY 일 때만). */
    @Volatile
    var apkPath: String? = null
        private set

    @Volatile
    var message: String = ""
        private set

    /** 화면이 앞에 떠 있는지. 서비스가 "설치 화면을 직접 열까 / 알림으로 알릴까"를 고를 때 씁니다. */
    @Volatile
    var activityVisible: Boolean = false

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private const val PREFS = "update_status"
    private const val KEY_PATH = "ready_apk"
    private const val KEY_VERSION = "ready_version"

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        for (listener in listeners) {
            try {
                listener()
            } catch (e: Exception) {
                // 화면이 이미 사라졌을 수 있습니다. 서비스는 계속 진행합니다.
            }
        }
    }

    fun downloading(context: Context, version: String, percent: Int) {
        this.version = version
        this.percent = percent.coerceIn(0, 100)
        this.phase = Phase.DOWNLOADING
        this.message = ""
        notifyListeners()
    }

    fun ready(context: Context, version: String, apk: File) {
        this.version = version
        this.percent = 100
        this.apkPath = apk.absolutePath
        this.phase = Phase.READY
        this.message = ""
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PATH, apk.absolutePath)
            .putString(KEY_VERSION, version)
            .apply()
        notifyListeners()
    }

    fun failed(message: String) {
        this.phase = Phase.FAILED
        this.percent = 0
        this.message = message
        notifyListeners()
    }

    fun clear(context: Context) {
        this.phase = Phase.IDLE
        this.percent = 0
        this.message = ""
        this.apkPath = null
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        notifyListeners()
    }

    /** 앱을 다시 켰을 때, 지난번에 받아 둔 APK 가 아직 있으면 READY 로 되살립니다. */
    fun restore(context: Context) {
        if (phase == Phase.DOWNLOADING || phase == Phase.READY) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = prefs.getString(KEY_PATH, null) ?: return
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) {
            prefs.edit().clear().apply()
            return
        }
        this.apkPath = path
        this.version = prefs.getString(KEY_VERSION, "") ?: ""
        this.percent = 100
        this.phase = Phase.READY
        // 이미 설치해서 지금 버전이 더 새롭다면 예전 파일 이야기는 치웁니다.
        if (!UpdateChecker.isNewer(this.version, BuildConfig.VERSION_NAME)) {
            this.phase = Phase.IDLE
            this.apkPath = null
            this.version = ""
            this.percent = 0
            prefs.edit().clear().apply()
            return
        }
        notifyListeners()
    }
}
