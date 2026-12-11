package com.kiphra.kpdf.domain.operations

import android.content.Context
import android.net.Uri
import android.os.Build
import com.kiphra.kpdf.BuildConfig
import com.kiphra.kpdf.data.FileManager
import com.kiphra.kpdf.util.MemoryGuard
import com.kiphra.kpdf.util.OutputFolderManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Executes ordered multi-step PDF pipelines offline on-device.
 * Each step outputs to an isolated temporary cache file that becomes the next step's input,
 * with guaranteed cleanup of all intermediate files.
 */
class PdfPipelineEngine {

    /**
     * Validates that the pipeline has at least one enabled step and all required fields are valid.
     * Returns a user-facing error message or null if valid.
     */
    fun validate(
        inputs: List<PipelineInputFile>,
        steps: List<PipelineStep>
    ): String? {
        if (inputs.isEmpty()) {
            return "Select at least one PDF document"
        }
        val enabledSteps = steps.filter { it.enabled }
        if (enabledSteps.isEmpty()) {
            return "Add or enable at least one pipeline step"
        }
        for ((idx, step) in enabledSteps.withIndex()) {
            val stepLabel = "Step ${idx + 1} (${step.type.title})"
            when (val cfg = step.config) {
                is PipelineStepConfig.Unlock -> {
                    if (cfg.password.isBlank()) {
                        return "$stepLabel requires a password"
                    }
                }
                is PipelineStepConfig.Lock -> {
                    if (cfg.password.isBlank()) {
                        return "$stepLabel requires a password"
                    }
                }
                is PipelineStepConfig.AddWatermark -> {
                    if (cfg.text.isBlank()) {
                        return "$stepLabel requires watermark text"
                    }
                }
                is PipelineStepConfig.RemoveWatermark -> {
                    val hasAnyRule = cfg.targetTexts.isNotBlank() ||
                        cfg.removeWatermarkAnnotations ||
                        cfg.removeStampAnnotations ||
                        cfg.removeWatermarkLayers ||
                        cfg.removeTransparentOverlays ||
                        cfg.removeRepeatedImages
                    if (!hasAnyRule) {
                        return "$stepLabel requires at least one removal rule or target text"
                    }
                }
                is PipelineStepConfig.OcrSearchable -> {
                    if (!BuildConfig.HAS_OCR) {
                        return "$stepLabel is not available in this build"
                    }
                }
                else -> Unit
            }
        }
        return null
    }

    /**
     * Runs the configured pipeline across [inputs].
     */
    suspend fun executePipeline(
        context: Context,
        inputs: List<PipelineInputFile>,
        steps: List<PipelineStep>,
        multiInputMode: MultiInputMode = MultiInputMode.BATCH_EACH_FILE,
        outputSuffix: String = "_pipelined",
        customSingleOutputUri: Uri? = null,
        onProgress: (PipelineProgress) -> Unit = {}
    ): PipelineRunResult = withContext(Dispatchers.IO) {
        val runStart = System.currentTimeMillis()
        val validationError = validate(inputs, steps)
        if (validationError != null) {
            return@withContext PipelineRunResult(
                success = false,
                outcomes = emptyList(),
                totalDurationMs = 0L,
                errorMessage = validationError
            )
        }

        val enabledSteps = steps.filter { it.enabled }
        val workDir = File(context.cacheDir, "pipeline_work_${UUID.randomUUID()}")
        workDir.mkdirs()

        try {
            MemoryGuard.checkMemory("PDF Pipeline")
            val jobs: List<Pair<String, File>> = if (multiInputMode == MultiInputMode.MERGE_FIRST && inputs.size > 1) {
                val mergedFile = File(workDir, "merged_source.pdf")
                val mergeInputUris = inputs.map { it.uri }
                val merger = PdfMerger()
                val mergeRes = mergedFile.outputStream().use { os ->
                    merger.mergePdfs(context, mergeInputUris, os) { fraction ->
                        onProgress(
                            PipelineProgress(
                                fileIndex = 0,
                                totalFiles = 1,
                                fileName = "Merged (${inputs.size} files)",
                                stepIndex = 0,
                                totalSteps = enabledSteps.size,
                                stepTitle = "Merging input PDFs",
                                stepFraction = fraction,
                                overallFraction = fraction * 0.1f
                            )
                        )
                    }
                }
                if (mergeRes.isFailure) {
                    val err = mergeRes.exceptionOrNull()?.message ?: "Failed to merge input PDFs"
                    return@withContext PipelineRunResult(
                        success = false,
                        outcomes = emptyList(),
                        totalDurationMs = System.currentTimeMillis() - runStart,
                        errorMessage = err
                    )
                }
                val baseName = inputs.first().name.substringBeforeLast('.', "merged") + "_merged.pdf"
                listOf(baseName to mergedFile)
            } else {
                inputs.mapIndexed { idx, item ->
                    val copied = File(workDir, "input_$idx.pdf")
                    context.contentResolver.openInputStream(item.uri)?.use { input ->
                        copied.outputStream().use { out -> input.copyTo(out) }
                    } ?: throw IllegalStateException("Cannot open input file: ${item.name}")
                    item.name to copied
                }
            }

            val totalJobs = jobs.size
            val outcomes = mutableListOf<PipelineFileOutcome>()

            for ((jobIdx, jobPair) in jobs.withIndex()) {
                ensureActive()
                val (displayName, initialFile) = jobPair
                val originalSize = initialFile.length()

                val outcome = runSingleDocumentPipeline(
                    context = context,
                    workDir = workDir,
                    jobIndex = jobIdx,
                    totalJobs = totalJobs,
                    displayName = displayName,
                    initialFile = initialFile,
                    originalSize = originalSize,
                    steps = enabledSteps,
                    outputSuffix = outputSuffix,
                    customOutputUri = if (totalJobs == 1) customSingleOutputUri else null,
                    onProgress = onProgress
                )
                outcomes.add(outcome)
            }

            val allSucceeded = outcomes.all { it.errorMessage == null && it.outputUri != null }
            val firstError = outcomes.firstOrNull { it.errorMessage != null }?.errorMessage

            PipelineRunResult(
                success = allSucceeded,
                outcomes = outcomes,
                totalDurationMs = System.currentTimeMillis() - runStart,
                errorMessage = firstError
            )
        } catch (e: CancellationException) {
            throw e
        } catch (oom: OutOfMemoryError) {
            PipelineRunResult(
                success = false,
                outcomes = emptyList(),
                totalDurationMs = System.currentTimeMillis() - runStart,
                errorMessage = oom.message ?: "Out of memory during pipeline execution"
            )
        } catch (e: Exception) {
            PipelineRunResult(
                success = false,
                outcomes = emptyList(),
                totalDurationMs = System.currentTimeMillis() - runStart,
                errorMessage = e.message ?: "Pipeline execution failed"
            )
        } finally {
            withContext(NonCancellable) {
                workDir.deleteRecursively()
            }
        }
    }

    private suspend fun runSingleDocumentPipeline(
        context: Context,
        workDir: File,
        jobIndex: Int,
        totalJobs: Int,
        displayName: String,
        initialFile: File,
        originalSize: Long,
        steps: List<PipelineStep>,
        outputSuffix: String,
        customOutputUri: Uri?,
        onProgress: (PipelineProgress) -> Unit
    ): PipelineFileOutcome {
        val stepLogs = mutableListOf<PipelineStepExecutionLog>()
        var currentFile = initialFile
        val totalSteps = steps.size

        try {
            for ((stepIdx, step) in steps.withIndex()) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val stepStart = System.currentTimeMillis()
                val nextFile = File(workDir, "job_${jobIndex}_step_${stepIdx + 1}.pdf")

                val details = executeStep(
                    context = context,
                    step = step,
                    inputFile = currentFile,
                    outputFile = nextFile,
                    onStepProgress = { stepFrac ->
                        val jobFrac = (stepIdx + stepFrac.coerceIn(0f, 1f)) / totalSteps.coerceAtLeast(1)
                        val overallFrac = (jobIndex + jobFrac) / totalJobs.coerceAtLeast(1)
                        onProgress(
                            PipelineProgress(
                                fileIndex = jobIndex,
                                totalFiles = totalJobs,
                                fileName = displayName,
                                stepIndex = stepIdx,
                                totalSteps = totalSteps,
                                stepTitle = step.type.title,
                                stepFraction = stepFrac.coerceIn(0f, 1f),
                                overallFraction = overallFrac.coerceIn(0f, 1f)
                            )
                        )
                    }
                )

                if (!nextFile.exists() || nextFile.length() == 0L) {
                    throw IllegalStateException("Step ${stepIdx + 1} (${step.type.title}) produced empty output")
                }

                // Free previous intermediate file immediately
                if (currentFile != nextFile) {
                    currentFile.delete()
                }
                currentFile = nextFile

                stepLogs.add(
                    PipelineStepExecutionLog(
                        stepIndex = stepIdx,
                        stepType = step.type,
                        durationMs = System.currentTimeMillis() - stepStart,
                        outputSizeBytes = currentFile.length(),
                        details = details
                    )
                )
            }

            val cleanBase = displayName.substringBeforeLast('.', displayName.ifBlank { "document" })
            val suffix = outputSuffix.trim().ifEmpty { "_pipelined" }
            val desiredName = "${cleanBase}${suffix}.pdf"
            val (publishedUri, finalName, savedLocation) = publishFinalFile(
                context = context,
                sourceFile = currentFile,
                desiredName = desiredName,
                customOutputUri = customOutputUri
            )

            return PipelineFileOutcome(
                inputName = displayName,
                outputUri = publishedUri,
                outputFileName = finalName,
                savedLocation = savedLocation,
                originalSizeBytes = originalSize,
                finalSizeBytes = currentFile.length(),
                stepLogs = stepLogs
            )
        } catch (e: CancellationException) {
            throw e
        } catch (oom: OutOfMemoryError) {
            return PipelineFileOutcome(
                inputName = displayName,
                outputUri = null,
                outputFileName = null,
                savedLocation = null,
                originalSizeBytes = originalSize,
                finalSizeBytes = 0L,
                stepLogs = stepLogs,
                errorMessage = oom.message ?: "Out of memory during step execution"
            )
        } catch (e: Exception) {
            return PipelineFileOutcome(
                inputName = displayName,
                outputUri = null,
                outputFileName = null,
                savedLocation = null,
                originalSizeBytes = originalSize,
                finalSizeBytes = 0L,
                stepLogs = stepLogs,
                errorMessage = e.message ?: "Pipeline failed"
            )
        }
    }

    private suspend fun executeStep(
        context: Context,
        step: PipelineStep,
        inputFile: File,
        outputFile: File,
        onStepProgress: (Float) -> Unit
    ): String {
        val inputUri = Uri.fromFile(inputFile)
        val outputUri = Uri.fromFile(outputFile)

        return when (val cfg = step.config) {
            is PipelineStepConfig.Unlock -> {
                val res = outputFile.outputStream().use { os ->
                    PdfUnlocker().unlockPdf(context, inputUri, os, cfg.password, onStepProgress)
                }
                res.getOrThrow()
                "Decrypted PDF"
            }

            is PipelineStepConfig.Repair -> {
                val res = outputFile.outputStream().use { os ->
                    PdfRepairer().repairPdf(context, inputUri, os, onStepProgress)
                }
                val info = res.getOrThrow()
                "${info.pagesRecovered} pages verified"
            }

            is PipelineStepConfig.RemoveWatermark -> {
                val targetList = cfg.targetTexts
                    .split(',', '\n')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                val config = WatermarkRemovalConfig(
                    targetTexts = targetList,
                    matchExactText = cfg.matchExactText,
                    removeWatermarkAnnotations = cfg.removeWatermarkAnnotations,
                    removeStampAnnotations = cfg.removeStampAnnotations,
                    removeWatermarkLayers = cfg.removeWatermarkLayers,
                    removeTransparentOverlays = cfg.removeTransparentOverlays,
                    opacityThreshold = cfg.opacityThreshold,
                    removeRepeatedImages = cfg.removeRepeatedImages
                )
                val res = outputFile.outputStream().use { os ->
                    PdfWatermarkRemover().removeWatermark(context, inputUri, os, config, onStepProgress)
                }
                val info = res.getOrThrow()
                "Removed ${info.totalElementsRemoved} element(s)"
            }

            is PipelineStepConfig.Rotate -> {
                val res = outputFile.outputStream().use { os ->
                    PdfRotator().rotateAllPages(context, inputUri, os, cfg.angle, onStepProgress)
                }
                val count = res.getOrThrow()
                "Rotated $count page(s) ${cfg.angle.degrees}°"
            }

            is PipelineStepConfig.Flatten -> {
                val flattenCfg = FlattenConfig(
                    flattenAnnotations = cfg.flattenAnnotations,
                    flattenForms = cfg.flattenForms,
                    removeJavaScript = cfg.removeJavaScript,
                    removeEmbeddedFiles = cfg.removeEmbeddedFiles,
                    rasterizeContent = cfg.rasterizeContent
                )
                val res = PdfFlattener().flattenPdf(context, inputUri, outputUri, flattenCfg) { pct ->
                    onStepProgress(pct / 100f)
                }
                if (!res.success) {
                    throw IllegalStateException(res.errorMessage ?: "Flatten failed")
                }
                "Flattened (${res.formsFlattened} forms, ${res.annotationsFlattened} annots)"
            }

            is PipelineStepConfig.AddWatermark -> {
                val wmCfg = WatermarkConfig(
                    type = WatermarkType.Text(
                        content = cfg.text,
                        fontSize = cfg.fontSize,
                        rotation = cfg.rotation
                    ),
                    position = cfg.position,
                    opacity = cfg.opacity,
                    applyToAllPages = true
                )
                val res = PdfWatermarker().addWatermark(context, inputUri, outputUri, wmCfg) { pct ->
                    onStepProgress(pct / 100f)
                }
                if (!res.success) {
                    throw IllegalStateException(res.errorMessage ?: "Watermark failed")
                }
                "Watermarked ${res.pagesProcessed} page(s)"
            }

            is PipelineStepConfig.PageNumbers -> {
                val opts = PageNumberOptions(
                    position = cfg.position,
                    format = cfg.format,
                    fontSize = cfg.fontSize,
                    startPage = cfg.startPage,
                    startNumber = cfg.startNumber
                )
                val res = outputFile.outputStream().use { os ->
                    PdfPageNumberer().addPageNumbers(context, inputUri, os, opts, onStepProgress)
                }
                val count = res.getOrThrow()
                "Numbered $count page(s)"
            }

            is PipelineStepConfig.OcrSearchable -> {
                val res = PdfOcrProcessor(context).makeSearchable(inputUri, outputUri) { pct ->
                    onStepProgress(pct / 100f)
                }
                if (!res.success) {
                    throw IllegalStateException(res.errorMessage ?: "OCR failed")
                }
                "Embedded OCR text on ${res.pagesProcessed} page(s)"
            }

            is PipelineStepConfig.StripMetadata -> {
                val res = outputFile.outputStream().use { os ->
                    PdfMetadataManager().removeMetadata(context, inputUri, os, onStepProgress)
                }
                res.getOrThrow()
                "Stripped metadata"
            }

            is PipelineStepConfig.SetMetadata -> {
                val meta = EditableMetadata(
                    title = cfg.title.takeIf { it.isNotBlank() },
                    author = cfg.author.takeIf { it.isNotBlank() },
                    subject = cfg.subject.takeIf { it.isNotBlank() },
                    keywords = cfg.keywords.takeIf { it.isNotBlank() }
                )
                val res = outputFile.outputStream().use { os ->
                    PdfMetadataManager().updateMetadata(context, inputUri, os, meta, onStepProgress)
                }
                res.getOrThrow()
                "Updated metadata"
            }

            is PipelineStepConfig.Compress -> {
                val res = outputFile.outputStream().use { os ->
                    PdfCompressor().compressPdf(
                        context = context,
                        inputUri = inputUri,
                        outputStream = os,
                        level = cfg.level,
                        onProgress = onStepProgress
                    )
                }
                val info = res.getOrThrow()
                "Compressed (${FileManager.formatFileSize(info.compressedSize)})"
            }

            is PipelineStepConfig.Lock -> {
                val secOpts = PdfSecurityOptions(
                    password = cfg.password,
                    allowPrinting = cfg.allowPrinting,
                    allowCopying = cfg.allowCopying,
                    allowModifying = cfg.allowModifying,
                    allowAnnotations = cfg.allowAnnotations,
                    keyLength = cfg.keyLength
                )
                val res = outputFile.outputStream().use { os ->
                    PdfSecurityManager().encryptPdf(context, inputUri, os, secOpts, onStepProgress)
                }
                res.getOrThrow()
                "Encrypted (${cfg.keyLength}-bit AES)"
            }
        }
    }

    private fun publishFinalFile(
        context: Context,
        sourceFile: File,
        desiredName: String,
        customOutputUri: Uri?
    ): Triple<Uri, String, String> {
        if (customOutputUri != null) {
            context.contentResolver.openOutputStream(customOutputUri)?.use { os ->
                sourceFile.inputStream().use { input -> input.copyTo(os) }
            } ?: throw IllegalStateException("Cannot write to selected location")
            val resolvedName = FileManager.getFileInfo(context, customOutputUri)?.name ?: desiredName
            return Triple(customOutputUri, resolvedName, "Custom location")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val published = OutputFolderManager.publishFileToPublicFolder(context, sourceFile, desiredName)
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
        sourceFile.inputStream().use { input ->
            fallback.file.outputStream().use { out -> input.copyTo(out) }
        }
        return Triple(
            fallback.contentUri,
            fallback.fileName,
            "${OutputFolderManager.getOutputFolderPath(context)}/${fallback.fileName}"
        )
    }
}
