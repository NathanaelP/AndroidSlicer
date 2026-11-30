// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine.settings

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * A parsed Cura formula. profiles/build_profiles.py parses each formula with Python's own parser
 * and ships the tree as JSON ([kind, ...]); this mirrors the Python Evaluator there, node for node.
 */
sealed interface Node {
    class Const(val value: Any?) : Node
    class Name(val id: String) : Node
    class MathRef(val name: String) : Node
    class IndexOf(val seq: Node) : Node
    class Bin(val op: String, val left: Node, val right: Node) : Node
    class Un(val op: String, val operand: Node) : Node
    class And(val values: List<Node>) : Node
    class Or(val values: List<Node>) : Node
    class Cmp(val left: Node, val ops: List<String>, val rights: List<Node>) : Node
    class If(val test: Node, val body: Node, val orElse: Node) : Node
    class Call(val fn: Node, val args: List<Node>, val kwargs: Map<String, Node>) : Node
    class ListN(val items: List<Node>) : Node
    class TupleN(val items: List<Node>) : Node
    class Sub(val value: Node, val index: Node) : Node
    class Gen(val target: String, val iter: Node, val ifs: List<Node>)
    class Comp(val elt: Node, val gens: List<Gen>) : Node

    companion object {
        fun parse(json: Any?): Node {
            val a = json as? JSONArray ?: throw FormulaError("bad formula tree: $json")
            fun n(i: Int) = parse(a.get(i))
            fun list(i: Int) = a.getJSONArray(i).let { arr -> List(arr.length()) { parse(arr.get(it)) } }
            fun strings(i: Int) = a.getJSONArray(i).let { arr -> List(arr.length()) { arr.getString(it) } }
            return when (val kind = a.getString(0)) {
                "c" -> Const(jsonValue(a.opt(1)))
                "n" -> Name(a.getString(1))
                "math" -> MathRef(a.getString(1))
                "index" -> IndexOf(n(1))
                "bin" -> Bin(a.getString(1), n(2), n(3))
                "un" -> Un(a.getString(1), n(2))
                "and" -> And(list(1))
                "or" -> Or(list(1))
                "cmp" -> Cmp(n(1), strings(2), list(3))
                "if" -> If(n(1), n(2), n(3))
                "call" -> {
                    val kw = a.getJSONObject(3)
                    Call(n(1), list(2), kw.keys().asSequence().associateWith { parse(kw.get(it)) })
                }
                "list" -> ListN(list(1))
                "tuple" -> TupleN(list(1))
                "sub" -> Sub(n(1), n(2))
                "comp" -> {
                    val gens = a.getJSONArray(2)
                    Comp(n(1), List(gens.length()) { i ->
                        val g = gens.getJSONArray(i)
                        val ifs = g.getJSONArray(2)
                        Gen(g.getString(0), parse(g.get(1)), List(ifs.length()) { parse(ifs.get(it)) })
                    })
                }
                else -> throw FormulaError("unknown formula node $kind")
            }
        }

        /** A JSON value as a Python-like value: whole numbers stay ints, numbers with a point are floats. */
        fun jsonValue(v: Any?): Any? = when (v) {
            null, JSONObject.NULL -> null
            is Boolean, is String -> v
            is Int -> v.toLong()
            is Long -> v
            is BigInteger -> v.toLong()
            is Double -> v
            is Float -> v.toDouble()
            is BigDecimal -> v.toDouble()
            is Number -> v.toDouble()
            is JSONArray -> List(v.length()) { jsonValue(v.get(it)) }
            else -> throw FormulaError("unexpected JSON value $v")
        }
    }
}

/** Interprets [Node]s. Names not bound locally or to a function are settings, read through [lookup]. */
class Evaluator(private val lookup: (String) -> Any?, functions: Map<String, PyFn>) {
    private val functions: Map<String, PyFn> = BUILTINS + functions

    fun evaluate(node: Node): Any? = eval(node, emptyMap())

    private fun eval(n: Node, local: Map<String, Any?>): Any? = when (n) {
        is Node.Const -> n.value
        is Node.Name -> when {
            n.id in local -> local[n.id]
            n.id in functions -> functions[n.id]
            else -> lookup(n.id)
        }
        is Node.MathRef -> MATH[n.name] ?: throw FormulaError("math.${n.name} not allowed")
        is Node.IndexOf -> {
            val seq = Py.iterate(eval(n.seq, local))
            PyFn { args, _ ->
                val i = seq.indexOfFirst { Py.eq(it, args.firstOrNull()) }
                if (i < 0) throw FormulaError("${Py.repr(args.firstOrNull())} is not in the sequence")
                i.toLong()
            }
        }
        is Node.Bin -> Py.binary(n.op, eval(n.left, local), eval(n.right, local))
        is Node.Un -> Py.unary(n.op, eval(n.operand, local))
        is Node.And -> {
            var v: Any? = true
            for (x in n.values) {
                v = eval(x, local)
                if (!Py.truthy(v)) break
            }
            v
        }
        is Node.Or -> {
            var v: Any? = false
            for (x in n.values) {
                v = eval(x, local)
                if (Py.truthy(v)) break
            }
            v
        }
        is Node.Cmp -> {
            var left = eval(n.left, local)
            var ok = true
            for (i in n.ops.indices) {
                val right = eval(n.rights[i], local)
                if (!Py.compareOp(n.ops[i], left, right)) { ok = false; break }
                left = right
            }
            ok
        }
        is Node.If -> eval(if (Py.truthy(eval(n.test, local))) n.body else n.orElse, local)
        is Node.Call -> {
            val fn = eval(n.fn, local) as? PyFn ?: throw FormulaError("not callable")
            fn.call(n.args.map { eval(it, local) }, n.kwargs.mapValues { eval(it.value, local) })
        }
        is Node.ListN -> n.items.map { eval(it, local) }
        is Node.TupleN -> PyTuple(n.items.map { eval(it, local) })
        is Node.Sub -> Py.subscript(eval(n.value, local), eval(n.index, local))
        is Node.Comp -> {
            val out = ArrayList<Any?>()
            fun loop(i: Int, scope: Map<String, Any?>) {
                if (i == n.gens.size) { out += eval(n.elt, scope); return }
                val g = n.gens[i]
                for (item in Py.iterate(eval(g.iter, scope))) {
                    val inner = scope + (g.target to item)
                    if (g.ifs.all { Py.truthy(eval(it, inner)) }) loop(i + 1, inner)
                }
            }
            loop(0, local)
            out
        }
    }

    companion object {
        private fun fn1(f: (Any?) -> Any?) = PyFn { args, _ ->
            if (args.size != 1) throw FormulaError("expected one argument")
            f(args[0])
        }

        private fun num(f: (Double) -> Double) = fn1 { f(Py.asDouble(it)) }

        private fun extreme(sign: Int) = PyFn { args, kw ->
            val items = if (args.size == 1) Py.iterate(args[0]) else args
            if (items.isEmpty()) throw FormulaError("max()/min() of an empty sequence")
            val key = kw["key"] as PyFn?
            val keyOf = { x: Any? -> key?.call(listOf(x), emptyMap()) ?: x }
            var best = items[0]
            var bestKey = keyOf(best)
            for (x in items.drop(1)) {
                val k = keyOf(x)
                if (Py.compare(k, bestKey) * sign > 0) { best = x; bestKey = k }
            }
            best
        }

        private fun round(args: List<Any?>): Any? {
            val x = args[0]
            val digits = args.getOrNull(1)
            if (digits == null) {
                return when (x) {
                    is Long -> x
                    is Boolean -> if (x) 1L else 0L
                    else -> BigDecimal(Py.asDouble(x)).setScale(0, RoundingMode.HALF_EVEN).toLong()
                }
            }
            val n = (digits as? Long ?: throw FormulaError("round() digits must be an int")).toInt()
            return when (x) {
                is Long, is Boolean -> x.let { if (it is Boolean) (if (it) 1L else 0L) else it }
                else -> {
                    val d = Py.asDouble(x)
                    if (d.isNaN() || d.isInfinite()) d else BigDecimal(d).setScale(n, RoundingMode.HALF_EVEN).toDouble()
                }
            }
        }

        val BUILTINS: Map<String, PyFn> = mapOf(
            "max" to extreme(1),
            "min" to extreme(-1),
            "round" to PyFn { args, _ -> round(args) },
            "sum" to PyFn { args, _ -> Py.iterate(args[0]).fold<Any?, Any?>(args.getOrNull(1) ?: 0L) { acc, v -> Py.binary("+", acc, v) } },
            "len" to fn1 { v ->
                when (v) {
                    is String -> v.length.toLong()
                    else -> Py.iterate(v).size.toLong()
                }
            },
            "int" to fn1 { v ->
                when (v) {
                    is Long -> v
                    is Boolean -> if (v) 1L else 0L
                    is Double -> if (v.isNaN() || v.isInfinite()) throw FormulaError("int() of $v") else v.toLong()
                    is String -> v.trim().replace("_", "").toLongOrNull() ?: throw FormulaError("int() of ${Py.repr(v)}")
                    else -> throw FormulaError("int() of ${Py.repr(v)}")
                }
            },
            "float" to fn1 { v ->
                when (v) {
                    is String -> when (val t = v.trim().lowercase()) {
                        "inf", "+inf", "infinity" -> Double.POSITIVE_INFINITY
                        "-inf", "-infinity" -> Double.NEGATIVE_INFINITY
                        "nan" -> Double.NaN
                        else -> t.replace("_", "").toDoubleOrNull() ?: throw FormulaError("float() of ${Py.repr(v)}")
                    }
                    else -> Py.asDouble(v)
                }
            },
            "str" to fn1 { Py.str(it) },
            "bool" to fn1 { Py.truthy(it) },
            "any" to fn1 { v -> Py.iterate(v).any { Py.truthy(it) } },
            "all" to fn1 { v -> Py.iterate(v).all { Py.truthy(it) } },
            "abs" to fn1 { v ->
                when (v) {
                    is Long -> abs(v)
                    is Boolean -> if (v) 1L else 0L
                    else -> abs(Py.asDouble(v))
                }
            },
            "map" to PyFn { args, _ ->
                val f = args[0] as? PyFn ?: throw FormulaError("map() needs a function")
                Py.iterate(args[1]).map { f.call(listOf(it), emptyMap()) }
            },
            "list" to fn1 { Py.iterate(it).toList() },
            "sorted" to PyFn { args, kw ->
                val key = kw["key"] as PyFn?
                val keyed = Py.iterate(args[0]).map { (key?.call(listOf(it), emptyMap()) ?: it) to it }
                val sorted = keyed.sortedWith { a, b -> Py.compare(a.first, b.first) }.map { it.second }
                if (Py.truthy(kw["reverse"])) sorted.reversed() else sorted
            },
        )

        val MATH: Map<String, Any> = mapOf(
            "ceil" to fn1 { ceil(Py.asDouble(it)).let { d -> if (it is Long) it else d.toLong() } },
            "floor" to fn1 { floor(Py.asDouble(it)).let { d -> if (it is Long) it else d.toLong() } },
            "sqrt" to num { Math.sqrt(it) },
            "tan" to num { Math.tan(it) },
            "atan" to num { Math.atan(it) },
            "sin" to num { Math.sin(it) },
            "cos" to num { Math.cos(it) },
            "radians" to num { Math.toRadians(it) },
            "degrees" to num { Math.toDegrees(it) },
            "exp" to num { Math.exp(it) },
            "fabs" to num { abs(it) },
            "log" to PyFn { args, _ ->
                val x = Py.asDouble(args[0])
                if (args.size > 1) Math.log(x) / Math.log(Py.asDouble(args[1])) else Math.log(x)
            },
            "pi" to Math.PI,
        )
    }
}
