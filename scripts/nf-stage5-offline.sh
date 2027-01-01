#!/usr/bin/env bash
# Stage 5 single-host acceptance. Based on NF1042-offline.sh.
# All files are synthetic; never flash/install these fixtures. No USB, ADB, fastboot or root.
set -u -o pipefail
umask 077
export LC_ALL=C
help() {
  cat <<'HELP'
NekoFlash Local: bash /sdcard/Download/nf-stage5-offline.sh
Termux: bash nf-stage5-offline.sh --fixtures-only
Termux (native checks): bash nf-stage5-offline.sh --apk /path/debug.apk --sha256 VERIFIED_APK_SHA256
Optional: --tls-local (requires python3, openssl, packaged BusyBox/helper; loopback only).
NF_OUT_DIR: existing writable parent for a new NF-stage5-XXXXXX directory (default /sdcard/Download).
Only input for --apk is the independently verified build; copy the APK SHA from the build report.
No remote phone, network services, root, flash or install. Never flash the resulting fixtures.
HELP
}
apk='' digest='' fixture_only=0 tls=0
while (( $# )); do
  case "$1" in
    --help|-h) help; exit 0 ;;
    --fixtures-only) fixture_only=1; shift ;;
    --tls-local) tls=1; shift ;;
    --apk|--sha256)
      (( $# >= 2 )) || { help; exit 2; }
      if [[ $1 == --apk ]]; then apk=$2; else digest=$2; fi; shift 2 ;;
    *) echo "Unknown option: $1" >&2; help; exit 2 ;;
  esac
done
if [[ -n $apk || -n $digest ]]; then
  [[ -f $apk && $digest =~ ^[A-Fa-f0-9]{64}$ && $fixture_only == 0 ]] || { help; exit 2; }
  actual=$(sha256sum -- "$apk") && [[ ${actual%% *} == "${digest,,}" ]] || { echo 'APK SHA-256 mismatch'; exit 2; }
  # Only extract specific CLI binaries to a fresh PRIVATE executable directory (not /sdcard).
  [[ -n ${TMPDIR:-} && -d $TMPDIR ]] || { echo 'Set TMPDIR to private executable app storage.'; exit 2; }
  bin=$(mktemp -d "$TMPDIR/nf-stage5-bin-XXXXXX") || exit 2
  trap 'rm -rf -- "$bin"' EXIT
  trap 'exit 130' INT; trap 'exit 143' TERM
  case "$(uname -m)" in aarch64|arm64) abi=arm64-v8a;; armv7*|armv8l) abi=armeabi-v7a;; x86_64) abi=x86_64;; i?86) abi=x86;; *) echo 'Unknown ABI'; exit 2;; esac
  for lib in bash busybox tls simg2img images; do
    f=libneko_$lib.so
    unzip -p "$apk" "lib/$abi/$f" >"$bin/$f" && [[ -s "$bin/$f" ]] && chmod 700 "$bin/$f" || exit 2
  done
  for lib in busybox bash simg2img; do ln -s "libneko_$lib.so" "$bin/$lib" || exit 2; done
  for cmd in img2simg lpunpack payload-dumper; do ln -s libneko_images.so "$bin/$cmd" || exit 2; done
  export PATH="$bin:$PATH"
fi
if (( fixture_only && tls )); then help; exit 2; fi
for tool in bash base64 gzip sha256sum mktemp grep tail tee cmp; do
  command -v "$tool" >/dev/null || { echo "Missing: $tool"; exit 2; }
done
if (( ! fixture_only )); then
  for tool in simg2img img2simg lpunpack payload-dumper; do
    command -v "$tool" >/dev/null || { echo "Missing: $tool. Use NekoFlash Local, or Termux with --apk/--sha256; --fixtures-only skips CLI checks."; exit 2; }
  done
fi
parent=${NF_OUT_DIR:-/sdcard/Download}
out=$(mktemp -d "$parent/NF-stage5-XXXXXX") || { echo "Need a writable NF_OUT_DIR"; exit 2; }
cd "$out" || exit 2
echo "Test directory: $PWD"
out=.
hash_ok() {
  local sum
  sum=$(sha256sum "$1") && [[ ${sum%% *} == "$2" ]]
}
fails=0 total=0
testcase() {
  local label=$1; shift; total=$((total+1))
  if "$@"; then echo "PASS $label"; else echo "FAIL $label"; fails=$((fails+1)); fi
}
reject() {
  local name=$1; shift
  if "$@" >"$out/$name.log" 2>&1; then return 1; fi
  tail -n 1 "$out/$name.log"
  grep -qi crc "$out/$name.log" && [[ ! -e "$out/$name.img" ]]
}
{
echo "NekoFlash Stage 5 local | $(uname -m) | UI fixture data only; never flash"
base64 -d <<'DATA' | gzip -dc > good.img || exit 2
H4sIAAAAAAACA+3bd1hNcRzH8d9VkYRr75W9k0pWkpstFRpWolsXId2GFLJHkZkte8sMyc68ZK/M7F1WJCPnJs8Tj/WnJ+/Xc7/39z3n3N9zz+c856/z/E6j9CrPZUKI0sJQCHnGR+hKZZkSFHNAI0Q+qTdMFAAAAAAA4D/gqfByM5VGc7nmsE38u+hL49LcW/mUuFkhTBH1aoFN7OPQ+JbWijQj7QOEHNoJcq4ZAAAAAAAAAAAAAAD/GmO79s0NpDFEqtGLqnd1MrFOsHUMddrtEqF3NNYsT/Qu23VTRnlG2CusVRYyIYYlqhySwpLDnSNdTIsEzzVLHN8jcHFk94CqlWdZWViYZSwR0H5p1xSoxNd3DopLdUwq7fsIxlKlZvZWUqkD1b7KAa5uvztHWeaokzn6Kwe6D/L58xydLHP1sxxTZen1f/gP8ZPf2/1iv3OW3l3p4ebn5fvX193qWyP/PqXaz1vpw20JAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP8eWQ4dXb2cufRzG+QxzJsvv7xAwUKFixQtVrxEyVKly5QtV76CUcVKlatUrVa9Rs1atevUNa5nUt/UzLyBRcNGjZs0tWxm1dy6hcKmZavWbdq2a9/BtqOdvUOnzl0cnZxdunbr3qOnay+33n3clR6eqr79+nsNGDjIe7CP2tfPP2BI4NCg4GHDR4SMHDV6zNhx4ydMnBQaNnlK+NRp02fMnBUxe87cefMXLFwUuXjJ0mXLV6xctXrN2nXrN0Rt3LR5y9Zt0dt37IzZFbt7z959+w8cjDt0+MjRY8c1J07Gnzp95uy58xcuXrp8JeHqtes3bt5KvH3n7r37Dx4+evzk6bPnSckvXr56/Sbl7bvU92kfPn76nE5+8pOf/OQnP/nJT37yk5/85Cf//5DfHwAAAAAAZHssgAAAAAAAIPtTAwAAAACAbO+gRgiZEEIuVeSS8nFxmduGUh3SfH1GoD1mmRIU8wVpss3jVOAAAA==
DATA
base64 -d <<'DATA' | gzip -dc > bad-crc.img || exit 2
H4sIAAAAAAACA+3bdVAUYRjH8ffEQD31DOzEblROERVPPGwRE7BRTk4F444QsVEMEBNssbsVFbAA8xS78+wuFANzT3EGHetPB7+fuefeZ3fvndvfzv61867tpzKPZUKIwkIuhOLLR6SXyi4pICrWIER2qZcbBQAAAAAA+A94qD3drKWxpsKwzyHhdeTZoGT3xroCV0uEqNclznWIuR+c0MhenWxpeoCQzjRBwTUDAAAAAAAAAAAAAOBfY+XUokEWaRwhVeD88h2dq9tfcOwQ7LzDNTzDgRhl1shox9WhozzCW6vttTYyIYYatW2ehDyd5BLham0xZJbSOLaL/4KIzn5lS4epbGyUX5YImL5Mawq04us7B/mlOiiV6X0EK6nepPQqqfT+em+NVze3352jLGU0Sxl9Nf3c++v+PMcs1VzzVMe0qXrzH/5D/OT3Tr/Y75Kqd9f0cvPx9P7r66761ii+T6n3GaDRcVsCAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAwL9Hls4sfYaMmcwzZ8kqz5Y9hyJnrtx5LPLmy1+gYKHCRYoWK17CsmSp0mXKlitfoWKlylWqWlWrXsNaWbOWTW3bOnXr2dVXNbBvqHZo1LhJ02bNW7R0bOXUuk3bdu07OLu4duzUuUvXbt3devR01/Ty0Pbu09fTq1//AQN1em8fX79B/oMDhgwdNnzEyFGBo8cEjR03fkJwyMTQSZOnTJ02PSx8xsxZs+fMnTc/YsHCRYuXLF22fMXKVavXrF23fsPGTZu3RG7dtj0qOmbHzl2798TGxe/dt//AwUOGw0cSjh47fuLkqdNnzp47f+HipctXrl4zXr9x89btO3fv3X/w8NHjJ0+fPU988TLp1es3b5Pfvf/w8RP5yU9+8pOf/OQnP/nJT37yk5/8/0N+P18AAAAAAJDWsQACAAAAAIC0Tw8AAAAAANK8OIMQMiGEQqqIhcXj41O25VLtNXx9RmA6ZpcUEPUZu8dZS1TgAAA=
DATA
cat >inputs.sha256 <<'SUM'
82d7f716da827cfa5ab4ad56a9d320e4b8e6bcb6496550d235c4a15b9693b556  good.img
0e2d33a71b5f7f0d0a04403d84144eea51638a9162e64f033a6d595dbafdad5c  bad-crc.img
SUM
base64 -d <<'DATA' > 'sideload-ui-only.zip' || exit 2
UEsDBBQAAAAIAAAAISogMYnXIwAAACEAAAApAAAATUVUQS1JTkYvY29tL2dvb2dsZS9hbmRyb2lkL3VwZGF0ZS1iaW5hcnnz8w9RcI1wdQ4NcXTycdVTCPVUCHENDlFwcQxxVPD384kEAFBLAwQUAAAACAAAACEqxr9zSiEAAAAfAAAAKgAAAE1FVEEtSU5GL2NvbS9nb29nbGUvYW5kcm9pZC91cGRhdGVyLXNjcmlwdPPzD1FwVAh2DvIMCNFTCPVUCHENDlFwcQxxVPD384kEAFBLAQIUAxQAAAAIAAAAISogMYnXIwAAACEAAAApAAAAAAAAAAAAAACAAQAAAABNRVRBLUlORi9jb20vZ29vZ2xlL2FuZHJvaWQvdXBkYXRlLWJpbmFyeVBLAQIUAxQAAAAIAAAAISrGv3NKIQAAAB8AAAAqAAAAAAAAAAAAAACAAWoAAABNRVRBLUlORi9jb20vZ29vZ2xlL2FuZHJvaWQvdXBkYXRlci1zY3JpcHRQSwUGAAAAAAIAAgCvAAAA0wAAAAAA
DATA
base64 -d <<'DATA' > 'not-an-update.apk' || exit 2
UEsDBBQAAAAIAAAAISow4wzmHQAAABsAAAATAAAAQW5kcm9pZE1hbmlmZXN0LnhtbAv1VHDzjAgJDXK1UsjLL1HIzCsuSczJSUzKSQUAUEsDBBQAAAAIAAAAISoT8D6kEAAAAA4AAAALAAAAY2xhc3Nlcy5kZXjLyy9RSFRISa1QSMvMSQUAUEsBAhQDFAAAAAgAAAAhKjDjDOYdAAAAGwAAABMAAAAAAAAAAAAAAIABAAAAAEFuZHJvaWRNYW5pZmVzdC54bWxQSwECFAMUAAAACAAAACEqE/A+pBAAAAAOAAAACwAAAAAAAAAAAAAAgAFOAAAAY2xhc3Nlcy5kZXhQSwUGAAAAAAIAAgB6AAAAhwAAAAAA
DATA
base64 -d <<'DATA' > 'renamed-apk.zip' || exit 2
UEsDBBQAAAAIAAAAISow4wzmHQAAABsAAAATAAAAQW5kcm9pZE1hbmlmZXN0LnhtbAv1VHDzjAgJDXK1UsjLL1HIzCsuSczJSUzKSQUAUEsDBBQAAAAIAAAAISoT8D6kEAAAAA4AAAALAAAAY2xhc3Nlcy5kZXjLyy9RSFRISa1QSMvMSQUAUEsBAhQDFAAAAAgAAAAhKjDjDOYdAAAAGwAAABMAAAAAAAAAAAAAAIABAAAAAEFuZHJvaWRNYW5pZmVzdC54bWxQSwECFAMUAAAACAAAACEqE/A+pBAAAAAOAAAACwAAAAAAAAAAAAAAgAFOAAAAY2xhc3Nlcy5kZXhQSwUGAAAAAAIAAgB6AAAAhwAAAAAA
DATA
base64 -d <<'DATA' > 'truncated.zip' || exit 2
UEsDBBQAAAAIAAAAISogMYnXIwAAACEAAAApAAAATUVUQS1JTkYvY29tL2dvb2dsZS9hbmRyb2lkL3VwZGF0ZS1iaW5hcnnz8w9RcI1wdQ4NcXTycdVTCPVUCHENDlFwcQxxVPD384kEAFBLAwQUAAAACAAAACEqxr9zSiEAAAAfAAAAKgAAAE1FVEEtSU5GL2NvbS9nb29nbGUvYW5kcm9pZC91cGRhdGVyLXNjcmlwdPPzD1FwVAh2DvIMCNFTCPVUCHENDlFwcQxxVPD384kEAFBLAQIUAxQAAAAIAAAAISogMYnXIwAAACEAAAApAAAAAAAAAAAAAACAAQAAAABNRVRBLUlORi9jb20vZ29vZ2xlL2FuZHJvaWQvdXBkYXRlLWJpbmFyeVBLAQIUAxQAAAAIAAAAISrGv3NKIQAAAB8AAAAqAAAAAAAAAAAAAACAAWoAAABNRVRBLUlORi9jb20vZ29vZ2xlL2FuZHJvaWQvdXBkYXRlci1zY3JpcHRQSwUGAA==
DATA
base64 -d <<'DATA' > 'not-an-update.zip' || exit 2
UEsDBBQAAAAIAAAAISruQOUFCQAAAAcAAAAJAAAAcGhvdG8uanBnS8usKCktSgUAUEsBAhQDFAAAAAgAAAAhKu5A5QUJAAAABwAAAAkAAAAAAAAAAAAAAIABAAAAAHBob3RvLmpwZ1BLBQYAAAAAAQABADcAAAAwAAAAAAA=
DATA
base64 -d <<'DATA' | gzip -dc > payload.bin || exit 2
H4sIAAAAAAACA+3Y+VtUVRgH8DPDnZUZZhi2QbbLNsgmCCIKCJxzUSQgFyRkEUYWWYWLYApKTEqGSooiSUo5BgoqqCiWKQXplIRopGSYmGMORAp0DTAUkOaJ3/EP6L4/nPOc53m/5z2fXw+xCUaCmWLObAyBdsGkCjzjBIOPJebk5PvIuAoFQ4IPX3FqHCnqvw39TY4N3goZc8trTe3csDVa2BFcx7aIi0FuXCAG2iTC28e6Flisub+qzswgO9tpsilcf6hkd91ZScb+YeGLwecVHpi2lYG8uFyxApemIby824F7xLhTR/Cwp86ylfR3vVFQ+ron0+NVPdUe23+YqQ3oiBnalamNCbls8QAuBdojQ8zISOBjyfmJOT72XAUueeNo5K4NadMHWAgvFp68ydTf12CzK1z2KGpjIRneVnnuhGW75PEp05TYg9Uzz8xLT80GDKYOxmJzuDy+rkCoJxLrSwwMjYxNpKZzzMwtLK1waxtbO3uZw1xHJ2cX13lu7vM9PBd4LfRetNjH12+Jf0AgRETQ0mXBy0PeCg0Lf3vFylWrI9ZEvhO1NjomNm5dfIJ8fWJScsqG1LT0jMysjdk5ZO6mvPzN727ZWlC4bXvRe8WK93fsLPlg14elu/fsLfto3/7yAwcrDlV+fLjqkyNHqz/97Jjy+Oc1tSdO1tWfOn2mofHsufNNFy42X/riy8tfXbna8vU3rW3fXruu+u77G+0/dNzsvHX7x66f7tzt/vneLz33f33Q+/C3R+rHvz/R9PX/MfDn02eDQ8N/Uc//Hhkde/HP+MtXE5NTr6dpP+2n/bSf9tN+2k/7aT/tp/20n/bT/v+Df8q7cG0MAFj/veZlTGDNMAYA5Lv11aitpsHcdcA6Z6L1dU1TfN94wIXTssjxNBKSRnprljfmaiqdpi5tHn1CjD69JwJgSHTnTLzTfVfACFIEau/g5mcXNalSJ/77fMGiY1BM2uL5MFoWEd3xsssRAM70G6tLJ16btWtjuAMDMEtJ5KAK8BSzdPDcQRjA2mbpwKqADDDls42JjAwMm/UOAEQDgQgTu+/ADAPUOzFzawaPuxJdk1qNE8hcTJViQTbQgKtcilz0yTIs2RaacdXByE+fKsdK7KAtDw9BYRLyEFZrD5158lAUJ6GqMJUMevKU4SjLgKzGNA7Ql6degbYbUEoWNhcSfHwVKjMka1l2jjCUL49A1YZUPSvICUbwlZGowYhsYCU7w1i+Ogq1GFHnWSUuMEkXj0adxmQzq9YVZurKY1GvMXWZpZoH83SV69CgCdnC0rjBbbrqBDRpQrWxMXe4U4CvJwRSUsW2mw/3CuRJhLmUamcHecAKgTKFcDElO9nJnvCoQJ1K+JlSXeySBbBGiKcTYXPIbnatFzwjlGcScXOoHrZqIbwoVG4ksszIXrbGG14VqnOI7WaUmoMtgtf18FyizJzUcOwWw5t68jyi2pwa4AT5wLt6ys1EgwU5yEn2hQ/01FuIFguK4pT4wScivIDotCRHObVL4DORfBvRa0mNc1T+cESkLCIGrchJjiYATojUxcTkPM0e8rh15Yhy9b+I5mphIRQAAA==
DATA
mkdir duplicates || exit 2
cp good.img boot.img && cp good.img duplicates/boot.img && cp good.img "unknown-target.img" || exit 2
cat > UI-CHECKLIST-RU.txt <<'NOTE'
Синтетические образы: только выбор, не прошивать/не устанавливать. Второй телефон отключён.
1. Быстрая: поле сразу открывает Файлы Android. Выбери boot.img, отмена следующего выбора сохраняет его.
   Вкладка/сворачивание/поворот сохраняют выбор; × убирает имя, размер и состояние, исходник остаётся.
2. Массовая: Один образ и Несколько образов. boot.img автоматически → boot. unknown-target.img → список/ручной ввод.
   Тап по полю открывает клавиатуру; введи имя, прокрути при открытой IME. Отредактируй раздел уже в очереди.
   Добавь duplicates/boot.img — до замены ожидается предупреждение. Проверь «План», сортировку и удаление строки.
   «Очистить всё»: сначала отмена (очередь прежняя), потом подтверждение (пуста).
3. Sideload: sideload-ui-only.zip имеет маркеры recovery; проверяется как ZIP, БЕЗ отправки.
   not-an-update.apk, renamed-apk.zip, not-an-update.zip и truncated.zip отвергаются; Start недоступен. Не запускать recovery.
4. Инструменты (Sparse→RAW, RAW→Sparse, Super, Payload): выбери good.img, raw.img, good.img и payload.bin соответственно.
   Сброс × во время и после preview очищает выбор, размеры, список разделов, кнопку запуска; файлы остаются.
   В режиме «только фикстуры» raw.img отсутствует: для RAW используй произвольный синтетический файл 4 КиБ raw-fixture.img.
5. Без устройства можно готовить выбор, но не выполнять прошивку. Проверь длинные имена,
   обе темы, RU/EN, горизонталь/вертикаль и крупный шрифт. Наложений/потери действий нет.
6. Выбери образы и очередь, выйди из задачи и запусти заново отдельно: временных образов нет. Явно сохранённый план не удалён.
   Не путай с возвратом через недавние, поворотом или возвратом из SAF: там выбор сохраняется.
7. Подтверждение очистки после успешного flash, сохранения после отмены/error и аппаратного Fastboot — отдельно.
   Нельзя засчитывать по результатам этого скрипта. В отчёте запиши сборку, Android/ABI и наблюдения.
NOTE
dd if=/dev/zero of=raw-fixture.img bs=4096 count=1 2>/dev/null || exit 2
cp good.img "Длинное имя — копия исходного образа для замены и проверки ручного ввода Stage 5.img" || exit 2
if (( fixture_only )); then
  sha256sum -c inputs.sha256 || exit 2
  echo 'FIXTURES READY. Native/TLS/UI tests NOT executed.'
  exit 0
fi
for tool in bash simg2img img2simg lpunpack payload-dumper; do command -v "$tool"; done
testcase inputs sha256sum -c inputs.sha256
raw=0d37c0d305607228b494690c15272f024a54c3e0df40a781a79b7376b3c2eb57
testcase unpack lpunpack -p vendor_a --single good.img "$out/vendor.img"
testcase vendor-hash hash_ok "$out/vendor.img" 0c6340d0ceddb2aa6757efab90aea89460950e169c900908d058d53560b4df28
testcase expand simg2img good.img "$out/raw.img"
testcase raw-hash hash_ok "$out/raw.img" "$raw"
testcase compress img2simg "$out/raw.img" "$out/sparse.img"
testcase expand-again simg2img "$out/sparse.img" "$out/again.img"
testcase round-trip hash_ok "$out/again.img" "$raw"
testcase reject-lp reject badlp lpunpack -p vendor_a --single bad-crc.img "$out/badlp.img"
testcase reject-raw reject badraw simg2img bad-crc.img "$out/badraw.img"
long="Тест NekoFlash Stage 5 — длинное имя образа для проверки выбора файла и поворота экрана — только для теста.img"
testcase unicode-path simg2img good.img "$long"
testcase content cmp "$long" raw.img
testcase bash-braces bash -c 'a=({1..8}); [[ ${#a[@]} == 8 && ${a[7]} == 8 ]]'
testcase payload-extract payload-dumper -p dtbo --single payload.bin extracted-dtbo.img
# SHA-256 of bytes 0..255 repeated 16 times (independent of APK).
testcase payload-content hash_ok extracted-dtbo.img c8f5d0341d54d951a71b136e6e2afcb14d11ed8489a7ae126a8fee0df6ecf193
if (( tls )); then
  tls_local() {
    command -v python3 >/dev/null && command -v openssl >/dev/null && command -v busybox >/dev/null || {
      echo 'Missing python3/openssl/packaged busybox for --tls-local'; return 1; }
    python3 - <<'PYSSL'
import http.server, os, pathlib, ssl, threading, tempfile, subprocess
with tempfile.TemporaryDirectory() as d:
    p=pathlib.Path(d)
    for name in ('trusted','untrusted'):
        subprocess.run(['openssl','req','-x509','-newkey','rsa:2048','-nodes','-days','1',
            '-subj','/CN=stage5-loopback','-addext','subjectAltName=IP:127.0.0.1',
            '-keyout',str(p/(name+'.key')),'-out',str(p/(name+'.pem'))],
            check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(200); self.send_header('Content-Length','7'); self.end_headers(); self.wfile.write(b'nf-test')
        def log_message(self,*args): pass
    with http.server.HTTPServer(('127.0.0.1',0),Handler) as server:
        ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); ctx.load_cert_chain(p/'trusted.pem',p/'trusted.key')
        server.socket=ctx.wrap_socket(server.socket,server_side=True)
        worker=threading.Thread(target=server.serve_forever,daemon=True); worker.start()
        try:
            for name in ('trusted','untrusted'):
                env={**os.environ,'NEKO_TLS_CA_FILE':str(p/(name+'.pem'))}
                for key in list(env):
                    if key.lower().endswith('_proxy'): env.pop(key)
                r=subprocess.run(['busybox','wget','-O','-',f'https://127.0.0.1:{server.server_port}/'],
                    capture_output=True,env=env,timeout=10)
                if name=='trusted':
                    if r.returncode or r.stdout!=b'nf-test': raise SystemExit('FAIL trusted loopback TLS')
                elif r.returncode==0 or r.stdout or b'certificate' not in r.stderr.lower():
                    raise SystemExit('FAIL untrusted loopback TLS (must be a certificate error)')
        finally: server.shutdown(); worker.join()
PYSSL
  }
  testcase local-tls tls_local
else
  echo 'SKIP optional --tls-local (no server started, no TLS claim)'
fi
echo "Failures: $fails / $total"
(( fails == 0 ))
} 2>&1 | tee "$out/result.txt"
status=("${PIPESTATUS[@]}")
echo "Отчёт: $PWD/result.txt; ручной чек-лист: $PWD/UI-CHECKLIST-RU.txt"
[[ ${status[0]} == 0 && ${status[1]} == 0 ]]
