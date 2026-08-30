package com.trading.accountstate.store

import com.trading.accountstate.model.CriticalEvent
import com.trading.engine1.core.EventEnvelope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression test for the audit fix to AccountStateStore.applySnapshot():
 * before the fix, this method unconditionally overwrote `current` with
 * whatever AccountSnapshot arrived, with no check that the incoming
 * snapshot was actually newer -- directly violating the invariant "Older
 * Account State cannot overwrite newer state" (master directive section
 * 11 / critical invariant list). This file has NOT been run by a Kotlin
 * compiler in this environment (no kotlinc/Gradle toolchain available --
 * see BUILD: UNVERIFIED in the audit report); it is written and reviewed
 * against the exact production signature, matching this project's own
 * existing practice for Kotlin-only test files (see RiskBudgetTest.kt).
 */
class AccountStateStoreTest {

    private fun snapshotAt(receivedAtMs: Long, equity: Double): CriticalEvent.AccountSnapshot =
        CriticalEvent.AccountSnapshot(
            envelope = EventEnvelope(
                exchangeTs = null,
                receivedAtMs = receivedAtMs,
                receivedAtNs = receivedAtMs * 1_000_000L,
                sequenceId = 0L,
                streamId = "account",
                payload = Unit
            ),
            balance = equity,
            equity = equity,
            freeMargin = equity,
            marginLevelPercent = null
        )

    @Test
    fun `newer snapshot is applied`() {
        val store = AccountStateStore()
        val applied = store.applySnapshot(snapshotAt(1000L, equity = 5000.0))
        assertTrue(applied)
        assertEquals(5000.0, store.current().equity)
        assertEquals(1000L, store.current().asOfMs)
    }

    @Test
    fun `older snapshot arriving after a newer one is rejected, not applied`() {
        val store = AccountStateStore()
        store.applySnapshot(snapshotAt(2000L, equity = 9000.0))

        val applied = store.applySnapshot(snapshotAt(1000L, equity = 1234.0))

        assertFalse(applied)
        // must still reflect the newer snapshot, not the stale replayed one
        assertEquals(9000.0, store.current().equity)
        assertEquals(2000L, store.current().asOfMs)
    }

    @Test
    fun `duplicate snapshot with the same timestamp is rejected`() {
        val store = AccountStateStore()
        store.applySnapshot(snapshotAt(1000L, equity = 5000.0))

        val applied = store.applySnapshot(snapshotAt(1000L, equity = 6000.0))

        assertFalse(applied)
        assertEquals(5000.0, store.current().equity)
    }

    @Test
    fun `strictly newer snapshot after an initial one is applied`() {
        val store = AccountStateStore()
        store.applySnapshot(snapshotAt(1000L, equity = 5000.0))

        val applied = store.applySnapshot(snapshotAt(1001L, equity = 5100.0))

        assertTrue(applied)
        assertEquals(5100.0, store.current().equity)
        assertEquals(1001L, store.current().asOfMs)
    }
}
