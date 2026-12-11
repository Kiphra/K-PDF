package com.kiphra.kpdf.ui.screens

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kiphra.kpdf.BuildConfig
import com.kiphra.kpdf.R
import com.kiphra.kpdf.data.FileManager
import com.kiphra.kpdf.data.HistoryManager
import com.kiphra.kpdf.data.OperationType
import com.kiphra.kpdf.data.PipelineRepository
import com.kiphra.kpdf.domain.operations.*
import com.kiphra.kpdf.ui.components.SaveLocationSelector
import com.kiphra.kpdf.ui.components.ToolTopBar
import com.kiphra.kpdf.ui.theme.JutEmeraldOnline
import com.kiphra.kpdf.util.FileOpener
import com.kiphra.kpdf.util.safeLaunch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class PipelineUiState(
    val inputs: List<PipelineInputFile> = emptyList(),
    val multiInputMode: MultiInputMode = MultiInputMode.BATCH_EACH_FILE,
    val steps: List<PipelineStep> = emptyList(),
    val builtInPresets: List<PipelinePreset> = emptyList(),
    val savedPresets: List<PipelinePreset> = emptyList(),
    val outputSuffix: String = "_pipelined",
    val useCustomLocation: Boolean = false,
    val isRunning: Boolean = false,
    val progress: PipelineProgress? = null,
    val runResult: PipelineRunResult? = null,
    val error: String? = null
)

class PipelineViewModel : ViewModel() {
    private val engine = PdfPipelineEngine()
    private val _state = MutableStateFlow(
        PipelineUiState(builtInPresets = PipelineRepository.getBuiltInPresets())
    )
    val state: StateFlow<PipelineUiState> = _state.asStateFlow()

    private var runJob: Job? = null

    fun loadSavedPresets(context: Context) {
        viewModelScope.launch {
            val saved = PipelineRepository.getSavedPipelines(context)
            _state.update { it.copy(savedPresets = saved) }
        }
    }

    fun addInputUris(context: Context, uris: List<Uri>, customNameOverride: String? = null) {
        if (uris.isEmpty()) return
        val existingUris = _state.value.inputs.map { it.uri }.toSet()
        val added = uris
            .filterNot { it in existingUris }
            .mapIndexed { idx, uri ->
                val info = FileManager.getFileInfo(context, uri)
                val overrideName = if (idx == 0 && !customNameOverride.isNullOrBlank()) customNameOverride else null
                PipelineInputFile(
                    uri = uri,
                    name = overrideName ?: info?.name ?: resolvePipelineDisplayName(context, uri),
                    sizeBytes = info?.size ?: 0L
                )
            }
        if (added.isNotEmpty()) {
            _state.update {
                it.copy(
                    inputs = it.inputs + added,
                    error = null,
                    runResult = null
                )
            }
        }
    }

    fun removeInputAt(index: Int) {
        _state.update { current ->
            val updated = current.inputs.toMutableList()
            if (index in updated.indices) updated.removeAt(index)
            current.copy(inputs = updated, error = null)
        }
    }

    fun clearInputs() {
        _state.update { it.copy(inputs = emptyList(), error = null) }
    }

    fun setMultiInputMode(mode: MultiInputMode) {
        _state.update { it.copy(multiInputMode = mode) }
    }

    fun addStep(type: PipelineStepType) {
        val step = PipelineStep(type = type, config = PipelineStepConfig.defaultFor(type))
        _state.update {
            it.copy(steps = it.steps + step, error = null, runResult = null)
        }
    }

    fun removeStep(id: String) {
        _state.update { current ->
            current.copy(steps = current.steps.filterNot { it.id == id }, error = null)
        }
    }

    fun moveStepUp(index: Int) {
        if (index <= 0) return
        _state.update { current ->
            val list = current.steps.toMutableList()
            if (index in list.indices) {
                val item = list.removeAt(index)
                list.add(index - 1, item)
            }
            current.copy(steps = list)
        }
    }

    fun moveStepDown(index: Int) {
        _state.update { current ->
            val list = current.steps.toMutableList()
            if (index in 0 until list.lastIndex) {
                val item = list.removeAt(index)
                list.add(index + 1, item)
            }
            current.copy(steps = list)
        }
    }

    fun toggleStepEnabled(id: String) {
        _state.update { current ->
            current.copy(
                steps = current.steps.map { step ->
                    if (step.id == id) step.copy(enabled = !step.enabled) else step
                }
            )
        }
    }

    fun updateStepConfig(id: String, newConfig: PipelineStepConfig) {
        _state.update { current ->
            current.copy(
                steps = current.steps.map { step ->
                    if (step.id == id) step.copy(config = newConfig) else step
                },
                error = null
            )
        }
    }

    fun applyPreset(preset: PipelinePreset) {
        val cloned = preset.steps.map { it.copy(id = UUID.randomUUID().toString()) }
        _state.update { it.copy(steps = cloned, error = null, runResult = null) }
    }

    fun saveCurrentPreset(context: Context, name: String) {
        val steps = _state.value.steps
        if (steps.isEmpty()) return
        viewModelScope.launch {
            PipelineRepository.saveCustomPipeline(context, name, steps)
            val refreshed = PipelineRepository.getSavedPipelines(context)
            _state.update { it.copy(savedPresets = refreshed) }
        }
    }

    fun deleteSavedPreset(context: Context, id: String) {
        viewModelScope.launch {
            PipelineRepository.deleteCustomPipeline(context, id)
            val refreshed = PipelineRepository.getSavedPipelines(context)
            _state.update { it.copy(savedPresets = refreshed) }
        }
    }

    fun setOutputSuffix(suffix: String) {
        _state.update { it.copy(outputSuffix = suffix) }
    }

    fun setUseCustomLocation(custom: Boolean) {
        _state.update { it.copy(useCustomLocation = custom) }
    }

    fun runPipeline(context: Context, customSingleOutputUri: Uri? = null) {
        val snapshot = _state.value
        val validationError = engine.validate(snapshot.inputs, snapshot.steps)
        if (validationError != null) {
            _state.update { it.copy(error = validationError) }
            return
        }

        runJob?.cancel()
        runJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    isRunning = true,
                    progress = null,
                    runResult = null,
                    error = null
                )
            }

            try {
                val result = engine.executePipeline(
                    context = context,
                    inputs = snapshot.inputs,
                    steps = snapshot.steps,
                    multiInputMode = snapshot.multiInputMode,
                    outputSuffix = snapshot.outputSuffix,
                    customSingleOutputUri = customSingleOutputUri,
                    onProgress = { progress ->
                        _state.update { it.copy(progress = progress) }
                    }
                )

                val outputUris = result.outcomes.mapNotNull { it.outputUri }
                val primaryName = result.outcomes.firstOrNull { it.outputFileName != null }?.outputFileName
                val stepSummary = snapshot.steps.filter { it.enabled }.joinToString(" → ") { it.type.code }

                if (result.success && outputUris.isNotEmpty()) {
                    HistoryManager.recordSuccess(
                        context = context,
                        operationType = OperationType.PIPELINE,
                        inputFileName = snapshot.inputs.firstOrNull()?.name,
                        outputFileUri = outputUris.first(),
                        outputFileUris = outputUris,
                        outputFileName = primaryName,
                        details = "${snapshot.inputs.size} file(s) • $stepSummary"
                    )
                } else {
                    HistoryManager.recordFailure(
                        context = context,
                        operationType = OperationType.PIPELINE,
                        inputFileName = snapshot.inputs.firstOrNull()?.name,
                        errorMessage = result.errorMessage
                    )
                }

                _state.update {
                    it.copy(
                        isRunning = false,
                        runResult = result,
                        error = if (!result.success) result.errorMessage else null
                    )
                }
            } catch (_: CancellationException) {
                _state.update {
                    it.copy(
                        isRunning = false,
                        progress = null,
                        error = "Pipeline cancelled"
                    )
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isRunning = false,
                        error = e.message ?: "Pipeline failed"
                    )
                }
            }
        }
    }

    fun cancelPipeline() {
        runJob?.cancel()
    }

    fun resetResult() {
        _state.update { it.copy(runResult = null, progress = null, error = null) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PipelineScreen(
    onNavigateBack: () -> Unit,
    initialUri: Uri? = null,
    initialName: String? = null,
    viewModel: PipelineViewModel = viewModel()
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsState()
    val scope = rememberCoroutineScope()

    var showAddStepDialog by remember { mutableStateOf(false) }
    var editingStep by remember { mutableStateOf<PipelineStep?>(null) }
    var showSavePresetDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.loadSavedPresets(context)
    }

    LaunchedEffect(initialUri) {
        if (initialUri != null && state.inputs.isEmpty()) {
            viewModel.addInputUris(context, listOf(initialUri), initialName)
        }
    }

    val pickPdfsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.addInputUris(context, uris)
        }
    }

    val saveSingleDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        uri?.let { viewModel.runPipeline(context, it) }
    }

    val producesSingleOutput = state.inputs.size == 1 ||
        (state.inputs.size > 1 && state.multiInputMode == MultiInputMode.MERGE_FIRST)

    Scaffold(
        topBar = {
            ToolTopBar(
                title = stringResource(R.string.tool_pipeline),
                onNavigateBack = onNavigateBack,
                actions = {
                    if (state.steps.isNotEmpty() && !state.isRunning) {
                        IconButton(onClick = { showSavePresetDialog = true }) {
                            Icon(Icons.Default.BookmarkAdd, contentDescription = "Save Pipeline")
                        }
                    }
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 01 // INPUT DOCUMENTS
            PipelineCard(
                kicker = "01 // INPUT QUEUE",
                title = if (state.inputs.isEmpty()) "Select PDF Documents" else "Input PDFs (${state.inputs.size})",
                trailing = {
                    if (state.inputs.isNotEmpty() && !state.isRunning) {
                        TextButton(onClick = { viewModel.clearInputs() }) {
                            Text("Clear")
                        }
                    }
                }
            ) {
                if (state.inputs.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.inputs.forEachIndexed { idx, file ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.PictureAsPdf,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = file.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (file.sizeBytes > 0) {
                                        Text(
                                            text = FileManager.formatFileSize(file.sizeBytes),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { viewModel.removeInputAt(idx) },
                                    enabled = !state.isRunning,
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(Icons.Default.Close, contentDescription = "Remove", modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }

                    AnimatedVisibility(visible = state.inputs.size > 1) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "Multi-File Handling",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FilterChip(
                                    selected = state.multiInputMode == MultiInputMode.BATCH_EACH_FILE,
                                    onClick = { viewModel.setMultiInputMode(MultiInputMode.BATCH_EACH_FILE) },
                                    label = { Text("Batch Each PDF") },
                                    modifier = Modifier.weight(1f)
                                )
                                FilterChip(
                                    selected = state.multiInputMode == MultiInputMode.MERGE_FIRST,
                                    onClick = { viewModel.setMultiInputMode(MultiInputMode.MERGE_FIRST) },
                                    label = { Text("Merge First") },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }

                OutlinedButton(
                    onClick = { pickPdfsLauncher.safeLaunch(arrayOf("application/pdf"), context) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.isRunning
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (state.inputs.isEmpty()) "Choose PDF File(s)" else "Add More PDFs")
                }
            }

            // 02 // PRESETS & SAVED TEMPLATES
            PipelineCard(
                kicker = "02 // TEMPLATES",
                title = "Presets & Saved Workflows"
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    state.builtInPresets.forEach { preset ->
                        AssistChip(
                            onClick = { if (!state.isRunning) viewModel.applyPreset(preset) },
                            label = { Text(preset.name) },
                            leadingIcon = {
                                Icon(Icons.Default.AutoAwesome, null, modifier = Modifier.size(16.dp))
                            }
                        )
                    }
                }

                if (state.savedPresets.isNotEmpty()) {
                    Text(
                        text = "Saved Custom Pipelines",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.savedPresets.forEach { preset ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable(enabled = !state.isRunning) { viewModel.applyPreset(preset) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.Bookmark,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = preset.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = preset.description,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(
                                    onClick = { viewModel.deleteSavedPreset(context, preset.id) },
                                    enabled = !state.isRunning,
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(Icons.Default.DeleteOutline, contentDescription = "Delete", modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }

            // 03 // EXECUTION PIPELINE STEPS
            PipelineCard(
                kicker = "03 // EXECUTION GRAPH",
                title = "Pipeline Steps (${state.steps.count { it.enabled }} active)",
                trailing = {
                    FilledTonalButton(
                        onClick = { showAddStepDialog = true },
                        enabled = !state.isRunning,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Default.Add, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Add Step", fontSize = 12.sp)
                    }
                }
            ) {
                if (state.steps.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            Icons.Default.AccountTree,
                            contentDescription = null,
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                        )
                        Text(
                            text = stringResource(R.string.pipeline_empty_steps),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Tap 'Add Step' or pick a preset above to chain PDF operations",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.steps.forEachIndexed { index, step ->
                            PipelineStepCard(
                                index = index,
                                total = state.steps.size,
                                step = step,
                                enabled = !state.isRunning,
                                onToggleEnabled = { viewModel.toggleStepEnabled(step.id) },
                                onMoveUp = { viewModel.moveStepUp(index) },
                                onMoveDown = { viewModel.moveStepDown(index) },
                                onEdit = { editingStep = step },
                                onDelete = { viewModel.removeStep(step.id) }
                            )
                            if (index < state.steps.lastIndex) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    Icon(
                                        Icons.Default.ArrowDownward,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 04 // OUTPUT SETTINGS
            PipelineCard(kicker = "04 // OUTPUT", title = "Destination & Naming") {
                OutlinedTextField(
                    value = state.outputSuffix,
                    onValueChange = { viewModel.setOutputSuffix(it) },
                    label = { Text("Output Filename Suffix") },
                    placeholder = { Text("_pipelined") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !state.isRunning
                )
                if (producesSingleOutput) {
                    SaveLocationSelector(
                        useCustomLocation = state.useCustomLocation,
                        onUseCustomLocationChange = { viewModel.setUseCustomLocation(it) }
                    )
                } else {
                    Text(
                        text = "Batch outputs are saved directly to your K-PDF folder",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Running Progress
            AnimatedVisibility(visible = state.isRunning) {
                val prog = state.progress
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (prog != null) {
                                        "File ${prog.fileIndex + 1}/${prog.totalFiles}: ${prog.fileName}"
                                    } else {
                                        "Preparing pipeline..."
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = if (prog != null) {
                                        "Step ${prog.stepIndex + 1}/${prog.totalSteps}: ${prog.stepTitle}"
                                    } else {
                                        "Initializing workspace..."
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            TextButton(onClick = { viewModel.cancelPipeline() }) {
                                Text("Cancel")
                            }
                        }
                        LinearProgressIndicator(
                            progress = prog?.overallFraction ?: 0f,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (prog != null) {
                            Text(
                                text = "Overall ${(prog.overallFraction * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }

            // Error banner
            state.error?.let { err ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Default.Error, null, tint = MaterialTheme.colorScheme.error)
                        Text(err, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }

            // Completion summary
            state.runResult?.let { result ->
                if (!state.isRunning && result.outcomes.isNotEmpty()) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(
                            1.dp,
                            if (result.success) JutEmeraldOnline.copy(alpha = 0.6f)
                            else MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    if (result.success) Icons.Default.CheckCircle else Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = if (result.success) JutEmeraldOnline else MaterialTheme.colorScheme.error
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (result.success) "Pipeline Complete" else "Pipeline Finished with Errors",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = "${result.outcomes.count { it.errorMessage == null }}/${result.outcomes.size} file(s) • " +
                                            "${String.format("%.1f", result.totalDurationMs / 1000f)}s",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            result.outcomes.forEach { item ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = item.outputFileName ?: item.inputName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (item.errorMessage == null) {
                                        Text(
                                            text = "${FileManager.formatFileSize(item.originalSizeBytes)} → ${FileManager.formatFileSize(item.finalSizeBytes)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        item.stepLogs.forEach { log ->
                                            Text(
                                                text = "• ${log.stepType.title}: ${log.details} (${log.durationMs}ms)",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        item.savedLocation?.let { loc ->
                                            Text(
                                                text = "Saved to: $loc",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        item.outputUri?.let { outUri ->
                                            FilledTonalButton(
                                                onClick = { scope.launch(Dispatchers.IO) { FileOpener.openPdf(context, outUri) } },
                                                modifier = Modifier.padding(top = 4.dp)
                                            ) {
                                                Icon(Icons.Default.OpenInNew, null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text(stringResource(R.string.action_open))
                                            }
                                        }
                                    } else {
                                        Text(
                                            text = item.errorMessage,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Run Pipeline Button
            Button(
                onClick = {
                    if (producesSingleOutput && state.useCustomLocation) {
                        val base = state.inputs.first().name.substringBeforeLast('.', "document")
                        val suffix = state.outputSuffix.trim().ifEmpty { "_pipelined" }
                        saveSingleDocumentLauncher.safeLaunch("${base}${suffix}.pdf", context)
                    } else {
                        viewModel.runPipeline(context)
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                shape = RoundedCornerShape(12.dp),
                enabled = state.inputs.isNotEmpty() &&
                    state.steps.any { it.enabled } &&
                    !state.isRunning
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.pipeline_run_button),
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }

    if (showAddStepDialog) {
        AddStepPickerDialog(
            onSelect = { type ->
                viewModel.addStep(type)
                showAddStepDialog = false
            },
            onDismiss = { showAddStepDialog = false }
        )
    }

    editingStep?.let { step ->
        StepConfigEditorDialog(
            step = step,
            onSave = { updatedConfig ->
                viewModel.updateStepConfig(step.id, updatedConfig)
                editingStep = null
            },
            onDismiss = { editingStep = null }
        )
    }

    if (showSavePresetDialog) {
        SavePresetDialog(
            onSave = { name ->
                viewModel.saveCurrentPreset(context, name)
                showSavePresetDialog = false
            },
            onDismiss = { showSavePresetDialog = false }
        )
    }
}

@Composable
private fun PipelineCard(
    kicker: String,
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = kicker,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp,
                            letterSpacing = 1.1.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    )
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                trailing?.invoke()
            }
            content()
        }
    }
}

@Composable
private fun PipelineStepCard(
    index: Int,
    total: Int,
    step: PipelineStep,
    enabled: Boolean,
    onToggleEnabled: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (step.enabled) MaterialTheme.colorScheme.surfaceVariant
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        border = BorderStroke(
            0.75.dp,
            if (step.enabled) MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)
            else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled) { onEdit() }
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .background(
                        color = MaterialTheme.colorScheme.primary.copy(alpha = if (step.enabled) 0.12f else 0.05f),
                        shape = RoundedCornerShape(6.dp)
                    )
                    .border(
                        width = 0.75.dp,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.25f),
                        shape = RoundedCornerShape(6.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = String.format("%02d", index + 1),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(
                        stepIconFor(step.type),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = step.type.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = step.summary(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onMoveUp, enabled = enabled && index > 0, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Move up", modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onMoveDown, enabled = enabled && index < total - 1, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Move down", modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onEdit, enabled = enabled, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Default.Tune, contentDescription = "Configure", modifier = Modifier.size(16.dp))
            }
            Switch(
                checked = step.enabled,
                onCheckedChange = { if (enabled) onToggleEnabled() },
                modifier = Modifier.padding(horizontal = 2.dp)
            )
            IconButton(onClick = onDelete, enabled = enabled, modifier = Modifier.size(28.dp)) {
                Icon(
                    Icons.Default.DeleteOutline,
                    contentDescription = "Remove step",
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}

@Composable
private fun AddStepPickerDialog(
    onSelect: (PipelineStepType) -> Unit,
    onDismiss: () -> Unit
) {
    val availableTypes = remember {
        PipelineStepType.entries.filter {
            it != PipelineStepType.OCR_SEARCHABLE || BuildConfig.HAS_OCR
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add Pipeline Step", fontWeight = FontWeight.Bold) },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(availableTypes, key = { it.name }) { type ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { onSelect(type) }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            stepIconFor(type),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = type.title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = type.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = type.code,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary
                            )
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_close))
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StepConfigEditorDialog(
    step: PipelineStep,
    onSave: (PipelineStepConfig) -> Unit,
    onDismiss: () -> Unit
) {
    var draftConfig by remember(step) { mutableStateOf(step.config) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Configure ${step.type.title}", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (val cfg = draftConfig) {
                    is PipelineStepConfig.Unlock -> {
                        OutlinedTextField(
                            value = cfg.password,
                            onValueChange = { draftConfig = cfg.copy(password = it) },
                            label = { Text("PDF Password") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    is PipelineStepConfig.Repair -> {
                        Text("Automatically rebuilds broken PDF cross-reference tables and validates pages.")
                    }

                    is PipelineStepConfig.RemoveWatermark -> {
                        OutlinedTextField(
                            value = cfg.targetTexts,
                            onValueChange = { draftConfig = cfg.copy(targetTexts = it) },
                            label = { Text("Target Watermark Text(s)") },
                            placeholder = { Text("CONFIDENTIAL, DRAFT") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        DialogSwitchRow("Match exact text only", cfg.matchExactText) {
                            draftConfig = cfg.copy(matchExactText = it)
                        }
                        DialogSwitchRow("Remove Watermark Annotations", cfg.removeWatermarkAnnotations) {
                            draftConfig = cfg.copy(removeWatermarkAnnotations = it)
                        }
                        DialogSwitchRow("Remove Stamp Annotations", cfg.removeStampAnnotations) {
                            draftConfig = cfg.copy(removeStampAnnotations = it)
                        }
                        DialogSwitchRow("Remove Watermark Layers & Artifacts", cfg.removeWatermarkLayers) {
                            draftConfig = cfg.copy(removeWatermarkLayers = it)
                        }
                        DialogSwitchRow("Remove Transparent Overlays", cfg.removeTransparentOverlays) {
                            draftConfig = cfg.copy(removeTransparentOverlays = it)
                        }
                        if (cfg.removeTransparentOverlays) {
                            Text("Opacity Threshold: ≤ ${(cfg.opacityThreshold * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                            Slider(
                                value = cfg.opacityThreshold,
                                onValueChange = { draftConfig = cfg.copy(opacityThreshold = it) },
                                valueRange = 0.1f..0.95f
                            )
                        }
                        DialogSwitchRow("Remove Repeated Multi-Page Images", cfg.removeRepeatedImages) {
                            draftConfig = cfg.copy(removeRepeatedImages = it)
                        }
                    }

                    is PipelineStepConfig.Rotate -> {
                        Text("Rotation Angle", style = MaterialTheme.typography.labelMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            RotationAngle.entries.forEach { angle ->
                                FilterChip(
                                    selected = cfg.angle == angle,
                                    onClick = { draftConfig = cfg.copy(angle = angle) },
                                    label = { Text("${angle.degrees}°") },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }

                    is PipelineStepConfig.Flatten -> {
                        DialogSwitchRow("Flatten Form Fields", cfg.flattenForms) {
                            draftConfig = cfg.copy(flattenForms = it)
                        }
                        DialogSwitchRow("Flatten Annotations", cfg.flattenAnnotations) {
                            draftConfig = cfg.copy(flattenAnnotations = it)
                        }
                        DialogSwitchRow("Remove JavaScript", cfg.removeJavaScript) {
                            draftConfig = cfg.copy(removeJavaScript = it)
                        }
                        DialogSwitchRow("Remove Embedded Files", cfg.removeEmbeddedFiles) {
                            draftConfig = cfg.copy(removeEmbeddedFiles = it)
                        }
                        DialogSwitchRow("Rasterize Content", cfg.rasterizeContent) {
                            draftConfig = cfg.copy(rasterizeContent = it)
                        }
                    }

                    is PipelineStepConfig.AddWatermark -> {
                        OutlinedTextField(
                            value = cfg.text,
                            onValueChange = { draftConfig = cfg.copy(text = it) },
                            label = { Text("Watermark Text") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text("Position", style = MaterialTheme.typography.labelMedium)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            WatermarkPosition.entries.forEach { pos ->
                                FilterChip(
                                    selected = cfg.position == pos,
                                    onClick = { draftConfig = cfg.copy(position = pos) },
                                    label = { Text(pos.name.replace('_', ' ')) }
                                )
                            }
                        }
                        Text("Opacity: ${(cfg.opacity * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = cfg.opacity,
                            onValueChange = { draftConfig = cfg.copy(opacity = it) },
                            valueRange = 0.1f..1.0f
                        )
                        Text("Font Size: ${cfg.fontSize.toInt()}", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = cfg.fontSize,
                            onValueChange = { draftConfig = cfg.copy(fontSize = it) },
                            valueRange = 14f..100f
                        )
                    }

                    is PipelineStepConfig.PageNumbers -> {
                        Text("Position", style = MaterialTheme.typography.labelMedium)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            PageNumberPosition.entries.forEach { pos ->
                                FilterChip(
                                    selected = cfg.position == pos,
                                    onClick = { draftConfig = cfg.copy(position = pos) },
                                    label = { Text(pos.name.replace('_', ' ')) }
                                )
                            }
                        }
                        Text("Format", style = MaterialTheme.typography.labelMedium)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            PageNumberFormat.entries.forEach { fmt ->
                                FilterChip(
                                    selected = cfg.format == fmt,
                                    onClick = { draftConfig = cfg.copy(format = fmt) },
                                    label = { Text(fmt.name.replace('_', ' ')) }
                                )
                            }
                        }
                        Text("Font Size: ${cfg.fontSize.toInt()}", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = cfg.fontSize,
                            onValueChange = { draftConfig = cfg.copy(fontSize = it) },
                            valueRange = 8f..24f
                        )
                    }

                    is PipelineStepConfig.OcrSearchable -> {
                        Text("Embeds an invisible searchable text layer using on-device ML Kit OCR.")
                    }

                    is PipelineStepConfig.StripMetadata -> {
                        Text("Removes Title, Author, Subject, Keywords, Creator, and Producer metadata.")
                    }

                    is PipelineStepConfig.SetMetadata -> {
                        OutlinedTextField(
                            value = cfg.title,
                            onValueChange = { draftConfig = cfg.copy(title = it) },
                            label = { Text("Title") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = cfg.author,
                            onValueChange = { draftConfig = cfg.copy(author = it) },
                            label = { Text("Author") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = cfg.subject,
                            onValueChange = { draftConfig = cfg.copy(subject = it) },
                            label = { Text("Subject") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = cfg.keywords,
                            onValueChange = { draftConfig = cfg.copy(keywords = it) },
                            label = { Text("Keywords") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    is PipelineStepConfig.Compress -> {
                        Text("Compression Level", style = MaterialTheme.typography.labelMedium)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            CompressionLevel.entries.forEach { lvl ->
                                FilterChip(
                                    selected = cfg.level == lvl,
                                    onClick = { draftConfig = cfg.copy(level = lvl) },
                                    label = { Text(lvl.description) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }

                    is PipelineStepConfig.Lock -> {
                        OutlinedTextField(
                            value = cfg.password,
                            onValueChange = { draftConfig = cfg.copy(password = it) },
                            label = { Text("Encryption Password") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        DialogSwitchRow("Allow Printing", cfg.allowPrinting) {
                            draftConfig = cfg.copy(allowPrinting = it)
                        }
                        DialogSwitchRow("Allow Copying", cfg.allowCopying) {
                            draftConfig = cfg.copy(allowCopying = it)
                        }
                        DialogSwitchRow("Allow Modifying", cfg.allowModifying) {
                            draftConfig = cfg.copy(allowModifying = it)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(128, 256).forEach { bits ->
                                FilterChip(
                                    selected = cfg.keyLength == bits,
                                    onClick = { draftConfig = cfg.copy(keyLength = bits) },
                                    label = { Text("$bits-bit AES") },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(draftConfig) }) {
                Text("Save Step")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
private fun DialogSwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun SavePresetDialog(
    onSave: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save Pipeline Preset", fontWeight = FontWeight.Bold) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Preset Name") },
                placeholder = { Text("e.g., Invoice Cleanup") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(onClick = { onSave(name) }, enabled = name.isNotBlank()) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

private fun stepIconFor(type: PipelineStepType): ImageVector {
    return when (type) {
        PipelineStepType.UNLOCK -> Icons.Default.LockOpen
        PipelineStepType.REPAIR -> Icons.Default.Build
        PipelineStepType.REMOVE_WATERMARK -> Icons.Default.LayersClear
        PipelineStepType.ROTATE -> Icons.Default.RotateRight
        PipelineStepType.FLATTEN -> Icons.Default.Layers
        PipelineStepType.ADD_WATERMARK -> Icons.Default.WaterDrop
        PipelineStepType.PAGE_NUMBERS -> Icons.Default.FormatListNumbered
        PipelineStepType.OCR_SEARCHABLE -> Icons.Default.DocumentScanner
        PipelineStepType.STRIP_METADATA -> Icons.Default.DeleteSweep
        PipelineStepType.SET_METADATA -> Icons.Default.Info
        PipelineStepType.COMPRESS -> Icons.Default.Compress
        PipelineStepType.LOCK -> Icons.Default.Lock
    }
}

private fun resolvePipelineDisplayName(context: Context, uri: Uri): String {
    return try {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx) else null
            } else null
        } ?: uri.lastPathSegment ?: "document.pdf"
    } catch (_: Exception) {
        uri.lastPathSegment ?: "document.pdf"
    }
}
