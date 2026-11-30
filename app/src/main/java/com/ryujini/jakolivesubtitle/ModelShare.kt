package com.ryujini.jakolivesubtitle

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * The on-device Gemma 4 model, shared between the user's 지니 apps.
 *
 * Downloading a multi-gigabyte model into every app is wasteful, so the four apps that share
 * the same release signing key expose one another's model folder through a
 * `signature`-protected ContentProvider (`<package>.modelshare`):
 *
 *  - the first app that has the model keeps it in its own `filesDir/models`
 *  - the same app serves it to the others through [ModelShareProvider]
 *  - another app copies the file once into its own folder and can then serve it too
 *
 * Nothing about the user's files or settings is exposed: only model files in the dedicated
 * `models` folder, and only to apps signed with the shared key.
 */
object JiniModel {

    /** Model id the settings screen and the providers report. */
    const val MODEL_ID = "gemma-4-E2B-it"

    /** The LiteRT-LM build of Gemma 4 E2B (Apache-2.0) published by Google AI Edge. */
    const val FILE_NAME = "gemma-4-E2B-it.litertlm"

    const val DEFAULT_URL =
        "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm"

    /** Exact size of [DEFAULT_URL]'s file; used for the progress bar and the resume check. */
    const val EXPECTED_BYTES = 2_588_147_712L

    /** Bump when the model format changes so a stale copy is not shared. */
    const val FORMAT_VERSION = "1"

    /** Anything smaller than this is a broken or half-finished download. */
    const val MIN_BYTES = 50L * 1024 * 1024

    /** How big the first download is, for the settings screen. */
    fun downloadSummary(): String = "약 2.6GB"
}

/** What a provider (or this app's own store) says about the shared model. */
data class ModelStatus(
    val ready: Boolean,
    val modelId: String = JiniModel.MODEL_ID,
    val fileName: String = JiniModel.FILE_NAME,
    val sizeBytes: Long = 0L,
    val version: String = JiniModel.FORMAT_VERSION,
    val source: String = ""
) {

    val sizeLabel: String
        get() = when {
            sizeBytes <= 0L -> ""
            sizeBytes >= 1_000_000_000L -> String.format("%.1fGB", sizeBytes / 1_000_000_000.0)
            else -> String.format("%dMB", sizeBytes / 1_000_000L)
        }

    /** One line for the settings screen. */
    fun summary(sharedFrom: String = ""): String = when {
        ready && sharedFrom.isNotBlank() -> "다른 지니 앱($sharedFrom)에 모델 있음 · $sizeLabel"
        ready -> "공유 모델 준비됨 · $sizeLabel (같은 서명 키의 지니 앱과 공유 중)"
        else -> "공유 모델 없음 — 아직 내려받지 않았습니다"
    }

    companion object {
        val NONE = ModelStatus(ready = false)
    }
}

/**
 * The model file in this app's own storage (`filesDir/models`). The folder is the same one
 * [ModelShareProvider] serves, so what one 지니 app downloads becomes available to the others.
 */
class SharedModelStore(private val context: Context) {

    val dir: File get() = ModelShareProvider.modelDir(context)

    fun canonicalFile(): File = File(dir, JiniModel.FILE_NAME)

    private fun partialFile(): File = File(dir, JiniModel.FILE_NAME + ".part")

    /** The model this app can serve: the canonical file, or the largest model a peer gave us. */
    fun currentFile(): File? {
        val canonical = canonicalFile()
        if (canonical.isFile && canonical.length() >= JiniModel.MIN_BYTES) return canonical
        val files = try {
            dir.listFiles()
        } catch (e: Exception) {
            null
        } ?: return null
        return files
            .filter { it.isFile && it.length() >= JiniModel.MIN_BYTES && !it.name.endsWith(".part") }
            .maxByOrNull { it.length() }
    }

    fun status(): ModelStatus {
        val file = currentFile() ?: return ModelStatus.NONE
        return ModelStatus(
            ready = true,
            fileName = file.name,
            sizeBytes = file.length()
        )
    }

    fun isReady(): Boolean = currentFile() != null

    fun delete() {
        runCatching { canonicalFile().delete() }
        runCatching { partialFile().delete() }
        runCatching {
            dir.listFiles()?.forEach { it.delete() }
        }
    }

    /**
     * Downloads [JiniModel.DEFAULT_URL] (or [url]) into the model folder, resuming a partial
     * transfer. Throws when the file could not be completed, so the caller can show why.
     */
    fun download(
        url: String = JiniModel.DEFAULT_URL,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }
    ): File = fetch(url, onProgress)

    private fun fetch(url: String, onProgress: (Long, Long) -> Unit): File {
        dir.mkdirs()
        val part = partialFile()
        var have = if (part.isFile) part.length() else 0L
        if (have > JiniModel.EXPECTED_BYTES && url == JiniModel.DEFAULT_URL) {
            part.delete()
            have = 0
        }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "JaKoLiveSubtitle/${BuildConfig.VERSION_NAME}")
            if (have > 0) setRequestProperty("Range", "bytes=$have-")
        }
        try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                have = 0
            } else if (code != HttpURLConnection.HTTP_PARTIAL) {
                throw IOException("모델 내려받기 실패 (HTTP $code)")
            }
            val total = if (conn.contentLengthLong > 0) {
                conn.contentLengthLong + have
            } else {
                JiniModel.EXPECTED_BYTES
            }
            var done = have
            conn.inputStream.use { input ->
                FileOutputStream(part, have > 0).use { out ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        done += read
                        onProgress(done, total)
                    }
                    out.flush()
                }
            }
            if (done < JiniModel.MIN_BYTES) throw IOException("받은 모델이 너무 작습니다")
            if (total > JiniModel.MIN_BYTES && done < total - 4096) {
                throw IOException("모델을 끝까지 받지 못했습니다 (${done / 1048576}MB / ${total / 1048576}MB)")
            }
            val target = canonicalFile()
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) throw IOException("모델 파일을 저장하지 못했습니다")
            onProgress(done, done)
            return target
        } finally {
            conn.disconnect()
        }
    }

    /** Copies a model from a peer provider or a file the user picked. */
    fun importFrom(
        input: InputStream,
        totalBytes: Long? = null,
        fileName: String = JiniModel.FILE_NAME,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }
    ): File {
        dir.mkdirs()
        val part = partialFile()
        val total = totalBytes ?: -1L
        var done = 0L
        try {
            input.use { source ->
                FileOutputStream(part).use { out ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        done += read
                        onProgress(done, total)
                    }
                    out.flush()
                }
            }
            if (done < JiniModel.MIN_BYTES) throw IOException("받은 모델이 너무 작습니다(${done / 1024}KB)")
            if (total > JiniModel.MIN_BYTES && done < total - 4096) {
                throw IOException("모델을 끝까지 받지 못했습니다")
            }
            val target = File(dir, fileName.ifBlank { JiniModel.FILE_NAME })
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) throw IOException("모델 파일을 저장하지 못했습니다")
            return target
        } finally {
            runCatching { part.delete() }
        }
    }

    /** Imports a `.litertlm` / `.task` / `.bin` file the user picked with the system picker. */
    fun importFromUri(uri: Uri, onProgress: (Long, Long) -> Unit = { _, _ -> }): File {
        val name = queryDisplayName(uri) ?: JiniModel.FILE_NAME
        val resolver = context.contentResolver
        val input = resolver.openInputStream(uri) ?: throw IOException("선택한 파일을 열지 못했습니다")
        val size = runCatching {
            resolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
        }.getOrNull()
        return importFrom(input, size, name, onProgress)
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver
            .query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()
}

/**
 * Finds the shared model in another 지니 app and copies it here.
 *
 * The read contract is the one all four apps implement:
 *  - `content://<package>.modelshare/status` → `model_id, file_name, size_bytes, ready, version`
 *  - `content://<package>.modelshare/model` → the model file itself
 * (a `/models` → `name, size, mime` listing is also understood, for the browser's provider)
 */
object ModelShare {

    private const val TAG = "ModelShare"

    const val PERMISSION = "com.ryujini.permission.JINI_MODEL_SHARE"
    const val AUTHORITY_SUFFIX = ".modelshare"
    const val SELF_AUTHORITY = "com.ryujini.jakolivesubtitle.modelshare"

    data class Peer(val authority: String, val label: String)

    /** The four 지니 apps that share the model, in the order they are asked. */
    val PEERS = listOf(
        Peer("com.ryujini.jinijanggi$AUTHORITY_SUFFIX", "지니장기"),
        Peer("com.ryujini.jiniphoto$AUTHORITY_SUFFIX", "지니포토"),
        Peer("com.ryujini.cleanshieldbrowser$AUTHORITY_SUFFIX", "지니브라우저"),
        Peer(SELF_AUTHORITY, "일영 한글자막")
    )

    data class Shared(var peer: Peer, val status: ModelStatus)

    /** Reads `/status` of one authority. Null when the app is missing or the key differs. */
    fun readStatus(context: Context, authority: String): ModelStatus? = try {
        context.applicationContext.contentResolver
            .query(Uri.parse("content://$authority/status"), null, null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) fromColumns(rowOf(cursor)) else null
            }
    } catch (e: SecurityException) {
        Log.d(TAG, "no access to $authority (different signing key)")
        null
    } catch (e: Exception) {
        null
    }

    /** Turns a provider row into a status; `ready` accepts 1 and true. */
    fun fromColumns(values: Map<String, String?>): ModelStatus {
        val readyText = values["ready"].orEmpty().trim()
        val size = values["size_bytes"]?.trim()?.toLongOrNull() ?: 0L
        val fileName = values["file_name"].orEmpty().trim()
        return ModelStatus(
            ready = readyText == "1" || readyText.equals("true", ignoreCase = true),
            modelId = values["model_id"].orEmpty().trim().ifBlank { JiniModel.MODEL_ID },
            fileName = fileName.ifBlank { JiniModel.FILE_NAME },
            sizeBytes = size,
            version = values["version"].orEmpty().trim()
        )
    }

    /** Looks through the other 지니 apps for a ready model. */
    fun findShared(context: Context): Shared? {
        for (peer in PEERS) {
            if (peer.authority == SELF_AUTHORITY) continue
            val status = readStatus(context, peer.authority)
            if (status != null && status.ready && status.sizeBytes >= JiniModel.MIN_BYTES) {
                return Shared(peer, status)
            }
            val listing = readListing(context, peer.authority)
            if (listing != null) return Shared(peer, listing)
        }
        return null
    }

    /**
     * The browser's provider publishes a `/models` list (`name, size, mime`) instead of a
     * single `/status`; take the largest file that is big enough to be a model.
     */
    private fun readListing(context: Context, authority: String): ModelStatus? = try {
        context.applicationContext.contentResolver
            .query(Uri.parse("content://$authority/models"), null, null, null, null)
            ?.use { cursor ->
                var best: ModelStatus? = null
                while (cursor.moveToNext()) {
                    val row = rowOf(cursor)
                    val name = row["name"].orEmpty()
                    val size = row["size"]?.toLongOrNull() ?: 0L
                    if (name.isBlank() || size < JiniModel.MIN_BYTES) continue
                    val current = best
                    if (current == null || size > current.sizeBytes) {
                        best = ModelStatus(
                            ready = true,
                            fileName = name,
                            sizeBytes = size,
                            source = "content://$authority/models"
                        )
                    }
                }
                best
            }
    } catch (e: SecurityException) {
        null
    } catch (e: Exception) {
        null
    }

    /** Opens the peer's model file, trying `/model` and then `/model/<fileName>`. */
    fun openModel(context: Context, shared: Shared): InputStream? {
        val resolver = context.applicationContext.contentResolver
        val direct = Uri.parse("content://${shared.peer.authority}/model")
        try {
            resolver.openInputStream(direct)?.let { return it }
        } catch (e: Exception) {
            Log.d(TAG, "direct model open failed: ${e.message}")
        }
        val byName = Uri.parse("content://${shared.peer.authority}/model")
            .buildUpon().appendPath(shared.status.fileName).build()
        return try {
            resolver.openInputStream(byName)
        } catch (e: Exception) {
            null
        }
    }

    /** Copies a peer's model into this app's folder, so this app can then share it too. */
    fun copyFrom(
        context: Context,
        shared: Shared,
        store: SharedModelStore,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): File? {
        val input = openModel(context, shared) ?: return null
        return try {
            store.importFrom(
                input = input,
                totalBytes = shared.status.sizeBytes.takeIf { it > 0 },
                fileName = shared.status.fileName,
                onProgress = onProgress
            )
        } catch (e: Exception) {
            Log.w(TAG, "copy from ${shared.peer.label} failed", e)
            null
        } finally {
            runCatching { input.close() }
        }
    }

    private fun rowOf(cursor: android.database.Cursor): Map<String, String?> {
        val row = HashMap<String, String?>()
        for (index in 0 until cursor.columnCount) {
            row[cursor.getColumnName(index)] = if (cursor.isNull(index)) null else cursor.getString(index)
        }
        return row
    }
}
