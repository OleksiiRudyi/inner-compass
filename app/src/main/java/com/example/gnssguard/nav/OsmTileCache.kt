package com.example.gnssguard.nav

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * OpenStreetMap raster tiles for the "I'm here" mini map: memory LRU + disk cache in cacheDir,
 * fetched over the mobile data connection (no map library dependency).
 * Light personal use only, per the OSM tile usage policy (identifying User-Agent, cached tiles).
 */
class OsmTileCache(context: Context, private val onTileLoaded: () -> Unit) {

    private val diskDir = File(context.cacheDir, "osm_tiles")
    private val memory = object : LruCache<String, Bitmap>(MEMORY_TILES) {}
    private val pending = HashSet<String>()
    private val failedAt = HashMap<String, Long>()
    private val decodeOptions = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
    private val executor = Executors.newFixedThreadPool(2)

    /** Returns the tile if cached in memory, otherwise null and starts loading it. */
    fun get(z: Int, x: Int, y: Int): Bitmap? {
        val n = 1 shl z
        if (y < 0 || y >= n) return null
        val wx = ((x % n) + n) % n
        val key = "$z/$wx/$y"
        memory.get(key)?.let { return it }
        synchronized(pending) {
            // Back off after a failure so an offline phone does not retry on every redraw.
            val failed = failedAt[key]
            if (failed != null && System.currentTimeMillis() - failed < RETRY_AFTER_MS) return null
            if (!pending.add(key)) return null
        }
        // The view can still draw once after the map was closed.
        if (executor.isShutdown) return null
        executor.execute {
            // Throwable: running out of memory must cost one tile, not the app.
            val bitmap = try { load(z, wx, y) } catch (e: Throwable) { null }
            synchronized(pending) {
                pending.remove(key)
                if (bitmap == null) failedAt[key] = System.currentTimeMillis() else failedAt.remove(key)
            }
            if (bitmap != null) {
                memory.put(key, bitmap)
                onTileLoaded()
            }
        }
        return null
    }

    /** The tile if it is already in memory; never starts a download. */
    fun peek(z: Int, x: Int, y: Int): Bitmap? {
        val n = 1 shl z
        return if (y < 0 || y >= n) null else memory.get("$z/${((x % n) + n) % n}/$y")
    }

    private fun load(z: Int, x: Int, y: Int): Bitmap? {
        val file = File(diskDir, "$z/$x/$y.png")
        if (file.exists() && System.currentTimeMillis() - file.lastModified() < MAX_AGE_MS) {
            BitmapFactory.decodeFile(file.path, decodeOptions)?.let { return it }
        }
        return try {
            val conn = URL("https://tile.openstreetmap.org/$z/$x/$y.png").openConnection() as HttpURLConnection
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
        } catch (e: Exception) {
            // Offline: fall back to an old cached copy if there is one.
            if (file.exists()) BitmapFactory.decodeFile(file.path, decodeOptions) else null
        }
    }

    fun shutdown() = executor.shutdownNow()

    companion object {
        /** At 128 KB each (RGB_565) this is 16 MB. */
        const val MEMORY_TILES = 128
        private const val RETRY_AFTER_MS = 10_000L
        private const val MAX_AGE_MS = 30L * 24 * 3600 * 1000
        private const val USER_AGENT = "GNSSGuard/0.4 (personal Android test app)"
    }
}
