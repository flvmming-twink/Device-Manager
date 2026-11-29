package ru.misis.devicemanager.ui

import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.misis.devicemanager.DeviceManagerApplication
import ru.misis.devicemanager.R
import ru.misis.devicemanager.data.Device
import ru.misis.devicemanager.data.RepairPriority
import ru.misis.devicemanager.data.RepairStage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RepairQueueActivity : DeviceActivity() {
    private val repository by lazy { (application as DeviceManagerApplication).repository }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_repair_queue)
        findViewById<MaterialToolbar>(R.id.repairQueueToolbar).setNavigationOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        lifecycleScope.launch {
            val requests = withContext(Dispatchers.IO) {
                repository.all().filter { it.deletedAt == null && it.repairStage in ACTIVE_STAGES }
                    .sortedWith(compareBy<Device> { priorityRank(it.repairPriority) }
                        .thenBy { it.repairDueAt ?: Long.MAX_VALUE }
                        .thenBy { it.repairCreatedAt ?: it.updatedAt })
            }
            findViewById<TextView>(R.id.repairQueueCount).text = getString(R.string.repair_queue_count, requests.size)
            findViewById<View>(R.id.repairQueueEmpty).isVisible = requests.isEmpty()
            val list = findViewById<LinearLayout>(R.id.repairQueueList)
            list.removeAllViews()
            requests.forEachIndexed { index, device ->
                if (index > 0) list.addView(View(this@RepairQueueActivity).apply {
                    setBackgroundColor(ContextCompat.getColor(this@RepairQueueActivity, R.color.device_divider))
                }, LinearLayout.LayoutParams(-1, dp(1)))
                list.addView(requestRow(device), LinearLayout.LayoutParams(-1, -2))
            }
        }
    }

    private fun requestRow(device: Device) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(92)
        setPadding(dp(20), dp(12), dp(20), dp(12))
        val value = TypedValue()
        if (theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)) setBackgroundResource(value.resourceId)
        isClickable = true
        isFocusable = true
        contentDescription = "${device.name}, ${getString(R.string.inventory_number_card, device.inventoryNumber)}"
        setOnClickListener {
            startActivity(Intent(this@RepairQueueActivity, RepairWorkflowActivity::class.java)
                .putExtra(RepairWorkflowActivity.EXTRA_DEVICE_ID, device.id))
        }
        addView(TextView(this@RepairQueueActivity).apply {
            text = device.name
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(this@RepairQueueActivity, R.color.text_primary))
        })
        addView(TextView(this@RepairQueueActivity).apply {
            text = getString(R.string.repair_queue_inventory_location,
                device.inventoryNumber, listOf(device.building, device.room).filter(String::isNotBlank).joinToString(" · "))
            textSize = 14f
            setTextColor(ContextCompat.getColor(this@RepairQueueActivity, R.color.device_secondary))
            setPadding(0, dp(3), 0, 0)
        })
        addView(TextView(this@RepairQueueActivity).apply {
            text = "${stageLabel(device.repairStage)} · ${priorityLabel(device.repairPriority)}"
            textSize = 14f
            setTextColor(ContextCompat.getColor(this@RepairQueueActivity, R.color.device_repair))
            setPadding(0, dp(3), 0, 0)
        })
        val meta = listOf(
            getString(R.string.repair_queue_assignee,
                device.repairAssignee.ifBlank { getString(R.string.repair_unassigned) }),
            device.repairDueAt?.let { getString(R.string.repair_queue_due, formatDate(it)) },
        ).filterNotNull().joinToString(" · ")
        addView(TextView(this@RepairQueueActivity).apply {
            text = meta
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@RepairQueueActivity, R.color.device_secondary))
            setPadding(0, dp(3), 0, 0)
        })
    }

    private fun stageLabel(stage: RepairStage) = getString(when (stage) {
        RepairStage.NONE -> R.string.repair_stage_none
        RepairStage.NEW -> R.string.repair_stage_new
        RepairStage.ASSIGNED -> R.string.repair_stage_assigned
        RepairStage.IN_PROGRESS -> R.string.repair_stage_in_progress
        RepairStage.WAITING_PARTS -> R.string.repair_stage_waiting_parts
        RepairStage.COMPLETED -> R.string.repair_stage_completed
        RepairStage.CANCELLED -> R.string.repair_stage_cancelled
    })

    private fun priorityLabel(priority: RepairPriority) = getString(when (priority) {
        RepairPriority.LOW -> R.string.repair_priority_low
        RepairPriority.NORMAL -> R.string.repair_priority_normal
        RepairPriority.HIGH -> R.string.repair_priority_high
        RepairPriority.URGENT -> R.string.repair_priority_urgent
    })

    private fun priorityRank(priority: RepairPriority) = when (priority) {
        RepairPriority.URGENT -> 0
        RepairPriority.HIGH -> 1
        RepairPriority.NORMAL -> 2
        RepairPriority.LOW -> 3
    }

    private fun formatDate(timestamp: Long) = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(timestamp))
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private val ACTIVE_STAGES = setOf(
            RepairStage.NEW, RepairStage.ASSIGNED, RepairStage.IN_PROGRESS, RepairStage.WAITING_PARTS,
        )
    }
}
