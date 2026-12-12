package com.nomad.android.data.maps

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * In-process OkHttp interceptor for MapLibre that serves downloaded MBTiles from
 * [OfflineTileManager] under [OFFLINE_TILE_URL_TEMPLATE] without requiring cleartext
 * HTTP or opening any network sockets.
 *
 * When [isOnlineAllowed] returns `false`, all external requests are blocked so the map
 * stays strictly offline-first until the user explicitly opts in to online tiles.
 */
class OfflineTileInterceptor(
    private val offlineTileManager: OfflineTileManager,
    private val isOnlineAllowed: () -> Boolean = { false }
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url

        if (url.host == OFFLINE_HOST) {
            val segments = url.pathSegments
            // Expected: ["tiles", "{z}", "{x}", "{y}.png"]
            if (segments.size == 4 && segments[0] == "tiles") {
                val z = segments[1].toIntOrNull()
                val x = segments[2].toIntOrNull()
                val y = segments[3].removeSuffix(".png").toIntOrNull()
                if (z != null && x != null && y != null && z in 0..TileCalculator.MAX_ZOOM) {
                    val bytes = offlineTileManager.getTile(z, x, y)
                    if (bytes != null) {
                        return Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(bytes.toResponseBody(PNG_MEDIA_TYPE))
                            .build()
                    }
                    return Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(204)
                        .message("No Content")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                }
            }
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(404)
                .message("Not Found")
                .body(ByteArray(0).toResponseBody(null))
                .build()
        }

        if (!isOnlineAllowed()) {
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("Offline mode: online tiles disabled")
                .body(ByteArray(0).toResponseBody(null))
                .build()
        }

        return chain.proceed(request)
    }

    companion object {
        const val OFFLINE_HOST = "offline.nomad.local"
        const val OFFLINE_TILE_URL_TEMPLATE = "https://$OFFLINE_HOST/tiles/{z}/{x}/{y}.png"
        private val PNG_MEDIA_TYPE = "image/png".toMediaType()
    }
}
