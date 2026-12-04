package com.paperlight.reader.data.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.rendering.ImageType
import com.tom_roush.pdfbox.rendering.PDFRenderer as PdfBoxRenderer
import java.io.File
import kotlin.math.roundToInt

/** Confined to the preview mutex: one source and at most one open renderer per session. */
internal class PdfThumbnailSession(private val context: Context, private val source: File, private val password: String) : AutoCloseable {
    private var platform: PdfRenderer? = null
    private var document: PDDocument? = null
    private var boxRenderer: PdfBoxRenderer? = null
    private var triedPlatform = false

    fun render(number: Int): Bitmap {
        require(number > 0) { "Page is outside the PDF." }
        if (!triedPlatform) {
            triedPlatform = true
            val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
            platform = try { PdfRenderer(descriptor) } catch (_: Exception) { descriptor.close(); null }
        }
        platform?.let { renderer ->
            require(number <= renderer.pageCount) { "Page is outside the PDF." }
            try {
                return renderer.openPage(number - 1).use { page ->
                    val scale = minOf(240f / page.width, 320f / page.height)
                    val bitmap = Bitmap.createBitmap((page.width * scale).roundToInt().coerceAtLeast(1), (page.height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    try {
                        bitmap.eraseColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bitmap
                    } catch (failure: Throwable) { bitmap.recycle(); throw failure }
                }
            } catch (_: Exception) {
                renderer.close()
                platform = null
            }
        }
        val pdf = document ?: openDocument().also { document = it }
        require(number <= pdf.numberOfPages) { "Page is outside the PDF." }
        val renderer = boxRenderer ?: PdfBoxRenderer(pdf).apply { setSubsamplingAllowed(true) }.also { boxRenderer = it }
        val page = pdf.getPage(number - 1)
        val crop = page.cropBox
        val rotated = page.rotation % 180 != 0
        val width = (if (rotated) crop.height else crop.width).coerceAtLeast(1f)
        val height = (if (rotated) crop.width else crop.height).coerceAtLeast(1f)
        return renderer.renderImage(number - 1, minOf(240f / width, 320f / height), ImageType.RGB)
    }

    private fun openDocument(): PDDocument {
        PDFBoxResourceLoader.init(context.applicationContext)
        fun load(credential: String) = PDDocument.load(source, credential, MemoryUsageSetting.setupTempFileOnly().setTempDir(context.cacheDir))
        return try { load(password) } catch (_: InvalidPasswordException) {
            if (password.isEmpty()) error(PDF_PASSWORD_ERROR)
            try { load("") } catch (_: InvalidPasswordException) { error(PDF_PASSWORD_ERROR) }
        }
    }

    override fun close() {
        try { platform?.close() } finally { document?.close() }
        platform = null
        document = null
        boxRenderer = null
    }
}
