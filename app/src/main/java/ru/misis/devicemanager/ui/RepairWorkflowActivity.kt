package ru.misis.devicemanager.ui

import android.app.DatePickerDialog
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.misis.devicemanager.DeviceManagerApplication
import ru.misis.devicemanager.R
import ru.misis.devicemanager.data.Device
import ru.misis.devicemanager.data.DeviceStatus
import ru.misis.devicemanager.data.RepairPriority
import ru.misis.devicemanager.data.RepairStage
import ru.misis.devicemanager.data.SaveResult
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class RepairWorkflowActivity : DeviceActivity() {
    private val repository by lazy { (application as DeviceManagerApplication).repository }
    private var device: Device? = null
    private var creating = false
    private var dueAt: Long? = null
    private var canEdit = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_repair_workflow)
        findViewById<MaterialToolbar>(R.id.repairToolbar).setNavigationOnClickListener { finish() }
        canEdit = (application as DeviceManagerApplication).canEditActiveWorkspace()
        findViewById<View>(R.id.repairSave).setOnClickListener { save() }
        findViewById<View>(R.id.repairDueDate).setOnClickListener { pickDueDate() }
        findViewById<View>(R.id.repairClearDueDate).setOnClickListener { setDueDate(null) }
        load()
    }

    private fun load() {
        findViewById<View>(R.id.repairProgress).isVisible = true
        lifecycleScope.launch {
            val record = withContext(Dispatchers.IO) {
                repository.find(intent.getLongExtra(EXTRA_DEVICE_ID, 0L))
            }
            findViewById<View>(R.id.repairProgress).isVisible = false
            if (record == null || record.deletedAt != null) {
                Snackbar.make(findViewById(R.id.repairRoot), R.string.repair_not_found, Snackbar.LENGTH_LONG).show()
                finish()
                return@launch
            }
            device = record
            bind(record)
        }
    }

    private fun bind(record: Device) {
        val hasOpenRequest = record.repairStage !in setOf(RepairStage.NONE, RepairStage.COMPLETED, RepairStage.CANCELLED)
        creating = !hasOpenRequest
        val stageSpinner = findViewById<Spinner>(R.id.repairStage)
        val prioritySpinner = findViewById<Spinner>(R.id.repairPriority)
        val stageLabels = resources.getStringArray(R.array.repair_stages).toList()
        val priorityLabels = resources.getStringArray(R.array.repair_priorities).toList()
        val initialStage = if (creating) RepairStage.NEW else record.repairStage
        stageSpinner.setup(stageLabels, (initialStage.ordinal - 1).coerceIn(0, stageLabels.lastIndex))
        prioritySpinner.setup(priorityLabels, record.repairPriority.ordinal)
        stageSpinner.onItemSelectedListener = Selection { updateStageFields() }

        findViewById<TextView>(R.id.repairDeviceSummary).text =
            "${record.name}\n${getString(R.string.inventory_number_card, record.inventoryNumber)}"
        findViewById<MaterialToolbar>(R.id.repairToolbar).title = getString(
            if (creating) R.string.repair_new_title else R.string.repair_edit_title,
        )
        findViewById<TextInputEditText>(R.id.repairAssignee).setText(if (creating) "" else record.repairAssignee)
        findViewById<TextInputEditText>(R.id.repairProblem).setText(if (creating) "" else record.repairNotes)
        findViewById<TextInputEditText>(R.id.repairResult).setText(if (creating) "" else record.repairResult)
        dueAt = if (creating) null else record.repairDueAt
        setDueDate(dueAt)

        findViewById<View>(R.id.repairReadOnlyBanner).isVisible = !canEdit
        listOf(R.id.repairStage, R.id.repairPriority).forEach { findViewById<Spinner>(it).isEnabled = canEdit }
        listOf(R.id.repairAssignee, R.id.repairProblem, R.id.repairResult).forEach {
            findViewById<EditText>(it).isEnabled = canEdit
        }
        findViewById<View>(R.id.repairDueDate).isEnabled = canEdit
        findViewById<View>(R.id.repairClearDueDate).isVisible = canEdit && dueAt != null
        findViewById<View>(R.id.repairClearDueDate).isEnabled = canEdit
        findViewById<View>(R.id.repairSave).isVisible = canEdit
        updateStageFields()
    }

    private fun updateStageFields() {
        val stage = selectedStage()
        val completed = stage == RepairStage.COMPLETED
        findViewById<View>(R.id.repairResultBlock).isVisible = completed
        findViewById<View>(R.id.repairCompleteHint).isVisible = completed
    }

    private fun selectedStage() = RepairStage.entries[
        (findViewById<Spinner>(R.id.repairStage).selectedItemPosition + 1).coerceIn(1, RepairStage.entries.lastIndex),
    ]

    private fun setDueDate(timestamp: Long?) {
        dueAt = timestamp
        findViewById<Button>(R.id.repairDueDate).text = timestamp?.let(::formatDate) ?: getString(R.string.repair_no_deadline)
        findViewById<View>(R.id.repairClearDueDate).isVisible = canEdit && timestamp != null
    }

    private fun pickDueDate() {
        if (!canEdit) return
        val calendar = Calendar.getInstance().apply { timeInMillis = dueAt ?: System.currentTimeMillis() }
        DatePickerDialog(this, { _, year, month, day ->
            val selected = Calendar.getInstance().apply {
                set(year, month, day, 23, 59, 59)
                set(Calendar.MILLISECOND, 999)
            }
            setDueDate(selected.timeInMillis)
        }, calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH), calendar.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun save() {
        val current = device ?: return
        if (!canEdit) return
        val stage = selectedStage()
        val problem = findViewById<TextInputEditText>(R.id.repairProblem).text?.toString().orEmpty().trim()
        val result = findViewById<TextInputEditText>(R.id.repairResult).text?.toString().orEmpty().trim()
        findViewById<TextInputLayout>(R.id.repairProblemLayout).error = null
        if (creating && problem.isBlank()) {
            findViewById<TextInputLayout>(R.id.repairProblemLayout).error = getString(R.string.repair_problem_required)
            return
        }
        if (stage == RepairStage.COMPLETED && result.isBlank()) {
            findViewById<TextInputLayout>(R.id.repairResultBlock).error = getString(R.string.repair_result_required)
            return
        }

        val now = System.currentTimeMillis()
        val nextStatus = when {
            creating && current.status == DeviceStatus.ACTIVE -> DeviceStatus.NEEDS_REPAIR
            stage == RepairStage.COMPLETED && current.status in setOf(DeviceStatus.NEEDS_REPAIR, DeviceStatus.BROKEN) -> DeviceStatus.ACTIVE
            else -> current.status
        }
        val next = current.copy(
            status = nextStatus,
            repairStage = stage,
            repairPriority = RepairPriority.entries[findViewById<Spinner>(R.id.repairPriority).selectedItemPosition
                .coerceIn(0, RepairPriority.entries.lastIndex)],
            repairAssignee = findViewById<TextInputEditText>(R.id.repairAssignee).text?.toString().orEmpty(),
            repairDueAt = dueAt,
            repairNotes = problem,
            repairResult = if (stage == RepairStage.COMPLETED) result else "",
            repairCreatedAt = if (creating) now else current.repairCreatedAt ?: now,
            repairUpdatedAt = now,
        )
        findViewById<View>(R.id.repairSave).isEnabled = false
        lifecycleScope.launch {
            val outcome = runCatching { withContext(Dispatchers.IO) { repository.save(next) } }
            findViewById<View>(R.id.repairSave).isEnabled = canEdit
            outcome.onSuccess { saved ->
                when (saved) {
                    is SaveResult.Saved -> {
                        setResult(RESULT_OK)
                        finish()
                    }
                    is SaveResult.Invalid -> Snackbar.make(findViewById(R.id.repairRoot), R.string.repair_save_error, Snackbar.LENGTH_LONG).show()
                    SaveResult.DuplicateInventory, SaveResult.Missing ->
                        Snackbar.make(findViewById(R.id.repairRoot), R.string.repair_save_error, Snackbar.LENGTH_LONG).show()
                }
            }.onFailure {
                Snackbar.make(findViewById(R.id.repairRoot), R.string.repair_save_error, Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private fun formatDate(timestamp: Long) = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(timestamp))

    companion object { const val EXTRA_DEVICE_ID = "repair_device_id" }
}
