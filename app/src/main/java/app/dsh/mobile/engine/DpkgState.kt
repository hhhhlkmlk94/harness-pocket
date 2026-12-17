package app.dsh.mobile.engine

/**
 * Pure parser for dpkg's status database.
 *
 * A failed/half-finished install can leave packages in a non-installed state even
 * when /var/lib/dpkg/updates has no journal files left. Those states must trigger
 * `dpkg --configure -a` before the next install, otherwise every later apt/dpkg
 * operation keeps failing.
 */
internal object DpkgState {
    private val pendingStates = setOf(
        "half-installed",
        "unpacked",
        "half-configured",
        "triggers-awaited",
        "triggers-pending",
    )

    fun isPendingStatusLine(raw: String): Boolean {
        val t = raw.trim()
        if (!t.startsWith("Status:")) return false
        val parts = t.removePrefix("Status:").trim().split(Regex("\\s+"))
        return parts.size >= 3 && parts[2] in pendingStates
    }

    fun hasPending(lines: Sequence<String>): Boolean = lines.any(::isPendingStatusLine)
}
