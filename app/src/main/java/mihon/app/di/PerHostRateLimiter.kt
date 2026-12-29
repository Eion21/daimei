package mihon.app.di

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * Lets at most [permits] requests start per [periodNanos] for each host, in a sliding window.
 *
 * Every novel extension shares the host network, so a library update that walks hundreds of entries would otherwise hit
 * one site as fast as the client can go. Each host has its own window and its own lock, and a request only ever waits
 * outside every lock, so a slow host never holds up a request to another one.
 *
 * [clock] and [sleep] are injectable so tests can drive time deterministically.
 */
internal class PerHostRateLimiter(
    private val permits: Int = DEFAULT_PERMITS,
    private val periodNanos: Long = DEFAULT_PERIOD_NANOS,
    private val clock: () -> Long = System::nanoTime,
    private val sleep: (Long) -> Unit = { nanos -> Thread.sleep(nanos / NANOS_PER_MILLI, (nanos % NANOS_PER_MILLI).toInt()) },
) : Interceptor {

    init {
        require(permits > 0 && periodNanos > 0)
    }

    private class Window {
        val starts = ArrayDeque<Long>()
    }

    private val windows = mutableMapOf<String, Window>()

    private fun windowFor(host: String): Window = synchronized(windows) { windows.getOrPut(host.lowercase()) { Window() } }

    /** Reserves a start slot for [host], waiting outside every lock until one is free. */
    fun acquire(host: String, isCanceled: () -> Boolean = { false }) {
        val window = windowFor(host)
        while (true) {
            if (isCanceled()) throw IOException("Canceled")
            val wait = synchronized(window) {
                val now = clock()
                while (window.starts.isNotEmpty() && now - window.starts.first() >= periodNanos) {
                    window.starts.removeFirst()
                }
                if (window.starts.size < permits) {
                    window.starts.addLast(now)
                    0L
                } else {
                    window.starts.first() + periodNanos - now
                }
            }
            if (wait <= 0L) return
            sleep(wait)
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        acquire(chain.request().url.host) { chain.call().isCanceled() }
        return chain.proceed(chain.request())
    }

    companion object {
        const val DEFAULT_PERMITS = 3
        const val DEFAULT_PERIOD_NANOS = 1_000_000_000L
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
