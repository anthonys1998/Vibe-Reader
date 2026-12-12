package com.paperlight.reader.data.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.contentstream.operator.color.*
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.rendering.ImageType
import com.tom_roush.pdfbox.rendering.PDFRenderer as PdfBoxRenderer
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.Collections
import java.util.IdentityHashMap
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal const val PDF_PASSWORD_ERROR = "The PDF password is missing or incorrect. Retry with the correct password."

/** Independent offline PDF extraction, OCR, reflow and EPUB packaging pipeline. */
internal class PdfReflowEngine(private val context: Context) {
    companion object {
        private const val MAX_SOURCE_BYTES = 256L * 1024L * 1024L
        private const val MAX_EPUB_BYTES = 512L * 1024L * 1024L
        private const val MAX_OCR_WIDTH = 2200
        private const val MAX_OCR_HEIGHT = 3000
        private const val MAX_IMAGE_WIDTH = 1800
        private const val MAX_IMAGE_HEIGHT = 2700
        private const val MIN_TEXT_CHARS = 35
        private const val CONTAINER_XML = "<container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\" version=\"1.0\"><rootfiles><rootfile full-path=\"EPUB/book.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>"
    }

    suspend fun convert(
        inputSnapshot: File,
        output: File,
        fallbackTitle: String,
        mode: String,
        checkpointDirectory: File,
        shouldStop: suspend () -> PdfConversionStop?,
        onCheckpointProgress: suspend (PdfConversionStage, Int, Int) -> Unit,
        password: String = "",
        positionedOptions: PdfPositionedOptions = PdfPositionedOptions(),
    ): PdfConversionResult = withContext(Dispatchers.IO) {
        require(inputSnapshot.isFile && inputSnapshot.length() > 0L) { "The PDF snapshot is missing or empty." }
        require(inputSnapshot.length() <= MAX_SOURCE_BYTES) { "This PDF is larger than the supported 256 MiB snapshot limit." }
        require(mode == "Text" || mode == "Images" || mode == "Hybrid" || mode == "Positioned") { "Unsupported PDF conversion mode." }
        val inputHash = sha256Pdf(inputSnapshot)
        currentCoroutineContext().ensureActive()
        onCheckpointProgress(PdfConversionStage.SnapshotValidation, 0, 0)
        PDFBoxResourceLoader.init(context.applicationContext)
        val pdf = loadDocument(inputSnapshot, password)
        pdf.use { document ->
            val totalPages = document.numberOfPages
            require(totalPages > 0) { "This PDF has no pages." }
            if (mode == "Positioned") {
                require(positionedOptions.ranges.all { it.startPage in 1..totalPages && it.endPage in it.startPage..totalPages }) { "A page range is outside the PDF." }
                require(positionedOptions.chapters?.all { it.startPage in 1..totalPages && it.title.isNotBlank() } != false) { "A chapter title or start page is invalid." }
            }
            val identity = if (mode == "Positioned") positionedOptions.ranges.joinToString(";") { "${it.startPage},${it.endPage},${it.override.name}" } else ""
            val checkpoint = PdfEpubCheckpointStore(checkpointDirectory, inputHash, mode, totalPages, identity) { number, version ->
                val choice = positionedOverride(positionedOptions, number)
                mode == "Positioned" && (choice == PdfPositionedOverride.Auto || (version < 5 && choice == PdfPositionedOverride.Rebuild))
            }
            val title = fallbackTitle
            val author = document.documentInformation.author?.trim().orEmpty()
            val language = document.documentCatalog.language?.trim()?.takeIf {
                it.matches(Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*"))
            } ?: "und"
            val outlines = if (mode == "Positioned" && positionedOptions.chapters != null) positionedOptions.chapters.map { PdfOutlineEntry(it.startPage, it.title.trim(), 0) } else extractOutlines(document).filter { it.pageNumber in 1..totalPages }
            var rendererHandle: PdfPageRendererHandle? = null
            var recognizer: com.google.mlkit.vision.text.TextRecognizer? = null
            fun renderer(): PdfPageRendererHandle = rendererHandle ?: if (document.isEncrypted) {
                PdfBoxRendererHandle(document)
            } else {
                FallbackRendererHandle(inputSnapshot, document)
            }.also { rendererHandle = it }
            try {
                for (number in 1..totalPages) {
                        currentCoroutineContext().ensureActive()
                        val alreadyCheckpointed = checkpoint.hasPage(number)
                        if (!alreadyCheckpointed) {
                            requestedStop(shouldStop)?.let { return@withContext stopResult(it, inputHash) }
                            val page = document.getPage(number - 1)
                            val crop = page.cropBox
                            val rotated = page.rotation % 180 != 0
                            val width = (if (rotated) crop.height else crop.width).coerceAtLeast(1f)
                            val height = (if (rotated) crop.width else crop.height).coerceAtLeast(1f)
                            val positioned = if (mode == "Positioned") positionedCandidate(document, number, positionedOverride(positionedOptions, number), width, height) {
                                val active = recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { recognizer = it }
                                recognizePage(renderer(), number, width, height, active, true)
                            } else null
                            var lines = positioned?.first ?: when (mode) { "Text" -> extractPage(document, number); "Hybrid" -> if (page.rotation % 360 == 0) extractHybridWords(document, number) else emptyList(); else -> emptyList() }
                            var usedOcr = positioned?.second == true
                            if (mode == "Positioned" && positionedOverride(positionedOptions, number) == PdfPositionedOverride.Rebuild && lines.isEmpty()) {
                                error("PDF page $number could not be rebuilt: no usable native or OCR text.")
                            }
                            if ((mode == "Text" && lines.sumOf { it.text.length } < MIN_TEXT_CHARS) || (mode == "Hybrid" && lines.isEmpty())) {
                                val recognized = try {
                                    val activeRecognizer = recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { recognizer = it }
                                    recognizePage(renderer(), number, width, height, activeRecognizer, mode == "Hybrid")
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    emptyList()
                                }
                                if (recognized.isNotEmpty()) {
                                    lines = recognized
                                    usedOcr = true
                                }
                            }
                            val multiColumn = mode == "Text" && PdfReflowRules.looksMultiColumn(lines, width)
                            val hasRasterImages = mode == "Text" && !usedOcr && lines.sumOf { it.text.length } >= MIN_TEXT_CHARS && hasRasterImage(page)
                            val mixedPositioned = mode == "Positioned" && positionedOverride(positionedOptions, number) == PdfPositionedOverride.Auto &&
                                lines.any { it.text.isNotBlank() } && !usedOcr && hasSignificantPaintedImage(document, number, width, height)
                            if (mixedPositioned) lines = mixedPositionedWords(document, number, lines)
                            val needsImage = mode == "Images" || mode == "Hybrid" || lines.isEmpty() || multiColumn || hasRasterImages || mixedPositioned
                            currentCoroutineContext().ensureActive()
                            val tempImage = if (needsImage) renderPageToTemp(renderer(), number, checkpointDirectory) else null
                            try {
                                currentCoroutineContext().ensureActive()
                                checkpoint.commitPage(
                                    PdfPageRecord(
                                        number = number,
                                        width = width,
                                        height = height,
                                        lines = lines,
                                        usedOcr = usedOcr,
                                        imageFallback = needsImage,
                                    ),
                                    tempImage,
                                )
                            } finally {
                                tempImage?.delete()
                            }
                        }
                        val record = checkpoint.readPage(number)
                        if (!alreadyCheckpointed) {
                            onCheckpointProgress(if (record.usedOcr) PdfConversionStage.OCR else PdfConversionStage.Extracting, number, totalPages)
                        }
                        requestedStop(shouldStop)?.let { return@withContext stopResult(it, inputHash) }
                }
            } finally {
                recognizer?.close()
                rendererHandle?.close()
            }

            val repeatedEdges = PdfReflowRules.repeatedEdgeKeys((1..totalPages).asSequence().map(checkpoint::readPage))
            val pageHeadings = findPageHeadings(checkpoint, totalPages, repeatedEdges, mode)
            val fallbackPages = if (mode == "Hybrid") emptyList() else (1..totalPages).filter { checkpoint.readPage(it).imageFallback }
            writeDiagnostics(checkpointDirectory, fallbackPages, repeatedEdges.size)
            onCheckpointProgress(PdfConversionStage.Reflow, totalPages, totalPages)
            requestedStop(shouldStop)?.let { return@withContext stopResult(it, inputHash) }
            onCheckpointProgress(PdfConversionStage.Packaging, 0, totalPages)
            requestedStop(shouldStop)?.let { return@withContext stopResult(it, inputHash) }
            val firstPage = checkpoint.readPage(1)
            val coverImage = if (!firstPage.imageFallback || firstPage.imageFile == null) {
                PdfBoxRendererHandle(document).use { renderPageToTemp(it, 1, checkpointDirectory) }
            } else null
            val completed = try { packageEpub(
                checkpoint = checkpoint,
                coverImage = coverImage,
                totalPages = totalPages,
                title = title,
                author = author,
                language = language,
                mode = mode,
                outlines = outlines,
                outlinesOnly = mode == "Positioned" && (positionedOptions.chapters != null || outlines.isNotEmpty()),
                pageHeadings = pageHeadings,
                repeatedEdges = repeatedEdges,
                output = output,
                shouldStop = shouldStop,
            ) } finally { coverImage?.delete() }
            when (completed) {
                PdfConversionStop.Pause -> PdfConversionResult.Paused(inputHash)
                PdfConversionStop.Cancel -> PdfConversionResult.Cancelled(inputHash)
                PdfConversionStop.Continue -> {
                    onCheckpointProgress(PdfConversionStage.Complete, totalPages, totalPages)
                    PdfConversionResult.Completed(title, author, inputHash, fallbackPages)
                }
            }
        }
    }

    private fun loadDocument(input: File, password: String): PDDocument {
        fun load(credential: String) = PDDocument.load(input, credential, MemoryUsageSetting.setupTempFileOnly().setTempDir(context.cacheDir))
        return try { load(password) } catch (_: InvalidPasswordException) {
            if (password.isEmpty()) error(PDF_PASSWORD_ERROR)
            try { load("") } catch (_: InvalidPasswordException) { error(PDF_PASSWORD_ERROR) }
        }
    }

    internal fun positionedOverride(options: PdfPositionedOptions, number: Int): PdfPositionedOverride =
        options.ranges.lastOrNull { number in it.startPage..it.endPage }?.override ?: PdfPositionedOverride.Auto

    private suspend fun positionedCandidate(document: PDDocument, number: Int, choice: PdfPositionedOverride,
        width: Float, height: Float, ocr: suspend () -> List<PdfTextLine>): Pair<List<PdfTextLine>, Boolean> {
        if (choice == PdfPositionedOverride.KeepImage) return emptyList<PdfTextLine>() to false
        val page = document.getPage(number - 1)
        val native = if (page.rotation % 360 == 0) extractPositionedGlyphs(document, number) else emptyList()
        if (native.any { it.text.isNotBlank() }) return native to false
        // Hybrid words and OCR both use top-edge bounds; positioned HTML expects a baseline.
        fun positionedWords(words: List<PdfTextLine>): List<PdfTextLine> = words
            .filter { it.text.isNotBlank() && it.x.isFinite() && it.y.isFinite() && it.width.isFinite() && it.fontSize.isFinite() && it.width > 0 && it.fontSize > 0 && it.x < width && it.y < height && it.x + it.width > 0 && it.y + it.fontSize > 0 }
            .map { it.copy(text = it.text.take(PdfEpubCheckpointStore.MAX_LINE_CHARS - 1) + " ", y = it.y + it.fontSize * 0.8f, ocrBlock = 1) }
        val words = try { if (page.rotation % 360 == 0) positionedWords(extractHybridWords(document, number)) else emptyList() }
            catch (_: Exception) { emptyList() }
        if (words.isNotEmpty()) return words to false
        val recognized = try { ocr() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { emptyList() }
        val ocrWords = positionedWords(recognized)
        return ocrWords to ocrWords.isNotEmpty()
    }

    // PDF text extraction cannot see text embedded in images. Preserve sizable painted images
    // in Auto rather than silently dropping them from an otherwise text-bearing page.
    internal fun hasSignificantPaintedImage(document: PDDocument, number: Int, width: Float, height: Float): Boolean {
        var found = false
        val stripper = object : PDFTextStripper() {
            override fun processOperator(operator: Operator, operands: MutableList<COSBase>) {
                if (!found && operator.name == "Do") {
                    val name = operands.firstOrNull() as? COSName
                    val image = name?.let { resources?.getXObject(it) as? PDImageXObject }
                    if (image != null) {
                        val matrix = graphicsState.currentTransformationMatrix
                        val paintedWidth = matrix.scalingFactorX
                        val paintedHeight = matrix.scalingFactorY
                        if (paintedWidth.isFinite() && paintedHeight.isFinite() &&
                            paintedWidth >= width * 0.12f && paintedHeight >= height * 0.012f &&
                            paintedWidth * paintedHeight >= width * height * 0.001f) found = true
                    }
                }
                super.processOperator(operator, operands)
            }
        }.apply { startPage = number; endPage = number }
        return try {
            stripper.writeText(document, java.io.StringWriter())
            found
        } catch (_: Exception) { true }
    }

    suspend fun thumbnail(inputSnapshot: File, pageNumber: Int, password: String = ""): Bitmap = withContext(Dispatchers.IO) {
        require(inputSnapshot.isFile && inputSnapshot.length() in 1..MAX_SOURCE_BYTES) { "The PDF snapshot is missing, empty, or too large." }
        PDFBoxResourceLoader.init(context.applicationContext)
        loadDocument(inputSnapshot, password).use { document ->
            require(pageNumber in 1..document.numberOfPages) { "Page is outside the PDF." }
            val renderer = if (document.isEncrypted) PdfBoxRendererHandle(document) else FallbackRendererHandle(inputSnapshot, document)
            renderer.use { it.render(pageNumber, 240, 320) }
        }
    }

    suspend fun preview(inputSnapshot: File, pageNumber: Int, password: String = "", override: PdfPositionedOverride = PdfPositionedOverride.Auto): PdfPositionedPreview {
        var resultImage: File? = null
        try {
            return withContext(Dispatchers.IO) {
                require(inputSnapshot.isFile && inputSnapshot.length() in 1..MAX_SOURCE_BYTES) { "The PDF snapshot is missing, empty, or too large." }
                PDFBoxResourceLoader.init(context.applicationContext)
                loadDocument(inputSnapshot, password).use { document ->
                    require(pageNumber in 1..document.numberOfPages) { "Page is outside the PDF." }
                    val page = document.getPage(pageNumber - 1)
                    val crop = page.cropBox
                    val rotated = page.rotation % 180 != 0
                    val width = (if (rotated) crop.height else crop.width).coerceAtLeast(1f)
                    val height = (if (rotated) crop.width else crop.height).coerceAtLeast(1f)
                    val renderer = if (document.isEncrypted) PdfBoxRendererHandle(document) else FallbackRendererHandle(inputSnapshot, document)
                    renderer.use {
                        var recognizer: com.google.mlkit.vision.text.TextRecognizer? = null
                        try {
                            val (lines, usedOcr) = positionedCandidate(document, pageNumber, override, width, height) {
                                val active = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { recognizer = it }
                                recognizePage(renderer, pageNumber, width, height, active, true)
                            }
                            val image = renderPageToTemp(renderer, pageNumber, context.cacheDir)
                            resultImage = image
                            try {
                                val mixedPositioned = override == PdfPositionedOverride.Auto && lines.any { it.text.isNotBlank() } &&
                                    !usedOcr && hasSignificantPaintedImage(document, pageNumber, width, height)
                                val previewLines = if (mixedPositioned) mixedPositionedWords(document, pageNumber, lines) else lines
                                val record = PdfPageRecord(pageNumber, width, height, previewLines, usedOcr,
                                    mixedPositioned || (lines.isEmpty() && override != PdfPositionedOverride.Rebuild))
                                val diagnostic = when {
                                    mixedPositioned -> "Page will retain its image with selectable native text"
                                    lines.isNotEmpty() && usedOcr -> "Page will be rebuilt using OCR"
                                    lines.isNotEmpty() -> "Page will be rebuilt from native text"
                                    override == PdfPositionedOverride.KeepImage -> "Page will be kept as an image as requested"
                                    override == PdfPositionedOverride.Rebuild -> "No usable native or OCR text; export will fail for page $pageNumber"
                                    else -> "Page will be kept as an image in Auto"
                                }
                                PdfPositionedPreview(image, record, diagnostic, extractOutlines(document).map { PdfPositionedChapter(it.title, it.pageNumber) }, document.numberOfPages)
                            } catch (failure: Throwable) { image.delete(); throw failure }
                        } finally { recognizer?.close() }
                    }
                }
            }
        } catch (failure: Throwable) {
            resultImage?.delete()
            throw failure
        }
    }

    internal fun extractPage(document: PDDocument, number: Int): List<PdfTextLine> {
        val lines = mutableListOf<PdfTextLine>()
        var totalChars = 0
        val fontStyles = IdentityHashMap<PDFont, Pair<Boolean, Boolean>>()
        val stripper = object : PDFTextStripper() {
            private val lineText = StringBuilder()
            private val linePositions = mutableListOf<TextPosition>()
            private val lineStyles = mutableListOf<PdfTextStyleRange>()

            override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
                val base = lineText.length
                lineText.append(text)
                linePositions.addAll(textPositions.filter { !it.unicode.isNullOrBlank() })
                var cursor = 0
                for (position in textPositions) {
                    val glyph = position.unicode ?: continue
                    val index = text.indexOf(glyph, cursor)
                    if (index < 0) continue
                    cursor = index + glyph.length
                    val font = position.font
                    val (bold, italic) = if (font == null) false to false else fontStyles.getOrPut(font) {
                        val name = font.name.orEmpty().lowercase()
                        val descriptor = font.fontDescriptor
                        (name.contains("bold") || name.contains("black") || name.contains("heavy") ||
                            (descriptor?.fontWeight ?: 0f) >= 700f) to
                            (name.contains("italic") || name.contains("oblique") || descriptor?.isItalic == true)
                    }
                    if (bold || italic) {
                        val previous = lineStyles.lastOrNull()
                        if (previous != null && previous.end == base + index && previous.bold == bold && previous.italic == italic) {
                            lineStyles[lineStyles.lastIndex] = previous.copy(end = base + cursor)
                        } else {
                            lineStyles += PdfTextStyleRange(base + index, base + cursor, bold, italic)
                        }
                    }
                }
            }

            override fun writeWordSeparator() { lineText.append(' ') }
            override fun writeLineSeparator() { flushLine() }

            fun flushLine() {
                val raw = lineText.toString()
                val start = raw.indexOfFirst { !it.isWhitespace() }
                val end = raw.indexOfLast { !it.isWhitespace() } + 1
                if (start >= 0 && linePositions.isNotEmpty()) {
                    val limit = minOf(end, start + PdfEpubCheckpointStore.MAX_LINE_CHARS)
                    val clean = raw.substring(start, limit)
                    require(lines.size < PdfEpubCheckpointStore.MAX_LINES_PER_PAGE) { "PDF page $number contains too many text lines." }
                    totalChars += clean.length
                    require(totalChars <= 1_500_000) { "PDF page $number contains too much text." }
                    val x = linePositions.minOf { it.xDirAdj }
                    val positions = linePositions.sortedBy { it.xDirAdj }
                    val gap = positions.zipWithNext().maxOfOrNull { (left, right) ->
                        (right.xDirAdj - (left.xDirAdj + left.widthDirAdj)).coerceAtLeast(0f)
                    } ?: 0f
                    val styles = lineStyles.mapNotNull { style ->
                        val from = maxOf(style.start, start)
                        val to = minOf(style.end, limit)
                        if (from < to) style.copy(start = from - start, end = to - start) else null
                    }
                    lines += PdfTextLine(clean, x, linePositions.minOf { it.yDirAdj },
                        linePositions.maxOf { it.xDirAdj + it.widthDirAdj } - x,
                        linePositions.map { it.fontSizeInPt }.average().toFloat().takeIf { it.isFinite() } ?: 0f,
                        gap, styles)
                }
                lineText.setLength(0)
                linePositions.clear()
                lineStyles.clear()
            }
        }.apply {
            setSortByPosition(true)
            startPage = number
            endPage = number
        }
        stripper.writeText(document, java.io.StringWriter())
        stripper.flushLine()
        return lines.sortedWith(compareBy<PdfTextLine> { it.y }.thenBy { it.x })
    }

    internal fun extractHybridWords(document: PDDocument, number: Int): List<PdfTextLine> {
        val words = mutableListOf<PdfTextLine>()
        val stripper = object : PDFTextStripper() {
            override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
                var cursor = 0
                val positions = textPositions.mapNotNull { position ->
                    val glyph = position.unicode ?: return@mapNotNull null
                    val index = text.indexOf(glyph, cursor)
                    if (index < 0) return@mapNotNull null
                    cursor = index + glyph.length
                    Triple(index, cursor, position)
                }
                Regex("\\S+").findAll(text).forEach { match ->
                    val glyphs = positions.filter { it.first < match.range.last + 1 && it.second > match.range.first }.map { it.third }
                    if (glyphs.isNotEmpty()) {
                        require(words.size < PdfEpubCheckpointStore.MAX_LINES_PER_PAGE) { "PDF page $number contains too many words." }
                        val x = glyphs.minOf { it.xDirAdj }
                        val top = glyphs.minOf { it.yDirAdj - it.heightDir }
                        words += PdfTextLine(match.value.take(PdfEpubCheckpointStore.MAX_LINE_CHARS), x, top,
                            glyphs.maxOf { it.xDirAdj + it.widthDirAdj } - x,
                            glyphs.maxOf { it.yDirAdj } - top)
                    }
                }
            }
        }.apply { setSortByPosition(true); startPage = number; endPage = number }
        stripper.writeText(document, java.io.StringWriter())
        return words
    }

    private fun mixedPositionedWords(document: PDDocument, number: Int, positioned: List<PdfTextLine>): List<PdfTextLine> {
        val words = try { extractHybridWords(document, number) } catch (_: Exception) { emptyList() }
        if (words.isNotEmpty()) return words

        // Preserve a selectable layer if a second extraction unexpectedly fails. Group adjacent
        // positioned glyphs into words so Hybrid does not insert spaces between every glyph.
        val result = mutableListOf<PdfTextLine>()
        var current: PdfTextLine? = null
        fun flush() { current?.let { result.add(it) }; current = null }
        for (glyph in positioned) {
            if (glyph.text.isBlank()) { flush(); continue }
            if (glyph.text.first().isWhitespace()) flush()
            val cleanText = glyph.text.trim()
            val top = glyph.y - glyph.fontSize * 0.8f
            val previous = current
            if (previous == null || kotlin.math.abs(previous.y - top) > glyph.fontSize * 0.5f ||
                glyph.x < previous.x || glyph.x - (previous.x + previous.width) > glyph.fontSize * 0.5f ||
                previous.text.length + cleanText.length > PdfEpubCheckpointStore.MAX_LINE_CHARS) {
                flush()
                current = glyph.copy(text = cleanText, y = top, styles = emptyList(), ocrBlock = null)
            } else {
                current = previous.copy(text = previous.text + cleanText,
                    width = maxOf(previous.width, glyph.x + glyph.width - previous.x))
            }
            if (glyph.text.last().isWhitespace()) flush()
        }
        flush()
        return result
    }

    internal fun hybridPageHtml(page: PdfPageRecord, number: Int): String {
        val width = page.width.roundToInt().coerceAtLeast(1)
        val height = page.height.roundToInt().coerceAtLeast(1)
        fun percent(value: Float, total: Float): String = java.lang.String.format(java.util.Locale.US, "%.4f", value / total * 100f)
        return buildString {
            append("<div class=\"pdf-hybrid-page\" data-width=\"$width\" data-height=\"$height\" style=\"position:relative;width:${width}px;height:${height}px;overflow:hidden;\">")
            append("<img src=\"page-$number.jpg\" alt=\"PDF page $number\" style=\"display:block;width:100%;height:100%;max-width:none;max-height:none;object-fit:fill;\"/>")
            page.lines.forEach { word ->
                append("<span class=\"pdf-hybrid-word\" style=\"position:absolute;left:${percent(word.x, page.width)}%;top:${percent(word.y, page.height)}%;width:${percent(word.width, page.width)}%;height:${percent(word.fontSize, page.height)}%;font-size:${(word.fontSize * height / page.height).coerceAtLeast(1f)}px;line-height:1;color:transparent;-webkit-text-fill-color:transparent;white-space:pre;overflow:visible;\">${xml(word.text)}</span> ")
            }
            append("</div>")
        }
    }

    private fun positionedFontFamily(font: PDFont?): Int {
        val name = font?.name
        val base = name?.substringAfter('+')?.lowercase()?.replace(Regex("[^a-z0-9]"), "") ?: return 0
        return when {
            base.startsWith("courier") || base.startsWith("liberationmono") || base.startsWith("dejavusansmono") -> 2
            base.startsWith("helvetica") || base.startsWith("arial") || base.startsWith("liberationsans") -> 1
            base.startsWith("times") || base.startsWith("georgia") || base.startsWith("liberationserif") -> 0
            font?.fontDescriptor?.isFixedPitch == true -> 2
            font?.fontDescriptor?.isSerif == false -> 1
            else -> 0
        }
    }

    internal fun extractPositionedGlyphs(document: PDDocument, number: Int): List<PdfTextLine> {
        val glyphs = mutableListOf<PdfTextLine>()
        var safe = true
        val page = document.getPage(number - 1)
        val colors = IdentityHashMap<TextPosition, Int>()
        val stripper = object : PDFTextStripper() {
            init {
                addOperator(SetStrokingColorSpace())
                addOperator(SetNonStrokingColorSpace())
                addOperator(SetStrokingDeviceCMYKColor())
                addOperator(SetNonStrokingDeviceCMYKColor())
                addOperator(SetStrokingDeviceRGBColor())
                addOperator(SetNonStrokingDeviceRGBColor())
                addOperator(SetStrokingDeviceGrayColor())
                addOperator(SetNonStrokingDeviceGrayColor())
                addOperator(SetStrokingColor())
                addOperator(SetStrokingColorN())
                addOperator(SetNonStrokingColor())
                addOperator(SetNonStrokingColorN())
            }
            override fun processTextPosition(position: TextPosition) {
                val color = try {
                    val state = graphicsState
                    val mode = state.textState.renderingMode
                    val paint = if (mode.isStroke && !mode.isFill) state.strokingColor else state.nonStrokingColor
                    paint.toRGB() and 0xffffff
                } catch (_: Exception) { 0 }
                colors[position] = color
                super.processTextPosition(position)
            }
            // Separator callbacks preserve the PDFTextStripper reading order for search and selection.
            override fun writeWordSeparator() {
                val previous = glyphs.lastOrNull() ?: return
                if (!previous.text.endsWith(" ")) glyphs += previous.copy(text = " ", styles = emptyList(), x = previous.x + previous.width)
            }
            override fun writeLineSeparator() { writeWordSeparator() }
            override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
                // Refuse partial mappings, ligatures, and glyphs PDFBox could not represent.
                val mapped = textPositions.joinToString("") { it.unicode.orEmpty() }
                if (mapped.filterNot(Char::isWhitespace) != text.filterNot(Char::isWhitespace)) safe = false
                for (position in textPositions) {
                    val glyph = position.unicode
                    val family = positionedFontFamily(position.font)
                    // Y scale includes font size, text matrix, and the page graphics transform.
                    // fontSizeInPt is truncated and omits the graphics transform.
                    val size = position.yScale
                    if (glyph.isNullOrEmpty() || glyph.length != 1 || glyph == "\u00ad" || glyph.any { it.code !in 32..126 && it.code !in 0x00a0..0x024f && it.code !in 0x2010..0x2027 } ||
                        position.dir != 0f || !position.xDirAdj.isFinite() || !position.yDirAdj.isFinite() ||
                        !size.isFinite() || size <= 0f || position.widthDirAdj <= 0f ||
                        position.xDirAdj < 0f || position.yDirAdj - size * 0.8f < 0f ||
                        position.xDirAdj + position.widthDirAdj > page.cropBox.width + 1f || position.yDirAdj > page.cropBox.height + 1f) {
                        safe = false
                        continue
                    }
                    if (glyphs.size >= PdfEpubCheckpointStore.MAX_LINES_PER_PAGE) { safe = false; continue }
                    val fontName = position.font.name.lowercase()
                    val descriptor = position.font.fontDescriptor
                    val bold = fontName.contains("bold") || fontName.contains("black") || fontName.contains("heavy") || (descriptor?.fontWeight ?: 0f) >= 700f
                    val italic = fontName.contains("italic") || fontName.contains("oblique") || descriptor?.isItalic == true
                    // Positioned checkpoints pack a color-present flag, 24-bit RGB, and family code into ocrBlock.
                    val appearance = (1 shl 26) or ((colors[position] ?: 0) shl 2) or family
                    glyphs += PdfTextLine(glyph, position.xDirAdj, position.yDirAdj, position.widthDirAdj, size,
                        styles = if (bold || italic) listOf(PdfTextStyleRange(0, glyph.length, bold, italic)) else emptyList(), ocrBlock = appearance)
                }
            }
        }.apply { setSortByPosition(true); startPage = number; endPage = number }
        return try {
            stripper.writeText(document, java.io.StringWriter())
            if (safe) glyphs else emptyList()
        } catch (_: Exception) { emptyList() }
    }

    internal fun positionedPageHtml(page: PdfPageRecord): String {
        val width = page.width.roundToInt().coerceAtLeast(1)
        val height = page.height.roundToInt().coerceAtLeast(1)
        return buildString {
            append("<div class=\"pdf-positioned-page\" data-width=\"$width\" data-height=\"$height\" style=\"position:relative;width:${width}px;height:${height}px;overflow:hidden;background:#fff!important;color:#000;color-scheme:light;\">")
            page.lines.forEach { glyph ->
                val appearance = glyph.ocrBlock ?: 0
                val family = when (appearance and 3) { 1 -> "sans-serif"; 2 -> "monospace"; else -> "serif" }
                val rgb = if (appearance and (1 shl 26) != 0) (appearance shr 2) and 0xffffff else 0
                // Light source text may have been drawn over artwork that is absent on rebuilt paper.
                val brightness = 299 * (rgb shr 16 and 255) + 587 * (rgb shr 8 and 255) + 114 * (rgb and 255)
                val color = "#%06x".format(java.util.Locale.US, if (brightness > 220_000) 0 else rgb)
                val style = glyph.styles.firstOrNull()
                val weight = if (style?.bold == true) "bold" else "normal"
                val italic = if (style?.italic == true) "italic" else "normal"
                append("<span class=\"pdf-positioned-word\" style=\"position:absolute;left:${glyph.x}px;top:${glyph.y - glyph.fontSize * 0.8f}px;font-family:$family;font-size:${glyph.fontSize}px;font-weight:$weight;font-style:$italic;color:$color!important;-webkit-text-fill-color:$color;line-height:1;white-space:pre;\">${xml(glyph.text)}</span>")
            }
            append("</div>")
        }
    }

    private suspend fun recognizePage(
        renderer: PdfPageRendererHandle,
        number: Int,
        pageWidth: Float,
        pageHeight: Float,
        recognizer: com.google.mlkit.vision.text.TextRecognizer,
        words: Boolean = false,
    ): List<PdfTextLine> {
        currentCoroutineContext().ensureActive()
        val bitmap = renderer.render(number, MAX_OCR_WIDTH, MAX_OCR_HEIGHT)
        try {
            require(bitmap.width <= MAX_OCR_WIDTH && bitmap.height <= MAX_OCR_HEIGHT &&
                bitmap.width.toLong() * bitmap.height <= MAX_OCR_WIDTH.toLong() * MAX_OCR_HEIGHT) {
                "PDF OCR bitmap exceeded its size limit."
            }
            val result = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)))
            val xRatio = pageWidth / bitmap.width.toFloat()
            val yRatio = pageHeight / bitmap.height.toFloat()
            if (words) return result.textBlocks.flatMapIndexed { blockIndex, block ->
                block.lines.flatMap { line -> line.elements.mapNotNull { element ->
                    val box = element.boundingBox ?: return@mapNotNull null
                    val text = element.text.trim().take(PdfEpubCheckpointStore.MAX_LINE_CHARS)
                    if (text.isBlank()) null else PdfTextLine(text, box.left * xRatio, box.top * yRatio,
                        box.width() * xRatio, box.height() * yRatio, ocrBlock = blockIndex)
                } }
            }
            return result.textBlocks.flatMapIndexed { blockIndex, block -> block.lines.mapNotNull { line ->
                val box = line.boundingBox ?: return@mapNotNull null
                val text = line.text.trim().take(PdfEpubCheckpointStore.MAX_LINE_CHARS)
                if (text.isBlank()) return@mapNotNull null
                PdfTextLine(text, box.left * xRatio, box.top * yRatio, box.width() * xRatio, box.height() * yRatio, ocrBlock = blockIndex)
            } }.sortedWith(compareBy<PdfTextLine> { it.y }.thenBy { it.x })
        } finally {
            bitmap.recycle()
        }
    }

    private fun findPageHeadings(
        checkpoint: PdfEpubCheckpointStore,
        totalPages: Int,
        repeatedEdges: Set<String>,
        mode: String,
    ): Map<Int, Heading> {
        if (mode == "Images" || mode == "Hybrid" || mode == "Positioned") return emptyMap()
        val headings = mutableMapOf<Int, Heading>()
        for (number in 1..totalPages) {
            val page = checkpoint.readPage(number)
            if (page.imageFallback) continue
            val lines = page.lines.filterNot { PdfReflowRules.isRepeatedEdge(it, page, repeatedEdges) }
            if (lines.isEmpty()) continue
            val median = lines.map { it.fontSize }.filter { it > 0f }.sorted().let { it.getOrNull(it.size / 2) ?: 10f }
            val heading = lines.firstOrNull { line ->
                line.y / page.height <= 0.30f && line.text.length <= 100 && (
                    line.text.matches(Regex("(?i)^(chapter|part|book|prologue|epilogue|appendix)\\b.*")) ||
                        (line.fontSize >= median * 1.35f && line.text.length <= 80)
                    )
            } ?: continue
            headings[number] = Heading(heading.text, heading)
        }
        return headings
    }

    private suspend fun packageEpub(
        checkpoint: PdfEpubCheckpointStore,
        coverImage: File?,
        totalPages: Int,
        title: String,
        author: String,
        language: String,
        mode: String,
        outlines: List<PdfOutlineEntry>,
        outlinesOnly: Boolean,
        pageHeadings: Map<Int, Heading>,
        repeatedEdges: Set<String>,
        output: File,
        shouldStop: suspend () -> PdfConversionStop?,
    ): PdfConversionStop {
        val fixedLayout = mode == "Images" || mode == "Hybrid" || mode == "Positioned"
        val parent = output.absoluteFile.parentFile ?: error("Could not create the EPUB output directory.")
        if (!parent.exists() && !parent.mkdirs()) error("Could not create the EPUB output directory.")
        if (output.exists() && !output.delete()) error("Could not replace the previous EPUB output.")
        val temporary = File(parent, output.name + ".${UUID.randomUUID()}.tmp")
        val sections = mutableListOf<EpubSection>()
        val imagePages = mutableListOf<Int>()
        val outlineByPage = outlines.filter { it.pageNumber in 1..totalPages }.groupBy { it.pageNumber }
        var stop = PdfConversionStop.Continue
        try {
            BoundedOutputStream(FileOutputStream(temporary), MAX_EPUB_BYTES).use { bounded ->
                ZipOutputStream(BufferedOutputStream(bounded)).use { zip ->
                    writeMimetype(zip)
                    zip.writeXml("META-INF/container.xml", CONTAINER_XML)
                    // Images are emitted before content so each chapter can be streamed as a single zip entry.
                    for (pageNumber in 1..totalPages) {
                        currentCoroutineContext().ensureActive()
                        val record = checkpoint.readPage(pageNumber)
                        if (record.imageFallback && record.imageFile != null) {
                            zip.putNextEntry(ZipEntry("EPUB/page-$pageNumber.jpg"))
                            record.imageFile.inputStream().use { it.copyTo(zip, 32 * 1024) }
                            zip.closeEntry()
                            imagePages += pageNumber
                        }
                        requestedStop(shouldStop)?.let { stop = it; return@use }
                    }
                    if (coverImage != null) {
                        zip.putNextEntry(ZipEntry("EPUB/cover.jpg"))
                        coverImage.inputStream().use { it.copyTo(zip, 32 * 1024) }
                        zip.closeEntry()
                    }
                    var activeSection: EpubSection? = null
                    var pendingParagraph: StringBuilder? = null
                    val pendingPageAnchors = mutableListOf<Pair<Int, Int>>()
                    val pendingStyles = mutableListOf<PdfTextStyleRange>()
                    var pendingX = 0f
                    var pendingLastLine = ""
                    var pageAnchorWritten = false
                    fun writePageAnchor(pageNumber: Int) {
                        val anchorStyle = if (mode == "Hybrid" || mode == "Positioned") " style=\"position:absolute;top:0;left:0;\"" else ""
                        zip.write("<span id=\"pdf-page-$pageNumber\"$anchorStyle></span>".toByteArray(Charsets.UTF_8))
                    }
                    fun flushParagraph() {
                        val pending = pendingParagraph ?: return
                        if (pending.isNotEmpty()) {
                            zip.write("<p>".toByteArray(Charsets.UTF_8))
                            // Extraction and checkpoint validation keep ranges ordered and non-overlapping.
                            // Walk both streams once, splitting text at style and page boundaries.
                            var position = 0
                            var styleIndex = 0
                            var anchorIndex = 0
                            while (position <= pending.length) {
                                while (anchorIndex < pendingPageAnchors.size && pendingPageAnchors[anchorIndex].first <= position) {
                                    writePageAnchor(pendingPageAnchors[anchorIndex++].second)
                                }
                                while (styleIndex < pendingStyles.size && pendingStyles[styleIndex].end <= position) styleIndex++
                                if (position == pending.length) break
                                val style = pendingStyles.getOrNull(styleIndex)
                                val active = style != null && style.start <= position && style.end > position
                                val styleBoundary = if (active) style.end else style?.start ?: pending.length
                                val anchorBoundary = pendingPageAnchors.getOrNull(anchorIndex)?.first ?: pending.length
                                val end = minOf(pending.length, styleBoundary.coerceAtLeast(position + 1), anchorBoundary.coerceAtLeast(position + 1))
                                if (active && style.bold) zip.write("<strong>".toByteArray(Charsets.UTF_8))
                                if (active && style.italic) zip.write("<em>".toByteArray(Charsets.UTF_8))
                                zip.write(xml(pending.substring(position, end)).toByteArray(Charsets.UTF_8))
                                if (active && style.italic) zip.write("</em>".toByteArray(Charsets.UTF_8))
                                if (active && style.bold) zip.write("</strong>".toByteArray(Charsets.UTF_8))
                                position = end
                            }
                            zip.write("</p>".toByteArray(Charsets.UTF_8))
                        }
                        pendingPageAnchors.clear()
                        pendingStyles.clear()
                        pendingParagraph = null
                    }
                    fun closeSection() {
                        flushParagraph()
                        if (activeSection != null) {
                            zip.write("</body></html>".toByteArray(Charsets.UTF_8))
                            zip.closeEntry()
                        }
                    }
                    fun startSection(sectionTitle: String, page: PdfPageRecord) {
                        closeSection()
                        val section = EpubSection(sections.size + 1, sectionTitle)
                        sections += section
                        activeSection = section
                        val viewport = if (fixedLayout) "<meta name=\"viewport\" content=\"width=${page.width.roundToInt().coerceAtLeast(1)},height=${page.height.roundToInt().coerceAtLeast(1)}\"/>" else ""
                        val body = if (fixedLayout) "<body style=\"margin:0;padding:0;width:${page.width.roundToInt().coerceAtLeast(1)}px;height:${page.height.roundToInt().coerceAtLeast(1)}px;overflow:hidden;\">" else "<body><h1>${xml(sectionTitle)}</h1>"
                        val htmlStyle = if (fixedLayout) " style=\"margin:0;padding:0;width:${page.width.roundToInt().coerceAtLeast(1)}px;height:${page.height.roundToInt().coerceAtLeast(1)}px;\"" else ""
                        val hybridStyle = if (mode == "Hybrid") "<style type=\"text/css\">.pdf-hybrid-word::selection { color: transparent; -webkit-text-fill-color: transparent; text-shadow: none; background: rgba(80, 140, 255, 0.3); }</style>" else ""
                        val html = "<html xmlns=\"http://www.w3.org/1999/xhtml\" xml:lang=\"${xml(language)}\"$htmlStyle><head><title>${xml(sectionTitle)}</title><meta charset=\"UTF-8\"/>$viewport$hybridStyle</head>$body"
                        zip.putNextEntry(ZipEntry(section.path))
                        zip.write(html.toByteArray(Charsets.UTF_8))
                    }
                    for (pageNumber in 1..totalPages) {
                        currentCoroutineContext().ensureActive()
                        pageAnchorWritten = false
                        val record = checkpoint.readPage(pageNumber)
                        val explicitTitle = outlineByPage[pageNumber]?.firstOrNull()?.title?.takeIf(String::isNotBlank)
                        val heading = pageHeadings[pageNumber]
                        val startsSection = fixedLayout || explicitTitle != null || heading != null
                        if (activeSection == null || startsSection) {
                            val sectionTitle = explicitTitle ?: heading?.text ?: if (fixedLayout) "Page $pageNumber" else title.ifBlank { "Document" }
                            startSection(sectionTitle, record)
                            activeSection?.startPage = pageNumber
                        }
                        if (record.imageFallback) {
                            flushParagraph()
                            writePageAnchor(pageNumber)
                            pageAnchorWritten = true
                            if (record.imageFile != null) {
                                val imageHtml = if (mode == "Hybrid" || (mode == "Positioned" && record.lines.isNotEmpty())) hybridPageHtml(record, pageNumber) else if (mode == "Images" || mode == "Positioned") "<img src=\"page-$pageNumber.jpg\" alt=\"PDF page $pageNumber\" style=\"display:block;width:100%;height:100%;object-fit:contain;\"/>" else "<p><img src=\"page-$pageNumber.jpg\" alt=\"PDF page $pageNumber (image fallback)\" style=\"max-width:100%;height:auto;\"/></p>"
                                zip.write(imageHtml.toByteArray(Charsets.UTF_8))
                            } else {
                                zip.write("<p>Page $pageNumber could not be reflowed.</p>".toByteArray(Charsets.UTF_8))
                            }
                        } else if (mode == "Positioned") {
                            writePageAnchor(pageNumber)
                            zip.write(positionedPageHtml(record).toByteArray(Charsets.UTF_8))
                        } else {
                            val lines = record.lines.filterNot { PdfReflowRules.isRepeatedEdge(it, record, repeatedEdges) }
                                .filterNot { heading != null && it == heading.line }
                            val paragraphs = PdfReflowRules.paragraphs(lines, record.usedOcr)
                            if (paragraphs.isEmpty()) {
                                flushParagraph()
                                writePageAnchor(pageNumber)
                                pageAnchorWritten = true
                            }
                            paragraphs.forEachIndexed { index, paragraph ->
                                val pending = pendingParagraph
                                if (pending != null && index == 0 && PdfReflowRules.canContinue(pendingLastLine, paragraph.firstLine, pendingX, paragraph.startX)) {
                                    pending.append(PdfReflowRules.joinSuffix(pendingLastLine, paragraph.firstLine))
                                    pendingPageAnchors += pending.length to pageNumber
                                    pageAnchorWritten = true
                                    val styleOffset = pending.length
                                    pending.append(paragraph.text)
                                    pendingStyles += paragraph.styles.map { it.copy(start = it.start + styleOffset, end = it.end + styleOffset) }
                                    pendingLastLine = paragraph.lastLine
                                } else {
                                    flushParagraph()
                                    if (!pageAnchorWritten) {
                                        writePageAnchor(pageNumber)
                                        pageAnchorWritten = true
                                    }
                                    pendingParagraph = StringBuilder(paragraph.text)
                                    pendingStyles += paragraph.styles
                                    pendingX = paragraph.startX
                                    pendingLastLine = paragraph.lastLine
                                }
                            }
                        }
                        requestedStop(shouldStop)?.let { stop = it; return@use }
                    }
                    closeSection()
                    if (sections.isEmpty()) error("No readable content could be extracted from this PDF.")
                    zip.writeXml("EPUB/nav.xhtml", buildNavigation(sections, outlines, language, outlinesOnly))
                    val chapterItems = sections.joinToString("") { "<item id=\"chapter${it.number}\" href=\"${it.fileName}\" media-type=\"application/xhtml+xml\"/>" }
                    val imageItems = imagePages.mapIndexed { index, page -> "<item id=\"image${index + 1}\" href=\"page-$page.jpg\" media-type=\"image/jpeg\"${if (page == 1) " properties=\"cover-image\"" else ""}/>" }.joinToString("") +
                        if (coverImage != null) "<item id=\"cover-image\" href=\"cover.jpg\" media-type=\"image/jpeg\" properties=\"cover-image\"/>" else ""
                    val items = "<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>" + chapterItems + imageItems
                    val spine = sections.joinToString("") { "<itemref idref=\"chapter${it.number}\"/>" }
                    val creator = if (author.isBlank()) "" else "<dc:creator>${xml(author)}</dc:creator>"
                    val modified = Instant.now().truncatedTo(ChronoUnit.SECONDS)
                    val rendition = if (fixedLayout) "<meta property=\"rendition:layout\">pre-paginated</meta><meta property=\"rendition:spread\">none</meta>" else ""
                    zip.writeXml(
                        "EPUB/book.opf",
                        "<package xmlns=\"http://www.idpf.org/2007/opf\" prefix=\"rendition: http://www.idpf.org/vocab/rendition/#\" version=\"3.0\" unique-identifier=\"book-id\"><metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:identifier id=\"book-id\">urn:uuid:${UUID.randomUUID()}</dc:identifier><dc:title>${xml(title)}</dc:title><dc:language>${xml(language)}</dc:language>$creator<meta property=\"dcterms:modified\">$modified</meta>$rendition</metadata><manifest>$items</manifest><spine>$spine</spine></package>",
                    )
                }
            }
            if (stop != PdfConversionStop.Continue) return stop
            validateEpub(temporary, sections.size, imagePages.size, coverImage != null)
            if (output.exists() && !output.delete()) error("Could not replace the previous EPUB output.")
            if (!temporary.renameTo(output)) error("Could not finish the EPUB output file.")
            return PdfConversionStop.Continue
        } finally {
            temporary.delete()
        }
    }

    private fun extractOutlines(document: PDDocument): List<PdfOutlineEntry> {
        val root = document.documentCatalog.documentOutline ?: return emptyList()
        val entries = mutableListOf<PdfOutlineEntry>()
        val visited = Collections.newSetFromMap(IdentityHashMap<PDOutlineItem, Boolean>())
        var visitedCount = 0
        fun visit(item: PDOutlineItem?, level: Int) {
            if (level > 32) return
            var current = item
            while (current != null && visitedCount < 10_000 && visited.add(current)) {
                visitedCount++
                val page = try {
                    current.findDestinationPage(document)?.let { document.pages.indexOf(it) + 1 }
                } catch (_: Exception) {
                    null
                }
                if (page != null && page > 0) {
                    current.title?.trim()?.takeIf(String::isNotEmpty)?.let { entries += PdfOutlineEntry(page, it, level) }
                }
                current.firstChild?.let { visit(it, level + 1) }
                current = current.nextSibling
            }
        }
        visit(root.firstChild, 0)
        return entries
    }

    private fun buildNavigation(sections: List<EpubSection>, outlines: List<PdfOutlineEntry>, language: String, outlinesOnly: Boolean = false): String {
        val validOutlines = outlines.filter { outline ->
            sections.any { section -> section.startPage == outline.pageNumber }
        }.groupBy { it.pageNumber }
        val toc = sections.joinToString("") { section ->
            val entries = validOutlines[section.startPage].orEmpty().distinctBy { it.title }
            if (entries.isEmpty() && outlinesOnly) {
                if (validOutlines.isEmpty() && section == sections.firstOrNull()) "<li><a href=\"${section.fileName}\">${xml(section.title)}</a></li>" else ""
            } else if (entries.isEmpty()) {
                "<li><a href=\"${section.fileName}\">${xml(section.title)}</a></li>"
            } else {
                entries.joinToString("") { outline ->
                    "<li><a href=\"${section.fileName}#pdf-page-${outline.pageNumber}\">${xml(outline.title)}</a></li>"
                }
            }
        }
        return "<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\" xml:lang=\"${xml(language)}\"><head><title>Contents</title></head><body><nav epub:type=\"toc\"><h1>Contents</h1><ol>$toc</ol></nav></body></html>"
    }

    private fun writeDiagnostics(directory: File, fallbackPages: List<Int>, repeatedCount: Int) {
        val target = File(directory, "diagnostics.txt")
        val temporary = File(directory, "diagnostics.txt.tmp")
        val body = buildString {
            appendLine("pdf-checkpoint-v2")
            appendLine("fallback-pages=${fallbackPages.joinToString(",")}")
            appendLine("repeated-edge-keys-removed=$repeatedCount")
            appendLine("embedded-raster-figures=not-extracted; mixed pages use page-image fallback")
        }
        FileOutputStream(temporary).use { stream ->
            stream.write(body.toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        if (target.exists() && !target.delete()) error("Could not update PDF checkpoint diagnostics.")
        if (!temporary.renameTo(target)) error("Could not commit PDF checkpoint diagnostics.")
    }

    private fun validateEpub(file: File, expectedChapters: Int, expectedImages: Int, separateCover: Boolean) {
        ZipFile(file).use { zip ->
            require(zip.getEntry("mimetype") != null && zip.getEntry("META-INF/container.xml") != null &&
                zip.getEntry("EPUB/book.opf") != null && zip.getEntry("EPUB/nav.xhtml") != null) {
                "The generated EPUB is missing required package files."
            }
            require(zip.entries().asSequence().count { it.name.matches(Regex("EPUB/chapter-[0-9]{4,}\\.xhtml")) } == expectedChapters) {
                "The generated EPUB has an incomplete chapter list."
            }
            require((zip.getEntry(if (separateCover) "EPUB/cover.jpg" else "EPUB/page-1.jpg")?.size ?: 0L) > 0L) {
                "The generated EPUB is missing its cover image."
            }
            require(zip.entries().asSequence().count { it.name.matches(Regex("EPUB/page-[0-9]+\\.jpg")) } == expectedImages) {
                "The generated EPUB has an incomplete image list."
            }
        }
    }

    private fun renderPageToTemp(renderer: PdfPageRendererHandle, number: Int, directory: File): File {
        val bitmap = renderer.render(number, MAX_IMAGE_WIDTH, MAX_IMAGE_HEIGHT)
        val temp = File.createTempFile("page-${number.toString().padStart(6, '0')}-", ".jpg.tmp", directory)
        try {
            require(bitmap.width <= MAX_IMAGE_WIDTH && bitmap.height <= MAX_IMAGE_HEIGHT &&
                bitmap.width.toLong() * bitmap.height <= MAX_IMAGE_WIDTH.toLong() * MAX_IMAGE_HEIGHT) {
                "PDF page image exceeded its size limit."
            }
            FileOutputStream(temp).use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, stream)) { "Could not encode PDF page $number." }
                stream.flush()
                stream.fd.sync()
            }
            return temp
        } catch (failure: Throwable) {
            temp.delete()
            throw failure
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun requestedStop(callback: suspend () -> PdfConversionStop?): PdfConversionStop? {
        currentCoroutineContext().ensureActive()
        return callback()?.takeUnless { it == PdfConversionStop.Continue }
    }

    private fun stopResult(stop: PdfConversionStop, hash: String): PdfConversionResult = when (stop) {
        PdfConversionStop.Pause -> PdfConversionResult.Paused(hash)
        PdfConversionStop.Cancel -> PdfConversionResult.Cancelled(hash)
        PdfConversionStop.Continue -> error("Continue is not a stop request.")
    }

    private fun writeMimetype(zip: ZipOutputStream) {
        val bytes = "application/epub+zip".toByteArray()
        zip.putNextEntry(ZipEntry("mimetype").apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = size
            crc = CRC32().apply { update(bytes) }.value
        })
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun ZipOutputStream.writeXml(name: String, content: String) {
        putNextEntry(ZipEntry(name))
        write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>".toByteArray())
        write(content.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun xml(value: String): String = buildString {
        value.forEach { char ->
            when (char) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> if ((char >= ' ' || char == '\n' || char == '\r' || char == '\t') && char != '\uFFFE' && char != '\uFFFF') append(char)
            }
        }
    }

    private data class Heading(val text: String, val line: PdfTextLine)
    private data class EpubSection(val number: Int, val title: String, var startPage: Int? = null) {
        val fileName: String get() = "chapter-${number.toString().padStart(4, '0')}.xhtml"
        val path: String get() = "EPUB/$fileName"
    }

    internal interface PdfPageRendererHandle : AutoCloseable {
        fun render(number: Int, maxWidth: Int, maxHeight: Int): Bitmap
    }

    private class PdfRendererHandle(source: File) : PdfPageRendererHandle {
        private val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
        private val renderer = try {
            PdfRenderer(descriptor)
        } catch (failure: Throwable) {
            descriptor.close()
            throw failure
        }

        override fun render(number: Int, maxWidth: Int, maxHeight: Int): Bitmap = renderer.openPage(number - 1).use { page ->
            val scale = minOf(maxWidth.toFloat() / page.width, maxHeight.toFloat() / page.height)
            val bitmap = Bitmap.createBitmap((page.width * scale).roundToInt().coerceAtLeast(1),
                (page.height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            } catch (failure: Throwable) {
                bitmap.recycle()
                throw failure
            }
        }
        override fun close() {
            renderer.close()
            descriptor.close()
        }
    }

    // Android's renderer can reject PDFs already opened successfully by PDFBox, including
    // documents with security features it does not support. Preserve the authorized document
    // and use it as a fallback, rather than reporting an unrelated password failure.
    internal class FallbackRendererHandle(
        private val fallback: PdfPageRendererHandle,
        createPlatform: () -> PdfPageRendererHandle,
    ) : PdfPageRendererHandle {
        constructor(source: File, document: PDDocument) : this(PdfBoxRendererHandle(document), { PdfRendererHandle(source) })

        private var platform: PdfPageRendererHandle? = try {
            createPlatform()
        } catch (_: Exception) {
            null
        }

        override fun render(number: Int, maxWidth: Int, maxHeight: Int): Bitmap {
            val active = platform ?: return fallback.render(number, maxWidth, maxHeight)
            return try {
                active.render(number, maxWidth, maxHeight)
            } catch (_: Exception) {
                platform = null
                runCatching { active.close() }
                fallback.render(number, maxWidth, maxHeight)
            }
        }

        override fun close() {
            platform?.close()
            fallback.close()
        }
    }

    private class PdfBoxRendererHandle(private val document: PDDocument) : PdfPageRendererHandle {
        private val renderer = PdfBoxRenderer(document).apply { setSubsamplingAllowed(true) }

        override fun render(number: Int, maxWidth: Int, maxHeight: Int): Bitmap {
            val page = document.getPage(number - 1)
            val crop = page.cropBox
            val rotated = page.rotation % 180 != 0
            val pageWidth = (if (rotated) crop.height else crop.width).coerceAtLeast(1f)
            val pageHeight = (if (rotated) crop.width else crop.height).coerceAtLeast(1f)
            val scale = minOf(maxWidth / pageWidth, maxHeight / pageHeight)
            return renderer.renderImage(number - 1, scale, ImageType.RGB)
        }

        override fun close() = Unit
    }

    private class BoundedOutputStream(output: OutputStream, private val limit: Long) : FilterOutputStream(output) {
        private var written = 0L
        override fun write(value: Int) {
            ensureCapacity(1)
            out.write(value)
            written++
        }
        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            ensureCapacity(length)
            out.write(buffer, offset, length)
            written += length
        }
        private fun ensureCapacity(amount: Int) {
            if (amount < 0 || written + amount > limit) error("Generated EPUB exceeds the supported 512 MiB output limit.")
        }
    }

    private fun hasRasterImage(page: PDPage): Boolean = page.resources?.xObjectNames?.any { name ->
        try {
            page.resources?.getXObject(name) is PDImageXObject
        } catch (_: Exception) {
            false
        }
    } == true
}
