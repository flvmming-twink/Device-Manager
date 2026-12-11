# Device Manager 1.3.2c

Отладочная сборка Android-приложения `ru.misis.devicemanager`, `versionCode 15`. Требуется Android 7.0 или новее.

## Изменения

- Добавлена атомарная первая публикация устройства в общей базе Firestore.
- Конфликтующие локальные карточки сохраняются отдельно и получают явные варианты разрешения.
- Добавлены маркер cloud-карточки и миграция SQLite 4 → 5.
- Форматы JSON QR и XLSX не менялись.
- Firestore rules обновлены в исходниках. Для использования с production Firebase их нужно отдельно опубликовать; из этой сборки правила не развёртывались.

## APK

[DeviceManager-v1.3.2c-debug.apk](DeviceManager-v1.3.2c-debug.apk) · [SHA256SUMS.txt](SHA256SUMS.txt)

## Документация

[Релиз-ноты](../../shared/RELEASE_1.3.2c.md) · [Frontend](../../docs/Описание_Device%20Manager%20v1.3.2c_ФРОНТЭНД.txt) · [Backend](../../docs/Описание_Device%20Manager%20v1.3.2c_БЭКЭНД.txt)
