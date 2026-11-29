package ru.misis.devicemanager.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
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
import ru.misis.devicemanager.data.CloudSyncState
import ru.misis.devicemanager.data.CloudWorkspace
import ru.misis.devicemanager.data.WorkspaceJoinResult
import ru.misis.devicemanager.data.WorkspaceRole

class CloudSyncActivity : DeviceActivity() {
    private val app by lazy { application as DeviceManagerApplication }
    private val manager by lazy { app.cloudSync }
    private var lastActiveCode: String? = null
    private var reopening = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_cloud_sync)
        lastActiveCode = app.activeWorkspaceCode
        manager.startIfConnected()
        findViewById<ImageButton>(R.id.cloudBack).setOnClickListener { finish() }
        findViewById<View>(R.id.cloudCreate).setOnClickListener {
            lifecycleScope.launch {
                runCatching { manager.createWorkspace() }
                    .onSuccess { reopenRegistry() }
                    .onFailure { showError(it) }
            }
        }
        findViewById<View>(R.id.cloudJoin).setOnClickListener {
            val code = findViewById<TextInputEditText>(R.id.cloudCodeInput).text?.toString().orEmpty()
            lifecycleScope.launch {
                runCatching { manager.requestWorkspaceAccess(code) }
                    .onSuccess { result ->
                        when (result) {
                            is WorkspaceJoinResult.Joined -> reopenRegistry()
                            is WorkspaceJoinResult.WaitingForOwner -> findViewById<TextInputEditText>(R.id.cloudCodeInput).setText("")
                        }
                    }
                    .onFailure { showError(it) }
            }
        }
        findViewById<View>(R.id.cloudCopy).setOnClickListener { copyCurrentCode() }
        findViewById<View>(R.id.cloudShare).setOnClickListener { shareCurrentCode() }
        findViewById<View>(R.id.cloudManageMembers).setOnClickListener {
            startActivity(Intent(this, WorkspaceMembersActivity::class.java))
        }
        findViewById<View>(R.id.cloudSetup).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.cloud_setup_dialog_title)
                .setMessage(R.string.cloud_setup_dialog_body)
                .setPositiveButton(R.string.ok, null)
                .show()
        }
        manager.state.observe(this, ::render)
        manager.workspaces.observe(this, ::renderWorkspaces)
    }

    private fun render(state: CloudSyncState) {
        val configured = state.configured
        val code = state.workspaceCode
        val status = state.error ?: state.notice ?: when {
            !configured -> getString(R.string.cloud_status_unavailable)
            code == null -> getString(R.string.cloud_status_not_joined)
            state.connected -> getString(R.string.cloud_status_online)
            else -> getString(R.string.cloud_status_offline)
        }
        findViewById<TextView>(R.id.cloudStatus).text = status
        findViewById<ProgressBar>(R.id.cloudProgress).isVisible = state.busy
        findViewById<MaterialButton>(R.id.cloudCreate).isEnabled = configured && !state.busy
        findViewById<MaterialButton>(R.id.cloudJoin).isEnabled = configured && !state.busy
        findViewById<EditText>(R.id.cloudCodeInput).isEnabled = configured && !state.busy
        findViewById<View>(R.id.cloudSetup).isVisible = !configured
        findViewById<View>(R.id.cloudCurrentGroup).isVisible = code != null
        findViewById<TextView>(R.id.cloudCode).text = manager.shareCode(code).orEmpty()
        findViewById<TextView>(R.id.cloudCurrentName).text = manager.workspaces.value
            ?.firstOrNull { it.code == code }?.name.orEmpty()
        findViewById<View>(R.id.cloudManageMembers).isVisible = state.role == WorkspaceRole.OWNER

        if (code != lastActiveCode && !reopening) {
            lastActiveCode = code
            // An approval or a revocation may change the active local registry.
            reopenRegistry()
        } else if (code == lastActiveCode) {
            lastActiveCode = code
        }
    }

    private fun renderWorkspaces(workspaces: List<CloudWorkspace>) {
        val container = findViewById<LinearLayout>(R.id.cloudWorkspaceList)
        container.removeAllViews()
        if (workspaces.isEmpty()) {
            container.addView(TextView(this).apply {
                setText(R.string.cloud_workspaces_empty)
                textSize = 14f
                setTextColor(getColorCompat(R.color.device_secondary))
                setPadding(0, dp(12), 0, dp(4))
            })
            return
        }
        workspaces.forEachIndexed { index, workspace ->
            if (index > 0) container.addView(View(this).apply {
                setBackgroundColor(getColorCompat(R.color.device_divider))
                layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            })
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(12), 0, dp(8))
            }
            row.addView(TextView(this).apply {
                text = workspace.name
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(getColorCompat(R.color.text_primary))
            })
            row.addView(TextView(this).apply {
                val active = workspace.code == app.activeWorkspaceCode
                text = "${manager.shareCode(workspace.code)} · ${roleLabel(workspace.role)}" +
                    if (active) " · ${getString(R.string.cloud_active_label)}" else ""
                textSize = 13f
                setTextColor(getColorCompat(R.color.device_secondary))
                setPadding(0, dp(3), 0, 0)
            })
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            actions.addView(actionButton(getString(R.string.cloud_rename_local), outlined = false) {
                renameWorkspace(workspace)
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
            if (workspace.code != app.activeWorkspaceCode) {
                actions.addView(actionButton(getString(R.string.cloud_switch_to), outlined = true) {
                    lifecycleScope.launch {
                        runCatching { manager.selectWorkspace(workspace.code) }
                            .onSuccess { reopenRegistry() }
                            .onFailure { showError(it) }
                    }
                }, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
            row.addView(actions)
            container.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun renameWorkspace(workspace: CloudWorkspace) {
        val input = TextInputEditText(this).apply {
            setText(workspace.name)
            setSelection(text?.length ?: 0)
            hint = getString(R.string.cloud_local_name_hint)
            maxLines = 1
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cloud_rename_dialog_title)
            .setMessage(R.string.cloud_rename_dialog_body)
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                runCatching { manager.renameWorkspace(workspace.code, input.text?.toString().orEmpty()) }
                    .onFailure { showError(it) }
            }
            .show()
    }

    private fun actionButton(label: String, outlined: Boolean, action: () -> Unit): MaterialButton =
        MaterialButton(this).apply {
            text = label
            isAllCaps = false
            minHeight = dp(48)
            insetTop = 0
            insetBottom = 0
            textSize = 13f
            if (!outlined) {
                backgroundTintList = ColorStateList.valueOf(getColorCompat(R.color.surface))
                setTextColor(getColorCompat(R.color.device_accent))
            }
            setOnClickListener { action() }
        }

    private fun copyCurrentCode() {
        manager.shareCode()?.let { code ->
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.cloud_title), code))
            Toast.makeText(this, R.string.cloud_code_copied, Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareCurrentCode() {
        manager.shareCode()?.let { code ->
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, code)
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.cloud_title))
            }, getString(R.string.cloud_share_code)))
        }
    }

    private fun reopenRegistry() {
        if (reopening) return
        reopening = true
        startActivity(Intent(this, DeviceListActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK,
        ))
    }

    private fun roleLabel(role: WorkspaceRole): String = getString(when (role) {
        WorkspaceRole.OWNER -> R.string.cloud_role_owner
        WorkspaceRole.EDITOR, WorkspaceRole.LEGACY_EDITOR -> R.string.cloud_role_editor
        WorkspaceRole.VIEWER -> R.string.cloud_role_viewer
    })

    private fun showError(error: Throwable) {
        Toast.makeText(this, error.message ?: getString(R.string.cloud_error_generic), Toast.LENGTH_LONG).show()
    }

    private fun getColorCompat(color: Int) = androidx.core.content.ContextCompat.getColor(this, color)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
