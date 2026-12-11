package ru.misis.devicemanager.ui

import android.content.Intent
import android.os.Bundle
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.misis.devicemanager.DeviceManagerApplication
import ru.misis.devicemanager.R
import ru.misis.devicemanager.data.CloudConflict

class CloudConflictsActivity : DeviceActivity() {
    private lateinit var app: DeviceManagerApplication
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as DeviceManagerApplication
        if (!app.canEditActiveWorkspace()) {
            finish()
            return
        }
        setContentView(R.layout.activity_cloud_conflicts)
        findViewById<ImageButton>(R.id.conflictsBack).setOnClickListener { finish() }
        list = findViewById(R.id.conflictsList)
        loadConflicts()
    }

    override fun onResume() {
        super.onResume()
        if (::list.isInitialized) loadConflicts()
    }

    private fun loadConflicts() {
        lifecycleScope.launch {
            val conflicts = withContext(app.databaseDispatcher) { app.repository.cloudConflicts() }
            render(conflicts)
        }
    }

    private fun render(conflicts: List<CloudConflict>) {
        list.removeAllViews()
        if (conflicts.isEmpty()) {
            list.addView(TextView(this).apply {
                setText(R.string.cloud_conflicts_empty)
                setTextColor(ContextCompat.getColor(this@CloudConflictsActivity, R.color.device_secondary))
                textSize = 16f
                setPadding(dp(4), dp(20), dp(4), dp(12))
            })
            return
        }
        conflicts.forEach { conflict ->
            val local = conflict.localDevice
            val card = MaterialCardView(this).apply {
                radius = dp(14).toFloat()
                strokeWidth = dp(1)
                strokeColor = ContextCompat.getColor(this@CloudConflictsActivity, R.color.card_stroke)
                setCardBackgroundColor(ContextCompat.getColor(this@CloudConflictsActivity, R.color.surface))
                isClickable = true
                isFocusable = true
                setOnClickListener { showOptions(conflict) }
            }
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
            }
            content.addView(TextView(this).apply {
                text = local.name
                setTextColor(ContextCompat.getColor(this@CloudConflictsActivity, R.color.text_primary))
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            content.addView(TextView(this).apply {
                text = getString(R.string.cloud_conflict_device_summary, local.organization,
                    local.inventoryNumber, local.room)
                setTextColor(ContextCompat.getColor(this@CloudConflictsActivity, R.color.device_secondary))
                textSize = 14f
                setPadding(0, dp(4), 0, 0)
            })
            card.addView(content)
            list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
    }

    private fun showOptions(conflict: CloudConflict) {
        val local = conflict.localDevice
        val remote = conflict.remoteDevice
        val details = buildString {
            append(getString(R.string.cloud_conflict_local_label)).append(":\n")
            append(getString(R.string.cloud_conflict_device_summary, local.name, local.inventoryNumber, local.room))
            append("\n\n")
            append(getString(R.string.cloud_conflict_remote_label)).append(":\n")
            append(getString(R.string.cloud_conflict_device_summary, remote.name, remote.inventoryNumber, remote.room))
            append("\n\n")
            append(getString(R.string.cloud_conflict_resolve_body))
            append("\n\n")
            append(getString(R.string.cloud_conflict_separate_hint))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cloud_conflict_resolve_title)
            .setMessage(details)
            .setPositiveButton(R.string.cloud_conflict_keep_local) { _, _ ->
                startActivity(Intent(this, DeviceEditorActivity::class.java)
                    .putExtra(DeviceEditorActivity.EXTRA_ID, 0L)
                    .putExtra(DeviceEditorActivity.EXTRA_CONFLICT_ID, conflict.id))
            }
            .setNegativeButton(R.string.cloud_conflict_keep_remote) { _, _ -> confirmDiscard(conflict) }
            .setNeutralButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDiscard(conflict: CloudConflict) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cloud_conflict_discard_title)
            .setMessage(R.string.cloud_conflict_discard_body)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.cloud_conflict_keep_remote) { _, _ ->
                lifecycleScope.launch {
                    val removed = withContext(Dispatchers.IO) { app.repository.discardCloudConflict(conflict.id) }
                    Snackbar.make(list, if (removed) R.string.cloud_conflict_discard_done
                        else R.string.cloud_conflict_remote_missing, Snackbar.LENGTH_LONG).show()
                    loadConflicts()
                }
            }
            .show()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
