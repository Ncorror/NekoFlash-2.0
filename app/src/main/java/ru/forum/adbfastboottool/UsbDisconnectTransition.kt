package ru.forum.adbfastboottool

/** Called under the transport transition mutex. A newer request owns final state even
 * if it was submitted while the previous generation was draining active USB calls. */
internal suspend fun disconnectIfLatest(
    requested: Long, latest: () -> Long, drain: suspend () -> Boolean, publish: () -> Unit
) {
    if (requested != latest()) return
    if (drain() && requested == latest()) publish()
}
