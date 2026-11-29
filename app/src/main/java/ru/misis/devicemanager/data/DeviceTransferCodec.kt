package ru.misis.devicemanager.data

import org.json.JSONArray
import org.json.JSONObject
import ru.misis.devicemanager.qr.DeviceQrCodec
import ru.misis.devicemanager.qr.QrException
import java.security.MessageDigest

class DeviceTransferException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Versioned, integrity-checked portable snapshots for Android's system share flow. */
object DeviceTransferCodec {
    const val MAX_RECORDS = 250
    const val MAX_PACKET_BYTES = 8 * 1024 * 1024
    private const val TYPE = "dm.devices"
    private const val VERSION = 2

    fun encode(devices: List<Device>): ByteArray {
        if (devices.isEmpty() || devices.size > MAX_RECORDS) throw DeviceTransferException("Можно передать от 1 до $MAX_RECORDS устройств")
        val normalized = devices.map { it.normalized() }
        if (normalized.any { it.invalidFields().isNotEmpty() }) throw DeviceTransferException("В списке есть карточка с незаполненными обязательными полями")
        val records = JSONArray().apply { normalized.forEach { put(transferRecord(it)) } }
        val canonical = records.toString().toByteArray(Charsets.UTF_8)
        val packet = JSONObject().put("type", TYPE).put("v", VERSION).put("count", normalized.size)
            .put("sha256", sha256(canonical)).put("records", records).toString().toByteArray(Charsets.UTF_8)
        if (packet.size > MAX_PACKET_BYTES) throw DeviceTransferException("Передача слишком велика. Разделите её на несколько отправок.")
        return packet
    }

    fun decode(packet: ByteArray): List<Device> {
        if (packet.isEmpty() || packet.size > MAX_PACKET_BYTES) throw DeviceTransferException("Размер передачи выходит за допустимые пределы")
        try {
            val envelope = JSONObject(String(packet, Charsets.UTF_8))
            val version = envelope.getInt("v")
            if (envelope.getString("type") != TYPE || version !in 1..VERSION) {
                throw DeviceTransferException("Формат передачи не поддерживается")
            }
            val records = envelope.getJSONArray("records")
            val count = records.length()
            if (count !in 1..MAX_RECORDS || envelope.getInt("count") != count) {
                throw DeviceTransferException("Некорректное количество карточек")
            }
            val devices = buildList {
                for (index in 0 until count) {
                    val record = records.getJSONObject(index)
                    add(if (version == 1) DeviceQrCodec.readDevice(record) else readTransferRecord(record))
                }
            }
            val canonical = JSONArray().apply {
                devices.forEach { put(if (version == 1) DeviceQrCodec.deviceJson(it) else transferRecord(it)) }
            }
                .toString().toByteArray(Charsets.UTF_8)
            val expected = envelope.getString("sha256").toByteArray(Charsets.US_ASCII)
            val actual = sha256(canonical).toByteArray(Charsets.US_ASCII)
            if (!MessageDigest.isEqual(expected, actual)) throw DeviceTransferException("Контрольная сумма передачи не совпадает")
            return devices
        } catch (error: DeviceTransferException) { throw error }
        catch (error: QrException) { throw DeviceTransferException(error.message ?: "Карточка повреждена", error) }
        catch (error: Exception) { throw DeviceTransferException("Данные передачи повреждены или не поддерживаются", error) }
    }

    private fun transferRecord(device: Device) = DeviceQrCodec.deviceJson(device).apply {
        put("repairStage", device.repairStage.name)
        put("repairPriority", device.repairPriority.name)
        put("repairAssignee", device.repairAssignee)
        put("repairDueAt", device.repairDueAt ?: JSONObject.NULL)
        put("repairNotes", device.repairNotes)
        put("repairResult", device.repairResult)
        put("repairCreatedAt", device.repairCreatedAt ?: JSONObject.NULL)
        put("repairUpdatedAt", device.repairUpdatedAt ?: JSONObject.NULL)
    }

    private fun readTransferRecord(json: JSONObject): Device {
        val base = DeviceQrCodec.readDevice(json)
        fun optionalTime(name: String): Long? {
            val value = json.opt(name)
            if (value == null || value == JSONObject.NULL) return null
            if (value !is Number || value.toLong() <= 0L) throw DeviceTransferException("Некорректная дата в поле $name")
            return value.toLong()
        }
        val assignee = json.optString("repairAssignee", "")
        val notes = json.optString("repairNotes", "")
        val result = json.optString("repairResult", "")
        if (assignee.length > 120 || notes.length > 2000 || result.length > 2000) {
            throw DeviceTransferException("Поля заявки на ремонт превышают допустимую длину")
        }
        val stage = runCatching { RepairStage.valueOf(json.optString("repairStage", "NONE")) }
            .getOrElse { throw DeviceTransferException("Неизвестный этап ремонта") }
        val priority = runCatching { RepairPriority.valueOf(json.optString("repairPriority", "NORMAL")) }
            .getOrElse { throw DeviceTransferException("Неизвестный приоритет ремонта") }
        return base.copy(repairStage = stage, repairPriority = priority, repairAssignee = assignee,
            repairDueAt = optionalTime("repairDueAt"), repairNotes = notes, repairResult = result,
            repairCreatedAt = optionalTime("repairCreatedAt"), repairUpdatedAt = optionalTime("repairUpdatedAt")).normalized()
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
