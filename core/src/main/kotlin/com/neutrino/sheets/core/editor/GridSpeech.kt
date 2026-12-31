package com.neutrino.sheets.core.editor

import com.neutrino.sheets.core.workbook.CellAddress
import com.neutrino.sheets.core.workbook.CellFormatter
import com.neutrino.sheets.core.workbook.FormulaReferences
import com.neutrino.sheets.core.workbook.SavedCell

/** What a screen reader says about a cell of the grid. */
object GridSpeech {
    /** "B2, 42, formula": where, then what, then what a sighted person gets from the formula bar and the orange corner. */
    fun cell(address: CellAddress, cell: SavedCell?, outOfDate: Boolean): String {
        val raw = cell?.raw.orEmpty()
        val shown = cell?.let { CellFormatter.display(it.value ?: raw, it.cellStyle) }.orEmpty()
        return listOfNotNull(address.id, shown.ifBlank { "empty" }, "formula".takeIf { FormulaReferences.isFormula(raw) }, "may be out of date".takeIf { outOfDate }).joinToString(", ")
    }
}
