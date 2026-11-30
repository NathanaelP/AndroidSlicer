// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine.settings

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.floor

/**
 * Python value semantics for Cura's setting formulas.
 *
 * Values are Kotlin objects standing in for Python ones: null (None), Boolean, Long (int),
 * Double (float), String, List (list) and [PyTuple] (tuple). The profiles are built on a desktop
 * by Python, and the engine receives each value as Python's str(value); matching that text
 * exactly (e.g. "15.0" against "15") is what lets the app reproduce the desktop profiles.
 */
class FormulaError(message: String) : Exception(message)

data class PyTuple(val items: List<Any?>)

/** A callable: a built-in or one of Cura's formula functions. */
fun interface PyFn {
    fun call(args: List<Any?>, kwargs: Map<String, Any?>): Any?
}

object Py {
    fun truthy(v: Any?): Boolean = when (v) {
        null -> false
        is Boolean -> v
        is Long -> v != 0L
        is Double -> v != 0.0
        is String -> v.isNotEmpty()
        is List<*> -> v.isNotEmpty()
        is PyTuple -> v.items.isNotEmpty()
        else -> true
    }

    private fun isNum(v: Any?) = v is Long || v is Double || v is Boolean

    /** int-like (int or bool) as Long. */
    private fun asLong(v: Any?): Long = when (v) {
        is Long -> v
        is Boolean -> if (v) 1L else 0L
        else -> throw FormulaError("not an integer: ${repr(v)}")
    }

    fun asDouble(v: Any?): Double = when (v) {
        is Double -> v
        is Long -> v.toDouble()
        is Boolean -> if (v) 1.0 else 0.0
        else -> throw FormulaError("not a number: ${repr(v)}")
    }

    private fun bothInt(a: Any?, b: Any?) = (a is Long || a is Boolean) && (b is Long || b is Boolean)

    fun binary(op: String, a: Any?, b: Any?): Any? {
        when (op) {
            "+" -> {
                if (a is String && b is String) return a + b
                if (a is List<*> && b is List<*>) return a + b
                if (a is PyTuple && b is PyTuple) return PyTuple(a.items + b.items)
            }
            "*" -> {
                if (a is String && (b is Long || b is Boolean)) return a.repeat(asLong(b).coerceAtLeast(0).toInt())
                if (a is List<*> && (b is Long || b is Boolean)) return (0 until asLong(b).coerceAtLeast(0)).flatMap { a }
            }
        }
        if (!isNum(a) || !isNum(b)) throw FormulaError("unsupported operands for $op: ${repr(a)}, ${repr(b)}")
        val ints = bothInt(a, b)
        return when (op) {
            "+" -> if (ints) asLong(a) + asLong(b) else asDouble(a) + asDouble(b)
            "-" -> if (ints) asLong(a) - asLong(b) else asDouble(a) - asDouble(b)
            "*" -> if (ints) asLong(a) * asLong(b) else asDouble(a) * asDouble(b)
            "/" -> {
                val d = asDouble(b)
                if (d == 0.0) throw FormulaError("division by zero")
                asDouble(a) / d
            }
            "//" -> if (ints) {
                val d = asLong(b)
                if (d == 0L) throw FormulaError("division by zero")
                Math.floorDiv(asLong(a), d)
            } else {
                val d = asDouble(b)
                if (d == 0.0) throw FormulaError("division by zero")
                floor(asDouble(a) / d)
            }
            "%" -> if (ints) {
                val d = asLong(b)
                if (d == 0L) throw FormulaError("modulo by zero")
                Math.floorMod(asLong(a), d)
            } else {
                val x = asDouble(a)
                val d = asDouble(b)
                if (d == 0.0) throw FormulaError("modulo by zero")
                x - d * floor(x / d)
            }
            "**" -> if (ints && asLong(b) >= 0) {
                var r = 1L
                repeat(asLong(b).toInt()) { r *= asLong(a) }
                r
            } else Math.pow(asDouble(a), asDouble(b))
            else -> throw FormulaError("unknown operator $op")
        }
    }

    fun unary(op: String, v: Any?): Any? = when (op) {
        "not" -> !truthy(v)
        "-" -> when (v) {
            is Long -> -v
            is Boolean -> if (v) -1L else 0L
            is Double -> -v
            else -> throw FormulaError("bad operand for -: ${repr(v)}")
        }
        "+" -> when (v) {
            is Boolean -> if (v) 1L else 0L
            is Long, is Double -> v
            else -> throw FormulaError("bad operand for +: ${repr(v)}")
        }
        else -> throw FormulaError("unknown operator $op")
    }

    fun eq(a: Any?, b: Any?): Boolean = when {
        isNum(a) && isNum(b) -> if (bothInt(a, b)) asLong(a) == asLong(b) else asDouble(a) == asDouble(b)
        a is String && b is String -> a == b
        a is List<*> && b is List<*> -> a.size == b.size && a.indices.all { eq(a[it], b[it]) }
        a is PyTuple && b is PyTuple -> eq(a.items, b.items)
        a == null && b == null -> true
        else -> false
    }

    /** Python's ordering: numbers, strings, and lists/tuples element by element. */
    fun compare(a: Any?, b: Any?): Int = when {
        isNum(a) && isNum(b) -> if (bothInt(a, b)) asLong(a).compareTo(asLong(b)) else asDouble(a).compareTo(asDouble(b))
        a is String && b is String -> a.compareTo(b)
        a is List<*> && b is List<*> -> compareSeq(a, b)
        a is PyTuple && b is PyTuple -> compareSeq(a.items, b.items)
        else -> throw FormulaError("can't order ${repr(a)} and ${repr(b)}")
    }

    private fun compareSeq(a: List<*>, b: List<*>): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            if (!eq(a[i], b[i])) return compare(a[i], b[i])
        }
        return a.size.compareTo(b.size)
    }

    fun compareOp(op: String, a: Any?, b: Any?): Boolean = when (op) {
        "==" -> eq(a, b)
        "!=" -> !eq(a, b)
        "<" -> compare(a, b) < 0
        "<=" -> compare(a, b) <= 0
        ">" -> compare(a, b) > 0
        ">=" -> compare(a, b) >= 0
        "in" -> contains(b, a)
        "not in" -> !contains(b, a)
        else -> throw FormulaError("unknown comparison $op")
    }

    fun contains(container: Any?, item: Any?): Boolean = when (container) {
        is List<*> -> container.any { eq(it, item) }
        is PyTuple -> container.items.any { eq(it, item) }
        is String -> if (item is String) container.contains(item) else throw FormulaError("'in <string>' needs a string")
        else -> throw FormulaError("can't search in ${repr(container)}")
    }

    fun iterate(v: Any?): List<Any?> = when (v) {
        is List<*> -> v
        is PyTuple -> v.items
        is String -> v.map { it.toString() }
        else -> throw FormulaError("not iterable: ${repr(v)}")
    }

    fun subscript(v: Any?, index: Any?): Any? {
        val seq: List<Any?> = when (v) {
            is List<*> -> v
            is PyTuple -> v.items
            is String -> v.map { it.toString() }
            else -> throw FormulaError("not subscriptable: ${repr(v)}")
        }
        var i = asLong(index)
        if (i < 0) i += seq.size
        if (i < 0 || i >= seq.size) throw FormulaError("index out of range")
        return seq[i.toInt()]
    }

    // ------------------------------------------------------------------ str() and repr()

    fun str(v: Any?): String = if (v is String) v else repr(v)

    fun repr(v: Any?): String = when (v) {
        null -> "None"
        is Boolean -> if (v) "True" else "False"
        is Long -> v.toString()
        is Double -> floatRepr(v)
        is String -> stringRepr(v)
        is List<*> -> v.joinToString(", ", "[", "]") { repr(it) }
        is PyTuple -> if (v.items.size == 1) "(${repr(v.items[0])},)" else v.items.joinToString(", ", "(", ")") { repr(it) }
        is PyFn -> "<function>"
        else -> v.toString()
    }

    /** Python's repr(float): the shortest digits that read back as the same double. */
    fun floatRepr(d: Double): String {
        if (d.isNaN()) return "nan"
        if (d.isInfinite()) return if (d > 0) "inf" else "-inf"
        if (d == 0.0) return if (1.0 / d < 0) "-0.0" else "0.0"
        val exact = BigDecimal(d)
        var bd = exact
        for (p in 1..17) {
            val r = exact.round(MathContext(p, RoundingMode.HALF_EVEN))
            if (r.toDouble() == d) { bd = r; break }
        }
        bd = bd.stripTrailingZeros()
        val digits = bd.unscaledValue().abs().toString()
        val exp = digits.length - 1 - bd.scale()  // decimal exponent of the first digit
        val sign = if (d < 0) "-" else ""
        return if (exp in -4..15) {
            val plain = bd.abs().toPlainString()
            sign + if ('.' in plain) plain else "$plain.0"
        } else {
            val mantissa = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
            val e = if (exp < 0) "-" + (-exp).toString().padStart(2, '0') else "+" + exp.toString().padStart(2, '0')
            "$sign${mantissa}e$e"
        }
    }

    fun stringRepr(s: String): String {
        val quote = if ('\'' in s && '"' !in s) '"' else '\''
        val sb = StringBuilder().append(quote)
        for (c in s) {
            when {
                c == quote || c == '\\' -> sb.append('\\').append(c)
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c.code < 0x20 || c.code == 0x7f -> sb.append("\\x").append(c.code.toString(16).padStart(2, '0'))
                else -> sb.append(c)
            }
        }
        return sb.append(quote).toString()
    }

    /** Python's "{:g}" for the profile name, e.g. 0.15 -> "0.15". */
    fun g(d: Double): String {
        val bd = BigDecimal(d).round(MathContext(6, RoundingMode.HALF_EVEN)).stripTrailingZeros()
        return if (bd.signum() == 0) "0" else bd.toPlainString()
    }
}
