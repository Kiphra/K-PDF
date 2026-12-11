package com.kiphra.kpdf.domain.operations

import android.content.Context
import android.net.Uri
import com.kiphra.kpdf.data.PipelineRepository
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class PdfPipelineEngineTest {

    private lateinit var context: Context
    private lateinit var engine: PdfPipelineEngine
    private lateinit var tempDir: File

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        PDFBoxResourceLoader.init(context)
        engine = PdfPipelineEngine()
        tempDir = File(System.getProperty("java.io.tmpdir"), "pipeline_tests_${System.nanoTime()}").apply { mkdirs() }
    }

    @Test
    fun `validate catches missing inputs, empty steps, and blank required config`() {
        val sampleUri = Uri.fromFile(createSamplePdf("valid", 1))
        val input = listOf(PipelineInputFile(sampleUri, "valid.pdf"))

        assertNotNull(engine.validate(emptyList(), emptyList()))
        assertNotNull(engine.validate(input, emptyList()))
        assertNotNull(
            engine.validate(
                input,
                listOf(PipelineStep(type = PipelineStepType.LOCK, config = PipelineStepConfig.Lock(password = "")))
            )
        )
        assertNotNull(
            engine.validate(
                input,
                listOf(PipelineStep(type = PipelineStepType.ADD_WATERMARK, config = PipelineStepConfig.AddWatermark(text = "  ")))
            )
        )
        assertNull(
            engine.validate(
                input,
                listOf(PipelineStep(type = PipelineStepType.ROTATE, config = PipelineStepConfig.Rotate(RotationAngle.ROTATE_90)))
            )
        )
    }

    @Test
    fun `executePipeline chains watermark add, watermark removal, rotation, page numbering, and compression`() = runBlocking {
        val srcFile = createSamplePdf("Contract Body", pages = 2)
        val outFile = File(tempDir, "pipeline_single_out.pdf")

        val steps = listOf(
            PipelineStep(
                type = PipelineStepType.ADD_WATERMARK,
                config = PipelineStepConfig.AddWatermark(text = "TEMP_STAMP", opacity = 0.35f)
            ),
            PipelineStep(
                type = PipelineStepType.REMOVE_WATERMARK,
                config = PipelineStepConfig.RemoveWatermark(targetTexts = "TEMP_STAMP", removeTransparentOverlays = false)
            ),
            PipelineStep(
                type = PipelineStepType.ROTATE,
                config = PipelineStepConfig.Rotate(RotationAngle.ROTATE_90)
            ),
            PipelineStep(
                type = PipelineStepType.PAGE_NUMBERS,
                config = PipelineStepConfig.PageNumbers(position = PageNumberPosition.BOTTOM_RIGHT, format = PageNumberFormat.WITH_TOTAL)
            ),
            PipelineStep(
                type = PipelineStepType.COMPRESS,
                config = PipelineStepConfig.Compress(CompressionLevel.MEDIUM)
            )
        )

        val progressEvents = mutableListOf<PipelineProgress>()
        val result = engine.executePipeline(
            context = context,
            inputs = listOf(PipelineInputFile(Uri.fromFile(srcFile), srcFile.name, srcFile.length())),
            steps = steps,
            customSingleOutputUri = Uri.fromFile(outFile),
            onProgress = { progressEvents.add(it) }
        )

        assertTrue("Pipeline should succeed: ${result.errorMessage}", result.success)
        assertEquals(1, result.outcomes.size)
        assertEquals(5, result.outcomes.first().stepLogs.size)
        assertTrue("Progress callbacks should be emitted", progressEvents.isNotEmpty())
        assertTrue("Output PDF should exist", outFile.exists() && outFile.length() > 0)

        PDDocument.load(outFile).use { doc ->
            assertEquals(2, doc.numberOfPages)
            assertEquals(90, doc.getPage(0).rotation)
            val text = PDFTextStripper().getText(doc)
            val normalizedText = text.replace(Regex("\\s+"), "")
            val logs = result.outcomes.first().stepLogs.joinToString("; ") { "${it.stepType}:${it.outputSizeBytes}:${it.details}" }
            assertTrue("Original text preserved. Extracted='$text' Logs=[$logs]", normalizedText.contains("ContractBody#1"))
            assertTrue("Original text preserved on page 2. Extracted='$text'", normalizedText.contains("ContractBody#2"))
            assertFalse("Temporary watermark removed in pipeline", normalizedText.contains("TEMP_STAMP"))
            assertTrue("Page numbers added in pipeline", text.contains("1 of 2"))
        }

        val lingeringDirs = context.cacheDir.listFiles()?.filter { it.name.startsWith("pipeline_work_") } ?: emptyList()
        assertTrue("Temp pipeline workspace must be cleaned up", lingeringDirs.isEmpty())
    }

    @Test
    fun `executePipeline MergeFirst merges multiple inputs and runs steps`() = runBlocking {
        val file1 = createSamplePdf("Alpha Doc", pages = 1)
        val file2 = createSamplePdf("Beta Doc", pages = 2)
        val mergedOut = File(tempDir, "merged_pipelined.pdf")

        val result = engine.executePipeline(
            context = context,
            inputs = listOf(
                PipelineInputFile(Uri.fromFile(file1), file1.name, file1.length()),
                PipelineInputFile(Uri.fromFile(file2), file2.name, file2.length())
            ),
            steps = listOf(
                PipelineStep(type = PipelineStepType.PAGE_NUMBERS, config = PipelineStepConfig.PageNumbers(format = PageNumberFormat.SIMPLE)),
                PipelineStep(type = PipelineStepType.STRIP_METADATA, config = PipelineStepConfig.StripMetadata)
            ),
            multiInputMode = MultiInputMode.MERGE_FIRST,
            customSingleOutputUri = Uri.fromFile(mergedOut)
        )

        assertTrue("MergeFirst pipeline should succeed: ${result.errorMessage}", result.success)
        assertEquals(1, result.outcomes.size)
        PDDocument.load(mergedOut).use { doc ->
            assertEquals(3, doc.numberOfPages)
            val text = PDFTextStripper().getText(doc)
            assertTrue(text.contains("Alpha Doc"))
            assertTrue(text.contains("Beta Doc"))
        }
    }

    @Test
    fun `executePipeline BatchEachFile processes multiple files independently`() = runBlocking {
        val file1 = createSamplePdf("First Batch", pages = 1)
        val file2 = createSamplePdf("Second Batch", pages = 1)

        val result = engine.executePipeline(
            context = context,
            inputs = listOf(
                PipelineInputFile(Uri.fromFile(file1), file1.name, file1.length()),
                PipelineInputFile(Uri.fromFile(file2), file2.name, file2.length())
            ),
            steps = listOf(
                PipelineStep(type = PipelineStepType.ROTATE, config = PipelineStepConfig.Rotate(RotationAngle.ROTATE_180))
            ),
            multiInputMode = MultiInputMode.BATCH_EACH_FILE
        )

        assertTrue("Batch pipeline should succeed: ${result.errorMessage}", result.success)
        assertEquals(2, result.outcomes.size)
        result.outcomes.forEach { outcome ->
            assertNotNull(outcome.outputUri)
            assertNull(outcome.errorMessage)
        }
    }

    @Test
    fun `executePipeline chains Lock then Unlock cleanly`() = runBlocking {
        val srcFile = createSamplePdf("Secret Memo", pages = 1)
        val outFile = File(tempDir, "lock_unlock.pdf")

        val result = engine.executePipeline(
            context = context,
            inputs = listOf(PipelineInputFile(Uri.fromFile(srcFile), srcFile.name, srcFile.length())),
            steps = listOf(
                PipelineStep(type = PipelineStepType.LOCK, config = PipelineStepConfig.Lock(password = "s3cr3t", keyLength = 128)),
                PipelineStep(type = PipelineStepType.UNLOCK, config = PipelineStepConfig.Unlock(password = "s3cr3t"))
            ),
            customSingleOutputUri = Uri.fromFile(outFile)
        )

        assertTrue("Lock->Unlock pipeline should succeed: ${result.errorMessage}", result.success)
        PDDocument.load(outFile).use { doc ->
            assertFalse("Final output should be unlocked", doc.isEncrypted)
            assertTrue(PDFTextStripper().getText(doc).contains("Secret Memo"))
        }
    }

    @Test
    fun `PipelineRepository persists and reloads custom presets`() = runBlocking {
        val steps = listOf(
            PipelineStep(
                type = PipelineStepType.REMOVE_WATERMARK,
                config = PipelineStepConfig.RemoveWatermark(targetTexts = "DRAFT", removeTransparentOverlays = true)
            ),
            PipelineStep(
                type = PipelineStepType.COMPRESS,
                config = PipelineStepConfig.Compress(CompressionLevel.HIGH)
            )
        )

        val saved = PipelineRepository.saveCustomPipeline(context, "My Cleanup", steps)
        val loaded = PipelineRepository.getSavedPipelines(context)

        assertTrue(loaded.any { it.id == saved.id && it.name == "My Cleanup" && it.steps.size == 2 })
        val reloadedFirst = loaded.first { it.id == saved.id }
        val wmCfg = reloadedFirst.steps[0].config as PipelineStepConfig.RemoveWatermark
        assertEquals("DRAFT", wmCfg.targetTexts)
        assertTrue(wmCfg.removeTransparentOverlays)
        val compCfg = reloadedFirst.steps[1].config as PipelineStepConfig.Compress
        assertEquals(CompressionLevel.HIGH, compCfg.level)

        PipelineRepository.deleteCustomPipeline(context, saved.id)
        val afterDelete = PipelineRepository.getSavedPipelines(context)
        assertFalse(afterDelete.any { it.id == saved.id })
    }

    private fun createSamplePdf(text: String, pages: Int): File {
        val file = File(tempDir, "sample_${System.nanoTime()}.pdf")
        PDDocument().use { doc ->
            repeat(pages) { i ->
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 12f)
                    cs.newLineAtOffset(72f, 720f)
                    cs.showText("$text #${i + 1}")
                    cs.endText()
                }
            }
            doc.save(file)
        }
        return file
    }
}
