#!/usr/bin/env python3
from pathlib import Path
from xml.etree import ElementTree as ET

root = Path(__file__).resolve().parents[1]
java = root / 'app/src/main/java/ru/forum/adbfastboottool'
welcome_file = java / 'TerminalWelcomeMessage.kt'
test_file = root / 'app/src/test/java/ru/forum/adbfastboottool/TerminalWelcomeMessageTest.kt'
local_shell = (java / 'LocalShell.kt').read_text(encoding='utf-8')
vm = (java / 'DeviceViewModel.kt').read_text(encoding='utf-8')
activity = (java / 'MainActivity.kt').read_text(encoding='utf-8')
adapter = (java / 'ConsoleLogAdapter.kt').read_text(encoding='utf-8')
routing = (java / 'TerminalCommandRoutingPolicy.kt').read_text(encoding='utf-8')
welcome = welcome_file.read_text(encoding='utf-8')

assert welcome_file.is_file()
assert test_file.is_file()
assert 'TerminalWelcomeMessage.build(application)' in vm
assert 'val transcript = TerminalTranscript().apply {' in vm and 'private class TerminalTab(' in vm
assert 'private val transcript = TerminalTranscript()\n' not in vm
assert 'item.text == welcomeText' in adapter
assert 'setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)' in adapter
assert 'TextUtils.TruncateAt' not in adapter and 'takeToDisplayWidth' not in welcome
settings = (java/'TerminalSettings.kt').read_text()
assert 'TerminalWelcomeMessage.showReference(screen)' in settings
assert 'setOnCheckedChangeListener { _, checked -> wrap(checked) }' in activity
assert 'wrap(true)' in activity and 'HorizontalScrollView' in activity
res = root / 'app/src/main/res'
a = '{http://schemas.android.com/apk/res/android}'
line = ET.parse(res / 'layout/item_console_line.xml').getroot()
assert line.get(a+'textIsSelectable') == 'true'
assert not any(a+k in line.attrib for k in ('ellipsize', 'maxLines', 'singleLine'))
screen = ET.parse(res / 'layout/activity_main.xml')
header = screen.find(f".//*[@{a}id='@+id/consoleHeader']")
assert screen.find(f".//*[@{a}id='@+id/terminalTools']").get(a+'visibility') == 'gone'
assert header.find(f"*[@{a}id='@+id/terminalTarget']") is not None
inline = screen.find(f".//*[@{a}id='@+id/inlineConsole']")
assert [child.get(a+'id') for child in inline] == ['@+id/rvConsoleOutput', '@+id/consoleInputBar', '@+id/terminalActivityLine']
assert [child.get(a+'id') for child in inline[1]] == ['@+id/terminalPrompt', '@+id/etCommand']
assert 'textMultiLine' in inline[1][1].get(a+'inputType')
assert inline[1][1].get(a+'hint') is None
assert screen.find(f".//*[@{a}id='@+id/btnSend']") is None
for name in ('btnTerminalZoomIn','btnTerminalZoomOut','terminalExtraKeys','terminalStartup'):
    assert 'R.id.'+name in settings
assert 'ui.dp(48), ui.dp(48)' in settings and 'setOnLongClickListener' in settings
for name in ('btnTerminalPalette', 'btnTerminalSettings', 'btnConsoleClose'):
    button = header.find(f"*[@{a}id='@+id/{name}']")
    assert button is not None and button.get(a+'contentDescription')
    assert all(button.get(a+'layout_'+d) == '48dp' for d in ('height','width'))
assert 'NEKO_USE_DEVICE_BINARIES' not in welcome + adapter + local_shell + vm + activity
assert 'device_binaries_enabled' not in local_shell + vm + activity
assert 'isDeviceBinariesEnabled' not in local_shell + vm + activity
assert 'fun configureHome(homeDirectory: File, publicWorkspace: File?)' in local_shell
assert 'Files.createSymbolicLink(alias.toPath(), shared.toPath())' in local_shell
assert 'private val shellExecutable: File = File("/system/bin/sh")' in local_shell
assert 'ProcessBuilder(command)' in local_shell
assert 'val paths = (SYSTEM_PATHS + binDirectory.absolutePath).distinct()' in local_shell
assert 'env["PATH"] = tools?.path(paths) ?: paths.joinToString(":")' in local_shell
assert '"/system/bin", "/system/xbin", "/system_ext/bin", "/vendor/bin"' in local_shell
assert 'listOf(shellPath, "-c", buildString {' in local_shell
assert 'append(hostLine)' in local_shell and 'val cwdStateFile = File.createTempFile(' in local_shell
assert 'cwdStateFile' in local_shell
assert 'env["NEKOFLASH_CWD_FILE"] = cwdStateFile.absolutePath' in local_shell
assert 'append("printf' in local_shell and 'NEKOFLASH_CWD_FILE' in local_shell
assert 'if (nextDirectory != null && nextDirectory != cwd)' in local_shell
assert 'val executable = tools?.bash ?: shellExecutable' in local_shell
assert 'val shellPath = executable.absolutePath' in local_shell
assert 'CWD_MARKER' not in local_shell
assert 'writeExecutable("su"' not in local_shell and 'writeExecutable("run-as"' not in local_shell
assert 'fun submitLocalTerminalScriptCommand(' in vm
assert 'FastbootShellBridge' in vm
assert 'fastbootCommand = ScriptFastbootCommands(proto::cancel) { arguments, directory, lifetime ->' in vm
assert 'bridge?.closeAndAwait()' in local_shell

assert 'fun summary(' in welcome and 'fun showReference(' in welcome
for key in (
    'terminal_welcome_title', 'terminal_welcome_subtitle', 'terminal_welcome_environment',
    'terminal_welcome_host_value', 'terminal_welcome_abi_label', 'terminal_welcome_workspace_value',
    'terminal_welcome_binary_enabled', 'terminal_welcome_time_label', 'terminal_welcome_date_label',
    'terminal_welcome_command_source', 'terminal_welcome_host_route', 'terminal_welcome_adb_route',
    'terminal_welcome_fastboot_route', 'terminal_welcome_local_alias', 'terminal_welcome_mixed_fastboot',
    'terminal_welcome_system_shell', 'terminal_welcome_shell_executable', 'terminal_welcome_shell_path',
    'terminal_welcome_access_value', 'terminal_welcome_help', 'terminal_welcome_help_hint',
    'terminal_welcome_transport',
):
    assert f'R.string.{key}' in welcome, f'missing builder reference: {key}'
assert 'TerminalWelcomeMessage.build(application)' in vm
assert 'val showWelcome = terminalWelcomePending' in activity
assert 'flushConsoleRender(pinToBottom = !showWelcome, pinToTop = showWelcome)' in activity

command_input = activity.split('private fun handleTerminalCommandInput', 1)[1].split('private fun handleInteractiveAdbShellInput', 1)[0]
assert 'Route.Local -> runLocalTerminal(raw, route.command)' in command_input
assert 'Route.Adb -> handleAdbTerminalCommand(route.command)' in command_input
assert 'Route.Fastboot -> handleFastbootTerminalCommand(route.command)' in command_input
assert 'Route.InteractiveAdb' in command_input
local_runner = activity.split('private fun runLocalTerminal(', 1)[1].split('private fun submitLocalTerminal(', 1)[0]
assert 'Shell execution is disabled' not in local_runner
assert 'NEKO_USE_DEVICE_BINARIES' not in local_runner
assert 'terminal_shell_confirm_title' not in local_runner
assert 'MaterialAlertDialogBuilder' not in local_runner
assert 'appendLocalTerminalOutput' in local_runner

for locale in ('values', 'values-ru'):
    resource = ET.parse(root / f'app/src/main/res/{locale}/strings.xml').getroot()
    names = [item.attrib['name'] for item in resource.findall('string')]
    assert len(names) == len(set(names)), f'{locale}: duplicate string resource name'
    for key in (
        'terminal_welcome_title', 'terminal_welcome_subtitle', 'terminal_welcome_environment',
        'terminal_welcome_host_value', 'terminal_welcome_abi_label', 'terminal_welcome_workspace_value',
        'terminal_welcome_binary_enabled', 'terminal_welcome_time_label', 'terminal_welcome_date_label',
        'terminal_welcome_command_source', 'terminal_welcome_host_route', 'terminal_welcome_adb_route',
        'terminal_welcome_fastboot_route', 'terminal_welcome_local_alias', 'terminal_welcome_mixed_fastboot',
        'terminal_welcome_system_shell', 'terminal_welcome_shell_executable', 'terminal_welcome_shell_path',
        'terminal_welcome_access_value', 'terminal_welcome_help', 'terminal_welcome_help_hint',
        'terminal_welcome_transport',
    ):
        item = resource.find(f"string[@name='{key}']")
        assert item is not None and (item.text or '').strip(), f'{locale}: missing {key}'
    welcome_text = ' '.join(
        resource.find(f"string[@name='{key}']").text or ''
        for item in resource.findall('string') if item.attrib.get('name', '').startswith('terminal_welcome_') for key in [item.attrib['name']]
    )
    assert 'export' not in welcome_text.lower()
    assert 'NEKO_USE_DEVICE_BINARIES' not in welcome_text
    help_items = resource.find("string-array[@name='local_terminal_help']")
    assert help_items is not None and len(help_items.findall('item')) >= 4
    help_text = ' '.join(''.join(item.itertext()) for item in help_items.findall('item'))
    assert 'export' not in help_text.lower()
    assert 'adb shell' in help_text.lower()
    assert 'fastboot' in help_text.lower()

for values_file in (root / 'app/src/main/res').glob('values*/*.xml'):
    ET.parse(values_file)

for color_file in (root/'app/src/main/res/values/colors.xml', root/'app/src/main/res/values-notnight/colors.xml'):
    color_root = ET.parse(color_file).getroot()
    colors = {item.attrib['name']: item.text for item in color_root.findall('color')}
    def luminance(code):
        channels = [int(code[i:i+2],16)/255 for i in (1,3,5)]
        r,g,b = [x/12.92 if x <= .04045 else ((x+.055)/1.055)**2.4 for x in channels]
        return .2126*r + .7152*g + .0722*b
    # The same inset color sits behind selected filenames and command panels.
    assert 'chosen -> R.color.accent_soft' in (java / 'AdbDeviceFilesDialog.kt').read_text(encoding='utf-8')
    low, high = sorted([luminance(colors['bg_elevated']), luminance(colors['accent_soft'])])
    assert (high+.05)/(low+.05) >= 4.5, (color_file, 'selected filename')
    for name in ('command', 'success', 'error', 'warning', 'hint', 'system', 'info', 'local_output',
                 'transport', 'fastboot', 'file', 'data', 'operation', 'inventory'):
        bg = 'bg_elevated' if name == 'command' else 'bg_console'
        low, high = sorted([luminance(colors[bg]), luminance(colors['log_'+name])])
        contrast = (high+.05)/(low+.05)
        assert contrast >= 4.5, (color_file, name, contrast)
print('PASS terminal: wrapping intro, selectable output, inline prompt and settings, both palettes, shell and routing')
