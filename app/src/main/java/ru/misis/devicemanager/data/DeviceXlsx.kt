package ru.misis.devicemanager.data

import android.util.Log
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private const val XLSX_MAIN_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"

data class WorkbookHistory(
    val organization: String,
    val deviceInventoryNumber: String,
    val inventoryNumber: String,
    val deviceName: String,
    val eventType: String,
    val fieldName: String,
    val oldValue: String,
    val newValue: String,
    val occurredAt: Long,
)

data class DeviceWorkbook(val devices: List<Device>, val history: List<WorkbookHistory>)

class DeviceXlsxException(message: String, cause: Throwable? = null) : Exception(message, cause)

private data class XlsxElement(
    val name: String,
    val namespace: String?,
    val attributes: Map<String, String>,
    val children: MutableList<XlsxElement> = mutableListOf(),
    val text: StringBuilder = StringBuilder(),
) {
    fun descendants(localName: String): List<XlsxElement> = buildList {
        fun collect(parent: XlsxElement) {
            parent.children.forEach { child ->
                if (child.namespace == XLSX_MAIN_NS && child.name == localName) {
                    add(child)
                }
                collect(child)
            }
        }
        collect(this@XlsxElement)
    }
}

/** Unformatted XLSX template used for round-trip export and import. */
object DeviceXlsx {
    const val MIME_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

    private val legacyDeviceHeaders = listOf(
        "ID записи", "ID облака", "Название", "Инвентарный номер", "Серийный номер", "Тип", "Организация", "Корпус",
        "Кабинет / аудитория", "Ответственный", "Статус", "Причина списания", "Примечание",
        "Создано (мс)", "Изменено (мс)", "Удалено (мс)",
    )
    private val deviceHeaders = legacyDeviceHeaders + listOf(
        "Этап ремонта", "Приоритет ремонта", "Ответственный за ремонт", "Срок ремонта (мс)",
        "Описание неисправности", "Результат ремонта", "Заявка создана (мс)", "Заявка изменена (мс)",
    )
    private val historyHeaders = listOf(
        "Организация устройства", "Текущий инвентарный номер", "Инвентарный номер события", "Устройство", "Событие", "Поле",
        "Старое значение", "Новое значение", "Дата события (мс)",
    )
    private val deviceHeaderIndex = deviceHeaders.withIndex().associate { it.value to it.index }
    private const val MAIN_NS = XLSX_MAIN_NS
    private const val MAX_ARCHIVE_BYTES = 20 * 1024 * 1024
    private const val MAX_ENTRY_BYTES = 8 * 1024 * 1024
    private const val MAX_DEVICE_ROWS = 5_000
    private const val MAX_HISTORY_ROWS = 25_000
    private const val MAX_XML_DEPTH = 64
    private const val LOG_TAG = "DeviceXlsx"
    private const val INVALID_WORKBOOK_MESSAGE =
        "Не удалось прочитать XLSX. Проверьте файл или выберите таблицу, экспортированную из Device Manager."

    fun write(devices: List<Device>, history: List<WorkbookHistory>, output: OutputStream) {
        ZipOutputStream(output).use { zip ->
            entry(zip, "[Content_Types].xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Default Extension="xml" ContentType="application/xml"/>
                  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                  <Override PartName="/xl/worksheets/sheet2.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                </Types>
            """.trimIndent())
            entry(zip, "_rels/.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                </Relationships>
            """.trimIndent())
            entry(zip, "xl/workbook.xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <workbook xmlns="$MAIN_NS" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets>
                    <sheet name="Оборудование" sheetId="1" r:id="rId1"/>
                    <sheet name="История" sheetId="2" r:id="rId2"/>
                  </sheets>
                </workbook>
            """.trimIndent())
            entry(zip, "xl/_rels/workbook.xml.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
                  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/>
                </Relationships>
            """.trimIndent())
            entry(zip, "xl/worksheets/sheet1.xml", worksheet(sequenceOf(deviceHeaders) + devices.asSequence().map(::deviceValues)))
            entry(zip, "xl/worksheets/sheet2.xml", worksheet(sequenceOf(historyHeaders) + history.asSequence().map(::historyValues)))
        }
    }

    fun read(input: InputStream): DeviceWorkbook {
        try {
            return readWorkbook(input)
        } catch (error: DeviceXlsxException) {
            Log.w(LOG_TAG, "XLSX validation failed (${error.javaClass.simpleName})")
            throw error
        } catch (error: Exception) {
            Log.e(LOG_TAG, "XLSX parsing failed (${error.javaClass.simpleName})")
            throw DeviceXlsxException(INVALID_WORKBOOK_MESSAGE, error)
        }
    }

    private fun readWorkbook(input: InputStream): DeviceWorkbook {
        val entries = readEntries(input)
        val deviceSheet = entries["xl/worksheets/sheet1.xml"]
            ?: fail("В книге нет листа «Оборудование».")
        val sharedStrings = entries["xl/sharedStrings.xml"]?.let(::readSharedStrings).orEmpty()
        val parsedDevices = readRows(deviceSheet, sharedStrings, MAX_DEVICE_ROWS)
        val deviceRows = parseDevices(parsedDevices)
        val history = entries["xl/worksheets/sheet2.xml"]?.let { bytes ->
            val rows = readRows(bytes, sharedStrings, MAX_HISTORY_ROWS)
            parseHistory(rows)
        }.orEmpty()
        return DeviceWorkbook(deviceRows, history)
    }

    private fun deviceValues(device: Device): List<String> = listOf(
        device.id.toString(), device.cloudId.orEmpty(), device.name, device.inventoryNumber, device.serialNumber, device.category, device.organization,
        device.building, device.room, device.responsible, statusLabel(device.status), device.writeOffReason,
        device.notes, device.createdAt.toString(), device.updatedAt.toString(), device.deletedAt?.toString().orEmpty(),
        repairStageLabel(device.repairStage), repairPriorityLabel(device.repairPriority), device.repairAssignee,
        device.repairDueAt?.toString().orEmpty(), device.repairNotes, device.repairResult,
        device.repairCreatedAt?.toString().orEmpty(), device.repairUpdatedAt?.toString().orEmpty(),
    )

    private fun historyValues(row: WorkbookHistory): List<String> = listOf(
        row.organization, row.deviceInventoryNumber, row.inventoryNumber, row.deviceName, row.eventType, row.fieldName,
        row.oldValue, row.newValue, row.occurredAt.toString(),
    )

    private fun worksheet(rows: Sequence<List<String>>): String {
        val body = rows.mapIndexed { rowIndex, values ->
            val rowNumber = rowIndex + 1
            val cells = values.mapIndexed { columnIndex, value ->
                "<c r=\"${columnName(columnIndex + 1)}$rowNumber\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${xml(value)}</t></is></c>"
            }.joinToString("")
            "<row r=\"$rowNumber\">$cells</row>"
        }.joinToString("")
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="$MAIN_NS"><sheetData>$body</sheetData></worksheet>"""
    }

    private fun parseDevices(rows: List<List<String>>): List<Device> {
        requireWorkbook(rows.isNotEmpty(), "На листе «Оборудование» нет строки заголовков.")
        val header = rows.first()
        val legacyFormat = header == legacyDeviceHeaders
        requireWorkbook(legacyFormat || header == deviceHeaders,
            "Строка заголовков не совпадает с шаблоном Device Manager. Используйте экспортированный XLSX-файл.")
        val columnCount = if (legacyFormat) legacyDeviceHeaders.size else deviceHeaders.size
        return rows.drop(1).mapIndexedNotNull { index, cells ->
            val rowNumber = index + 2
            if (cells.all(String::isBlank)) return@mapIndexedNotNull null
            requireWorkbook(cells.size <= columnCount, "Строка $rowNumber: изменён набор столбцов.")
            fun field(name: String) = cells.getOrNull(checkNotNull(deviceHeaderIndex[name])).orEmpty().trim()
            fun optionalTimestamp(name: String): Long? {
                val value = field(name)
                if (value.isBlank()) return null
                return value.toLongOrNull() ?: fail("Строка $rowNumber: неверная дата в поле «$name».")
            }
            val device = Device(
                name = field("Название"), inventoryNumber = field("Инвентарный номер"),
                serialNumber = field("Серийный номер"), category = field("Тип"),
                organization = field("Организация"), building = field("Корпус"),
                room = field("Кабинет / аудитория"), responsible = field("Ответственный"),
                status = parseStatus(field("Статус"), rowNumber), writeOffReason = field("Причина списания"),
                notes = field("Примечание"), createdAt = field("Создано (мс)").toLongOrNull() ?: 0L,
                updatedAt = field("Изменено (мс)").toLongOrNull() ?: 0L,
                deletedAt = field("Удалено (мс)").takeIf(String::isNotBlank)?.toLongOrNull()
                    ?: if (field("Удалено (мс)").isBlank()) null else fail("Строка $rowNumber: неверная дата удаления."),
                repairStage = parseRepairStage(field("Этап ремонта"), rowNumber),
                repairPriority = parseRepairPriority(field("Приоритет ремонта"), rowNumber),
                repairAssignee = field("Ответственный за ремонт"), repairDueAt = optionalTimestamp("Срок ремонта (мс)"),
                repairNotes = field("Описание неисправности"), repairResult = field("Результат ремонта"),
                repairCreatedAt = optionalTimestamp("Заявка создана (мс)"), repairUpdatedAt = optionalTimestamp("Заявка изменена (мс)"),
            ).normalized()
            requireWorkbook(device.repairAssignee.length <= 120 && device.repairNotes.length <= 2000 && device.repairResult.length <= 2000,
                "Строка $rowNumber: превышена допустимая длина полей заявки на ремонт.")
            val invalid = device.invalidFields()
            requireWorkbook(invalid.isEmpty(),
                "Строка $rowNumber: заполните название, инвентарный номер, организацию и кабинет; для списания нужна причина.")
            device
        }
    }

    private fun parseHistory(rows: List<List<String>>): List<WorkbookHistory> {
        if (rows.isEmpty()) return emptyList()
        requireWorkbook(rows.first().take(historyHeaders.size) == historyHeaders && rows.first().size == historyHeaders.size,
            "Строка заголовков листа «История» не совпадает с шаблоном.")
        return rows.drop(1).mapIndexedNotNull { index, cells ->
            if (cells.all(String::isBlank)) return@mapIndexedNotNull null
            requireWorkbook(cells.size <= historyHeaders.size, "Строка ${index + 2} листа «История»: изменён набор столбцов.")
            val event = cells.getOrNull(4).orEmpty().trim()
            val currentInventory = cells.getOrNull(1).orEmpty().trim()
            val inventory = cells.getOrNull(2).orEmpty().trim()
            val organization = cells.getOrNull(0).orEmpty().trim()
            val occurredAt = cells.getOrNull(8)?.toLongOrNull()
            requireWorkbook(organization.isNotBlank() && currentInventory.isNotBlank() && inventory.isNotBlank() &&
                event.isNotBlank() && occurredAt != null && occurredAt > 0,
                "Строка ${index + 2} листа «История»: проверьте организацию, инвентарный номер, событие и дату.")
            WorkbookHistory(
                organization = organization, deviceInventoryNumber = currentInventory, inventoryNumber = inventory,
                deviceName = cells.getOrNull(3).orEmpty(), eventType = event,
                fieldName = cells.getOrNull(5).orEmpty(), oldValue = cells.getOrNull(6).orEmpty(),
                newValue = cells.getOrNull(7).orEmpty(), occurredAt = checkNotNull(occurredAt),
            )
        }
    }

    private fun parseStatus(value: String, rowNumber: Int): DeviceStatus = when (value.trim().uppercase()) {
        "ДЕЙСТВУЮЩЕЕ", "ACTIVE" -> DeviceStatus.ACTIVE
        "НА РЕМОНТ", "NEEDS_REPAIR" -> DeviceStatus.NEEDS_REPAIR
        "СЛОМАН", "BROKEN" -> DeviceStatus.BROKEN
        "НА СПИСАНИЕ", "WRITE_OFF" -> DeviceStatus.WRITE_OFF
        else -> fail("Строка $rowNumber: неизвестный статус «$value».")
    }

    private fun statusLabel(status: DeviceStatus): String = when (status) {
        DeviceStatus.ACTIVE -> "Действующее"
        DeviceStatus.NEEDS_REPAIR -> "На ремонт"
        DeviceStatus.BROKEN -> "Сломан"
        DeviceStatus.WRITE_OFF -> "На списание"
    }

    private fun repairStageLabel(stage: RepairStage): String = when (stage) {
        RepairStage.NONE -> "Нет заявки"
        RepairStage.NEW -> "Новая"
        RepairStage.ASSIGNED -> "Назначена"
        RepairStage.IN_PROGRESS -> "В работе"
        RepairStage.WAITING_PARTS -> "Ожидает запчасти"
        RepairStage.COMPLETED -> "Завершена"
        RepairStage.CANCELLED -> "Отменена"
    }

    private fun parseRepairStage(value: String, rowNumber: Int): RepairStage = when (value.trim().uppercase()) {
        "", "НЕТ ЗАЯВКИ", "NONE" -> RepairStage.NONE
        "НОВАЯ", "NEW" -> RepairStage.NEW
        "НАЗНАЧЕНА", "ASSIGNED" -> RepairStage.ASSIGNED
        "В РАБОТЕ", "IN_PROGRESS" -> RepairStage.IN_PROGRESS
        "ОЖИДАЕТ ЗАПЧАСТИ", "WAITING_PARTS" -> RepairStage.WAITING_PARTS
        "ЗАВЕРШЕНА", "COMPLETED" -> RepairStage.COMPLETED
        "ОТМЕНЕНА", "CANCELLED" -> RepairStage.CANCELLED
        else -> fail("Строка $rowNumber: неизвестный этап ремонта «$value».")
    }

    private fun repairPriorityLabel(priority: RepairPriority): String = when (priority) {
        RepairPriority.LOW -> "Низкий"
        RepairPriority.NORMAL -> "Обычный"
        RepairPriority.HIGH -> "Высокий"
        RepairPriority.URGENT -> "Срочный"
    }

    private fun parseRepairPriority(value: String, rowNumber: Int): RepairPriority = when (value.trim().uppercase()) {
        "", "ОБЫЧНЫЙ", "NORMAL" -> RepairPriority.NORMAL
        "НИЗКИЙ", "LOW" -> RepairPriority.LOW
        "ВЫСОКИЙ", "HIGH" -> RepairPriority.HIGH
        "СРОЧНЫЙ", "URGENT" -> RepairPriority.URGENT
        else -> fail("Строка $rowNumber: неизвестный приоритет ремонта «$value».")
    }

    private fun readEntries(input: InputStream): Map<String, ByteArray> {
        val result = mutableMapOf<String, ByteArray>()
        var totalBytes = 0
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) {
                    val data = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var entryBytes = 0
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        entryBytes += count
                        totalBytes += count
                        requireWorkbook(entryBytes <= MAX_ENTRY_BYTES && totalBytes <= MAX_ARCHIVE_BYTES,
                            "XLSX-файл слишком большой или повреждён.")
                        if (entry.name in ALLOWED_ENTRIES) data.write(buffer, 0, count)
                    }
                    if (entry.name in ALLOWED_ENTRIES) result[entry.name] = data.toByteArray()
                }
                zip.closeEntry()
            }
        }
        requireWorkbook("xl/workbook.xml" in result && "xl/worksheets/sheet1.xml" in result,
            "Это не XLSX-шаблон Device Manager.")
        return result
    }

    private fun readSharedStrings(bytes: ByteArray): List<String> {
        val document = parseXml(bytes)
        requireWorkbook(document.namespace == MAIN_NS, "Структура XLSX-файла повреждена.")
        return document.descendants("si").map { item ->
            item.descendants("t").joinToString("") { it.text.toString() }
        }
    }

    private fun readRows(bytes: ByteArray, sharedStrings: List<String>, maxRows: Int): List<List<String>> {
        val document = parseXml(bytes)
        requireWorkbook(document.namespace == MAIN_NS, "Лист XLSX имеет неизвестный формат.")
        val rowNodes = document.descendants("row")
        requireWorkbook(rowNodes.size <= maxRows + 1, "В таблице слишком много строк (максимум $maxRows).")
        return rowNodes.mapIndexed { rowIndex, row ->
            val cellNodes = row.children.filter { it.namespace == MAIN_NS && it.name == "c" }
            val cells = sortedMapOf<Int, String>()
            for (cell in cellNodes) {
                if (cell.descendants("f").isNotEmpty()) {
                    fail("Формулы в XLSX не поддерживаются. Вставьте в ячейку готовое значение.")
                }
                val column = columnNumber(cell.attributes["r"].orEmpty())
                val rawValue = cell.descendants("v").firstOrNull()?.text?.toString().orEmpty()
                cells[column] = when (cell.attributes["t"]) {
                    "inlineStr" -> cell.descendants("t").joinToString("") { it.text.toString() }
                    "s" -> rawValue.toIntOrNull()?.let(sharedStrings::getOrNull).orEmpty()
                    "b" -> if (rawValue == "1") "TRUE" else "FALSE"
                    else -> rawValue
                }
            }
            val maxColumn = cells.keys.maxOrNull() ?: -1
            if (maxColumn < 0) emptyList() else (0..maxColumn).map { cells[it].orEmpty() }
        }
    }

    private fun parseXml(bytes: ByteArray): XlsxElement {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            setInput(ByteArrayInputStream(bytes), "UTF-8")
        }
        val stack = ArrayDeque<XlsxElement>()
        var root: XlsxElement? = null
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> {
                    requireWorkbook(stack.size < MAX_XML_DEPTH, "XML-файл имеет слишком большую глубину вложенности.")
                    val attributes = buildMap {
                        for (index in 0 until parser.attributeCount) {
                            put(parser.getAttributeName(index), parser.getAttributeValue(index))
                        }
                    }
                    val element = XlsxElement(parser.name, parser.namespace, attributes)
                    if (stack.isEmpty()) {
                        requireWorkbook(root == null, "В XLSX найдено несколько корневых элементов.")
                        root = element
                    } else {
                        checkNotNull(stack.peekLast()).children += element
                    }
                    stack.addLast(element)
                }
                XmlPullParser.TEXT -> stack.peekLast()?.text?.append(parser.text.orEmpty())
                XmlPullParser.END_TAG -> {
                    requireWorkbook(stack.isNotEmpty(), "Структура XLSX-файла повреждена.")
                    stack.removeLast()
                }
                XmlPullParser.DOCDECL -> fail("Документ XLSX не должен содержать DTD.")
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        requireWorkbook(stack.isEmpty() && root != null, "Структура XLSX-файла повреждена.")
        return checkNotNull(root)
    }

    private fun columnNumber(reference: String): Int {
        val letters = reference.takeWhile(Char::isLetter).uppercase()
        requireWorkbook(letters.isNotEmpty(), "В XLSX найдена ячейка без координаты.")
        return letters.fold(0) { number, char -> number * 26 + (char.code - 'A'.code + 1) } - 1
    }

    private fun requireWorkbook(condition: Boolean, message: String) {
        if (!condition) fail(message)
    }

    private fun fail(message: String): Nothing = throw DeviceXlsxException(message)

    private fun columnName(number: Int): String {
        var n = number
        val result = StringBuilder()
        while (n > 0) {
            n--
            result.insert(0, ('A'.code + n % 26).toChar())
            n /= 26
        }
        return result.toString()
    }

    private fun xml(value: String): String = buildString(value.length) {
        value.forEach { char ->
            when (char) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
            else -> if (char == '\t' || char == '\n' || char == '\r' || char >= ' ') append(char)
            }
        }
    }

    private fun entry(zip: ZipOutputStream, name: String, contents: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(contents.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private val ALLOWED_ENTRIES = setOf(
        "xl/workbook.xml", "xl/sharedStrings.xml", "xl/worksheets/sheet1.xml", "xl/worksheets/sheet2.xml",
    )
}
