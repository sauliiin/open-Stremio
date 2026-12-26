package com.mdblisthub.tv.core.data

import com.mdblisthub.tv.core.model.MediaType
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class MetadataPrefetcherTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val started = CopyOnWriteArrayList<Int>()
    private val finished = CopyOnWriteArrayList<Int>()

    @After
    fun tearDown() = scope.cancel()

    private suspend fun until(condition: () -> Boolean) =
        withTimeout(5_000) { while (!condition()) delay(5) }

    @Test
    fun `cards swept past are never fetched`() = runBlocking {
        val prefetcher = MetadataPrefetcher(scope, 200) { _, id -> started += id; Result.success(Unit) }
        (1..5).forEach { prefetcher.prefetch(MediaType.MOVIE, it) }
        until { started.isNotEmpty() }
        delay(300)
        assertEquals(listOf(5), started.toList())
    }

    @Test
    fun `moving on does not abandon a fetch already under way`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val prefetcher = MetadataPrefetcher(scope, 10) { _, id ->
            started += id
            if (id == 1) gate.await()
            finished += id
            Result.success(Unit)
        }
        prefetcher.prefetch(MediaType.MOVIE, 1)
        until { 1 in started }
        prefetcher.prefetch(MediaType.MOVIE, 2)
        until { 2 in finished }
        gate.complete(Unit)
        until { 1 in finished }
    }

    @Test
    fun `a failed fetch is tried again on the next visit`() = runBlocking {
        val prefetcher = MetadataPrefetcher(scope, 10) { _, id ->
            started += id
            Result.failure(IllegalStateException())
        }
        prefetcher.prefetch(MediaType.MOVIE, 1)
        until { started.size == 1 }
        delay(100)
        prefetcher.prefetch(MediaType.MOVIE, 1)
        until { started.size == 2 }
    }
}
