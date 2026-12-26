package com.mdblisthub.tv.ui.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Test

class WarmupQueueTest {
    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
    private val started = mutableListOf<String>()
    private val finished = mutableListOf<String>()
    private val gates = mutableMapOf<String, CompletableDeferred<Unit>>()

    private fun WarmupQueue.add(key: String, priority: WarmupPriority) = submit(key, priority) {
        started += key
        gates.getOrPut(key) { CompletableDeferred() }.await()
        finished += key
    }

    private fun finish(key: String) = gates.getValue(key).complete(Unit)

    @Test
    fun `what the next press can reach jumps ahead, and running work is left alone`() {
        val queue = WarmupQueue(scope, capacity = 10) { 1 }
        queue.add("ahead", WarmupPriority.AHEAD)
        queue.add("visible", WarmupPriority.VISIBLE)
        queue.add("reachable", WarmupPriority.REACHABLE)
        assertEquals(listOf("ahead"), started)

        finish("ahead")
        assertEquals(listOf("ahead"), finished)
        finish("reachable")
        finish("visible")
        assertEquals(listOf("ahead", "reachable", "visible"), started)
    }

    @Test
    fun `newest goes first and the oldest is dropped when full`() {
        val queue = WarmupQueue(scope, capacity = 2) { 1 }
        queue.add("running", WarmupPriority.VISIBLE)
        listOf("a", "b", "c").forEach { queue.add(it, WarmupPriority.VISIBLE) }
        listOf("running", "c", "b").forEach(::finish)
        assertEquals(listOf("running", "c", "b"), started)
    }

    @Test
    fun `asking again only ever raises a waiting job`() {
        val queue = WarmupQueue(scope, capacity = 10) { 1 }
        queue.add("running", WarmupPriority.VISIBLE)
        queue.add("a", WarmupPriority.VISIBLE)
        queue.add("b", WarmupPriority.VISIBLE)
        queue.add("a", WarmupPriority.REACHABLE)
        queue.add("a", WarmupPriority.AHEAD)
        listOf("running", "a", "b").forEach(::finish)
        assertEquals(listOf("running", "a", "b"), started)
    }

    @Test
    fun `a title never runs twice at once`() {
        val queue = WarmupQueue(scope, capacity = 10) { 2 }
        queue.add("a", WarmupPriority.VISIBLE)
        queue.add("a", WarmupPriority.VISIBLE)
        queue.add("a", WarmupPriority.REACHABLE)
        assertEquals(listOf("a"), started)

        finish("a")
        assertEquals(listOf("a", "a"), started)
    }
}
