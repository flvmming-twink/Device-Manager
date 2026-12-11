package ru.misis.devicemanager.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class CloudSyncState(
    val configured: Boolean = false,
    val connected: Boolean = false,
    val busy: Boolean = false,
    val workspaceCode: String? = null,
    val role: WorkspaceRole? = null,
    val error: String? = null,
    val notice: String? = null,
)

private data class CloudWriteOutcome(
    val conflicted: Boolean,
    val remoteFields: Map<String, Any?>? = null,
)

internal fun cloudWriteConflicts(
    remoteExists: Boolean,
    createOnly: Boolean,
    creationToken: String,
    expectedToken: String?,
    remoteToken: String?,
): Boolean {
    if (!remoteExists) return false
    return if (createOnly) remoteToken != creationToken
    else remoteToken != null && expectedToken != remoteToken
}

/** Online workspace sync. Each shared code has a separate SQLite cache and Firestore ACL. */
class CloudSyncManager(
    context: Context,
    private val repositoryFor: (String?) -> DeviceRepository,
    private val assignDatabase: (String, Boolean) -> Unit,
    private val firebaseAppOverride: FirebaseApp? = null,
) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val scopeJob = SupervisorJob()
    private val scope = CoroutineScope(scopeJob + Dispatchers.IO)
    private val flushMutex = Mutex()
    private val listenerMutex = Mutex()
    private val membershipReconcileMutex = Mutex()
    private var deviceListener: ListenerRegistration? = null
    private var membershipListener: ListenerRegistration? = null
    private var membersListener: ListenerRegistration? = null
    private var requestsListener: ListenerRegistration? = null
    private val ownRequestListeners = ConcurrentHashMap<String, ListenerRegistration>()
    private var listenerCode: String? = null
    private var membershipListenerCode: String? = null
    private var adminListenerCode: String? = null
    @Volatile private var resettingCode: String? = null
    private val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { reconnect() }
        override fun onLost(network: Network) { updateState { copy(connected = false) } }
    }
    private val mutableState = MutableLiveData(
        CloudSyncState(configured = isConfigured(), workspaceCode = savedCode(), role = savedRole()),
    )
    val state: LiveData<CloudSyncState> = mutableState
    private val mutableWorkspaces = MutableLiveData(loadWorkspaces())
    val workspaces: LiveData<List<CloudWorkspace>> = mutableWorkspaces
    val isActiveWorkspaceOwner: Boolean get() = savedRole() == WorkspaceRole.OWNER
    private val mutableAdminState = MutableLiveData(WorkspaceAdminState())
    val adminState: LiveData<WorkspaceAdminState> = mutableAdminState

    private val localObserver: () -> Unit = {
        val code = savedCode()
        if (code != null && code != resettingCode && savedRole()?.canEdit == true) scope.launch { flushPending(code) }
    }
    private var observedRepository: DeviceRepository? = null
    @Volatile private var closed = false

    init {
        // Upgrade the 1.2.0 installation's single saved code into the new local workspace list.
        savedCode()?.let { code ->
            if (loadWorkspaces().none { it.code == code }) {
                assignDatabase(code, true)
                saveWorkspace(CloudWorkspace(code, "Общая база", WorkspaceRole.VIEWER))
            }
        }
        observeRepository(savedCode())
        connectivity.registerDefaultNetworkCallback(networkCallback)
    }

    fun isConfigured(): Boolean = activeFirebaseApp() != null

    /** Releases listeners and Android callbacks when a sync manager's owning process is disposed. */
    fun close() {
        if (closed) return
        closed = true
        detachDataListeners()
        ownRequestListeners.values.forEach { it.remove() }
        ownRequestListeners.clear()
        observedRepository?.removeLocalMutationObserver(localObserver)
        observedRepository = null
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        scopeJob.cancel()
    }

    fun startIfConnected() {
        reconnect()
        pendingCodes().forEach { code -> scope.launch {
            runCatching { listenForOwnRequest(code, signIn().uid) }.onFailure(::setError)
        }
        }
    }

    fun refreshConnections() = reconnect()

    private fun reconnect() {
        if (!isConfigured()) {
            updateState { copy(configured = false, workspaceCode = savedCode()) }
            return
        }
        scope.launch {
            try {
                reconcileSavedWorkspaceMemberships()
            } catch (error: Exception) {
                setError(error)
            }
            val code = savedCode() ?: return@launch
            listenerMutex.withLock {
                try {
                    val user = signIn()
                    val membership = workspaceMembers(code).document(user.uid).get().awaitResult()
                    if (!membership.exists()) {
                        handleRevocation(code)
                        return@withLock
                    }
                    val role = WorkspaceRole.fromWire(membership.getString("role"))
                        ?: error("Участнику базы назначена неизвестная роль.")
                    val serverWorkspace = workspace(code).get(Source.SERVER).awaitResult()
                    if (serverWorkspace.getString("status") == "resetting") {
                        updateState { copy(configured = true, workspaceCode = code, role = role, connected = true,
                            busy = false, error = null, notice = "Владелец начал очистку базы. Повторите её после восстановления соединения.") }
                        return@withLock
                    }
                    if (role == WorkspaceRole.VIEWER) {
                        withContext(Dispatchers.IO) { repositoryFor(code).discardPendingCloudChanges() }
                    }
                    saveWorkspace(CloudWorkspace(code, workspaceName(code), role))
                    updateState { copy(configured = true, workspaceCode = code, role = role, error = null) }
                    ensureListeners(code, user.uid)
                    if (role.canEdit) flushPending(code)
                } catch (error: Exception) {
                    setError(error)
                }
            }
        }
    }

    private suspend fun reconcileSavedWorkspaceMemberships() = membershipReconcileMutex.withLock {
        val profiles = loadWorkspaces()
        if (profiles.isEmpty()) return@withLock
        val user = signIn()
        profiles.forEach { profile ->
            val membership = workspaceMembers(profile.code).document(user.uid).get(Source.SERVER).awaitResult()
            if (!membership.exists()) {
                handleRevocation(profile.code)
            } else {
                val role = WorkspaceRole.fromWire(membership.getString("role")) ?: return@forEach
                if (profile.role != role) saveWorkspace(profile.copy(role = role))
            }
        }
    }

    suspend fun createWorkspace(): String {
        requireConfigured()
        updateState { copy(busy = true, error = null, notice = null, configured = true) }
        try {
            val user = signIn()
            val code = generateCode()
            val isFirst = loadWorkspaces().isEmpty()
            val workspace = workspace(code)
            workspace.set(
                mapOf("ownerUid" to user.uid, "schemaVersion" to SCHEMA_VERSION,
                    "createdAt" to System.currentTimeMillis(), "status" to "active"),
            ).awaitResult()
            workspaceMembers(code).document(user.uid).set(
                mapOf(
                    "role" to WorkspaceRole.OWNER.wireValue,
                    "displayName" to defaultDeviceName(),
                    "deviceModel" to deviceModel(),
                    "androidVersion" to androidVersion(),
                    "joinedAt" to System.currentTimeMillis(),
                ),
            ).awaitResult()
            assignDatabase(code, isFirst)
            saveWorkspace(CloudWorkspace(code, "Общая база", WorkspaceRole.OWNER))
            activateWorkspace(code, user.uid, bootstrapLocalData = isFirst)
            updateState { copy(busy = false, configured = true, notice = "База создана. Код можно передать сотрудникам для запроса доступа.") }
            return formatCode(code)
        } catch (error: Exception) {
            updateState { copy(busy = false, configured = true, error = friendly(error)) }
            throw error
        }
    }

    suspend fun requestWorkspaceAccess(rawCode: String, deviceName: String = defaultDeviceName()): WorkspaceJoinResult {
        requireConfigured()
        val code = normalizeCode(rawCode)
        require(code.length == CODE_LENGTH && code.all { it in CODE_ALPHABET }) {
            "Введите код общей базы из 16 символов."
        }
        updateState { copy(busy = true, error = null, notice = null, configured = true) }
        try {
            val user = signIn()
            val memberReference = workspaceMembers(code).document(user.uid)
            val existingMembership = memberReference.get().awaitResult()
            if (existingMembership.exists()) {
                val role = WorkspaceRole.fromWire(existingMembership.getString("role"))
                    ?: error("Участнику базы назначена неизвестная роль.")
                assignDatabase(code, false)
                saveWorkspace(CloudWorkspace(code, workspaceName(code), role))
                removePendingCode(code)
                stopOwnRequestListener(code)
                activateWorkspace(code, user.uid, bootstrapLocalData = false)
                updateState { copy(busy = false, notice = "Это устройство уже имело доступ к базе.") }
                return WorkspaceJoinResult.Joined(formatCode(code))
            }

            val request = workspace(code).collection(COLLECTION_REQUESTS).document(user.uid)
            val previous = request.get().awaitResult()
            val status = previous.getString("status")
            if (previous.exists() && status == "pending") {
                addPendingCode(code)
                listenForOwnRequest(code, user.uid)
                updateState { copy(busy = false, notice = "Заявка уже отправлена и ожидает подтверждения владельца.") }
                return WorkspaceJoinResult.WaitingForOwner(formatCode(code))
            }
            if (previous.exists() && status !in listOf("rejected", "revoked")) {
                error("У этой заявки уже есть результат. Обновите список баз или попросите владельца повторно отправить приглашение.")
            }
            val fields = mapOf(
                "deviceName" to deviceName.trim().take(60).ifBlank { defaultDeviceName() },
                "deviceModel" to deviceModel(),
                "androidVersion" to androidVersion(),
                "requestedAt" to System.currentTimeMillis(),
                "status" to "pending",
            )
            request.set(fields).awaitResult()
            addPendingCode(code)
            listenForOwnRequest(code, user.uid)
            updateState { copy(busy = false, notice = "Заявка отправлена. Дождитесь решения владельца базы.") }
            return WorkspaceJoinResult.WaitingForOwner(formatCode(code))
        } catch (error: Exception) {
            updateState { copy(busy = false, configured = true, error = friendly(error)) }
            throw error
        }
    }

    suspend fun selectWorkspace(rawCode: String) {
        val code = normalizeCode(rawCode)
        val profile = loadWorkspaces().firstOrNull { it.code == code }
            ?: error("Эта база удалена из списка подключений. Подключитесь по её коду заново.")
        updateState { copy(busy = true, error = null, notice = null) }
        try {
            val user = signIn()
            val member = workspaceMembers(code).document(user.uid).get().awaitResult()
            if (!member.exists()) {
                handleRevocation(code)
                error("Владелец отозвал доступ к этой базе.")
            }
            val role = WorkspaceRole.fromWire(member.getString("role"))
                ?: error("Участнику базы назначена неизвестная роль.")
            saveWorkspace(profile.copy(role = role))
            activateWorkspace(code, user.uid, bootstrapLocalData = false)
        } catch (error: Exception) {
            updateState { copy(busy = false, error = friendly(error)) }
            throw error
        }
    }

    fun renameWorkspace(code: String, name: String) {
        val normalized = name.trim().take(60)
        require(normalized.isNotBlank()) { "Введите название для этой базы." }
        val profile = loadWorkspaces().firstOrNull { it.code == normalizeCode(code) }
            ?: error("База не найдена в списке подключений.")
        saveWorkspace(profile.copy(name = normalized))
        updateState { copy(notice = "Локальное название сохранено.") }
    }

    fun shareCode(code: String? = savedCode()): String? = code?.let(::formatCode)

    suspend fun approveRequest(uid: String, role: WorkspaceRole) {
        val code = requireActiveOwner()
        require(role == WorkspaceRole.EDITOR || role == WorkspaceRole.VIEWER) { "Можно назначить только просмотр или редактирование." }
        val request = workspace(code).collection(COLLECTION_REQUESTS).document(uid).get().awaitResult()
        check(request.exists() && request.getString("status") == "pending") { "Заявка уже обработана." }
        val now = System.currentTimeMillis()
        val batch = firestore().batch()
        batch.set(workspaceMembers(code).document(uid), mapOf(
            "role" to role.wireValue,
            "displayName" to request.getString("deviceName").orEmpty().ifBlank { "Android · ${uid.take(6)}" },
            "deviceModel" to request.getString("deviceModel").orEmpty().ifBlank { "Android" },
            "androidVersion" to request.getString("androidVersion").orEmpty(),
            "joinedAt" to now,
        ))
        batch.update(workspace(code).collection(COLLECTION_REQUESTS).document(uid), mapOf("status" to "approved"))
        batch.commit().awaitResult()
    }

    suspend fun rejectRequest(uid: String) {
        val code = requireActiveOwner()
        workspace(code).collection(COLLECTION_REQUESTS).document(uid).update("status", "rejected").awaitResult()
    }

    suspend fun renameMember(uid: String, name: String) {
        val code = requireActiveOwner()
        val normalized = name.trim().take(60)
        require(normalized.isNotBlank()) { "Введите понятное название устройства." }
        workspaceMembers(code).document(uid).update("displayName", normalized).awaitResult()
    }

    suspend fun changeMemberRole(uid: String, role: WorkspaceRole) {
        val code = requireActiveOwner()
        require(role == WorkspaceRole.EDITOR || role == WorkspaceRole.VIEWER) { "Можно назначить только просмотр или редактирование." }
        val ownerUid = workspace(code).get().awaitResult().getString("ownerUid")
        require(uid != ownerUid) { "Права владельца нельзя изменить." }
        workspaceMembers(code).document(uid).update("role", role.wireValue).awaitResult()
    }

    suspend fun revokeMember(uid: String) {
        val code = requireActiveOwner()
        val ownerUid = workspace(code).get().awaitResult().getString("ownerUid")
        require(uid != ownerUid) { "Нельзя отозвать доступ у владельца базы." }
        val member = workspaceMembers(code).document(uid)
        val request = workspace(code).collection(COLLECTION_REQUESTS).document(uid)
        val requestSnapshot = request.get().awaitResult()
        val batch = firestore().batch()
        batch.delete(member)
        if (requestSnapshot.exists()) batch.update(request, "status", "revoked")
        batch.commit().awaitResult()
    }

    /** Permanently removes a shared workspace and its members after an owner-confirmed reset. */
    suspend fun clearActiveWorkspace() {
        val code = requireActiveOwner()
        check(isConfigured()) { "Firebase не подключён." }
        check(resettingCode == null) { "Очистка этой базы уже выполняется." }
        resettingCode = code
        detachDataListeners()
        updateState { copy(busy = true, error = null, notice = null) }
        try {
            val root = workspace(code)
            val snapshot = root.get(Source.SERVER).awaitResult()
            val ownerUid = checkNotNull(snapshot.getString("ownerUid"))
            check(snapshot.exists() && ownerUid == signIn().uid) {
                "Только владелец может окончательно удалить эту общую базу."
            }
            if (snapshot.getString("status") != "resetting") {
                root.update("status", "resetting").awaitResult()
            }
            deleteCollection(workspaceDevices(code))
            deleteCollection(root.collection(COLLECTION_REQUESTS))
            val memberSnapshot = workspaceMembers(code).get(Source.SERVER).awaitResult()
            memberSnapshot.documents.filterNot { it.id == ownerUid }.chunked(MAX_BATCH_WRITES).forEach { chunk ->
                val batch = firestore().batch()
                chunk.forEach { batch.delete(it.reference) }
                batch.commit().awaitResult()
            }
            val wasActive = savedCode() == code
            val finalBatch = firestore().batch()
            finalBatch.delete(workspaceMembers(code).document(ownerUid))
            finalBatch.delete(root)
            finalBatch.commit().awaitResult()

            withContext(Dispatchers.IO) { repositoryFor(code).clearRevokedWorkspaceData() }
            removeWorkspace(code)
            if (wasActive) {
                preferences.edit().putString(KEY_LOCAL_DATABASE_NAME, newLocalDatabaseName()).apply()
                observeRepository(null)
            }
            updateState { copy(
                busy = false, configured = true, workspaceCode = savedCode(), role = savedRole(),
                connected = false, error = null,
                notice = "Общая база и её участники удалены. На отключённых устройствах кэш очистится при следующем подключении к сети.",
            ) }
        } catch (error: Exception) {
            updateState { copy(busy = false, error = friendly(error)) }
            reconnect()
            throw error
        } finally {
            resettingCode = null
        }
    }

    private suspend fun deleteCollection(collection: com.google.firebase.firestore.CollectionReference) {
        while (true) {
            val snapshot = collection.limit(MAX_BATCH_WRITES.toLong()).get(Source.SERVER).awaitResult()
            if (snapshot.isEmpty) return
            val batch = firestore().batch()
            snapshot.documents.forEach { batch.delete(it.reference) }
            batch.commit().awaitResult()
        }
    }

    fun deviceDisplayName(): String = defaultDeviceName()

    private suspend fun activateWorkspace(code: String, userId: String, bootstrapLocalData: Boolean) {
        val previousCode = savedCode()
        if (previousCode != null && previousCode != code && savedRole()?.canEdit == true) flushPending(previousCode)
        detachDataListeners()
        saveCode(code)
        observeRepository(code)
        val repository = repositoryFor(code)
        val remoteDevices = workspaceDevices(code).get().awaitResult()
        withContext(Dispatchers.IO) { remoteDevices.documents.forEach { applySnapshot(code, it) } }
        val role = loadWorkspaces().firstOrNull { it.code == code }?.role
            ?: error("Не удалось загрузить права доступа к базе.")
        if (role == WorkspaceRole.VIEWER) {
            withContext(Dispatchers.IO) {
                repository.discardPendingCloudChanges()
                repository.retainCloudDevices(remoteDevices.documents.mapTo(mutableSetOf()) { it.id })
            }
        }
        if (bootstrapLocalData && role.canEdit) {
            withContext(Dispatchers.IO) { repository.prepareCloudSync() }
        }
        ensureListeners(code, userId)
        if (role.canEdit) flushPending(code)
        updateState { copy(
            busy = false, configured = true, workspaceCode = code, role = role,
            connected = true, error = null,
        ) }
        publishWorkspaces()
    }

    private fun ensureListeners(code: String, userId: String) {
        if (listenerCode != code || deviceListener == null) {
            deviceListener?.remove()
            deviceListener = workspaceDevices(code).addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                if (error != null) {
                    setError(error)
                    return@addSnapshotListener
                }
                if (snapshot == null) return@addSnapshotListener
                updateState { copy(configured = true, connected = !snapshot.metadata.isFromCache, workspaceCode = code, error = null) }
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            snapshot.documentChanges.filter { it.type.name != "REMOVED" }.forEach { applySnapshot(code, it.document) }
                            snapshot.documentChanges.filter { it.type.name == "REMOVED" }.forEach {
                                repositoryFor(code).removeCloudDevice(it.document.id)
                            }
                            if (loadWorkspaces().firstOrNull { it.code == code }?.role == WorkspaceRole.VIEWER
                                && !snapshot.metadata.isFromCache) {
                                repositoryFor(code).retainCloudDevices(snapshot.documents.mapTo(mutableSetOf()) { it.id })
                            }
                        }
                        if (loadWorkspaces().firstOrNull { it.code == code }?.role?.canEdit == true) flushPending(code)
                    }.onFailure(::setError)
                }
            }
            listenerCode = code
        }
        if (membershipListenerCode != code || membershipListener == null) {
            membershipListener?.remove()
            membershipListener = workspaceMembers(code).document(userId).addSnapshotListener { snapshot, error ->
                if (error != null) {
                    setError(error)
                    return@addSnapshotListener
                }
                if (snapshot == null) return@addSnapshotListener
                if (!snapshot.exists()) {
                    scope.launch { handleRevocation(code) }
                    return@addSnapshotListener
                }
                val role = WorkspaceRole.fromWire(snapshot.getString("role")) ?: return@addSnapshotListener
                val profile = loadWorkspaces().firstOrNull { it.code == code } ?: return@addSnapshotListener
                if (profile.role != role) {
                    saveWorkspace(profile.copy(role = role))
                    updateState { copy(role = role, notice = if (role == WorkspaceRole.VIEWER) "Права изменены: доступна только база для просмотра." else "Права доступа обновлены.") }
                    if (role == WorkspaceRole.VIEWER) scope.launch { reconcileReadOnlyCache(code) }
                }
                if (role == WorkspaceRole.OWNER) ensureAdminListeners(code, userId)
                else detachAdminListeners()
            }
            membershipListenerCode = code
        }
        if (loadWorkspaces().firstOrNull { it.code == code }?.role == WorkspaceRole.OWNER) {
            ensureAdminListeners(code, userId)
        } else detachAdminListeners()
    }

    private suspend fun listenForOwnRequest(code: String, userId: String) = listenerMutex.withLock {
        if (ownRequestListeners.containsKey(code)) return@withLock
        ownRequestListeners[code] = workspace(code).collection(COLLECTION_REQUESTS).document(userId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    setError(error)
                    return@addSnapshotListener
                }
                if (snapshot == null) return@addSnapshotListener
                when (snapshot.getString("status")) {
                    "pending" -> updateState { copy(notice = "Заявка отправлена. Дождитесь решения владельца базы.") }
                    "rejected" -> {
                        removePendingCode(code)
                        stopOwnRequestListener(code)
                        updateState { copy(busy = false, notice = "Владелец отклонил запрос. Можно отправить новую заявку позже.") }
                    }
                    "revoked" -> {
                        removePendingCode(code)
                        stopOwnRequestListener(code)
                        updateState { copy(busy = false, notice = "Доступ к этой базе отозван владельцем.") }
                    }
                    "approved" -> scope.launch {
                        runCatching {
                            val shouldActivate = preferences.getString(KEY_PENDING_CODE, null) == code || savedCode() == null
                            val membership = workspaceMembers(code).document(userId).get().awaitResult()
                            val role = WorkspaceRole.fromWire(membership.getString("role"))
                                ?: error("Владелец одобрил запрос без назначения роли.")
                            assignDatabase(code, false)
                            saveWorkspace(CloudWorkspace(code, workspaceName(code), role))
                            removePendingCode(code)
                            stopOwnRequestListener(code)
                            if (shouldActivate) {
                                activateWorkspace(code, userId, bootstrapLocalData = false)
                                updateState { copy(notice = "Доступ одобрен. Открыта база «${workspaceName(code)}».") }
                            } else {
                                publishWorkspaces()
                                updateState { copy(notice = "Доступ одобрен. База «${workspaceName(code)}» доступна в списке.") }
                            }
                        }.onFailure(::setError)
                    }
                    null -> Unit
                }
            }
    }

    private fun ensureAdminListeners(code: String, userId: String) {
        if (adminListenerCode == code && membersListener != null && requestsListener != null) return
        detachAdminListeners()
        membersListener = workspaceMembers(code).addSnapshotListener { snapshot, error ->
            if (error != null) { setError(error); return@addSnapshotListener }
            val members = snapshot?.documents.orEmpty().mapNotNull { document ->
                val role = WorkspaceRole.fromWire(document.getString("role")) ?: return@mapNotNull null
                WorkspaceMember(
                    uid = document.id,
                    name = document.getString("displayName").orEmpty().ifBlank { "Android · ${document.id.take(6)}" },
                    role = role,
                    joinedAt = document.getLong("joinedAt") ?: 0L,
                    isCurrentUser = document.id == userId,
                    deviceModel = document.getString("deviceModel").orEmpty(),
                    androidVersion = document.getString("androidVersion").orEmpty(),
                )
            }.sortedWith(compareByDescending<WorkspaceMember> { it.isCurrentUser }.thenBy { it.name.lowercase() })
            updateAdmin { copy(members = members) }
        }
        requestsListener = workspace(code).collection(COLLECTION_REQUESTS)
            .whereEqualTo("status", "pending")
            .addSnapshotListener { snapshot, error ->
                if (error != null) { setError(error); return@addSnapshotListener }
                val requests = snapshot?.documents.orEmpty().map { document ->
                    WorkspaceJoinRequest(
                        uid = document.id,
                        deviceName = document.getString("deviceName").orEmpty().ifBlank { "Новое устройство" },
                        requestedAt = document.getLong("requestedAt") ?: 0L,
                        deviceModel = document.getString("deviceModel").orEmpty(),
                        androidVersion = document.getString("androidVersion").orEmpty(),
                    )
                }
                updateAdmin { copy(requests = requests) }
            }
        adminListenerCode = code
    }

    private suspend fun flushPending(code: String): Boolean = flushMutex.withLock {
        if (!isConfigured() || resettingCode == code || savedCode() != code || loadWorkspaces().firstOrNull { it.code == code }?.role?.canEdit != true) {
            return@withLock false
        }
        val reference = workspaceDevices(code)
        try {
            val changes = withContext(Dispatchers.IO) { repositoryFor(code).pendingCloudChanges() }
            // Upserts run first. A failed identity move must not delete its old cloud document.
            changes.filter { it.operation == "UPSERT" }.forEach { change ->
                val device = checkNotNull(change.device) { "Local device for cloud update is missing" }
                val document = reference.document(change.cloudId)
                val token = checkNotNull(change.creationToken ?: device.cloudCreationToken) {
                    "Cloud create token is missing"
                }
                val outcome = firestore().runTransaction { transaction ->
                    val remote = transaction.get(document)
                    val remoteToken = remote.getString("creationToken")
                    val expectedToken = device.cloudCreationToken
                    val identityConflict = cloudWriteConflicts(
                        remoteExists = remote.exists(), createOnly = change.createOnly,
                        creationToken = token, expectedToken = expectedToken, remoteToken = remoteToken,
                    )
                    if (identityConflict) {
                        CloudWriteOutcome(conflicted = true, remoteFields = remote.data)
                    } else {
                        val fields = device.toCloudFields(change.previousCloudId).toMutableMap()
                        if (!remote.exists() || remoteToken == null) fields["creationToken"] = token
                        if (remote.exists()) transaction.update(document, fields) else transaction.set(document, fields)
                        CloudWriteOutcome(conflicted = false)
                    }
                }.awaitResult()
                if (outcome.conflicted) {
                    val remote = checkNotNull(outcome.remoteFields).toCloudDevice()
                    val archived = withContext(Dispatchers.IO) {
                        repositoryFor(code).archiveCloudConflict(change.cloudId, remote)
                    }
                    if (archived) {
                        withContext(Dispatchers.IO) { repositoryFor(code).applyCloudDevice(change.cloudId, null, remote) }
                        updateState { copy(notice = "Карточка ${device.inventoryNumber} сохранена в конфликте. В общей базе уже есть другая карточка с этим номером; выберите решение в настройках.") }
                    }
                } else {
                    withContext(Dispatchers.IO) {
                        repositoryFor(code).acknowledgeCloudChange(change.cloudId, change.operation, change.changedAt, token)
                    }
                }
            }
            val deletes = withContext(Dispatchers.IO) {
                repositoryFor(code).pendingCloudChanges().filter { it.operation == "DELETE" }
            }
            deletes.forEach { change ->
                reference.document(change.cloudId).delete().awaitResult()
                withContext(Dispatchers.IO) {
                    repositoryFor(code).acknowledgeCloudChange(change.cloudId, change.operation, change.changedAt)
                }
            }
            updateState { copy(configured = true, error = null) }
            true
        } catch (error: Exception) {
            setError(error)
            false
        }
    }

    private fun applySnapshot(code: String, snapshot: DocumentSnapshot) {
        val device = checkNotNull(snapshot.data).toCloudDevice()
        repositoryFor(code).applyCloudDevice(snapshot.id, snapshot.getString("previousCloudId"), device)
    }

    private fun Map<String, Any?>.toCloudDevice(): Device {
        val status = runCatching { DeviceStatus.valueOf(this["status"] as? String ?: "") }
            .getOrElse { throw IllegalStateException("В общей базе найдено устройство с неподдерживаемым статусом.", it) }
        return Device(
            name = this["name"] as? String ?: "", inventoryNumber = this["inventoryNumber"] as? String ?: "",
            serialNumber = this["serialNumber"] as? String ?: "", category = this["category"] as? String ?: "",
            organization = this["organization"] as? String ?: "", building = this["building"] as? String ?: "",
            room = this["room"] as? String ?: "", responsible = this["responsible"] as? String ?: "",
            notes = this["notes"] as? String ?: "", status = status,
            writeOffReason = this["writeOffReason"] as? String ?: "",
            createdAt = this["createdAt"] as? Long ?: 0L, updatedAt = this["updatedAt"] as? Long ?: 0L,
            deletedAt = this["deletedAt"] as? Long,
            cloudCreationToken = this["creationToken"] as? String,
            repairStage = runCatching { RepairStage.valueOf(this["repairStage"] as? String ?: "NONE") }
                .getOrDefault(RepairStage.NONE),
            repairPriority = runCatching { RepairPriority.valueOf(this["repairPriority"] as? String ?: "NORMAL") }
                .getOrDefault(RepairPriority.NORMAL),
            repairAssignee = this["repairAssignee"] as? String ?: "", repairDueAt = this["repairDueAt"] as? Long,
            repairNotes = this["repairNotes"] as? String ?: "", repairResult = this["repairResult"] as? String ?: "",
            repairCreatedAt = this["repairCreatedAt"] as? Long, repairUpdatedAt = this["repairUpdatedAt"] as? Long,
        )
    }

    private suspend fun reconcileReadOnlyCache(code: String) {
        runCatching {
            val remote = workspaceDevices(code).get().awaitResult()
            withContext(Dispatchers.IO) {
                val repository = repositoryFor(code)
                repository.discardPendingCloudChanges()
                remote.documents.forEach { applySnapshot(code, it) }
                repository.retainCloudDevices(remote.documents.mapTo(mutableSetOf()) { it.id })
            }
        }.onFailure(::setError)
    }

    private fun Device.toCloudFields(previousCloudId: String?): Map<String, Any?> = mapOf(
        "name" to name, "inventoryNumber" to inventoryNumber, "serialNumber" to serialNumber,
        "category" to category, "organization" to organization, "building" to building,
        "room" to room, "responsible" to responsible, "notes" to notes, "status" to status.name,
        "writeOffReason" to writeOffReason, "createdAt" to createdAt, "updatedAt" to updatedAt,
        "deletedAt" to deletedAt, "previousCloudId" to previousCloudId,
        "repairStage" to repairStage.name, "repairPriority" to repairPriority.name,
        "repairAssignee" to repairAssignee, "repairDueAt" to repairDueAt,
        "repairNotes" to repairNotes, "repairResult" to repairResult,
        "repairCreatedAt" to repairCreatedAt, "repairUpdatedAt" to repairUpdatedAt,
    )

    private suspend fun handleRevocation(code: String) {
        val wasActive = savedCode() == code
        if (wasActive) detachDataListeners()
        try {
            withContext(Dispatchers.IO) { repositoryFor(code).clearRevokedWorkspaceData() }
        } catch (error: Exception) {
            setError(error)
            return
        }
        removeWorkspace(code)
        if (wasActive) {
            // Move to a fresh local registry after erasing the former shared-workspace cache.
            val localName = newLocalDatabaseName()
            preferences.edit().remove(KEY_WORKSPACE_CODE).putString(KEY_LOCAL_DATABASE_NAME, localName).apply()
            observeRepository(null)
        }
        updateState { copy(
            workspaceCode = savedCode(), role = savedRole(), connected = false, busy = false,
            error = null, notice = "Доступ отозван владельцем. Эта база удалена из переключателя.",
        ) }
    }

    private fun detachDataListeners() {
        deviceListener?.remove(); deviceListener = null; listenerCode = null
        membershipListener?.remove(); membershipListener = null
        membershipListenerCode = null
        detachAdminListeners()
    }

    private fun observeRepository(code: String?) {
        val next = repositoryFor(code)
        if (observedRepository === next) return
        observedRepository?.removeLocalMutationObserver(localObserver)
        next.addLocalMutationObserver(localObserver)
        observedRepository = next
    }

    private fun detachAdminListeners() {
        membersListener?.remove(); membersListener = null
        requestsListener?.remove(); requestsListener = null
        adminListenerCode = null
        updateAdmin { WorkspaceAdminState() }
    }

    private fun requireActiveOwner(): String {
        val code = savedCode() ?: error("Сначала откройте общую базу.")
        check(savedRole() == WorkspaceRole.OWNER) { "Только владелец базы может управлять подключёнными устройствами." }
        return code
    }

    private fun newLocalDatabaseName(): String =
        "device_manager_local_${digest(auth().currentUser?.uid.orEmpty() + System.currentTimeMillis()).take(16)}.db"

    private fun saveWorkspace(profile: CloudWorkspace) {
        val existing = loadWorkspaces().filterNot { it.code == profile.code }.toMutableList()
        existing.add(profile)
        val encoded = JSONArray().apply {
            existing.forEach { item -> put(JSONObject().apply {
                put("code", item.code); put("name", item.name); put("role", item.role.wireValue)
            }) }
        }.toString()
        preferences.edit()
            .putString(KEY_WORKSPACES, encoded)
            .putString(rolePreferenceKey(profile.code), profile.role.wireValue)
            .apply()
        mutableWorkspaces.postValue(existing.sortedBy { it.name.lowercase() })
    }

    private fun removeWorkspace(code: String) {
        val remaining = loadWorkspaces().filterNot { it.code == code }
        val encoded = JSONArray().apply {
            remaining.forEach { item -> put(JSONObject().apply {
                put("code", item.code); put("name", item.name); put("role", item.role.wireValue)
            }) }
        }.toString()
        preferences.edit().putString(KEY_WORKSPACES, encoded).remove(rolePreferenceKey(code)).apply()
        if (savedCode() == code) preferences.edit().remove(KEY_WORKSPACE_CODE).apply()
        mutableWorkspaces.postValue(remaining.sortedBy { it.name.lowercase() })
    }

    private fun loadWorkspaces(): List<CloudWorkspace> {
        val encoded = preferences.getString(KEY_WORKSPACES, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(encoded)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    val code = item.getString("code")
                    val role = WorkspaceRole.fromWire(item.getString("role")) ?: continue
                    add(CloudWorkspace(code, item.optString("name").ifBlank { "Общая база" }, role))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun publishWorkspaces() { mutableWorkspaces.postValue(loadWorkspaces().sortedBy { it.name.lowercase() }) }
    private fun updateAdmin(transform: WorkspaceAdminState.() -> WorkspaceAdminState) {
        mutableAdminState.postValue((mutableAdminState.value ?: WorkspaceAdminState()).transform())
    }

    private fun saveCode(code: String) {
        preferences.edit().putString(KEY_WORKSPACE_CODE, code).apply()
        updateState { copy(workspaceCode = code) }
    }

    private fun pendingCodes(): Set<String> {
        val codes = preferences.getStringSet(KEY_PENDING_CODES, emptySet()).orEmpty().toMutableSet()
        preferences.getString(KEY_PENDING_CODE, null)?.takeIf(String::isNotBlank)?.let(codes::add)
        if (codes.isNotEmpty()) preferences.edit().putStringSet(KEY_PENDING_CODES, codes.toSet()).apply()
        return codes
    }

    private fun addPendingCode(code: String) {
        val codes = pendingCodes().toMutableSet().apply { add(code) }
        preferences.edit().putStringSet(KEY_PENDING_CODES, codes).putString(KEY_PENDING_CODE, code).apply()
    }

    private fun removePendingCode(code: String) {
        val codes = pendingCodes().toMutableSet().apply { remove(code) }
        val editor = preferences.edit().putStringSet(KEY_PENDING_CODES, codes)
        if (preferences.getString(KEY_PENDING_CODE, null) == code) {
            editor.remove(KEY_PENDING_CODE)
        }
        editor.apply()
    }

    private fun stopOwnRequestListener(code: String) {
        ownRequestListeners.remove(code)?.remove()
    }

    private fun savedCode(): String? = preferences.getString(KEY_WORKSPACE_CODE, null)
    private fun savedRole(): WorkspaceRole? = savedCode()?.let { code ->
        WorkspaceRole.fromWire(preferences.getString(rolePreferenceKey(code), null))
            ?: loadWorkspaces().firstOrNull { it.code == code }?.role
    }

    private fun workspaceName(code: String): String = loadWorkspaces().firstOrNull { it.code == code }?.name ?: "Общая база"

    private fun requireConfigured() {
        check(isConfigured()) { "Firebase ещё не подключён. Добавьте app/google-services.json по инструкции проекта." }
    }

    private fun setError(error: Throwable) {
        updateState { copy(busy = false, error = friendly(error)) }
    }

    private fun friendly(error: Throwable): String {
        val message = error.message.orEmpty()
        val cause = error.cause?.message.orEmpty()
        return when {
            "PERMISSION_DENIED" in message || "PERMISSION_DENIED" in cause || "insufficient permissions" in message.lowercase() ->
                "Запрос отклонён. Проверьте код или дождитесь решения владельца; если ошибка сохраняется, опубликуйте новые правила Firestore из firebase/firestore.rules."
            "NOT_FOUND" in message || "NOT_FOUND" in cause -> "База с таким кодом не найдена. Проверьте код и подключение к сети."
            message.isNotBlank() -> message
            else -> "Не удалось синхронизировать реестр. Проверьте подключение к интернету и настройки Firebase."
        }
    }

    private inline fun updateState(transform: CloudSyncState.() -> CloudSyncState) {
        mutableState.postValue((mutableState.value ?: CloudSyncState()).transform())
    }

    private fun workspace(code: String) = firestore().collection(COLLECTION_WORKSPACES).document(code)
    private fun workspaceMembers(code: String) = workspace(code).collection(COLLECTION_MEMBERS)
    private fun workspaceDevices(code: String) = workspace(code).collection(COLLECTION_DEVICES)
    private fun activeFirebaseApp(): FirebaseApp? =
        firebaseAppOverride ?: FirebaseApp.getApps(appContext).firstOrNull()

    private fun firestore() = FirebaseFirestore.getInstance(requireNotNull(activeFirebaseApp()))
    private fun auth() = FirebaseAuth.getInstance(requireNotNull(activeFirebaseApp()))
    private suspend fun signIn() = auth().let { auth ->
        auth.currentUser ?: auth.signInAnonymously().awaitResult().user
            ?: error("Не удалось создать анонимную учётную запись Firebase.")
    }

    private fun normalizeCode(code: String) = code.trim().uppercase().filterNot { it == '-' || it.isWhitespace() }

    private fun generateCode(): String {
        val bytes = ByteArray(CODE_LENGTH * 5 / 8)
        SecureRandom().nextBytes(bytes)
        var buffer = 0
        var bits = 0
        val encoded = StringBuilder(CODE_LENGTH)
        bytes.forEach { byte ->
            buffer = (buffer shl 8) or (byte.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                encoded.append(CODE_ALPHABET[(buffer shr bits) and 31])
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        return encoded.toString()
    }

    private fun formatCode(code: String) = code.chunked(4).joinToString("-")
    private fun defaultDeviceName(): String = listOf(Build.MANUFACTURER, Build.MODEL)
        .filterNot { it.isNullOrBlank() }.joinToString(" · ") { it.orEmpty().trim() }.ifBlank { "Устройство Android" }.take(60)
    private fun deviceModel(): String = listOf(Build.MANUFACTURER, Build.MODEL)
        .filterNot { it.isNullOrBlank() }.joinToString(" ") { it.orEmpty().trim() }.ifBlank { "Android" }.take(100)
    private fun androidVersion(): String = Build.VERSION.RELEASE.orEmpty().take(40)
    private fun rolePreferenceKey(code: String) = "role_${digest(code).take(24)}"
    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
        addOnSuccessListener { result -> if (continuation.isActive) continuation.resume(result) }
        addOnFailureListener { error -> if (continuation.isActive) continuation.resumeWithException(error) }
    }

    companion object {
        private const val PREFERENCES = "shared_workspace"
        private const val KEY_WORKSPACE_CODE = "workspace_code"
        private const val KEY_WORKSPACES = "workspace_profiles"
        private const val KEY_PENDING_CODE = "pending_workspace_code"
        private const val KEY_PENDING_CODES = "pending_workspace_codes"
        private const val KEY_LOCAL_DATABASE_NAME = "local_database_name"
        private const val CODE_LENGTH = 16
        private const val MAX_BATCH_WRITES = 100
        private const val SCHEMA_VERSION = 2
        private const val COLLECTION_WORKSPACES = "workspaces"
        private const val COLLECTION_MEMBERS = "members"
        private const val COLLECTION_DEVICES = "devices"
        private const val COLLECTION_REQUESTS = "joinRequests"
        private const val CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    }
}
