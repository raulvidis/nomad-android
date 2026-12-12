package com.nomad.android.data.content

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class KiwixManagerTest {

    private lateinit var context: Context
    private lateinit var zimDir: File
    private lateinit var manager: KiwixManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        zimDir = File(context.filesDir, "zim").also { it.mkdirs() }
        manager = KiwixManager(context)
    }

    @After
    fun tearDown() {
        zimDir.deleteRecursively()
    }

    @Test
    fun `getAvailableZimPacks marks all unimplemented packs COMING_SOON`() {
        val packs = manager.getAvailableZimPacks()
        assertTrue(packs.isNotEmpty())
        assertTrue(packs.all { it.status == PackStatus.COMING_SOON })
    }

    @Test
    fun `searchArticles does not return ZimMockSearch results even when zim file exists`() = runBlocking {
        File(zimDir, "wikipedia.zim").writeText("dummy")
        // "Solar Panel" only existed in ZimMockSearch, not in BundledContentSearch
        val results = manager.searchArticles("Solar Panel").first()
        assertTrue("Mock ZIM results must not appear in production search", results.none { it.title == "Solar Panel" })
    }

    @Test
    fun `downloadArchive refuses unimplemented ZIM download without faking progress`() = runBlocking {
        val emissions = manager.downloadArchive("https://example.com/wiki.zim", "wiki.zim").toList()
        assertEquals(listOf(-1f), emissions)
        assertFalse(File(zimDir, "wiki.zim").exists())
    }

    @Test
    fun `sanitizePath rejects empty dot and traversal names`() {
        assertFalse(manager.hasArchive(""))
        assertFalse(manager.hasArchive("."))
        assertFalse(manager.hasArchive("../zim"))
        assertEquals(0L, manager.getArchiveSize(""))
        assertEquals(0L, manager.getArchiveSize("."))
        assertFalse(manager.deleteArchive(""))
        assertFalse(manager.deleteArchive("."))
    }
}
