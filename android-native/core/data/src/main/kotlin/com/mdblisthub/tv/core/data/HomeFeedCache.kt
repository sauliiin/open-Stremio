package com.mdblisthub.tv.core.data

import com.mdblisthub.tv.core.model.MdblistHomeFeedItem
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The account rows as they were last seen, so that they are on screen from
 * the first frame of a launch like the lists are, not seconds later when the
 * network answers.
 *
 * One small file, rewritten whole. Losing it costs one slower launch, so
 * every failure here is silent.
 */
internal class HomeFeedCache(private val file: File) {

    /** What was stored for [owner], or null when there is nothing or it is somebody else's. */
    @Synchronized
    fun read(owner: String): Map<String, List<MdblistHomeFeedItem>>? = runCatching {
        json.decodeFromString<Stored>(file.readText())
            .takeIf { it.owner == fingerprint(owner) }
            ?.items
    }.getOrNull()

    @Synchronized
    fun write(owner: String, items: Map<String, List<MdblistHomeFeedItem>>) {
        runCatching {
            // Through a second file, so a power cut leaves the old rows
            // rather than half of the new ones.
            val pending = File(file.path + ".tmp")
            pending.writeText(json.encodeToString(Stored(fingerprint(owner), items)))
            pending.renameTo(file)
        }
    }

    @Synchronized
    fun clear() {
        file.delete()
    }

    @Serializable
    private data class Stored(
        val owner: String,
        val items: Map<String, List<MdblistHomeFeedItem>>,
    )

    private companion object {
        val json = Json { ignoreUnknownKeys = true }

        /** The owner contains the account's API key, which has no business in a cache file. */
        fun fingerprint(owner: String): String = MessageDigest.getInstance("SHA-256")
            .digest(owner.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
