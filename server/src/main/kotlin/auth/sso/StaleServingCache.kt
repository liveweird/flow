package ch.nokillswit.auth.sso

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException

private const val MAX_STALE_MILLIS = 24 * 60 * 60 * 1000L
private const val RETRY_INTERVAL_MILLIS = 60 * 1000L

internal class StaleServingCache<T : Any>(
    private val ttlMillis: Long,
    private val clock: () -> Long,
    private val loader: suspend () -> T,
) {
    private class Entry<T>(val value: T, val loadedAt: Long)
    private sealed interface Outcome<out T> {
        class Loaded<T>(val value: T) : Outcome<T>
        class Failed(val cause: Exception) : Outcome<Nothing>
        data object Abandoned : Outcome<Nothing>
    }

    private val monitor = Any()
    private var entry: Entry<T>? = null
    private var lastAttempt = Long.MIN_VALUE / 2
    private var flight: CompletableDeferred<Outcome<T>>? = null

    suspend fun get(wantFresh: (T) -> Boolean = { false }): T {
        while (true) {
            val now = clock()
            val decision = synchronized(monitor) {
                val current = entry
                val age = current?.let { now - it.loadedAt }
                if (current != null && age != null && age < ttlMillis && !wantFresh(current.value)) {
                    return current.value
                }
                val fallback = current?.takeIf { age != null && age < ttlMillis + MAX_STALE_MILLIS }?.value
                flight?.let { return@synchronized Triple(false, it, fallback) }
                if (fallback != null && now - lastAttempt < RETRY_INTERVAL_MILLIS) return fallback
                val created = CompletableDeferred<Outcome<T>>()
                flight = created
                lastAttempt = now
                Triple(true, created, fallback)
            }
            val (leader, currentFlight, fallback) = decision
            if (!leader) {
                when (val outcome = currentFlight.await()) {
                    is Outcome.Loaded -> return outcome.value
                    is Outcome.Failed -> return fallback ?: throw outcome.cause
                    Outcome.Abandoned -> continue
                }
            }
            try {
                val loaded = loader()
                synchronized(monitor) {
                    entry = Entry(loaded, clock())
                    flight = null
                }
                currentFlight.complete(Outcome.Loaded(loaded))
                return loaded
            } catch (cancelled: CancellationException) {
                synchronized(monitor) { flight = null }
                currentFlight.complete(Outcome.Abandoned)
                throw cancelled
            } catch (failure: Exception) {
                synchronized(monitor) { flight = null }
                currentFlight.complete(Outcome.Failed(failure))
                return fallback ?: throw failure
            }
        }
    }
}
