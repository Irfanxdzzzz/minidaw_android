package game.papiano.midieditor

/**
 * Main-thread queue of immutable project snapshots, using reference identity.
 * At most one snapshot is being serialized; rapid edits replace the pending one.
 * A flush request stays urgent even when a newer edit supersedes its snapshot.
 */
internal class AutosaveQueue<T : Any> {
    private var pending: T? = null
    private var writing: T? = null
    private var urgent = false

    val hasPending: Boolean get() = pending != null
    val isUrgent: Boolean get() = urgent

    fun offer(snapshot: T, immediate: Boolean = false) {
        // Flush during the serialization of the already-current snapshot does not
        // require a second complete MIDI encoding/disk write.
        if (writing === snapshot && pending == null) return
        pending = snapshot
        urgent = urgent || immediate
    }

    fun take(): T? {
        check(writing == null) { "A save is already in progress" }
        val next = pending ?: return null
        pending = null
        urgent = false
        writing = next
        return next
    }

    fun finish(snapshot: T) {
        check(writing === snapshot) { "Unexpected save completion" }
        writing = null
    }
}
