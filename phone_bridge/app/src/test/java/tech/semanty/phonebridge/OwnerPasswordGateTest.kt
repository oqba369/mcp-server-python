package tech.semanty.phonebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerPasswordGateTest {
    private class MemoryStore : OwnerPasswordStore {
        val values = mutableMapOf<String, String>()
        override fun get(key: String): String? = values[key]
        override fun update(values: Map<String, String>, removeKeys: Set<String>) {
            removeKeys.forEach { this.values.remove(it) }
            this.values.putAll(values)
        }
    }

    @Test
    fun passwordIsNotStoredAndCorrectPasswordAuthenticates() {
        val store = MemoryStore()
        val gate = OwnerPasswordGate(store)
        gate.configurePassword("a-long-owner-password")

        assertTrue(gate.isConfigured())
        assertFalse(store.values.values.contains("a-long-owner-password"))
        assertEquals(
            OwnerPasswordGate.Status.SUCCESS,
            gate.verify("198.51.100.10", "a-long-owner-password").status
        )
    }

    @Test
    fun thirdWrongAttemptLocksSourceForExactlyOneHour() {
        val store = MemoryStore()
        var now = 1_000_000L
        val gate = OwnerPasswordGate(store, { now })
        gate.configurePassword("a-long-owner-password")

        assertEquals(2, gate.verify("198.51.100.10", "wrong-one").attemptsRemaining)
        assertEquals(1, gate.verify("198.51.100.10", "wrong-two").attemptsRemaining)
        val locked = gate.verify("198.51.100.10", "wrong-three")
        assertEquals(OwnerPasswordGate.Status.LOCKED, locked.status)
        assertEquals(now + OwnerPasswordGate.LOCKOUT_MILLIS, locked.lockedUntilMillis)

        assertEquals(
            OwnerPasswordGate.Status.LOCKED,
            gate.verify("198.51.100.10", "a-long-owner-password").status
        )
    }

    @Test
    fun lockoutAndFailedAttemptsSurviveGateRecreation() {
        val store = MemoryStore()
        var now = 2_000_000L
        OwnerPasswordGate(store, { now }).also {
            it.configurePassword("a-long-owner-password")
            it.verify("198.51.100.20", "wrong-one")
            it.verify("198.51.100.20", "wrong-two")
            it.verify("198.51.100.20", "wrong-three")
        }

        val restartedGate = OwnerPasswordGate(store, { now })
        assertEquals(
            OwnerPasswordGate.Status.LOCKED,
            restartedGate.verify("198.51.100.20", "a-long-owner-password").status
        )

        now += OwnerPasswordGate.LOCKOUT_MILLIS + 1L
        assertEquals(
            OwnerPasswordGate.Status.SUCCESS,
            restartedGate.verify("198.51.100.20", "a-long-owner-password").status
        )
    }

    @Test
    fun lockoutIsScopedToSourceAndSuccessfulLoginResetsFailures() {
        val store = MemoryStore()
        val gate = OwnerPasswordGate(store)
        gate.configurePassword("a-long-owner-password")

        gate.verify("198.51.100.30", "wrong")
        assertEquals(
            OwnerPasswordGate.Status.SUCCESS,
            gate.verify("198.51.100.31", "a-long-owner-password").status
        )
        assertEquals(
            OwnerPasswordGate.Status.SUCCESS,
            gate.verify("198.51.100.30", "a-long-owner-password").status
        )
        assertEquals(
            2,
            gate.verify("198.51.100.30", "wrong-after-reset").attemptsRemaining
        )
    }

    @Test
    fun unconfiguredPasswordFailsClosed() {
        val gate = OwnerPasswordGate(MemoryStore())
        assertEquals(
            OwnerPasswordGate.Status.NOT_CONFIGURED,
            gate.verify("198.51.100.40", "anything").status
        )
    }
}

class ApprovalTicketRegistryTest {
    @Test
    fun approvalRequiresTicketBoundToRequestAndSourceAndIsSingleUse() {
        var now = 10_000L
        val tickets = ApprovalTicketRegistry { now }
        tickets.issue("opaque-ticket", "request-1", "source-a")

        assertFalse(tickets.consume("missing-ticket", "request-1", "source-a"))
        assertFalse(tickets.consume("opaque-ticket", "request-2", "source-a"))
        assertFalse(tickets.consume("opaque-ticket", "request-1", "source-b"))
        assertTrue(tickets.consume("opaque-ticket", "request-1", "source-a"))
        assertFalse(tickets.consume("opaque-ticket", "request-1", "source-a"))

        tickets.issue("expired-ticket", "request-3", "source-a")
        now += ApprovalTicketRegistry.DEFAULT_TICKET_LIFETIME_MILLIS + 1L
        assertFalse(tickets.consume("expired-ticket", "request-3", "source-a"))
    }
}
