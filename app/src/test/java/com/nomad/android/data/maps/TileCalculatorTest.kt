package com.nomad.android.data.maps

import org.junit.Assert.*
import org.junit.Test

class TileCalculatorTest {

    @Test
    fun latLngToTile_at_zoom_0_returns_0_0() {
        val (x, y) = TileCalculator.latLngToTile(0.0, 0.0, 0)
        assertEquals(0, x)
        assertEquals(0, y)
    }

    @Test
    fun latLngToTile_at_zoom_1_for_known_location() {
        val (x, y) = TileCalculator.latLngToTile(48.8566, 2.3522, 1)
        assertEquals(1, x)
        assertEquals(0, y)
    }

    @Test
    fun latLngToTile_equator_prime_meridian_zoom_2() {
        val (x, y) = TileCalculator.latLngToTile(0.0, 0.0, 2)
        assertEquals(2, x)
        assertEquals(2, y)
    }

    @Test
    fun getTilesForBounds_returns_correct_count_for_small_area() {
        val tiles = TileCalculator.getTilesForBounds(
            north = 48.87,
            south = 48.85,
            east = 2.36,
            west = 2.34,
            minZoom = 14,
            maxZoom = 14
        ).toList()
        assertFalse(tiles.isEmpty())
        assertTrue(tiles.size > 1)
    }

    @Test
    fun getTilesForBounds_across_zoom_levels_increases_tile_count() {
        val tilesZ14 = TileCalculator.getTilesForBounds(
            north = 48.87, south = 48.85, east = 2.36, west = 2.34,
            minZoom = 14, maxZoom = 14
        ).toList()
        val tilesZ14to15 = TileCalculator.getTilesForBounds(
            north = 48.87, south = 48.85, east = 2.36, west = 2.34,
            minZoom = 14, maxZoom = 15
        ).toList()
        assertTrue(tilesZ14to15.size > tilesZ14.size)
    }

    @Test
    fun countTiles_matches_lazy_sequence_without_allocating() {
        val count = TileCalculator.countTiles(
            north = 48.87, south = 48.85, east = 2.36, west = 2.34,
            minZoom = 12, maxZoom = 14
        )
        val materialized = TileCalculator.getTilesForBounds(
            north = 48.87, south = 48.85, east = 2.36, west = 2.34,
            minZoom = 12, maxZoom = 14
        ).toList()
        assertEquals(materialized.size.toLong(), count)
    }

    @Test(expected = IllegalArgumentException::class)
    fun getTilesForBounds_rejects_region_exceeding_hard_cap() {
        // Whole world at zoom 10 = 1,048,576 tiles >> MAX_TILES_PER_REGION (50,000)
        TileCalculator.getTilesForBounds(
            north = 85.0, south = -85.0, east = 180.0, west = -180.0,
            minZoom = 10, maxZoom = 10
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun latLngToTile_rejects_zoom_above_22() {
        TileCalculator.latLngToTile(0.0, 0.0, 23)
    }

    @Test(expected = IllegalArgumentException::class)
    fun latLngToTile_rejects_negative_zoom() {
        TileCalculator.latLngToTile(0.0, 0.0, -1)
    }

    @Test(expected = IllegalArgumentException::class)
    fun countTiles_rejects_minZoom_greater_than_maxZoom() {
        TileCalculator.countTiles(48.87, 48.85, 2.36, 2.34, 15, 12)
    }

    @Test
    fun tileUrl_substitutes_template_placeholders() {
        assertEquals(
            "https://tiles.example.com/12/2048/1400.png",
            TileCalculator.tileUrl("https://tiles.example.com/{z}/{x}/{y}.png", 2048, 1400, 12)
        )
    }

    @Test
    fun estimateSizeBytes_is_reasonable() {
        val size = TileCalculator.estimateSizeBytes(100L)
        assertEquals(100 * 15_000L, size)
    }

    @Test
    fun latLngToTile_clamps_latitude_at_85_degrees() {
        val (_, y1) = TileCalculator.latLngToTile(89.0, 0.0, 10)
        val (_, y2) = TileCalculator.latLngToTile(85.0511, 0.0, 10)
        assertEquals(y1, y2)
    }
}
