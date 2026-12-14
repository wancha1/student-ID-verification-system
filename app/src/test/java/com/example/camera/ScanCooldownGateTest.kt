package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ScanCooldownGateTest {

    @Test
    fun firstScanIsAdmittedEvenImmediatelyAfterDeviceBoot() {
        val gate = ScanCooldownGate(cooldownMs = 1_200L)

        assertTrue(gate.tryAcquire(100L))
        assertFalse(gate.tryAcquire(1_299L))
        assertTrue(gate.tryAcquire(1_300L))
    }

    @Test
    fun admitsOnlyOneScanWithinCooldownWindow() {
        val gate = ScanCooldownGate(cooldownMs = 1_200L)

        assertTrue(gate.tryAcquire(5_000L))
        assertFalse(gate.tryAcquire(5_001L))
        assertFalse(gate.tryAcquire(6_199L))
        assertTrue(gate.tryAcquire(6_200L))
    }

    @Test
    fun concurrentCallbacksCannotBothAcquireSameWindow() {
        val gate = ScanCooldownGate(cooldownMs = 1_200L)
        val workers = 24
        val ready = CountDownLatch(workers)
        val start = CountDownLatch(1)
        val accepted = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(workers)

        try {
            repeat(workers) {
                executor.execute {
                    ready.countDown()
                    if (start.await(5, TimeUnit.SECONDS) && gate.tryAcquire(5_000L)) {
                        accepted.incrementAndGet()
                    }
                }
            }

            assertTrue("All workers must reach the start barrier", ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            executor.shutdown()
            assertTrue("All workers must finish", executor.awaitTermination(5, TimeUnit.SECONDS))
            assertEquals("Exactly one callback may acquire the same cooldown window", 1, accepted.get())
        } finally {
            start.countDown()
            executor.shutdownNow()
        }
    }
}
