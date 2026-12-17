package app.dsh.mobile.engine

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide view of extension package operations.
 *
 * The native install queue already lives in [ExtensionManager], while Linux
 * package installations previously existed only inside a dialog thread. Both
 * the extension-center UI and AgentBridge now register here, so a running Linux
 * install is visible to the other entry point and duplicate requests are
 * rejected before they reach apk/dpkg.
 *
 * Pure Kotlin on purpose: the coordination rules are unit-tested without
 * Android runtime dependencies.
 */
object ExtensionOperationCoordinator {
    data class Operation(
        val extensionId: String,
        val mode: String,
        val versionId: String?,
        val startedAt: Long,
        @Volatile var lastLine: String = "",
    )

    private data class Held(val operation: Operation, val token: String)

    private val active = ConcurrentHashMap<String, Held>()
    private val tokenSeq = AtomicLong()
    private val _running = MutableStateFlow<Set<String>>(emptySet())

    /** Ids of extensions with an operation in flight; UI collects this to repaint. */
    val running: StateFlow<Set<String>> = _running.asStateFlow()

    /** Returns an owner token, or null when the extension already has a running operation. */
    fun begin(extensionId: String, mode: String, versionId: String? = null): String? {
        val token = "${System.currentTimeMillis()}-${tokenSeq.incrementAndGet()}"
        val op = Operation(extensionId, mode, versionId, System.currentTimeMillis())
        val accepted = active.putIfAbsent(extensionId, Held(op, token)) == null
        if (accepted) _running.value = active.keys.toSet()
        return if (accepted) token else null
    }

    fun update(extensionId: String, line: String, token: String? = null) {
        val held = active[extensionId] ?: return
        if (token != null && held.token != token) return
        held.operation.lastLine = line.take(400)
    }

    fun end(extensionId: String, token: String? = null) {
        val held = active[extensionId] ?: return
        if (token == null || held.token == token) {
            active.remove(extensionId, held)
            _running.value = active.keys.toSet()
        }
    }

    fun isRunning(extensionId: String): Boolean = active.containsKey(extensionId)

    fun runningIds(): Set<String> = active.keys.toSet()

    fun snapshot(): Map<String, Operation> = active.mapValues { it.value.operation }
}
