package eu.kanade.tachiyomi.extension

import mihon.app.di.PerHostRateLimiter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class PerHostRateLimiterTest {

    private class FakeClock {
        var nanos = 0L
        val sleeps = mutableListOf<Long>()
        fun now() = synchronized(this) { nanos }
        fun sleep(duration: Long) = synchronized(this) {
            sleeps += duration
            nanos += duration
        }
    }

    @Test
    fun `three requests a second per host start at once, the fourth waits for the oldest to leave the window`() {
        val clock = FakeClock()
        val limiter = PerHostRateLimiter(clock = clock::now, sleep = clock::sleep)

        repeat(3) { limiter.acquire("a.example") }
        assertEquals(emptyList<Long>(), clock.sleeps)

        clock.nanos = 250_000_000
        limiter.acquire("a.example")
        assertEquals(listOf(750_000_000L), clock.sleeps)
    }

    @Test
    fun `hosts have separate budgets, case-insensitively`() {
        val clock = FakeClock()
        val limiter = PerHostRateLimiter(clock = clock::now, sleep = clock::sleep)

        repeat(3) { limiter.acquire("a.example") }
        repeat(3) { limiter.acquire("b.example") }
        assertEquals(emptyList<Long>(), clock.sleeps)

        limiter.acquire("A.EXAMPLE")
        assertEquals(listOf(1_000_000_000L), clock.sleeps)
    }

    @Test
    fun `a request waiting on one host never blocks a request to another`() {
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val limiter = PerHostRateLimiter(
            clock = { 0L },
            sleep = { waiting.countDown(); assertTrue(release.await(10, TimeUnit.SECONDS)); throw IOException("stop") },
        )
        repeat(3) { limiter.acquire("slow.example") }
        val blocked = thread { runCatching { limiter.acquire("slow.example") } }

        assertTrue(waiting.await(10, TimeUnit.SECONDS))
        limiter.acquire("fast.example") // returns while the other host is still waiting
        release.countDown()
        blocked.join(10_000)
    }

    @Test
    fun `a canceled call stops waiting`() {
        val limiter = PerHostRateLimiter(clock = { 0L }, sleep = { })
        repeat(3) { limiter.acquire("a.example") }

        assertThrows(IOException::class.java) { limiter.acquire("a.example") { true } }
    }

    @Test
    fun `the window slides, so a steady stream runs at the limit`() {
        val clock = FakeClock()
        val limiter = PerHostRateLimiter(permits = 3, periodNanos = 1_000, clock = clock::now, sleep = clock::sleep)

        repeat(9) { limiter.acquire("a.example") }

        assertEquals(2_000L, clock.nanos, "nine requests at three per window span two full windows")
    }
}
