package com.nomad.android.data.maps

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class OfflineRegion(
    val id: String,
    val name: String,
    val north: Double,
    val south: Double,
    val east: Double,
    val west: Double,
    val minZoom: Int,
    val maxZoom: Int,
    val tileCount: Int,
    val sizeBytes: Long,
    val downloadedAt: Long
)

data class DownloadProgress(
    val downloaded: Int,
    val total: Int,
    val bytesDownloaded: Long,
    val estimatedTotalBytes: Long,
    val isComplete: Boolean,
    val error: String? = null
)

class OfflineTileManager(
    private val tilesDir: File,
    private val tileCalculator: TileCalculator = TileCalculator,
    private val httpClient: OkHttpClient = OkHttpClient(),
    /** Tile server URL template with {z}/{x}/{y}. Must be HTTPS. Respect the server's usage policy. */
    private val tileUrlTemplate: String = DEFAULT_TILE_URL_TEMPLATE,
    private val userAgent: String = DEFAULT_USER_AGENT,
    /** Minimum delay between tile requests (rate limit). */
    private val requestDelayMs: Long = DEFAULT_REQUEST_DELAY_MS,
    private val maxRetries: Int = MAX_RETRIES
) {
    private val lock = ReentrantLock()
    private val pinnedDatabases = mutableSetOf<String>()
    // Access-order LRU. Eviction is done manually in evictIfNeeded() (caller holds
    // [lock]) so that a pinned eldest entry never blocks eviction of other handles.
    private val databases = LinkedHashMap<String, MBTilesDatabase>(8, 0.75f, true)

    private fun evictIfNeeded() {
        if (databases.size <= MAX_OPEN_DATABASES) return
        val it = databases.entries.iterator()
        while (databases.size > MAX_OPEN_DATABASES && it.hasNext()) {
            val e = it.next()
            if (e.key in pinnedDatabases) continue
            e.value.close()
            it.remove()
        }
    }

    private fun isValidRegionId(id: String) = REGION_ID_REGEX.matches(id)

    // Bounded access-order LRU index mapping tile keys ("z/x/y") to their region ID.
    // Populated during downloadRegion() / getTile() and cleared on deleteRegion()/closeAll().
    // Eliminates the linear scan of up to MAX_OPEN_DATABASES databases on every
    // getTile() call while bounding memory usage.
    private val tileRegionIndex = object : LinkedHashMap<String, String>(1024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > MAX_TILE_INDEX_ENTRIES
        }
    }

    init {
        tilesDir.mkdirs()
    }

    private fun getOrOpenDatabase(regionId: String): MBTilesDatabase? {
        if (!isValidRegionId(regionId)) return null
        return lock.withLock {
            databases[regionId] ?: run {
                val dbFile = File(tilesDir, "$regionId.mbtiles")
                if (!dbFile.exists()) {
                    null
                } else {
                    val newDb = MBTilesDatabase(dbFile.absolutePath)
                    newDb.open()
                    databases[regionId] = newDb
                    evictIfNeeded()
                    newDb
                }
            }
        }
    }

    fun createRegion(
        name: String,
        north: Double,
        south: Double,
        east: Double,
        west: Double,
        minZoom: Int,
        maxZoom: Int
    ): String {
        val id = UUID.randomUUID().toString().take(8)
        val dbFile = File(tilesDir, "$id.mbtiles")
        val db = MBTilesDatabase(dbFile.absolutePath)
        db.open()
        db.setMetadata("name", name)
        db.setMetadata("bounds", "$west,$south,$east,$north")
        db.setMetadata("minzoom", minZoom.toString())
        db.setMetadata("maxzoom", maxZoom.toString())
        db.setMetadata("id", id)
        db.setMetadata("created", System.currentTimeMillis().toString())
        lock.withLock { databases[id] = db; evictIfNeeded() }
        return id
    }

    fun downloadRegion(
        regionId: String,
        north: Double,
        south: Double,
        east: Double,
        west: Double,
        minZoom: Int,
        maxZoom: Int
    ): Flow<DownloadProgress> = flow {
        val db = getOrOpenDatabase(regionId)
        if (db == null) {
            emit(DownloadProgress(0, 0, 0, 0, false, "Region not found"))
            return@flow
        }

        lock.withLock { pinnedDatabases.add(regionId) }
        try {
            val total: Long
            val tiles: Sequence<TileCalculator.TileCoord>
            try {
                total = tileCalculator.countTiles(north, south, east, west, minZoom, maxZoom)
                if (total > TileCalculator.MAX_TILES_PER_REGION) {
                    emit(DownloadProgress(0, 0, 0, 0, false, "Region too large: $total tiles (max ${TileCalculator.MAX_TILES_PER_REGION})"))
                    return@flow
                }
                tiles = tileCalculator.getTilesForBounds(north, south, east, west, minZoom, maxZoom)
            } catch (e: IllegalArgumentException) {
                emit(DownloadProgress(0, 0, 0, 0, false, e.message ?: "Invalid region"))
                return@flow
            }
            if (!tileUrlTemplate.startsWith("https://")) {
                emit(DownloadProgress(0, 0, 0, 0, false, "Tile server URL must use HTTPS"))
                return@flow
            }
            val totalInt = total.toInt()
            var downloaded = 0
            var bytesDownloaded = 0L
            var failed = 0
            val estimated = tileCalculator.estimateSizeBytes(total)

            emit(DownloadProgress(0, totalInt, 0, estimated, false))

            // Batched inserts: each flush is one self-contained transaction inside
            // MBTilesDatabase (SQLite transactions are thread-bound; coroutines may hop threads).
            val pending = ArrayList<Pair<TileCalculator.TileCoord, ByteArray>>()
            fun flush() {
                if (pending.isEmpty()) return
                db.insertTiles(pending)
                lock.withLock { pending.forEach { (c, _) -> tileRegionIndex["${c.z}/${c.x}/${c.y}"] = regionId } }
                pending.clear()
            }
            var rateLimitedUntilFail = 0

            for (tile in tiles) {
                currentCoroutineContext().ensureActive()
                val existingSize = db.getTileSize(tile.z, tile.x, tile.y)
                if (existingSize != null) {
                    downloaded++
                    bytesDownloaded += existingSize
                    if (downloaded % 25 == 0) emit(DownloadProgress(downloaded, totalInt, bytesDownloaded, estimated, false))
                    continue
                }

                try {
                    val bytes = fetchTile(tile)
                    if (bytes != null) {
                        pending.add(tile to bytes)
                        bytesDownloaded += bytes.size
                        downloaded++
                        rateLimitedUntilFail = 0
                    } else {
                        failed++
                        rateLimitedUntilFail++
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed++
                    rateLimitedUntilFail++
                    Log.w(TAG, "Failed to download tile ${tile.z}/${tile.x}/${tile.y}", e)
                }

                if (pending.size >= BATCH_SIZE) flush()
                emit(DownloadProgress(downloaded, totalInt, bytesDownloaded, estimated, false))

                if (rateLimitedUntilFail >= MAX_CONSECUTIVE_FAILURES) {
                    flush()
                    emit(DownloadProgress(downloaded, totalInt, bytesDownloaded, bytesDownloaded, true,
                        "Aborted: server refusing requests ($failed tiles failed)"))
                    return@flow
                }
                if (requestDelayMs > 0) delay(requestDelayMs)
            }

            flush()

            // Guard the trailing metadata writes: if deleteRegion() closes the db
            // mid-download, setMetadata would throw and abort the flow before the
            // completion emission. Swallow it so the region completes cleanly.
            try {
                db.setMetadata("tilecount", downloaded.toString())
                db.setMetadata("sizebytes", bytesDownloaded.toString())
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write final region metadata (db may have been closed)", e)
            }
            val errorMsg = if (failed > 0) "$failed of $totalInt tiles failed to download" else null
            emit(DownloadProgress(downloaded, totalInt, bytesDownloaded, bytesDownloaded, true, errorMsg))
        } finally {
            lock.withLock { pinnedDatabases.remove(regionId); evictIfNeeded() }
        }
    }.flowOn(Dispatchers.IO)

    /** Fetches one tile with exponential backoff on 429/503. Returns null on permanent failure. */
    private suspend fun fetchTile(tile: TileCalculator.TileCoord): ByteArray? {
        val url = tileCalculator.tileUrl(tileUrlTemplate, tile.x, tile.y, tile.z)
        var attempt = 0
        while (true) {
            val request = Request.Builder().url(url).header("User-Agent", userAgent).build()
            val call = httpClient.newCall(request)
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
            val handle = currentCoroutineContext()[Job]?.invokeOnCompletion { c ->
                if (c != null) call.cancel()
            }
            val retryDelay: Long
            try {
                response.use { resp ->
                    if (resp.isSuccessful) return resp.body?.bytes()
                    if ((resp.code == 429 || resp.code == 503) && attempt < maxRetries) {
                        val retryAfter = resp.header("Retry-After")?.toLongOrNull()?.times(1000)
                        retryDelay = (retryAfter ?: (1000L shl attempt)).coerceIn(0L, MAX_BACKOFF_MS)
                    } else {
                        return null
                    }
                }
            } finally {
                handle?.dispose()
            }
            attempt++
            delay(retryDelay)
        }
    }

    fun getDownloadedRegions(): List<OfflineRegion> {
        return tilesDir.listFiles { file -> file.extension == "mbtiles" }?.mapNotNull { file ->
            val db = getOrOpenDatabase(file.nameWithoutExtension) ?: return@mapNotNull null
            val name = db.getMetadata("name") ?: return@mapNotNull null
            val bounds = db.getMetadata("bounds") ?: return@mapNotNull null
            val parts = bounds.split(",")
            if (parts.size != 4) return@mapNotNull null
            OfflineRegion(
                id = db.getMetadata("id") ?: file.nameWithoutExtension,
                name = name,
                west = parts[0].toDoubleOrNull() ?: 0.0,
                south = parts[1].toDoubleOrNull() ?: 0.0,
                east = parts[2].toDoubleOrNull() ?: 0.0,
                north = parts[3].toDoubleOrNull() ?: 0.0,
                minZoom = db.getMetadata("minzoom")?.toIntOrNull() ?: 0,
                maxZoom = db.getMetadata("maxzoom")?.toIntOrNull() ?: 0,
                tileCount = db.getMetadata("tilecount")?.toIntOrNull() ?: db.getTileCount(),
                sizeBytes = db.getMetadata("sizebytes")?.toLongOrNull() ?: file.length(),
                downloadedAt = db.getMetadata("created")?.toLongOrNull() ?: 0L
            )
        } ?: emptyList()
    }

    fun getTile(z: Int, x: Int, y: Int): ByteArray? {
        val tileKey = "$z/$x/$y"
        // Fast path: index lookup → single DB query (no linear scan).
        lock.withLock {
            val regionId = tileRegionIndex[tileKey]
            if (regionId != null) {
                val db = databases[regionId]
                if (db != null) {
                    try {
                        return db.getTile(z, x, y)
                    } catch (_: Exception) {
                        // DB may have been closed by concurrent deleteRegion;
                        // fall through to linear scan.
                    }
                }
            }
        }
        // Slow path: tile not in index (pre-index regions, or index evicted).
        val dbs = lock.withLock { databases.values.toList() }
        for (db in dbs) {
            try {
                val tile = db.getTile(z, x, y)
                if (tile != null) {
                    // Populate the index on first hit so subsequent lookups
                    // of this tile take the fast path.
                    lock.withLock { tileRegionIndex[tileKey] = db.getMetadata("id") ?: return@withLock }
                    return tile
                }
            } catch (_: Exception) {
                // Database may have been closed by concurrent deleteRegion
            }
        }
        return null
    }

    fun deleteRegion(regionId: String) {
        if (!isValidRegionId(regionId)) return
        lock.withLock {
            databases[regionId]?.close()
            databases.remove(regionId)
            // Remove all index entries pointing to this region.
            tileRegionIndex.entries.removeAll { it.value == regionId }
        }
        File(tilesDir, "$regionId.mbtiles").delete()
    }

    fun hasTilesForBounds(north: Double, south: Double, east: Double, west: Double, zoom: Int): Boolean {
        val regions = getDownloadedRegions()
        return regions.any { region ->
            south >= region.south && north <= region.north &&
                west >= region.west && east <= region.east &&
                zoom in region.minZoom..region.maxZoom
        }
    }

    fun getStoredTileCount(regionId: String): Int {
        return lock.withLock { databases[regionId] }?.getTileCount() ?: 0
    }

    fun closeAll() {
        lock.withLock {
            databases.values.forEach { it.close() }
            databases.clear()
            tileRegionIndex.clear()
        }
    }

    internal fun getTileIndexSize(): Int = lock.withLock { tileRegionIndex.size }

    companion object {
        private const val TAG = "OfflineTileManager"
        private const val MAX_OPEN_DATABASES = 5
        internal const val MAX_TILE_INDEX_ENTRIES = 10_000
        private const val BATCH_SIZE = 200
        private const val MAX_RETRIES = 3
        private const val MAX_BACKOFF_MS = 60_000L
        private const val MAX_CONSECUTIVE_FAILURES = 20
        private const val DEFAULT_REQUEST_DELAY_MS = 250L
        const val DEFAULT_USER_AGENT = "NOMAD-Android/1.0 (offline survival app; user-initiated region download)"
        const val DEFAULT_TILE_URL_TEMPLATE = "https://tile.openstreetmap.org/{z}/{x}/{y}.png"
        private val REGION_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}
