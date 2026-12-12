package com.paperlight.reader.data.pdf

import android.content.Context
import android.graphics.Bitmap
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PdfReflowEngineTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun firstPageIsCoverInEveryModeAndFilenameTitleWinsOnResume() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf(pageCount = 1) { document, pages ->
            drawLine(document, pages[0], "First page has enough readable text to avoid OCR during conversion.", 700f)
            document.protect(StandardProtectionPolicy("owner", "", AccessPermission()).apply { encryptionKeyLength = 128 })
        }
        val engine = PdfReflowEngine(context)
        for (mode in listOf("Text", "Images", "Hybrid", "Positioned")) {
            val output = File(temporaryFolder.root, "cover-$mode.epub")
            val checkpoints = File(temporaryFolder.root, "cover-$mode-checkpoint")
            val options = PdfPositionedOptions(ranges = listOf(PdfPositionedRange(1, 1, PdfPositionedOverride.Rebuild)))
            var extracted = false
            val paused = engine.convert(input, output, "Filename & title", mode, checkpoints,
                { if (extracted) PdfConversionStop.Pause else null },
                { stage, completed, _ -> if (stage == PdfConversionStage.Extracting && completed == 1) extracted = true },
                positionedOptions = options)
            assertTrue(paused is PdfConversionResult.Paused)
            val result = engine.convert(input, output, "Filename & title", mode, checkpoints, { null }, { _, _, _ -> }, positionedOptions = options)
            assertEquals("Filename & title", (result as PdfConversionResult.Completed).title)
            ZipFile(output).use { zip ->
                val opf = zip.getInputStream(zip.getEntry("EPUB/book.opf")).bufferedReader().use { it.readText() }
                assertTrue(opf.contains("<dc:title>Filename &amp; title</dc:title>"))
                assertTrue(opf.contains("<dc:creator>Fixture author</dc:creator>"))
                assertEquals(1, Regex("properties=\"cover-image\"").findAll(opf).count())
                val coverPath = if (mode == "Text" || mode == "Positioned") "cover.jpg" else "page-1.jpg"
                assertTrue(opf.contains("href=\"$coverPath\" media-type=\"image/jpeg\" properties=\"cover-image\""))
                assertTrue(zip.getEntry("EPUB/$coverPath").size > 0)
                if (mode == "Positioned") {
                    val body = zip.getInputStream(zip.getEntry("EPUB/chapter-0001.xhtml")).bufferedReader().use { it.readText() }
                    assertTrue(body.contains("class=\"pdf-positioned-page\""))
                    assertTrue(!body.contains("<img "))
                }
            }
        }
    }

    @Test
    fun positionedModeKeepsColumnsAndFallsBackForCoverAndGraphics() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf(pageCount = 3) { document, pages ->
            drawLine(document, pages[0], "Cover", 710f)
            drawLine(document, pages[1], "Contents", 730f)
            drawLine(document, pages[1], "First chapter", 700f, 50f)
            drawLine(document, pages[1], "12", 700f, 500f)
            drawLine(document, pages[1], "Left column", 650f, 50f)
            drawLine(document, pages[1], "Right column", 650f, 320f)
            drawLine(document, pages[1], "Café — “hello”", 620f)
            drawLine(document, pages[2], "Illustrated page", 700f)
            PDPageContentStream(document, pages[2], PDPageContentStream.AppendMode.APPEND, true, true).use {
                it.addRect(20f, 20f, 100f, 100f)
                it.stroke()
            }
            document.protect(StandardProtectionPolicy("owner", "", AccessPermission()).apply { encryptionKeyLength = 128 })
        }
        val engine = PdfReflowEngine(context)
        val output = File(temporaryFolder.root, "positioned.epub")
        val result = engine.convert(input, output, "fixture", "Positioned", File(temporaryFolder.root, "positioned-checkpoint"), { null }, { _, _, _ -> })
        assertEquals(emptyList<Int>(), (result as PdfConversionResult.Completed).fallbackPageNumbers)
        ZipFile(output).use { zip ->
            fun content(path: String) = zip.getInputStream(zip.getEntry(path)).bufferedReader().use { it.readText() }
            assertTrue(content("EPUB/book.opf").contains("rendition:layout\">pre-paginated"))
            val body = content("EPUB/chapter-0002.xhtml")
            assertTrue(body.contains("id=\"pdf-page-2\" style=\"position:absolute;top:0;left:0;\""))
            assertTrue(body.contains("class=\"pdf-positioned-page\""))
            assertTrue(body.contains("font-family:sans-serif"))
            val visibleText = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(body.byteInputStream()).documentElement.textContent
            assertTrue(visibleText.contains("First chapter"))
            assertTrue(visibleText.contains("Right column"))
            assertTrue(visibleText.contains("Café — “hello”"))
            assertTrue(!body.contains("page-2.jpg"))
            assertTrue(zip.getEntry("EPUB/cover.jpg") != null)
            assertTrue(content("EPUB/book.opf").contains("properties=\"cover-image\""))
            assertTrue(zip.getEntry("EPUB/page-1.jpg") == null)
            assertTrue(zip.getEntry("EPUB/page-2.jpg") == null)
            assertTrue(zip.getEntry("EPUB/page-3.jpg") == null)
        }
        val imageOutput = File(temporaryFolder.root, "images.epub")
        engine.convert(input, imageOutput, "fixture", "Images", File(temporaryFolder.root, "images-checkpoint"), { null }, { _, _, _ -> })
        assertTrue(output.length() < imageOutput.length())
    }

    @Test
    fun positionedAutoPreservesRasterHeadingsAlongsideNativeBody() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val bodyText = "Native body text remains available for rebuilding this page."
        val input = createPdf(pageCount = 1) { document, pages ->
            drawLine(document, pages[0], bodyText, 610f)
            val heading = Bitmap.createBitmap(170, 36, Bitmap.Config.ARGB_8888)
            try {
                heading.eraseColor(android.graphics.Color.BLACK)
                val image = LosslessFactory.createFromImage(document, heading)
                PDPageContentStream(document, pages[0], PDPageContentStream.AppendMode.APPEND, true, true).use {
                    it.drawImage(image, 50f, 730f, 140f, 36f)
                    it.drawImage(image, 50f, 680f, 170f, 36f)
                }
            } finally { heading.recycle() }
            document.protect(StandardProtectionPolicy("owner", "", AccessPermission()).apply { encryptionKeyLength = 128 })
        }
        val engine = PdfReflowEngine(context)
        PDDocument.load(input).use { document ->
            assertTrue(engine.extractHybridWords(document, 1).joinToString(" ") { it.text }.contains(bodyText))
        }
        for (choice in listOf(PdfPositionedOverride.Auto, PdfPositionedOverride.Rebuild)) {
            val preview = engine.preview(input, 1, override = choice)
            try {
                assertEquals(choice == PdfPositionedOverride.Auto, preview.page.imageFallback)
                assertTrue(preview.page.lines.isNotEmpty())
            } finally { preview.imageFile.delete() }
            val output = File(temporaryFolder.root, "raster-heading-$choice.epub")
            val options = PdfPositionedOptions(ranges = listOf(PdfPositionedRange(1, 1, choice)))
            val result = engine.convert(input, output, "Fixture", "Positioned",
                File(temporaryFolder.root, "raster-heading-$choice-checkpoint"), { null }, { _, _, _ -> }, positionedOptions = options)
            assertEquals(if (choice == PdfPositionedOverride.Auto) listOf(1) else emptyList<Int>(),
                (result as PdfConversionResult.Completed).fallbackPageNumbers)
            ZipFile(output).use { zip ->
                assertEquals(choice == PdfPositionedOverride.Auto, zip.getEntry("EPUB/page-1.jpg") != null)
                val chapter = zip.getInputStream(zip.getEntry("EPUB/chapter-0001.xhtml")).bufferedReader().use { it.readText() }
                if (choice == PdfPositionedOverride.Auto) {
                    assertTrue(chapter.contains("page-1.jpg"))
                    assertTrue(chapter.contains("class=\"pdf-hybrid-page\""))
                    assertTrue(chapter.contains("class=\"pdf-hybrid-word\""))
                    assertTrue(chapter.contains("color:transparent"))
                    val text = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(chapter.byteInputStream()).documentElement.textContent
                    assertTrue(text.contains(bodyText))
                } else {
                    val text = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(chapter.byteInputStream()).documentElement.textContent
                    assertTrue(text.contains(bodyText))
                }
            }
        }
    }

    @Test
    fun positionedOverridesAndChapterMarkersControlPagesAndNavigation() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf(pageCount = 2) { document, pages ->
            drawLine(document, pages[0], "First page native content", 700f)
            drawLine(document, pages[1], "Second page native content", 700f)
            document.documentCatalog.documentOutline = PDDocumentOutline().apply {
                addLast(PDOutlineItem().apply { title = "Original bookmark"; destination = PDPageFitDestination().apply { page = pages[0] } })
            }
            document.protect(StandardProtectionPolicy("owner", "", AccessPermission()).apply { encryptionKeyLength = 128 })
        }
        val engine = PdfReflowEngine(context)
        val options = PdfPositionedOptions(
            ranges = listOf(PdfPositionedRange(1, 2, PdfPositionedOverride.KeepImage), PdfPositionedRange(1, 1, PdfPositionedOverride.Rebuild)),
            chapters = listOf(PdfPositionedChapter("Custom & chapter", 2)),
        )
        assertEquals(options, PdfPositionedOptionsCodec.decode(PdfPositionedOptionsCodec.encode(options)))
        assertEquals(emptyList<PdfPositionedChapter>(), PdfPositionedOptionsCodec.decode(PdfPositionedOptionsCodec.encode(PdfPositionedOptions(chapters = emptyList()))).chapters)
        val preview = engine.preview(input, 1, override = PdfPositionedOverride.Rebuild)
        try {
            assertTrue(!preview.page.imageFallback)
            assertEquals("Original bookmark", preview.outlines.single().title)
        } finally { preview.imageFile.delete() }
        val output = File(temporaryFolder.root, "overrides.epub")
        val result = engine.convert(input, output, "Fixture", "Positioned", File(temporaryFolder.root, "overrides-checkpoint"), { null }, { _, _, _ -> }, positionedOptions = options)
        assertEquals(listOf(2), (result as PdfConversionResult.Completed).fallbackPageNumbers)
        ZipFile(output).use { zip ->
            val nav = zip.getInputStream(zip.getEntry("EPUB/nav.xhtml")).bufferedReader().use { it.readText() }
            val opf = zip.getInputStream(zip.getEntry("EPUB/book.opf")).bufferedReader().use { it.readText() }
            assertTrue(nav.contains("chapter-0002.xhtml#pdf-page-2\">Custom &amp; chapter"))
            assertTrue(!nav.contains("Original bookmark"))
            assertEquals(2, Regex("<itemref ").findAll(opf).count())
            assertTrue(zip.getEntry("EPUB/page-1.jpg") == null)
            assertTrue(zip.getEntry("EPUB/page-2.jpg") != null)
        }
    }

    @Test
    fun autoUsesHybridWordsForUnsupportedGlyphs() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf(pageCount = 1) { document, pages ->
            drawLine(document, pages[0], "Price € five", 700f)
            PDPageContentStream(document, pages[0], PDPageContentStream.AppendMode.APPEND, true, true).use {
                it.addRect(20f, 20f, 100f, 100f)
                it.stroke()
            }
            document.protect(StandardProtectionPolicy("owner", "", AccessPermission()).apply { encryptionKeyLength = 128 })
        }
        val engine = PdfReflowEngine(context)
        val hybrid = PDDocument.load(input).use { document ->
            assertTrue(engine.extractPositionedGlyphs(document, 1).isEmpty())
            engine.extractHybridWords(document, 1)
        }
        val preview = engine.preview(input, 1, override = PdfPositionedOverride.Auto)
        try {
            assertEquals("Page will be rebuilt from native text", preview.diagnostic)
            assertEquals(hybrid.map { it.text + " " }, preview.page.lines.map { it.text })
            assertEquals(hybrid.first().y, preview.page.lines.first().y - preview.page.lines.first().fontSize * 0.8f, 0.001f)
            val output = File(temporaryFolder.root, "rebuilt.epub")
            engine.convert(input, output, "Fixture", "Positioned", File(temporaryFolder.root, "rebuilt-checkpoint"), { null }, { _, _, _ -> })
            ZipFile(output).use { zip ->
                assertTrue(zip.getEntry("EPUB/page-1.jpg") == null)
                assertTrue(zip.getEntry("EPUB/cover.jpg") != null)
                val body = zip.getInputStream(zip.getEntry("EPUB/chapter-0001.xhtml")).bufferedReader().use { it.readText() }
                assertTrue(DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(body.byteInputStream()).documentElement.textContent.contains("Price € five"))
                assertTrue(body.contains("font-size:${hybrid.first().fontSize}px"))
            }
        } finally { preview.imageFile.delete() }
    }

    @Test
    fun thumbnailRespectsBoundsAndPassword() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf(pageCount = 1) { document, pages ->
            drawLine(document, pages[0], "Thumbnail", 700f)
            document.protect(StandardProtectionPolicy("owner", "secret", AccessPermission()).apply { encryptionKeyLength = 128 })
        }
        val engine = PdfReflowEngine(context)
        val failure = runCatching { engine.thumbnail(input, 1, "wrong") }.exceptionOrNull()
        assertEquals(PDF_PASSWORD_ERROR, failure?.message)
        val bitmap = engine.thumbnail(input, 1, "secret")
        try {
            assertTrue(bitmap.width in 1..240)
            assertTrue(bitmap.height in 1..320)
        } finally { bitmap.recycle() }
    }

    @Test
    fun positionedRejectsBlankPages() {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf(pageCount = 2) { document, pages ->
            PDPageContentStream(document, pages[0]).use { stream ->
                stream.beginText()
                stream.setFont(PDType1Font.HELVETICA, 12f)
                stream.setRenderingMode(com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode.NEITHER)
                stream.newLineAtOffset(50f, 700f)
                stream.showText("Invisible OCR")
                stream.endText()
            }
        }
        PDDocument.load(input).use { document ->
            val engine = PdfReflowEngine(context)
            assertTrue(engine.extractPositionedGlyphs(document, 2).isEmpty())
        }
    }

    @Test
    fun hybridWordsRetainGeometryAndCheckpointedMarkup() {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf(pageCount = 1) { document, pages ->
            drawLine(document, pages[0], "Hello hybrid world", 710f)
        }
        val engine = PdfReflowEngine(context)
        val words = PDDocument.load(input).use { engine.extractHybridWords(it, 1) }
        assertEquals(listOf("Hello", "hybrid", "world"), words.map { it.text })
        assertTrue(words.zipWithNext().all { (a, b) -> a.x < b.x })
        val directory = File(temporaryFolder.root, "hybrid-checkpoint")
        val store = PdfEpubCheckpointStore(directory, "a".repeat(64), "Hybrid", 1)
        val image = File(directory, "image.tmp").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        store.commitPage(PdfPageRecord(1, 612f, 792f, words, false, true), image)
        val resumed = PdfEpubCheckpointStore(directory, "a".repeat(64), "Hybrid", 1).readPage(1)
        val html = engine.hybridPageHtml(resumed, 1)
        assertTrue(html.contains("class=\"pdf-hybrid-page\" data-width=\"612\" data-height=\"792\""))
        assertTrue(html.contains("page-1.jpg"))
        assertTrue(html.contains("color:transparent"))
        assertTrue(html.contains("class=\"pdf-hybrid-word\""))
        assertTrue(html.contains("max-width:none;max-height:none"))
        assertTrue(html.indexOf(">Hello</span>") < html.indexOf(">hybrid</span>"))
        assertTrue(html.contains("</span> <span"))
        assertTrue(html.contains("width:612px;height:792px"))
        val fractional = engine.hybridPageHtml(resumed.copy(width = 611.6f, height = 791.6f,
            lines = listOf(PdfTextLine("word", 61.16f, 79.16f, 30f, 10f))), 1)
        assertTrue(fractional.contains("left:10.0000%;top:10.0000%"))
        assertTrue(fractional.contains("font-size:${10f * 792 / 791.6f}px"))
        val blank = engine.hybridPageHtml(resumed.copy(lines = emptyList()), 1)
        assertTrue(blank.contains("page-1.jpg"))
        assertTrue(!blank.contains("<span"))
    }

    @Test
    fun hybridConversionResumesAndPackagesEveryPageWithSearchableWords() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf(pageCount = 2) { document, pages ->
            drawLine(document, pages[0], "First searchable page", 710f)
            drawLine(document, pages[1], "Second searchable page", 710f)
            // An empty user password exercises the PDFBox renderer under Robolectric,
            // whose platform PdfRenderer cannot detach Android file descriptors on the JVM.
            document.protect(StandardProtectionPolicy("owner-password", "", AccessPermission()).apply {
                encryptionKeyLength = 128
            })
        }
        val engine = PdfReflowEngine(context)
        val output = File(temporaryFolder.root, "hybrid.epub")
        val checkpoints = File(temporaryFolder.root, "hybrid-resume")
        var savedFirstPage = false
        val paused = engine.convert(input, output, "Hybrid fixture", "Hybrid", checkpoints,
            { if (savedFirstPage) PdfConversionStop.Pause else null },
            { stage, completed, _ ->
                if (stage == PdfConversionStage.Extracting && completed == 1) savedFirstPage = true
            })
        assertTrue(paused is PdfConversionResult.Paused)
        val result = engine.convert(input, output, "Hybrid fixture", "Hybrid", checkpoints, { null }, { _, _, _ -> })
        assertTrue(result is PdfConversionResult.Completed)
        assertTrue((result as PdfConversionResult.Completed).fallbackPageNumbers.isEmpty())
        ZipFile(output).use { zip ->
            fun content(path: String) = zip.getInputStream(zip.getEntry(path)).bufferedReader().use { it.readText() }
            val opf = content("EPUB/book.opf")
            assertTrue(opf.contains("<meta property=\"rendition:layout\">pre-paginated</meta>"))
            val nav = content("EPUB/nav.xhtml")
            assertTrue(nav.contains("chapter-0001.xhtml"))
            assertTrue(nav.contains("chapter-0002.xhtml"))
            listOf("First", "Second").forEachIndexed { index, firstWord ->
                val number = index + 1
                assertTrue(zip.getEntry("EPUB/page-$number.jpg") != null)
                val chapter = content("EPUB/chapter-${number.toString().padStart(4, '0')}.xhtml")
                assertTrue(chapter.contains("class=\"pdf-hybrid-page\""))
                assertTrue(chapter.contains("id=\"pdf-page-$number\" style=\"position:absolute;top:0;left:0;\""))
                assertTrue(chapter.contains(".pdf-hybrid-word::selection"))
                assertTrue(chapter.contains("background: rgba(80, 140, 255, 0.3)"))
                assertTrue(chapter.contains("src=\"page-$number.jpg\""))
                assertTrue(chapter.contains(">$firstWord</span>"))
                assertTrue(chapter.contains(">searchable</span>"))
                assertTrue(chapter.contains("color:transparent"))
                DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(chapter.byteInputStream())
            }
        }
    }

    @Test
    fun reflowsAcrossPageBoundaryWithoutDuplicateWordsAndWritesWorkingNav() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf(pageCount = 4) { document, pages ->
            drawLine(document, pages[0], "Chapter One", 746f, size = 20f)
            drawLine(document, pages[0], "This paragraph continues across", 710f)
            drawLine(document, pages[0], "the page boundary and", 694f)
            drawLine(document, pages[1], "finishes cleanly.", 710f)
            drawLine(document, pages[1], "Additional digital content keeps this page text rich.", 694f)
            drawLine(document, pages[2], "Third page contains enough ordinary text to stay on the text path.", 710f)
            drawLine(document, pages[3], "Fourth page contains enough ordinary text to stay on the text path.", 710f)
            pages.forEachIndexed { index, page ->
                drawLine(document, page, "RUNNING HEADER ${index + 1}", 780f, size = 8f)
                drawLine(document, page, "Page ${index + 1}", 12f, size = 8f)
            }
        }
        val output = File(temporaryFolder.root, "reflow.epub")
        val checkpoints = File(temporaryFolder.root, "checkpoint")

        val result = PdfReflowEngine(context).convert(input, output, "Fallback title", "Text", checkpoints, { null }, { _, _, _ -> })

        assertTrue(result is PdfConversionResult.Completed)
        assertTrue((result as PdfConversionResult.Completed).fallbackPageNumbers.isEmpty())
        ZipFile(output).use { zip ->
            val mime = zip.entries().nextElement()
            assertEquals("mimetype", mime.name)
            assertEquals(ZipEntry.STORED, mime.method)
            assertEquals("application/epub+zip", zip.getInputStream(mime).bufferedReader().use { it.readText() })
            val parser = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            zip.entries().asSequence().filter { it.name.endsWith(".xml") || it.name.endsWith(".opf") || it.name.endsWith(".xhtml") }.forEach { entry ->
                zip.getInputStream(entry).use { parser.parse(it) }
            }
            val chapter = zip.getInputStream(zip.getEntry("EPUB/chapter-0001.xhtml")).bufferedReader().use { it.readText() }
            val textOnly = chapter.replace(Regex("<[^>]+>"), "")
            assertTrue(textOnly.contains("This paragraph continues across the page boundary and finishes cleanly."))
            assertEquals(1, "This paragraph continues across".toRegex().findAll(textOnly).count())
            assertTrue(chapter.indexOf("pdf-page-1") < chapter.indexOf("pdf-page-2"))
            assertTrue(chapter.indexOf("pdf-page-2") < chapter.indexOf("finishes cleanly."))
            assertTrue(!chapter.contains("RUNNING HEADER"))
            assertTrue(!chapter.contains("Page 1"))
            val nav = zip.getInputStream(zip.getEntry("EPUB/nav.xhtml")).bufferedReader().use { it.readText() }
            assertTrue(nav.contains("href=\"chapter-0001.xhtml\""))
            assertTrue(nav.contains("Chapter One"))
            assertTrue(zip.getEntry("EPUB/book.opf") != null)
        }
    }

    @Test
    fun preservesMixedFontEmphasisWithinOneLine() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf(pageCount = 1) { document, pages ->
            PDPageContentStream(document, pages[0]).use { stream ->
                stream.beginText()
                stream.newLineAtOffset(50f, 700f)
                stream.setFont(PDType1Font.HELVETICA, 11f)
                stream.showText("Normal words ")
                stream.setFont(PDType1Font.HELVETICA_BOLD, 11f)
                stream.showText("bold phrase")
                stream.setFont(PDType1Font.HELVETICA_OBLIQUE, 11f)
                stream.showText(" italic phrase")
                stream.setFont(PDType1Font.HELVETICA, 11f)
                stream.showText(" and enough text to avoid OCR.")
                stream.endText()
            }
        }
        val output = File(temporaryFolder.root, "emphasis.epub")
        PdfReflowEngine(context).convert(input, output, "Fixture", "Text", File(temporaryFolder.root, "emphasis-checkpoint"), { null }, { _, _, _ -> })
        ZipFile(output).use { zip ->
            val chapter = zip.getInputStream(zip.getEntry("EPUB/chapter-0001.xhtml")).bufferedReader().use { it.readText() }
            val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(chapter.byteInputStream())
            assertTrue(document.getElementsByTagName("strong").length > 0)
            assertTrue(document.getElementsByTagName("em").length > 0)
            assertTrue(document.documentElement.textContent.contains("Normal words bold phrase italic phrase"))
        }
    }

    @Test
    fun resolvesDirectAndGoToBookmarksIntoChapterNavigation() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf { document, pages ->
            drawLine(document, pages[0], "Direct destination content with enough words to avoid OCR.", 700f)
            drawLine(document, pages[1], "GoTo destination content with enough words to avoid OCR.", 700f)
            val outline = PDDocumentOutline()
            document.documentCatalog.documentOutline = outline
            val direct = PDOutlineItem().apply {
                title = "Direct bookmark"
                destination = PDPageFitDestination().apply { page = pages[0] }
            }
            val goTo = PDOutlineItem().apply {
                title = "GoTo bookmark"
                action = PDActionGoTo().apply { destination = PDPageFitDestination().apply { page = pages[1] } }
            }
            outline.addLast(direct)
            outline.addLast(goTo)
        }
        val output = File(temporaryFolder.root, "outline.epub")
        val result = PdfReflowEngine(context).convert(
            input, output, "Outline fixture", "Text", File(temporaryFolder.root, "outline-checkpoint"), { null }, { _, _, _ -> },
        )
        assertTrue(result is PdfConversionResult.Completed)

        ZipFile(output).use { zip ->
            val nav = zip.getInputStream(zip.getEntry("EPUB/nav.xhtml")).bufferedReader().use { it.readText() }
            assertTrue(nav.contains("Direct bookmark"))
            assertTrue(nav.contains("GoTo bookmark"))
            assertTrue(nav.contains("chapter-0001.xhtml#pdf-page-1"))
            assertTrue(nav.contains("chapter-0002.xhtml#pdf-page-2"))
        }
    }

    @Test
    fun navigationListsUnbookmarkedSectionsBeforeLaterBookmarks() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf { document, pages ->
            drawLine(document, pages[0], "First page has enough ordinary text for the text extraction path.", 700f)
            drawLine(document, pages[1], "Second page has enough ordinary text for the text extraction path.", 700f)
            val outline = PDDocumentOutline()
            document.documentCatalog.documentOutline = outline
            outline.addLast(PDOutlineItem().apply {
                title = "Second & final"
                destination = PDPageFitDestination().apply { page = pages[1] }
            })
        }
        val output = File(temporaryFolder.root, "ordered-nav.epub")
        PdfReflowEngine(context).convert(input, output, "Fallback", "Text", File(temporaryFolder.root, "ordered-nav"), { null }, { _, _, _ -> })
        ZipFile(output).use { zip ->
            val nav = zip.getInputStream(zip.getEntry("EPUB/nav.xhtml")).bufferedReader().use { it.readText() }
            assertTrue(nav.indexOf("chapter-0001.xhtml") < nav.indexOf("chapter-0002.xhtml#pdf-page-2"))
            assertTrue(nav.contains("Second &amp; final"))
            val second = zip.getInputStream(zip.getEntry("EPUB/chapter-0002.xhtml")).bufferedReader().use { it.readText() }
            assertTrue(second.contains("id=\"pdf-page-2\""))
        }
    }

    @Test
    fun extractsHorizontalColumnGapsFromGeneratedTwoColumnPdf() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf(pageCount = 1) { document, pages ->
            repeat(8) { row ->
                val y = 730f - row * 18f
                drawLine(document, pages[0], "Left column line ${row + 1} has readable text.", y, x = 45f)
                drawLine(document, pages[0], "Right column line ${row + 1} has separate text.", y, x = 335f)
            }
        }
        PDDocument.load(input).use { document ->
            val lines = PdfReflowEngine(context).extractPage(document, 1)
            assertTrue("Extracted line geometry should expose the column gutter", PdfReflowRules.looksMultiColumn(lines, 612f))
        }
    }

    @Test
    fun encryptedPdfWithEmptyPasswordAndExtractionPermissionSupportsTextAndImages() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createEncryptedPdf(userPassword = "", allowExtraction = true)
        val engine = PdfReflowEngine(context)

        val textOutput = File(temporaryFolder.root, "encrypted-text.epub")
        val textResult = engine.convert(
            input, textOutput, "Encrypted fixture", "Text", File(temporaryFolder.root, "encrypted-text-checkpoint"), { null }, { _, _, _ -> },
        )
        assertTrue(textResult is PdfConversionResult.Completed)
        ZipFile(textOutput).use { zip ->
            val chapter = zip.getInputStream(zip.getEntry("EPUB/chapter-0001.xhtml")).bufferedReader().use { it.readText() }
            assertTrue(chapter.contains("Encrypted text extraction is allowed and should remain readable."))
        }

        val imageOutput = File(temporaryFolder.root, "encrypted-images.epub")
        val imageResult = engine.convert(
            input, imageOutput, "Encrypted fixture", "Images", File(temporaryFolder.root, "encrypted-images-checkpoint"), { null }, { _, _, _ -> },
        )
        assertTrue(imageResult is PdfConversionResult.Completed)
        assertEquals(listOf(1), (imageResult as PdfConversionResult.Completed).fallbackPageNumbers)
        ZipFile(imageOutput).use { zip ->
            assertTrue(zip.getEntry("EPUB/page-1.jpg") != null)
            val chapter = zip.getInputStream(zip.getEntry("EPUB/chapter-0001.xhtml")).bufferedReader().use { it.readText() }
            val opf = zip.getInputStream(zip.getEntry("EPUB/book.opf")).bufferedReader().use { it.readText() }
            assertTrue(chapter.contains("name=\"viewport\""))
            assertTrue(!chapter.contains("<h1>"))
            assertTrue(chapter.contains("width:100%;height:100%;object-fit:contain"))
            assertTrue(chapter.contains("width:612px;height:792px"))
            assertTrue(!chapter.contains("position:absolute"))
            assertTrue(opf.contains("<meta property=\"rendition:layout\">pre-paginated</meta>"))
        }
    }

    @Test
    fun encryptedPdfWithoutExtractionOrPrintPermissionSupportsTextAndImages() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createEncryptedPdf(userPassword = "", allowExtraction = false, allowPrinting = false)
        val engine = PdfReflowEngine(context)
        val textOutput = File(temporaryFolder.root, "restricted-text.epub")
        val textResult = engine.convert(input, textOutput, "Restricted", "Text",
            File(temporaryFolder.root, "restricted-text-checkpoint"), { null }, { _, _, _ -> })
        assertTrue(textResult is PdfConversionResult.Completed)
        ZipFile(textOutput).use { zip ->
            val chapter = zip.getInputStream(zip.getEntry("EPUB/chapter-0001.xhtml")).bufferedReader().use { it.readText() }
            assertTrue(chapter.contains("Encrypted text extraction is allowed and should remain readable."))
        }
        val imageOutput = File(temporaryFolder.root, "restricted-images.epub")
        val imageResult = engine.convert(input, imageOutput, "Restricted", "Images",
            File(temporaryFolder.root, "restricted-images-checkpoint"), { null }, { _, _, _ -> })
        assertTrue(imageResult is PdfConversionResult.Completed)
        ZipFile(imageOutput).use { zip ->
            assertTrue(zip.getEntry("EPUB/page-1.jpg") != null)
        }
    }

    @Test
    fun printableButExtractionRestrictedPdfSupportsTextAndImages() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createEncryptedPdf(userPassword = "", allowExtraction = false, allowPrinting = true)
        val engine = PdfReflowEngine(context)
        val textOutput = File(temporaryFolder.root, "printable-text.epub")
        val textResult = engine.convert(input, textOutput, "Restricted", "Text",
            File(temporaryFolder.root, "printable-text-checkpoint"), { null }, { _, _, _ -> })
        assertTrue(textResult is PdfConversionResult.Completed)
        ZipFile(textOutput).use { zip ->
            val chapter = zip.getInputStream(zip.getEntry("EPUB/chapter-0001.xhtml")).bufferedReader().use { it.readText() }
            assertTrue(chapter.contains("Encrypted text extraction is allowed and should remain readable."))
        }
        val output = File(temporaryFolder.root, "printable.epub")
        val result = engine.convert(input, output, "Restricted", "Images",
            File(temporaryFolder.root, "printable-checkpoint"), { null }, { _, _, _ -> })
        assertTrue(result is PdfConversionResult.Completed)
        ZipFile(output).use { zip ->
            assertTrue(zip.getEntry("EPUB/page-1.jpg") != null)
            val chapter = zip.getInputStream(zip.getEntry("EPUB/chapter-0001.xhtml")).bufferedReader().use { it.readText() }
            assertTrue(!chapter.contains("Encrypted text extraction"))
        }
    }

    @Test
    fun stalePasswordDoesNotPreventOpeningEmptyPasswordPdf() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createEncryptedPdf(userPassword = "", allowExtraction = true)
        val result = PdfReflowEngine(context).convert(input, File(temporaryFolder.root, "stale.epub"), "Open", "Text",
            File(temporaryFolder.root, "stale-checkpoint"), { null }, { _, _, _ -> }, password = "wrong")
        assertTrue(result is PdfConversionResult.Completed)
    }

    @Test
    fun rendererFallsBackAfterPlatformSecurityFailure() {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        var closed = false
        val platform = object : PdfReflowEngine.PdfPageRendererHandle {
            override fun render(number: Int, maxWidth: Int, maxHeight: Int): Bitmap = throw SecurityException("password")
            override fun close() { closed = true }
        }
        val fallback = object : PdfReflowEngine.PdfPageRendererHandle {
            override fun render(number: Int, maxWidth: Int, maxHeight: Int): Bitmap = bitmap
            override fun close() = Unit
        }
        PdfReflowEngine.FallbackRendererHandle(fallback) { platform }.use { renderer ->
            assertTrue(renderer.render(1, 1, 1) === bitmap)
            assertTrue(renderer.render(1, 1, 1) === bitmap)
            assertTrue(closed)
        }
        bitmap.recycle()
    }

    @Test
    fun originalPagesPreserveContentsAndBookmarkOrder() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createPdf(pageCount = 3) { document, pages ->
            drawLine(document, pages[0], "Contents: Chapter One on page 2", 700f)
            drawLine(document, pages[1], "Chapter One", 700f)
            drawLine(document, pages[2], "Last page", 700f)
            document.documentCatalog.documentOutline = PDDocumentOutline().apply {
                addLast(PDOutlineItem().apply {
                    title = "Chapter One"
                    destination = PDPageFitDestination().apply { page = pages[1] }
                })
            }
        }
        val protectedInput = File(temporaryFolder.root, "original-owner-protected.pdf")
        PDDocument.load(input).use { document ->
            document.protect(StandardProtectionPolicy("owner-password", "", AccessPermission()).apply { encryptionKeyLength = 128 })
            document.save(protectedInput)
        }
        val output = File(temporaryFolder.root, "original.epub")
        val result = PdfReflowEngine(context).convert(protectedInput, output, "Original", "Images",
            File(temporaryFolder.root, "original-checkpoint"), { null }, { _, _, _ -> })
        assertEquals(listOf(1, 2, 3), (result as PdfConversionResult.Completed).fallbackPageNumbers)
        ZipFile(output).use { zip ->
            val opf = zip.getInputStream(zip.getEntry("EPUB/book.opf")).bufferedReader().use { it.readText() }
            assertEquals(3, Regex("<itemref ").findAll(opf).count())
            assertTrue(opf.indexOf("idref=\"chapter1\"") < opf.indexOf("idref=\"chapter2\""))
            assertTrue(opf.indexOf("idref=\"chapter2\"") < opf.indexOf("idref=\"chapter3\""))
            for (page in 1..3) {
                assertTrue(zip.getEntry("EPUB/page-$page.jpg") != null)
                val chapter = zip.getInputStream(zip.getEntry("EPUB/chapter-000$page.xhtml")).bufferedReader().use { it.readText() }
                assertTrue(chapter.contains("src=\"page-$page.jpg\""))
                assertTrue(chapter.contains("id=\"pdf-page-$page\""))
            }
            val nav = zip.getInputStream(zip.getEntry("EPUB/nav.xhtml")).bufferedReader().use { it.readText() }
            assertTrue(nav.contains("href=\"chapter-0002.xhtml#pdf-page-2\">Chapter One"))
        }
    }

    @Test
    fun lowQualityPrintPermissionSupportsImageConversion() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createEncryptedPdf(userPassword = "", allowExtraction = false, allowPrinting = true, allowFaithfulPrinting = false)
        val output = File(temporaryFolder.root, "low-quality.epub")
        val result = PdfReflowEngine(context).convert(input, output, "Restricted", "Images",
            File(temporaryFolder.root, "low-quality-checkpoint"), { null }, { _, _, _ -> })
        assertTrue(result is PdfConversionResult.Completed)
        ZipFile(output).use { zip ->
            assertTrue(zip.getEntry("EPUB/page-1.jpg") != null)
        }
    }

    @Test
    fun encryptedPdfWithNonEmptyPasswordReportsThatPasswordIsRequired() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createEncryptedPdf(userPassword = "secret", allowExtraction = true)
        val message = try {
            PdfReflowEngine(context).convert(
                input, File(temporaryFolder.root, "locked.epub"), "Locked", "Text",
                File(temporaryFolder.root, "locked-checkpoint"), { null }, { _, _, _ -> },
            )
            error("A password-protected PDF should not open with an empty password")
        } catch (failure: IllegalStateException) {
            failure.message.orEmpty()
        }
        assertTrue(message.contains("password is missing or incorrect"))
    }

    @Test
    fun encryptedPdfOpensWithSuppliedPassword() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        PDFBoxResourceLoader.init(context)
        val input = createEncryptedPdf(userPassword = "secret", allowExtraction = true)
        val output = File(temporaryFolder.root, "password.epub")
        val result = PdfReflowEngine(context).convert(
            input, output, "Locked", "Text", File(temporaryFolder.root, "password-checkpoint"),
            { null }, { _, _, _ -> }, password = "secret",
        )
        assertTrue(result is PdfConversionResult.Completed)
        ZipFile(output).use { zip ->
            val chapter = zip.getInputStream(zip.getEntry("EPUB/chapter-0001.xhtml")).bufferedReader().use { it.readText() }
            assertTrue(chapter.contains("Encrypted text extraction is allowed"))
        }
    }

    private fun createPdf(
        pageCount: Int = 2,
        fill: (PDDocument, List<PDPage>) -> Unit,
    ): File {
        val file = File(temporaryFolder.root, "fixture-${System.nanoTime()}.pdf")
        PDDocument().use { document ->
            val pages = List(pageCount) { PDPage(PDRectangle.LETTER).also(document::addPage) }
            document.documentInformation.title = "Fixture title"
            document.documentInformation.author = "Fixture author"
            fill(document, pages)
            document.save(file)
        }
        return file
    }

    private fun createEncryptedPdf(userPassword: String, allowExtraction: Boolean, allowPrinting: Boolean = true, allowFaithfulPrinting: Boolean = allowPrinting): File {
        val file = File(temporaryFolder.root, "encrypted-${System.nanoTime()}.pdf")
        PDDocument().use { document ->
            val page = PDPage(PDRectangle.LETTER).also(document::addPage)
            drawLine(document, page, "Encrypted text extraction is allowed and should remain readable.", 700f)
            val permission = AccessPermission().apply {
                setCanExtractContent(allowExtraction)
                setCanPrint(allowPrinting)
                setCanPrintFaithful(allowFaithfulPrinting)
            }
            val protection = StandardProtectionPolicy("owner-password", userPassword, permission).apply { encryptionKeyLength = 128 }
            document.protect(protection)
            document.save(file)
        }
        return file
    }

    private fun drawLine(document: PDDocument, page: PDPage, text: String, y: Float, x: Float = 50f, size: Float = 11f) {
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.beginText()
            stream.setFont(PDType1Font.HELVETICA, size)
            stream.newLineAtOffset(x, y)
            stream.showText(text)
            stream.endText()
        }
    }
}
