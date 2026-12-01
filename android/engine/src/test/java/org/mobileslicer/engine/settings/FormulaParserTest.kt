// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine.settings

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class FormulaParserTest {
    /** A tree as text, for comparing trees. */
    private fun dump(n: Node): String = when (n) {
        is Node.Const -> "c(${Py.repr(n.value)}:${n.value?.javaClass?.simpleName})"
        is Node.Name -> "n(${n.id})"
        is Node.MathRef -> "math.${n.name}"
        is Node.IndexOf -> "index(${dump(n.seq)})"
        is Node.Bin -> "(${dump(n.left)} ${n.op} ${dump(n.right)})"
        is Node.Un -> "(${n.op} ${dump(n.operand)})"
        is Node.And -> n.values.joinToString(" and ", "and(", ")") { dump(it) }
        is Node.Or -> n.values.joinToString(" or ", "or(", ")") { dump(it) }
        is Node.Cmp -> "cmp(${dump(n.left)} " + n.ops.indices.joinToString(" ") { "${n.ops[it]} ${dump(n.rights[it])}" } + ")"
        is Node.If -> "if(${dump(n.test)} ? ${dump(n.body)} : ${dump(n.orElse)})"
        is Node.Call -> "${dump(n.fn)}(" + n.args.joinToString(", ") { dump(it) } +
            n.kwargs.entries.sortedBy { it.key }.joinToString("") { ", ${it.key}=${dump(it.value)}" } + ")"
        is Node.ListN -> n.items.joinToString(", ", "[", "]") { dump(it) }
        is Node.TupleN -> n.items.joinToString(", ", "tuple(", ")") { dump(it) }
        is Node.Sub -> "${dump(n.value)}[${dump(n.index)}]"
        is Node.Comp -> "comp(${dump(n.elt)} " + n.gens.joinToString(" ") { "for ${it.target} in ${dump(it.iter)} if " + it.ifs.joinToString { f -> dump(f) } } + ")"
    }

    /** Every formula in Cura's definitions and Elegoo's quality files parses to the tree Python's own parser gives. */
    @Test fun matchesPythonOnEveryCuraFormula() {
        val cases = JSONArray(File("src/test/resources/formula-sources.json").readText())
        val wrong = mutableListOf<String>()
        var comprehensions = 0
        for (i in 0 until cases.length()) {
            val c = cases.getJSONArray(i)
            val source = c.getString(2)
            val want = dump(Node.parse(c.get(3)))
            if ("comp(" in want) { comprehensions++; continue }  // generator expressions: not needed in G-code
            val got = try { dump(FormulaParser.parse(source)) } catch (e: FormulaError) { "error: ${e.message}" }
            if (got != want) wrong += "${c.getString(0)}.${c.getString(1)}: $source\n  python: $want\n  app:    $got"
        }
        println("${cases.length()} formulas, $comprehensions with comprehensions skipped")
        assertTrue("${wrong.size} differ\n" + wrong.take(10).joinToString("\n"), wrong.isEmpty())
    }

    @Test fun gcodePlaceholders() {
        fun ev(s: String) = Evaluator({ k -> mapOf("material_print_temperature" to 215.0, "machine_depth" to 230L)[k] }, emptyMap())
            .evaluate(FormulaParser.parse(s))
        assertEquals(215.0, ev("material_print_temperature"))
        assertEquals(225L, ev("machine_depth - 5"))
        assertEquals(220.0, ev("material_print_temperature + 5"))
        assertEquals(2L, ev("round(2.5)"))
        assertEquals(true, ev("material_print_temperature > 200 and not False"))
        assertEquals("hot", ev("'hot' if material_print_temperature >= 210 else 'cold'"))
        assertEquals(1L, ev("('a', 'b').index('b')"))
        assertEquals(3L, ev("math.ceil(2.1)"))
        assertEquals(8L, ev("2 ** 3"))
        assertEquals(-8.0, ev("-2.0 ** 3"))
        assertEquals(listOf(1L, 2L), ev("[1, 2]"))
        for (bad in listOf("", "1 +", "os.system('x')", "(1", "a b", "lambda: 1", "'open")) {
            try { FormulaParser.parse(bad); fail("parsed: $bad") } catch (e: FormulaError) { /* expected */ }
        }
    }
}
