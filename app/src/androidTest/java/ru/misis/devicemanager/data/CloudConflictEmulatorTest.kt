package ru.misis.devicemanager.data

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.Source
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.misis.devicemanager.DeviceManagerApplication
import ru.misis.devicemanager.R
import ru.misis.devicemanager.ui.CloudConflictsActivity
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class CloudConflictEmulatorTest {
    private val clients = mutableListOf<Client>()

    @After fun tearDown() {
        clients.asReversed().forEach(Client::close)
        clients.clear()
    }

    @Test fun offlineSameKeyCreatesOneWinnerAndPreservesTheLocalLoserAcrossRestart() = runBlocking {
        val pair = createEditors()
        try {
            pair.setNetwork(enabled = false)
            val first = save(pair.first, device("First editor", "  INV-501 ", "  МИСИС ", "first-local-payload"))
            val second = save(pair.second, device("Second editor", "inv-501", "мисис", "second-local-payload"))
            assertEquals(first.cloudId, second.cloudId)

            val firstToken = pair.first.repository.pendingCloudChanges().single().creationToken
            val secondToken = pair.second.repository.pendingCloudChanges().single().creationToken
            assertNotNull(firstToken)
            assertNotNull(secondToken)
            assertFalse(firstToken == secondToken)

            pair.setNetwork(enabled = true)
            pair.syncAgain()
            await("one winner and one archived conflict") {
                pair.first.repository.pendingCloudChanges().isEmpty() &&
                    pair.second.repository.pendingCloudChanges().isEmpty() &&
                    (pair.first.repository.cloudConflicts().size + pair.second.repository.cloudConflicts().size == 1)
            }

            val remote = pair.serverDevices()
            assertEquals(1, remote.size())
            val winningToken = remote.documents.single().getString("creationToken")
            assertTrue(winningToken == firstToken || winningToken == secondToken)
            val loser = if (winningToken == firstToken) pair.second else pair.first
            val winner = if (loser === pair.first) pair.second else pair.first
            val conflict = loser.repository.cloudConflicts().single()
            val expectedLocal = if (loser === pair.first) first else second
            assertEquals(expectedLocal.notes, conflict.localDevice.notes)
            assertEquals(expectedLocal.inventoryNumber, conflict.localDevice.inventoryNumber)
            assertEquals(remote.documents.single().getString("name"), conflict.remoteDevice.name)
            assertEquals(remote.documents.single().getString("notes"), winner.repository.all().single().notes)
            assertEquals(1, winner.repository.all().size)
            assertEquals(1, loser.repository.all().size)
            assertTrue(loser.repository.history(expectedLocal.id).isNotEmpty())

            // Restart the losing client with the same SQLite file and workspace preferences.
            loser.restart()
            loser.manager.startIfConnected()
            await("conflict and canonical row survive client restart") {
                loser.repository.pendingCloudChanges().isEmpty() &&
                    loser.repository.cloudConflicts().size == 1 &&
                    loser.repository.all().singleOrNull()?.name == remote.documents.single().getString("name")
            }
            loser.manager.refreshConnections()
            pair.syncAgain()
            assertEquals(1, pair.serverDevices().size())
            assertEquals(expectedLocal.notes, loser.repository.cloudConflicts().single().localDevice.notes)
        } finally {
            pair.close()
        }
    }

    @Test fun choosingSeparateCardKeepsHistoryAndPublishesTheChangedIdentity() = runBlocking {
        val pair = createEditors()
        try {
            val loser = pair.createConflict("INV-502")
            val conflict = loser.repository.cloudConflicts().single()
            val result = loser.repository.save(
                conflict.localDevice.copy(id = 0, inventoryNumber = "INV-502-LOCAL"), conflict.id,
            )
            assertTrue(result is SaveResult.Saved)
            val separate = (result as SaveResult.Saved).device

            pair.syncAgain()
            await("separate card is visible to both clients") {
                loser.repository.pendingCloudChanges().isEmpty() &&
                    pair.other(loser).repository.all().any { it.inventoryNumber == "INV-502-LOCAL" }
            }

            val remote = pair.serverDevices()
            assertEquals(2, remote.size())
            assertTrue(remote.documents.any { it.getString("inventoryNumber") == conflict.remoteDevice.inventoryNumber })
            assertTrue(remote.documents.any { it.getString("inventoryNumber") == "INV-502-LOCAL" })
            assertTrue(loser.repository.cloudConflicts().isEmpty())
            assertTrue(loser.repository.history(separate.id).isNotEmpty())
            assertTrue(pair.other(loser).repository.all().any { it.inventoryNumber == "INV-502-LOCAL" })
        } finally {
            pair.close()
        }
    }

    @Test fun confirmingKeepSharedVersionDeletesOnlyLocalCandidate() = runBlocking {
        val pair = createEditors()
        try {
            val loser = pair.createConflict("INV-503")
            val conflict = loser.repository.cloudConflicts().single()
            assertTrue(loser.repository.discardCloudConflict(conflict.id))

            assertTrue(loser.repository.cloudConflicts().isEmpty())
            assertEquals(1, loser.repository.all().size)
            assertEquals(conflict.remoteDevice.name, loser.repository.all().single().name)
            assertEquals(conflict.remoteDevice.notes, loser.repository.all().single().notes)
            assertEquals(1, pair.serverDevices().size())
            assertEquals(conflict.remoteDevice.name, pair.serverDevices().documents.single().getString("name"))
            assertEquals(1, pair.other(loser).repository.all().size)
            assertTrue(pair.other(loser).repository.cloudConflicts().isEmpty())
        } finally {
            pair.close()
        }
    }

    @Test fun linkedEditsAndSameInventoryInDifferentOrganizationsSync() = runBlocking {
        val pair = createEditors()
        try {
            val original = save(pair.first, device("Managed device", "INV-504", "МИСИС", "before"))
            pair.syncAgain()
            await("initial linked device reaches the other client") {
                pair.second.repository.all().any { it.inventoryNumber == "INV-504" }
            }

            val linked = pair.first.repository.all().single { it.inventoryNumber == "INV-504" }
            val updated = pair.first.repository.save(linked.copy(room = "B-204", notes = "after linked update"))
            assertTrue(updated is SaveResult.Saved)
            pair.syncAgain()
            await("linked cloud edit reaches the other client") {
                pair.second.repository.all().singleOrNull { it.inventoryNumber == "INV-504" }?.notes == "after linked update"
            }
            assertEquals(original.cloudId, (updated as SaveResult.Saved).device.cloudId)

            val otherOrganization = save(pair.first, device("Other organization device", "INV-504", "Другая организация", "separate identity"))
            pair.syncAgain()
            await("same inventory in another organization reaches the other client") {
                pair.second.repository.all().any { it.cloudId == otherOrganization.cloudId }
            }

            assertEquals(2, pair.serverDevices().size())
            assertEquals(2, pair.first.repository.all().size)
            assertEquals(2, pair.second.repository.all().size)
        } finally {
            pair.close()
        }
    }

    @Test fun cancellingBothConflictDialogsKeepsLocalHistoryAndCloudWinner() = runBlocking {
        val pair = createEditors()
        var screen: CloudConflictsActivity? = null
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as DeviceManagerApplication
        val uiRepository = app.repository
        try {
            val loser = pair.createConflict("INV-505")
            val sourceConflict = loser.repository.cloudConflicts().single()
            val remoteSnapshotBefore = pair.serverDevices().documents.single().data

            uiRepository.clearLocalDatabase()
            val localInput = sourceConflict.localDevice.copy(id = 0, cloudId = null, cloudCreationToken = null)
            val local = (uiRepository.save(localInput) as SaveResult.Saved).device
            val pending = uiRepository.pendingCloudChanges().single()
            assertEquals(sourceConflict.cloudId, pending.cloudId)
            assertTrue(uiRepository.archiveCloudConflict(pending.cloudId, sourceConflict.remoteDevice))
            uiRepository.applyCloudDevice(pending.cloudId, null, sourceConflict.remoteDevice)

            val conflictBefore = uiRepository.cloudConflicts().single()
            val candidateBefore = conflictBefore.localDevice
            assertEquals(local.id, candidateBefore.id)
            val localHistoryBefore = uiRepository.history(candidateBefore.id)
            val sharedRowBefore = uiRepository.all().single { it.cloudId == conflictBefore.cloudId }
            val intent = Intent(instrumentation.targetContext, CloudConflictsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            screen = instrumentation.startActivitySync(intent) as CloudConflictsActivity
            val ui = UiDevice.getInstance(instrumentation)
            assertTrue(ui.wait(Until.hasObject(By.text(candidateBefore.name)), UI_TIMEOUT_MS))

            ui.findObject(By.text(candidateBefore.name)).click()
            assertTrue(ui.wait(Until.hasObject(By.text(app.getString(R.string.cloud_conflict_resolve_title))), UI_TIMEOUT_MS))
            clickText(ui, app.getString(R.string.cancel))
            assertTrue(ui.wait(Until.gone(By.text(app.getString(R.string.cloud_conflict_resolve_title))), UI_TIMEOUT_MS))
            assertUnchangedConflict(uiRepository, candidateBefore, localHistoryBefore, sharedRowBefore)
            assertEquals(remoteSnapshotBefore, pair.serverDevices().documents.single().data)

            ui.findObject(By.text(candidateBefore.name)).click()
            clickText(ui, app.getString(R.string.cloud_conflict_keep_remote))
            assertTrue(ui.wait(Until.hasObject(By.text(app.getString(R.string.cloud_conflict_discard_title))), UI_TIMEOUT_MS))
            clickText(ui, app.getString(R.string.cancel))
            assertTrue(ui.wait(Until.gone(By.text(app.getString(R.string.cloud_conflict_discard_title))), UI_TIMEOUT_MS))
            assertUnchangedConflict(uiRepository, candidateBefore, localHistoryBefore, sharedRowBefore)
            assertEquals(remoteSnapshotBefore, pair.serverDevices().documents.single().data)
        } finally {
            screen?.let { activity -> instrumentation.runOnMainSync { activity.finish() } }
            uiRepository.clearLocalDatabase()
            pair.close()
        }
    }

    private fun assertUnchangedConflict(
        repository: DeviceRepository,
        localBefore: Device,
        historyBefore: List<DeviceHistory>,
        sharedBefore: Device,
    ) {
        val conflict = repository.cloudConflicts().single()
        assertEquals(localBefore, conflict.localDevice)
        assertEquals(historyBefore, repository.history(localBefore.id))
        assertEquals(sharedBefore, repository.all().single { it.cloudId == conflict.cloudId })
    }

    private fun clickText(ui: UiDevice, text: String) {
        val control = ui.wait(Until.findObject(By.text(text)), UI_TIMEOUT_MS)
        assertNotNull("Couldn't find UI text: $text", control)
        control!!.click()
    }

    private suspend fun createEditors(): ClientPair {
        val first = Client.create("editor-a")
        val second = Client.create("editor-b")
        clients += first
        clients += second

        val formattedCode = first.manager.createWorkspace()
        val code = formattedCode.replace("-", "")
        val join = second.manager.requestWorkspaceAccess(formattedCode)
        assertTrue(join is WorkspaceJoinResult.WaitingForOwner)
        val memberUid = requireNotNull(second.appletUid())
        second.deferActivationUntilSelected()
        first.manager.approveRequest(memberUid, WorkspaceRole.EDITOR)
        await("approved workspace is saved on the second client", timeoutMs = 90_000) {
            second.manager.workspaces.value.orEmpty().any { it.code == code && it.role == WorkspaceRole.EDITOR }
        }
        // Explicit activation makes the two-client fixture independent of the UI's auto-open timing.
        second.manager.selectWorkspace(formattedCode)
        await("second Firebase client receives editor membership", timeoutMs = 90_000, diagnostic = {
            "state=${second.manager.state.value}, workspaces=${second.manager.workspaces.value}, " +
                "ownerAdmin=${first.manager.adminState.value}, uid=$memberUid"
        }) {
            second.manager.state.value?.workspaceCode == code &&
                second.manager.state.value?.role == WorkspaceRole.EDITOR &&
                second.manager.state.value?.connected == true
        }
        return ClientPair(first, second, code)
    }

    private suspend fun save(client: Client, value: Device): Device =
        (client.repository.save(value) as? SaveResult.Saved)?.device
            ?: error("Test device was rejected by the local repository")

    private fun device(name: String, inventory: String, organization: String, notes: String) = Device(
        name = name,
        inventoryNumber = inventory,
        organization = organization,
        building = "Учебный корпус",
        room = "101",
        category = "Тестовое оборудование",
        notes = notes,
    )

    private suspend fun await(
        label: String,
        timeoutMs: Long = 45_000,
        diagnostic: () -> String = { "" },
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            delay(100)
        }
        assertTrue("Timed out waiting for $label. ${diagnostic()}", condition())
    }

    private inner class ClientPair(val first: Client, val second: Client, val code: String) {
        fun other(client: Client): Client = if (client === first) second else first

        suspend fun setNetwork(enabled: Boolean) {
            clientsForPair().forEach { client ->
                val operation = if (enabled) client.firestore.enableNetwork() else client.firestore.disableNetwork()
                Tasks.await(operation, 30, TimeUnit.SECONDS)
            }
        }

        fun syncAgain() {
            first.manager.refreshConnections()
            second.manager.refreshConnections()
        }

        fun serverDevices() = Tasks.await(
            first.firestore.collection("workspaces").document(code).collection("devices").get(Source.SERVER),
            30, TimeUnit.SECONDS,
        )

        fun close() {
            first.close()
            second.close()
        }

        private fun clientsForPair() = listOf(first, second)

        suspend fun createConflict(inventory: String): Client {
            setNetwork(enabled = false)
            save(first, device("Editor A $inventory", " $inventory ", " MISIS ", "local A $inventory"))
            save(second, device("Editor B $inventory", inventory.lowercase(), "misIs", "local B $inventory"))
            setNetwork(enabled = true)
            syncAgain()
            await("a local conflict is archived") {
                first.repository.pendingCloudChanges().isEmpty() &&
                    second.repository.pendingCloudChanges().isEmpty() &&
                    (first.repository.cloudConflicts().size + second.repository.cloudConflicts().size == 1)
            }
            assertEquals(1, serverDevices().size())
            return if (first.repository.cloudConflicts().isNotEmpty()) first else second
        }
    }

    private class Client private constructor(
        private val baseContext: Context,
        private val scopedContext: Context,
        val firebaseApp: FirebaseApp,
        val firestore: FirebaseFirestore,
        private val databaseName: String,
    ) {
        private var closed = false
        var repository = DeviceRepository(baseContext, databaseName) { true }
            private set
        var manager = newManager()
            private set

        private fun newManager() = CloudSyncManager(
            context = scopedContext,
            repositoryFor = { repository },
            assignDatabase = { _, _ -> },
            firebaseAppOverride = firebaseApp,
        )

        fun appletUid() = com.google.firebase.auth.FirebaseAuth.getInstance(firebaseApp).currentUser?.uid

        fun deferActivationUntilSelected() {
            scopedContext.getSharedPreferences("shared_workspace", Context.MODE_PRIVATE).edit()
                .putString("workspace_code", "LOCAL-TEST-ONLY")
                .remove("pending_workspace_code")
                .apply()
        }

        fun restart() {
            manager.close()
            repository.close()
            repository = DeviceRepository(baseContext, databaseName) { true }
            manager = newManager()
        }

        fun close() {
            if (closed) return
            closed = true
            manager.close()
            repository.close()
            runCatching { com.google.firebase.auth.FirebaseAuth.getInstance(firebaseApp).signOut() }
            runCatching { baseContext.deleteDatabase(databaseName) }
            runCatching { scopedContext.getSharedPreferences("shared_workspace", Context.MODE_PRIVATE).edit().clear().commit() }
        }

        companion object {
            fun create(label: String): Client {
                val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
                val scope = UUID.randomUUID().toString().take(8)
                val scoped = PreferenceNamespaceContext(context, "emulator-$label-$scope")
                val appName = "device-manager-$label-$scope"
                val options = FirebaseOptions.Builder()
                    .setApplicationId("1:1234567890:android:${UUID.randomUUID().toString().replace("-", "").take(16)}")
                    .setApiKey("emulator-key")
                    .setProjectId("demo-device-manager")
                    .build()
                val firebaseApp = requireNotNull(FirebaseApp.initializeApp(context, options, appName))
                val auth = com.google.firebase.auth.FirebaseAuth.getInstance(firebaseApp)
                auth.useEmulator("10.0.2.2", 9099)
                val firestore = FirebaseFirestore.getInstance(firebaseApp)
                firestore.firestoreSettings = FirebaseFirestoreSettings.Builder().setPersistenceEnabled(false).build()
                firestore.useEmulator("10.0.2.2", 8080)
                return Client(context, scoped, firebaseApp, firestore, "dm-emulator-$label-$scope.db")
            }
        }
    }

    private class PreferenceNamespaceContext(base: Context, private val namespace: String) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("$namespace-$name", mode)
    }

    companion object {
        private const val UI_TIMEOUT_MS = 10_000L
    }
}
