package ru.forum.adbfastboottool

/** One terminal transport failure per connection generation. Correlation is by operation
 * receipt or an OS detach that actually cancelled that operation, never by log text/time.
 * Synchronized methods only mutate/copy data and never invoke caller code. In particular
 * the protocol may register a failure while still holding its transaction lock. */
internal class TransportFailureNotices {
    enum class Action { TRANSFER, SHELL, FASTBOOT, OTHER }
    enum class Link { WIFI_LOST, WIFI_ADB_STOPPED, USB_ADB_STOPPED, USB_OUT_UNCONFIRMED, USB_DETACHED, FASTBOOT_STOPPED }
    data class Cause(val link: Link, val commandUnconfirmed: Boolean = false)
    data class Evidence(val cause: Cause, val completed: Int? = null, val total: Int? = null,
                        val publicationUnconfirmed: Boolean = false, val stepSummary: String? = null)
    data class Resolution(val action: Action, val related: Evidence? = null, val independent: Cause? = null)

    private class Ticket(val generation: Long, val id: String, val action: Action) {
        var signal: Cause? = null
        var operationFailure: Evidence? = null
        var detachCancelledOwner = false
    }

    private var active: Ticket? = null
    private var announcedGeneration: Long? = null

    @Synchronized fun start(generation: Long, id: String, action: Action) {
        active = Ticket(generation, id, action)
    }

    /** Return a standalone notice only if no matching operation can own this event. */
    @Synchronized fun observe(generation: Long, cause: Cause, detachCancelsOwner: Boolean = false): Cause? {
        val owner = active
        if (owner?.let { it.generation > generation } == true || announcedGeneration?.let { it > generation } == true) return null
        // A confirmed OS detach cancelling this owner is fresh evidence even if an earlier
        // operation already reported a protocol problem on the same connection.
        if (announcedGeneration == generation && !(detachCancelsOwner && owner?.generation == generation)) return null
        if (owner?.generation == generation) {
            owner.signal = combine(owner.signal, cause)
            if (detachCancelsOwner) owner.detachCancelledOwner = true
            return null
        }
        announcedGeneration = generation
        return cause
    }

    @Synchronized fun failed(id: String, evidence: Evidence) {
        active?.takeIf { it.id == id }?.operationFailure = evidence
    }

    /** A successful receipt, explicit cancellation or unrelated failure remains a separate
     * fact. The callback and the waiter are allowed to arrive in either order. */
    @Synchronized fun finish(id: String, failed: Boolean, cancelled: Boolean): Resolution? {
        val owner = active?.takeIf { it.id == id } ?: return null
        active = null
        val evidence = owner.operationFailure
        val signal = combine(owner.signal, evidence?.cause) ?: return null
        // Each operation has its own receipt. A write error need not stop the reader and
        // must never discard another operation's failure/partial result on this generation.
        val attributed = (failed && evidence != null) || (cancelled && owner.detachCancelledOwner)
        if (!attributed && announcedGeneration == owner.generation) return null
        // OUT alone does not establish a lost connection. A later real unplug is independent.
        if (signal.link != Link.USB_OUT_UNCONFIRMED) announcedGeneration = owner.generation
        return when {
            failed && evidence != null -> Resolution(owner.action, related = evidence.copy(cause = signal))
            cancelled && owner.detachCancelledOwner -> Resolution(owner.action, related = evidence?.copy(cause = signal) ?: Evidence(signal))
            else -> Resolution(owner.action, independent = signal)
        }
    }

    private fun combine(previous: Cause?, next: Cause?): Cause? {
        if (previous == null || next == null) return previous ?: next
        // USB broadcast establishes physical loss. A protocol timeout alone does not.
        val link = if (previous.link == Link.USB_DETACHED || next.link == Link.USB_OUT_UNCONFIRMED) previous.link else next.link
        return Cause(link, previous.commandUnconfirmed || next.commandUnconfirmed)
    }
}

/** The bridge may run on another thread. Only an observed wire failure goes here, not
 * a command's stderr or a nonzero script exit. Its own exit and any real output survive. */
internal class ScriptTransportReceipt {
    private val first = java.util.concurrent.atomic.AtomicReference<TransportFailureNotices.Evidence?>()
    fun record(failure: TransportFailureNotices.Evidence) { first.compareAndSet(null, failure) }
    fun atExit(exit: Int, format: (Int) -> String): TransportFailureNotices.Evidence? = first.get()?.let {
        it.copy(stepSummary = listOfNotNull(it.stepSummary, format(exit)).joinToString(" "))
    }
}
