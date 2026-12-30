package tech.semanty.phonebridge

import org.junit.Assert.assertEquals
import org.junit.Test

class ReconnectBackoffTest {
    @Test
    fun increasesDelayAndCapsAtFiveMinutes() {
        val backoff = ReconnectBackoff()
        assertEquals(5_000L, backoff.nextDelayMillis())
        assertEquals(10_000L, backoff.nextDelayMillis())
        assertEquals(20_000L, backoff.nextDelayMillis())
        assertEquals(40_000L, backoff.nextDelayMillis())
        assertEquals(80_000L, backoff.nextDelayMillis())
        assertEquals(160_000L, backoff.nextDelayMillis())
        assertEquals(300_000L, backoff.nextDelayMillis())
        assertEquals(300_000L, backoff.nextDelayMillis())
    }

    @Test
    fun resetReturnsDelayToInitialValue() {
        val backoff = ReconnectBackoff()
        backoff.nextDelayMillis()
        backoff.nextDelayMillis()
        backoff.reset()
        assertEquals(5_000L, backoff.nextDelayMillis())
    }
}