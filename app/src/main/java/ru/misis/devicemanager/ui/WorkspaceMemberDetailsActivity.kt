package ru.misis.devicemanager.ui

import android.os.Bundle
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.launch
import ru.misis.devicemanager.DeviceManagerApplication
import ru.misis.devicemanager.R
import ru.misis.devicemanager.data.WorkspaceRole
import java.text.DateFormat
import java.util.Date

class WorkspaceMemberDetailsActivity : DeviceActivity() {
    private val app by lazy { application as DeviceManagerApplication }
    private val manager by lazy { app.cloudSync }
    private lateinit var uid: String
    private lateinit var memberName: String
    private lateinit var role: WorkspaceRole

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_workspace_member_details)
        findViewById<ImageButton>(R.id.workspaceMemberBack).setOnClickListener { finish() }

        uid = intent.getStringExtra(EXTRA_UID).orEmpty()
        memberName = intent.getStringExtra(EXTRA_NAME).orEmpty()
        role = WorkspaceRole.fromWire(intent.getStringExtra(EXTRA_ROLE)) ?: WorkspaceRole.VIEWER
        val joinedAt = intent.getLongExtra(EXTRA_JOINED, 0L)
        val isCurrent = intent.getBooleanExtra(EXTRA_CURRENT, false)
        val model = intent.getStringExtra(EXTRA_MODEL).orEmpty()
        val androidVersion = intent.getStringExtra(EXTRA_ANDROID).orEmpty()

        findViewById<TextView>(R.id.workspaceMemberName).text = memberName
        findViewById<TextView>(R.id.workspaceMemberUid).text = getString(R.string.cloud_request_uid, uid)
        findViewById<TextView>(R.id.workspaceMemberModel).text = model.ifBlank { getString(R.string.cloud_member_unknown_model) }
        findViewById<TextView>(R.id.workspaceMemberAndroid).text = androidVersion.ifBlank { getString(R.string.cloud_member_unknown_android) }
        findViewById<TextView>(R.id.workspaceMemberRole).text = roleLabel(role)
        findViewById<TextView>(R.id.workspaceMemberJoined).text = if (joinedAt > 0) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(joinedAt))
        } else getString(R.string.cloud_member_unknown_date)

        val actionsVisible = !isCurrent && app.cloudSync.isActiveWorkspaceOwner
        findViewById<MaterialButton>(R.id.workspaceMemberRename).isVisible = actionsVisible
        findViewById<MaterialButton>(R.id.workspaceMemberAccess).isVisible = actionsVisible
        findViewById<MaterialButton>(R.id.workspaceMemberRevoke).isVisible = actionsVisible
        findViewById<MaterialButton>(R.id.workspaceMemberRename).setOnClickListener { rename() }
        findViewById<MaterialButton>(R.id.workspaceMemberAccess).setOnClickListener { chooseRole() }
        findViewById<MaterialButton>(R.id.workspaceMemberRevoke).setOnClickListener { confirmRevoke() }
    }

    private fun rename() {
        val input = TextInputEditText(this).apply {
            setText(memberName)
            setSelection(text?.length ?: 0)
            hint = getString(R.string.cloud_device_name_hint)
            maxLines = 1
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cloud_rename_device_dialog)
            .setMessage(R.string.cloud_rename_device_explanation)
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val newName = input.text?.toString().orEmpty().trim()
                lifecycleScope.launch {
                    runCatching { manager.renameMember(uid, newName) }
                        .onSuccess { Toast.makeText(this@WorkspaceMemberDetailsActivity, R.string.cloud_rename_saved, Toast.LENGTH_SHORT).show(); finish() }
                        .onFailure(::showError)
                }
            }.show()
    }

    private fun chooseRole() {
        val current = if (role == WorkspaceRole.VIEWER) 0 else 1
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cloud_access_dialog_title)
            .setSingleChoiceItems(arrayOf(getString(R.string.cloud_role_viewer), getString(R.string.cloud_role_editor)), current) { dialog, selected ->
                val nextRole = if (selected == 0) WorkspaceRole.VIEWER else WorkspaceRole.EDITOR
                dialog.dismiss()
                if (nextRole != role) lifecycleScope.launch {
                    runCatching { manager.changeMemberRole(uid, nextRole) }
                        .onSuccess { Toast.makeText(this@WorkspaceMemberDetailsActivity, R.string.cloud_access_saved, Toast.LENGTH_SHORT).show(); finish() }
                        .onFailure(::showError)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmRevoke() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cloud_revoke_title)
            .setMessage(getString(R.string.cloud_revoke_message, memberName))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.cloud_revoke) { _, _ ->
                lifecycleScope.launch {
                    runCatching { manager.revokeMember(uid) }
                        .onSuccess { Toast.makeText(this@WorkspaceMemberDetailsActivity, R.string.cloud_member_removed, Toast.LENGTH_SHORT).show(); finish() }
                        .onFailure(::showError)
                }
            }.show()
    }

    private fun roleLabel(value: WorkspaceRole) = getString(when (value) {
        WorkspaceRole.OWNER -> R.string.cloud_role_owner
        WorkspaceRole.EDITOR, WorkspaceRole.LEGACY_EDITOR -> R.string.cloud_role_editor
        WorkspaceRole.VIEWER -> R.string.cloud_role_viewer
    })

    private fun showError(error: Throwable) = Toast.makeText(
        this, error.message ?: getString(R.string.cloud_error_generic), Toast.LENGTH_LONG,
    ).show()

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_UID = "member_uid"
        const val EXTRA_NAME = "member_name"
        const val EXTRA_ROLE = "member_role"
        const val EXTRA_JOINED = "member_joined"
        const val EXTRA_CURRENT = "member_current"
        const val EXTRA_MODEL = "member_model"
        const val EXTRA_ANDROID = "member_android"
    }
}
