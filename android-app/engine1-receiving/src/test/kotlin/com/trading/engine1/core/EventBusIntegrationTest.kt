package com.trading.engine1.core

import com.trading.engine1.MarketDataLayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression test for the P0-1 audit fix: "Engine1Bootstrap used to
 * construct its own private EventBus() internally and never expose it,
 * while CompositionRoot subscribed to a SEPARATE externally-supplied
 * EventBus — so anything Engine1 published could never reach
 * CompositionRoot's collector, because they were two different bus
 * instances."
 *
 * This test does not instantiate Engine1Bootstrap directly (it requires an
 * Android Context, EncryptedSharedPreferences, and a live/mocked cTrader
 * socket — out of scope for a plain JVM unit test). Instead it exercises
 * the exact contract the fix depends on: [MarketDataLayer] and a
 * consumer collecting [EventBus.market] MUST be constructed with the
 * SAME [EventBus] instance for a publish to ever be observed. This is
 * precisely the contract Engine1Bootstrap.start(eventBus = ...) now
 * upholds (it passes its `eventBus` PARAMETER straight into
 * MarketDataLayer(eventBus) instead of `EventBus()`), and precisely the
 * contract CompositionRoot.start() now upholds by passing `this.eventBus`
 * into `engine1Bootstrap.start(..., eventBus)`.
 */
class EventBusIntegrationTest {

    private fun sampleEvent(payloadType: Int = 1, seq: Long = 1L): RawWireEvent =
        RawWireEvent.Heartbeat(
            payloadType = payloadType,
            envelope = EventEnvelope(
                exchangeTs = null,
                receivedAtMs = 1_000L,
                receivedAtNs = 1_000_000_000L,
                sequenceId = seq,
                streamId = "test",
                payload = Unit
            )
        )

    @Test
    fun `event published through MarketDataLayer reaches a collector on the SAME EventBus`() = runTest {
        val sharedBus = EventBus()
        val producer = MarketDataLayer(sharedBus) // mirrors Engine1Bootstrap.start(eventBus = sharedBus)

        val received = mutableListOf<RawWireEvent>()
        val collectorJob: Job = launch {
            sharedBus.market.collect { received.add(it) } // mirrors CompositionRoot.start()'s eventBus.market.collect
        }

        // give the collector a chance to actually subscribe before publishing
        kotlinx.coroutines.yield()

        val event = sampleEvent()
        producer.onRawMarketEvent(event) // non-blocking; delivery is asserted via `received` below
        kotlinx.coroutines.yield()

        assertTrue(received.isNotEmpty(), "Consumer on the same EventBus must receive what was published")
        assertEquals(event, received.first())

        collectorJob.cancel()
    }

    @Test
    fun `event published on one EventBus is NOT seen by a collector on a DIFFERENT EventBus`() = runTest {
        // This is the exact bug shape: two independently-constructed
        // EventBus() instances. Guards against ever reintroducing it.
        val producerBus = EventBus()
        val consumerBus = EventBus() // a second, different instance -- the bug
        val producer = MarketDataLayer(producerBus)

        val received = mutableListOf<RawWireEvent>()
        val collectorJob = launch {
            consumerBus.market.collect { received.add(it) }
        }
        kotlinx.coroutines.yield()

        producer.onRawMarketEvent(sampleEvent())
        kotlinx.coroutines.yield()

        assertTrue(received.isEmpty(), "A collector on a DIFFERENT EventBus instance must never see it")
        collectorJob.cancel()
    }

    @Test
    fun `collector lifecycle - cancelling the collecting job stops delivery without affecting the bus`() = runTest {
        val bus = EventBus()
        val producer = MarketDataLayer(bus)
        val received = mutableListOf<RawWireEvent>()

        val job = launch { bus.market.collect { received.add(it) } }
        kotlinx.coroutines.yield()
        producer.onRawMarketEvent(sampleEvent(seq = 1))
        kotlinx.coroutines.yield()
        assertEquals(1, received.size)

        job.cancel() // simulate CompositionRoot.stop() -> scope.cancel()
        assertTrue(job.isCancelled)

        // publishing after cancellation must not throw and must not be
        // observed by the now-cancelled collector
        producer.onRawMarketEvent(sampleEvent(seq = 2))
        kotlinx.coroutines.yield()
        assertEquals(1, received.size, "cancelled collector must not receive further events")
    }

    @Test
    fun `duplicate collectors on the same bus both receive the same published event`() = runTest {
        val bus = EventBus()
        val producer = MarketDataLayer(bus)
        val receivedA = mutableListOf<RawWireEvent>()
        val receivedB = mutableListOf<RawWireEvent>()

        val jobA = launch { bus.market.collect { receivedA.add(it) } }
        val jobB = launch { bus.market.collect { receivedB.add(it) } }
        kotlinx.coroutines.yield()

        val event = sampleEvent()
        producer.onRawMarketEvent(event)
        kotlinx.coroutines.yield()

        assertEquals(listOf(event), receivedA)
        assertEquals(listOf(event), receivedB)

        jobA.cancel()
        jobB.cancel()
    }

    @Test
    fun `exception in one collector does not prevent publishing or crash the producer`() = runTest {
        // MarketDataLayer.onRawMarketEvent uses tryEmit (non-suspending) --
        // it has no visibility into collector exceptions at all, and must
        // not throw regardless of collector state. This asserts that
        // contract explicitly (isolation between producer and any given
        // collector's own failure).
        val bus = EventBus()
        val producer = MarketDataLayer(bus)

        val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + StandardTestDispatcher(testScheduler))
        val goodReceived = mutableListOf<RawWireEvent>()
        scope.launch {
            bus.market.collect { throw RuntimeException("simulated collector failure") }
        }
        scope.launch {
            bus.market.collect { goodReceived.add(it) }
        }
        kotlinx.coroutines.yield()

        val event = sampleEvent()
        // must not throw, even though one collector will fail
        producer.onRawMarketEvent(event)
        testScheduler.advanceUntilIdle()

        assertTrue(goodReceived.isNotEmpty(), "a healthy collector must still receive the event despite a sibling collector's exception")
        scope.cancel()
    }
}
