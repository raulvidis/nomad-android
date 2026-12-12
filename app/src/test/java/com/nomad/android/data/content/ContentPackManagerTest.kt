package com.nomad.android.data.content

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nomad.android.data.local.dao.ContentPackDao
import com.nomad.android.data.local.entity.ContentPackEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import kotlinx.coroutines.flow.flowOf
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ContentPackManagerTest {

    private lateinit var context: Context
    private lateinit var modelsDir: File
    private lateinit var contentPacksDir: File
    private lateinit var manager: ContentPackManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        modelsDir = File(context.filesDir, "models").also { it.mkdirs() }
        contentPacksDir = File(context.filesDir, "contentPacks").also { it.mkdirs() }
        // Robolectric ShadowStatFs defaults to 0 bytes; register plenty of free space
        ShadowStatFs.registerStats(modelsDir.path, 1_000_000, 1_000_000, 1_000_000)
        manager = ContentPackManager(context, FakeContentPackDao(), OkHttpClient())
    }

    @After
    fun tearDown() {
        ShadowStatFs.reset()
        modelsDir.deleteRecursively()
        contentPacksDir.deleteRecursively()
    }

    @Test
    fun `isPackDownloaded returns false when model file does not exist`() {
        assertFalse(manager.isPackDownloaded("ai_minicpm5"))
    }

    @Test
    fun `isPackDownloaded returns false when model file is too small`() {
        val modelFile = File(modelsDir, "MiniCPM5-1B-Q4_K_M.gguf")
        modelFile.writeText("tiny") // 4 bytes — way below 1MB threshold
        assertFalse(manager.isPackDownloaded("ai_minicpm5"))
    }

    @Test
    fun `isPackDownloaded returns false when model file is exactly 1MB`() {
        val modelFile = File(modelsDir, "MiniCPM5-1B-Q4_K_M.gguf")
        modelFile.writeBytes(ByteArray(1_000_000)) // Exactly 1MB — NOT > 1MB
        assertFalse(manager.isPackDownloaded("ai_minicpm5"))
    }

    @Test
    fun `isPackDownloaded returns true when model file exceeds 1MB`() {
        val modelFile = File(modelsDir, "MiniCPM5-1B-Q4_K_M.gguf")
        modelFile.writeBytes(ByteArray(1_000_001)) // Just over 1MB
        assertTrue(manager.isPackDownloaded("ai_minicpm5"))
    }

    @Test
    fun `isPackDownloaded returns true for non-AI pack when file exists`() {
        val packFile = File(contentPacksDir, "wiki_mini")
        packFile.writeText("content")
        assertTrue(manager.isPackDownloaded("wiki_mini"))
    }

    @Test
    fun `isPackDownloaded returns false for non-AI pack when file does not exist`() {
        assertFalse(manager.isPackDownloaded("nonexistent_pack"))
    }

    @Test
    fun `isPackDownloaded rejects empty and dot pack ids`() {
        assertFalse(manager.isPackDownloaded(""))
        assertFalse(manager.isPackDownloaded("."))
        assertEquals(0L, manager.getDownloadedPackSize(""))
    }

    @Test
    fun `unimplemented packs are COMING_SOON`() = kotlinx.coroutines.runBlocking {
        val packs = manager.getAvailablePacks().first()
        listOf("wiki_mini", "wiki_full", "map_region", "map_world", "books").forEach { id ->
            assertEquals(id, PackStatus.COMING_SOON, packs.first { it.id == id }.status)
        }
    }

    @Test
    fun `downloadPack refuses COMING_SOON packs without creating files`() = kotlinx.coroutines.runBlocking {
        val result = runCatching { manager.downloadPack("wiki_mini").toList() }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertFalse(File(contentPacksDir, "wiki_mini").exists())
        assertTrue(manager.activeDownloads.value.isEmpty())
    }

    @Test
    fun `downloadPack rejects invalid pack id`() = kotlinx.coroutines.runBlocking {
        val result = runCatching { manager.downloadPack("..").toList() }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertTrue(manager.activeDownloads.value.isEmpty())
    }

    private fun clientReturning(body: ByteArray, declaredLength: Long = body.size.toLong()): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(object : ResponseBody() {
                    override fun contentType() = null
                    override fun contentLength() = declaredLength
                    override fun source() = Buffer().write(body)
                })
                .build()
        }.build()

    @Test
    fun `downloadFile rejects non-GGUF payload and cleans tmp`() = kotlinx.coroutines.runBlocking {
        val m = ContentPackManager(context, FakeContentPackDao(), clientReturning(ByteArray(2_000_000)))
        val dest = File(modelsDir, "x.gguf")
        val r = runCatching { m.downloadFile("https://example.com/x.gguf", dest) {} }
        assertTrue(r.isFailure)
        assertTrue(
            "Expected GGUF header error, got: ${r.exceptionOrNull()?.message}",
            r.exceptionOrNull()?.message?.contains("GGUF") == true
        )
        assertFalse(dest.exists())
        assertFalse(File(modelsDir, "x.gguf.tmp").exists())
    }

    @Test
    fun `downloadFile rejects truncated body`() = kotlinx.coroutines.runBlocking {
        val bytes = "GGUF".toByteArray() + ByteArray(1000)
        val m = ContentPackManager(context, FakeContentPackDao(), clientReturning(bytes, bytes.size + 500L))
        val dest = File(modelsDir, "y.gguf")
        val r = runCatching { m.downloadFile("https://example.com/y.gguf", dest) {} }
        assertTrue(r.isFailure)
        assertTrue(
            "Expected incomplete download error, got: ${r.exceptionOrNull()?.message}",
            r.exceptionOrNull()?.message?.contains("Incomplete") == true
        )
        assertFalse(dest.exists())
    }

    @Test
    fun `downloadFile rejects when free storage is insufficient`() = kotlinx.coroutines.runBlocking {
        ShadowStatFs.registerStats(modelsDir.path, 1, 1, 1)
        val bytes = "GGUF".toByteArray() + ByteArray(1000)
        val m = ContentPackManager(context, FakeContentPackDao(), clientReturning(bytes))
        val dest = File(modelsDir, "lowspace.gguf")
        val r = runCatching { m.downloadFile("https://example.com/lowspace.gguf", dest) {} }
        assertTrue(r.isFailure)
        assertTrue(
            "Expected free storage error, got: ${r.exceptionOrNull()?.message}",
            r.exceptionOrNull()?.message?.contains("free storage") == true
        )
        assertFalse(dest.exists())
    }

    @Test
    fun `downloadFile accepts valid GGUF`() = kotlinx.coroutines.runBlocking {
        val bytes = "GGUF".toByteArray() + ByteArray(1000)
        val m = ContentPackManager(context, FakeContentPackDao(), clientReturning(bytes))
        val dest = File(modelsDir, "z.gguf")
        m.downloadFile("https://example.com/z.gguf", dest) {}
        assertTrue(dest.exists())
    }

    @Test
    fun `downloadFile rejects http url`() = kotlinx.coroutines.runBlocking {
        val r = runCatching { manager.downloadFile("http://example.com/a.gguf", File(modelsDir, "a.gguf")) {} }
        assertTrue(r.exceptionOrNull() is IllegalArgumentException)
    }

    private class FakeContentPackDao : ContentPackDao {
        override fun getAll(): Flow<List<ContentPackEntity>> = flowOf(emptyList())
        override fun getByType(type: String): Flow<List<ContentPackEntity>> = flowOf(emptyList())
        override fun getByStatus(status: String): Flow<List<ContentPackEntity>> = flowOf(emptyList())
        override suspend fun insert(contentPack: ContentPackEntity) {}
        override suspend fun insertAll(contentPacks: List<ContentPackEntity>) {}
        override suspend fun update(contentPack: ContentPackEntity) {}
        override suspend fun delete(contentPack: ContentPackEntity) {}
        override suspend fun deleteById(id: String) {}
    }
}
