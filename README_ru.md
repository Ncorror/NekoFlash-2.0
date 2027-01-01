# NekoFlash 2.0

<p align="center"><a href="https://ncorror.github.io/NekoFlash-2.0/ru/"><img src="docs/assets/nekoflash-beta1-en-dark.webp" width="960" alt="NekoFlash 2.0 — прошивка Android через USB OTG без компьютера"></a></p>

<p align="center"><strong>ADB · Fastboot · Recovery · Sideload</strong><br>Управляй одним Android-телефоном с другого через USB OTG.</p>

<p align="center">
  <a href="https://github.com/Ncorror/NekoFlash-2.0/releases/download/v6.0.0-beta2/NekoFlash-6.0.0-beta2.apk"><img src="docs/assets/readme/download-ru.svg" width="196" height="46" alt="Скачать APK"></a>
  <a href="https://github.com/Ncorror/NekoFlash-2.0/releases/download/v6.0.0-beta2/NekoFlash-6.0.0-beta2.apk.sha256"><img src="docs/assets/readme/checksum-ru.svg" width="142" height="46" alt="SHA-256"></a>
  <a href="https://github.com/Ncorror/NekoFlash-2.0/releases"><img src="docs/assets/readme/releases-ru.svg" width="170" height="46" alt="Все релизы"></a>
</p>
<p align="center">
  <a href="https://ncorror.github.io/NekoFlash-2.0/ru/"><img src="docs/assets/readme/website-ru.svg" width="130" height="46" alt="Сайт"></a>
  <a href="https://t.me/+NR_FiUmvXlViOTUy"><img src="docs/assets/readme/telegram-ru.svg" width="154" height="46" alt="Telegram"></a>
  <a href="https://ncorror.github.io/NekoFlash-2.0/ru/guides/"><img src="docs/assets/readme/guides-ru.svg" width="180" height="46" alt="Руководства"></a>
</p>

<p align="center">Android 8.0+ · USB Host / OTG · Без root на телефоне-хосте<br><a href="README.md">English</a> · <strong>Русский</strong></p>

**Актуальный подписанный релиз:** [6.0.0-beta2](https://github.com/Ncorror/NekoFlash-2.0/releases/tag/v6.0.0-beta2) · versionCode **240** · [APK](https://github.com/Ncorror/NekoFlash-2.0/releases/download/v6.0.0-beta2/NekoFlash-6.0.0-beta2.apk)

NekoFlash превращает Android-телефон или планшет в хост для ADB и Fastboot. Прошивай совместимые образы, отправляй ZIP через Recovery, устанавливай APK, передавай файлы и выполняй команды прямо с телефона. Приложение сохраняет полные журналы операций и поддерживает работу с Mi Account и разблокировкой загрузчика Xiaomi.

## Подключение в три шага

1. **Установи APK на телефон-хост.** Нажми оранжевую кнопку скачивания выше и разреши установку из браузера или файлового менеджера, когда Android попросит.
2. **Подключи второй телефон через USB OTG.** Используй кабель или переходник с передачей данных и разреши NekoFlash доступ к USB-устройству.
3. **Выбери режим на втором телефоне.** Для ADB включи USB-отладку и подтверди RSA-запрос. Для Fastboot загрузи устройство в bootloader. Для Sideload включи ADB Sideload в Recovery.

[Помощь с подключением](https://ncorror.github.io/NekoFlash-2.0/ru/help/#start) · [Как выбрать способ прошивки](https://ncorror.github.io/NekoFlash-2.0/ru/guides/flash-android-without-pc/)

## Возможности

| Инструмент | Что доступно |
| --- | --- |
| **ADB** | Терминал с сохранением stdout в файл на телефоне-хосте (`>` и `>>`), установка APK, Push/Pull и диагностика устройства. |
| **Fastboot** | Quick Flash, очередь образов Mass Flash, информация о разделах и прямые команды. |
| **Recovery / Sideload** | Выбор и очистка ZIP; передача запускается отдельной кнопкой. |
| **Xiaomi** | Вход в Mi Account, управление сессией и сценарий разблокировки загрузчика. |
| **Передача файлов** | Продолжение большого Pull с контрольных точек и итоговая сверка SHA-256. |
| **Центр операций** | Состояние операций и полный экспорт диагностических данных. |

Root на телефоне-хосте не требуется. Операции на втором устройстве зависят от его режима, состояния загрузчика и схемы разделов. NekoFlash поддерживает устройства без A/B-слотов и не предполагает, что слоты есть у всех.

**Статус Xiaomi Unlock:** 22 ноября 2026 года подписанная сборка Alpha15 успешно разблокировала POCO F5 (`marble`) через USB OTG. При последующем подключении Fastboot подтвердил `unlocked=yes`. [Актуальная инструкция](https://ncorror.github.io/NekoFlash-2.0/ru/guides/xiaomi-unlock-without-pc/).

## Что нового в beta2

- Fastboot теперь одинаково определяет размер раздела в сведениях об устройстве и при создании резервной копии.
- Перед очисткой или форматированием проверь точное имя раздела. Если подключение или слот изменятся, NekoFlash остановит операцию и потребуется новое подтверждение.
- При извлечении раздела из OTA приложение отдельно сверяет SHA-256 данных операций и итогового образа, если эти хеши указаны в пакете. При просмотре списка читаются только метаданные.
- При запуске приложение читает журнал операций в фоне. Старый результат больше не скрывает новую ошибку.

## Основные возможности

В терминале можно открыть несколько сеансов. В массовой прошивке выбери сразу несколько образов, проверь предложенные разделы и порядок записи в плане. В «Инструментах» доступны конвертация RAW ↔ Sparse и извлечение из Super и Payload.

- **ADB по Wi-Fi.** Подключи оба телефона к одной сети Wi-Fi. На втором телефоне с Android 11 или новее открой **Для разработчиков → Беспроводная отладка → Сопряжение с помощью кода**. Оставь окно открытым. В NekoFlash нажми **Wi-Fi** рядом с терминалом, введи шесть цифр и нажми **Сопрячь и подключить**. Если код показывают несколько телефонов, выбери нужный. Если код принят, но порт подключения ещё не найден, нажми **Повторить поиск**. Для последнего знакомого телефона доступна кнопка **Подключиться снова**. Поиск останавливается при закрытии окна или сворачивании приложения. Активное подключение поддерживает фоновая служба.
- **Ручное подключение.** Если сеть блокирует поиск, нажми **Дополнительно**. Для подключения укажи адрес и порт с главного экрана беспроводной отладки. Для первого сопряжения выбери **Сопряжение по коду** и используй адрес, порт и шесть цифр из окна сопряжения. [Руководство Android по беспроводной отладке](https://developer.android.com/tools/adb?hl=ru#connect-to-a-device-over-wi-fi).
- **Терминал.** Нажми на номер сессии, чтобы переключиться между сессиями. Лупа помогает найти и вставить команду или путь. Шестерёнка открывает настройки размера текста и дополнительных клавиш. Удерживай текст и перетащи маркеры, чтобы скопировать фрагмент. Ctrl+C прерывает команду. Начальный размер текста — 10 sp. Для команды локальной системной оболочки действует отдельный лимит показа в 200 строк, 8 192 единицы UTF-16 на строку и 65 536 суммарно. При сокращении вывода появится предупреждение. Код завершения сохранится.
- **Где выполняется команда.** В обычной строке `local id` относится к этому телефону, `adb shell id` — к подключённому. Отправляй команды по одной. Для интерактивного режима используй `sh` или `adb shell`. Выйди через `exit` перед сменой устройства. Если на нужном телефоне установлен `su`, доступ можно проверить через `local su -c id` или `adb shell su -c id`. Только `uid=0` в ответе подтверждает root.
- **Передача файлов по ADB.** Нажми на верхнюю строку состояния и выбери **Файлы устройства**. В обычном режиме Android откроется `/sdcard/Download` второго телефона. Чтобы отправить файлы в эту папку, нажми **Отправить на устройство**. Чтобы скачать файл обратно, выбери его в списке и нажми **Скачать на этот телефон**. Копия появится в `Download/NekoFlash`. Для скачивания всей папки требуется подтверждение. В терминале `adb push` и `adb pull` принимают несколько источников и путь к существующей папке назначения последним аргументом. Оба способа работают через USB и Wi-Fi.
- **Массовая прошивка.** Выбери **Несколько образов** и укажи раздел для каждого образа. Для очереди доступны варианты **Текущий**, **A**, **B** и **Все слоты**. Выбор слота учитывает разметку каждого раздела, а явно указанные имена вроде `boot_b` передаются как введены. При подключении Fastboot кнопка **План** показывает точные цели и повторные записи в порядке очереди. В **Операционном центре** видно, что записалось, где произошла ошибка и какие шаги пропущены. Для длинной очереди кнопка **Все шаги** открывает полный список.
- **Быстрая прошивка.** В режиме **Текущий / точный** приложение проверяет активный слот при прошивке раздела с поддержкой A/B. Явно указанные имена вроде `boot_a` используются как введены.

## Интерфейс

<p align="center">
  <a href="docs/assets/beta1/en-dark-flash.png"><img src="docs/assets/beta1/en-dark-flash.png" width="176" alt="Выбор раздела, слота и образа."></a>
  <a href="docs/assets/beta1/en-dark-mass.png"><img src="docs/assets/beta1/en-dark-mass.png" width="176" alt="Проверь раздел для каждого образа перед добавлением в очередь."></a>
  <a href="docs/assets/beta1/en-dark-tools.png"><img src="docs/assets/beta1/en-dark-tools.png" width="176" alt="Размер RAW и свободное место перед конвертацией."></a>
  <a href="docs/assets/beta1/en-dark-terminal.png"><img src="docs/assets/beta1/en-dark-terminal.png" width="176" alt="Локальный терминал с дополнительными клавишами."></a>
</p>

Beta 2 · тестовая сборка №1061 · Android 14 · английский язык · тёмная тема. [Все восемь экранов](https://ncorror.github.io/NekoFlash-2.0/ru/#inside)

## Руководства

- [Прошить Android без компьютера](https://ncorror.github.io/NekoFlash-2.0/ru/guides/flash-android-without-pc/) — выбор между Fastboot-образом, Recovery ZIP и установкой Recovery.
- [ADB с одного Android-телефона на другой](https://ncorror.github.io/NekoFlash-2.0/ru/guides/adb-without-pc/) — подключение, авторизация, терминал, установка APK и передача файлов.
- [Fastboot с телефона](https://ncorror.github.io/NekoFlash-2.0/ru/guides/fastboot-from-android/) — определение устройства и проверка разделов перед операцией.
- [Установить Recovery, TWRP или OrangeFox](https://ncorror.github.io/NekoFlash-2.0/ru/guides/flash-recovery-twrp/) — выбор образа под точную модель и схему разделов.
- [Отправить ZIP через ADB Sideload](https://ncorror.github.io/NekoFlash-2.0/ru/guides/adb-sideload/) — подготовка Recovery и отдельный запуск передачи.
- [Разблокировка загрузчика Xiaomi / Redmi / POCO](https://ncorror.github.io/NekoFlash-2.0/ru/guides/xiaomi-unlock-without-pc/) — требования аккаунта и текущее состояние проверки.

## Подлинность релиза

Скачивай подписанный публичный APK из [GitHub Releases](https://github.com/Ncorror/NekoFlash-2.0/releases/latest). Кнопка **SHA-256** загружает файл с контрольной суммой напрямую.

<details>
<summary>Контрольная сумма APK и состав релиза</summary>

SHA-256 файла `NekoFlash-6.0.0-beta2.apk`:

```text
85e1c5816a6a6c262f7692535187b28428b68dba876d72f4cb94a1fbc2ef390f
```

В релиз входят подписанный APK, файл контрольной суммы и исходники встроенных утилит в архивах `filesystem-tools-source.tar.gz` и `terminal-tools-source.tar.gz`.

</details>

<details>
<summary>Проверки и известные особенности устройств</summary>

[Проверки сборки №1061](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53162421609) · [Подпись и публикация](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53162421482)

- **POCO X3 Pro / vayu:** Fastboot format/wipe и последующая загрузка Android — FIELD PASS.
- **X3 Pro host → X3 Pro target:** повторные Pull/Push 128 МиБ с совпадающим SHA-256 — FIELD PASS.
- **Recovery/Sideload, Mass Flash, переходы ADB/Fastboot и терминал с поворотом:** принятые аппаратные результаты на документированных связках.
- **POCO F7 / onyx как хост:** остаются плавающие ошибки долгого входящего USB-трафика; продолжение Pull сохраняет завершённые контрольные точки.
- **POCO F5 / marble:** Xiaomi Unlock и быстрая прошивка раздела `recovery` — FIELD PASS на Alpha15. В журнале записано `flash:recovery`, а на `has-slot:recovery` загрузчик ответил `Variable Not found`. [Запись аппаратной проверки](docs/testing/PHYSICAL-TEST-EVIDENCE-LEDGER-2026-11-08-RU.md).

[Текущий статус](docs/STATUS.md) · [Аппаратные испытания](docs/HARDWARE_VALIDATION.md) · [Проблемы USB](docs/USB_CONNECTION_TROUBLESHOOTING.md)

</details>

## Помощь, обратная связь и участие

Обсуждение — в [Telegram](https://t.me/+NR_FiUmvXlViOTUy). Ошибку можно [оформить на GitHub](https://github.com/Ncorror/NekoFlash-2.0/issues): укажи модели обоих телефонов, версии Android/прошивки и NekoFlash, шаги воспроизведения и точный результат. При необходимости приложи штатный диагностический ZIP; исходные журналы сохраняются полностью.

Для разработки и проверки начни с [указателя документации](docs/README.md) и [текущего статуса](docs/STATUS.md). [Политика восстановления](docs/PROFESSIONAL_RECOVERY_POLICY.md) · [Безопасность](docs/SECURITY.md) · [Конфиденциальность](PRIVACY.md).

Автор и разработчик — [Ncorror](https://github.com/Ncorror). Участник проекта — [IQ-HARRY7](https://github.com/IQ-HARRY7).

[Apache 2.0](LICENSE) · [Условия использования графики](ASSETS_LICENSE.md) · [Сторонние компоненты](THIRD_PARTY_NOTICES.md) · [История изменений](CHANGELOG.md)
