package com.nomad.android.data.maps

import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.tan
import kotlin.math.cos

object TileCalculator {

    data class TileCoord(val x: Int, val y: Int, val z: Int)

    fun latLngToTile(lat: Double, lng: Double, zoom: Int): Pair<Int, Int> {
        val clampedLat = lat.coerceIn(-85.0511, 85.0511)
        require(zoom in 0..MAX_ZOOM) { "zoom must be within 0..$MAX_ZOOM" }
        val n = 2.0.pow(zoom.toDouble())
        val x = floor((lng + 180.0) / 360.0 * n).toInt().coerceIn(0, n.toInt() - 1)
        val latRad = Math.toRadians(clampedLat)
        val y = floor((1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / Math.PI) / 2.0 * n).toInt()
            .coerceIn(0, n.toInt() - 1)
        return x to y
    }

    const val MAX_ZOOM = 22

    /** Hard upper bound on tiles for a single region download. */
    const val MAX_TILES_PER_REGION = 50_000L

    private fun requireZoomRange(minZoom: Int, maxZoom: Int) {
        require(minZoom in 0..MAX_ZOOM && maxZoom in 0..MAX_ZOOM) {
            "Zoom must be within 0..$MAX_ZOOM (got $minZoom..$maxZoom)"
        }
        require(minZoom <= maxZoom) { "minZoom must be <= maxZoom" }
    }

    private fun xyRange(north: Double, south: Double, east: Double, west: Double, z: Int): List<Int> {
        val (minX, minY) = latLngToTile(north, west, z)
        val (maxX, maxY) = latLngToTile(south, east, z)
        return listOf(minOf(minX, maxX), maxOf(minX, maxX), minOf(minY, maxY), maxOf(minY, maxY))
    }

    /** Analytic tile count (no allocation). */
    fun countTiles(
        north: Double,
        south: Double,
        east: Double,
        west: Double,
        minZoom: Int,
        maxZoom: Int
    ): Long {
        requireZoomRange(minZoom, maxZoom)
        var total = 0L
        for (z in minZoom..maxZoom) {
            val (x0, x1, y0, y1) = xyRange(north, south, east, west, z)
            total += (x1 - x0 + 1).toLong() * (y1 - y0 + 1).toLong()
        }
        return total
    }

    /** Lazily enumerates tiles; throws if the region exceeds [MAX_TILES_PER_REGION]. */
    fun getTilesForBounds(
        north: Double,
        south: Double,
        east: Double,
        west: Double,
        minZoom: Int,
        maxZoom: Int
    ): Sequence<TileCoord> {
        val count = countTiles(north, south, east, west, minZoom, maxZoom)
        require(count <= MAX_TILES_PER_REGION) {
            "Region too large: $count tiles (max $MAX_TILES_PER_REGION)"
        }
        return sequence {
            for (z in minZoom..maxZoom) {
                val (x0, x1, y0, y1) = xyRange(north, south, east, west, z)
                for (x in x0..x1) {
                    for (y in y0..y1) {
                        yield(TileCoord(x, y, z))
                    }
                }
            }
        }
    }

    fun estimateSizeBytes(tileCount: Long, avgTileBytes: Int = 15_000): Long {
        return tileCount * avgTileBytes
    }

    fun tileUrl(template: String, x: Int, y: Int, z: Int): String =
        template.replace("{z}", z.toString()).replace("{x}", x.toString()).replace("{y}", y.toString())
}
