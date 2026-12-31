#!/usr/bin/env python3
"""Metadata/permission separation and shared-source wiring; runtime checks cover real FDs."""
from pathlib import Path
import subprocess
import re

root = Path(__file__).resolve().parents[1]
subprocess.run(['python3', str(root / 'tests/check_rev23.py')], cwd=root, check=True)
java = root / 'app/src/main/java/ru/forum/adbfastboottool'
vm = (java / 'DeviceViewModel.kt').read_text()
main = (java / 'MainActivity.kt').read_text()
selection = (java / 'FirmwareSelection.kt').read_text()
store = (java / 'OperationRecoveryStore.kt').read_text()
assert 'private var quickFlashSource: FirmwareSource?' not in main
assert 'viewModel.quickFlashSource.observe(this)' in main
assert 'viewModel.refreshQuickFlashSource()' in main
assert 'quick-source.properties' in store
assert 'opened.readFullyAt(opened.sizeBytes - 1, probe)' in selection
assert 'actual != expectedSizeBytes' in selection
assert 'descriptor' not in store and 'takePersistableUriPermission' not in store
assert 'registerMassImageLauncher()' in main
# Stage 5 selects the target AFTER either picker returns. Both paths use the
# same mapping dialog; only results belonging to the current form may publish.
gate = (java / 'MassPickerGate.kt').read_text()
assert 'massPicker.save(outState)' in main and 'massPicker = MassPickerGate.restore(savedInstanceState)' in main
assert 'onMassPickerResult(uris, batch = false)' in main and 'onMassPickerResult(uris, batch = true)' in main
assert 'val epoch = massPicker.drain(batch)' in main and 'massPicker.invalidate()' in main
assert 'if (!outstanding || batch != multiple) return null' in gate and 'ticket.takeIf { it == generation }' in gate
assert 'MassFlashImageMappingDialog.epoch(result) != massPicker.generation' in main
assert 'viewModel.retargetFlashQueueItem(old, destination, allowReplace = collisions.isNotEmpty())' in main
assert 'pendingQueueSources[target] != generation' in vm
assert 'generation != quickSourceGeneration' in vm
queue = vm.split('private fun runFlashQueue(')[1].split('private fun formatBytesShort(')[0]
assert 'MassFlashPlan.resolve(draft)' in queue
assert 'batch.execute(resolved' in queue
assert 'expectedSizeBytes = item.source.expectedSizeBytes' in queue
assert 'prepared.sizeBytes != item.source.expectedSizeBytes' in queue
assert 'flashPreparedImage(proto, target, prepared' in queue
batch = (java/'PreparedFlashBatch.kt').read_text()
assert batch.index('sources.getOrPut(key(step)) { prepare(index, step) }') < batch.index('preflight(i, step, sources.getValue(key(step)))') < batch.index('write(i, step, sources.getValue(key(step)))')
assert 'execute.isEnabled = draft.items.isNotEmpty() && sources.pending.isEmpty()' in (java / 'MassFlashQueueUi.kt').read_text()
assert '.copyTo(' not in selection
assert (root / 'app/src/androidTest/AndroidManifest.xml').is_file()
assert 'FirmwareFixtureProvider' not in (root / 'app/src/main/AndroidManifest.xml').read_text()
for name in ('FirmwareSelectionTest', 'FirmwareSelectionLifecycleTest'):
    assert (root / f'app/src/test/java/ru/forum/adbfastboottool/{name}.kt').is_file()
for name in ('build.yml', 'release.yml'):
    assert 'tests/check_rev27.py' in (root / '.github/workflows' / name).read_text()
# Later revisions may add tests; never regress below REV24's 18-test floor.
workflow = (root / '.github/workflows/build.yml').read_text()
required = re.search(r"OK \((\d+) tests\)", workflow)
assert required is not None and int(required.group(1)) >= 18
print('PASS REV24: durable checked Quick source, mixed File/SAF queue, stale-result guards, no automatic replay')
