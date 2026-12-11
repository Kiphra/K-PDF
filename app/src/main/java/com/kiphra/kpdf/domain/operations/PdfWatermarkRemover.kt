package com.kiphra.kpdf.domain.operations

import android.content.Context
import android.net.Uri
import com.kiphra.kpdf.util.MemoryGuard
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSBoolean
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSObjectKey
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentGroup
import com.tom_roush.pdfbox.pdfwriter.ContentStreamWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.OutputStream
import kotlin.math.abs

/**
 * Detected text watermark candidate found during PDF inspection.
 */
data class DetectedTextWatermark(
    val text: String,
    val pageCount: Int,
    val occurrenceCount: Int,
    val isTransparent: Boolean,
    val isRotated: Boolean,
    val minAlpha: Float
)

/**
 * Detected image/XObject watermark candidate found during PDF inspection.
 */
data class DetectedXObjectWatermark(
    val key: String,
    val label: String,
    val pageCount: Int,
    val isTransparent: Boolean,
    val width: Int,
    val height: Int
)

/**
 * Summary of watermark elements detected in a PDF document.
 */
data class WatermarkInspectionResult(
    val pageCount: Int,
    val watermarkAnnotationsCount: Int,
    val stampAnnotationsCount: Int,
    val watermarkLayerNames: List<String>,
    val formWatermarksCount: Int,
    val hasTransparentOverlays: Boolean,
    val textCandidates: List<DetectedTextWatermark>,
    val imageCandidates: List<DetectedXObjectWatermark>
) {
    val totalSuspectedCount: Int
        get() = watermarkAnnotationsCount +
            watermarkLayerNames.size +
            formWatermarksCount +
            textCandidates.size +
            imageCandidates.size
}

/**
 * Configuration for watermark removal.
 */
data class WatermarkRemovalConfig(
    val targetTexts: List<String> = emptyList(),
    val matchExactText: Boolean = false,
    val removeWatermarkAnnotations: Boolean = true,
    val removeStampAnnotations: Boolean = false,
    val removeWatermarkLayers: Boolean = true,
    val removeTransparentOverlays: Boolean = false,
    val opacityThreshold: Float = 0.95f,
    val removeRepeatedImages: Boolean = false,
    val targetXObjectKeys: Set<String> = emptySet(),
    val applyToAllPages: Boolean = true,
    val specificPages: List<Int> = emptyList() // 1-indexed
)

/**
 * Detailed outcome of a watermark removal operation.
 */
data class WatermarkRemovalResult(
    val success: Boolean,
    val totalPages: Int = 0,
    val pagesModified: Int = 0,
    val annotationsRemoved: Int = 0,
    val layersRemoved: Int = 0,
    val textBlocksRemoved: Int = 0,
    val xObjectsRemoved: Int = 0,
    val errorMessage: String? = null
) {
    val totalElementsRemoved: Int
        get() = annotationsRemoved + layersRemoved + textBlocksRemoved + xObjectsRemoved
}

/**
 * Removes text, image, layer (OCG/Artifact), and annotation watermarks from PDF documents.
 * Uses PDFBox content-stream token parsing so non-watermark vector text and layout are preserved.
 */
class PdfWatermarkRemover {

    private companion object {
        private val WATERMARK_KEYWORDS = listOf(
            "watermark",
            "background",
            "confidential",
            "draft",
            "sample",
            "do not distribute",
            "copy"
        )
        private val TEXT_SHOW_OPERATORS = setOf("Tj", "TJ", "'", "\"")
        private val GRAPHICS_STATE_OPERATORS = setOf(
            "q", "Q", "cm", "w", "J", "j", "M", "d", "ri", "i", "gs",
            "CS", "cs", "SC", "SCN", "sc", "scn", "G", "g", "RG", "rg", "K", "k"
        )
        private val DRAWING_OPERATORS = setOf(
            "Tj", "TJ", "'", "\"", "Do",
            "S", "s", "f", "F", "f*", "B", "b", "B*", "b*", "sh", "BI"
        )
    }

    private data class GraphicsState(
        var font: PDFont? = null,
        var nonStrokingAlpha: Float = 1.0f,
        var strokingAlpha: Float = 1.0f
    ) {
        fun copyState(): GraphicsState = GraphicsState(font, nonStrokingAlpha, strokingAlpha)
    }

    private data class OpChunk(
        val operands: List<COSBase>,
        val operator: Operator
    ) {
        fun appendTo(out: MutableList<Any>) {
            out.addAll(operands)
            out.add(operator)
        }
    }

    private class MutableRemovalCounters(
        var annotationsRemoved: Int = 0,
        var layersRemoved: Int = 0,
        var textBlocksRemoved: Int = 0,
        var xObjectsRemoved: Int = 0
    )

    private data class TextInspectionAccum(
        val displayText: String,
        val pages: MutableSet<Int> = mutableSetOf(),
        var occurrences: Int = 0,
        var isTransparent: Boolean = false,
        var isRotated: Boolean = false,
        var minAlpha: Float = 1.0f
    )

    private data class ImageInspectionAccum(
        val key: String,
        val label: String,
        val pages: MutableSet<Int> = mutableSetOf(),
        var isTransparent: Boolean = false,
        val width: Int,
        val height: Int
    )

    /**
     * Inspects a PDF for likely watermarks (annotations, OCG/Artifact layers, transparent overlays,
     * rotated/repeated text, and repeated/transparent images).
     */
    suspend fun inspectWatermarks(
        context: Context,
        inputUri: Uri
    ): Result<WatermarkInspectionResult> = withContext(Dispatchers.IO) {
        var document: PDDocument? = null

        try {
            MemoryGuard.checkMemory("Inspect Watermarks")
            val inputStream = context.contentResolver.openInputStream(inputUri)
                ?: return@withContext Result.failure(IllegalStateException("Cannot open input PDF"))

            document = inputStream.use {
                PDDocument.load(it, MemoryUsageSetting.setupTempFileOnly())
            }

            if (document.isEncrypted) {
                return@withContext Result.failure(
                    IllegalStateException("PDF is password-protected. Unlock it first.")
                )
            }

            val totalPages = document.numberOfPages
            if (totalPages == 0) {
                return@withContext Result.failure(IllegalStateException("PDF has no pages"))
            }

            var watermarkAnnots = 0
            var stampAnnots = 0
            var formWatermarks = 0
            var hasTransparent = false
            val detectedLayers = linkedSetOf<String>()
            val textMap = linkedMapOf<String, TextInspectionAccum>()
            val imageMap = linkedMapOf<String, ImageInspectionAccum>()

            document.documentCatalog.ocProperties?.optionalContentGroups?.forEach { ocg ->
                val name = ocg.name?.trim().orEmpty()
                if (name.isNotEmpty() && containsWatermarkKeyword(name)) {
                    detectedLayers.add(name)
                }
            }

            for (pageIndex in 0 until totalPages) {
                ensureActive()
                val page = document.getPage(pageIndex)

                page.annotations?.forEach { annot ->
                    when (annot.subtype) {
                        "Watermark" -> watermarkAnnots++
                        "Stamp" -> stampAnnots++
                    }
                }

                val pageResources = page.resources
                val inspectedFormKeys = mutableSetOf<String>()
                val stateStack = ArrayDeque<GraphicsState>()
                var currentState = GraphicsState()

                val streams = mutableListOf<PDStream>()
                page.contentStreams.forEach { streams.add(it) }

                for (stream in streams) {
                    val chunks = parseChunks(stream)
                    inspectChunks(
                        chunks = chunks,
                        resources = pageResources,
                        pageIndex = pageIndex,
                        stateStack = stateStack,
                        initialState = currentState,
                        detectedLayers = detectedLayers,
                        textMap = textMap,
                        imageMap = imageMap,
                        inspectedFormKeys = inspectedFormKeys,
                        onTransparentFound = { hasTransparent = true },
                        onFormWatermarkFound = { formWatermarks++ }
                    ).also { currentState = it }
                }
            }

            val textCandidates = textMap.values
                .filter { accum ->
                    val multiPage = totalPages >= 2 && accum.pages.size >= 2
                    val singlePageSuspect = accum.isTransparent || (accum.isRotated && accum.displayText.length <= 60)
                    accum.displayText.isNotBlank() && (accum.isTransparent || multiPage || singlePageSuspect)
                }
                .map {
                    DetectedTextWatermark(
                        text = it.displayText,
                        pageCount = it.pages.size,
                        occurrenceCount = it.occurrences,
                        isTransparent = it.isTransparent,
                        isRotated = it.isRotated,
                        minAlpha = it.minAlpha
                    )
                }
                .sortedWith(
                    compareByDescending<DetectedTextWatermark> { it.isTransparent }
                        .thenByDescending { containsWatermarkKeyword(it.text) }
                        .thenByDescending { it.pageCount }
                        .thenByDescending { it.occurrenceCount }
                )
                .take(25)

            val imageCandidates = imageMap.values
                .filter { accum ->
                    accum.isTransparent || (totalPages >= 2 && accum.pages.size >= 2)
                }
                .map {
                    DetectedXObjectWatermark(
                        key = it.key,
                        label = it.label,
                        pageCount = it.pages.size,
                        isTransparent = it.isTransparent,
                        width = it.width,
                        height = it.height
                    )
                }
                .sortedWith(
                    compareByDescending<DetectedXObjectWatermark> { it.isTransparent }
                        .thenByDescending { it.pageCount }
                )

            Result.success(
                WatermarkInspectionResult(
                    pageCount = totalPages,
                    watermarkAnnotationsCount = watermarkAnnots,
                    stampAnnotationsCount = stampAnnots,
                    watermarkLayerNames = detectedLayers.toList(),
                    formWatermarksCount = formWatermarks,
                    hasTransparentOverlays = hasTransparent,
                    textCandidates = textCandidates,
                    imageCandidates = imageCandidates
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (oom: OutOfMemoryError) {
            Result.failure(IllegalStateException(oom.message ?: "Out of memory inspecting PDF"))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            document?.close()
        }
    }

    /**
     * Removes configured watermark elements from the PDF and writes the result to [outputStream].
     */
    suspend fun removeWatermark(
        context: Context,
        inputUri: Uri,
        outputStream: OutputStream,
        config: WatermarkRemovalConfig,
        onProgress: (Float) -> Unit = {}
    ): Result<WatermarkRemovalResult> = withContext(Dispatchers.IO) {
        var document: PDDocument? = null

        try {
            MemoryGuard.checkMemory("Remove Watermark")
            onProgress(0.05f)
            val inputStream = context.contentResolver.openInputStream(inputUri)
                ?: return@withContext Result.failure(IllegalStateException("Cannot open input PDF"))

            document = inputStream.use {
                PDDocument.load(it, MemoryUsageSetting.setupTempFileOnly())
            }

            if (document.isEncrypted) {
                return@withContext Result.failure(
                    IllegalStateException("PDF is password-protected. Unlock it first.")
                )
            }

            val totalPages = document.numberOfPages
            if (totalPages == 0) {
                return@withContext Result.failure(IllegalStateException("PDF has no pages"))
            }

            val normalizedTargets = config.targetTexts
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            val pagesToProcess: Set<Int> = if (config.applyToAllPages || config.specificPages.isEmpty()) {
                (0 until totalPages).toSet()
            } else {
                config.specificPages
                    .map { it - 1 }
                    .filter { it in 0 until totalPages }
                    .toSet()
            }

            // If user requested repeated image removal without manual keys, detect repeated image keys first.
            val effectiveXObjectKeys = config.targetXObjectKeys.toMutableSet()
            if (config.removeRepeatedImages && totalPages >= 2) {
                effectiveXObjectKeys.addAll(findRepeatedImageKeys(document))
            }

            val counters = MutableRemovalCounters()
            val processedFormCache = mutableMapOf<String, Boolean>() // form key -> became completely empty
            var pagesModified = 0

            pagesToProcess.sorted().forEachIndexed { processedIdx, pageIndex ->
                ensureActive()
                val page = document.getPage(pageIndex)
                var pageWasModified = false

                // 1. Remove Watermark / Stamp annotations
                if (config.removeWatermarkAnnotations || config.removeStampAnnotations) {
                    val removedAnnots = filterPageAnnotations(page, config, normalizedTargets)
                    if (removedAnnots > 0) {
                        counters.annotationsRemoved += removedAnnots
                        pageWasModified = true
                    }
                }

                // 2. Filter page content streams (marked-content layers, text blocks, XObjects)
                val pageModifiedByStream = filterPageStreams(
                    document = document,
                    page = page,
                    config = config,
                    normalizedTargets = normalizedTargets,
                    targetXObjectKeys = effectiveXObjectKeys,
                    processedFormCache = processedFormCache,
                    counters = counters
                )
                if (pageModifiedByStream) {
                    pageWasModified = true
                }

                if (pageWasModified) {
                    pagesModified++
                }

                val fraction = 0.1f + 0.8f * ((processedIdx + 1).toFloat() / pagesToProcess.size.coerceAtLeast(1))
                onProgress(fraction)
            }

            // Disable watermark OCGs at catalog level if layer removal is enabled
            if (config.removeWatermarkLayers) {
                disableWatermarkOcgs(document, counters)
            }

            onProgress(0.95f)
            document.save(outputStream)
            outputStream.flush()
            onProgress(1.0f)

            Result.success(
                WatermarkRemovalResult(
                    success = true,
                    totalPages = totalPages,
                    pagesModified = pagesModified,
                    annotationsRemoved = counters.annotationsRemoved,
                    layersRemoved = counters.layersRemoved,
                    textBlocksRemoved = counters.textBlocksRemoved,
                    xObjectsRemoved = counters.xObjectsRemoved
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (oom: OutOfMemoryError) {
            Result.failure(IllegalStateException(oom.message ?: "Out of memory removing watermark"))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            document?.close()
        }
    }

    /**
     * Convenience overload that writes directly to [outputUri].
     */
    suspend fun removeWatermark(
        context: Context,
        inputUri: Uri,
        outputUri: Uri,
        config: WatermarkRemovalConfig,
        progressCallback: (Int) -> Unit = {}
    ): WatermarkRemovalResult {
        return try {
            val outStream = context.contentResolver.openOutputStream(outputUri)
                ?: return WatermarkRemovalResult(
                    success = false,
                    errorMessage = "Cannot create output PDF"
                )
            val result = outStream.use { os ->
                removeWatermark(
                    context = context,
                    inputUri = inputUri,
                    outputStream = os,
                    config = config,
                    onProgress = { progressCallback((it * 100).toInt().coerceIn(0, 100)) }
                )
            }
            result.getOrElse { error ->
                WatermarkRemovalResult(
                    success = false,
                    errorMessage = error.message ?: "Watermark removal failed"
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            WatermarkRemovalResult(
                success = false,
                errorMessage = e.message ?: "Watermark removal failed"
            )
        }
    }

    private fun inspectChunks(
        chunks: List<OpChunk>,
        resources: PDResources?,
        pageIndex: Int,
        stateStack: ArrayDeque<GraphicsState>,
        initialState: GraphicsState,
        detectedLayers: MutableSet<String>,
        textMap: MutableMap<String, TextInspectionAccum>,
        imageMap: MutableMap<String, ImageInspectionAccum>,
        inspectedFormKeys: MutableSet<String>,
        onTransparentFound: () -> Unit,
        onFormWatermarkFound: () -> Unit
    ): GraphicsState {
        var state = initialState
        var insideTextBlock = false
        var textHasRotation = false
        val textBlockPieces = mutableListOf<String>()
        var textBlockMinAlpha = 1.0f

        for (chunk in chunks) {
            val opName = chunk.operator.name
            when (opName) {
                "q" -> stateStack.addLast(state.copyState())
                "Q" -> if (stateStack.isNotEmpty()) state = stateStack.removeLast()
                "Tf" -> {
                    val fontName = chunk.operands.firstOrNull() as? COSName
                    if (fontName != null && resources != null) {
                        state.font = runCatching { resources.getFont(fontName) }.getOrNull()
                    }
                }
                "gs" -> {
                    val gsName = chunk.operands.firstOrNull() as? COSName
                    if (gsName != null && resources != null) {
                        val ext = runCatching { resources.getExtGState(gsName) }.getOrNull()
                        ext?.nonStrokingAlphaConstant?.let { state.nonStrokingAlpha = it }
                        ext?.strokingAlphaConstant?.let { state.strokingAlpha = it }
                    }
                }
                "BDC" -> {
                    val tag = chunk.operands.getOrNull(0) as? COSName
                    val prop = chunk.operands.getOrNull(1)
                    if (tag?.name == "Watermark") {
                        detectedLayers.add("Watermark")
                    } else if (tag?.name == "Artifact" && isWatermarkArtifactProp(prop, resources)) {
                        detectedLayers.add("Artifact: Watermark")
                    } else if (tag?.name == "OC") {
                        val ocName = resolveOcLayerName(prop, resources)
                        if (ocName != null && containsWatermarkKeyword(ocName)) {
                            detectedLayers.add(ocName)
                        }
                    }
                }
                "BT" -> {
                    insideTextBlock = true
                    textHasRotation = false
                    textBlockPieces.clear()
                    textBlockMinAlpha = minOf(state.nonStrokingAlpha, state.strokingAlpha)
                }
                "Tm" -> {
                    if (insideTextBlock && chunk.operands.size >= 4) {
                        val b = (chunk.operands[1] as? COSNumber)?.floatValue() ?: 0f
                        val c = (chunk.operands[2] as? COSNumber)?.floatValue() ?: 0f
                        if (abs(b) > 0.05f || abs(c) > 0.05f) {
                            textHasRotation = true
                        }
                    }
                }
                in TEXT_SHOW_OPERATORS -> {
                    val alpha = minOf(state.nonStrokingAlpha, state.strokingAlpha)
                    if (alpha < 0.99f) onTransparentFound()
                    if (insideTextBlock) {
                        textBlockMinAlpha = minOf(textBlockMinAlpha, alpha)
                        val decoded = decodeTextOperator(chunk, state.font).trim()
                        if (decoded.isNotEmpty()) {
                            textBlockPieces.add(decoded)
                        }
                    }
                }
                "ET" -> {
                    if (insideTextBlock) {
                        val combined = textBlockPieces.joinToString(" ").replace(Regex("\\s+"), " ").trim()
                        if (combined.length in 2..120) {
                            val normKey = combined.lowercase()
                            val accum = textMap.getOrPut(normKey) {
                                TextInspectionAccum(displayText = combined)
                            }
                            accum.pages.add(pageIndex)
                            accum.occurrences++
                            if (textBlockMinAlpha < 0.99f) accum.isTransparent = true
                            if (textHasRotation) accum.isRotated = true
                            accum.minAlpha = minOf(accum.minAlpha, textBlockMinAlpha)
                        }
                        insideTextBlock = false
                        textBlockPieces.clear()
                    }
                }
                "Do" -> {
                    val xObjName = chunk.operands.firstOrNull() as? COSName
                    if (xObjName != null && resources != null) {
                        val alpha = minOf(state.nonStrokingAlpha, state.strokingAlpha)
                        val rawItem = resources.cosObject.getItem(xObjName)
                        val objKey = buildXObjectKey(xObjName, rawItem)
                        val xObj = runCatching { resources.getXObject(xObjName) }.getOrNull()

                        when (xObj) {
                            is PDImageXObject -> {
                                if (alpha < 0.99f) onTransparentFound()
                                val accum = imageMap.getOrPut(objKey) {
                                    ImageInspectionAccum(
                                        key = objKey,
                                        label = "${xObjName.name} (${xObj.width}×${xObj.height})",
                                        width = xObj.width,
                                        height = xObj.height
                                    )
                                }
                                accum.pages.add(pageIndex)
                                if (alpha < 0.99f) accum.isTransparent = true
                            }
                            is PDFormXObject -> {
                                if (isWatermarkFormXObject(xObj)) {
                                    onFormWatermarkFound()
                                }
                                if (inspectedFormKeys.add(objKey)) {
                                    val formChunks = parseChunks(xObj)
                                    inspectChunks(
                                        chunks = formChunks,
                                        resources = xObj.resources ?: resources,
                                        pageIndex = pageIndex,
                                        stateStack = ArrayDeque(),
                                        initialState = state.copyState(),
                                        detectedLayers = detectedLayers,
                                        textMap = textMap,
                                        imageMap = imageMap,
                                        inspectedFormKeys = inspectedFormKeys,
                                        onTransparentFound = onTransparentFound,
                                        onFormWatermarkFound = onFormWatermarkFound
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        return state
    }

    private fun findRepeatedImageKeys(document: PDDocument): Set<String> {
        val counts = mutableMapOf<String, MutableSet<Int>>()
        for (pageIndex in 0 until document.numberOfPages) {
            val page = document.getPage(pageIndex)
            val resources = page.resources ?: continue
            val names = resources.xObjectNames ?: continue
            for (name in names) {
                val rawItem = resources.cosObject.getItem(name)
                val xObj = runCatching { resources.getXObject(name) }.getOrNull()
                if (xObj is PDImageXObject) {
                    // Skip very large full-page images to avoid removing scanned page content
                    val isLikelyFullPageScan = xObj.width >= 1000 && xObj.height >= 1200
                    if (!isLikelyFullPageScan) {
                        val key = buildXObjectKey(name, rawItem)
                        counts.getOrPut(key) { mutableSetOf() }.add(pageIndex)
                    }
                }
            }
        }
        return counts.filterValues { it.size >= 2 }.keys
    }

    private fun filterPageAnnotations(
        page: PDPage,
        config: WatermarkRemovalConfig,
        normalizedTargets: List<String>
    ): Int {
        val annotations = runCatching { page.annotations }.getOrNull() ?: return 0
        if (annotations.isEmpty()) return 0

        var removed = 0
        val kept = annotations.filter { annot ->
            val subtype = annot.subtype.orEmpty()
            val contents = annot.contents.orEmpty()
            val name = annot.annotationName.orEmpty()
            val matchesWatermarkSubtype = config.removeWatermarkAnnotations && subtype.equals("Watermark", ignoreCase = true)
            val matchesStampSubtype = config.removeStampAnnotations && subtype.equals("Stamp", ignoreCase = true)
            val matchesTargetText = normalizedTargets.isNotEmpty() && (
                matchesAnyTarget(contents, normalizedTargets, config.matchExactText) ||
                    matchesAnyTarget(name, normalizedTargets, config.matchExactText)
                )
            val shouldRemove = matchesWatermarkSubtype || matchesStampSubtype ||
                (subtype.equals("Stamp", ignoreCase = true) && matchesTargetText)
            if (shouldRemove) {
                removed++
                false
            } else {
                true
            }
        }
        if (removed > 0) {
            page.setAnnotations(kept)
        }
        return removed
    }

    private fun filterPageStreams(
        document: PDDocument,
        page: PDPage,
        config: WatermarkRemovalConfig,
        normalizedTargets: List<String>,
        targetXObjectKeys: Set<String>,
        processedFormCache: MutableMap<String, Boolean>,
        counters: MutableRemovalCounters
    ): Boolean {
        val originalStreams = mutableListOf<PDStream>()
        page.contentStreams.forEach { originalStreams.add(it) }
        if (originalStreams.isEmpty()) return false

        val resources = page.resources
        val stateStack = ArrayDeque<GraphicsState>()
        var currentState = GraphicsState()
        val updatedStreams = mutableListOf<PDStream>()
        var pageModified = false

        for (stream in originalStreams) {
            val chunks = parseChunks(stream)
            if (chunks.isEmpty()) {
                updatedStreams.add(stream)
                continue
            }

            val filterOutcome = filterChunks(
                document = document,
                chunks = chunks,
                resources = resources,
                stateStack = stateStack,
                initialState = currentState,
                config = config,
                normalizedTargets = normalizedTargets,
                targetXObjectKeys = targetXObjectKeys,
                processedFormCache = processedFormCache,
                counters = counters
            )
            currentState = filterOutcome.finalState

            if (filterOutcome.modified) {
                pageModified = true
                if (filterOutcome.keptTokens.isNotEmpty()) {
                    val rewritten = PDStream(document)
                    rewritten.createOutputStream(COSName.FLATE_DECODE).use { os ->
                        ContentStreamWriter(os).writeTokens(filterOutcome.keptTokens)
                    }
                    updatedStreams.add(rewritten)
                }
            } else {
                updatedStreams.add(stream)
            }
        }

        if (pageModified) {
            if (updatedStreams.isEmpty()) {
                val emptyStream = PDStream(document)
                emptyStream.createOutputStream(COSName.FLATE_DECODE).use { }
                page.setContents(emptyStream)
            } else {
                page.setContents(updatedStreams)
            }
        }
        return pageModified
    }

    private data class FilterOutcome(
        val keptTokens: List<Any>,
        val modified: Boolean,
        val finalState: GraphicsState
    )

    private fun filterChunks(
        document: PDDocument,
        chunks: List<OpChunk>,
        resources: PDResources?,
        stateStack: ArrayDeque<GraphicsState>,
        initialState: GraphicsState,
        config: WatermarkRemovalConfig,
        normalizedTargets: List<String>,
        targetXObjectKeys: Set<String>,
        processedFormCache: MutableMap<String, Boolean>,
        counters: MutableRemovalCounters
    ): FilterOutcome {
        var state = initialState
        val keptTokens = mutableListOf<Any>()
        var modified = false

        var markedContentDepth = 0
        var droppedLayerDepth: Int? = null

        var i = 0
        while (i < chunks.size) {
            val chunk = chunks[i]
            val opName = chunk.operator.name

            // Marked content nesting tracking
            if (opName == "BDC" || opName == "BMC") {
                markedContentDepth++
                if (droppedLayerDepth == null && config.removeWatermarkLayers && isWatermarkMarkedContent(chunk, resources)) {
                    droppedLayerDepth = markedContentDepth
                    counters.layersRemoved++
                    modified = true
                    i++
                    continue
                }
            } else if (opName == "EMC") {
                if (droppedLayerDepth != null && markedContentDepth == droppedLayerDepth) {
                    droppedLayerDepth = null
                    markedContentDepth = (markedContentDepth - 1).coerceAtLeast(0)
                    modified = true
                    i++
                    continue
                }
                markedContentDepth = (markedContentDepth - 1).coerceAtLeast(0)
            }

            if (droppedLayerDepth != null) {
                // Keep graphics-state stack balanced even inside dropped layer blocks
                if (opName == "q") stateStack.addLast(state.copyState())
                else if (opName == "Q" && stateStack.isNotEmpty()) state = stateStack.removeLast()
                i++
                continue
            }

            // Text object BT ... ET
            if (opName == "BT") {
                val endIdx = findMatchingEt(chunks, i)
                val block = chunks.subList(i, endIdx + 1)
                val btResult = filterTextBlock(
                    block = block,
                    resources = resources,
                    state = state,
                    config = config,
                    normalizedTargets = normalizedTargets
                )
                if (btResult.removedCount > 0) {
                    counters.textBlocksRemoved += btResult.removedCount
                    modified = true
                }
                btResult.keptChunks.forEach { it.appendTo(keptTokens) }
                i = endIdx + 1
                continue
            }

            when (opName) {
                "q" -> {
                    stateStack.addLast(state.copyState())
                    chunk.appendTo(keptTokens)
                }
                "Q" -> {
                    if (stateStack.isNotEmpty()) {
                        state = stateStack.removeLast()
                    }
                    chunk.appendTo(keptTokens)
                }
                "Tf" -> {
                    val fontName = chunk.operands.firstOrNull() as? COSName
                    if (fontName != null && resources != null) {
                        state.font = runCatching { resources.getFont(fontName) }.getOrNull()
                    }
                    chunk.appendTo(keptTokens)
                }
                "gs" -> {
                    val gsName = chunk.operands.firstOrNull() as? COSName
                    if (gsName != null && resources != null) {
                        val ext = runCatching { resources.getExtGState(gsName) }.getOrNull()
                        ext?.nonStrokingAlphaConstant?.let { state.nonStrokingAlpha = it }
                        ext?.strokingAlphaConstant?.let { state.strokingAlpha = it }
                    }
                    chunk.appendTo(keptTokens)
                }
                "Do" -> {
                    val xObjName = chunk.operands.firstOrNull() as? COSName
                    val shouldDrop = if (xObjName != null && resources != null) {
                        shouldDropOrFilterXObject(
                            document = document,
                            xObjName = xObjName,
                            resources = resources,
                            state = state,
                            config = config,
                            normalizedTargets = normalizedTargets,
                            targetXObjectKeys = targetXObjectKeys,
                            processedFormCache = processedFormCache,
                            counters = counters
                        )
                    } else {
                        false
                    }
                    if (shouldDrop) {
                        counters.xObjectsRemoved++
                        modified = true
                    } else {
                        chunk.appendTo(keptTokens)
                    }
                }
                else -> chunk.appendTo(keptTokens)
            }
            i++
        }

        return FilterOutcome(keptTokens = keptTokens, modified = modified, finalState = state)
    }

    private data class TextBlockFilterResult(
        val keptChunks: List<OpChunk>,
        val removedCount: Int
    )

    private fun filterTextBlock(
        block: List<OpChunk>,
        resources: PDResources?,
        state: GraphicsState,
        config: WatermarkRemovalConfig,
        normalizedTargets: List<String>
    ): TextBlockFilterResult {
        var localFont = state.font
        var localNonStrokingAlpha = state.nonStrokingAlpha
        var localStrokingAlpha = state.strokingAlpha
        val textShowIndices = mutableListOf<Int>()
        val decodedSegments = mutableListOf<String>()
        val segmentMatched = mutableListOf<Boolean>()

        block.forEachIndexed { idx, chunk ->
            when (chunk.operator.name) {
                "Tf" -> {
                    val fontName = chunk.operands.firstOrNull() as? COSName
                    if (fontName != null && resources != null) {
                        localFont = runCatching { resources.getFont(fontName) }.getOrNull()
                    }
                }
                "gs" -> {
                    val gsName = chunk.operands.firstOrNull() as? COSName
                    if (gsName != null && resources != null) {
                        val ext = runCatching { resources.getExtGState(gsName) }.getOrNull()
                        ext?.nonStrokingAlphaConstant?.let { localNonStrokingAlpha = it }
                        ext?.strokingAlphaConstant?.let { localStrokingAlpha = it }
                    }
                }
                in TEXT_SHOW_OPERATORS -> {
                    val text = decodeTextOperator(chunk, localFont)
                    val opAlpha = minOf(localNonStrokingAlpha, localStrokingAlpha)
                    val opTransparent = config.removeTransparentOverlays && opAlpha <= config.opacityThreshold
                    textShowIndices.add(idx)
                    decodedSegments.add(text)
                    val matchesTarget = normalizedTargets.isNotEmpty() &&
                        matchesAnyTarget(text, normalizedTargets, config.matchExactText)
                    segmentMatched.add(opTransparent || matchesTarget)
                }
            }
        }

        // Keep outer state synchronized if Tf/gs appeared inside BT..ET
        state.font = localFont
        state.nonStrokingAlpha = localNonStrokingAlpha
        state.strokingAlpha = localStrokingAlpha

        if (textShowIndices.isEmpty()) {
            return TextBlockFilterResult(keptChunks = block, removedCount = 0)
        }

        // Also check combined text across the whole BT..ET block (e.g. char-by-char or split Tj)
        val combinedText = decodedSegments.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        val combinedTextMatches = normalizedTargets.isNotEmpty() &&
            matchesAnyTarget(combinedText, normalizedTargets, config.matchExactText)

        val removeAllInBlock = combinedTextMatches ||
            segmentMatched.all { it }

        if (removeAllInBlock) {
            // Preserve non-text graphics state operators (if any) outside BT..ET, drop BT..ET text ops
            val preservedStateOps = block.filter { it.operator.name in GRAPHICS_STATE_OPERATORS }
            return TextBlockFilterResult(
                keptChunks = preservedStateOps,
                removedCount = 1
            )
        }

        // Partial match inside a multi-line BT..ET block: strip only matched text operators
        val matchedIndexSet = textShowIndices.filterIndexed { i, _ -> segmentMatched[i] }.toSet()
        if (matchedIndexSet.isEmpty()) {
            return TextBlockFilterResult(keptChunks = block, removedCount = 0)
        }

        val kept = mutableListOf<OpChunk>()
        block.forEachIndexed { idx, chunk ->
            if (idx in matchedIndexSet) {
                when (chunk.operator.name) {
                    "'" -> kept.add(OpChunk(emptyList(), Operator.getOperator("T*")))
                    "\"" -> {
                        if (chunk.operands.size >= 2) {
                            kept.add(OpChunk(listOf(chunk.operands[0]), Operator.getOperator("Tw")))
                            kept.add(OpChunk(listOf(chunk.operands[1]), Operator.getOperator("Tc")))
                        }
                        kept.add(OpChunk(emptyList(), Operator.getOperator("T*")))
                    }
                }
            } else {
                kept.add(chunk)
            }
        }

        return TextBlockFilterResult(
            keptChunks = kept,
            removedCount = matchedIndexSet.size
        )
    }

    private fun shouldDropOrFilterXObject(
        document: PDDocument,
        xObjName: COSName,
        resources: PDResources,
        state: GraphicsState,
        config: WatermarkRemovalConfig,
        normalizedTargets: List<String>,
        targetXObjectKeys: Set<String>,
        processedFormCache: MutableMap<String, Boolean>,
        counters: MutableRemovalCounters
    ): Boolean {
        val rawItem = resources.cosObject.getItem(xObjName)
        val key = buildXObjectKey(xObjName, rawItem)
        val alpha = minOf(state.nonStrokingAlpha, state.strokingAlpha)

        if (key in targetXObjectKeys || xObjName.name in targetXObjectKeys) {
            return true
        }

        val xObj = runCatching { resources.getXObject(xObjName) }.getOrNull() ?: return false

        return when (xObj) {
            is PDImageXObject -> {
                config.removeTransparentOverlays && alpha <= config.opacityThreshold
            }
            is PDFormXObject -> {
                if (config.removeWatermarkLayers && isWatermarkFormXObject(xObj)) {
                    return true
                }
                if (config.removeTransparentOverlays && alpha <= config.opacityThreshold) {
                    return true
                }

                // Recursively filter the Form XObject's own stream if not yet processed
                val cachedEmpty = processedFormCache[key]
                if (cachedEmpty != null) {
                    return cachedEmpty
                }

                val formChunks = parseChunks(xObj)
                if (formChunks.isEmpty()) {
                    processedFormCache[key] = false
                    return false
                }

                val formOutcome = filterChunks(
                    document = document,
                    chunks = formChunks,
                    resources = xObj.resources ?: resources,
                    stateStack = ArrayDeque(),
                    initialState = GraphicsState(nonStrokingAlpha = alpha, strokingAlpha = alpha),
                    config = config,
                    normalizedTargets = normalizedTargets,
                    targetXObjectKeys = targetXObjectKeys,
                    processedFormCache = processedFormCache,
                    counters = counters
                )

                var becameEmpty = false
                if (formOutcome.modified) {
                    val hasRemainingDrawing = formOutcome.keptTokens.any {
                        it is Operator && it.name in DRAWING_OPERATORS
                    }
                    if (!hasRemainingDrawing) {
                        becameEmpty = true
                    } else {
                        xObj.contentStream.createOutputStream(COSName.FLATE_DECODE).use { os ->
                            ContentStreamWriter(os).writeTokens(formOutcome.keptTokens)
                        }
                    }
                }
                processedFormCache[key] = becameEmpty
                becameEmpty
            }
            else -> false
        }
    }

    private fun disableWatermarkOcgs(document: PDDocument, counters: MutableRemovalCounters) {
        val ocProps = document.documentCatalog.ocProperties ?: return
        val groups = ocProps.optionalContentGroups ?: return
        for (group in groups) {
            val name = group.name?.trim().orEmpty()
            if (name.isNotEmpty() && containsWatermarkKeyword(name)) {
                if (ocProps.isGroupEnabled(group)) {
                    ocProps.setGroupEnabled(group, false)
                    counters.layersRemoved++
                }
            }
        }
    }

    private fun parseChunks(stream: PDStream): List<OpChunk> {
        return try {
            val parser = PDFStreamParser(stream.toByteArray())
            parser.parse()
            tokensToChunks(parser.tokens)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseChunks(formXObject: PDFormXObject): List<OpChunk> {
        return try {
            val parser = PDFStreamParser(formXObject)
            parser.parse()
            tokensToChunks(parser.tokens)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun tokensToChunks(tokens: List<Any>): List<OpChunk> {
        val chunks = mutableListOf<OpChunk>()
        val operands = mutableListOf<COSBase>()
        for (token in tokens) {
            when (token) {
                is Operator -> {
                    chunks.add(OpChunk(operands.toList(), token))
                    operands.clear()
                }
                is COSBase -> operands.add(token)
            }
        }
        return chunks
    }

    private fun findMatchingEt(chunks: List<OpChunk>, btIndex: Int): Int {
        for (idx in (btIndex + 1) until chunks.size) {
            if (chunks[idx].operator.name == "ET") {
                return idx
            }
        }
        return chunks.lastIndex
    }

    private fun decodeTextOperator(chunk: OpChunk, font: PDFont?): String {
        return when (chunk.operator.name) {
            "Tj", "'" -> {
                val str = chunk.operands.firstOrNull() as? COSString ?: return ""
                decodeCosString(str, font)
            }
            "\"" -> {
                val str = chunk.operands.getOrNull(2) as? COSString ?: return ""
                decodeCosString(str, font)
            }
            "TJ" -> {
                val array = chunk.operands.firstOrNull() as? COSArray ?: return ""
                val sb = StringBuilder()
                for (item in array) {
                    when (item) {
                        is COSString -> sb.append(decodeCosString(item, font))
                        is COSNumber -> {
                            if (item.floatValue() < -200f && sb.isNotEmpty() && !sb.last().isWhitespace()) {
                                sb.append(' ')
                            }
                        }
                    }
                }
                sb.toString()
            }
            else -> ""
        }
    }

    private fun decodeCosString(cosString: COSString, font: PDFont?): String {
        if (font == null) {
            return cosString.string ?: ""
        }
        return try {
            val bytes = cosString.bytes
            val sb = StringBuilder()
            ByteArrayInputStream(bytes).use { bis ->
                while (bis.available() > 0) {
                    val code = font.readCode(bis)
                    val unicode = font.toUnicode(code)
                    if (unicode != null) {
                        sb.append(unicode)
                    } else if (code in 32..126) {
                        sb.append(code.toChar())
                    }
                }
            }
            if (sb.isNotEmpty()) sb.toString() else (cosString.string ?: "")
        } catch (_: Exception) {
            cosString.string ?: ""
        }
    }

    private fun matchesAnyTarget(
        candidateText: String,
        targets: List<String>,
        exactMatch: Boolean
    ): Boolean {
        val normalizedCandidate = candidateText.replace(Regex("\\s+"), " ").trim()
        if (normalizedCandidate.isEmpty()) return false
        val spacelessCandidate = normalizedCandidate.replace(" ", "")

        return targets.any { rawTarget ->
            val target = rawTarget.replace(Regex("\\s+"), " ").trim()
            if (target.isEmpty()) return@any false
            if (exactMatch) {
                normalizedCandidate.equals(target, ignoreCase = true)
            } else {
                val spacelessTarget = target.replace(" ", "")
                normalizedCandidate.contains(target, ignoreCase = true) ||
                    (spacelessTarget.length >= 3 && spacelessCandidate.contains(spacelessTarget, ignoreCase = true))
            }
        }
    }

    private fun isWatermarkMarkedContent(chunk: OpChunk, resources: PDResources?): Boolean {
        val tag = (chunk.operands.firstOrNull() as? COSName)?.name ?: return false
        if (tag.equals("Watermark", ignoreCase = true)) return true
        val prop = chunk.operands.getOrNull(1)
        if (tag.equals("Artifact", ignoreCase = true)) {
            return isWatermarkArtifactProp(prop, resources)
        }
        if (tag.equals("OC", ignoreCase = true)) {
            val ocName = resolveOcLayerName(prop, resources) ?: return false
            return containsWatermarkKeyword(ocName)
        }
        return false
    }

    private fun isWatermarkArtifactProp(prop: COSBase?, resources: PDResources?): Boolean {
        val dict = resolvePropertyDictionary(prop, resources) ?: return false
        val subtype = dict.getNameAsString(COSName.SUBTYPE)
        val type = dict.getNameAsString(COSName.TYPE)
        return subtype.equals("Watermark", ignoreCase = true) ||
            type.equals("Watermark", ignoreCase = true)
    }

    private fun resolveOcLayerName(prop: COSBase?, resources: PDResources?): String? {
        if (prop is COSName && resources != null) {
            val propList = runCatching { resources.getProperties(prop) }.getOrNull()
            if (propList is PDOptionalContentGroup) {
                return propList.name
            }
            return propList?.cosObject?.getString(COSName.NAME)
        }
        val dict = prop as? COSDictionary ?: return null
        return dict.getString(COSName.NAME)
    }

    private fun resolvePropertyDictionary(prop: COSBase?, resources: PDResources?): COSDictionary? {
        return when (prop) {
            is COSDictionary -> prop
            is COSName -> resources?.let { runCatching { it.getProperties(prop)?.cosObject }.getOrNull() }
            else -> null
        }
    }

    private fun isWatermarkFormXObject(form: PDFormXObject): Boolean {
        val oc = form.optionalContent
        if (oc is PDOptionalContentGroup && containsWatermarkKeyword(oc.name.orEmpty())) {
            return true
        }
        val pieceInfo = form.cosObject.getDictionaryObject(COSName.getPDFName("PieceInfo")) as? COSDictionary
        if (pieceInfo != null) {
            val dump = pieceInfo.toString()
            if (containsWatermarkKeyword(dump)) return true
            for (key in pieceInfo.keySet()) {
                if (key.name.contains("Watermark", ignoreCase = true)) return true
                val entry = pieceInfo.getDictionaryObject(key) as? COSDictionary
                val priv = entry?.getNameAsString(COSName.getPDFName("Private"))
                    ?: entry?.getString(COSName.getPDFName("Private"))
                if (priv != null && containsWatermarkKeyword(priv)) return true
            }
        }
        val nameAttr = form.cosObject.getNameAsString(COSName.NAME)
        if (!nameAttr.isNullOrBlank() && containsWatermarkKeyword(nameAttr)) return true
        return false
    }

    private fun containsWatermarkKeyword(text: String): Boolean {
        val lower = text.lowercase()
        return WATERMARK_KEYWORDS.any { lower.contains(it) }
    }

    private fun buildXObjectKey(name: COSName, rawItem: COSBase?): String {
        return if (rawItem is COSObject) {
            val key = COSObjectKey(rawItem.objectNumber, rawItem.generationNumber)
            "obj_${key.number}_${key.generation}"
        } else {
            "name_${name.name}"
        }
    }
}
