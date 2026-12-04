package com.voltless.priv

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class ConsentDecision(val approved: Boolean, val scope: PrivScope)

/**
 * PrivProvider.call() runs on a Binder thread from the requesting app and can safely block: it
 * launches ConsentActivity and waits here. Everything is in Voltless's own process, so this is a
 * plain in-memory handoff — no broadcast, no token, just a latch per request id.
 */
object ConsentCoordinator {
    private class Pending { val latch = CountDownLatch(1); @Volatile var decision: ConsentDecision? = null }
    private val pending = ConcurrentHashMap<String, Pending>()

    fun await(requestId: String, timeoutMs: Long): ConsentDecision? {
        val slot = Pending().also { pending[requestId] = it }
        try {
            slot.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            return slot.decision
        } finally {
            pending.remove(requestId)
        }
    }

    fun resolve(requestId: String, decision: ConsentDecision) {
        pending[requestId]?.let { it.decision = decision; it.latch.countDown() }
    }
}
