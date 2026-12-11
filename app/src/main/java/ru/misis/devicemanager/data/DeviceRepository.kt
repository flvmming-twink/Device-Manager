package ru.misis.devicemanager.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject

sealed class SaveResult {
    data class Saved(val device: Device) : SaveResult()
    data class Invalid(val fields: Set<DeviceField>) : SaveResult()
    object DuplicateInventory : SaveResult()
    object Missing : SaveResult()
}

data class BatchImportResult(val added: Int, val duplicates: Int, val historyAdded: Int = 0)
data class AuditScanResult(val expected: Boolean, val alreadyFound: Boolean, val knownDeviceId: Long?)
data class CloudPendingChange(
    val cloudId: String,
    val operation: String,
    val previousCloudId: String?,
    val changedAt: Long,
    val createOnly: Boolean,
    val creationToken: String?,
    val device: Device?,
)
data class CloudConflict(
    val id: Long,
    val cloudId: String,
    val localDevice: Device,
    val remoteDevice: Device,
    val detectedAt: Long,
)
private data class CloudQueueMetadata(
    val previousCloudId: String?,
    val changedAt: Long,
    val createOnly: Boolean,
    val creationToken: String?,
)

/** SQLite is the single source of truth for devices, audit sessions and local history. */
class DeviceRepository(
    context: Context,
    name: String = "device_manager.db",
    private val canMutate: () -> Boolean = { true },
) :
    SQLiteOpenHelper(context.applicationContext, name, null, DATABASE_VERSION) {
    private val dataObservers = CopyOnWriteArrayList<() -> Unit>()
    private val localMutationObservers = CopyOnWriteArrayList<() -> Unit>()

    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        createDevicesTable(db, includeRepairFields = true)
        createDeviceIndex(db)
        createHistoryTables(db)
        createCloudSyncTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        var version = oldVersion
        if (version == 1 && newVersion >= 2) {
            db.execSQL("ALTER TABLE devices RENAME TO devices_v1")
            createDevicesTable(db, includeCloudId = false, includeRepairFields = false)
            db.execSQL("""
                INSERT INTO devices (_id, name, inventory_number, inventory_key, serial_number, category,
                    organization, organization_key, building, room, responsible, notes, status, write_off_reason,
                    created_at, updated_at, deleted_at)
                SELECT _id, name, inventory_number, inventory_key, serial_number, category,
                    organization, organization_key, building, room, responsible, notes, status, write_off_reason,
                    created_at, updated_at, deleted_at FROM devices_v1
            """.trimIndent())
            db.execSQL("DROP TABLE devices_v1")
            createDeviceIndex(db)
            createHistoryTables(db)
            db.execSQL("""
                INSERT INTO device_history (device_id, inventory_number, device_name, event_type,
                    field_name, old_value, new_value, occurred_at)
                SELECT _id, inventory_number, name, 'BASELINE', 'device', '',
                    'История изменений начата в версии 1.1.2; прежние перемещения не записаны', updated_at
                FROM devices
            """.trimIndent())
            version = 2
        }
        if (version == 2 && newVersion >= 3) {
            db.execSQL("ALTER TABLE devices ADD COLUMN cloud_id TEXT")
            db.execSQL("CREATE UNIQUE INDEX devices_cloud_id ON devices(cloud_id) WHERE cloud_id IS NOT NULL")
            createCloudSyncTable(db)
            version = 3
        }
        if (version == 3 && newVersion >= 4) {
            db.execSQL("ALTER TABLE devices ADD COLUMN repair_stage TEXT NOT NULL DEFAULT 'NONE' CHECK(repair_stage IN ('NONE', 'NEW', 'ASSIGNED', 'IN_PROGRESS', 'WAITING_PARTS', 'COMPLETED', 'CANCELLED'))")
            db.execSQL("ALTER TABLE devices ADD COLUMN repair_priority TEXT NOT NULL DEFAULT 'NORMAL' CHECK(repair_priority IN ('LOW', 'NORMAL', 'HIGH', 'URGENT'))")
            db.execSQL("ALTER TABLE devices ADD COLUMN repair_assignee TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE devices ADD COLUMN repair_due_at INTEGER")
            db.execSQL("ALTER TABLE devices ADD COLUMN repair_notes TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE devices ADD COLUMN repair_result TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE devices ADD COLUMN repair_created_at INTEGER")
            db.execSQL("ALTER TABLE devices ADD COLUMN repair_updated_at INTEGER")
            version = 4
        }
        if (version == 4 && newVersion >= 5) {
            db.execSQL("ALTER TABLE devices ADD COLUMN cloud_creation_token TEXT")
            db.execSQL("ALTER TABLE cloud_sync_queue ADD COLUMN create_only INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE cloud_sync_queue ADD COLUMN creation_token TEXT")
            db.execSQL("CREATE TABLE cloud_conflicts (_id INTEGER PRIMARY KEY AUTOINCREMENT, cloud_id TEXT NOT NULL UNIQUE, local_device_id INTEGER NOT NULL, local_payload TEXT NOT NULL, remote_payload TEXT NOT NULL, detected_at INTEGER NOT NULL)")
            val pendingCreates = db.query("cloud_sync_queue", arrayOf("cloud_id"), "operation='UPSERT'",
                null, null, null, null).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            pendingCreates.forEach { cloudId -> db.execSQL(
                "UPDATE cloud_sync_queue SET create_only=1, creation_token=? WHERE cloud_id=?",
                arrayOf(UUID.randomUUID().toString(), cloudId),
            ) }
            version = 5
        }
        check(version == newVersion) { "Unsupported inventory database migration: $oldVersion -> $newVersion" }
    }

    private fun createDevicesTable(
        db: SQLiteDatabase, includeCloudId: Boolean = true, includeRepairFields: Boolean = true,
    ) {
        db.execSQL("""
            CREATE TABLE devices (
              _id INTEGER PRIMARY KEY AUTOINCREMENT,
              name TEXT NOT NULL, inventory_number TEXT NOT NULL, inventory_key TEXT NOT NULL,
              serial_number TEXT NOT NULL, category TEXT NOT NULL,
              organization TEXT NOT NULL, organization_key TEXT NOT NULL,
              building TEXT NOT NULL, room TEXT NOT NULL, responsible TEXT NOT NULL, notes TEXT NOT NULL,
              status TEXT NOT NULL CHECK(status IN ('ACTIVE', 'NEEDS_REPAIR', 'BROKEN', 'WRITE_OFF')),
              write_off_reason TEXT NOT NULL, created_at INTEGER NOT NULL,
              updated_at INTEGER NOT NULL, deleted_at INTEGER,
              ${if (includeCloudId) "cloud_id TEXT, cloud_creation_token TEXT," else ""}
              ${if (includeRepairFields) "repair_stage TEXT NOT NULL DEFAULT 'NONE' CHECK(repair_stage IN ('NONE', 'NEW', 'ASSIGNED', 'IN_PROGRESS', 'WAITING_PARTS', 'COMPLETED', 'CANCELLED')), repair_priority TEXT NOT NULL DEFAULT 'NORMAL' CHECK(repair_priority IN ('LOW', 'NORMAL', 'HIGH', 'URGENT')), repair_assignee TEXT NOT NULL DEFAULT '', repair_due_at INTEGER, repair_notes TEXT NOT NULL DEFAULT '', repair_result TEXT NOT NULL DEFAULT '', repair_created_at INTEGER, repair_updated_at INTEGER," else ""}
              UNIQUE(organization_key, inventory_key)
            )
        """.trimIndent())
    }

    private fun createDeviceIndex(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX devices_status_location ON devices(deleted_at, status, organization_key, building, room)")
    }

    private fun createHistoryTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE device_history (
              _id INTEGER PRIMARY KEY AUTOINCREMENT,
              device_id INTEGER NOT NULL, inventory_number TEXT NOT NULL, device_name TEXT NOT NULL,
              event_type TEXT NOT NULL, field_name TEXT NOT NULL,
              old_value TEXT NOT NULL, new_value TEXT NOT NULL, occurred_at INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX device_history_device_time ON device_history(device_id, occurred_at DESC, _id DESC)")
        db.execSQL("""
            CREATE TABLE room_audits (
              _id INTEGER PRIMARY KEY AUTOINCREMENT,
              organization TEXT NOT NULL, organization_key TEXT NOT NULL,
              building TEXT NOT NULL, room TEXT NOT NULL, room_key TEXT NOT NULL,
              started_at INTEGER NOT NULL, completed_at INTEGER
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE room_audit_items (
              _id INTEGER PRIMARY KEY AUTOINCREMENT,
              audit_id INTEGER NOT NULL REFERENCES room_audits(_id) ON DELETE CASCADE,
              device_id INTEGER, organization TEXT NOT NULL, organization_key TEXT NOT NULL,
              building TEXT NOT NULL, room TEXT NOT NULL, name TEXT NOT NULL,
              inventory_number TEXT NOT NULL, inventory_key TEXT NOT NULL, status TEXT NOT NULL,
              expected INTEGER NOT NULL, found_at INTEGER,
              UNIQUE(audit_id, organization_key, inventory_key)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX room_audit_items_session ON room_audit_items(audit_id, expected, found_at)")
    }

    private fun createCloudSyncTable(db: SQLiteDatabase) {
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS devices_cloud_id ON devices(cloud_id) WHERE cloud_id IS NOT NULL")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS cloud_sync_queue (
              cloud_id TEXT PRIMARY KEY,
              operation TEXT NOT NULL CHECK(operation IN ('UPSERT', 'DELETE')),
              previous_cloud_id TEXT,
              changed_at INTEGER NOT NULL,
              create_only INTEGER NOT NULL DEFAULT 0,
              creation_token TEXT
            )
        """.trimIndent())
        db.execSQL("CREATE TABLE IF NOT EXISTS cloud_conflicts (_id INTEGER PRIMARY KEY AUTOINCREMENT, cloud_id TEXT NOT NULL UNIQUE, local_device_id INTEGER NOT NULL, local_payload TEXT NOT NULL, remote_payload TEXT NOT NULL, detected_at INTEGER NOT NULL)")
    }

    fun addDataObserver(observer: () -> Unit) { dataObservers.addIfAbsent(observer) }
    fun removeDataObserver(observer: () -> Unit) { dataObservers.remove(observer) }
    fun addLocalMutationObserver(observer: () -> Unit) { localMutationObservers.addIfAbsent(observer) }
    fun removeLocalMutationObserver(observer: () -> Unit) { localMutationObservers.remove(observer) }

    private fun notifyChanged(localMutation: Boolean) {
        dataObservers.forEach { runCatching(it) }
        if (localMutation) localMutationObservers.forEach { runCatching(it) }
    }

    private fun requireMutationAccess() {
        check(canMutate()) { "READ_ONLY: владелец базы оставил этому устройству права только на просмотр." }
    }

    @Synchronized fun all(): List<Device> = readableDatabase.query(
        "devices", null, null, null, null, null, "updated_at DESC, _id ASC",
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.device()) } }

    @Synchronized fun find(id: Long): Device? = readableDatabase.query(
        "devices", null, "_id=?", arrayOf(id.toString()), null, null, null,
    ).use { if (it.moveToFirst()) it.device() else null }

    @Synchronized fun history(deviceId: Long): List<DeviceHistory> = readableDatabase.query(
        "device_history", null, "device_id=?", arrayOf(deviceId.toString()), null, null,
        "occurred_at DESC, _id DESC",
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.history()) } }

    @Synchronized fun workbookHistory(devices: List<Device>): List<WorkbookHistory> = devices.flatMap { device ->
        history(device.id).map { entry ->
            WorkbookHistory(
                organization = device.organization, deviceInventoryNumber = device.inventoryNumber,
                inventoryNumber = entry.inventoryNumber,
                deviceName = entry.deviceName, eventType = entry.eventType, fieldName = entry.fieldName,
                oldValue = entry.oldValue, newValue = entry.newValue, occurredAt = entry.occurredAt,
            )
        }
    }.sortedByDescending { it.occurredAt }

    @Synchronized fun save(raw: Device, resolveConflictId: Long? = null): SaveResult {
        requireMutationAccess()
        val device = raw.normalized()
        val errors = device.invalidFields()
        if (errors.isNotEmpty()) return SaveResult.Invalid(errors)
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (resolveConflictId != null && cloudConflict(resolveConflictId) == null) return SaveResult.Missing
            val previous = if (device.id == 0L) null else find(device.id)
            if (device.id != 0L && (previous == null || previous.deletedAt != null)) return SaveResult.Missing
            val identityChanged = previous == null || identity(previous.organization, previous.inventoryNumber) !=
                identity(device.organization, device.inventoryNumber)
            if (identityChanged && hasCloudConflictIdentity(db, device.organization, device.inventoryNumber, resolveConflictId)) {
                return SaveResult.DuplicateInventory
            }
            val now = System.currentTimeMillis()
            val previousCloudId = previous?.cloudId ?: previous?.let(::cloudDeviceId)
            val nextCloudId = cloudDeviceId(device)
            val creationToken = if (previous != null && previousCloudId != nextCloudId) UUID.randomUUID().toString()
                else previous?.cloudCreationToken ?: device.cloudCreationToken ?: UUID.randomUUID().toString()
            val saved = device.copy(createdAt = previous?.createdAt ?: now, updatedAt = now, deletedAt = null,
                cloudId = nextCloudId, cloudCreationToken = creationToken)
            val values = saved.values()
            val id = if (device.id == 0L) db.insertOrThrow("devices", null, values) else {
                db.update("devices", values, "_id=?", arrayOf(device.id.toString()))
                device.id
            }
            val result = saved.copy(id = id)
            if (previous == null) recordHistory(db, result, "CREATED", "device", "", fullLocation(result), now)
            else recordChanges(db, previous, result, now)
            if (resolveConflictId != null && !resolveCloudConflictAsNew(db, resolveConflictId, id)) return SaveResult.Missing
            if (previousCloudId != null && previousCloudId != result.cloudId) queueCloudChange(db, previousCloudId, "DELETE")
            queueCloudChange(db, checkNotNull(result.cloudId), "UPSERT",
                previousCloudId.takeIf { it != result.cloudId },
                createOnly = previous == null || previousCloudId != result.cloudId,
                creationToken = result.cloudCreationToken)
            db.setTransactionSuccessful()
            notifyChanged(localMutation = true)
            return SaveResult.Saved(result)
        } catch (_: SQLiteConstraintException) {
            return SaveResult.DuplicateInventory
        } finally { db.endTransaction() }
    }

    @Synchronized fun updateMany(
        ids: Collection<Long>, location: DeviceLocation?, responsible: String?, status: DeviceStatus?, writeOffReason: String?,
    ): Int {
        requireMutationAccess()
        require(ids.isNotEmpty() && ids.size <= 500) { "Invalid bulk selection" }
        if (location != null) {
            require(location.organization.isNotBlank() && location.room.isNotBlank()) { "Organization and room are required" }
        }
        if (status == DeviceStatus.WRITE_OFF) require(!writeOffReason.isNullOrBlank()) { "Write-off reason is required" }
        val db = writableDatabase
        val now = System.currentTimeMillis()
        var changed = 0
        db.beginTransaction()
        try {
            ids.distinct().forEach { id ->
                val previous = find(id)?.takeIf { it.deletedAt == null } ?: return@forEach
                val next = previous.copy(
                    organization = location?.organization?.trim() ?: previous.organization,
                    building = location?.building?.trim() ?: previous.building,
                    room = location?.room?.trim() ?: previous.room,
                    responsible = responsible?.trim() ?: previous.responsible,
                    status = status ?: previous.status,
                    writeOffReason = when {
                        status == DeviceStatus.WRITE_OFF -> writeOffReason.orEmpty().trim()
                        status != null -> ""
                        else -> previous.writeOffReason
                    },
                    updatedAt = previous.updatedAt,
                    cloudId = cloudDeviceId(previous.copy(
                        organization = location?.organization?.trim() ?: previous.organization,
                        inventoryNumber = previous.inventoryNumber,
                    )),
                ).normalized()
                if (next.invalidFields().isNotEmpty()) throw IllegalArgumentException("Invalid bulk update")
                if (next != previous) {
                    if (identity(previous.organization, previous.inventoryNumber) != identity(next.organization, next.inventoryNumber) &&
                        hasCloudConflictIdentity(db, next.organization, next.inventoryNumber)) {
                        throw IllegalArgumentException("Inventory identity is waiting for conflict resolution")
                    }
                    val oldCloudId = previous.cloudId ?: cloudDeviceId(previous)
                    val saved = next.copy(updatedAt = now, cloudCreationToken =
                        if (oldCloudId != next.cloudId) UUID.randomUUID().toString()
                        else previous.cloudCreationToken ?: UUID.randomUUID().toString())
                    db.update("devices", saved.values(), "_id=?", arrayOf(id.toString()))
                    recordChanges(db, previous, saved, now)
                    if (oldCloudId != saved.cloudId) queueCloudChange(db, oldCloudId, "DELETE")
                    queueCloudChange(db, checkNotNull(saved.cloudId), "UPSERT", oldCloudId.takeIf { it != saved.cloudId },
                        createOnly = oldCloudId != saved.cloudId, creationToken = saved.cloudCreationToken)
                    changed++
                }
            }
            db.setTransactionSuccessful()
            if (changed > 0) notifyChanged(localMutation = true)
            return changed
        } finally { db.endTransaction() }
    }

    @Synchronized fun moveToTrash(id: Long): Boolean = changeDeletedAt(id, System.currentTimeMillis(), false)
    @Synchronized fun restore(id: Long): Boolean = changeDeletedAt(id, null, true)

    private fun changeDeletedAt(id: Long, timestamp: Long?, wasDeleted: Boolean): Boolean {
        requireMutationAccess()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val device = find(id) ?: return false
            if ((device.deletedAt != null) != wasDeleted) return false
            val now = System.currentTimeMillis()
            val changed = device.copy(deletedAt = timestamp, updatedAt = now,
                cloudId = device.cloudId ?: cloudDeviceId(device),
                cloudCreationToken = device.cloudCreationToken ?: UUID.randomUUID().toString())
            if (db.update("devices", changed.values(), "_id=?", arrayOf(id.toString())) != 1) return false
            recordHistory(db, changed, if (wasDeleted) "RESTORED" else "TRASHED", "deleted", device.deletedAt?.toString().orEmpty(), timestamp?.toString().orEmpty(), now)
            queueCloudChange(db, checkNotNull(changed.cloudId), "UPSERT", createOnly = false,
                creationToken = changed.cloudCreationToken)
            db.setTransactionSuccessful()
            notifyChanged(localMutation = true)
            return true
        } finally { db.endTransaction() }
    }

    @Synchronized fun deletePermanently(id: Long): Boolean {
        requireMutationAccess()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val device = find(id)?.takeIf { it.deletedAt != null } ?: return false
            val now = System.currentTimeMillis()
            recordHistory(db, device, "PURGED", "deleted", "В корзине", "Удалено навсегда", now)
            (device.cloudId ?: cloudDeviceId(device)).let { queueCloudChange(db, it, "DELETE") }
            val deleted = db.delete("devices", "_id=? AND deleted_at IS NOT NULL", arrayOf(id.toString())) == 1
            if (deleted) {
                db.setTransactionSuccessful()
                notifyChanged(localMutation = true)
            }
            return deleted
        } finally { db.endTransaction() }
    }

    /** Adds portable snapshots without replacing local records or restoring trashed ones. */
    @Synchronized fun importNew(rawDevices: List<Device>): BatchImportResult {
        requireMutationAccess()
        require(rawDevices.isNotEmpty() && rawDevices.size <= 250) { "Invalid transfer batch size" }
        val devices = rawDevices.map { it.normalized() }
        require(devices.all { it.invalidFields().isEmpty() }) { "Invalid transfer record" }
        val db = writableDatabase
        val timestamp = System.currentTimeMillis()
        var added = 0
        var duplicates = 0
        db.beginTransaction()
        try {
            devices.forEach { device ->
                if (hasCloudConflictIdentity(db, device.organization, device.inventoryNumber)) {
                    duplicates++
                    return@forEach
                }
                val imported = device.copy(id = 0, createdAt = timestamp, updatedAt = timestamp, deletedAt = null,
                    cloudId = cloudDeviceId(device), cloudCreationToken = UUID.randomUUID().toString())
                val id = db.insertWithOnConflict("devices", null, imported.values(), SQLiteDatabase.CONFLICT_IGNORE)
                if (id == -1L) duplicates++ else {
                    added++
                    recordHistory(db, imported.copy(id = id), "IMPORTED", "device", "", "Получено из файла", timestamp)
                    queueCloudChange(db, checkNotNull(imported.cloudId), "UPSERT", createOnly = true,
                        creationToken = imported.cloudCreationToken)
                }
            }
            db.setTransactionSuccessful()
            if (added > 0) notifyChanged(localMutation = true)
            return BatchImportResult(added, duplicates)
        } finally { db.endTransaction() }
    }

    /** Imports XLSX rows as new records and restores their portable event history. */
    @Synchronized fun importWorkbook(rawDevices: List<Device>, historyRows: List<WorkbookHistory>): BatchImportResult {
        requireMutationAccess()
        require(rawDevices.size <= 5_000 && historyRows.size <= 25_000) { "Слишком много строк в XLSX-файле." }
        val devices = rawDevices.map { it.normalized() }
        require(devices.all { it.invalidFields().isEmpty() }) { "В XLSX есть некорректные карточки оборудования." }
        val historiesByIdentity = historyRows.groupBy { identity(it.organization, it.deviceInventoryNumber) }
        val db = writableDatabase
        val now = System.currentTimeMillis()
        var added = 0
        var duplicates = 0
        var historyAdded = 0
        db.beginTransaction()
        try {
            devices.forEach { device ->
                if (hasCloudConflictIdentity(db, device.organization, device.inventoryNumber)) {
                    duplicates++
                    return@forEach
                }
                val imported = device.copy(
                    id = 0,
                    createdAt = device.createdAt.takeIf { it > 0 } ?: now,
                    updatedAt = device.updatedAt.takeIf { it > 0 } ?: now,
                    cloudId = cloudDeviceId(device),
                    cloudCreationToken = UUID.randomUUID().toString(),
                )
                val id = db.insertWithOnConflict("devices", null, imported.values(), SQLiteDatabase.CONFLICT_IGNORE)
                if (id == -1L) {
                    duplicates++
                } else {
                    added++
                    val saved = imported.copy(id = id)
                    val matchingHistory = historiesByIdentity[identity(device.organization, device.inventoryNumber)].orEmpty()
                    matchingHistory.forEach { event ->
                        db.insertOrThrow("device_history", null, ContentValues().apply {
                            put("device_id", id)
                            put("inventory_number", event.inventoryNumber)
                            put("device_name", event.deviceName)
                            put("event_type", event.eventType)
                            put("field_name", event.fieldName)
                            put("old_value", event.oldValue)
                            put("new_value", event.newValue)
                            put("occurred_at", event.occurredAt.takeIf { it > 0 } ?: now)
                        })
                        historyAdded++
                    }
                    recordHistory(db, saved, "IMPORTED", "device", "", "Импортировано из XLSX", now)
                    queueCloudChange(db, checkNotNull(saved.cloudId), "UPSERT", createOnly = true,
                        creationToken = saved.cloudCreationToken)
                }
            }
            db.setTransactionSuccessful()
            if (added > 0) notifyChanged(localMutation = true)
            return BatchImportResult(added, duplicates, historyAdded)
        } finally { db.endTransaction() }
    }

    /** User initiated clear; access is checked before any local rows are removed. */
    @Synchronized fun clearLocalDatabase() {
        requireMutationAccess()
        clearWorkspaceData()
    }

    /** Clears an old shared-workspace cache after the server has revoked membership. */
    @Synchronized fun clearRevokedWorkspaceData() = clearWorkspaceData()

    private fun clearWorkspaceData() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("cloud_sync_queue", null, null)
            db.delete("cloud_conflicts", null, null)
            db.delete("room_audit_items", null, null)
            db.delete("room_audits", null, null)
            db.delete("device_history", null, null)
            db.delete("devices", null, null)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        notifyChanged(localMutation = false)
    }

    private fun identity(organization: String, inventoryNumber: String) =
        "${normalizedKey(organization)}\u0000${normalizedKey(inventoryNumber)}"

    private fun hasCloudConflictIdentity(db: SQLiteDatabase, organization: String, inventoryNumber: String, exceptId: Long? = null): Boolean {
        val target = identity(organization, inventoryNumber)
        return db.query("cloud_conflicts", arrayOf("_id", "local_payload"), null, null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) {
                if (exceptId != null && cursor.getLong(0) == exceptId) continue
                val local = JSONObject(cursor.getString(1)).device()
                if (identity(local.organization, local.inventoryNumber) == target) return true
            }
            false
        }
    }

    /** Re-queues every local row when this installation joins or creates a shared workspace. */
    @Synchronized fun prepareCloudSync(): List<Device> {
        if (!canMutate()) return all()
        val db = writableDatabase
        db.beginTransaction()
        try {
            all().forEach { device ->
                val nextId = cloudDeviceId(device)
                val oldId = device.cloudId
                if (oldId != null && oldId != nextId) queueCloudChange(db, oldId, "DELETE")
                if (oldId != nextId) {
                    db.update("devices", ContentValues().apply { put("cloud_id", nextId) }, "_id=?", arrayOf(device.id.toString()))
                }
                queueCloudChange(db, nextId, "UPSERT", oldId.takeIf { it != nextId }, createOnly = true,
                    creationToken = device.cloudCreationToken ?: UUID.randomUUID().toString())
            }
            db.setTransactionSuccessful()
            return all()
        } finally { db.endTransaction() }
    }

    @Synchronized fun pendingCloudChanges(): List<CloudPendingChange> {
        val db = readableDatabase
        return db.query("cloud_sync_queue", null, null, null, null, null, "rowid ASC").use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val cloudId = cursor.getString(cursor.getColumnIndexOrThrow("cloud_id"))
                    val operation = cursor.getString(cursor.getColumnIndexOrThrow("operation"))
                    val previousIndex = cursor.getColumnIndexOrThrow("previous_cloud_id")
                    val previous = if (cursor.isNull(previousIndex)) null else cursor.getString(previousIndex)
                    add(CloudPendingChange(cloudId, operation, previous,
                        cursor.getLong(cursor.getColumnIndexOrThrow("changed_at")),
                        cursor.getInt(cursor.getColumnIndexOrThrow("create_only")) != 0,
                        cursor.getString(cursor.getColumnIndexOrThrow("creation_token")),
                        if (operation == "UPSERT") findByCloudId(cloudId) else null))
                }
            }
        }
    }

    @Synchronized fun cloudConflicts(): List<CloudConflict> = readableDatabase.query(
        "cloud_conflicts", null, null, null, null, null, "detected_at DESC, _id DESC",
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.cloudConflict()) } }

    @Synchronized fun cloudConflict(id: Long): CloudConflict? = readableDatabase.query(
        "cloud_conflicts", null, "_id=?", arrayOf(id.toString()), null, null, null,
    ).use { if (it.moveToFirst()) it.cloudConflict() else null }

    /** Preserve the local candidate before replacing its conflicting cache row with the server winner. */
    @Synchronized fun archiveCloudConflict(cloudId: String, remote: Device): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val local = findByCloudId(cloudId) ?: return false
            val queued = queueMetadata(db, cloudId)
            val now = System.currentTimeMillis()
            val inserted = db.insertWithOnConflict("cloud_conflicts", null, ContentValues().apply {
                put("cloud_id", cloudId)
                put("local_device_id", local.id)
                put("local_payload", local.conflictJson())
                put("remote_payload", remote.normalized().conflictJson())
                put("detected_at", now)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            if (inserted == -1L) return false
            db.delete("devices", "_id=?", arrayOf(local.id.toString()))
            db.delete("cloud_sync_queue", "cloud_id=? AND operation='UPSERT'", arrayOf(cloudId))
            queued?.previousCloudId?.let { previous ->
                db.delete("cloud_sync_queue", "cloud_id=? AND operation='DELETE'", arrayOf(previous))
            }
            db.setTransactionSuccessful()
            notifyChanged(localMutation = false)
            return true
        } finally { db.endTransaction() }
    }

    /** A user can explicitly keep the local candidate by saving it as a different inventory identity. */
    @Synchronized fun discardCloudConflict(id: Long): Boolean {
        requireMutationAccess()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val conflict = cloudConflict(id) ?: return false
            if (findByCloudId(conflict.cloudId) == null) return false
            db.delete("device_history", "device_id=?", arrayOf(conflict.localDevice.id.toString()))
            val deleted = db.delete("cloud_conflicts", "_id=?", arrayOf(id.toString())) == 1
            if (deleted) db.setTransactionSuccessful()
            return deleted
        } finally { db.endTransaction() }
    }

    private fun resolveCloudConflictAsNew(db: SQLiteDatabase, conflictId: Long, newDeviceId: Long): Boolean {
        val conflict = db.query("cloud_conflicts", arrayOf("local_device_id"), "_id=?",
            arrayOf(conflictId.toString()), null, null, null).use {
            if (it.moveToFirst()) it.getLong(0) else return false
        }
        db.execSQL("UPDATE device_history SET device_id=? WHERE device_id=?",
            arrayOf(newDeviceId, conflict))
        return db.delete("cloud_conflicts", "_id=?", arrayOf(conflictId.toString())) == 1
    }

    @Synchronized fun acknowledgeCloudChange(cloudId: String, operation: String, changedAt: Long, creationToken: String? = null) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (operation == "UPSERT" && creationToken != null) {
                db.update("devices", ContentValues().apply { put("cloud_creation_token", creationToken) },
                    "cloud_id=?", arrayOf(cloudId))
            }
            db.delete("cloud_sync_queue", "cloud_id=? AND operation=? AND changed_at=?",
                arrayOf(cloudId, operation, changedAt.toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** Drops local writes which could no longer be sent after the owner changed this device to view-only. */
    @Synchronized fun discardPendingCloudChanges() {
        writableDatabase.delete("cloud_sync_queue", null, null)
    }

    /** Removes cached/local-only rows which are absent from a refreshed read-only cloud snapshot. */
    @Synchronized fun retainCloudDevices(remoteIds: Set<String>) {
        val db = writableDatabase
        db.beginTransaction()
        var removed = false
        try {
            all().filter { it.cloudId == null || it.cloudId !in remoteIds }.forEach { stale ->
                db.delete("devices", "_id=?", arrayOf(stale.id.toString()))
                removed = true
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (removed) notifyChanged(localMutation = false)
    }

    @Synchronized fun applyCloudDevice(documentId: String, previousDocumentId: String?, remote: Device) {
        val incoming = remote.normalized()
        require(incoming.invalidFields().isEmpty()) { "Invalid device received from the shared database" }
        require(documentId == cloudDeviceId(incoming)) { "Shared database contains an invalid device key" }
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (hasQueuedCloudChange(db, documentId, "UPSERT") || hasQueuedCloudChange(db, documentId, "DELETE") ||
                (previousDocumentId != null && hasQueuedCloudChange(db, previousDocumentId, "DELETE"))) return
            val previous = previousDocumentId?.let(::findByCloudId)
                ?: findByCloudId(documentId)
                ?: findByIdentity(incoming.organization, incoming.inventoryNumber)
            val saved = incoming.copy(id = previous?.id ?: 0L, cloudId = documentId)
            if (previous == null) {
                val id = db.insertOrThrow("devices", null, saved.values())
                recordHistory(db, saved.copy(id = id), "SYNCED", "device", "", "Получено из общей базы", saved.updatedAt)
            } else if (previous != saved) {
                db.update("devices", saved.values(), "_id=?", arrayOf(previous.id.toString()))
                recordChanges(db, previous, saved, saved.updatedAt)
            }
            db.setTransactionSuccessful()
            notifyChanged(localMutation = false)
        } finally { db.endTransaction() }
    }

    @Synchronized fun removeCloudDevice(documentId: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (hasQueuedCloudChange(db, documentId, "UPSERT")) return
            val device = findByCloudId(documentId) ?: return
            recordHistory(db, device, "SYNC_PURGED", "device", "В общей базе", "Удалено на другом устройстве", System.currentTimeMillis())
            db.delete("devices", "_id=?", arrayOf(device.id.toString()))
            db.setTransactionSuccessful()
            notifyChanged(localMutation = false)
        } finally { db.endTransaction() }
    }

    @Synchronized private fun findByCloudId(cloudId: String): Device? = readableDatabase.query(
        "devices", null, "cloud_id=?", arrayOf(cloudId), null, null, null,
    ).use { if (it.moveToFirst()) it.device() else null }

    private fun queueCloudChange(
        db: SQLiteDatabase,
        cloudId: String,
        operation: String,
        previousCloudId: String? = null,
        createOnly: Boolean = false,
        creationToken: String? = null,
    ) {
        val existing = queueMetadata(db, cloudId)
        val previous = if (operation == "UPSERT" && previousCloudId == null) existing?.previousCloudId else previousCloudId
        val changedAt = maxOf(System.currentTimeMillis(), (existing?.changedAt ?: 0) + 1)
        val effectiveCreateOnly = operation == "UPSERT" && (createOnly || existing?.createOnly == true)
        val token = if (operation == "UPSERT") existing?.creationToken ?: creationToken ?: UUID.randomUUID().toString() else null
        db.insertWithOnConflict("cloud_sync_queue", null, ContentValues().apply {
            put("cloud_id", cloudId); put("operation", operation)
            if (previous == null) putNull("previous_cloud_id") else put("previous_cloud_id", previous)
            put("changed_at", changedAt)
            put("create_only", if (effectiveCreateOnly) 1 else 0)
            if (token == null) putNull("creation_token") else put("creation_token", token)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun queueMetadata(db: SQLiteDatabase, cloudId: String): CloudQueueMetadata? =
        db.query("cloud_sync_queue", arrayOf("previous_cloud_id", "changed_at", "create_only", "creation_token"),
            "cloud_id=?", arrayOf(cloudId), null, null, null).use {
            if (it.moveToFirst()) CloudQueueMetadata(
                previousCloudId = if (it.isNull(0)) null else it.getString(0),
                changedAt = it.getLong(1),
                createOnly = it.getInt(2) != 0,
                creationToken = if (it.isNull(3)) null else it.getString(3),
            ) else null
        }

    private fun hasQueuedCloudChange(db: SQLiteDatabase, cloudId: String, operation: String): Boolean =
        db.query("cloud_sync_queue", arrayOf("cloud_id"), "cloud_id=? AND operation=?",
            arrayOf(cloudId, operation), null, null, null).use { it.moveToFirst() }

    @Synchronized fun startRoomAudit(organization: String, building: String, room: String): RoomAudit {
        requireMutationAccess()
        val location = DeviceLocation(organization.trim(), building.trim(), room.trim())
        require(location.organization.isNotBlank() && location.room.isNotBlank()) { "Organization and room are required" }
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        val id: Long
        try {
            val values = ContentValues().apply {
                put("organization", location.organization); put("organization_key", normalizedKey(location.organization))
                put("building", location.building); put("room", location.room); put("room_key", normalizedKey(location.room))
                put("started_at", now); putNull("completed_at")
            }
            id = db.insertOrThrow("room_audits", null, values)
            all().filter { device -> device.deletedAt == null &&
                normalizedKey(device.organization) == normalizedKey(location.organization) &&
                normalizedKey(device.building) == normalizedKey(location.building) &&
                normalizedKey(device.room) == normalizedKey(location.room)
            }.forEach { insertAuditItem(db, id, it, expected = true, foundAt = null) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return getRoomAudit(id) ?: error("Audit session was not saved")
    }

    @Synchronized fun roomAudit(id: Long): RoomAudit? = getRoomAudit(id)

    @Synchronized fun recentRoomAudits(limit: Int = 20): List<RoomAudit> {
        val ids = readableDatabase.query("room_audits", arrayOf("_id"), null, null, null, null,
            "started_at DESC, _id DESC", limit.coerceIn(1, 100).toString()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) }
        }
        return ids.mapNotNull(::getRoomAudit)
    }

    @Synchronized fun recordAuditScan(auditId: Long, scanned: Device): AuditScanResult {
        requireMutationAccess()
        val device = scanned.normalized()
        require(device.invalidFields().isEmpty()) { "QR is missing required equipment fields" }
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val audit = getRoomAuditHeader(db, auditId) ?: throw IllegalArgumentException("Audit session not found")
            require(audit.completedAt == null) { "Audit session is already complete" }
            val existing = findByIdentity(device.organization, device.inventoryNumber)
            val match = db.query("room_audit_items", null,
                "audit_id=? AND organization_key=? AND inventory_key=?",
                arrayOf(auditId.toString(), normalizedKey(device.organization), normalizedKey(device.inventoryNumber)), null, null, null)
                .use { if (it.moveToFirst()) it.auditItem() else null }
            val expected = match?.expected == true
            val alreadyFound = match?.foundAt != null
            if (match == null) {
                insertAuditItem(db, auditId, device.copy(id = existing?.id ?: 0), expected = false, foundAt = now)
            } else if (!alreadyFound) {
                db.update("room_audit_items", ContentValues().apply { put("found_at", now) }, "_id=?", arrayOf(match.id.toString()))
            }
            if (!alreadyFound && existing != null) {
                val current = find(existing.id) ?: existing
                recordHistory(db, current, "AUDIT_FOUND", "location", fullLocation(current), audit.location, now)
            }
            db.setTransactionSuccessful()
            return AuditScanResult(expected, alreadyFound, existing?.id)
        } finally { db.endTransaction() }
    }

    @Synchronized fun finishRoomAudit(id: Long): RoomAudit? {
        requireMutationAccess()
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("UPDATE room_audits SET completed_at=COALESCE(completed_at, ?) WHERE _id=?",
                arrayOf(System.currentTimeMillis(), id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return getRoomAudit(id)
    }

    private data class AuditHeader(
        val id: Long, val organization: String, val building: String, val room: String,
        val startedAt: Long, val completedAt: Long?,
    ) { val location get() = listOf(organization, building, room).filter(String::isNotBlank).joinToString(" · ") }

    private fun getRoomAudit(id: Long): RoomAudit? {
        val db = readableDatabase
        val header = getRoomAuditHeader(db, id) ?: return null
        val items = db.query("room_audit_items", null, "audit_id=?", arrayOf(id.toString()), null, null,
            "expected DESC, found_at IS NULL DESC, name COLLATE NOCASE, inventory_number COLLATE NOCASE")
            .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.auditItem()) } }
        return RoomAudit(header.id, header.organization, header.building, header.room, header.startedAt, header.completedAt, items)
    }

    private fun getRoomAuditHeader(db: SQLiteDatabase, id: Long): AuditHeader? = db.query(
        "room_audits", null, "_id=?", arrayOf(id.toString()), null, null, null,
    ).use { cursor ->
        if (!cursor.moveToFirst()) null else AuditHeader(
            cursor.getLong(cursor.getColumnIndexOrThrow("_id")),
            cursor.getString(cursor.getColumnIndexOrThrow("organization")),
            cursor.getString(cursor.getColumnIndexOrThrow("building")),
            cursor.getString(cursor.getColumnIndexOrThrow("room")),
            cursor.getLong(cursor.getColumnIndexOrThrow("started_at")),
            if (cursor.isNull(cursor.getColumnIndexOrThrow("completed_at"))) null else cursor.getLong(cursor.getColumnIndexOrThrow("completed_at")),
        )
    }

    private fun insertAuditItem(db: SQLiteDatabase, auditId: Long, device: Device, expected: Boolean, foundAt: Long?) {
        val values = ContentValues().apply {
            put("audit_id", auditId); if (device.id == 0L) putNull("device_id") else put("device_id", device.id)
            put("organization", device.organization); put("organization_key", normalizedKey(device.organization))
            put("building", device.building); put("room", device.room); put("name", device.name)
            put("inventory_number", device.inventoryNumber); put("inventory_key", normalizedKey(device.inventoryNumber))
            put("status", device.status.name); put("expected", if (expected) 1 else 0)
            if (foundAt == null) putNull("found_at") else put("found_at", foundAt)
        }
        db.insertOrThrow("room_audit_items", null, values)
    }

    private fun Cursor.auditItem(): AuditItem {
        fun text(column: String) = getString(getColumnIndexOrThrow(column))
        val deviceIndex = getColumnIndexOrThrow("device_id")
        val foundIndex = getColumnIndexOrThrow("found_at")
        return AuditItem(
            id = getLong(getColumnIndexOrThrow("_id")),
            deviceId = if (isNull(deviceIndex)) null else getLong(deviceIndex),
            organization = text("organization"), building = text("building"), room = text("room"),
            name = text("name"), inventoryNumber = text("inventory_number"), status = DeviceStatus.valueOf(text("status")),
            expected = getInt(getColumnIndexOrThrow("expected")) == 1,
            foundAt = if (isNull(foundIndex)) null else getLong(foundIndex),
        )
    }

    private fun findByIdentity(organization: String, inventory: String): Device? = all().firstOrNull {
        normalizedKey(it.organization) == normalizedKey(organization) && normalizedKey(it.inventoryNumber) == normalizedKey(inventory)
    }

    private fun recordChanges(db: SQLiteDatabase, old: Device, new: Device, now: Long) {
        if (old.organization != new.organization || old.building != new.building || old.room != new.room) {
            recordHistory(db, new, "MOVED", "location", fullLocation(old), fullLocation(new), now)
        }
        if (old.status != new.status) recordHistory(db, new, "STATUS", "status", old.status.name, new.status.name, now)
        val changes = listOf(
            "name" to (old.name to new.name), "inventory" to (old.inventoryNumber to new.inventoryNumber),
            "serial" to (old.serialNumber to new.serialNumber), "category" to (old.category to new.category),
            "responsible" to (old.responsible to new.responsible), "reason" to (old.writeOffReason to new.writeOffReason),
            "notes" to (old.notes to new.notes),
        )
        changes.filter { it.second.first != it.second.second }.forEach { (field, values) ->
            recordHistory(db, new, "EDITED", field, values.first, values.second, now)
        }
        if (old.repairStage != new.repairStage || old.repairPriority != new.repairPriority ||
            old.repairAssignee != new.repairAssignee || old.repairDueAt != new.repairDueAt ||
            old.repairNotes != new.repairNotes || old.repairResult != new.repairResult) {
            recordHistory(db, new, "REPAIR", "repair", repairSummary(old), repairSummary(new), now)
        }
    }

    private fun repairSummary(device: Device): String {
        if (device.repairStage == RepairStage.NONE) return "Нет заявки"
        val stage = when (device.repairStage) {
            RepairStage.NONE -> "Нет заявки"
            RepairStage.NEW -> "Новая"
            RepairStage.ASSIGNED -> "Назначена"
            RepairStage.IN_PROGRESS -> "В работе"
            RepairStage.WAITING_PARTS -> "Ожидает запчасти"
            RepairStage.COMPLETED -> "Завершена"
            RepairStage.CANCELLED -> "Отменена"
        }
        val priority = when (device.repairPriority) {
            RepairPriority.LOW -> "Низкий"
            RepairPriority.NORMAL -> "Обычный"
            RepairPriority.HIGH -> "Высокий"
            RepairPriority.URGENT -> "Срочный"
        }
        return buildList {
            add(stage)
            add("Приоритет: $priority")
            device.repairAssignee.takeIf(String::isNotBlank)?.let { add("Ответственный: $it") }
            device.repairDueAt?.let { add("Срок: ${DateFormat.getDateInstance(DateFormat.SHORT).format(Date(it))}") }
            device.repairNotes.takeIf(String::isNotBlank)?.let { add("Неисправность: $it") }
            device.repairResult.takeIf(String::isNotBlank)?.let { add("Результат: $it") }
        }.joinToString(" · ")
    }

    private fun recordHistory(
        db: SQLiteDatabase, device: Device, event: String, field: String, old: String, new: String, now: Long,
    ) {
        db.insertOrThrow("device_history", null, ContentValues().apply {
            put("device_id", device.id); put("inventory_number", device.inventoryNumber); put("device_name", device.name)
            put("event_type", event); put("field_name", field); put("old_value", old); put("new_value", new)
            put("occurred_at", now)
        })
    }

    private fun fullLocation(device: Device) = listOf(device.organization, device.building, device.room)
        .filter(String::isNotBlank).joinToString(" · ")

    private fun Device.values() = ContentValues().apply {
        put("name", name); put("inventory_number", inventoryNumber); put("inventory_key", normalizedKey(inventoryNumber))
        put("serial_number", serialNumber); put("category", category)
        put("organization", organization); put("organization_key", normalizedKey(organization))
        put("building", building); put("room", room); put("responsible", responsible); put("notes", notes)
        put("status", status.name); put("write_off_reason", writeOffReason)
        put("created_at", createdAt); put("updated_at", updatedAt); if (deletedAt == null) putNull("deleted_at") else put("deleted_at", deletedAt)
        if (cloudId == null) putNull("cloud_id") else put("cloud_id", cloudId)
        if (cloudCreationToken == null) putNull("cloud_creation_token") else put("cloud_creation_token", cloudCreationToken)
        put("repair_stage", repairStage.name); put("repair_priority", repairPriority.name)
        put("repair_assignee", repairAssignee); if (repairDueAt == null) putNull("repair_due_at") else put("repair_due_at", repairDueAt)
        put("repair_notes", repairNotes); put("repair_result", repairResult)
        if (repairCreatedAt == null) putNull("repair_created_at") else put("repair_created_at", repairCreatedAt)
        if (repairUpdatedAt == null) putNull("repair_updated_at") else put("repair_updated_at", repairUpdatedAt)
    }

    private fun Cursor.device(): Device {
        fun text(column: String) = getString(getColumnIndexOrThrow(column))
        fun number(column: String) = getLong(getColumnIndexOrThrow(column))
        val deletedIndex = getColumnIndexOrThrow("deleted_at")
        fun nullableNumber(column: String): Long? {
            val index = getColumnIndexOrThrow(column)
            return if (isNull(index)) null else getLong(index)
        }
        return Device(
            id = number("_id"), name = text("name"), inventoryNumber = text("inventory_number"),
            serialNumber = text("serial_number"), category = text("category"), organization = text("organization"),
            building = text("building"), room = text("room"), responsible = text("responsible"), notes = text("notes"),
            status = DeviceStatus.valueOf(text("status")), writeOffReason = text("write_off_reason"),
            createdAt = number("created_at"), updatedAt = number("updated_at"),
            deletedAt = if (isNull(deletedIndex)) null else number("deleted_at"),
            cloudId = getColumnIndex("cloud_id").let { index -> if (index < 0 || isNull(index)) null else getString(index) },
            cloudCreationToken = getColumnIndex("cloud_creation_token").let { index -> if (index < 0 || isNull(index)) null else getString(index) },
            repairStage = RepairStage.valueOf(text("repair_stage")),
            repairPriority = RepairPriority.valueOf(text("repair_priority")),
            repairAssignee = text("repair_assignee"), repairDueAt = nullableNumber("repair_due_at"),
            repairNotes = text("repair_notes"), repairResult = text("repair_result"),
            repairCreatedAt = nullableNumber("repair_created_at"), repairUpdatedAt = nullableNumber("repair_updated_at"),
        )
    }

    private fun Cursor.history() = DeviceHistory(
        id = getLong(getColumnIndexOrThrow("_id")), deviceId = getLong(getColumnIndexOrThrow("device_id")),
        inventoryNumber = getString(getColumnIndexOrThrow("inventory_number")),
        deviceName = getString(getColumnIndexOrThrow("device_name")),
        eventType = getString(getColumnIndexOrThrow("event_type")), fieldName = getString(getColumnIndexOrThrow("field_name")),
        oldValue = getString(getColumnIndexOrThrow("old_value")), newValue = getString(getColumnIndexOrThrow("new_value")),
        occurredAt = getLong(getColumnIndexOrThrow("occurred_at")),
    )

    private fun Device.conflictJson(): String = JSONObject().apply {
        put("id", id); put("name", name); put("inventoryNumber", inventoryNumber)
        put("serialNumber", serialNumber); put("category", category); put("organization", organization)
        put("building", building); put("room", room); put("responsible", responsible); put("notes", notes)
        put("status", status.name); put("writeOffReason", writeOffReason)
        put("createdAt", createdAt); put("updatedAt", updatedAt); put("deletedAt", deletedAt ?: JSONObject.NULL)
        put("cloudId", cloudId ?: JSONObject.NULL); put("cloudCreationToken", cloudCreationToken ?: JSONObject.NULL)
        put("repairStage", repairStage.name); put("repairPriority", repairPriority.name)
        put("repairAssignee", repairAssignee); put("repairDueAt", repairDueAt ?: JSONObject.NULL)
        put("repairNotes", repairNotes); put("repairResult", repairResult)
        put("repairCreatedAt", repairCreatedAt ?: JSONObject.NULL); put("repairUpdatedAt", repairUpdatedAt ?: JSONObject.NULL)
    }.toString()

    private fun JSONObject.device(): Device {
        fun nullableLong(key: String) = if (isNull(key)) null else optLong(key)
        fun nullableString(key: String) = if (isNull(key)) null else optString(key)
        return Device(
            id = optLong("id"), name = optString("name"), inventoryNumber = optString("inventoryNumber"),
            serialNumber = optString("serialNumber"), category = optString("category"), organization = optString("organization"),
            building = optString("building"), room = optString("room"), responsible = optString("responsible"), notes = optString("notes"),
            status = DeviceStatus.valueOf(optString("status")), writeOffReason = optString("writeOffReason"),
            createdAt = optLong("createdAt"), updatedAt = optLong("updatedAt"), deletedAt = nullableLong("deletedAt"),
            cloudId = nullableString("cloudId"), cloudCreationToken = nullableString("cloudCreationToken"),
            repairStage = RepairStage.valueOf(optString("repairStage", RepairStage.NONE.name)),
            repairPriority = RepairPriority.valueOf(optString("repairPriority", RepairPriority.NORMAL.name)),
            repairAssignee = optString("repairAssignee"), repairDueAt = nullableLong("repairDueAt"),
            repairNotes = optString("repairNotes"), repairResult = optString("repairResult"),
            repairCreatedAt = nullableLong("repairCreatedAt"), repairUpdatedAt = nullableLong("repairUpdatedAt"),
        )
    }

    private fun Cursor.cloudConflict() = CloudConflict(
        id = getLong(getColumnIndexOrThrow("_id")), cloudId = getString(getColumnIndexOrThrow("cloud_id")),
        localDevice = JSONObject(getString(getColumnIndexOrThrow("local_payload"))).device(),
        remoteDevice = JSONObject(getString(getColumnIndexOrThrow("remote_payload"))).device(),
        detectedAt = getLong(getColumnIndexOrThrow("detected_at")),
    )

    companion object { private const val DATABASE_VERSION = 5 }
}
