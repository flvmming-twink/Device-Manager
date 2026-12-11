# Device Manager 1.3.2e

Отладочная сборка Android-приложения `ru.misis.devicemanager`, `versionCode 17`. Требуется Android 7.0 или новее.

## Изменения

- Импортёр XLSX переведён на Android XmlPullParser; исправлена совместимость с Android API 28.
- Сохранены текущий и прежний XLSX-форматы, QR JSON и политика пропуска дубликатов.
- Ошибки импорта показываются по-русски; диагностика не записывает содержимое ячеек.

## APK

[DeviceManager-v1.3.2e-debug.apk](DeviceManager-v1.3.2e-debug.apk) · [SHA256SUMS.txt](SHA256SUMS.txt)

## Документация

[Релиз-ноты](../../shared/RELEASE_1.3.2e.md) · [Frontend](../../docs/Описание_Device%20Manager%20v1.3.2e_ФРОНТЭНД.txt) · [Backend](../../docs/Описание_Device%20Manager%20v1.3.2e_БЭКЭНД.txt)

## Статус проверки

Unit-тесты прошли; сборка-кандидат ожидает ручного round-trip на API 28. BUG-001 P0 не проверен на двух клиентах; Firestore rules не менялись.
