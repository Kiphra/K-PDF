package com.kiphra.kpdf.domain.operations

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentGroup
import com.tom_roush.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentProperties
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationRubberStamp
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class PdfWatermarkRemoverTest {

    private lateinit var context: Context
    private lateinit var remover: PdfWatermarkRemover
    private lateinit var watermarker: PdfWatermarker
    private lateinit var tempDir: File

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        PDFBoxResourceLoader.init(context)
        remover = PdfWatermarkRemover()
        watermarker = PdfWatermarker()
        tempDir = File(System.getProperty("java.io.tmpdir"), "wm_remover_tests_${System.nanoTime()}").apply { mkdirs() }
    }

    @Test
    fun `inspectWatermarks detects transparent text watermark added by PdfWatermarker`() = runBlocking {
        val basePdf = createTextPdf(pages = 2, bodyText = "Quarterly Financial Report")
        val watermarked = File(tempDir, "wm_text.pdf")
        val addRes = watermarker.addWatermark(
            context = context,
            inputUri = Uri.fromFile(basePdf),
            outputUri = Uri.fromFile(watermarked),
            config = WatermarkConfig(
                type = WatermarkType.Text(content = "CONFIDENTIAL", fontSize = 48f, rotation = 45f),
                position = WatermarkPosition.CENTER,
                opacity = 0.3f
            )
        )
        assertTrue(addRes.success)

        val inspectionResult = remover.inspectWatermarks(context, Uri.fromFile(watermarked))
        assertTrue("Inspection should succeed", inspectionResult.isSuccess)
        val inspection = inspectionResult.getOrThrow()

        assertEquals(2, inspection.pageCount)
        assertTrue("Should detect transparent overlays", inspection.hasTransparentOverlays)
        assertTrue(
            "Should surface CONFIDENTIAL in text candidates",
            inspection.textCandidates.any { it.text.contains("CONFIDENTIAL") && it.isTransparent && it.pageCount == 2 }
        )
    }

    @Test
    fun `removeWatermark by target text strips tiled watermark and preserves body text`() = runBlocking {
        val basePdf = createTextPdf(pages = 2, bodyText = "Important Contract Clause")
        val watermarked = File(tempDir, "wm_tiled.pdf")
        val addRes = watermarker.addWatermark(
            context = context,
            inputUri = Uri.fromFile(basePdf),
            outputUri = Uri.fromFile(watermarked),
            config = WatermarkConfig(
                type = WatermarkType.Text(content = "DRAFT_COPY", fontSize = 36f, rotation = 30f),
                position = WatermarkPosition.TILED,
                opacity = 0.25f
            )
        )
        assertTrue(addRes.success)

        val cleaned = File(tempDir, "cleaned_text.pdf")
        val removeRes = FileOutputStream(cleaned).use { os ->
            remover.removeWatermark(
                context = context,
                inputUri = Uri.fromFile(watermarked),
                outputStream = os,
                config = WatermarkRemovalConfig(
                    targetTexts = listOf("DRAFT_COPY"),
                    removeTransparentOverlays = false
                )
            )
        }
        assertTrue(removeRes.isSuccess)
        val outcome = removeRes.getOrThrow()
        assertEquals(2, outcome.pagesModified)
        assertTrue("Should remove multiple tiled text blocks", outcome.textBlocksRemoved >= 2)

        PDDocument.load(cleaned).use { doc ->
            val extracted = PDFTextStripper().getText(doc)
            assertTrue("Body text must remain intact", extracted.contains("Important Contract Clause"))
            assertFalse("Watermark text must be completely stripped", extracted.contains("DRAFT_COPY"))
        }
    }

    @Test
    fun `removeWatermark with removeTransparentOverlays strips semi-transparent image while preserving opaque image`() = runBlocking {
        val pdfFile = File(tempDir, "mixed_images.pdf")
        val opaqueBmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).drawColor(Color.BLUE)
        }
        val wmBmp = Bitmap.createBitmap(150, 150, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).drawColor(Color.RED)
        }

        try {
            PDDocument().use { doc ->
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)

                val opaqueImg = JPEGFactory.createFromImage(doc, opaqueBmp, 0.85f)
                val wmImg = JPEGFactory.createFromImage(doc, wmBmp, 0.85f)

                PDPageContentStream(doc, page).use { cs ->
                    cs.drawImage(opaqueImg, 50f, 600f, 120f, 120f)
                    val gs = PDExtendedGraphicsState().apply {
                        nonStrokingAlphaConstant = 0.25f
                        strokingAlphaConstant = 0.25f
                    }
                    cs.saveGraphicsState()
                    cs.setGraphicsStateParameters(gs)
                    cs.drawImage(wmImg, 200f, 350f, 150f, 150f)
                    cs.restoreGraphicsState()
                }
                doc.save(pdfFile)
            }
        } finally {
            opaqueBmp.recycle()
            wmBmp.recycle()
        }

        val cleaned = File(tempDir, "cleaned_images.pdf")
        val removeRes = FileOutputStream(cleaned).use { os ->
            remover.removeWatermark(
                context = context,
                inputUri = Uri.fromFile(pdfFile),
                outputStream = os,
                config = WatermarkRemovalConfig(
                    removeTransparentOverlays = true,
                    opacityThreshold = 0.90f
                )
            )
        }
        assertTrue(removeRes.isSuccess)
        val outcome = removeRes.getOrThrow()
        assertEquals(1, outcome.xObjectsRemoved)

        // Verify only the opaque image remains referenced in page content stream
        PDDocument.load(cleaned).use { doc ->
            val page = doc.getPage(0)
            val parser = com.tom_roush.pdfbox.pdfparser.PDFStreamParser(page)
            parser.parse()
            val doCount = parser.tokens.count {
                it is com.tom_roush.pdfbox.contentstream.operator.Operator && it.name == "Do"
            }
            assertEquals("Only opaque image Do operator should remain", 1, doCount)
        }
    }

    @Test
    fun `removeWatermark removes Watermark annotation and preserves Stamp when disabled`() = runBlocking {
        val pdfFile = File(tempDir, "annot_wm.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val wmAnnotDict = COSDictionary().apply {
                setName(COSName.TYPE, "Annot")
                setName(COSName.SUBTYPE, "Watermark")
            }
            val wmAnnot = PDAnnotation.createAnnotation(wmAnnotDict).apply {
                rectangle = PDRectangle(100f, 300f, 200f, 50f)
                contents = "WATERMARK_ANNOT"
            }
            val stampAnnot = PDAnnotationRubberStamp().apply {
                rectangle = PDRectangle(100f, 100f, 120f, 40f)
                contents = "APPROVED_STAMP"
            }
            page.annotations = listOf(wmAnnot, stampAnnot)
            doc.save(pdfFile)
        }

        val cleaned = File(tempDir, "cleaned_annot.pdf")
        val result = FileOutputStream(cleaned).use { os ->
            remover.removeWatermark(
                context = context,
                inputUri = Uri.fromFile(pdfFile),
                outputStream = os,
                config = WatermarkRemovalConfig(
                    removeWatermarkAnnotations = true,
                    removeStampAnnotations = false,
                    removeWatermarkLayers = false
                )
            )
        }
        assertTrue(result.isSuccess)
        assertEquals(1, result.getOrThrow().annotationsRemoved)

        PDDocument.load(cleaned).use { doc ->
            val annots = doc.getPage(0).annotations
            assertEquals(1, annots.size)
            assertEquals("Stamp", annots.first().subtype)
        }
    }

    @Test
    fun `removeWatermark strips OCG watermark layer marked content while keeping body text`() = runBlocking {
        val pdfFile = File(tempDir, "ocg_wm.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val ocProps = PDOptionalContentProperties()
            doc.documentCatalog.ocProperties = ocProps
            val wmGroup = PDOptionalContentGroup("Watermark")
            ocProps.addGroup(wmGroup)

            val res = PDResources()
            page.resources = res
            val ocName = res.add(wmGroup)
            val fontName = res.add(PDType1Font.HELVETICA)

            val rawStream = """
                BT /${fontName.name} 12 Tf 72 720 Td (Visible Document Content) Tj ET
                /OC /${ocName.name} BDC
                BT /${fontName.name} 40 Tf 150 400 Td (LAYER WATERMARK) Tj ET
                EMC
            """.trimIndent()
            val pdStream = com.tom_roush.pdfbox.pdmodel.common.PDStream(doc)
            pdStream.createOutputStream(COSName.FLATE_DECODE).use { it.write(rawStream.toByteArray()) }
            page.setContents(pdStream)
            doc.save(pdfFile)
        }

        val cleaned = File(tempDir, "cleaned_ocg.pdf")
        val result = FileOutputStream(cleaned).use { os ->
            remover.removeWatermark(
                context = context,
                inputUri = Uri.fromFile(pdfFile),
                outputStream = os,
                config = WatermarkRemovalConfig(removeWatermarkLayers = true)
            )
        }
        assertTrue(result.isSuccess)
        assertTrue(result.getOrThrow().layersRemoved >= 1)

        PDDocument.load(cleaned).use { doc ->
            val text = PDFTextStripper().getText(doc)
            assertTrue(text.contains("Visible Document Content"))
            assertFalse(text.contains("LAYER WATERMARK"))
        }
    }

    @Test
    fun `removeWatermark recursively filters watermark inside Form XObject`() = runBlocking {
        val pdfFile = File(tempDir, "form_xobj_wm.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)

            val form = PDFormXObject(doc)
            form.bBox = PDRectangle.A4
            val formRes = PDResources()
            form.resources = formRes
            val formFont = formRes.add(PDType1Font.HELVETICA)
            val formContent = """
                BT /${formFont.name} 12 Tf 72 700 Td (Real Form Content) Tj ET
                BT /${formFont.name} 36 Tf 120 400 Td (INTERNAL_WATERMARK) Tj ET
            """.trimIndent()
            form.contentStream.createOutputStream(COSName.FLATE_DECODE).use { it.write(formContent.toByteArray()) }

            PDPageContentStream(doc, page).use { cs ->
                cs.drawForm(form)
            }
            doc.save(pdfFile)
        }

        val cleaned = File(tempDir, "cleaned_form.pdf")
        val res = FileOutputStream(cleaned).use { os ->
            remover.removeWatermark(
                context = context,
                inputUri = Uri.fromFile(pdfFile),
                outputStream = os,
                config = WatermarkRemovalConfig(targetTexts = listOf("INTERNAL_WATERMARK"))
            )
        }
        assertTrue(res.isSuccess)
        assertEquals(1, res.getOrThrow().textBlocksRemoved)

        PDDocument.load(cleaned).use { doc ->
            val text = PDFTextStripper().getText(doc)
            assertTrue(text.contains("Real Form Content"))
            assertFalse(text.contains("INTERNAL_WATERMARK"))
        }
    }

    @Test
    fun `removeWatermark respects specificPages scope`() = runBlocking {
        val basePdf = createTextPdf(pages = 3, bodyText = "Invoice Line")
        val watermarked = File(tempDir, "wm_3pages.pdf")
        watermarker.addWatermark(
            context = context,
            inputUri = Uri.fromFile(basePdf),
            outputUri = Uri.fromFile(watermarked),
            config = WatermarkConfig(
                type = WatermarkType.Text(content = "SAMPLE", fontSize = 40f),
                opacity = 0.3f
            )
        )

        val cleaned = File(tempDir, "cleaned_page2_only.pdf")
        val res = FileOutputStream(cleaned).use { os ->
            remover.removeWatermark(
                context = context,
                inputUri = Uri.fromFile(watermarked),
                outputStream = os,
                config = WatermarkRemovalConfig(
                    targetTexts = listOf("SAMPLE"),
                    applyToAllPages = false,
                    specificPages = listOf(2)
                )
            )
        }
        assertTrue(res.isSuccess)
        assertEquals(1, res.getOrThrow().pagesModified)

        PDDocument.load(cleaned).use { doc ->
            val p1 = PDFTextStripper().apply { startPage = 1; endPage = 1 }.getText(doc)
            val p2 = PDFTextStripper().apply { startPage = 2; endPage = 2 }.getText(doc)
            val p3 = PDFTextStripper().apply { startPage = 3; endPage = 3 }.getText(doc)
            assertTrue("Page 1 should keep watermark", p1.contains("SAMPLE"))
            assertFalse("Page 2 watermark should be removed", p2.contains("SAMPLE"))
            assertTrue("Page 3 should keep watermark", p3.contains("SAMPLE"))
        }
    }

    private fun createTextPdf(pages: Int, bodyText: String): File {
        val file = File(tempDir, "base_${System.nanoTime()}.pdf")
        PDDocument().use { doc ->
            repeat(pages) { idx ->
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 12f)
                    cs.newLineAtOffset(72f, 720f)
                    cs.showText("$bodyText - Page ${idx + 1}")
                    cs.endText()
                }
            }
            doc.save(file)
        }
        return file
    }
}
