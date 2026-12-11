package ru.misis.devicemanager.test

import android.content.Context
import androidx.test.runner.AndroidJUnitRunner

/** Supplies the real repository API while keeping the production cloud startup disabled in tests. */
class EmulatorSafeAndroidJUnitRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, appClass: String, context: Context) =
        super.newApplication(cl, EmulatorTestApplication::class.java.name, context)
}
