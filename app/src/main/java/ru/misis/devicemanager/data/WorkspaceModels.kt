package ru.misis.devicemanager.data

enum class WorkspaceRole(val wireValue: String) {
    OWNER("owner"), EDITOR("editor"), VIEWER("viewer"), LEGACY_EDITOR("member");

    val canEdit: Boolean get() = this != VIEWER

    companion object {
        fun fromWire(value: String?): WorkspaceRole? = when (value) {
            "owner" -> OWNER
            "editor" -> EDITOR
            "viewer" -> VIEWER
            "member" -> LEGACY_EDITOR
            else -> null
        }
    }
}

data class CloudWorkspace(val code: String, val name: String, val role: WorkspaceRole)

data class WorkspaceMember(
    val uid: String,
    val name: String,
    val role: WorkspaceRole,
    val joinedAt: Long,
    val isCurrentUser: Boolean,
    val deviceModel: String = "",
    val androidVersion: String = "",
)

data class WorkspaceJoinRequest(
    val uid: String,
    val deviceName: String,
    val requestedAt: Long,
    val deviceModel: String = "",
    val androidVersion: String = "",
)

data class WorkspaceAdminState(
    val members: List<WorkspaceMember> = emptyList(),
    val requests: List<WorkspaceJoinRequest> = emptyList(),
)

sealed class WorkspaceJoinResult {
    data class Joined(val code: String) : WorkspaceJoinResult()
    data class WaitingForOwner(val code: String) : WorkspaceJoinResult()
}
