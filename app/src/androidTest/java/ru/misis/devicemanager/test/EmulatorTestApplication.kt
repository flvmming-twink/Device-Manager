package ru.misis.devicemanager.test

import ru.misis.devicemanager.DeviceManagerApplication

/** Keeps DeviceManagerApplication's repositories available without starting production sync. */
class EmulatorTestApplication : DeviceManagerApplication() {
    override fun onCreate() = Unit
}
