package com.kiphra.kpdf.domain.operations

import android.net.Uri
import java.util.UUID

/**
 * Supported sequential PDF operations in a pipeline.
 */
enum class PipelineStepType(
    val code: String,
    val title: String,
    val description: String
) {
    UNLOCK("UNLOCK", "Unlock PDF", "Remove password protection"),
    REPAIR("REPAIR", "Repair PDF", "Rebuild corrupted PDF structure"),
    REMOVE_WATERMARK("CLEAN", "Remove Watermark", "Strip watermark text, layers & overlays"),
    ROTATE("ROTATE", "Rotate Pages", "Rotate all pages clockwise"),
    FLATTEN("FLATTEN", "Flatten PDF", "Flatten forms, annotations & scripts"),
    ADD_WATERMARK("WATER", "Add Watermark", "Stamp text watermark across pages"),
    PAGE_NUMBERS("NUM", "Page Numbers", "Add formatted page numbering"),
    OCR_SEARCHABLE("OCR", "Searchable OCR", "Embed invisible on-device OCR text layer"),
    STRIP_METADATA("STRIP", "Strip Metadata", "Clear title, author, subject & keywords"),
    SET_METADATA("META", "Update Metadata", "Set title, author, subject & keywords"),
    COMPRESS("COMP", "Compress PDF", "Reduce PDF file size"),
    LOCK("LOCK", "Lock PDF", "Encrypt with AES password protection")
}

/**
 * Per-step configuration sealed hierarchy.
 */
sealed class PipelineStepConfig {
    data class Unlock(val password: String = "") : PipelineStepConfig()

    object Repair : PipelineStepConfig()

    data class RemoveWatermark(
        val targetTexts: String = "",
        val matchExactText: Boolean = false,
        val removeWatermarkAnnotations: Boolean = true,
        val removeStampAnnotations: Boolean = false,
        val removeWatermarkLayers: Boolean = true,
        val removeTransparentOverlays: Boolean = true,
        val opacityThreshold: Float = 0.90f,
        val removeRepeatedImages: Boolean = false
    ) : PipelineStepConfig()

    data class Rotate(
        val angle: RotationAngle = RotationAngle.ROTATE_90
    ) : PipelineStepConfig()

    data class Flatten(
        val flattenAnnotations: Boolean = true,
        val flattenForms: Boolean = true,
        val removeJavaScript: Boolean = true,
        val removeEmbeddedFiles: Boolean = false,
        val rasterizeContent: Boolean = false
    ) : PipelineStepConfig()

    data class AddWatermark(
        val text: String = "CONFIDENTIAL",
        val position: WatermarkPosition = WatermarkPosition.CENTER,
        val opacity: Float = 0.30f,
        val fontSize: Float = 48f,
        val rotation: Float = 45f
    ) : PipelineStepConfig()

    data class PageNumbers(
        val position: PageNumberPosition = PageNumberPosition.BOTTOM_RIGHT,
        val format: PageNumberFormat = PageNumberFormat.WITH_TOTAL,
        val fontSize: Float = 10f,
        val startPage: Int = 1,
        val startNumber: Int = 1
    ) : PipelineStepConfig()

    object OcrSearchable : PipelineStepConfig()

    object StripMetadata : PipelineStepConfig()

    data class SetMetadata(
        val title: String = "",
        val author: String = "",
        val subject: String = "",
        val keywords: String = ""
    ) : PipelineStepConfig()

    data class Compress(
        val level: CompressionLevel = CompressionLevel.MEDIUM
    ) : PipelineStepConfig()

    data class Lock(
        val password: String = "",
        val allowPrinting: Boolean = true,
        val allowCopying: Boolean = false,
        val allowModifying: Boolean = false,
        val allowAnnotations: Boolean = false,
        val keyLength: Int = 256
    ) : PipelineStepConfig()

    companion object {
        fun defaultFor(type: PipelineStepType): PipelineStepConfig {
            return when (type) {
                PipelineStepType.UNLOCK -> Unlock()
                PipelineStepType.REPAIR -> Repair
                PipelineStepType.REMOVE_WATERMARK -> RemoveWatermark()
                PipelineStepType.ROTATE -> Rotate()
                PipelineStepType.FLATTEN -> Flatten()
                PipelineStepType.ADD_WATERMARK -> AddWatermark()
                PipelineStepType.PAGE_NUMBERS -> PageNumbers()
                PipelineStepType.OCR_SEARCHABLE -> OcrSearchable
                PipelineStepType.STRIP_METADATA -> StripMetadata
                PipelineStepType.SET_METADATA -> SetMetadata()
                PipelineStepType.COMPRESS -> Compress()
                PipelineStepType.LOCK -> Lock()
            }
        }
    }
}

/**
 * A single configurable step inside a PDF pipeline.
 */
data class PipelineStep(
    val id: String = UUID.randomUUID().toString(),
    val type: PipelineStepType,
    val enabled: Boolean = true,
    val config: PipelineStepConfig = PipelineStepConfig.defaultFor(type)
) {
    fun summary(): String {
        return when (val cfg = config) {
            is PipelineStepConfig.Unlock ->
                if (cfg.password.isBlank()) "Password required" else "Password set"
            is PipelineStepConfig.Repair ->
                "Rebuild xref & validate pages"
            is PipelineStepConfig.RemoveWatermark -> {
                val parts = mutableListOf<String>()
                if (cfg.targetTexts.isNotBlank()) parts.add("\"${cfg.targetTexts.trim()}\"")
                if (cfg.removeTransparentOverlays) parts.add("≤${(cfg.opacityThreshold * 100).toInt()}% α")
                if (cfg.removeWatermarkLayers) parts.add("Layers")
                if (cfg.removeWatermarkAnnotations) parts.add("Annots")
                if (parts.isEmpty()) "No targets selected" else parts.joinToString(" • ")
            }
            is PipelineStepConfig.Rotate ->
                "${cfg.angle.degrees}° clockwise"
            is PipelineStepConfig.Flatten -> {
                val flags = buildList {
                    if (cfg.flattenForms) add("Forms")
                    if (cfg.flattenAnnotations) add("Annots")
                    if (cfg.removeJavaScript) add("No-JS")
                    if (cfg.rasterizeContent) add("Rasterize")
                }
                flags.joinToString(" • ").ifEmpty { "Flatten" }
            }
            is PipelineStepConfig.AddWatermark ->
                "\"${cfg.text}\" • ${cfg.position.name.replace('_', ' ')} • ${(cfg.opacity * 100).toInt()}% α"
            is PipelineStepConfig.PageNumbers ->
                "${cfg.position.name.replace('_', ' ')} • ${cfg.format.name.replace('_', ' ')}"
            is PipelineStepConfig.OcrSearchable ->
                "On-device text layer"
            is PipelineStepConfig.StripMetadata ->
                "Clear all doc info fields"
            is PipelineStepConfig.SetMetadata -> {
                val populated = listOfNotNull(
                    cfg.title.takeIf { it.isNotBlank() }?.let { "Title" },
                    cfg.author.takeIf { it.isNotBlank() }?.let { "Author" },
                    cfg.subject.takeIf { it.isNotBlank() }?.let { "Subject" },
                    cfg.keywords.takeIf { it.isNotBlank() }?.let { "Keywords" }
                )
                if (populated.isEmpty()) "All fields blank" else populated.joinToString(", ")
            }
            is PipelineStepConfig.Compress ->
                cfg.level.name
            is PipelineStepConfig.Lock ->
                if (cfg.password.isBlank()) "Password required" else "${cfg.keyLength}-bit AES"
        }
    }
}

/**
 * How multiple selected input PDFs should be handled by the pipeline.
 */
enum class MultiInputMode {
    BATCH_EACH_FILE,
    MERGE_FIRST
}

/**
 * Saved or built-in reusable pipeline template.
 */
data class PipelinePreset(
    val id: String,
    val name: String,
    val description: String,
    val isBuiltIn: Boolean,
    val steps: List<PipelineStep>
)

/**
 * Input file descriptor passed into the pipeline engine.
 */
data class PipelineInputFile(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long = 0L
)

/**
 * Real-time execution progress emitted during pipeline runs.
 */
data class PipelineProgress(
    val fileIndex: Int,
    val totalFiles: Int,
    val fileName: String,
    val stepIndex: Int,
    val totalSteps: Int,
    val stepTitle: String,
    val stepFraction: Float,
    val overallFraction: Float
)

/**
 * Execution audit entry for one completed step.
 */
data class PipelineStepExecutionLog(
    val stepIndex: Int,
    val stepType: PipelineStepType,
    val durationMs: Long,
    val outputSizeBytes: Long,
    val details: String
)

/**
 * Per-file pipeline output summary.
 */
data class PipelineFileOutcome(
    val inputName: String,
    val outputUri: Uri?,
    val outputFileName: String?,
    val savedLocation: String?,
    val originalSizeBytes: Long,
    val finalSizeBytes: Long,
    val stepLogs: List<PipelineStepExecutionLog>,
    val errorMessage: String? = null
)

/**
 * Overall pipeline run outcome.
 */
data class PipelineRunResult(
    val success: Boolean,
    val outcomes: List<PipelineFileOutcome>,
    val totalDurationMs: Long,
    val errorMessage: String? = null
)
