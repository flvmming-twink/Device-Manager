# Изолированная проверка общей базы

Проверки используют Firebase Emulator Suite и два независимых Firebase-клиента. Проект `demo-device-manager` локальный: команда не обращается к production-базе и не публикует правила.

## Требования

- Node.js 20 или новее и npm.
- JDK 21 for the current Firebase Emulator Suite; Android sources remain Java 17 compatible.
- Установленный Android SDK и запущенный Android Emulator.
- Подключённое тестовое устройство с API 28 или новее (`adb devices` должен показывать `device`).

## Запуск в Windows PowerShell

Из корня репозитория выполните:

```powershell
npm ci
powershell -NoProfile -ExecutionPolicy Bypass -File .\firebase\run-firestore-emulator-tests.ps1 -Serial emulator-5554
```

Можно также запустить через npm-обёртку: `npm run test:firestore-emulator -- -Serial emulator-5554`.

В `-Serial` укажите серийный номер подключённого API 28+ эмулятора из `adb devices` (например, `emulator-5554`). Команда собирает APK и тесты, ставит отдельный build type `emulatorTest` на указанное устройство, временно запускает Authentication Emulator на `9099` и Firestore Emulator на `8080`, применяет локальный файл `firebase/firestore.rules`, выполняет instrumentation и завершает Firebase-эмуляторы после теста. Android Emulator подключается к ним через `10.0.2.2`. Скрипт сохраняет raw-вывод и JUnit XML в `app/build/outputs/androidTest-results/connected/emulatorTest/`.

Тестовый runner создаёт `EmulatorTestApplication`, унаследованное от приложения, но не запускает его production cloud sync. При этом тесты сохраняют доступ к настоящим repository API и SQLite. Выделенный build type `emulatorTest` разрешает cleartext только для этого тестового варианта, поскольку локальные Firebase эмуляторы работают по HTTP; основной `debug` и `release` варианты запрещают его. Каждый тест создаёт именованные Firebase-приложения с project ID `demo-device-manager`, двумя анонимными пользователями, отдельными SQLite-файлами и отдельными настройками подключения. CloudSyncManager получает FirebaseApp явно; обычное приложение продолжает использовать FirebaseApp по умолчанию. В рабочем коде нет адреса эмулятора и тесты не используют `app/google-services.json` для подключения.

## Сценарии

`CloudConflictEmulatorTest` проверяет:

- два редактора офлайн создают один нормализованный ключ; после одновременного подключения на сервере остаётся один документ, локальная версия проигравшего сохранена как конфликт, повтор синхронизации и перезапуск не создают дубликатов;
- действие «Создать отдельную карточку» с новым инвентарным номером публикует отдельный документ и переносит локальную историю;
- подтверждение действия «Оставить общую версию» удаляет локального кандидата, сохраняя канонический документ;
- редактирование уже связанной карточки синхронизируется, а одинаковый номер в разных организациях остаётся двумя разными записями.
- отмена основного диалога конфликта и отмена дополнительного подтверждения сохраняют конфликтующую локальную карточку, её историю, локальную строку общей базы и серверный документ-победитель.

`DeviceXlsxRuntimeTest` запускает настоящий экран списка на Android API 28 и проверяет:

- импорт записи с кириллицей/латиницей и пустыми необязательными полями, запись события `IMPORTED` и точный результат повторного импорта как дубликата;
- отказ для пустого обязательного поля и некорректного XML без изменений карточек и истории.

Unit-тесты репозитория дополнительно проверяют, что отмена/ошибка сохранения и попытка удалить локальный конфликт после исчезновения cloud-победителя не приводят к потере записи. Unit-набор для build type `emulatorTest` запускается командой `.\gradlew.bat :app:testEmulatorTestUnitTest`; API 28 instrumentation команда выше выполняет 7 тестов. Результаты Android-тестов доступны в `app/build/outputs/androidTest-results/connected/emulatorTest/`.

На Linux/macOS после установки Firebase CLI можно запустить то же самое вручную:

```bash
firebase emulators:exec --project demo-device-manager --only auth,firestore --non-interactive "./gradlew :app:connectedEmulatorTestAndroidTest"
```

Не заменяйте `demo-device-manager` на `misis-device-manager` и не запускайте `firebase deploy` для этой проверки.
