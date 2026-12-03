package com.paperlight.reader.ui

import com.paperlight.reader.data.pdf.PdfPositionedOverride
import com.paperlight.reader.data.pdf.PdfPositionedRange
import org.junit.Assert.assertEquals
import org.junit.Test

class PositionedPdfSelectionTest {
    @Test fun selectionCompactsOnlyAdjacentPages() {
        val mode = PdfPositionedOverride.KeepImage
        assertEquals(listOf(PdfPositionedRange(1, 500, mode)), selectedPageRanges((1..500).toSet(), mode))
        assertEquals(listOf(PdfPositionedRange(1, 2, mode), PdfPositionedRange(5, 5, mode)), selectedPageRanges(setOf(5, 2, 1), mode))
        assertEquals(emptyList<PdfPositionedRange>(), selectedPageRanges(emptySet(), mode))
    }
}
