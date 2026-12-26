package com.mdblisthub.tv.ui.home

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** How soon a warm-up is likely to be needed; earlier entries run first. */
internal enum class WarmupPriority { REACHABLE, VISIBLE, AHEAD }

/**
 * Work to have done before the viewer gets there, most urgent first.
 *
 * Moving focus only ever reorders what is still waiting. A job that has
 * started always finishes: its bytes are mostly paid for, and what it leaves
 * in the cache is just as useful when the viewer turns back.
 *
 * One job per key at a time, so a title is never downloaded twice at once; a
 * more urgent request for a title already running waits for that run to end.
 *
 * Within one priority the newest request goes first, since it describes where
 * the viewer is now. Past [capacity] the least urgent, oldest one is dropped,
 * so a long sweep does not leave a backlog of cards long gone.
 *
 * Main thread only. [limit] is how many jobs may be running for one of that
 * priority to start; it is asked again each time, and [resume] picks the work
 * back up after it has been zero.
 */
internal class WarmupQueue(
    private val scope: CoroutineScope,
    private val capacity: Int,
    private val limit: (WarmupPriority) -> Int,
) {
    private class Entry(val key: String, val priority: WarmupPriority, val order: Long, val work: suspend () -> Unit)

    private val waiting = HashMap<String, Entry>()
    private val running = HashMap<String, WarmupPriority>()
    private var order = 0L

    fun submit(key: String, priority: WarmupPriority, work: suspend () -> Unit) {
        if (running[key]?.let { it <= priority } == true) return
        if (waiting[key]?.let { it.priority < priority } == true) return
        waiting[key] = Entry(key, priority, order++, work)
        if (waiting.size > capacity) {
            waiting.values.maxWithOrNull(URGENCY)?.let { waiting.remove(it.key) }
        }
        startNext()
    }

    fun resume() = startNext()

    private fun startNext() {
        while (true) {
            val next = waiting.values
                .filter { it.key !in running && running.size < limit(it.priority) }
                .minWithOrNull(URGENCY) ?: return
            waiting.remove(next.key)
            running[next.key] = next.priority
            scope.launch {
                try {
                    next.work()
                } finally {
                    running -= next.key
                    startNext()
                }
            }
        }
    }

    private companion object {
        val URGENCY = compareBy<Entry> { it.priority }.thenByDescending { it.order }
    }
}
