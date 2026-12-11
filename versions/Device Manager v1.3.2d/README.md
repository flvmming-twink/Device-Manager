# Device Manager 1.3.2d

Отладочная сборка Android-приложения `ru.misis.devicemanager`, `versionCode 16`. Требуется Android 7.0 или новее.

## Изменения

- Исправлен импорт XLSX, экспортированного приложением, в том числе на Android API 28.
- Ошибки чтения таблицы показываются понятным сообщением на русском языке.
- Старые XLSX-заголовки, QR JSON и текущая cloud create-only политика сохранены.

## APK

[DeviceManager-v1.3.2d-debug.apk](DeviceManager-v1.3.2d-debug.apk) · [SHA256SUMS.txt](SHA256SUMS.txt)

## Документация

[Релиз-ноты](../../shared/RELEASE_1.3.2d.md) · [Frontend](../../docs/Описание_Device%20Manager%20v1.3.2d_ФРОНТЭНД.txt) · [Backend](../../docs/Описание_Device%20Manager%20v1.3.2d_БЭКЭНД.txt)

## Статус проверки

Unit-тесты и debug-сборка прошли. Кандидат ожидает ручного QA. BUG-001 (гонка синхронизации двух клиентов) не проверен; Firestore rules не публиковались.
