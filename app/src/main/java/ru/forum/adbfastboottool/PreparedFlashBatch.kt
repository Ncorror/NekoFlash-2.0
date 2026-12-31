package ru.forum.adbfastboottool

import java.io.Closeable

/** All snapshots and checks must succeed before the first call to write. A slot expansion
 * can reference the same source twice; it must not reopen that source between targets. */
internal class PreparedFlashBatch<K, V : Closeable> : Closeable {
    private val sources = linkedMapOf<K, V>()

    fun <T> execute(steps: List<T>, key: (T) -> K, prepare: (Int, T) -> V,
                    preflight: (Int, T, V) -> Unit, write: (Int, T, V) -> Unit) {
        check(sources.isEmpty())
        steps.forEachIndexed { index, step ->
            sources.getOrPut(key(step)) { prepare(index, step) }
        }
        // Check the remaining working space *after* all snapshots have been created.
        steps.forEachIndexed { i, step -> preflight(i, step, sources.getValue(key(step))) }
        steps.forEachIndexed { i, step -> write(i, step, sources.getValue(key(step))) }
    }

    override fun close() {
        var failure: Exception? = null
        for (snapshot in sources.values) {
            try { snapshot.close() } catch (e: Exception) {
                val prior = failure
                if (prior == null) failure = e else prior.addSuppressed(e)
            }
        }
        sources.clear()
        failure?.let { throw it }
    }
}
