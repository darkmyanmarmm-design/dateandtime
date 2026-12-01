// TimeFetcher.kt
package com.mhtime.tvauto

import android.os.SystemClock
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * Reads UTC time from the HTTP `Date` response header (NTP/UDP-123 is blocked by the ISP).
 *
 * Every source is tried AT THE SAME TIME and the first usable answer wins, so one round never takes longer
 * than [ROUND_DEADLINE_MS] even if DNS or a route is stalled (HttpURLConnection timeouts do not cover DNS).
 * There is deliberately no ConnectivityManager / Wi-Fi listener here: callers just call this right away and
 * call it again later if it returns no result.
 */
object TimeFetcher {
    /** Order matters only for logging; HTTP sources still work when the TV clock is far off (HTTPS may not). */
    val SOURCES = listOf(
        "http://google.com",
        "https://www.google.com",
        "http://cloudflare.com",
        "http://connectivitycheck.gstatic.com/generate_204",
    )

    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 4_000
    private const val ROUND_DEADLINE_MS = 5_000L

    private const val MIN_VALID_MS = 1_704_067_200_000L  // 2024-01-01
    private const val MAX_VALID_MS = 4_102_444_800_000L  // 2100-01-01

    private val pool = Executors.newCachedThreadPool(ThreadFactory { r ->
        Thread(r, "tv-time-fetch").apply { isDaemon = true }
    })

    /** [epochAtReceiveMs] is valid at monotonic instant [elapsedAtReceiveMs]; extrapolate with [nowEpochMs]. */
    class Result(
        val epochAtReceiveMs: Long,
        val elapsedAtReceiveMs: Long,
        val source: String,
        val rttMs: Long,
    ) {
        fun nowEpochMs(): Long = epochAtReceiveMs + (SystemClock.elapsedRealtime() - elapsedAtReceiveMs)
    }

    /** One round: either a [result], or the per-source [failures] ("url: Kind (message)"). */
    class Outcome(val result: Result?, val failures: List<String>) {
        /** Distinct failure kinds, e.g. "UnknownHostException, SocketTimeoutException". */
        fun summary(): String = failures
            .map { it.substringAfter(": ").substringBefore(" (") }
            .distinct()
            .joinToString(", ")
            .ifEmpty { "no answer" }
    }

    private class Attempt(val url: String, val result: Result?, val error: String?)

    /** One bounded round over all sources. Never throws; returns within about [ROUND_DEADLINE_MS]. */
    fun fetchDetailed(): Outcome {
        val ecs = ExecutorCompletionService<Attempt>(pool)
        val futures = SOURCES.map { url ->
            ecs.submit(Callable {
                try {
                    Attempt(url, fetchOne(url), null)
                } catch (e: Exception) {
                    Attempt(url, null, "${e.javaClass.simpleName} (${e.message})")
                }
            })
        }
        val failures = ArrayList<String>()
        val deadline = SystemClock.elapsedRealtime() + ROUND_DEADLINE_MS
        var received = 0
        try {
            while (received < SOURCES.size) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) break
                val done = ecs.poll(remaining, TimeUnit.MILLISECONDS) ?: break
                received++
                val a = try { done.get() } catch (e: Exception) { continue }
                if (a.result != null) return Outcome(a.result, failures)
                failures += "${a.url}: ${a.error ?: "no usable Date header"}"
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            futures.forEach { it.cancel(true) }       // losers / stragglers: result is discarded
        }
        val silent = SOURCES.size - received
        if (silent > 0) failures += "$silent source(s): SocketTimeoutException (no answer within ${ROUND_DEADLINE_MS} ms)"
        return Outcome(null, failures)
    }

    /** Convenience wrapper: logs every failure of the round. Prefer [fetchDetailed] in retry loops. */
    fun fetch(log: (String) -> Unit): Result? {
        val outcome = fetchDetailed()
        outcome.failures.forEach { log(it) }
        outcome.result?.let { log("Time from ${it.source} (rtt ${it.rttMs} ms)") }
        return outcome.result
    }

    private fun fetchOne(url: String): Result? {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "HEAD"
            conn.instanceFollowRedirects = false      // the first response already carries Date
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.useCaches = false
            conn.setRequestProperty("Connection", "close")
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android TV) TvTimeSync/1.0")

            conn.connect()                            // TCP (+TLS) handshake excluded from the RTT below
            val t0 = SystemClock.elapsedRealtime()
            conn.responseCode
            val t1 = SystemClock.elapsedRealtime()

            val header = conn.getHeaderField("Date") ?: return null
            val dateMs = parseHttpDate(header) ?: return null
            val rtt = t1 - t0
            // Date has 1 s resolution (true time is within [d, d+1s)) -> +500 ms; server stamped the
            // response about half an RTT before we received it -> +rtt/2.
            val epoch = dateMs + 500 + rtt / 2
            if (epoch !in MIN_VALID_MS..MAX_VALID_MS) return null
            return Result(epoch, t1, url, rtt)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseHttpDate(s: String): Long? = try {
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
            isLenient = false
        }.parse(s.trim())?.time
    } catch (e: Exception) {
        null
    }
}
