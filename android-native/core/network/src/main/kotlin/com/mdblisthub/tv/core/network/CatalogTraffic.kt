package com.mdblisthub.tv.core.network

import android.content.Context
import android.util.Log
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Applies backoff per host and counts network requests, including cache misses and retries. */
class CatalogTraffic(context: Context) {
    private val daily = context.getSharedPreferences("catalog-traffic", Context.MODE_PRIVATE)
    private val hosts = ConcurrentHashMap<String, HostBackoff>()
    private val quotas = ConcurrentHashMap<String, Quota>()
    private val mdbHost = ApiConfig.MDBLIST_BASE.toHttpUrl().host
    private val dayMillis = TimeUnit.DAYS.toMillis(1)

    internal fun guard(maximumPerHost: Int) = Interceptor { chain ->
        val request = chain.request()
        val host = hosts.computeIfAbsent(request.url.host) { HostBackoff(maximumPerHost) }
        host.enter { chain.call().isCanceled() }
        try {
            chain.proceed(request).also { host.complete(it) }
        } catch (e: IOException) {
            if (!chain.call().isCanceled()) host.complete(null)
            throw e
        } finally {
            host.leave()
        }
    }

    internal val count = Interceptor { chain ->
        val request = chain.request()
        val host = request.url.host
        record(host)
        chain.proceed(request).also { response ->
            if (host == mdbHost) request.url.queryParameter("apikey")?.let { key ->
                val limit = response.header("X-RateLimit-Limit")?.toIntOrNull()
                val remaining = response.header("X-RateLimit-Remaining")?.toIntOrNull()
                val reset = response.header("X-RateLimit-Reset")?.toLongOrNull()?.times(1000)
                if (limit != null && limit > 0 && remaining != null) {
                    updateQuota(key, limit, remaining, reset)
                }
            }
        }
    }

    fun quotaFraction(key: String): Double? = quotas[key]?.takeIf {
        it.until > System.currentTimeMillis()
    }?.let { it.remaining.toDouble() / it.limit }

    fun updateQuota(key: String, limit: Int, remaining: Int, resetMs: Long?) {
        if (limit <= 0) return
        val until = resetMs?.takeIf { it > System.currentTimeMillis() }
            ?: (System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(5))
        quotas.compute(key) { _, previous ->
            if (previous?.until == until) Quota(limit, minOf(remaining, previous.remaining), until)
            else Quota(limit, remaining, until)
        }
    }

    @Synchronized
    fun requestsToday(): Map<String, Int> {
        val day = System.currentTimeMillis() / dayMillis
        if (daily.getLong("day", -1) != day) return emptyMap()
        return daily.all.mapNotNull { (host, count) ->
            (count as? Int)?.let { host to it }
        }.toMap()
    }

    @Synchronized
    private fun record(host: String) {
        val day = System.currentTimeMillis() / dayMillis
        val sameDay = daily.getLong("day", -1) == day
        val count = if (sameDay) daily.getInt(host, 0) + 1 else 1
        daily.edit().apply {
            if (!sameDay) clear().putLong("day", day)
            putInt(host, count)
        }.apply()
        if (count == 1 || count % 25 == 0) Log.d("CatalogTraffic", "$host requests today (UTC) = $count")
    }

    private data class Quota(val limit: Int, val remaining: Int, val until: Long)
}

private class HostBackoff(private val maximum: Int) {
    private val monitor = Object()
    private var limit = maximum
    private var active = 0
    private var errors = 0
    private var successes = 0
    private var pauseUntil = 0L

    fun enter(isCancelled: () -> Boolean) = synchronized(monitor) {
        while (true) {
            if (isCancelled()) throw IOException("Catalog request cancelled")
            val pause = pauseUntil - android.os.SystemClock.elapsedRealtime()
            // Long server cooldowns must release caller resources and preserve stale content.
            if (pause > 1_000) throw IOException("Catalog host cooling down")
            if (active < limit && pause <= 0) break
            try {
                monitor.wait(if (pause > 0) pause else 250)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Catalog request interrupted", e)
            }
        }
        active++
    }

    fun leave() = synchronized(monitor) {
        active--
        monitor.notifyAll()
    }

    fun complete(response: Response?) = synchronized(monitor) {
        val code = response?.code
        if (code == 429 || code == 503 || code == null || code >= 500) {
            errors++
            successes = 0
            if (code == 429 || code == 503 || errors >= 2) {
                val now = android.os.SystemClock.elapsedRealtime()
                // In-flight replies from the same burst should only reduce the limit once.
                if (now >= pauseUntil) limit = (limit / 2).coerceAtLeast(1)
                val delay = retryAfterMs(response?.header("Retry-After"))
                    ?: (1_000L shl (errors - 1).coerceIn(0, 5))
                pauseUntil = maxOf(pauseUntil, now + delay.coerceAtLeast(500))
            }
        } else if (response.isSuccessful) {
            errors = 0
            if (++successes >= limit) {
                limit = (limit + 1).coerceAtMost(maximum)
                successes = 0
            }
        }
        monitor.notifyAll()
    }
}

internal fun retryAfterMs(header: String?, now: Long = System.currentTimeMillis()): Long? {
    header ?: return null
    header.toLongOrNull()?.let { return TimeUnit.SECONDS.toMillis(it.coerceIn(0, 86_400)) }
    return runCatching {
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        format.timeZone = TimeZone.getTimeZone("GMT")
        format.parse(header)?.let { (it.time - now).coerceIn(0, 86_400_000) }
    }.getOrNull()
}
