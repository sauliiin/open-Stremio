package com.mdblisthub.tv

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import java.io.File

internal const val ARTWORK_MAX_BYTES = 1024L * 1024 * 1024
internal const val ARTWORK_STORAGE_RESERVE = 512L * 1024 * 1024

internal fun artworkDiskBytes(usable: Long): Long =
    minOf(ARTWORK_MAX_BYTES, usable / 8, (usable - ARTWORK_STORAGE_RESERVE).coerceAtLeast(0))

internal class ArtworkBudget(context: Context) {
    private val storage = context.cacheDir
    private val lowRam = context.getSystemService(ActivityManager::class.java).isLowRamDevice
    @Volatile private var constrainedUntil = 0L
    @Volatile var playing = false
    @Volatile private var checkedAt = -5_000L
    @Volatile private var writable = false

    val warmConcurrency: Int
        get() = when {
            playing -> 0
            constrained -> 4
            else -> 12
        }

    /** Low on memory, or dropping frames: warm less, and decode nothing early. */
    val constrained: Boolean
        get() = lowRam || SystemClock.elapsedRealtime() < constrainedUntil

    fun reduceWarmup() {
        constrainedUntil = SystemClock.elapsedRealtime() + 10_000
    }

    fun canWrite(cacheSize: () -> Long): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - checkedAt < 5_000) return writable

        return synchronized(this) {
            if (now - checkedAt >= 5_000) {
                val usable = storage.usableSpace
                // Cached art is reclaimable. Count it in the budget so an
                // already-full cache can still rotate entries through Coil's LRU.
                val occupied = if (usable > ARTWORK_STORAGE_RESERVE) cacheSize() else 0L
                writable = usable > ARTWORK_STORAGE_RESERVE &&
                    artworkDiskBytes(usable + occupied) >= occupied
                checkedAt = now
            }
            writable
        }
    }

    fun diskBytes(directory: File): Long {
        val usable = directory.parentFile?.usableSpace ?: storage.usableSpace
        return artworkDiskBytes(usable)
    }
}
