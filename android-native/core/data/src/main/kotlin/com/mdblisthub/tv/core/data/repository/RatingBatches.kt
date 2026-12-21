package com.mdblisthub.tv.core.data.repository

import com.mdblisthub.tv.core.model.MediaType
import com.mdblisthub.tv.core.network.dto.MdbRatingDto
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import retrofit2.HttpException
import java.util.concurrent.ConcurrentHashMap

internal class RatingBatches(
    private val scope: CoroutineScope,
    private val fetch: suspend (String, MediaType, List<String>) -> Map<String, MdbRatingDto>,
) {
    private data class Group(val key: String, val type: MediaType, val paid: Boolean)
    private data class Request(val id: String, val result: CompletableDeferred<MdbRatingDto?>)

    private val pending = mutableMapOf<Group, MutableList<Request>>()
    private val permits = Semaphore(4)
    private val smallerBatches = ConcurrentHashMap.newKeySet<String>()

    suspend fun lookup(
        key: String,
        type: MediaType,
        id: String,
        paid: Boolean,
    ): MdbRatingDto? {
        val group = Group(key, type, paid)
        val result = CompletableDeferred<MdbRatingDto?>()
        synchronized(pending) {
            val requests = pending[group] ?: mutableListOf<Request>().also {
                pending[group] = it
                scope.launch {
                    delay(100)
                    val batch = synchronized(pending) { pending.remove(group).orEmpty() }
                    val chunks = batch.filter { it.result.isActive }
                        .groupBy(Request::id).values
                        .chunked(if (paid && key !in smallerBatches) 100 else 10)
                    for (chunk in chunks) launch { dispatch(group, chunk.flatten()) }
                }
            }
            requests.add(Request(id, result))
        }
        return try {
            result.await()
        } finally {
            result.cancel()
        }
    }

    private suspend fun dispatch(group: Group, requests: List<Request>) {
        permits.withPermit {
            val active = requests.filter { it.result.isActive }
            if (active.isEmpty()) return@withPermit
            val ids = active.map(Request::id).distinct()
            val result = runCatching {
                try {
                    fetch(group.key, group.type, ids)
                } catch (e: HttpException) {
                    if (ids.size <= 10 || e.code() !in listOf(400, 403)) throw e
                    smallerBatches.add(group.key)
                    ids.chunked(10).flatMap { fetch(group.key, group.type, it).entries }
                        .associate { it.toPair() }
                }
            }
            for (request in active) {
                result.fold(
                    { request.result.complete(it[request.id]) },
                    { request.result.completeExceptionally(it) },
                )
            }
        }
    }
}

/** MDBList uses provider IDs for correlation. Order is immaterial and missing IDs are valid. */
internal fun parseMdbImdbRatings(body: JsonElement): Map<String, MdbRatingDto> {
    val rows = when (body) {
        is JsonArray -> body
        is JsonObject -> (body["ratings"] ?: body["results"]) as? JsonArray
            ?: if ("id" in body) listOf(body) else error("Unexpected MDBList ratings response")
        else -> error("Unexpected MDBList ratings response")
    }
    return rows.associateNotNull { row ->
        val fields = row as? JsonObject ?: error("Unexpected MDBList ratings entry")
        val id = ((fields["id"] ?: fields["provider_id"]) as? JsonPrimitive)?.contentOrNull
            ?: error("Missing provider ID in MDBList ratings entry")
        val value = ((fields["rating"] ?: fields["provider_rating"]) as? JsonPrimitive)
            ?.doubleOrNull?.takeIf { it > 0 && it <= 10 }
        if (value == null) null else id to MdbRatingDto(source = "imdb", value = value)
    }
}

private inline fun <T, K, V> Iterable<T>.associateNotNull(transform: (T) -> Pair<K, V>?): Map<K, V> =
    buildMap { for (item in this@associateNotNull) transform(item)?.let { put(it.first, it.second) } }
