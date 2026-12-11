package com.kiphra.kpdf.ui.screens

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kiphra.kpdf.R
import com.kiphra.kpdf.data.FileManager
import com.kiphra.kpdf.data.HistoryManager
import com.kiphra.kpdf.data.OperationType
import com.kiphra.kpdf.domain.operations.PdfWatermarkRemover
import com.kiphra.kpdf.domain.operations.WatermarkInspectionResult
import com.kiphra.kpdf.domain.operations.WatermarkRemovalConfig
import com.kiphra.kpdf.domain.operations.WatermarkRemovalResult
import com.kiphra.kpdf.ui.components.SaveLocationSelector
import com.kiphra.kpdf.ui.components.ToolTopBar
import com.kiphra.kpdf.ui.theme.JutEmeraldOnline
import com.kiphra.kpdf.util.FileOpener
import com.kiphra.kpdf.util.OutputFolderManager
import com.kiphra.kpdf.util.safeLaunch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class RemoveWatermarkUiState(
    val sourceUri: Uri? = null,
    val sourceName: String = "",
    val sourceFormattedSize: String = "",
    val isInspecting: Boolean = false,
    val inspection: WatermarkInspectionResult? = null,
    val inspectionError: String? = null,
    val customTargetText: String = "",
    val selectedDetectedTexts: Set<String> = emptySet(),
    val selectedXObjectKeys: Set<String> = emptySet(),
    val matchExactText: Boolean = false,
    val removeWatermarkAnnotations: Boolean = true,
    val removeStampAnnotations: Boolean = false,
    val removeWatermarkLayers: Boolean = true,
    val removeTransparentOverlays: Boolean = false,
    val opacityThreshold: Float = 0.90f,
    val removeRepeatedImages: Boolean = false,
    val applyToAllPages: Boolean = true,
    val pageRangeInput: String = "",
    val useCustomLocation: Boolean = false,
    val isProcessing: Boolean = false,
    val progress: Int = 0,
    val result: WatermarkRemovalResult? = null,
    val resultUri: Uri? = null,
    val savedLocationText: String? = null,
    val error: String? = null
)

class RemoveWatermarkViewModel : ViewModel() {
    private val remover = PdfWatermarkRemover()
    private val _state = MutableStateFlow(RemoveWatermarkUiState())
    val state: StateFlow<RemoveWatermarkUiState> = _state.asStateFlow()

    private var inspectionJob: Job? = null

    fun setSourcePdf(context: Context, uri: Uri, displayName: String) {
        val fileInfo = FileManager.getFileInfo(context, uri)
        _state.value = RemoveWatermarkUiState(
            sourceUri = uri,
            sourceName = fileInfo?.name ?: displayName,
            sourceFormattedSize = fileInfo?.formattedSize.orEmpty(),
            isInspecting = true
        )
        inspectSource(context, uri)
    }

    fun reinspect(context: Context) {
        val uri = _state.value.sourceUri ?: return
        _state.update { it.copy(isInspecting = true, inspectionError = null) }
        inspectSource(context, uri)
    }

    private fun inspectSource(context: Context, uri: Uri) {
        inspectionJob?.cancel()
        inspectionJob = viewModelScope.launch {
            val outcome = remover.inspectWatermarks(context, uri)
            outcome.fold(
                onSuccess = { inspection ->
                    // Pre-select obvious transparent text candidates for one-tap removal
                    val autoSelectedTexts = inspection.textCandidates
                        .filter { it.isTransparent }
                        .map { it.text }
                        .toSet()
                    val autoSelectedImages = inspection.imageCandidates
                        .filter { it.isTransparent }
                        .map { it.key }
                        .toSet()

                    _state.update { current ->
                        current.copy(
                            isInspecting = false,
                            inspection = inspection,
                            inspectionError = null,
                            selectedDetectedTexts = autoSelectedTexts,
                            selectedXObjectKeys = autoSelectedImages,
                            removeTransparentOverlays = current.removeTransparentOverlays || inspection.hasTransparentOverlays
                        )
                    }
                },
                onFailure = { err ->
                    _state.update {
                        it.copy(
                            isInspecting = false,
                            inspection = null,
                            inspectionError = err.message ?: "Inspection failed"
                        )
                    }
                }
            )
        }
    }

    fun updateCustomTargetText(text: String) {
        _state.update { it.copy(customTargetText = text, error = null) }
    }

    fun toggleDetectedText(text: String) {
        _state.update { current ->
            val updated = if (text in current.selectedDetectedTexts) {
                current.selectedDetectedTexts - text
            } else {
                current.selectedDetectedTexts + text
            }
            current.copy(selectedDetectedTexts = updated, error = null)
        }
    }

    fun toggleXObjectKey(key: String) {
        _state.update { current ->
            val updated = if (key in current.selectedXObjectKeys) {
                current.selectedXObjectKeys - key
            } else {
                current.selectedXObjectKeys + key
            }
            current.copy(selectedXObjectKeys = updated, error = null)
        }
    }

    fun setMatchExactText(enabled: Boolean) {
        _state.update { it.copy(matchExactText = enabled) }
    }

    fun setRemoveWatermarkAnnotations(enabled: Boolean) {
        _state.update { it.copy(removeWatermarkAnnotations = enabled) }
    }

    fun setRemoveStampAnnotations(enabled: Boolean) {
        _state.update { it.copy(removeStampAnnotations = enabled) }
    }

    fun setRemoveWatermarkLayers(enabled: Boolean) {
        _state.update { it.copy(removeWatermarkLayers = enabled) }
    }

    fun setRemoveTransparentOverlays(enabled: Boolean) {
        _state.update { it.copy(removeTransparentOverlays = enabled) }
    }

    fun setOpacityThreshold(threshold: Float) {
        _state.update { it.copy(opacityThreshold = threshold) }
    }

    fun setRemoveRepeatedImages(enabled: Boolean) {
        _state.update { it.copy(removeRepeatedImages = enabled) }
    }

    fun setApplyToAllPages(allPages: Boolean) {
        _state.update { it.copy(applyToAllPages = allPages) }
    }

    fun setPageRangeInput(input: String) {
        _state.update { it.copy(pageRangeInput = input) }
    }

    fun setUseCustomLocation(custom: Boolean) {
        _state.update { it.copy(useCustomLocation = custom) }
    }

    fun executeRemoval(context: Context, customOutputUri: Uri? = null) {
        val snapshot = _state.value
        val sourceUri = snapshot.sourceUri ?: return

        val parsedManualTexts = snapshot.customTargetText
            .split(',', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val allTargets = (snapshot.selectedDetectedTexts + parsedManualTexts).distinct()

        val maxPages = snapshot.inspection?.pageCount ?: Int.MAX_VALUE
        val specificPages = if (snapshot.applyToAllPages) {
            emptyList()
        } else {
            parseRemovalPageNumbers(snapshot.pageRangeInput, maxPages)
        }

        if (!snapshot.applyToAllPages && specificPages.isEmpty()) {
            _state.update { it.copy(error = "Enter valid page numbers (e.g. 1, 3-5)") }
            return
        }

        val config = WatermarkRemovalConfig(
            targetTexts = allTargets,
            matchExactText = snapshot.matchExactText,
            removeWatermarkAnnotations = snapshot.removeWatermarkAnnotations,
            removeStampAnnotations = snapshot.removeStampAnnotations,
            removeWatermarkLayers = snapshot.removeWatermarkLayers,
            removeTransparentOverlays = snapshot.removeTransparentOverlays,
            opacityThreshold = snapshot.opacityThreshold,
            removeRepeatedImages = snapshot.removeRepeatedImages,
            targetXObjectKeys = snapshot.selectedXObjectKeys,
            applyToAllPages = snapshot.applyToAllPages,
            specificPages = specificPages
        )

        viewModelScope.launch {
            _state.update {
                it.copy(
                    isProcessing = true,
                    progress = 0,
                    result = null,
                    resultUri = null,
                    savedLocationText = null,
                    error = null
                )
            }

            val baseName = snapshot.sourceName.substringBeforeLast('.', snapshot.sourceName.ifBlank { "document" })
            val outputName = "${baseName}_unwatermarked.pdf"
            val tempFile = File(context.cacheDir, "unwatermarked_${System.currentTimeMillis()}.pdf")

            try {
                val removalOutcome = withContext(Dispatchers.IO) {
                    tempFile.outputStream().use { fos ->
                        remover.removeWatermark(
                            context = context,
                            inputUri = sourceUri,
                            outputStream = fos,
                            config = config,
                            onProgress = { fraction ->
                                val pct = (fraction * 100).toInt().coerceIn(0, 100)
                                _state.update { it.copy(progress = pct) }
                            }
                        )
                    }
                }

                val removalResult = removalOutcome.getOrElse { err ->
                    throw err
                }

                val (publishedUri, finalName, locationText) = withContext(Dispatchers.IO) {
                    publishOutputFile(context, tempFile, outputName, customOutputUri)
                }

                HistoryManager.recordSuccess(
                    context = context,
                    operationType = OperationType.REMOVE_WATERMARK,
                    inputFileName = snapshot.sourceName,
                    outputFileUri = publishedUri,
                    outputFileName = finalName,
                    details = "Removed ${removalResult.totalElementsRemoved} elements across ${removalResult.pagesModified} page(s)"
                )

                _state.update {
                    it.copy(
                        isProcessing = false,
                        progress = 100,
                        result = removalResult,
                        resultUri = publishedUri,
                        savedLocationText = locationText
                    )
                }
            } catch (e: Exception) {
                HistoryManager.recordFailure(
                    context = context,
                    operationType = OperationType.REMOVE_WATERMARK,
                    inputFileName = snapshot.sourceName,
                    errorMessage = e.message
                )
                _state.update {
                    it.copy(
                        isProcessing = false,
                        error = e.message ?: "Watermark removal failed"
                    )
                }
            } finally {
                tempFile.delete()
            }
        }
    }

    fun reset() {
        inspectionJob?.cancel()
        _state.value = RemoveWatermarkUiState()
    }

    private fun publishOutputFile(
        context: Context,
        tempFile: File,
        desiredName: String,
        customOutputUri: Uri?
    ): Triple<Uri, String, String> {
        if (customOutputUri != null) {
            context.contentResolver.openOutputStream(customOutputUri)?.use { os ->
                tempFile.inputStream().use { input -> input.copyTo(os) }
            } ?: throw IllegalStateException("Cannot open destination URI")
            val resolvedName = FileManager.getFileInfo(context, customOutputUri)?.name ?: desiredName
            return Triple(customOutputUri, resolvedName, "Selected custom location")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val published = OutputFolderManager.publishFileToPublicFolder(context, tempFile, desiredName)
            if (published != null) {
                return Triple(
                    published.first,
                    published.second,
                    "${OutputFolderManager.getOutputFolderPath(context)}/${published.second}"
                )
            }
        }

        val fallback = OutputFolderManager.createOutputFile(context, desiredName)
            ?: throw IllegalStateException("Cannot create output file in ${OutputFolderManager.getOutputFolderPath(context)}")
        tempFile.inputStream().use { input ->
            fallback.file.outputStream().use { out -> input.copyTo(out) }
        }
        return Triple(
            fallback.contentUri,
            fallback.fileName,
            "${OutputFolderManager.getOutputFolderPath(context)}/${fallback.fileName}"
        )
    }

    private fun parseRemovalPageNumbers(input: String, maxPages: Int): List<Int> {
        val result = sortedSetOf<Int>()
        for (part in input.split(',')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            if ('-' in trimmed) {
                val bounds = trimmed.split('-').mapNotNull { it.trim().toIntOrNull() }
                if (bounds.size == 2 && bounds[0] >= 1 && bounds[1] >= bounds[0]) {
                    val end = bounds[1].coerceAtMost(maxPages)
                    for (p in bounds[0]..end) {
                        result.add(p)
                    }
                }
            } else {
                trimmed.toIntOrNull()?.let { p ->
                    if (p in 1..maxPages) result.add(p)
                }
            }
        }
        return result.toList()
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RemoveWatermarkScreen(
    onNavigateBack: () -> Unit,
    initialUri: Uri? = null,
    initialName: String? = null,
    viewModel: RemoveWatermarkViewModel = viewModel()
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(initialUri) {
        if (initialUri != null && state.sourceUri == null) {
            val resolvedName = initialName ?: resolveDisplayName(context, initialUri)
            viewModel.setSourcePdf(context, initialUri, resolvedName)
        }
    }

    val pdfPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let {
            val name = resolveDisplayName(context, it)
            viewModel.setSourcePdf(context, it, name)
        }
    }

    val saveDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        uri?.let { viewModel.executeRemoval(context, it) }
    }

    val hasAnyRuleEnabled = state.customTargetText.isNotBlank() ||
        state.selectedDetectedTexts.isNotEmpty() ||
        state.selectedXObjectKeys.isNotEmpty() ||
        state.removeWatermarkAnnotations ||
        state.removeStampAnnotations ||
        state.removeWatermarkLayers ||
        state.removeTransparentOverlays ||
        state.removeRepeatedImages

    Scaffold(
        topBar = {
            ToolTopBar(
                title = stringResource(R.string.tool_remove_watermark),
                onNavigateBack = onNavigateBack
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
            // 01 // SOURCE PDF
            SectionCard(kicker = "01 // SOURCE DOCUMENT", title = "Select PDF") {
                if (state.sourceUri != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .background(
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f),
                                    shape = RoundedCornerShape(8.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.PictureAsPdf,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = state.sourceName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val meta = buildString {
                                if (state.sourceFormattedSize.isNotEmpty()) append(state.sourceFormattedSize)
                                state.inspection?.pageCount?.let { pages ->
                                    if (isNotEmpty()) append(" • ")
                                    append("$pages pages")
                                }
                            }
                            if (meta.isNotEmpty()) {
                                Text(
                                    text = meta,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        IconButton(
                            onClick = { pdfPickerLauncher.safeLaunch(arrayOf("application/pdf"), context) },
                            enabled = !state.isProcessing
                        ) {
                            Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.action_change))
                        }
                    }
                } else {
                    OutlinedButton(
                        onClick = { pdfPickerLauncher.safeLaunch(arrayOf("application/pdf"), context) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.FileOpen, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.action_select_pdf))
                    }
                }
            }

            // 02 // INSPECTOR RESULTS
            AnimatedVisibility(visible = state.sourceUri != null) {
                SectionCard(
                    kicker = "02 // AUTO-INSPECTOR",
                    title = "Detected Watermark Candidates",
                    trailingAction = {
                        IconButton(
                            onClick = { viewModel.reinspect(context) },
                            enabled = !state.isInspecting && !state.isProcessing
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Re-scan")
                        }
                    }
                ) {
                    when {
                        state.isInspecting -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                Text(
                                    text = stringResource(R.string.remove_watermark_scanning),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        state.inspectionError != null -> {
                            Text(
                                text = state.inspectionError ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        state.inspection != null -> {
                            val insp = state.inspection!!
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                InspectorStatPill("Annots", insp.watermarkAnnotationsCount.toString(), Modifier.weight(1f))
                                InspectorStatPill("Layers", (insp.watermarkLayerNames.size + insp.formWatermarksCount).toString(), Modifier.weight(1f))
                                InspectorStatPill("Texts", insp.textCandidates.size.toString(), Modifier.weight(1f))
                                InspectorStatPill("Images", insp.imageCandidates.size.toString(), Modifier.weight(1f))
                            }

                            if (insp.watermarkLayerNames.isNotEmpty()) {
                                Text(
                                    text = "Layers: ${insp.watermarkLayerNames.joinToString(", ")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            if (insp.textCandidates.isNotEmpty()) {
                                Text(
                                    text = "Tap detected text phrases to target:",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    insp.textCandidates.forEach { cand ->
                                        val selected = cand.text in state.selectedDetectedTexts
                                        val alphaLabel = if (cand.isTransparent) " • ${(cand.minAlpha * 100).toInt()}%α" else ""
                                        FilterChip(
                                            selected = selected,
                                            onClick = { viewModel.toggleDetectedText(cand.text) },
                                            label = {
                                                Text(
                                                    text = "\"${cand.text}\" (${cand.pageCount}p$alphaLabel)",
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            },
                                            leadingIcon = if (selected) {
                                                { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) }
                                            } else null
                                        )
                                    }
                                }
                            }

                            if (insp.imageCandidates.isNotEmpty()) {
                                Text(
                                    text = "Tap repeated/transparent images to strip:",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    insp.imageCandidates.forEach { img ->
                                        val selected = img.key in state.selectedXObjectKeys
                                        FilterChip(
                                            selected = selected,
                                            onClick = { viewModel.toggleXObjectKey(img.key) },
                                            label = {
                                                Text("${img.label} • ${img.pageCount}p${if (img.isTransparent) " • α" else ""}")
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    if (selected) Icons.Default.Check else Icons.Default.Image,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }
                                        )
                                    }
                                }
                            }

                            if (insp.totalSuspectedCount == 0 && !insp.hasTransparentOverlays) {
                                Text(
                                    text = stringResource(R.string.remove_watermark_none_detected),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // 03 // REMOVAL RULES
            SectionCard(kicker = "03 // REMOVAL ENGINE", title = "Target & Cleanup Rules") {
                OutlinedTextField(
                    value = state.customTargetText,
                    onValueChange = { viewModel.updateCustomTargetText(it) },
                    label = { Text(stringResource(R.string.remove_watermark_target_text_label)) },
                    placeholder = { Text("e.g., CONFIDENTIAL, DRAFT, CamScanner") },
                    supportingText = { Text("Separate multiple phrases with commas") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = false,
                    maxLines = 2,
                    enabled = !state.isProcessing
                )

                SwitchOptionRow(
                    title = "Match exact text only",
                    subtitle = "Avoid removing substrings inside regular sentences",
                    checked = state.matchExactText,
                    onCheckedChange = { viewModel.setMatchExactText(it) },
                    enabled = !state.isProcessing
                )

                Divider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                SwitchOptionRow(
                    title = "Watermark Annotations",
                    subtitle = "Strip PDF /Watermark annotations",
                    checked = state.removeWatermarkAnnotations,
                    onCheckedChange = { viewModel.setRemoveWatermarkAnnotations(it) },
                    enabled = !state.isProcessing
                )

                SwitchOptionRow(
                    title = "Stamp Annotations",
                    subtitle = "Also remove /Stamp overlays",
                    checked = state.removeStampAnnotations,
                    onCheckedChange = { viewModel.setRemoveStampAnnotations(it) },
                    enabled = !state.isProcessing
                )

                SwitchOptionRow(
                    title = "Watermark Layers & Artifacts",
                    subtitle = "Strip OCG watermark layers, /Artifact blocks, & Acrobat PieceInfo",
                    checked = state.removeWatermarkLayers,
                    onCheckedChange = { viewModel.setRemoveWatermarkLayers(it) },
                    enabled = !state.isProcessing
                )

                SwitchOptionRow(
                    title = "Transparent Overlays",
                    subtitle = "Strip semi-transparent text & image overlays (opacity ≤ ${(state.opacityThreshold * 100).toInt()}%)",
                    checked = state.removeTransparentOverlays,
                    onCheckedChange = { viewModel.setRemoveTransparentOverlays(it) },
                    enabled = !state.isProcessing
                )

                AnimatedVisibility(
                    visible = state.removeTransparentOverlays,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "Opacity Threshold: ≤ ${(state.opacityThreshold * 100).toInt()}%",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Slider(
                            value = state.opacityThreshold,
                            onValueChange = { viewModel.setOpacityThreshold(it) },
                            valueRange = 0.1f..0.95f,
                            enabled = !state.isProcessing
                        )
                    }
                }

                SwitchOptionRow(
                    title = "Repeated Multi-Page Images",
                    subtitle = "Strip small logos/images repeated across 2+ pages",
                    checked = state.removeRepeatedImages,
                    onCheckedChange = { viewModel.setRemoveRepeatedImages(it) },
                    enabled = !state.isProcessing
                )

                Divider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = state.applyToAllPages,
                        onClick = { viewModel.setApplyToAllPages(true) },
                        label = { Text("All Pages") },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = !state.applyToAllPages,
                        onClick = { viewModel.setApplyToAllPages(false) },
                        label = { Text("Specific Pages") },
                        modifier = Modifier.weight(1f)
                    )
                }

                AnimatedVisibility(visible = !state.applyToAllPages) {
                    OutlinedTextField(
                        value = state.pageRangeInput,
                        onValueChange = { viewModel.setPageRangeInput(it) },
                        label = { Text("Pages (1-based)") },
                        placeholder = { Text("e.g., 1, 3-5") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        enabled = !state.isProcessing
                    )
                }
            }

            // 04 // OUTPUT LOCATION
            SectionCard(kicker = "04 // OUTPUT", title = "Save Location") {
                SaveLocationSelector(
                    useCustomLocation = state.useCustomLocation,
                    onUseCustomLocationChange = { viewModel.setUseCustomLocation(it) }
                )
            }

            // Processing Progress
            AnimatedVisibility(visible = state.isProcessing) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = stringResource(R.string.remove_watermark_progress, state.progress),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        LinearProgressIndicator(
                            progress = state.progress / 100f,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            // Error Card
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

            // Result Card
            state.result?.let { res ->
                if (!state.isProcessing && res.success) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, JutEmeraldOnline.copy(alpha = 0.5f))
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(Icons.Default.CheckCircle, null, tint = JutEmeraldOnline)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (res.totalElementsRemoved > 0) "Watermark Cleanup Complete"
                                        else "No Matching Watermarks Found",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = "${res.pagesModified}/${res.totalPages} pages modified • " +
                                            "${res.textBlocksRemoved} texts • ${res.xObjectsRemoved} images • " +
                                            "${res.layersRemoved} layers • ${res.annotationsRemoved} annots",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            state.savedLocationText?.let { loc ->
                                Text(
                                    text = "Saved to: $loc",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            state.resultUri?.let { uri ->
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilledTonalButton(
                                        onClick = { scope.launch(Dispatchers.IO) { FileOpener.openPdf(context, uri) } },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.OpenInNew, null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.action_open))
                                    }
                                    OutlinedButton(
                                        onClick = { viewModel.reset() },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.Refresh, null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Another PDF")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Primary Action
            Button(
                onClick = {
                    if (state.useCustomLocation) {
                        val baseName = state.sourceName.substringBeforeLast('.', "document")
                        saveDocumentLauncher.safeLaunch("${baseName}_unwatermarked.pdf", context)
                    } else {
                        viewModel.executeRemoval(context)
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                shape = RoundedCornerShape(12.dp),
                enabled = state.sourceUri != null && hasAnyRuleEnabled && !state.isProcessing
            ) {
                Icon(Icons.Default.LayersClear, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.tool_remove_watermark),
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun SectionCard(
    kicker: String,
    title: String,
    trailingAction: (@Composable () -> Unit)? = null,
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
                trailingAction?.invoke()
            }
            content()
        }
    }
}

@Composable
private fun InspectorStatPill(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .background(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(8.dp)
            )
            .border(
                width = 0.75.dp,
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                shape = RoundedCornerShape(8.dp)
            )
            .padding(vertical = 8.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            ),
            maxLines = 1
        )
    }
}

@Composable
private fun SwitchOptionRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
    }
}

private fun resolveDisplayName(context: Context, uri: Uri): String {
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
