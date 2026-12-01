package com.ryujini.jakolivesubtitle

import android.content.Context

/**
 * Small SharedPreferences store: which engine to use, the API key for it and where the
 * floating subtitle panel was last left.
 *
 * The default engine is the key-free offline one — the user is never asked for an API key
 * unless they open the optional "advanced" settings themselves.
 *
 * v1.3.0: Gemini mode also works with the key baked into the build (CI secret). A key the
 * user pastes in always wins; when the saved key is blank the built-in one is used, so the
 * Gemini engine needs no setup on a phone that installed the official APK.
 */
object Prefs {

    enum class Mode(val id: String, val label: String) {
        OFFLINE("offline", "온디바이스"),
        GEMINI("gemini", "Google Gemini Live"),
        OPENAI("openai", "OpenAI");

        val isAi: Boolean get() = this != OFFLINE

        companion object {
            fun from(id: String?): Mode = entries.firstOrNull { it.id == id } ?: OFFLINE
        }
    }

    /**
     * v1.3.2: how the free on-device mode recognizes Japanese.
     *
     *  - [SPEECH] — Android's own `SpeechRecognizer` (the service the keyboard uses), fed with
     *    the captured playback audio. Nothing to download, starts in a moment.
     *  - [SENSE_VOICE] — the bundled SenseVoice recognizer: a 239 MB one-time download, but it
     *    works fully offline and does not depend on the phone's speech service.
     */
    enum class OfflineBackend(val id: String, val label: String) {
        SPEECH("speech", "안드로이드 음성인식"),
        SENSE_VOICE("sensevoice", "내장 SenseVoice");

        companion object {
            fun from(id: String?): OfflineBackend =
                entries.firstOrNull { it.id == id } ?: SPEECH
        }
    }

    /**
     * v1.3.5: 자막을 화면에 어떻게 띄울지.
     *
     *  - [COMPLETE] (기본) — 말하는 중인 조각은 화면에 올리지 않고 모아 두었다가, 문장이
     *    끝나면 번역된 완성 문장만 한 줄씩 또박또박 띄웁니다. 글자가 중간에 바뀌지 않습니다.
     *  - [STREAM] — 예전처럼 들어오는 즉시 조금씩 보여 줍니다(문장이 완성되기 전이라 글자가
     *    바뀔 수 있습니다).
     */
    enum class SubtitleStyle(val id: String, val label: String) {
        COMPLETE("complete", "완성 문장만 보기"),
        STREAM("stream", "실시간 스트리밍");

        companion object {
            /** 저장된 값이 없으면 완성 문장 모드(기본 ON)입니다. */
            fun from(id: String?): SubtitleStyle =
                entries.firstOrNull { it.id == id } ?: COMPLETE
        }
    }

    private const val FILE = "jako_settings"

    private fun sp(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun mode(context: Context): Mode =
        Mode.from(sp(context).getString("mode", Mode.OFFLINE.id))

    fun setMode(context: Context, mode: Mode) {
        sp(context).edit().putString("mode", mode.id).apply()
    }

    fun offlineBackend(context: Context): OfflineBackend =
        OfflineBackend.from(sp(context).getString("offline_backend", null))

    fun setOfflineBackend(context: Context, backend: OfflineBackend) {
        sp(context).edit().putString("offline_backend", backend.id).apply()
    }

    fun subtitleStyle(context: Context): SubtitleStyle =
        SubtitleStyle.from(sp(context).getString("subtitle_style", null))

    fun setSubtitleStyle(context: Context, style: SubtitleStyle) {
        sp(context).edit().putString("subtitle_style", style.id).apply()
    }

    /** Exactly what the user typed/saved. Empty when they never entered a key. */
    fun savedApiKey(context: Context, mode: Mode): String {
        if (mode == Mode.OFFLINE) return ""
        return sp(context).getString(mode.id + "_key", "").orEmpty().trim()
    }

    /**
     * The key this app was built with (GitHub Actions secret -> BuildConfig). Only Gemini has
     * one; OpenAI keys are always the user's own.
     */
    fun builtInApiKey(mode: Mode): String = when (mode) {
        Mode.GEMINI -> BuildConfig.GEMINI_API_KEY.trim()
        else -> ""
    }

    /** Key actually used for requests: the user's own key first, then the built-in one. */
    fun apiKey(context: Context, mode: Mode): String {
        if (mode == Mode.OFFLINE) return ""
        val saved = savedApiKey(context, mode)
        return saved.ifBlank { builtInApiKey(mode) }
    }

    /** True when the engine can talk to its service without the user pasting anything. */
    fun hasBuiltInKey(mode: Mode): Boolean = builtInApiKey(mode).isNotBlank()

    fun hasKey(context: Context, mode: Mode): Boolean = apiKey(context, mode).isNotBlank()

    fun setApiKey(context: Context, mode: Mode, key: String) {
        if (mode == Mode.OFFLINE) return
        sp(context).edit().putString(mode.id + "_key", key.trim()).apply()
    }

    /**
     * v1.2.0 made the key-free engine the default. On the first launch after the update,
     * an AI engine that was left selected without a key would only block the user, so it
     * is switched back to the offline engine once. A build with a built-in Gemini key does
     * not need that rescue, so it is skipped there.
     */
    fun migrateToKeyFreeDefault(context: Context) {
        val store = sp(context)
        if (store.getBoolean("key_free_default_1_2", false)) return
        val mode = mode(context)
        if (mode.isAi && !hasKey(context, mode)) setMode(context, Mode.OFFLINE)
        store.edit().putBoolean("key_free_default_1_2", true).apply()
    }

    fun overlayPosition(context: Context): Pair<Int, Int>? {
        val x = sp(context).getInt("overlay_x", Int.MIN_VALUE)
        val y = sp(context).getInt("overlay_y", Int.MIN_VALUE)
        return if (x == Int.MIN_VALUE || y == Int.MIN_VALUE) null else x to y
    }

    fun saveOverlayPosition(context: Context, x: Int, y: Int) {
        sp(context).edit().putInt("overlay_x", x).putInt("overlay_y", y).apply()
    }

    /**
     * v1.3.4: 앱을 켜면 새 버전을 조용히 미리 받아 두고, 다진 뒤에 "지금 업데이트할까요?"
     * 창을 띄웁니다. 사용자가 '나중에'를 누른 버전은 그 버전에 대해서는 다시 묻지 않습니다.
     */
    fun skippedUpdateVersion(context: Context): String =
        sp(context).getString("skipped_update", "") ?: ""

    fun setSkippedUpdateVersion(context: Context, version: String) {
        sp(context).edit().putString("skipped_update", version).apply()
    }
}
