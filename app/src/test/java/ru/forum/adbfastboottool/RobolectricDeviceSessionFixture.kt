package ru.forum.adbfastboottool

import org.robolectric.util.ReflectionHelpers
import ru.forum.adbfastboottool.device.DeviceSessionOwner

// Test-only adapter for scripted protocol instances. No production setter or shadow session
// state is needed: tests exercise the same generation, identity, and binding rules as the app.
private fun DeviceViewModel.syntheticOwner(): DeviceSessionOwner<FastbootProtocol, AdbProtocol> =
    ReflectionHelpers.getField(this, "deviceSessions")

internal fun DeviceViewModel.syntheticGeneration(): Long = syntheticOwner().currentGeneration

private inline fun DeviceViewModel.replaceSyntheticBinding(
    bind: (DeviceSessionOwner<FastbootProtocol, AdbProtocol>, Long) -> Unit,
) {
    val owner = syntheticOwner()
    synchronized(owner.admissionLock) {
        val prior = owner.heldResources()
        val generation = owner.advance()
        // These are inert handles or already-drained scripted peers, never real USB resources.
        check(owner.clearDrained(prior))
        bind(owner, generation)
    }
}

internal fun DeviceViewModel.bindSyntheticFastboot(protocol: FastbootProtocol) =
    replaceSyntheticBinding { owner, epoch -> check(owner.bindFastboot(epoch, protocol)) }

internal fun DeviceViewModel.bindSyntheticAdb(protocol: AdbProtocol) =
    replaceSyntheticBinding { owner, epoch -> check(owner.bindAdb(epoch, protocol)) }

internal fun DeviceViewModel.clearSyntheticTransport() =
    replaceSyntheticBinding { _, _ -> }
