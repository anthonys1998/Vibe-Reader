package com.paperlight.reader.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PdfSourceTitleTest {
    @Test fun removesOnlyFinalPdfSuffix() {
        assertEquals("Original.name", pdfSourceTitle("Original.name.PDF"))
        assertEquals("Original.name", pdfSourceTitle("Original.name"))
        assertEquals("Selected PDF", pdfSourceTitle(".pdf"))
    }
}
