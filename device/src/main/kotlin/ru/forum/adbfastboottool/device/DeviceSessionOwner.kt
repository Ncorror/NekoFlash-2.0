package ru.forum.adbfastboottool.device

/**
 * The sole published resource slot for one target phone. The Android adapter performs the actual
 * open, drain and close; it never does I/O while holding [admissionLock]. Epoch changes invalidate
 * admission immediately, but retain the old resource until its worker and native callbacks finish.
 *
 * A transition or operation involving app-owned state must use this same admission monitor. Reads
 * inspect an immutable volatile snapshot: a protocol failure callback holding its wire lock must
 * never block here on the admission thread. Numeric epochs are process-local; a [Lease] is an
 * opaque binding identity (also distinct across replacement owners).
 */
class DeviceSessionOwner<F : Any, A : Any> {
    val admissionLock: Any = Any()

    class Lease<T : Any> internal constructor(val generation: Long, val handle: T)

    /** Exact resource snapshot to retain across a potentially blocking drain, not a new owner. */
    class Held<F : Any, A : Any> internal constructor(
        internal val fastbootLease: Lease<F>?, internal val adbLease: Lease<A>?,
    ) {
        val fastboot: F? get() = fastbootLease?.handle
        val adb: A? get() = adbLease?.handle
    }

    private data class State<F : Any, A : Any>(
        val generation: Long, val held: Held<F, A>, val boundInGeneration: Boolean,
    )

    @Volatile private var state = State<F, A>(0L, Held(null, null), false)
    val currentGeneration: Long get() = state.generation
    val fastboot: F? get() = state.held.fastboot
    val adb: A? get() = state.held.adb
    val qualifiedFastbootGeneration: Long get() = state.held.fastbootLease?.generation ?: -1L

    fun advance(): Long = synchronized(admissionLock) {
        val prior = state
        check(prior.generation != Long.MAX_VALUE) { "Device session generation exhausted" }
        (prior.generation + 1).also { state = State(it, prior.held, false) }
    }

    fun bindFastboot(generation: Long, handle: F): Boolean = synchronized(admissionLock) {
        val prior = state
        if (!canBind(prior, generation)) return@synchronized false
        state = State(generation, Held(Lease(generation, handle), null), true)
        true
    }

    fun bindAdb(generation: Long, handle: A): Boolean = synchronized(admissionLock) {
        val prior = state
        if (!canBind(prior, generation)) return@synchronized false
        state = State(generation, Held(null, Lease(generation, handle)), true)
        true
    }

    private fun canBind(prior: State<F, A>, generation: Long): Boolean =
        prior.generation == generation && !prior.boundInGeneration &&
            prior.held.fastbootLease == null && prior.held.adbLease == null

    fun captureFastboot(): Lease<F>? = state.let { current ->
        current.held.fastbootLease?.takeIf { it.generation == current.generation }
    }

    fun captureAdb(): Lease<A>? = state.let { current ->
        current.held.adbLease?.takeIf { it.generation == current.generation }
    }

    fun isCurrent(lease: Lease<*>): Boolean = state.let { current ->
        lease.generation == current.generation &&
            (lease === current.held.fastbootLease || lease === current.held.adbLease)
    }

    fun heldResources(): Held<F, A> = state.held

    /** Call only after retiring the exact resource that was captured before the drain. */
    fun clearDrained(expected: Held<F, A>): Boolean = synchronized(admissionLock) {
        if (state.held !== expected) return@synchronized false
        state = state.copy(held = Held(null, null))
        true
    }

    fun releaseFastboot(generation: Long, handle: F): Boolean = synchronized(admissionLock) {
        val held = state.held
        val binding = held.fastbootLease ?: return@synchronized false
        binding.generation == generation && binding.handle === handle && clearDrained(held)
    }

    fun releaseAdb(generation: Long, handle: A): Boolean = synchronized(admissionLock) {
        val held = state.held
        val binding = held.adbLease ?: return@synchronized false
        binding.generation == generation && binding.handle === handle && clearDrained(held)
    }
}
