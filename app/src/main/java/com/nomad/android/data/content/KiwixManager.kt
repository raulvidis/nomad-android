package com.nomad.android.data.content

import android.content.Context
import android.text.TextUtils
import com.nomad.android.data.Result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

data class ZimArticle(
    val path: String,
    val title: String,
    val content: String,
    val mimeType: String
)

data class ZimSearchResult(
    val path: String,
    val title: String,
    val snippet: String
)

class KiwixManager(private val context: Context) {

    private val zimDir by lazy { File(context.filesDir, "zim").also { it.mkdirs() } }

    /**
     * Validates that the resolved path stays within [zimDir].
     * Returns null if the name contains a path traversal attempt.
     */
    private fun sanitizePath(name: String): File? {
        return try {
            val resolved = File(zimDir, name).canonicalFile
            if (resolved.path.startsWith(zimDir.canonicalPath + File.separator)) {
                resolved
            } else {
                null
            }
        } catch (e: IOException) {
            null
        }
    }

    fun getLoadedArchives(): List<String> {
        return zimDir.listFiles()?.filter { it.extension == "zim" }?.map { it.name } ?: emptyList()
    }

    fun getArchiveSize(name: String): Long {
        return sanitizePath(name)?.length() ?: 0L
    }

    fun hasArchive(name: String): Boolean = sanitizePath(name)?.exists() ?: false

    fun searchArticles(query: String, archiveName: String? = null): Flow<List<ZimSearchResult>> = flow {
        // Real ZIM reading (libkiwix) is not implemented yet: never fake results from
        // archives. Always search bundled content only.
        emit(searchBundledContent(query))
    }

    suspend fun getArticle(path: String, archiveName: String): Result<ZimArticle> = withContext(Dispatchers.IO) {
        val archiveFile = sanitizePath(archiveName)
        if (archiveFile == null || !archiveFile.exists()) {
            return@withContext Result.error("Archive not found: $archiveName")
        }

        val safePath = TextUtils.htmlEncode(path)
        Result.success(
            ZimArticle(
                path = path,
                title = "Article: $safePath",
                content = "<html><body><h1>$safePath</h1><p>Full article content will be loaded from ZIM archive via libkiwix JNI.</p></body></html>",
                mimeType = "text/html"
            )
        )
    }

    fun downloadArchive(url: String, name: String): Flow<Float> = flow {
        val targetFile = sanitizePath(name)
        if (targetFile == null) {
            emit(-1f)
            return@flow
        }
        if (targetFile.exists()) {
            emit(1f)
            return@flow
        }

        // ZIM downloads are COMING SOON: no fake progress.
        emit(-1f)
    }

    fun deleteArchive(name: String): Boolean {
        val file = sanitizePath(name) ?: return false
        return if (file.exists()) file.delete() else false
    }

    fun getAvailableZimPacks(): List<ContentPack> = listOf(
        ContentPack("wiki_mini_en", "Wikipedia Mini (English)", "wikipedia", 536870912L, "Top 100 articles with images", PackStatus.COMING_SOON),
        ContentPack("wiki_nopic_en", "Wikipedia No-Images (English)", "wikipedia", 10737418240L, "All articles, no images", PackStatus.COMING_SOON),
        ContentPack("wiki_all_en", "Wikipedia Full (English)", "wikipedia", 107374182400L, "All articles with images", PackStatus.COMING_SOON),
        ContentPack("gutenberg_top", "Project Gutenberg Top 100", "books", 1073741824L, "Classic literature", PackStatus.COMING_SOON),
        ContentPack("wikimed_medical", "Medical Encyclopedia", "wikipedia", 2147483648L, "Medical reference articles", PackStatus.COMING_SOON),
        ContentPack("stackexchange_survival", "Survival Stack Exchange", "wikipedia", 536870912L, "Community Q&A", PackStatus.COMING_SOON),
    )

    private fun searchBundledContent(query: String): List<ZimSearchResult> =
        BundledContentSearch.search(query)

    companion object
}
