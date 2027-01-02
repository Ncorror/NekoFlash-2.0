#!/usr/bin/env python3
"""Collect every required installed-app UI screenshot; a missing capture fails CI."""
import argparse
import os
from pathlib import Path
import subprocess

parser = argparse.ArgumentParser()
parser.add_argument('--output', type=Path, required=True)
args = parser.parse_args()
args.output.mkdir(parents=True, exist_ok=True)
names = ['mass-1000-header', 'mass-999-restored', 'converter-rejected-archive'] + [
    f'{configuration}-{page}'
    for configuration in ('portrait', 'large', 'landscape-large')
    for page in ('home', 'quick', 'sideload', 'unlock', 'settings', 'mass-empty', 'tools')
]
names += ['terminal-live', 'terminal-sessions', 'terminal-paste', 'terminal-palette']
names += ['terminal-log-details', 'terminal-settings']
names += ['terminal-command', 'terminal-output', 'terminal-reference', 'terminal-keyboard', 'terminal-landscape', 'import-copying', 'import-cancelled']
names += ['operation-running', 'operation-verify_pending', 'operation-failed', 'operation-success',
          'operation-cancelled', 'operation-interrupted', 'operation-landscape-large', 'operation-cancelling']
names += ['terminal-landscape-ime', 'terminal-rotated-command-landscape', 'terminal-rotated-command-portrait']
names += ['wifi-discovery', 'wifi-manual', 'device-files', 'device-download']
names += [
    'welcome', 'home-expanded', 'usb-panel', 'wifi-pair', 'device-folder-confirm',
    'device-empty', 'device-unavailable', 'mass-source', 'mass-slot', 'mass-mapping', 'mass-mapping-ime',
    'sideload-source', 'quick-source', 'quick-slots', 'settings-language', 'settings-permissions',
    'settings-battery', 'settings-links', 'about', 'reports', 'logs', 'transcript',
    'log-summary', 'export-warning', 'theme-light', 'theme-dark', 'theme-system',
    'before-recents', 'system-recents', 'after-recents',
]
names += ['tools-replace-source', 'tools-super-parts', 'tools-img2simg', 'tools-lpunpack', 'tools-payload-dumper']
names += ['en-dark-' + screen for screen in
          ('home', 'flash', 'mass', 'tools', 'terminal', 'wifi', 'sideload', 'unlock')]
missing = []
for name in names:
    result = subprocess.run([
        'adb', 'exec-out', 'run-as', 'ru.forum.adbfastboottool.dev' + ('.engine' if os.getenv('NEKOFLASH_ENGINE_PREVIEW') == 'true' else '.terminal' if os.getenv('NEKOFLASH_TERMINAL_PREVIEW') == 'true' else ''),
        'cat', f'files/ui-test-output/{name}.png'
    ], timeout=30, capture_output=True)
    data = result.stdout
    if result.returncode or not data.startswith(b'\x89PNG\r\n\x1a\n') or len(data) <= 1000:
        missing.append(name)
        continue
    (args.output / f'{name}.png').write_bytes(data)
assert not missing, f'Missing UI captures: {missing}'
print(f'PASS: collected {len(names)} real interface captures')
