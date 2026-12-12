package com.nomad.android.data.maps

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression coverage for the silent-missing-tiles bug in `downloadRegion`.
 *
 * Root cause: the downloading region's [MBTilesDatabase] handle is captured once
 * and used for the whole tile loop *outside* the manager lock. The `databases`
 * map is an access-order LRU (`MAX_OPEN_DATABASES == 5`) whose `removeEldestEntry`
 * `close()`s evicted handles. If another caller opens enough other region handles
 * mid-download, the in-use handle is evicted and closed; afterwards `insertTile`
 * is a silent no-op (`db?.compileStatement(...)` on a nulled handle) and the flow
 * still emits `isComplete = true` with zero stored tiles.
 *
 * Fix under test: pin the active region's key so `removeEldestEntry` keeps it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class OfflineTileManagerTest {

    private lateinit var context: Context
    private lateinit var tilesDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tilesDir = File(context.filesDir, "tiles").also { it.mkdirs() }
    }

    @After
    fun tearDown() {
        tilesDir.deleteRecursively()
    }

    @Test
    fun downloadRegion_pinsActiveHandle_soLruEvictionDoesNotDropTiles() = runBlocking {
        val tiles = listOf(
            TileCalculator.TileCoord(0, 0, 0),
            TileCalculator.TileCoord(0, 0, 1),
            TileCalculator.TileCoord(1, 0, 1)
        )
        val tileCalc = mock<TileCalculator>().apply {
            whenever(getTilesForBounds(any(), any(), any(), any(), any(), any())).thenReturn(tiles.asSequence())
            whenever(countTiles(any(), any(), any(), any(), any(), any())).thenReturn(3L)
            whenever(estimateSizeBytes(any(), any())).thenReturn(45_000L)
            whenever(tileUrl(any(), any(), any(), any())).thenReturn("https://example/tile")
        }

        // The mocked HTTP body is gated: downloads block until the collector has
        // triggered eviction, guaranteeing every insertTile() runs AFTER the
        // in-use handle has been (attempted to be) evicted. This removes the race
        // that `flowOn(Dispatchers.IO)` would otherwise introduce.
        val evictionGate = CountDownLatch(1)
        val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            evictionGate.await()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("ok")
                .body(byteArrayOf(1, 2, 3, 4).toResponseBody("image/png".toMediaType()))
                .build()
        }.build()

        val manager = OfflineTileManager(tilesDir, tileCalc, httpClient, requestDelayMs = 0L)

        val regionA = manager.createRegion("region-a", 1.0, 0.0, 1.0, 0.0, 0, 1)

        var triggeredEviction = false
        manager.downloadRegion(regionA, 1.0, 0.0, 1.0, 0.0, 0, 1).collect { _ ->
            if (!triggeredEviction) {
                triggeredEviction = true
                // Simulate the Manage Maps screen (or any caller) opening other
                // region handles mid-download. Five extra handles + regionA = 6 >
                // MAX_OPEN_DATABASES, so the LRU overflows; regionA is the eldest
                // entry and would be evicted + closed by the buggy build.
                repeat(5) { i ->
                    manager.createRegion("filler-$i", 1.0, 0.0, 1.0, 0.0, 0, 1)
                }
                evictionGate.countDown()
            }
        }

        // Buggy build: regionA's handle was closed mid-download, so every
        // insertTile was a silent no-op -> 0 stored tiles. Fixed build: the
        // handle is pinned and all 3 tiles land.
        assertEquals(3, manager.getStoredTileCount(regionA))
    }

    @Test
    fun downloadRegion_rethrowsCancellationException() = runBlocking {
        val tiles = (0 until 50).map { TileCalculator.TileCoord(it, 0, 10) }
        val tileCalc = mock<TileCalculator>().apply {
            whenever(getTilesForBounds(any(), any(), any(), any(), any(), any())).thenReturn(tiles.asSequence())
            whenever(countTiles(any(), any(), any(), any(), any(), any())).thenReturn(tiles.size.toLong())
            whenever(estimateSizeBytes(any(), any())).thenReturn(100_000L)
            whenever(tileUrl(any(), any(), any(), any())).thenReturn("https://example/tile")
        }
        val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("ok")
                .body(byteArrayOf(1, 2, 3).toResponseBody("image/png".toMediaType()))
                .build()
        }.build()

        val manager = OfflineTileManager(tilesDir, tileCalc, httpClient, requestDelayMs = 0L)
        val region = manager.createRegion("cancel-test", 1.0, 0.0, 1.0, 0.0, 0, 1)

        var sawCancel = false
        val job = launch {
            try {
                manager.downloadRegion(region, 1.0, 0.0, 1.0, 0.0, 0, 1).collect { progress ->
                    if (progress.downloaded >= 1) {
                        cancel("user cancelled")
                    }
                }
            } catch (e: CancellationException) {
                sawCancel = true
                throw e
            }
        }
        job.join()
        assertTrue("downloadRegion must propagate CancellationException", sawCancel)
    }

    @Test
    fun downloadRegion_retriesOn429WithRetryAfterZero() = runBlocking {
        val tiles = listOf(TileCalculator.TileCoord(0, 0, 0))
        val tileCalc = mock<TileCalculator>().apply {
            whenever(getTilesForBounds(any(), any(), any(), any(), any(), any())).thenReturn(tiles.asSequence())
            whenever(countTiles(any(), any(), any(), any(), any(), any())).thenReturn(1L)
            whenever(estimateSizeBytes(any(), any())).thenReturn(15_000L)
            whenever(tileUrl(any(), any(), any(), any())).thenReturn("https://example/tile")
        }
        val attempts = AtomicInteger(0)
        val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val n = attempts.incrementAndGet()
            if (n == 1) {
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(429)
                    .header("Retry-After", "0")
                    .message("Too Many Requests")
                    .body(ByteArray(0).toResponseBody(null))
                    .build()
            } else {
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(byteArrayOf(9, 8, 7).toResponseBody("image/png".toMediaType()))
                    .build()
            }
        }.build()

        val manager = OfflineTileManager(tilesDir, tileCalc, httpClient, requestDelayMs = 0L)
        val region = manager.createRegion("retry-test", 1.0, 0.0, 1.0, 0.0, 0, 0)
        val emissions = manager.downloadRegion(region, 1.0, 0.0, 1.0, 0.0, 0, 0).toList()

        assertEquals(2, attempts.get())
        assertTrue(emissions.last().isComplete)
        assertNull(emissions.last().error)
        assertEquals(1, manager.getStoredTileCount(region))
    }

    @Test
    fun regionId_pathTraversalIsRejected() = runBlocking {
        val manager = OfflineTileManager(tilesDir, requestDelayMs = 0L)
        val outsideFile = File(tilesDir.parentFile, "escape.mbtiles").apply { writeText("keep") }
        try {
            manager.deleteRegion("../escape")
            assertTrue("deleteRegion must not delete outside tilesDir", outsideFile.exists())

            val emissions = manager.downloadRegion("../escape", 1.0, 0.0, 1.0, 0.0, 0, 0).toList()
            assertEquals("Region not found", emissions.single().error)
        } finally {
            outsideFile.delete()
        }
    }

    @Test
    fun mbTilesDatabase_reopenAndGetTileSize() {
        val dbFile = File(tilesDir, "reopen.mbtiles")
        val db = MBTilesDatabase(dbFile.absolutePath)
        db.open()
        db.open() // Must close previous handle cleanly without leaking
        db.insertTile(2, 1, 1, byteArrayOf(1, 2, 3, 4, 5))
        assertEquals(5L, db.getTileSize(2, 1, 1))
        assertNull(db.getTileSize(2, 0, 0))
        db.close()
    }

    @Test
    fun offlineTileInterceptor_servesLocalTilesAndBlocksOnlineByDefault() {
        val manager = OfflineTileManager(tilesDir, requestDelayMs = 0L)
        val regionId = manager.createRegion("local", 1.0, 0.0, 1.0, 0.0, 0, 1)
        val dbFile = File(tilesDir, "$regionId.mbtiles")
        val payload = byteArrayOf(10, 20, 30, 40)
        // Insert directly and verify getTile via interceptor
        val db = MBTilesDatabase(dbFile.absolutePath)
        db.open()
        db.insertTile(1, 0, 0, payload)
        db.close()
        manager.closeAll()
        // Re-open via getDownloadedRegions so OfflineTileManager knows the DB
        manager.getDownloadedRegions()

        var onlineAllowed = false
        val client = OkHttpClient.Builder()
            .addInterceptor(OfflineTileInterceptor(manager) { onlineAllowed })
            .addInterceptor { chain ->
                // Mock upstream for when onlineAllowed == true
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(byteArrayOf(99).toResponseBody("image/png".toMediaType()))
                    .build()
            }
            .build()

        // 1. Existing offline tile -> 200 with payload
        val hitResp = client.newCall(
            Request.Builder().url("https://offline.nomad.local/tiles/1/0/0.png").build()
        ).execute()
        assertEquals(200, hitResp.code)
        assertArrayEquals(payload, hitResp.body?.bytes())

        // 2. Missing offline tile -> 204
        val missResp = client.newCall(
            Request.Builder().url("https://offline.nomad.local/tiles/1/1/1.png").build()
        ).execute()
        assertEquals(204, missResp.code)

        // 3. External tile while offline -> 503 blocked
        val blockedResp = client.newCall(
            Request.Builder().url("https://tile.openstreetmap.org/1/0/0.png").build()
        ).execute()
        assertEquals(503, blockedResp.code)

        // 4. External tile after explicit opt-in -> allowed
        onlineAllowed = true
        val allowedResp = client.newCall(
            Request.Builder().url("https://tile.openstreetmap.org/1/0/0.png").build()
        ).execute()
        assertEquals(200, allowedResp.code)
        assertArrayEquals(byteArrayOf(99), allowedResp.body?.bytes())
    }
}
