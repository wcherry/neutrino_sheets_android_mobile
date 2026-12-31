package com.neutrino.sheets.ui.editor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.horizontalScrollAxisRange
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.verticalScrollAxisRange
import androidx.compose.ui.unit.Constraints
import com.neutrino.sheets.core.editor.FrozenPanes
import com.neutrino.sheets.core.editor.GridGeometry
import com.neutrino.sheets.core.editor.GridSpeech
import com.neutrino.sheets.core.workbook.CellAddress
import com.neutrino.sheets.core.workbook.CellRange
import com.neutrino.sheets.core.workbook.SheetData
import com.neutrino.sheets.core.workbook.SheetSelection
import kotlin.math.roundToInt

/** Where the grid is on screen, in pixels: what [SheetGrid] draws by. */
internal class GridPlacement(
    val scale: Double, val scrollX: Float, val scrollY: Float,
    val headerWidth: Float, val headerHeight: Float, val width: Float, val height: Float,
    val maxScrollX: Float, val maxScrollY: Float,
)

/**
 * The cells and headers in view, for TalkBack, Voice Access and Switch Access: the grid is drawn, so
 * without this there is nothing in it for them to find. Each is an empty box over what is drawn there.
 *
 * What a finger does by dragging is an action here, since none of those gestures reach the grid while
 * TalkBack is on. Only composed while something of the kind is.
 */
@Composable
internal fun GridSemantics(
    sheet: SheetData, geometry: GridGeometry, selection: SheetSelection?, frozen: FrozenPanes, editable: Boolean,
    uncalculated: Set<String>, filteredColumns: Set<Int>, at: GridPlacement,
    onTap: (GridHit) -> Unit, onEdit: (CellAddress) -> Unit, onExtend: (CellAddress, CellAddress) -> Unit,
    onFill: (CellRange) -> Unit, onScroll: (Float, Float) -> Unit,
) {
    if (at.width <= at.headerWidth || at.height <= at.headerHeight) return
    val s = at.scale
    val fw = geometry.x(frozen.columns + 1) * s
    val fh = geometry.y(frozen.rows + 1) * s
    val columns = (1..frozen.columns).toList() + geometry.visibleColumns((fw + at.scrollX) / s, (at.width - at.headerWidth + at.scrollX) / s).filter { it > frozen.columns }
    val rows = (1..frozen.rows).toList() + geometry.visibleRows((fh + at.scrollY) / s, (at.height - at.headerHeight + at.scrollY) / s).filter { it > frozen.rows }
    fun left(column: Int) = at.headerWidth + geometry.x(column) * s - if (column > frozen.columns) at.scrollX.toDouble() else 0.0
    fun top(row: Int) = at.headerHeight + geometry.y(row) * s - if (row > frozen.rows) at.scrollY.toDouble() else 0.0

    Box(Modifier.fillMaxSize().semantics {
        collectionInfo = CollectionInfo(geometry.rows, geometry.columns)
        horizontalScrollAxisRange = ScrollAxisRange({ at.scrollX }, { at.maxScrollX })
        verticalScrollAxisRange = ScrollAxisRange({ at.scrollY }, { at.maxScrollY })
        scrollBy { x, y -> onScroll(x, y); true }
    }) {
        for (column in columns) {
            val x = left(column)
            val width = geometry.x(column + 1) * s - geometry.x(column) * s
            if (width > 0) key("c$column") {
                Place(x, 0.0, width, at.headerHeight.toDouble(), Modifier.semantics {
                    contentDescription = "Column ${CellAddress.columnLetters(column)}" + if (column in filteredColumns) ", filtered" else ""
                    heading()
                    selected = selection?.range?.columns?.contains(column) == true
                    onClick("Select the column") { onTap(GridHit.ColumnHeader(column)); true }
                })
            }
        }
        for (row in rows) {
            val y = top(row)
            val height = geometry.y(row + 1) * s - geometry.y(row) * s
            if (height <= 0) continue
            key("r$row") {
                Place(0.0, y, at.headerWidth.toDouble(), height, Modifier.semantics {
                    contentDescription = "Row $row"
                    heading()
                    selected = selection?.range?.rows?.contains(row) == true
                    onClick("Select the row") { onTap(GridHit.RowHeader(row)); true }
                })
            }
            for (column in columns) {
                val address = CellAddress(column, row)
                val cell = sheet.cells[address.id]
                if (cell?.isMergedAway == true) continue
                val rect = geometry.rect(address, cell?.colSpan ?: 1, cell?.rowSpan ?: 1)
                val width = (rect[2] - rect[0]) * s
                if (width <= 0) continue
                key(address.id) {
                    Place(left(column), y, width, (rect[3] - rect[1]) * s, Modifier.semantics {
                        contentDescription = GridSpeech.cell(address, cell, address.id in uncalculated)
                        collectionItemInfo = CollectionItemInfo(row - 1, cell?.rowSpan ?: 1, column - 1, cell?.colSpan ?: 1)
                        val range = selection?.range
                        // A merged cell is selected as the block it covers.
                        val isOnly = range != null && range.start == address && range.columnCount == (cell?.colSpan ?: 1) && range.rowCount == (cell?.rowSpan ?: 1)
                        val isSelected = range != null && address in range
                        selected = isSelected
                        onClick(if (isOnly && editable) "Edit" else "Select") {
                            if (isOnly && editable) onEdit(address) else onTap(GridHit.Cell(address))
                            true
                        }
                        customActions = buildList {
                            if (editable) add(CustomAccessibilityAction("Edit") { onTap(GridHit.Cell(address)); onEdit(address); true })
                            if (selection != null && range != null && !isSelected) {
                                add(CustomAccessibilityAction("Select from ${selection.anchor.id} to here") { onExtend(selection.anchor, address); true })
                                if (editable) add(CustomAccessibilityAction("Fill from the selection to here") { onFill(fillTarget(range, address)); true })
                            }
                        }
                    })
                }
            }
        }
    }
}

/** A box of an exact size at an exact place. It takes no touches: they go to the grid drawn under it. */
@Composable
private fun Place(x: Double, y: Double, width: Double, height: Double, modifier: Modifier) =
    Box(Modifier.layout { measurable, _ ->
        val size = Constraints.fixed(width.roundToInt().coerceAtLeast(1), height.roundToInt().coerceAtLeast(1))
        val placeable = measurable.measure(size)
        layout(placeable.width, placeable.height) { placeable.place(x.roundToInt(), y.roundToInt()) }
    }.then(modifier))
