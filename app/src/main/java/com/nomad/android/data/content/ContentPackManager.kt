package com.nomad.android.data.content

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.nomad.android.DownloadService
import com.nomad.android.data.ai.LlamaCppEngine
import com.nomad.android.data.local.dao.ContentPackDao
import com.nomad.android.data.local.entity.ContentPackEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

data class ContentPack(
    val id: String,
    val name: String,
    val type: String,
    val sizeBytes: Long,
    val description: String,
    val status: PackStatus,
    val downloadUrl: String? = null
)

enum class PackStatus { AVAILABLE, DOWNLOADING, DOWNLOADED, ERROR, COMING_SOON }

class ContentPackManager(
    private val context: Context,
    private val contentPackDao: ContentPackDao,
    private val okHttpClient: OkHttpClient
) {
    private val downloadDir by lazy {
        File(context.filesDir, "contentPacks").also { it.mkdirs() }
    }
    private val modelsDir by lazy {
        File(context.filesDir, "models").also { it.mkdirs() }
    }

    // Track active downloads so UI can survive process recreation
    private val _activeDownloads = MutableStateFlow<Map<String, Float>>(emptyMap())
    val activeDownloads: StateFlow<Map<String, Float>> = _activeDownloads.asStateFlow()

    fun getAvailablePacks(): Flow<List<ContentPack>> = flow {
        // Clean up old misnamed model files from previous versions
        cleanupOldModelFiles()

        val bundled = getBundledPacks()
        val downloadedContentIds = downloadDir.listFiles()?.map { it.name } ?: emptyList()

        val packs = bundled.map { pack ->
            val isDownloaded = when (pack.type) {
                "ai_model" -> {
                    // Check if the actual model file exists in models dir with valid size
                    val variant = getModelVariantForPack(pack.id)
                    variant != null && File(modelsDir, variant.fileName).let {
                        it.exists() && it.length() > 1_000_000
                    }
                }
                else -> downloadedContentIds.contains(pack.id)
            }
            pack.copy(status = if (isDownloaded && pack.status != PackStatus.COMING_SOON) PackStatus.DOWNLOADED else pack.status)
        }
        emit(packs)
    }.flowOn(Dispatchers.IO)

    private fun getBundledPacks(): List<ContentPack> {
        val modelPacks = LlamaCppEngine.ModelVariant.entries.map { variant ->
            ContentPack(
                id = modelVariantToPackId(variant),
                name = variant.displayName,
                type = "ai_model",
                sizeBytes = variant.sizeMB.toLong() * 1_048_576,
                description = "On-device LLM (${formatSize(variant.sizeMB.toLong() * 1_048_576)} download)",
                status = PackStatus.AVAILABLE,
                downloadUrl = variant.downloadUrl
            )
        }

        return listOf(
            ContentPack("essentials", "Essentials Pack", "survival", 524288000L, "First aid, survival guides, SOS protocols", PackStatus.DOWNLOADED),
        ) + modelPacks + listOf(
            ContentPack("wiki_mini", "Wikipedia Mini", "wikipedia", 2147483648L, "Top 10,000 articles (no images)", PackStatus.COMING_SOON),
            ContentPack("wiki_full", "Wikipedia Full", "wikipedia", 32212254720L, "All articles (no images)", PackStatus.COMING_SOON),
            ContentPack("map_region", "Map - Region", "maps", 1073741824L, "Single region offline map", PackStatus.COMING_SOON),
            ContentPack("map_world", "Map - World", "maps", 128849018880L, "Global basemap + POIs", PackStatus.COMING_SOON),
            ContentPack("books", "Classic Books Pack", "books", 2147483648L, "Project Gutenberg top 1000", PackStatus.COMING_SOON),
        )
    }

    private fun modelVariantToPackId(variant: LlamaCppEngine.ModelVariant): String = when (variant) {
        LlamaCppEngine.ModelVariant.MINICPM5_1B -> "ai_minicpm5"
        LlamaCppEngine.ModelVariant.QWEN3_5_0_8B -> "ai_qwen3_5"
        LlamaCppEngine.ModelVariant.GEMMA4_E2B -> "ai_gemma4_e2b"
        LlamaCppEngine.ModelVariant.LFM2_5_230M -> "ai_lfm2_5"
    }

    private fun getModelVariantForPack(packId: String): LlamaCppEngine.ModelVariant? = when (packId) {
        "ai_minicpm5" -> LlamaCppEngine.ModelVariant.MINICPM5_1B
        "ai_qwen3_5" -> LlamaCppEngine.ModelVariant.QWEN3_5_0_8B
        "ai_gemma4_e2b" -> LlamaCppEngine.ModelVariant.GEMMA4_E2B
        "ai_lfm2_5" -> LlamaCppEngine.ModelVariant.LFM2_5_230M
        else -> null
    }

    fun downloadPack(packId: String): Flow<Float> = flow {
        // --- Validate everything BEFORE registering or starting the foreground service ---
        if (packId.isBlank() || sanitizePath(packId) == null) {
            throw IllegalArgumentException("Invalid pack id: $packId")
        }
        val pack = getBundledPacks().find { it.id == packId }
            ?: throw IllegalArgumentException("Unknown pack: $packId")
        if (pack.status == PackStatus.COMING_SOON) {
            throw IllegalStateException("Pack is coming soon and cannot be downloaded: $packId")
        }
        val url = pack.downloadUrl
        if (url == null || url.toHttpUrlOrNull()?.isHttps != true) {
            throw IllegalArgumentException("Download URL must be a valid HTTPS URL for pack: $packId")
        }
        val variant = getModelVariantForPack(packId)
            ?: throw IllegalArgumentException("Unknown model variant for pack: $packId")
        val destFile = File(modelsDir, variant.fileName)
        if (destFile.exists() && destFile.length() > 1_000_000) {
            emit(1f)
            return@flow
        }

        // Atomic check-and-register (no TOCTOU between contains/put/size).
        var alreadyActive = false
        var wasIdle = false
        _activeDownloads.update { current ->
            alreadyActive = packId in current
            wasIdle = current.isEmpty()
            if (alreadyActive) current else current + (packId to 0f)
        }
        if (alreadyActive) {
            throw IllegalStateException("Pack is already downloading: $packId")
        }

        if (wasIdle) {
            try {
                DownloadService.start(context)
            } catch (e: Exception) {
                // e.g. ForegroundServiceStartNotAllowedException (API 31+): continue without service
                Log.w(TAG, "Could not start download service", e)
            }
        }

        try {
            emit(0f)
            downloadFile(url, destFile) { progress ->
                _activeDownloads.update { it + (packId to progress) }
                emit(progress)
            }

            contentPackDao.insert(
                ContentPackEntity(
                    id = pack.id,
                    name = pack.name,
                    type = pack.type,
                    sizeBytes = pack.sizeBytes,
                    status = "downloaded",
                    downloadedAt = System.currentTimeMillis(),
                    version = "1.0",
                    description = pack.description
                )
            )
            emit(1f)
        } finally {
            var nowIdle = false
            _activeDownloads.update { current ->
                val next = current - packId
                nowIdle = next.isEmpty()
                next
            }
            if (nowIdle) {
                try { DownloadService.stop(context) } catch (e: Exception) { Log.w(TAG, "stop service failed", e) }
            }
        }
    }.flowOn(Dispatchers.IO)

    internal suspend fun downloadFile(
        url: String,
        destFile: File,
        onProgress: suspend (Float) -> Unit
    ) {
        if (url.toHttpUrlOrNull()?.isHttps != true) {
            throw IllegalArgumentException("Download URL must use HTTPS: $url")
        }
        val tmpFile = File(destFile.parentFile, "${destFile.name}.tmp")

        try {
            Log.i(TAG, "Downloading $url to ${destFile.name}")
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "NOMAD-Android/1.0")
                .build()

            val call = okHttpClient.newCall(request)
            val response = suspendCancellableCoroutine<Response> { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }
                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) cont.resume(response) else response.close()
                    }
                })
            }
            val handle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            try {
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        throw RuntimeException("Download failed: HTTP ${resp.code}")
                    }

                    val body = resp.body ?: throw RuntimeException("Empty response body")
                    val totalBytes = body.contentLength()

                    // Free-space check before writing anything
                    if (totalBytes > 0) {
                        val free = StatFs((destFile.parentFile ?: destFile).path).availableBytes
                        if (free < totalBytes + MIN_FREE_MARGIN_BYTES) {
                            throw IOException("Not enough free storage: need $totalBytes bytes, have $free")
                        }
                    }

                    var downloadedBytes = 0L
                    var lastEmitted = -1f
                    var lastEmitTime = 0L

                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            val buffer = ByteArray(65536)
                            var bytesRead: Int
                            while (input.read(buffer).also { bytesRead = it } != -1) {
                                currentCoroutineContext().ensureActive()
                                output.write(buffer, 0, bytesRead)
                                downloadedBytes += bytesRead
                                if (totalBytes > 0) {
                                    val progress = downloadedBytes.toFloat() / totalBytes.toFloat()
                                    val now = System.currentTimeMillis()
                                    if (progress - lastEmitted >= 0.01f || now - lastEmitTime >= 500L) {
                                        lastEmitted = progress
                                        lastEmitTime = now
                                        onProgress(progress)
                                    }
                                }
                            }
                        }
                    }

                    if (totalBytes > 0 && downloadedBytes != totalBytes) {
                        throw IOException("Incomplete download: $downloadedBytes of $totalBytes bytes")
                    }
                }
            } finally {
                handle?.dispose()
            }

            validateDownloadedFile(tmpFile, destFile.name)

            // Atomic rename
            if (!tmpFile.renameTo(destFile)) {
                throw RuntimeException("Failed to rename temp file to ${destFile.name}")
            }
            Log.i(TAG, "Download complete: ${destFile.name} (${destFile.length()} bytes)")

        } catch (e: Throwable) {
            tmpFile.delete()
            throw e
        }
    }

    private fun validateDownloadedFile(tmpFile: File, finalName: String) {
        val header = ByteArray(100)
        val read = FileInputStream(tmpFile).use { it.read(header) }
        if (finalName.endsWith(".gguf", ignoreCase = true)) {
            if (read < 4 || header[0] != 'G'.code.toByte() || header[1] != 'G'.code.toByte() ||
                header[2] != 'U'.code.toByte() || header[3] != 'F'.code.toByte()
            ) {
                throw IOException("Downloaded file is not a valid GGUF model (bad magic header)")
            }
        } else if (tmpFile.length() < 1_000_000) {
            val headerStr = header.toString(Charsets.UTF_8)
            if (headerStr.contains("<html", ignoreCase = true) || headerStr.contains("<!DOCTYPE", ignoreCase = true)) {
                throw IOException("Download returned an HTML error page")
            }
        }
    }

    /**
     * Validates that the resolved path stays within [downloadDir].
     * Returns null if the name contains a path traversal attempt.
     */
    private fun sanitizePath(name: String): File? {
        return try {
            val resolved = File(downloadDir, name).canonicalFile
            if (resolved.path.startsWith(downloadDir.canonicalPath + File.separator)) {
                resolved
            } else {
                Log.w(TAG, "Path traversal attempt blocked: $name")
                null
            }
        } catch (e: IOException) {
            Log.w(TAG, "Invalid path: $name", e)
            null
        }
    }

    suspend fun deletePack(packId: String) {
        // Delete model file if AI pack
        val variant = getModelVariantForPack(packId)
        if (variant != null) {
            val modelFile = File(modelsDir, variant.fileName)
            if (modelFile.exists()) modelFile.delete()
        }
        // Delete content pack file (validated against path traversal)
        val file = sanitizePath(packId)
        if (file != null && file.exists()) file.delete()
        // Remove from database
        contentPackDao.deleteById(packId)
    }

    fun isPackDownloaded(packId: String): Boolean {
        val variant = getModelVariantForPack(packId)
        if (variant != null) {
            return File(modelsDir, variant.fileName).let { it.exists() && it.length() > 1_000_000 }
        }
        return sanitizePath(packId)?.exists() ?: false
    }

    fun getDownloadedPackSize(packId: String): Long {
        val variant = getModelVariantForPack(packId)
        if (variant != null) {
            val file = File(modelsDir, variant.fileName)
            return if (file.exists()) file.length() else 0L
        }
        val file = sanitizePath(packId)
        return if (file != null && file.exists()) file.length() else 0L
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1_073_741_824 -> "%.1f GB".format(bytes / 1_073_741_824.0)
        bytes >= 1_048_576 -> "%.0f MB".format(bytes / 1_048_576.0)
        else -> "$bytes bytes"
    }

    private fun cleanupOldModelFiles() {
        // Remove model files from previous versions with wrong filenames
        val validFileNames = LlamaCppEngine.ModelVariant.entries.map { it.fileName }.toSet()
        // Map fileName → packId so we can check if a .tmp belongs to an active download
        val fileNameToPackId = LlamaCppEngine.ModelVariant.entries.associate { it.fileName to modelVariantToPackId(it) }
        val activeDownloads = _activeDownloads.value
        modelsDir.listFiles()?.forEach { file ->
            if (file.name !in validFileNames && !file.name.endsWith(".tmp")) {
                Log.i(TAG, "Cleaning up old model file: ${file.name}")
                file.delete()
            } else if (file.name.endsWith(".tmp")) {
                // Delete orphaned .tmp files from crashed/interrupted downloads
                val baseName = file.name.removeSuffix(".tmp")
                val packId = fileNameToPackId[baseName]
                if (packId == null || packId !in activeDownloads) {
                    Log.i(TAG, "Cleaning up orphaned .tmp file: ${file.name}")
                    file.delete()
                }
            }
        }
    }

    companion object {
        private const val TAG = "ContentPackManager"
        private const val MIN_FREE_MARGIN_BYTES = 50L * 1024 * 1024
    }
}
