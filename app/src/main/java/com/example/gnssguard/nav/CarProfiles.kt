package com.example.gnssguard.nav

import android.content.Context
import android.net.Uri
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The chosen car. The built-in one until the user opens a profile file, which is then copied into the app. Main thread. */
object CarProfiles {
    private const val BUILT_IN = "cars/honda_accord_2011.json"
    private const val MAX_BYTES = 64 * 1024

    private val _current = MutableStateFlow<CarProfile?>(null)
    val current: StateFlow<CarProfile?> = _current.asStateFlow()

    fun get(context: Context): CarProfile = _current.value ?: load(context).also { _current.value = it }

    private fun load(context: Context): CarProfile {
        val saved = saved(context)
        // The file was checked when it was opened, so a failure here means it is damaged.
        if (saved.exists()) runCatching { return CarProfile.parse(saved.readText()) }
            .onFailure { android.util.Log.w("GnssGuard", "saved car profile is damaged, using the built-in one", it) }
        return builtIn(context)
    }

    /** Checks and saves the file. Returns what is wrong with it, or null. */
    fun open(context: Context, uri: Uri): String? = try {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readNBytesCompat(MAX_BYTES + 1) }
            ?: throw IllegalArgumentException("the file cannot be read")
        require(bytes.size <= MAX_BYTES) { "the file is too big for a car profile" }
        val text = String(bytes, Charsets.UTF_8)
        val profile = CarProfile.parse(text)
        saved(context).writeText(text)
        _current.value = profile
        null
    } catch (e: Exception) {
        e.message ?: "the file cannot be read"
    }

    fun useBuiltIn(context: Context) {
        saved(context).delete()
        _current.value = builtIn(context)
    }

    private fun builtIn(context: Context) = CarProfile.parse(context.assets.open(BUILT_IN).bufferedReader().use { it.readText() })

    private fun saved(context: Context) = File(context.applicationContext.filesDir, "car_profile.json")

    /** InputStream.readNBytes needs Android 13. */
    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < limit) {
            val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
}
