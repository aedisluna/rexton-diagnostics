# Публикация тестового APK

Обычный debug APK собирается без R8/minify. Размер файла не меняем ради загрузки. Отмена уменьшения сохранена в истории. Проверки обычного APK 0.5.0 находятся в `verification/polling-0.5.0.json`; 0.6.0 — в `verification/dtc-0.6.0.json`, 0.6.1 — в `verification/ux-0.6.1.json`, 0.7.0 — в `verification/background-0.7.0.json`, 0.7.1 — в `verification/defaults-0.7.1.json`, 0.7.2 — в `verification/autopoll-0.7.2.json`, 0.7.3 — в `verification/dtc-continuity-0.7.3.json`, 0.7.4 — в `verification/export-0.7.4.json`, 0.7.5 — в `verification/export-0.7.5.json`, текущего 0.8.0 — в `verification/reliability-0.8.0.json`.

Публикуем только в приватный `aedisluna/rexton-diagnostics`. Исходные диагностические архивы, адреса устройств, ключи и локальные настройки в выпуск не входят.

Для новых сборок используем трёхчастный номер версии, например `0.10.0`. С каждым выпуском увеличиваем Android `versionCode`.

## Проверенный порядок

1. Собрать APK, выполнить проверки и сохранить имя, source commit, размер, SHA-256 и сертификат подписи. Проверить, что тег соответствует исходникам APK.
2. Создать черновик GitHub Release для этого тега и загрузить APK вместе с SHA256SUMS.
3. Проверить у обоих assets `state=uploaded`, размер и серверный `digest`.
4. Скачать файлы из черновика через GitHub API с авторизацией и независимо сверить SHA-256.
5. Опубликовать проверенный черновик. Проверить обычные `browser_download_url` с тегом, без временного `untagged-*`.

Базовые команды (PowerShell):

```powershell
gh release upload v0.5.0 dist/RextonDiagnostics-0.5.0-debug.apk --repo aedisluna/rexton-diagnostics
gh release download v0.5.0 --repo aedisluna/rexton-diagnostics --dir dist/published-check-0.5.0
Get-FileHash dist/published-check-0.5.0/RextonDiagnostics-0.5.0-debug.apk -Algorithm SHA256
```

Для приватного репозитория необходим вход в GitHub CLI с доступом к нему. Токены не печатаем и не сохраняем в скриптах.

## Если загрузка обрывается

В MultiPlace использовался Python HTTPS-загрузчик с адресами GitHub из DNS-over-HTTPS, проверкой TLS по исходному имени узла, загрузкой в черновик и повторным скачиванием. Этот способ проверен по сохранённому скрипту и журналу публикации MultiPlace 0.19.7 (APK 80 805 251 байт). В Diary 0.7.1 APK 38 988 663 байта также публиковался с проверкой скачанного файла.

Повторение транспорта MultiPlace для Rexton 20.11.2026 завершилось `RemoteDisconnected`. Разные DNS-ответы Google и Cloudflare для uploads.github.com сами по себе проблему не решили. Это не доказывает ограничение GitHub по размеру файла.

Для отдельного процесса загрузки можно использовать уже работающий локальный прокси, если его адрес установлен из текущей конфигурации/слушающего процесса и доступ к GitHub через него проверен. Адрес и порт нельзя считать постоянными. Настройки Windows, маршрутизацию и конфигурацию VPN для этого менять не требуется. Временные переменные HTTP_PROXY/HTTPS_PROXY должны действовать только в дочернем процессе; после проверки используются обычные команды gh выше.

## Результат 20.11.2026

Обычный APK 0.5.0 успешно загружен через существующий локальный HTTP-прокси командой gh. APK и SHA256SUMS скачаны обратно из черновика и проверены; затем опубликован prerelease. Доказательства: `verification/published-0.5.0.json`. Причина обрывов прямого соединения не установлена; уменьшать приложение для доставки не потребовалось.

[Скачать APK 0.5.0](https://github.com/aedisluna/rexton-diagnostics/releases/download/v0.5.0/RextonDiagnostics-0.5.0-debug.apk)
