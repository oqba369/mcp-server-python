package tech.semanty.phonebridge

internal class ReconnectBackoff(
    private val initialDelayMillis: Long = 5_000L,
    private val maximumDelayMillis: Long = 5 * 60_000L
) {
    private var attempt = 0

    fun nextDelayMillis(): Long {
        val shift = attempt.coerceAtMost(10)
        val multiplier = 1L shl shift
        val delay = (initialDelayMillis * multiplier).coerceAtMost(maximumDelayMillis)
        attempt += 1
        return delay
    }

    fun reset() {
        attempt = 0
    }
}