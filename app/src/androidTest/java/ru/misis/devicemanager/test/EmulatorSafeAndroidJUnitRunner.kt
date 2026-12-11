package ru.misis.devicemanager.test

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner

/** Prevents the production Application from starting its configured cloud sync during emulator tests. */
class EmulatorSafeAndroidJUnitRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, appClass: String, context: Context): Application =
        super.newApplication(cl, Application::class.java.name, context)
}
