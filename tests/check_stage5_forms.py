#!/usr/bin/env python3
"""Stage 5: static UI and admission contracts; genuine Kotlin/Android checks remain mandatory."""
from pathlib import Path
from xml.etree import ElementTree as ET

root = Path(__file__).resolve().parents[1]
src = root / 'app/src/main/java/ru/forum/adbfastboottool'
res = root / 'app/src/main/res'
main = (src / 'MainActivity.kt').read_text()
vm = (src / 'DeviceViewModel.kt').read_text()
sparse = (src / 'SparsePanel.kt').read_text()
mapping = (src / 'MassFlashImageMappingDialog.kt').read_text()
adb = (src / 'AdbProtocol.kt').read_text()
a = '{http://schemas.android.com/apk/res/android}'
for layout, resource in [('page_fastboot', 'btnQuickClearImage'),
                         ('page_adb', 'btnClearSideloadSelection'),
                         ('panel_sparse', 'btnClearConverterSelection')]:
    views = list(ET.parse(res / f'layout/{layout}.xml').getroot().iter())
    matches = [v for v in views if v.get(a+'id') == '@+id/'+resource]
    assert len(matches) == 1, resource
    assert matches[0].get('style') == '@style/NekoFileClearButton', resource
style = next(v for v in ET.parse(res/'values/styles.xml').getroot().findall('style')
             if v.get('name') == 'NekoFileClearButton')
attrs = {v.get('name'): v.text for v in style.findall('item')}
assert attrs['android:layout_width'] == '48dp' and attrs['android:layout_height'] == '48dp'
assert 'private fun chooseImageSource(' not in main and 'private fun showFileSelector(' not in main
picker = (src/'FilePickerProblem.kt').read_text()
assert 'Intent.ACTION_OPEN_DOCUMENT' in main and 'DocumentPickerContract(multiple = false)' in sparse
assert 'ActivityResultContracts.OpenDocument()' in picker and 'ActivityResultContracts.OpenMultipleDocuments()' in picker
assert 'resultCode != android.app.Activity.RESULT_OK' in picker and 'documents.any' in picker
assert 'ActivityResultContracts.OpenDocumentTree()' in sparse
assert 'control !== cancel || uri != input || tool != selected' in sparse
assert 'massPicker.invalidate()' in main and 'viewModel.clearFlashQueueDraft()' in main
assert 'FLAG_ALT_FOCUSABLE_IM' in mapping and 'SOFT_INPUT_ADJUST_RESIZE' in mapping
assert mapping.index('repeat(count)') < mapping.index('val dialog =')
assert 'sameFormOwner' in main and 'viewModel.formOwner' in main
assert 'quickSourceGeneration++' in vm and 'clearQuickFlashSource()' in vm
assert 'forgetTemporaryForms()' in vm and 'consumeSelection' in vm
sideload = adb.split('internal fun sideloadZip(',1)[1]
assert sideload.index('validateOpened(opened)') < sideload.index('val localId = allocateStreamId()')
assert 'SideloadPackage.inspect' in vm and 'SideloadPackage.inspect' in main
assert 'sourceDisplayName' in main
for f in ('ConverterSelectionAndroidTest.kt','Stage5MappingImeAndroidTest.kt','Stage5SideloadPackageAndroidTest.kt'):
    assert (root/'app/src/androidTest/java/ru/forum/adbfastboottool'/f).is_file()
print('PASS Stage 5: direct SAF, common 48dp clear controls, task/selection fences, pre-wire Sideload gate and installed regressions')
