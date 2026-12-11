package com.kiphra.kpdf.data

import android.content.Context
import com.kiphra.kpdf.BuildConfig
import com.kiphra.kpdf.domain.operations.CompressionLevel
import com.kiphra.kpdf.domain.operations.PageNumberFormat
import com.kiphra.kpdf.domain.operations.PageNumberPosition
import com.kiphra.kpdf.domain.operations.PipelinePreset
import com.kiphra.kpdf.domain.operations.PipelineStep
import com.kiphra.kpdf.domain.operations.PipelineStepConfig
import com.kiphra.kpdf.domain.operations.PipelineStepType
import com.kiphra.kpdf.domain.operations.RotationAngle
import com.kiphra.kpdf.domain.operations.WatermarkPosition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Manages built-in pipeline templates and persists custom user-created pipelines locally.
 */
object PipelineRepository {
    private const val PREFS_NAME = "kpdf_pipelines_prefs"
    private const val KEY_SAVED_PIPELINES = "saved_pipelines"

    fun getBuiltInPresets(): List<PipelinePreset> {
        val scanSteps = buildList {
            add(PipelineStep(type = PipelineStepType.REPAIR, config = PipelineStepConfig.Repair))
            if (BuildConfig.HAS_OCR) {
                add(PipelineStep(type = PipelineStepType.OCR_SEARCHABLE, config = PipelineStepConfig.OcrSearchable))
            }
            add(PipelineStep(type = PipelineStepType.COMPRESS, config = PipelineStepConfig.Compress(CompressionLevel.MEDIUM)))
        }

        return listOf(
            PipelinePreset(
                id = "preset_clean_compress",
                name = "Clean & Compress",
                description = "Strip watermarks, clear metadata, and reduce size",
                isBuiltIn = true,
                steps = listOf(
                    PipelineStep(
                        type = PipelineStepType.REMOVE_WATERMARK,
                        config = PipelineStepConfig.RemoveWatermark(
                            removeWatermarkAnnotations = true,
                            removeWatermarkLayers = true,
                            removeTransparentOverlays = true,
                            opacityThreshold = 0.90f
                        )
                    ),
                    PipelineStep(type = PipelineStepType.STRIP_METADATA, config = PipelineStepConfig.StripMetadata),
                    PipelineStep(type = PipelineStepType.COMPRESS, config = PipelineStepConfig.Compress(CompressionLevel.MEDIUM))
                )
            ),
            PipelinePreset(
                id = "preset_scan_cleanup",
                name = "Scan Cleanup",
                description = if (BuildConfig.HAS_OCR) "Repair, add searchable OCR text, and compress" else "Repair and compress scans",
                isBuiltIn = true,
                steps = scanSteps
            ),
            PipelinePreset(
                id = "preset_archive_ready",
                name = "Archive Ready",
                description = "Flatten forms/annotations, strip metadata, and compress",
                isBuiltIn = true,
                steps = listOf(
                    PipelineStep(type = PipelineStepType.FLATTEN, config = PipelineStepConfig.Flatten()),
                    PipelineStep(type = PipelineStepType.STRIP_METADATA, config = PipelineStepConfig.StripMetadata),
                    PipelineStep(type = PipelineStepType.COMPRESS, config = PipelineStepConfig.Compress(CompressionLevel.HIGH))
                )
            ),
            PipelinePreset(
                id = "preset_stamp_number",
                name = "Stamp & Number",
                description = "Add CONFIDENTIAL watermark, page numbers, and compress",
                isBuiltIn = true,
                steps = listOf(
                    PipelineStep(
                        type = PipelineStepType.ADD_WATERMARK,
                        config = PipelineStepConfig.AddWatermark(text = "CONFIDENTIAL", opacity = 0.30f)
                    ),
                    PipelineStep(type = PipelineStepType.PAGE_NUMBERS, config = PipelineStepConfig.PageNumbers()),
                    PipelineStep(type = PipelineStepType.COMPRESS, config = PipelineStepConfig.Compress(CompressionLevel.LOW))
                )
            )
        )
    }

    suspend fun getSavedPipelines(context: Context): List<PipelinePreset> = withContext(Dispatchers.IO) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_SAVED_PIPELINES, null) ?: return@withContext emptyList()
            val arr = JSONArray(raw)
            val list = mutableListOf<PipelinePreset>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                parsePreset(obj)?.let { list.add(it) }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun saveCustomPipeline(
        context: Context,
        name: String,
        steps: List<PipelineStep>
    ): PipelinePreset = withContext(Dispatchers.IO) {
        val cleanName = name.trim().ifEmpty { "Custom Pipeline" }
        val preset = PipelinePreset(
            id = "custom_${UUID.randomUUID()}",
            name = cleanName,
            description = steps.filter { it.enabled }.joinToString(" → ") { it.type.code },
            isBuiltIn = false,
            steps = steps.map { it.copy(id = UUID.randomUUID().toString()) }
        )
        val existing = getSavedPipelines(context).toMutableList()
        existing.add(0, preset)
        persistList(context, existing)
        preset
    }

    suspend fun deleteCustomPipeline(context: Context, id: String) = withContext(Dispatchers.IO) {
        val updated = getSavedPipelines(context).filterNot { it.id == id }
        persistList(context, updated)
    }

    private fun persistList(context: Context, presets: List<PipelinePreset>) {
        val arr = JSONArray()
        presets.forEach { arr.put(serializePreset(it)) }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SAVED_PIPELINES, arr.toString())
            .apply()
    }

    internal fun serializePreset(preset: PipelinePreset): JSONObject {
        val stepsArray = JSONArray()
        preset.steps.forEach { step ->
            stepsArray.put(serializeStep(step))
        }
        return JSONObject().apply {
            put("id", preset.id)
            put("name", preset.name)
            put("description", preset.description)
            put("steps", stepsArray)
        }
    }

    internal fun parsePreset(obj: JSONObject): PipelinePreset? {
        val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
        val name = obj.optString("name").takeIf { it.isNotBlank() } ?: return null
        val description = obj.optString("description", "")
        val stepsArr = obj.optJSONArray("steps") ?: JSONArray()
        val steps = mutableListOf<PipelineStep>()
        for (i in 0 until stepsArr.length()) {
            val stepObj = stepsArr.optJSONObject(i) ?: continue
            parseStep(stepObj)?.let { steps.add(it) }
        }
        if (steps.isEmpty()) return null
        return PipelinePreset(
            id = id,
            name = name,
            description = description,
            isBuiltIn = false,
            steps = steps
        )
    }

    private fun serializeStep(step: PipelineStep): JSONObject {
        val cfgObj = JSONObject()
        when (val cfg = step.config) {
            is PipelineStepConfig.Unlock -> cfgObj.put("password", cfg.password)
            is PipelineStepConfig.Repair -> Unit
            is PipelineStepConfig.RemoveWatermark -> {
                cfgObj.put("targetTexts", cfg.targetTexts)
                cfgObj.put("matchExactText", cfg.matchExactText)
                cfgObj.put("removeWatermarkAnnotations", cfg.removeWatermarkAnnotations)
                cfgObj.put("removeStampAnnotations", cfg.removeStampAnnotations)
                cfgObj.put("removeWatermarkLayers", cfg.removeWatermarkLayers)
                cfgObj.put("removeTransparentOverlays", cfg.removeTransparentOverlays)
                cfgObj.put("opacityThreshold", cfg.opacityThreshold.toDouble())
                cfgObj.put("removeRepeatedImages", cfg.removeRepeatedImages)
            }
            is PipelineStepConfig.Rotate -> cfgObj.put("angle", cfg.angle.name)
            is PipelineStepConfig.Flatten -> {
                cfgObj.put("flattenAnnotations", cfg.flattenAnnotations)
                cfgObj.put("flattenForms", cfg.flattenForms)
                cfgObj.put("removeJavaScript", cfg.removeJavaScript)
                cfgObj.put("removeEmbeddedFiles", cfg.removeEmbeddedFiles)
                cfgObj.put("rasterizeContent", cfg.rasterizeContent)
            }
            is PipelineStepConfig.AddWatermark -> {
                cfgObj.put("text", cfg.text)
                cfgObj.put("position", cfg.position.name)
                cfgObj.put("opacity", cfg.opacity.toDouble())
                cfgObj.put("fontSize", cfg.fontSize.toDouble())
                cfgObj.put("rotation", cfg.rotation.toDouble())
            }
            is PipelineStepConfig.PageNumbers -> {
                cfgObj.put("position", cfg.position.name)
                cfgObj.put("format", cfg.format.name)
                cfgObj.put("fontSize", cfg.fontSize.toDouble())
                cfgObj.put("startPage", cfg.startPage)
                cfgObj.put("startNumber", cfg.startNumber)
            }
            is PipelineStepConfig.OcrSearchable -> Unit
            is PipelineStepConfig.StripMetadata -> Unit
            is PipelineStepConfig.SetMetadata -> {
                cfgObj.put("title", cfg.title)
                cfgObj.put("author", cfg.author)
                cfgObj.put("subject", cfg.subject)
                cfgObj.put("keywords", cfg.keywords)
            }
            is PipelineStepConfig.Compress -> cfgObj.put("level", cfg.level.name)
            is PipelineStepConfig.Lock -> {
                cfgObj.put("password", cfg.password)
                cfgObj.put("allowPrinting", cfg.allowPrinting)
                cfgObj.put("allowCopying", cfg.allowCopying)
                cfgObj.put("allowModifying", cfg.allowModifying)
                cfgObj.put("allowAnnotations", cfg.allowAnnotations)
                cfgObj.put("keyLength", cfg.keyLength)
            }
        }
        return JSONObject().apply {
            put("id", step.id)
            put("type", step.type.name)
            put("enabled", step.enabled)
            put("config", cfgObj)
        }
    }

    private fun parseStep(obj: JSONObject): PipelineStep? {
        val typeName = obj.optString("type")
        val type = runCatching { PipelineStepType.valueOf(typeName) }.getOrNull() ?: return null
        val enabled = obj.optBoolean("enabled", true)
        val cfgObj = obj.optJSONObject("config") ?: JSONObject()

        val config: PipelineStepConfig = when (type) {
            PipelineStepType.UNLOCK -> PipelineStepConfig.Unlock(
                password = cfgObj.optString("password", "")
            )
            PipelineStepType.REPAIR -> PipelineStepConfig.Repair
            PipelineStepType.REMOVE_WATERMARK -> PipelineStepConfig.RemoveWatermark(
                targetTexts = cfgObj.optString("targetTexts", ""),
                matchExactText = cfgObj.optBoolean("matchExactText", false),
                removeWatermarkAnnotations = cfgObj.optBoolean("removeWatermarkAnnotations", true),
                removeStampAnnotations = cfgObj.optBoolean("removeStampAnnotations", false),
                removeWatermarkLayers = cfgObj.optBoolean("removeWatermarkLayers", true),
                removeTransparentOverlays = cfgObj.optBoolean("removeTransparentOverlays", true),
                opacityThreshold = cfgObj.optDouble("opacityThreshold", 0.90).toFloat(),
                removeRepeatedImages = cfgObj.optBoolean("removeRepeatedImages", false)
            )
            PipelineStepType.ROTATE -> PipelineStepConfig.Rotate(
                angle = runCatching {
                    RotationAngle.valueOf(cfgObj.optString("angle", RotationAngle.ROTATE_90.name))
                }.getOrDefault(RotationAngle.ROTATE_90)
            )
            PipelineStepType.FLATTEN -> PipelineStepConfig.Flatten(
                flattenAnnotations = cfgObj.optBoolean("flattenAnnotations", true),
                flattenForms = cfgObj.optBoolean("flattenForms", true),
                removeJavaScript = cfgObj.optBoolean("removeJavaScript", true),
                removeEmbeddedFiles = cfgObj.optBoolean("removeEmbeddedFiles", false),
                rasterizeContent = cfgObj.optBoolean("rasterizeContent", false)
            )
            PipelineStepType.ADD_WATERMARK -> PipelineStepConfig.AddWatermark(
                text = cfgObj.optString("text", "CONFIDENTIAL"),
                position = runCatching {
                    WatermarkPosition.valueOf(cfgObj.optString("position", WatermarkPosition.CENTER.name))
                }.getOrDefault(WatermarkPosition.CENTER),
                opacity = cfgObj.optDouble("opacity", 0.30).toFloat(),
                fontSize = cfgObj.optDouble("fontSize", 48.0).toFloat(),
                rotation = cfgObj.optDouble("rotation", 45.0).toFloat()
            )
            PipelineStepType.PAGE_NUMBERS -> PipelineStepConfig.PageNumbers(
                position = runCatching {
                    PageNumberPosition.valueOf(cfgObj.optString("position", PageNumberPosition.BOTTOM_RIGHT.name))
                }.getOrDefault(PageNumberPosition.BOTTOM_RIGHT),
                format = runCatching {
                    PageNumberFormat.valueOf(cfgObj.optString("format", PageNumberFormat.WITH_TOTAL.name))
                }.getOrDefault(PageNumberFormat.WITH_TOTAL),
                fontSize = cfgObj.optDouble("fontSize", 10.0).toFloat(),
                startPage = cfgObj.optInt("startPage", 1),
                startNumber = cfgObj.optInt("startNumber", 1)
            )
            PipelineStepType.OCR_SEARCHABLE -> PipelineStepConfig.OcrSearchable
            PipelineStepType.STRIP_METADATA -> PipelineStepConfig.StripMetadata
            PipelineStepType.SET_METADATA -> PipelineStepConfig.SetMetadata(
                title = cfgObj.optString("title", ""),
                author = cfgObj.optString("author", ""),
                subject = cfgObj.optString("subject", ""),
                keywords = cfgObj.optString("keywords", "")
            )
            PipelineStepType.COMPRESS -> PipelineStepConfig.Compress(
                level = runCatching {
                    CompressionLevel.valueOf(cfgObj.optString("level", CompressionLevel.MEDIUM.name))
                }.getOrDefault(CompressionLevel.MEDIUM)
            )
            PipelineStepType.LOCK -> PipelineStepConfig.Lock(
                password = cfgObj.optString("password", ""),
                allowPrinting = cfgObj.optBoolean("allowPrinting", true),
                allowCopying = cfgObj.optBoolean("allowCopying", false),
                allowModifying = cfgObj.optBoolean("allowModifying", false),
                allowAnnotations = cfgObj.optBoolean("allowAnnotations", false),
                keyLength = cfgObj.optInt("keyLength", 256)
            )
        }

        return PipelineStep(
            id = UUID.randomUUID().toString(),
            type = type,
            enabled = enabled,
            config = config
        )
    }
}
