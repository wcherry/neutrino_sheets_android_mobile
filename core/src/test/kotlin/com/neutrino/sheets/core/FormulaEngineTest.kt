package com.neutrino.sheets.core

import com.neutrino.sheets.core.workbook.CellChanges
import com.neutrino.sheets.core.workbook.FormulaEngine
import com.neutrino.sheets.core.workbook.SavedCell
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Runs the workbooks in `sheet-formulas`, whose results the web's own code wrote, through the copy
 * of the engine in this app. `specs/sheet-formulas/README.md` in `wcherry/neutrino` describes them.
 */
class FormulaEngineTest {
    @Serializable
    data class Tab(val name: String, val cells: Map<String, List<String>>)

    /** A changed cell is what was typed, or that and a saved result. */
    @Serializable
    data class Edit(val change: Map<String, Map<String, JsonElement>>, val expect: Map<String, Map<String, String>>, val uncalculated: Map<String, List<String>> = emptyMap())

    @Serializable
    data class Workbook(
        val sheets: List<Tab>, val expect: Map<String, Map<String, String>>,
        val uncalculated: Map<String, List<String>> = emptyMap(), val edits: List<Edit> = emptyList(),
    )

    @Test
    fun everyWorkbookComesOutAsItDoesOnTheWeb() = runBlocking {
        val json = Json { ignoreUnknownKeys = true }
        var checked = 0
        for (name in listOf("functions", "dates", "order", "across-sheets", "unsupported")) {
            val workbook = json.decodeFromString(Workbook.serializer(), javaClass.getResource("/sheet-formulas/$name.json")!!.readText())
            val engine = FormulaEngine()
            val values = workbook.sheets.map { tab -> tab.cells.mapValues { it.value[1] }.toMutableMap() }

            fun check(results: FormulaEngine.Results?, expect: Map<String, Map<String, String>>, uncalculated: Map<String, List<String>>, step: String) {
                assertNotNull(step, results)
                workbook.sheets.forEachIndexed { i, tab ->
                    values[i] += results!!.values[i]
                    for ((id, wanted) in expect[tab.name].orEmpty()) {
                        val got = values[i][id].orEmpty()
                        assertTrue("$step ${tab.name}!$id: $got, not $wanted", same(got, wanted))
                        checked++
                    }
                    assertEquals(step, uncalculated[tab.name].orEmpty().toSet(), results.uncalculated[i])
                }
            }

            val tabs = workbook.sheets.map { tab -> tab.name to tab.cells.mapValues { (id, cell) -> SavedCell(id, raw = cell[0], value = cell[1]) } }
            check(engine.open(tabs), workbook.expect, workbook.uncalculated, name)
            workbook.edits.forEachIndexed { number, edit ->
                val changes: List<CellChanges> = workbook.sheets.map { tab ->
                    edit.change[tab.name].orEmpty().mapValues { (id, now) ->
                        val (raw, value) = if (now is JsonArray) now.map { it.jsonPrimitive.content } else listOf(now.jsonPrimitive.content, "")
                        if (raw.isEmpty()) null else SavedCell(id, raw = raw, value = value)
                    }
                }
                changes.forEachIndexed { i, tab -> tab.forEach { (id, cell) -> values[i][id] = cell?.value.orEmpty() } }
                check(engine.edit(changes), edit.expect, edit.uncalculated, "$name, edit ${number + 1}")
            }
        }
        assertTrue("checked $checked", checked > 200)
    }

    /** The last digit of a long division or a power is the processor's to choose. */
    private fun same(got: String, wanted: String): Boolean {
        if (got == wanted) return true
        val a = got.toDoubleOrNull() ?: return false
        val b = wanted.toDoubleOrNull() ?: return false
        return abs(a - b) <= abs(b) * 1e-12
    }
}
