#!/usr/bin/env bash
# Stage 3.1 acceptance fixtures only. No target phone, network or root.
set -euo pipefail
umask 077
export LC_ALL=C

usage() {
  printf '%s\n' \
    'NekoFlash Local: bash /sdcard/Download/nf-stage31-offline.sh [--large]' \
    'NF_OUT_DIR: existing writable parent (default /sdcard/Download).' \
    '--large also creates a 256 MiB local fixture for progress/cancellation.' \
    'The script creates a fresh directory, never modifies existing files, and does not run UI tests.'
}

large=0
case "${1:-}" in
  '') (( $# == 0 )) || { usage >&2; exit 2; } ;;
  --large) (( $# == 1 )) || { usage >&2; exit 2; }; large=1 ;;
  --help|-h) (( $# == 1 )) || { usage >&2; exit 2; }; usage; exit 0 ;;
  *) usage >&2; exit 2 ;;
esac
for cmd in mktemp dd sha256sum; do
  command -v "$cmd" >/dev/null || { printf 'Missing tool: %s\n' "$cmd" >&2; exit 2; }
done
parent=${NF_OUT_DIR:-/sdcard/Download}
[[ -d $parent && -w $parent ]] || { printf 'Need a writable NF_OUT_DIR.\n' >&2; exit 2; }
cd -P -- "$parent"
out=$(mktemp -d "$PWD/NF-stage31-XXXXXX")
cd -P -- "$out"
printf 'Fixture directory: %s\n' "$PWD"

small_sha=ad7facb2586fc6e966c004d7d1d16b024f5805ff7cb47c7a85dabd8b48892ca7
large_sha=a6d72ac7690f53be6ae46ba88506bd97302a093f7108472bd9efc3cefda06484
wrong_sha=0000000000000000000000000000000000000000000000000000000000000000
dd if=/dev/zero of=hash-4KiB.bin bs=4096 count=1 2>/dev/null
printf '%s  %s\n' "$small_sha" hash-4KiB.bin > EXPECTED.sha256
if (( large )); then
  dd if=/dev/zero of=hash-256MiB.bin bs=1048576 count=256 2>/dev/null
  printf '%s  %s\n' "$large_sha" hash-256MiB.bin >> EXPECTED.sha256
fi
sha256sum -c EXPECTED.sha256

printf '\n%s\n' 'Проверка вручную: Инструменты → SHA-256. Устройство не подключаем.'
printf '%s\n' \
  '1. Выбери hash-4KiB.bin, оставь эталон пустым: ожидается «вычислено», не «совпало».' \
  "2. Тот же файл и эталон из EXPECTED.sha256: $small_sha" \
  "3. Тот же файл и неверный эталон: $wrong_sha" \
  '   Результат должен различать совпадение и несовпадение; исходный файл остаётся.' \
  '4. Закрой проводник без выбора и поверни экран. Не запускай новую проверку автоматически.'
if (( large )); then
  printf '%s\n' \
    '5. Выбери hash-256MiB.bin и один раз попробуй сворачивание/поворот и отмену во время чтения.' \
    '   Если чтение успело завершиться, ожидается известный результат, а не ложная отмена.' \
    '   После отмены новая явная проверка должна стартовать; результат после «Остановить» не переисполняется.' \
    "   При полном чтении: 268435456 байт, эталон $large_sha"
else
  printf '%s\n' '5. Для видимого байтового прогресса и отмены запусти скрипт с --large.'
fi
printf '\n%s\n' 'Фикстуры проверены по SHA-256. UI и аппаратная приёмка этим скриптом не выполнялись.'
