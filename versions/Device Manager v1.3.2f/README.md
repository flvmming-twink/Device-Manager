# Device Manager 1.3.2f

Android debug APK: package `ru.misis.devicemanager`, `versionCode 18`. Minimum Android version: Android 7.0 (API 24).

## APK

[DeviceManager-v1.3.2f-debug.apk](DeviceManager-v1.3.2f-debug.apk) · [SHA256SUMS.txt](SHA256SUMS.txt)

## Test evidence

- [Firebase Emulator instrumentation report](firebase-emulator-tests.xml): 4 tests, 0 failures, 0 errors, 0 skipped.
- [Unit-test XML reports](unit-test-results/): 55 tests, 0 failures, 0 errors, 0 skipped.
- An installed APK was also used on Android API 28 to import a new Unicode row with empty optional fields.
- Emulator setup and run instructions: [firebase/EMULATOR_TESTS.md](../../firebase/EMULATOR_TESTS.md).

## Documentation

- [Release notes](../../shared/RELEASE_1.3.2f.md)
- [Backend](../../docs/Описание_Device%20Manager%20v1.3.2f_БЭКЭНД.txt)
- [Frontend](../../docs/Описание_Device%20Manager%20v1.3.2f_ФРОНТЭНД.txt)

## QA state

Implementation checks passed; independent analyst QA is pending. The Firebase Emulator Suite used the repository's rules in an isolated demo project. Production Firestore rules were not deployed or tested.
