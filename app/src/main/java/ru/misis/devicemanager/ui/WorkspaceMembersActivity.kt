package ru.misis.devicemanager.ui

import android.content.res.ColorStateList
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch
import ru.misis.devicemanager.DeviceManagerApplication
import ru.misis.devicemanager.R
import ru.misis.devicemanager.data.CloudWorkspace
import ru.misis.devicemanager.data.WorkspaceAdminState
import ru.misis.devicemanager.data.WorkspaceJoinRequest
import ru.misis.devicemanager.data.WorkspaceMember
import ru.misis.devicemanager.data.WorkspaceRole

class WorkspaceMembersActivity : DeviceActivity() {
    private val app by lazy { application as DeviceManagerApplication }
    private val manager by lazy { app.cloudSync }
    private var activeWorkspace: CloudWorkspace? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_workspace_members)
        findViewById<ImageButton>(R.id.workspaceMembersBack).setOnClickListener { finish() }
        activeWorkspace = manager.workspaces.value?.firstOrNull { it.code == app.activeWorkspaceCode }
        if (activeWorkspace?.role != WorkspaceRole.OWNER) {
            Toast.makeText(this, R.string.cloud_owner_only, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val workspace = checkNotNull(activeWorkspace)
        findViewById<TextView>(R.id.workspaceMembersSubtitle).text = getString(
            R.string.cloud_member_workspace_subtitle,
            workspace.name,
            manager.shareCode(workspace.code).orEmpty(),
        )
        manager.adminState.observe(this, ::render)
    }

    private fun render(state: WorkspaceAdminState) {
        val requestContainer = findViewById<LinearLayout>(R.id.workspaceRequests)
        val memberContainer = findViewById<LinearLayout>(R.id.workspaceMembers)
        requestContainer.removeAllViews()
        memberContainer.removeAllViews()
        findViewById<View>(R.id.workspaceRequestsEmpty).isVisible = state.requests.isEmpty()
        findViewById<View>(R.id.workspaceMembersEmpty).isVisible = state.members.isEmpty()
        state.requests.forEachIndexed { index, request ->
            if (index > 0) addDivider(requestContainer)
            addRequest(requestContainer, request)
        }
        state.members.forEachIndexed { index, member ->
            if (index > 0) addDivider(memberContainer)
            addMember(memberContainer, member)
        }
    }

    private fun addRequest(container: LinearLayout, request: WorkspaceJoinRequest) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, dp(10))
        }
        row.addView(TextView(this).apply {
            text = request.deviceName
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(getColorCompat(R.color.text_primary))
        })
        row.addView(TextView(this).apply {
            text = getString(R.string.cloud_request_uid, request.uid.take(10))
            textSize = 12f
            setTextColor(getColorCompat(R.color.device_secondary))
            setPadding(0, dp(3), 0, dp(4))
        })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        actions.addView(actionButton(getString(R.string.cloud_grant_view), false) {
            runAction { manager.approveRequest(request.uid, WorkspaceRole.VIEWER) }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        actions.addView(actionButton(getString(R.string.cloud_grant_edit), true) {
            runAction { manager.approveRequest(request.uid, WorkspaceRole.EDITOR) }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        actions.addView(actionButton(getString(R.string.cloud_reject), false) {
            runAction { manager.rejectRequest(request.uid) }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        row.addView(actions)
        container.addView(row, LinearLayout.LayoutParams(-1, -2))
    }

    private fun addMember(container: LinearLayout, member: WorkspaceMember) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(84)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(12), dp(4), dp(12))
            isClickable = true
            isFocusable = true
            background = androidx.core.content.ContextCompat.getDrawable(this@WorkspaceMembersActivity, android.R.drawable.list_selector_background)
            setOnClickListener { openMember(member) }
        }
        row.addView(TextView(this).apply {
            text = if (member.isCurrentUser) getString(R.string.cloud_member_owner_name, member.name) else member.name
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(getColorCompat(R.color.text_primary))
        })
        row.addView(TextView(this).apply {
            text = listOfNotNull(
                roleLabel(member.role), member.deviceModel.takeIf(String::isNotBlank),
                member.androidVersion.takeIf(String::isNotBlank)?.let { "Android $it" },
            ).joinToString(" · ")
            textSize = 12f
            setTextColor(getColorCompat(R.color.device_secondary))
            setPadding(0, dp(3), 0, dp(4))
        })
        row.addView(TextView(this).apply {
            setText(R.string.cloud_member_open_detail)
            textSize = 12f
            setTextColor(getColorCompat(R.color.device_accent))
        })
        container.addView(row, LinearLayout.LayoutParams(-1, -2))
    }

    private fun openMember(member: WorkspaceMember) {
        startActivity(Intent(this, WorkspaceMemberDetailsActivity::class.java).apply {
            putExtra(WorkspaceMemberDetailsActivity.EXTRA_UID, member.uid)
            putExtra(WorkspaceMemberDetailsActivity.EXTRA_NAME, member.name)
            putExtra(WorkspaceMemberDetailsActivity.EXTRA_ROLE, member.role.wireValue)
            putExtra(WorkspaceMemberDetailsActivity.EXTRA_JOINED, member.joinedAt)
            putExtra(WorkspaceMemberDetailsActivity.EXTRA_CURRENT, member.isCurrentUser)
            putExtra(WorkspaceMemberDetailsActivity.EXTRA_MODEL, member.deviceModel)
            putExtra(WorkspaceMemberDetailsActivity.EXTRA_ANDROID, member.androidVersion)
        })
    }

    private fun addDivider(container: LinearLayout) {
        container.addView(View(this).apply { setBackgroundColor(getColorCompat(R.color.device_divider)) },
            LinearLayout.LayoutParams(-1, dp(1)))
    }

    private fun actionButton(label: String, outlined: Boolean, action: () -> Unit): MaterialButton =
        MaterialButton(this).apply {
            text = label
            isAllCaps = false
            minHeight = dp(48)
            insetTop = 0
            insetBottom = 0
            textSize = 12f
            if (!outlined) {
                backgroundTintList = ColorStateList.valueOf(getColorCompat(R.color.surface))
                setTextColor(getColorCompat(R.color.device_accent))
            }
            setOnClickListener { action() }
        }

    private fun roleLabel(role: WorkspaceRole): String = getString(when (role) {
        WorkspaceRole.OWNER -> R.string.cloud_role_owner
        WorkspaceRole.EDITOR, WorkspaceRole.LEGACY_EDITOR -> R.string.cloud_role_editor
        WorkspaceRole.VIEWER -> R.string.cloud_role_viewer
    })

    private fun runAction(action: suspend () -> Unit) {
        lifecycleScope.launch {
            runCatching { action() }.onFailure { error ->
                Toast.makeText(this@WorkspaceMembersActivity,
                    error.message ?: getString(R.string.cloud_error_generic), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun getColorCompat(color: Int) = androidx.core.content.ContextCompat.getColor(this, color)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
