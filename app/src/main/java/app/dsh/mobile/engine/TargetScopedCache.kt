package app.dsh.mobile.engine

import java.util.concurrent.ConcurrentHashMap

/**
 * Small thread-safe TTL cache used by Linux package and runtime probes.
 *
 * Entries are scoped by the caller-provided key (a distro rootfs identity), so
 * switching Alpine <-> Ubuntu can never return another environment's snapshot.
 */
internal class TargetScopedCache<K : Any, V : Any>(
    private val ttlMs: Long,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private data class Entry<V>(val value: V, val at: Long)

    private val entries = ConcurrentHashMap<K, Entry<V>>()

    fun get(key: K): V? {
        val e = entries[key] ?: return null
        if (clock() - e.at >= ttlMs) {
            entries.remove(key, e)
            return null
        }
        return e.value
    }

    fun put(key: K, value: V) {
        entries[key] = Entry(value, clock())
    }

    fun remove(key: K) {
        entries.remove(key)
    }

    fun clear() {
        entries.clear()
    }
}
