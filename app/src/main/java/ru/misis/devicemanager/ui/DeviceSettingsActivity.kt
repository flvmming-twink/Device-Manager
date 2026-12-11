package ru.misis.devicemanager.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import ru.misis.devicemanager.R

class DeviceSettingsActivity : DeviceActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_device_settings)
        findViewById<ImageButton>(R.id.settingsBack).setOnClickListener { finish() }
        val trash = intent.getBooleanExtra(EXTRA_TRASH, false)
        val canEdit = (application as ru.misis.devicemanager.DeviceManagerApplication).canEditActiveWorkspace()
        val rows = findViewById<LinearLayout>(R.id.settingsRows)

        if (!trash) {
            section(rows, R.string.settings_data_group)
            row(rows, R.string.export_xlsx, ACTION_EXPORT_XLSX)
            val conflictCount = (application as ru.misis.devicemanager.DeviceManagerApplication).repository.cloudConflicts().size
            if (canEdit && conflictCount > 0) row(rows, getString(R.string.cloud_conflicts_action_count, conflictCount), ACTION_CONFLICTS)
            if (canEdit) {
                row(rows, R.string.import_xlsx, ACTION_IMPORT_XLSX)
                row(rows, R.string.transfer_menu, ACTION_TRANSFER)
            }
            val app = application as ru.misis.devicemanager.DeviceManagerApplication
            if (app.activeWorkspaceCode == null || app.cloudSync.isActiveWorkspaceOwner) {
                row(rows, R.string.clear_database, ACTION_CLEAR_DATABASE)
            }
        }
        section(rows, R.string.settings_maintenance_group)
        row(rows, R.string.repair_queue_menu, ACTION_REPAIRS)
        if (canEdit) {
            section(rows, R.string.settings_registry_group)
            row(rows, if (trash) R.string.inventory_title else R.string.trash_title,
                if (trash) ACTION_INVENTORY else ACTION_TRASH)
            if (!trash) {
                row(rows, R.string.audit_menu, ACTION_AUDIT)
                row(rows, R.string.bulk_edit_menu, ACTION_BULK)
            }
        }
        section(rows, R.string.settings_app_group)
        row(rows, R.string.settings_cloud_title, ACTION_CLOUD)
        row(rows, R.string.theme_title, ACTION_THEME)
        row(rows, R.string.qr_hub, ACTION_QR)
        row(rows, R.string.about_action, ACTION_ABOUT)
    }

    private fun section(container: LinearLayout, label: Int) {
        container.addView(TextView(this).apply {
            setText(label)
            setTextColor(ContextCompat.getColor(this@DeviceSettingsActivity, R.color.device_secondary))
            textSize = 12f
            letterSpacing = .08f
            setPadding(dp(4), dp(20), dp(4), dp(6))
        })
    }

    private fun row(container: LinearLayout, title: Int, action: String) {
        row(container, getString(title), action)
    }

    private fun row(container: LinearLayout, title: String, action: String) {
        val item = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(4), dp(8), dp(8), dp(8))
            val value = TypedValue()
            if (theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)) {
                setBackgroundResource(value.resourceId)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (action == ACTION_CLOUD) {
                    startActivity(Intent(this@DeviceSettingsActivity, CloudSyncActivity::class.java))
                    return@setOnClickListener
                }
                setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_ACTION, action))
                finish()
            }
        }
        item.addView(TextView(this).apply {
            setText(title)
            setTextColor(ContextCompat.getColor(this@DeviceSettingsActivity, R.color.text_primary))
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        container.addView(item, LinearLayout.LayoutParams(-1, -2))
        container.addView(View(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@DeviceSettingsActivity, R.color.card_stroke))
        }, LinearLayout.LayoutParams(-1, dp(1)))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_ACTION = "settings_action"
        const val EXTRA_TRASH = "settings_trash"
        const val ACTION_TRASH = "trash"
        const val ACTION_INVENTORY = "inventory"
        const val ACTION_EXPORT_XLSX = "export_xlsx"
        const val ACTION_IMPORT_XLSX = "import_xlsx"
        const val ACTION_CLEAR_DATABASE = "clear_database"
        const val ACTION_TRANSFER = "transfer"
        const val ACTION_AUDIT = "audit"
        const val ACTION_BULK = "bulk"
        const val ACTION_THEME = "theme"
        const val ACTION_QR = "qr"
        const val ACTION_ABOUT = "about"
        const val ACTION_CLOUD = "cloud"
        const val ACTION_REPAIRS = "repairs"
        const val ACTION_CONFLICTS = "cloud_conflicts"
    }
}
