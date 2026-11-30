package com.ryujini.jakolivesubtitle

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Serves this app's shared Gemma model folder to the user's other 지니 apps.
 *
 * The four 지니 apps (지니브라우저 · 지니장기 · 일영 한글자막 · 지니포토) are each other's model
 * source, so a 2.6 GB model is downloaded once and copied between them instead of being kept
 * four times over.
 *
 *   content://com.ryujini.jakolivesubtitle.modelshare/status
 *       → model_id, file_name, size_bytes, ready(1/0), version
 *   content://com.ryujini.jakolivesubtitle.modelshare/model
 *       → the model file itself (read only)
 *   content://com.ryujini.jakolivesubtitle.modelshare/models
 *       → name, size, mime (the list shape 지니브라우저 uses)
 *   content://com.ryujini.jakolivesubtitle.modelshare/model/<name>
 *       → a named model file
 *
 * Only files inside the dedicated `filesDir/models` folder are exposed, and only to apps signed
 * with the shared release key: `com.ryujini.permission.JINI_MODEL_SHARE` is declared
 * `protectionLevel="signature"` in the manifest, so Android refuses every other caller before
 * it reaches this class.
 */
class ModelShareProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    private fun store(): SharedModelStore = SharedModelStore(requireNotNull(context))

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val path = uri.path?.trim('/') ?: return null
        return when (path) {
            PATH_STATUS -> {
                val status = store().status()
                val cursor = MatrixCursor(STATUS_COLUMNS)
                cursor.addRow(
                    arrayOf<Any>(
                        status.modelId,
                        status.fileName,
                        status.sizeBytes,
                        if (status.ready) 1 else 0,
                        status.version
                    )
                )
                cursor
            }

            PATH_MODELS -> {
                val cursor = MatrixCursor(LIST_COLUMNS)
                for (file in listModels(requireNotNull(context))) {
                    cursor.addRow(arrayOf<Any>(file.name, file.length(), mimeOf(file.name)))
                }
                cursor
            }

            else -> null
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r" && mode != "rt") throw FileNotFoundException("읽기만 지원합니다: $mode")
        val segments = uri.pathSegments
        if (segments.firstOrNull() != PATH_MODEL) {
            throw FileNotFoundException("모델 주소가 아닙니다: $uri")
        }
        val context = context ?: throw FileNotFoundException("provider is not ready")
        val name = segments.getOrNull(1)
        val file: File = if (name == null) {
            File(store().currentFile()?.path ?: throw FileNotFoundException("모델이 아직 없습니다"))
        } else {
            if (name.contains('/') || name.contains('\\') || name.contains("..")) {
                throw FileNotFoundException("허용되지 않는 이름입니다")
            }
            listModels(context).firstOrNull { it.name == name }
                ?: throw FileNotFoundException("그런 모델이 없습니다: $name")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = when (uri.path?.trim('/')) {
        PATH_STATUS, PATH_MODELS -> "vnd.android.cursor.dir/vnd.ryujini.model"
        PATH_MODEL -> "application/octet-stream"
        else -> null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("모델 공유 통로는 읽기만 됩니다")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("모델 공유 통로는 읽기만 됩니다")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException("모델 공유 통로는 읽기만 됩니다")

    companion object {
        const val AUTHORITY = "com.ryujini.jakolivesubtitle.modelshare"
        const val MODEL_DIR = "models"

        const val PATH_STATUS = "status"
        const val PATH_MODEL = "model"
        const val PATH_MODELS = "models"

        val STATUS_COLUMNS = arrayOf("model_id", "file_name", "size_bytes", "ready", "version")
        val LIST_COLUMNS = arrayOf("name", "size", "mime")

        fun modelDir(context: Context): File {
            val dir = File(context.filesDir, MODEL_DIR)
            if (!dir.isDirectory) {
                try {
                    dir.mkdirs()
                } catch (e: Exception) {
                    // read-only storage: the folder simply stays empty
                }
            }
            return dir
        }

        /** Every model file this app can hand to another 지니 app. */
        fun listModels(context: Context): List<File> {
            val files = try {
                modelDir(context).listFiles()
            } catch (e: Exception) {
                null
            } ?: return emptyList()
            return files
                .filter { it.isFile && it.length() > 0L && !it.name.endsWith(".part") }
                .sortedBy { it.name.lowercase() }
        }

        fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
            "litertlm" -> "application/x-litert-lm"
            "task" -> "application/x-tflite-task"
            "tflite" -> "application/x-tflite"
            "onnx" -> "application/onnx"
            else -> "application/octet-stream"
        }
    }
}
