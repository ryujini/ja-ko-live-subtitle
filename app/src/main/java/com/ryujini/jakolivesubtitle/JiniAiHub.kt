package com.ryujini.jakolivesubtitle

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log

/**
 * Access to the `지니 AI 허브` app (`com.ryujini.jiniai`), which keeps one Gemma model on the
 * phone and lets the user's other apps read it instead of each carrying a copy.
 *
 * The hub exposes a signature-protected content provider (only apps signed with the same
 * `jini-apps-release` key may read it):
 *
 *  - `content://com.ryujini.jiniai.provider/status` — one row with
 *    `model_id`, `file_name`, `size_bytes`, `ready` (1/0) and `version`
 *  - `content://com.ryujini.jiniai.provider/model` — the model file itself (read-only)
 *
 * This app does not run Gemma inference yet; the status is shown to the user and the model
 * file can be opened to prove that the shared model is reachable, so an on-device engine can
 * be connected to it later without changing the contract.
 */
object JiniAiHub {

    private const val TAG = "JiniAiHub"

    const val AUTHORITY = "com.ryujini.jiniai.provider"
    const val PERMISSION = "com.ryujini.jiniai.permission.ACCESS_MODEL"

    val statusUri: Uri = Uri.parse("content://$AUTHORITY/status")
    val modelUri: Uri = Uri.parse("content://$AUTHORITY/model")

    /**
     * What the hub reported. [installed] is false when the provider could not be reached at all
     * (not installed, or this app is not signed with the shared key).
     */
    data class Status(
        val installed: Boolean,
        val ready: Boolean,
        val modelId: String = "",
        val fileName: String = "",
        val sizeBytes: Long = 0L,
        val version: String = "",
        val error: String = ""
    ) {

        /** Short line for the settings screen. */
        fun summary(): String = when {
            !installed && error.isNotEmpty() -> "지니 AI 허브 연결 불가 — $error"
            !installed -> "지니 AI 허브 미설치 — 설치하면 Gemma 모델을 나눠 씁니다"
            ready -> "지니 AI 허브 준비됨 — " + describeModel() + " · 공유 모델 연결 가능"
            else -> "지니 AI 허브 설치됨 — 모델 준비 전 (" + describeModel() + ")"
        }

        private fun describeModel(): String {
            val name = fileName.ifBlank { modelId.ifBlank { "모델" } }
            if (sizeBytes <= 0L) return name
            val mb = sizeBytes / (1024.0 * 1024.0)
            val size = if (mb >= 1024) String.format("%.1fGB", mb / 1024.0) else String.format("%.0fMB", mb)
            return "$name $size"
        }

        companion object {
            val MISSING = Status(installed = false, ready = false)

            /** Pure mapping of the provider's columns, so it can be unit tested. */
            fun fromValues(
                modelId: String?,
                fileName: String?,
                sizeBytes: Long,
                readyFlag: Int,
                version: String?
            ): Status = Status(
                installed = true,
                ready = readyFlag != 0,
                modelId = modelId.orEmpty().trim(),
                fileName = fileName.orEmpty().trim(),
                sizeBytes = sizeBytes,
                version = version.orEmpty().trim()
            )
        }
    }

    /** Reads `/status`. Never throws: a missing hub or permission is reported as [Status.installed] = false. */
    fun status(context: Context): Status {
        val resolver = context.applicationContext.contentResolver
        try {
            resolver.query(statusUri, null, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return Status.MISSING
                return fromCursor(cursor)
            }
            return Status.MISSING
        } catch (e: SecurityException) {
            Log.w(TAG, "hub permission denied", e)
            return Status(false, false, error = "같은 서명 키가 아닙니다")
        } catch (e: Exception) {
            Log.w(TAG, "hub status failed", e)
            return Status(false, false, error = e.javaClass.simpleName)
        }
    }

    /** Reads a row of `model_id, file_name, size_bytes, ready, version` in any column order. */
    fun fromCursor(cursor: Cursor): Status {
        val modelId = column(cursor, "model_id")
        val fileName = column(cursor, "file_name")
        val size = column(cursor, "size_bytes")?.toLongOrNull() ?: 0L
        val ready = column(cursor, "ready")?.trim()?.toIntOrNull() ?: 0
        val version = column(cursor, "version")
        return Status.fromValues(modelId, fileName, size, ready, version)
    }

    private fun column(cursor: Cursor, name: String): String? {
        val index = cursor.getColumnIndex(name)
        if (index < 0 || cursor.isNull(index)) return null
        return try {
            cursor.getString(index)
        } catch (e: Exception) {
            null
        }
    }

    /** Opens the shared model file; null when the hub is missing or the permission is missing. */
    fun openModel(context: Context): ParcelFileDescriptor? = try {
        context.applicationContext.contentResolver.openFileDescriptor(modelUri, "r")
    } catch (e: SecurityException) {
        Log.w(TAG, "hub model permission denied", e)
        null
    } catch (e: Exception) {
        Log.w(TAG, "hub model open failed", e)
        null
    }
}
