package ru.misis.devicemanager.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceXlsxTest {
    @Test fun exportedWorkbookImportsWithUnicodeEmptyOptionalCellsAndHistoryOnApi28() {
        val devices = listOf(
            Device(
                id = 21,
                name = "Проектор Epson",
                inventoryNumber = "МИСИС-001",
                organization = "МИСИС",
                building = "Главный корпус",
                room = "А-101",
                createdAt = 100L,
                updatedAt = 200L,
            ),
            Device(
                id = 22,
                name = "Laptop Dell",
                inventoryNumber = "QA-002",
                organization = "OtherOrg",
                building = "Block B",
                room = "B-12",
                category = "Computer",
                serialNumber = "SN-42",
                responsible = "Иванов Е.Е.",
                notes = "Проверка кириллицы и Latin",
                status = DeviceStatus.BROKEN,
                repairStage = RepairStage.IN_PROGRESS,
                repairPriority = RepairPriority.HIGH,
                repairNotes = "Нет изображения",
                createdAt = 300L,
                updatedAt = 400L,
            ),
        )
        val history = listOf(
            WorkbookHistory("OtherOrg", "QA-002", "QA-002", "Laptop Dell", "EDITED", "room", "B-10", "B-12", 400L),
        )

        val bytes = ByteArrayOutputStream().also { DeviceXlsx.write(devices, history, it) }.toByteArray()
        val imported = DeviceXlsx.read(ByteArrayInputStream(bytes))

        assertEquals(2, imported.devices.size)
        assertEquals("Проектор Epson", imported.devices[0].name)
        assertEquals("МИСИС-001", imported.devices[0].inventoryNumber)
        assertEquals("МИСИС", imported.devices[0].organization)
        assertEquals("", imported.devices[0].serialNumber)
        assertEquals("", imported.devices[0].notes)
        assertEquals("Laptop Dell", imported.devices[1].name)
        assertEquals("Иванов Е.Е.", imported.devices[1].responsible)
        assertEquals(DeviceStatus.BROKEN, imported.devices[1].status)
        assertEquals(RepairStage.IN_PROGRESS, imported.devices[1].repairStage)
        assertEquals(RepairPriority.HIGH, imported.devices[1].repairPriority)
        assertEquals(history, imported.history)
    }

    @Test fun api28ExportThatFailedInManualQaCanBeRead() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/xlsx/api28-export-1.3.2d.xlsx"))
            .use { it.readBytes() }

        val imported = DeviceXlsx.read(ByteArrayInputStream(bytes))

        assertEquals(2, imported.devices.size)
        assertEquals(setOf("QAMonitor", "QADuplicate"), imported.devices.map { it.name }.toSet())
        assertEquals(setOf("МИСИС", "OtherOrg"), imported.devices.map { it.organization }.toSet())
        assertTrue(imported.history.isNotEmpty())
    }

    @Test fun emptyExportCanBeReadAsAnEmptyTemplate() {
        val bytes = ByteArrayOutputStream().also { DeviceXlsx.write(emptyList(), emptyList(), it) }.toByteArray()

        val imported = DeviceXlsx.read(ByteArrayInputStream(bytes))

        assertTrue(imported.devices.isEmpty())
        assertTrue(imported.history.isEmpty())
    }

    @Test fun malformedXmlReturnsLocalizedMessageInsteadOfParserDetails() {
        val bytes = malformedWorkbook()

        val error = try {
            DeviceXlsx.read(ByteArrayInputStream(bytes))
            null
        } catch (caught: DeviceXlsxException) {
            caught
        }

        assertTrue(error?.message.orEmpty().contains("XLSX"))
        assertFalse(error?.message.orEmpty().contains("Unknown"))
        assertFalse(error?.message.orEmpty().contains("parser"))
    }

    @Test fun blankRequiredCellIsRejectedWithLocalizedRowMessage() {
        val bytes = ByteArrayOutputStream().also {
            DeviceXlsx.write(listOf(Device(name = "", inventoryNumber = "DM-1", organization = "МИСИС", room = "101")), emptyList(), it)
        }.toByteArray()

        val error = try {
            DeviceXlsx.read(ByteArrayInputStream(bytes))
            null
        } catch (caught: DeviceXlsxException) {
            caught
        }

        assertTrue(error?.message.orEmpty().contains("Строка 2"))
        assertTrue(error?.message.orEmpty().contains("заполните название"))
    }

    @Test fun legacyHeaderFormatRemainsReadable() {
        val bytes = legacyWorkbook()

        val imported = DeviceXlsx.read(ByteArrayInputStream(bytes))

        assertEquals(1, imported.devices.size)
        assertEquals("Принтер", imported.devices.single().name)
        assertEquals("OLD-1", imported.devices.single().inventoryNumber)
        assertEquals("МИСИС", imported.devices.single().organization)
        assertEquals("101", imported.devices.single().room)
    }

    private fun malformedWorkbook(): ByteArray = ByteArrayOutputStream().also { output ->
        ZipOutputStream(output).use { zip ->
            zipEntry(zip, "xl/workbook.xml", "<workbook/>")
            zipEntry(zip, "xl/worksheets/sheet1.xml", "<worksheet><sheetData>")
        }
    }.toByteArray()

    private fun legacyWorkbook(): ByteArray {
        val headers = listOf(
            "ID записи", "ID облака", "Название", "Инвентарный номер", "Серийный номер", "Тип", "Организация", "Корпус",
            "Кабинет / аудитория", "Ответственный", "Статус", "Причина списания", "Примечание",
            "Создано (мс)", "Изменено (мс)", "Удалено (мс)",
        )
        val values = listOf(
            "7", "legacy-cloud-id", "Принтер", "OLD-1", "", "", "МИСИС", "Главный корпус",
            "101", "", "Действующее", "", "", "100", "200", "",
        )
        val sheet = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>")
            append(row(1, headers))
            append(row(2, values))
            append("</sheetData></worksheet>")
        }
        return ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                zipEntry(zip, "xl/workbook.xml", "<workbook/>")
                zipEntry(zip, "xl/worksheets/sheet1.xml", sheet)
            }
        }.toByteArray()
    }

    private fun row(rowNumber: Int, values: List<String>): String = buildString {
        append("<row r=\"$rowNumber\">")
        values.forEachIndexed { index, value ->
            append("<c r=\"${columnName(index + 1)}$rowNumber\" t=\"inlineStr\"><is><t>")
            append(xml(value))
            append("</t></is></c>")
        }
        append("</row>")
    }

    private fun columnName(number: Int): String {
        var value = number
        val result = StringBuilder()
        while (value > 0) {
            value--
            result.insert(0, ('A'.code + value % 26).toChar())
            value /= 26
        }
        return result.toString()
    }

    private fun xml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun zipEntry(zip: ZipOutputStream, name: String, value: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(value.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }
}
