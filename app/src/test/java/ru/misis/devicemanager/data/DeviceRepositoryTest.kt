package ru.misis.devicemanager.data

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceRepositoryTest {
    private lateinit var context: Context
    private lateinit var repository: DeviceRepository
    private val filename = "inventory-test.db"
    private val base = Device(name = "Ноутбук", inventoryNumber = "НФ-001", organization = "МИСИС",
        building = "Главный", room = "305", category = "Ноутбук", serialNumber = "SN-1", responsible = "Иванов")

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(filename)
        repository = DeviceRepository(context, filename)
    }
    @After fun tearDown() { repository.close(); context.deleteDatabase(filename) }
    private fun saved(device: Device = base) = (repository.save(device) as SaveResult.Saved).device

    @Test fun emptyDatabaseDoesNotCreateDemoEquipmentOrImportContacts() {
        context.getSharedPreferences("contact_manager_prefs", 0).edit().putString("contacts", "[{}]").commit()
        assertTrue(repository.all().isEmpty())
    }

    @Test fun ownXlsxImportAddsRowsOnceAndSkipsDuplicatesWithoutOverwriting() {
        val source = listOf(
            base.copy(name = "Проектор Epson", inventoryNumber = "DM-1", organization = "МИСИС", notes = "Исходная заметка"),
            base.copy(name = "Laptop Dell", inventoryNumber = "DM-1", organization = "OtherOrg", notes = "Latin note"),
        )
        val events = listOf(WorkbookHistory("МИСИС", "DM-1", "DM-1", "Проектор Epson", "EDITED", "room", "100", "305", 500L))
        val bytes = ByteArrayOutputStream().also { DeviceXlsx.write(source, events, it) }.toByteArray()
        val workbook = DeviceXlsx.read(ByteArrayInputStream(bytes))

        val firstImport = repository.importWorkbook(workbook.devices, workbook.history)
        assertEquals(2, firstImport.added)
        assertEquals(0, firstImport.duplicates)
        assertEquals(1, firstImport.historyAdded)
        assertEquals(2, repository.history(repository.all().first { it.organization == "МИСИС" }.id).size)

        val beforeRetry = repository.all().associateBy { it.organization to it.inventoryNumber }
        val retry = repository.importWorkbook(workbook.devices, workbook.history)

        assertEquals(0, retry.added)
        assertEquals(2, retry.duplicates)
        assertEquals(0, retry.historyAdded)
        assertEquals(2, repository.all().size)
        assertEquals("Исходная заметка", repository.all().first { it.organization == "МИСИС" }.notes)
        assertEquals(beforeRetry.keys, repository.all().map { it.organization to it.inventoryNumber }.toSet())
    }

    @Test fun invalidXlsxIsRejectedBeforeDatabaseChanges() {
        val existing = saved()
        val invalidFile = ByteArrayOutputStream().also {
            DeviceXlsx.write(listOf(base.copy(name = "", inventoryNumber = "DM-2")), emptyList(), it)
        }.toByteArray()

        val error = try {
            DeviceXlsx.read(ByteArrayInputStream(invalidFile))
            null
        } catch (caught: DeviceXlsxException) {
            caught
        }

        assertTrue(error?.message.orEmpty().contains("Строка 2"))
        assertEquals(existing, repository.find(existing.id))
        assertEquals(listOf(existing), repository.all())
    }

    @Test fun allFieldsSurviveDatabaseReopen() {
        val expected = saved(base.copy(notes = "Для практикума", status = DeviceStatus.WRITE_OFF, writeOffReason = "Повреждён"))
        assertTrue(expected.id > 0)
        assertTrue(expected.createdAt > 0)
        repository.close()
        repository = DeviceRepository(context, filename)
        assertEquals(expected, repository.find(expected.id))
    }

    @Test fun editingLocationStatusAndInventoryDoesNotDuplicateRecord() {
        val first = saved()
        val changed = saved(first.copy(room = "407", building = "Лабораторный", inventoryNumber = "НФ-002",
            status = DeviceStatus.WRITE_OFF, writeOffReason = "Износ"))
        assertEquals(first.id, changed.id)
        assertEquals(first.createdAt, changed.createdAt)
        assertEquals(1, repository.all().size)
        assertEquals("407", repository.find(first.id)!!.room)
        val active = saved(changed.copy(status = DeviceStatus.ACTIVE))
        assertEquals("", active.writeOffReason)
    }

    @Test fun duplicateKeysAreRejectedWithinAnOrganizationIncludingCyrillicCase() {
        val first = saved()
        assertEquals(SaveResult.DuplicateInventory, repository.save(base.copy(inventoryNumber = " нф-001 ", organization = "мисис")))
        assertTrue(repository.save(base.copy(organization = "Другая организация")) is SaveResult.Saved)
        assertEquals(first, repository.find(first.id))
    }

    @Test fun duplicateEditIsAtomicAndDoesNotDestroyPreviousRecord() {
        saved()
        val second = saved(base.copy(inventoryNumber = "НФ-002", room = "410"))
        assertEquals(SaveResult.DuplicateInventory, repository.save(second.copy(inventoryNumber = "НФ-001", room = "999")))
        assertEquals(second, repository.find(second.id))
    }

    @Test fun trashRestoresFullRecordAndReservedInventoryNumber() {
        val original = saved()
        assertTrue(repository.moveToTrash(original.id))
        assertTrue(DeviceFilter().apply(repository.all()).isEmpty())
        assertEquals(1, DeviceFilter(trash = true).apply(repository.all()).size)
        assertEquals(SaveResult.DuplicateInventory, repository.save(base))
        assertTrue(repository.restore(original.id))
        val restored = repository.find(original.id)!!
        assertNull(restored.deletedAt)
        assertEquals(original.inventoryNumber, restored.inventoryNumber)
        assertEquals(original.room, restored.room)
        assertEquals(original.createdAt, restored.createdAt)
    }

    @Test fun permanentDeletionIsOnlyAllowedFromTrashAndReleasesNumber() {
        val original = saved()
        assertFalse(repository.deletePermanently(original.id))
        assertTrue(repository.moveToTrash(original.id))
        assertTrue(repository.deletePermanently(original.id))
        assertNull(repository.find(original.id))
        assertTrue(repository.save(base) is SaveResult.Saved)
    }

    @Test fun staleEditorsCannotResurrectDeletedRecords() {
        val original = saved()
        repository.moveToTrash(original.id)
        assertEquals(SaveResult.Missing, repository.save(original.copy(name = "Старое окно")))
        repository.deletePermanently(original.id)
        assertEquals(SaveResult.Missing, repository.save(original))
    }

    @Test fun invalidWritesAreRejectedWithoutMutatingStorage() {
        assertTrue(repository.save(base.copy(room = "")) is SaveResult.Invalid)
        assertTrue(repository.save(base.copy(status = DeviceStatus.WRITE_OFF)) is SaveResult.Invalid)
        assertTrue(repository.all().isEmpty())
    }

    @Test fun firstOfflineCreateIsCreateOnlyAndKeepsItsTokenAcrossEditsAndRetry() {
        val first = saved()
        val initial = repository.pendingCloudChanges().single()
        assertTrue(initial.createOnly)
        assertNotNull(initial.creationToken)

        val changed = saved(first.copy(name = "Ноутбук учебный"))
        val retry = repository.pendingCloudChanges().single()
        assertTrue(retry.createOnly)
        assertEquals(initial.creationToken, retry.creationToken)
        assertEquals("Ноутбук учебный", retry.device?.name)

        repository.close()
        repository = DeviceRepository(context, filename)
        val reopened = repository.pendingCloudChanges().single()
        assertTrue(reopened.createOnly)
        assertEquals(initial.creationToken, reopened.creationToken)
        assertEquals(changed.id, reopened.device?.id)
    }

    @Test fun linkedCloudCardUsesUpdateModeAndRetainsCreationToken() {
        val pending = saved()
        val create = repository.pendingCloudChanges().single()
        val token = requireNotNull(create.creationToken)
        repository.acknowledgeCloudChange(create.cloudId, create.operation, create.changedAt, token)

        val linked = requireNotNull(repository.find(pending.id))
        assertEquals(token, linked.cloudCreationToken)
        saved(linked.copy(name = "Обновлённое название"))
        val update = repository.pendingCloudChanges().single()
        assertFalse(update.createOnly)
        assertEquals(token, update.creationToken)
        assertEquals("Обновлённое название", update.device?.name)
    }

    @Test fun changingCloudIdentityCreatesWithANewTokenBeforeDeletingTheOldKey() {
        val original = saved()
        val create = repository.pendingCloudChanges().single()
        val oldToken = requireNotNull(create.creationToken)
        repository.acknowledgeCloudChange(create.cloudId, create.operation, create.changedAt, oldToken)

        val linked = requireNotNull(repository.find(original.id))
        repository.save(linked.copy(inventoryNumber = "НФ-002"))
        val queued = repository.pendingCloudChanges()
        val update = queued.single { it.operation == "UPSERT" }

        assertTrue(update.createOnly)
        assertTrue(oldToken != update.creationToken)
        assertEquals(create.cloudId, queued.single { it.operation == "DELETE" }.cloudId)
    }

    @Test fun conflictingCloudCreateArchivesLocalCandidateAndKeepsWinnerAfterReopen() {
        val local = saved(base.copy(notes = "Локальная заметка"))
        val pending = repository.pendingCloudChanges().single()
        val remote = base.copy(name = "Общая карточка", notes = "Серверная заметка",
            cloudId = pending.cloudId, cloudCreationToken = "winner-token")

        assertTrue(repository.archiveCloudConflict(pending.cloudId, remote))
        repository.applyCloudDevice(pending.cloudId, null, remote)

        assertEquals("Общая карточка", repository.all().single().name)
        assertEquals("Локальная заметка", repository.cloudConflicts().single().localDevice.notes)
        assertEquals("Серверная заметка", repository.cloudConflicts().single().remoteDevice.notes)
        assertTrue(repository.pendingCloudChanges().isEmpty())
        assertTrue(repository.history(local.id).isNotEmpty())

        repository.close()
        repository = DeviceRepository(context, filename)
        assertEquals("Локальная заметка", repository.cloudConflicts().single().localDevice.notes)
        assertEquals("Общая карточка", repository.all().single().name)
    }

    @Test fun explicitResolutionCanKeepLocalCardUnderANewInventoryNumber() {
        saved(base)
        val pending = repository.pendingCloudChanges().single()
        val remote = base.copy(name = "Общая версия", cloudId = pending.cloudId,
            cloudCreationToken = "winner-token")
        repository.archiveCloudConflict(pending.cloudId, remote)
        repository.applyCloudDevice(pending.cloudId, null, remote)
        val conflict = repository.cloudConflicts().single()

        val result = repository.save(conflict.localDevice.copy(id = 0, inventoryNumber = "НФ-002"), conflict.id)

        assertTrue(result is SaveResult.Saved)
        assertTrue(repository.cloudConflicts().isEmpty())
        assertEquals(setOf("НФ-001", "НФ-002"), repository.all().map { it.inventoryNumber }.toSet())
    }

    @Test fun explicitResolutionCanDiscardOnlyTheLocalCandidate() {
        saved(base)
        val pending = repository.pendingCloudChanges().single()
        val remote = base.copy(name = "Общая версия", cloudId = pending.cloudId,
            cloudCreationToken = "winner-token")
        repository.archiveCloudConflict(pending.cloudId, remote)
        repository.applyCloudDevice(pending.cloudId, null, remote)

        assertTrue(repository.discardCloudConflict(repository.cloudConflicts().single().id))
        assertTrue(repository.cloudConflicts().isEmpty())
        assertEquals(listOf("Общая версия"), repository.all().map { it.name })
    }

    @Test fun localConflictCannotBeDiscardedAfterTheCloudWinnerDisappears() {
        saved(base)
        val pending = repository.pendingCloudChanges().single()
        val remote = base.copy(name = "Общая версия", cloudId = pending.cloudId,
            cloudCreationToken = "winner-token")
        repository.archiveCloudConflict(pending.cloudId, remote)

        assertFalse(repository.discardCloudConflict(repository.cloudConflicts().single().id))
        assertEquals("Ноутбук", repository.cloudConflicts().single().localDevice.name)
    }

    @Test fun unresolvedConflictReservesItsNormalizedInventoryIdentity() {
        saved(base)
        val pending = repository.pendingCloudChanges().single()
        val remote = base.copy(name = "Общая версия", cloudId = pending.cloudId,
            cloudCreationToken = "winner-token")
        repository.archiveCloudConflict(pending.cloudId, remote)

        assertEquals(SaveResult.DuplicateInventory, repository.save(base.copy(inventoryNumber = " нф-001 ")))
        assertEquals(1, repository.cloudConflicts().size)
    }

    @Test fun versionFourMigrationPreservesDevicesAndMakesPendingWritesCreateOnly() {
        repository.close()
        context.deleteDatabase(filename)
        val oldDb = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(filename), null)
        oldDb.execSQL("""
            CREATE TABLE devices (
              _id INTEGER PRIMARY KEY AUTOINCREMENT,
              name TEXT NOT NULL, inventory_number TEXT NOT NULL, inventory_key TEXT NOT NULL,
              serial_number TEXT NOT NULL, category TEXT NOT NULL,
              organization TEXT NOT NULL, organization_key TEXT NOT NULL,
              building TEXT NOT NULL, room TEXT NOT NULL, responsible TEXT NOT NULL, notes TEXT NOT NULL,
              status TEXT NOT NULL, write_off_reason TEXT NOT NULL, created_at INTEGER NOT NULL,
              updated_at INTEGER NOT NULL, deleted_at INTEGER, cloud_id TEXT,
              repair_stage TEXT NOT NULL DEFAULT 'NONE', repair_priority TEXT NOT NULL DEFAULT 'NORMAL',
              repair_assignee TEXT NOT NULL DEFAULT '', repair_due_at INTEGER, repair_notes TEXT NOT NULL DEFAULT '',
              repair_result TEXT NOT NULL DEFAULT '', repair_created_at INTEGER, repair_updated_at INTEGER,
              UNIQUE(organization_key, inventory_key)
            )
        """.trimIndent())
        oldDb.execSQL("""
            CREATE TABLE cloud_sync_queue (
              cloud_id TEXT PRIMARY KEY, operation TEXT NOT NULL,
              previous_cloud_id TEXT, changed_at INTEGER NOT NULL
            )
        """.trimIndent())
        val cloudId = cloudDeviceId(base)
        oldDb.insertOrThrow("devices", null, ContentValues().apply {
            put("_id", 7L); put("name", base.name); put("inventory_number", base.inventoryNumber)
            put("inventory_key", normalizedKey(base.inventoryNumber)); put("serial_number", base.serialNumber)
            put("category", base.category); put("organization", base.organization)
            put("organization_key", normalizedKey(base.organization)); put("building", base.building)
            put("room", base.room); put("responsible", base.responsible); put("notes", "Ожидает синхронизации")
            put("status", base.status.name); put("write_off_reason", ""); put("created_at", 11L)
            put("updated_at", 12L); putNull("deleted_at"); put("cloud_id", cloudId)
        })
        oldDb.insertOrThrow("cloud_sync_queue", null, ContentValues().apply {
            put("cloud_id", cloudId); put("operation", "UPSERT"); putNull("previous_cloud_id"); put("changed_at", 13L)
        })
        oldDb.version = 4
        oldDb.close()

        repository = DeviceRepository(context, filename)

        val migrated = repository.all().single()
        assertEquals(7L, migrated.id)
        assertEquals("Ожидает синхронизации", migrated.notes)
        assertEquals(cloudId, migrated.cloudId)
        val pending = repository.pendingCloudChanges().single()
        assertTrue(pending.createOnly)
        assertNotNull(pending.creationToken)
    }
}
