#!/usr/bin/env python3
"""REV10 screenshot regressions: permission action, readable navigation and terminal UI."""
from pathlib import Path
from xml.etree import ElementTree as ET
import hashlib
import subprocess

root = Path(__file__).resolve().parents[1]
subprocess.run(['python3', str(root/'tests/check_rev9.py')], cwd=root, check=True)

res = root/'app/src/main/res'
wel = ET.parse(res/'layout/activity_welcome.xml').getroot()
main = ET.parse(res/'layout/activity_main.xml').getroot()
quick = ET.parse(res/'layout/page_fastboot.xml').getroot()
a = '{http://schemas.android.com/apk/res/android}'

def by_id(tree, name):
    hits = [x for x in tree.iter() if x.attrib.get(a+'id') == '@+id/'+name]
    assert len(hits) == 1, 'Missing or duplicated '+name
    return hits[0]

grant = by_id(wel,'tvStorageChip')
assert grant.attrib[a+'layout_width'] == 'match_parent'
assert grant.attrib[a+'clickable'] == 'true'
assert grant.attrib[a+'layout_height'] == 'wrap_content'
assert grant.attrib.get(a+'singleLine') != 'true' and a+'ellipsize' not in grant.attrib
assert int(grant.attrib[a+'minHeight'].removesuffix('dp')) >= 48
assert grant.attrib[a+'text'] == '@string/onboarding_storage_grant'
legacy_ids = {'tvNotificationsChip','tvBatteryChip','riskRow','tvWelcomeStatus','checkboxAgree'}
all_welcome_ids = {x.attrib.get(a+'id') for x in wel.iter()}
for key in legacy_ids:
    assert '@+id/'+key not in all_welcome_ids, 'Dead Welcome control returned: '+key

welcome_code = (root/'app/src/main/java/ru/forum/adbfastboottool/WelcomeActivity.kt').read_text()
assert 'tvStorageChip.setOnClickListener { openStoragePermissionSettings() }' in welcome_code
assert 'Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION' in welcome_code
assert 'PermissionGate.hasStorage(this)' in welcome_code
assert 'if (::tvStorageChip.isInitialized) refreshGateState()' in welcome_code
assert 'R.string.onboarding_storage_granted' in welcome_code
assert 'checkboxAgree' not in welcome_code
assert 'requestNotificationPermissionOrSettings' not in welcome_code
assert 'openBatteryOptimizationSettings' not in welcome_code

terminal = by_id(main,'btnTerminalOpen')
assert terminal.tag.endswith('TextView'), 'MaterialButton min insets wrapped the terminal icon'
assert terminal.attrib[a+'singleLine'] == 'true'
assert terminal.attrib[a+'gravity'] == 'center'
assert by_id(main,'bottomNavigation').attrib[a+'layout_height'] == 'wrap_content'
assert by_id(main,'bottomNavigation').attrib[a+'minHeight'] == '@dimen/navigation_min_height'
title = [x for x in by_id(main,'consoleHeader') if x.attrib.get(a+'id') == '@+id/terminalTarget' and x.attrib.get(a+'text') == '@string/status_no_device']
assert len(title) == 1 and title[0].attrib.get(a+'layout_weight') == '1'
controls = (root/'app/src/main/java/ru/forum/adbfastboottool/TerminalControls.kt').read_text()
keypad = (root/'app/src/main/java/ru/forum/adbfastboottool/TerminalKeypad.kt').read_text()
assert 'TerminalKeypad(' in controls and 'LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)' in keypad
assert 'HorizontalScrollView' not in controls and 'setAutoSizeTextTypeUniformWithConfiguration' in keypad
for key, direction in [('UP', '-1'), ('DOWN', '1')]:
    assert f'KEYCODE_DPAD_{key} -> navigate({direction})' in controls

quick_title = by_id(quick,'tvQuickHeading')
assert quick_title.get(a+'text') == '@string/flash_rev7_quick_header'
assert by_id(quick,'tvMassHeading').get(a+'textSize') == quick_title.get(a+'textSize') == '20sp'
assert by_id(quick,'tvQuickTarget').get(a+'visibility') == 'gone'
assert by_id(quick,'tvQuickSelectedImage').get(a+'visibility') == 'gone'
assert not list(by_id(quick,'fastbootQuickSection'))[0].get(a+'background')
tab_path = root/'app/src/main/java/ru/forum/adbfastboottool/TabController.kt'
tab = tab_path.read_text()
assert 'button.alpha = 1.0f' in tab
assert 'if (selected) R.color.accent else R.color.text_secondary' in tab
assert 'AnimationUtils.loadAnimation(activity, enterAnimation)' in tab
assert 'R.anim.page_enter_forward' in tab and 'R.anim.page_enter_backward' in tab
for name, delta in (('page_enter_forward', '14dp'), ('page_enter_backward', '-14dp')):
    animation = ET.parse(res / 'anim' / f'{name}.xml').getroot()
    assert animation.tag == 'set'
    assert any(node.tag == 'translate' and node.attrib.get(a + 'fromXDelta') == delta for node in animation)
    assert any(node.tag == 'alpha' and node.attrib.get(a + 'duration') == '220' for node in animation)
terminal_controller = (root/'app/src/main/java/ru/forum/adbfastboottool/ConsoleDockController.kt').read_text()
assert 'val easedProgress = progress * progress * (3f - 2f * progress)' in terminal_controller
raw_tab = tab_path.read_bytes()
assert hashlib.sha1(b'blob '+str(len(raw_tab)).encode()+b'\0'+raw_tab).hexdigest() in (
    '0aa32a943be777a49d77b5b1ba525fca11ce2859',
    '96370e0873758e72b72867bb80d4ff00d790a0fe',
    'bc8c321ad2017605dc138ddbd8741ca5c3d1d973',
)

for locale in ('values','values-ru'):
    names = {item.attrib['name']:item.text for item in ET.parse(res/locale/'strings.xml').getroot().findall('string')}
    for key in ('onboarding_storage_grant','onboarding_storage_granted','shell_usb_compact_idle','shell_usb_compact_active'):
        assert key in names, (locale,key)
    assert names['layout_console_title'] in ('TERMINAL','ТЕРМИНАЛ')
    assert names['shell_terminal_icon'] == '>_'

activity = (root/'app/src/main/java/ru/forum/adbfastboottool/MainActivity.kt').read_text()
assert 'R.string.shell_usb_compact_idle' in activity
assert 'R.string.shell_usb_compact_active' in activity
print('PASS REV10: explicit storage action, nonblocking Welcome, compact USB, terminal and tab readability')
