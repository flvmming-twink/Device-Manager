package ru.misis.devicemanager

import android.app.Application
import android.content.Context
import ru.misis.devicemanager.core.ThemeManager
import ru.misis.devicemanager.data.CloudSyncManager
import ru.misis.devicemanager.data.DeviceRepository
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

open class DeviceManagerApplication : Application() {
    private val workspacePreferences by lazy { getSharedPreferences("shared_workspace", Context.MODE_PRIVATE) }
    private val repositories = ConcurrentHashMap<String, DeviceRepository>()

    val activeWorkspaceCode: String?
        get() = workspacePreferences.getString("workspace_code", null)

    /** The local database is selected per workspace so switching codes never mixes registries. */
    val repository: DeviceRepository
        get() = repositoryFor(activeWorkspaceCode)

    val cloudSync by lazy {
        CloudSyncManager(
            context = this,
            repositoryFor = ::repositoryFor,
            assignDatabase = ::assignWorkspaceDatabase,
        )
    }

    open val databaseDispatcher: CoroutineDispatcher = Dispatchers.IO

    @Synchronized
    fun repositoryFor(code: String?): DeviceRepository {
        val name = databaseName(code)
        val key = "${code.orEmpty()}::$name"
        return repositories.getOrPut(key) {
            DeviceRepository(this, name) { canEditWorkspace(code) }
        }
    }

    fun canEditActiveWorkspace(): Boolean = canEditWorkspace(activeWorkspaceCode)

    private fun canEditWorkspace(code: String?): Boolean {
        if (code == null) return true
        val role = workspacePreferences.getString(rolePreferenceKey(code), null)
        return role == "owner" || role == "editor" || role == "member"
    }

    @Synchronized
    private fun assignWorkspaceDatabase(code: String, useLocalDatabase: Boolean) {
        val key = databasePreferenceKey(code)
        if (workspacePreferences.contains(key)) return
        val dbName = if (useLocalDatabase) localDatabaseName() else "device_manager_${digest(code).take(24)}.db"
        workspacePreferences.edit().putString(key, dbName).apply()
    }

    private fun databaseName(code: String?): String {
        if (code == null) return localDatabaseName()
        val key = databasePreferenceKey(code)
        workspacePreferences.getString(key, null)?.let { return it }

        // An installation upgraded from 1.2.0 has one saved code and one legacy SQLite file.
        if (workspacePreferences.getString("workspace_code", null) == code) {
            val legacyName = localDatabaseName()
            workspacePreferences.edit().putString(key, legacyName).apply()
            return legacyName
        }
        return "device_manager_${digest(code).take(24)}.db"
    }

    private fun localDatabaseName(): String = workspacePreferences.getString("local_database_name", null)
        ?: "device_manager.db"

    private fun databasePreferenceKey(code: String) = "database_${digest(code).take(24)}"
    private fun rolePreferenceKey(code: String) = "role_${digest(code).take(24)}"
    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    override fun onCreate() {
        super.onCreate()
        ThemeManager.applySavedTheme(this)
        cloudSync.startIfConnected()
    }
}
