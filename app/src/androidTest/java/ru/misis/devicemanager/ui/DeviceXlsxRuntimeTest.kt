package ru.misis.devicemanager.ui

import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.misis.devicemanager.DeviceManagerApplication
import ru.misis.devicemanager.R
import java.io.File

class DeviceXlsxRuntimeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as DeviceManagerApplication
    private val ui by lazy { UiDevice.getInstance(instrumentation) }
    private var activity: DeviceListActivity? = null

    @Before fun clearDatabase() {
        app.repository.clearLocalDatabase()
    }

    @After fun finishActivityAndClearDatabase() {
        activity?.let { screen -> instrumentation.runOnMainSync { screen.finish() } }
        activity = null
        app.repository.clearLocalDatabase()
    }

    @Test fun importsUnicodeWithBlankOptionalFieldsAndReportsDuplicateOnRepeat() {
        val screen = launchList()
        val fixture = selectWorkbook(screen, "qa-unique-unicode.xlsx")
        confirmImport()
        assertSnackbar(context.getString(R.string.import_xlsx_result, 1, 0, 0))

        val imported = app.repository.all().single()
        assertEquals("Проектор Тест", imported.name)
        assertEquals("QA-NEW-001", imported.inventoryNumber)
        assertEquals("МИСИС-Тест", imported.organization)
        assertEquals("Корпус A", imported.building)
        assertEquals("А-101", imported.room)
        assertEquals("", imported.serialNumber)
        assertEquals("Projector", imported.category)
        assertEquals("", imported.responsible)
        assertEquals("", imported.notes)
        assertEquals("", imported.writeOffReason)
        assertEquals("", imported.repairAssignee)
        assertEquals("", imported.repairNotes)
        assertEquals("", imported.repairResult)
        assertEquals(null, imported.repairDueAt)
        val importedHistory = app.repository.history(imported.id)
        assertEquals(1, importedHistory.size)
        assertEquals("IMPORTED", importedHistory.single().eventType)

        selectWorkbook(screen, "qa-unique-unicode.xlsx", fixture)
        confirmImport()
        assertSnackbar(context.getString(R.string.import_xlsx_result, 0, 1, 0))
        assertEquals(listOf(imported), app.repository.all())
        assertEquals(importedHistory, app.repository.history(imported.id))
    }

    @Test fun invalidXlsxAndRequiredFieldLeaveTheDatabaseUnchanged() {
        val screen = launchList()
        selectWorkbook(screen, "qa-unique-unicode.xlsx")
        confirmImport()
        assertSnackbar(context.getString(R.string.import_xlsx_result, 1, 0, 0))
        val before = app.repository.all()
        val historyBefore = before.associate { it.id to app.repository.history(it.id) }

        selectWorkbook(screen, "qa-required-blank.xlsx", expectPreview = false)
        assertTrue(ui.wait(Until.hasObject(By.textContains("заполните название")), TIMEOUT_MS))
        assertEquals(before, app.repository.all())
        assertEquals(historyBefore, before.associate { it.id to app.repository.history(it.id) })

        selectWorkbook(screen, "qa-bad-xml.xlsx", expectPreview = false)
        assertTrue(ui.wait(Until.hasObject(By.text(context.getString(R.string.import_xlsx_error))), TIMEOUT_MS))
        assertEquals(before, app.repository.all())
        assertEquals(historyBefore, before.associate { it.id to app.repository.history(it.id) })
    }

    private fun launchList(): DeviceListActivity {
        val intent = Intent(context, DeviceListActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = instrumentation.startActivitySync(intent) as DeviceListActivity
        activity = launched
        assertTrue(ui.wait(Until.hasObject(By.res(context.packageName, "deviceRoot")), TIMEOUT_MS))
        return launched
    }

    private fun selectWorkbook(
        screen: DeviceListActivity,
        assetName: String,
        existing: File? = null,
        expectPreview: Boolean = true,
    ): File {
        val file = existing ?: File(screen.cacheDir, "device-transfers/$assetName").also { destination ->
            destination.parentFile?.mkdirs()
            instrumentation.context.assets.open(assetName).use { input ->
                destination.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val uri = FileProvider.getUriForFile(screen, "${context.packageName}.fileprovider", file)
        val method = DeviceListActivity::class.java.getDeclaredMethod("readWorkbook", Uri::class.java).apply {
            isAccessible = true
        }
        instrumentation.runOnMainSync { method.invoke(screen, uri) }
        if (expectPreview) {
            assertTrue(ui.wait(Until.hasObject(By.text(context.getString(R.string.import_xlsx_preview_title))), TIMEOUT_MS))
        }
        return file
    }

    private fun confirmImport() {
        clickText(context.getString(R.string.import_action))
    }

    private fun assertSnackbar(text: String) {
        assertTrue("Expected snackbar: $text", ui.wait(Until.hasObject(By.text(text)), TIMEOUT_MS))
    }

    private fun clickText(text: String) {
        val control = ui.wait(Until.findObject(By.text(text)), TIMEOUT_MS)
        assertNotNull("Couldn't find UI text: $text", control)
        control!!.click()
    }

    companion object {
        private const val TIMEOUT_MS = 10_000L
    }
}
