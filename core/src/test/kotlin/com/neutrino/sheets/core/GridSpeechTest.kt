package com.neutrino.sheets.core

import com.neutrino.sheets.core.editor.GridSpeech
import com.neutrino.sheets.core.workbook.CellAddress
import com.neutrino.sheets.core.workbook.SavedCell
import org.junit.Test
import org.junit.Assert.assertEquals

class GridSpeechTest {
    private val at = CellAddress(2, 2)

    @Test fun `a cell says where it is and what it shows`() {
        assertEquals("B2, empty", GridSpeech.cell(at, null, false))
        assertEquals("B2, Rent", GridSpeech.cell(at, SavedCell(id = "B2", raw = "Rent", value = "Rent"), false))
        assertEquals("B2, 42, formula, may be out of date", GridSpeech.cell(at, SavedCell(id = "B2", raw = "=6*7", value = "42"), true))
    }
}
