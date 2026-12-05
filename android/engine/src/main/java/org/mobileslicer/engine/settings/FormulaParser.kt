// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine.settings

/**
 * Parses the subset of Python expressions Cura uses in formulas and in {placeholders} of start
 * and end G-code, into the same [Node] trees profiles/build_profiles.py ships pre-parsed.
 * Needed for G-code the user edits (M9): its placeholders weren't seen by the desktop script.
 *
 * Grammar, lowest precedence first: x if c else y; or; and; not; comparisons (chained, with
 * in / not in); + -; * / // %; unary - +; **; calls, subscripts and attributes (math.x and
 * (tuple).index only); literals, names, (parenthesised) tuples and [lists]. Comprehensions and
 * lambdas aren't accepted.
 */
class FormulaParser private constructor(private val src: String) {
    private sealed interface Tok {
        data class Num(val value: Any) : Tok
        data class Str(val value: String) : Tok
        data class Name(val id: String) : Tok
        data class Op(val op: String) : Tok
        data object End : Tok
    }

    private val toks = tokenize()
    private var pos = 0

    private fun peek(): Tok = toks[pos]
    private fun next(): Tok = toks[pos++]
    private fun isOp(op: String) = (peek() as? Tok.Op)?.op == op
    private fun isWord(w: String) = (peek() as? Tok.Name)?.id == w
    private fun expectOp(op: String) {
        if (!isOp(op)) throw FormulaError("expected '$op' in \"$src\"")
        pos++
    }

    private fun expression(): Node {
        val body = orExpr()
        if (isWord("if")) {
            pos++
            val test = orExpr()
            if (!isWord("else")) throw FormulaError("expected 'else' in \"$src\"")
            pos++
            return Node.If(test, body, expression())
        }
        return body
    }

    private fun orExpr(): Node {
        val items = mutableListOf(andExpr())
        while (isWord("or")) { pos++; items += andExpr() }
        return if (items.size == 1) items[0] else Node.Or(items)
    }

    private fun andExpr(): Node {
        val items = mutableListOf(notExpr())
        while (isWord("and")) { pos++; items += notExpr() }
        return if (items.size == 1) items[0] else Node.And(items)
    }

    private fun notExpr(): Node {
        if (isWord("not")) { pos++; return Node.Un("not", notExpr()) }
        return comparison()
    }

    private fun comparison(): Node {
        val left = arith()
        val ops = mutableListOf<String>()
        val rights = mutableListOf<Node>()
        while (true) {
            val op = when {
                peek().let { it is Tok.Op && it.op in COMPARE } -> (next() as Tok.Op).op
                isWord("in") -> { pos++; "in" }
                isWord("not") && (toks.getOrNull(pos + 1) as? Tok.Name)?.id == "in" -> { pos += 2; "not in" }
                else -> break
            }
            ops += op
            rights += arith()
        }
        return if (ops.isEmpty()) left else Node.Cmp(left, ops, rights)
    }

    private fun arith(): Node {
        var left = term()
        while (isOp("+") || isOp("-")) {
            val op = (next() as Tok.Op).op
            left = Node.Bin(op, left, term())
        }
        return left
    }

    private fun term(): Node {
        var left = factor()
        while (isOp("*") || isOp("/") || isOp("//") || isOp("%")) {
            val op = (next() as Tok.Op).op
            left = Node.Bin(op, left, factor())
        }
        return left
    }

    private fun factor(): Node {
        if (isOp("-") || isOp("+")) {
            val op = (next() as Tok.Op).op
            return Node.Un(op, factor())
        }
        return power()
    }

    private fun power(): Node {
        val base = postfix()
        if (isOp("**")) { pos++; return Node.Bin("**", base, factor()) }
        return base
    }

    private fun postfix(): Node {
        var n = atom()
        while (true) {
            n = when {
                isOp("(") -> {
                    pos++
                    val args = mutableListOf<Node>()
                    val kwargs = LinkedHashMap<String, Node>()
                    while (!isOp(")")) {
                        val t = peek()
                        if (t is Tok.Name && (toks.getOrNull(pos + 1) as? Tok.Op)?.op == "=") {
                            pos += 2
                            kwargs[t.id] = expression()
                        } else {
                            args += expression()
                        }
                        if (!isOp(")")) expectOp(",")
                    }
                    pos++
                    Node.Call(n, args, kwargs)
                }
                isOp("[") -> { pos++; val i = expression(); expectOp("]"); Node.Sub(n, i) }
                isOp(".") -> {
                    pos++
                    val attr = (next() as? Tok.Name)?.id ?: throw FormulaError("expected a name after '.' in \"$src\"")
                    when {
                        n is Node.Name && n.id == "math" -> Node.MathRef(attr)
                        attr == "index" && (n is Node.TupleN || n is Node.ListN) -> Node.IndexOf(n)
                        else -> throw FormulaError("'.$attr' isn't allowed in \"$src\"")
                    }
                }
                else -> return n
            }
        }
    }

    private fun atom(): Node = when (val t = next()) {
        is Tok.Num -> Node.Const(t.value)
        is Tok.Str -> {
            // Adjacent string literals join, as in Python.
            val sb = StringBuilder(t.value)
            while (peek() is Tok.Str) sb.append((next() as Tok.Str).value)
            Node.Const(sb.toString())
        }
        is Tok.Name -> when (t.id) {
            "True" -> Node.Const(true)
            "False" -> Node.Const(false)
            "None" -> Node.Const(null)
            "lambda", "for", "if", "else", "and", "or", "not", "in" -> throw FormulaError("unexpected '${t.id}' in \"$src\"")
            else -> Node.Name(t.id)
        }
        is Tok.Op -> when (t.op) {
            "(" -> {
                if (isOp(")")) { pos++; Node.TupleN(emptyList()) }
                else {
                    val first = expression()
                    if (isOp(")")) { pos++; first }
                    else {
                        val items = mutableListOf(first)
                        while (isOp(",")) {
                            pos++
                            if (isOp(")")) break
                            items += expression()
                        }
                        expectOp(")")
                        Node.TupleN(items)
                    }
                }
            }
            "[" -> {
                val items = mutableListOf<Node>()
                while (!isOp("]")) {
                    items += expression()
                    if (isWord("for")) throw FormulaError("list comprehensions aren't supported in \"$src\"")
                    if (!isOp("]")) expectOp(",")
                }
                pos++
                Node.ListN(items)
            }
            else -> throw FormulaError("unexpected '${t.op}' in \"$src\"")
        }
        Tok.End -> throw FormulaError("\"$src\" ends too soon")
    }

    private fun tokenize(): List<Tok> {
        val out = ArrayList<Tok>()
        var i = 0
        val s = src
        while (i < s.length) {
            val c = s[i]
            when {
                c.isWhitespace() -> i++
                c.isDigit() || (c == '.' && i + 1 < s.length && s[i + 1].isDigit()) -> {
                    val start = i
                    var float = false
                    while (i < s.length && (s[i].isDigit() || s[i] == '_')) i++
                    if (i < s.length && s[i] == '.') { float = true; i++; while (i < s.length && (s[i].isDigit() || s[i] == '_')) i++ }
                    if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                        float = true; i++
                        if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                        while (i < s.length && s[i].isDigit()) i++
                    }
                    val text = s.substring(start, i).replace("_", "")
                    out += Tok.Num(if (float) text.toDouble() else (text.toLongOrNull() ?: throw FormulaError("number too large in \"$src\"")))
                }
                c.isLetter() || c == '_' -> {
                    val start = i
                    while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
                    out += Tok.Name(s.substring(start, i))
                }
                c == '\'' || c == '"' -> {
                    val sb = StringBuilder()
                    i++
                    while (true) {
                        if (i >= s.length) throw FormulaError("unclosed string in \"$src\"")
                        val ch = s[i++]
                        if (ch == c) break
                        if (ch == '\\' && i < s.length) {
                            sb.append(when (val e = s[i++]) { 'n' -> '\n'; 't' -> '\t'; 'r' -> '\r'; else -> e })
                        } else sb.append(ch)
                    }
                    out += Tok.Str(sb.toString())
                }
                else -> {
                    val op = OPS.firstOrNull { s.startsWith(it, i) } ?: throw FormulaError("unexpected '$c' in \"$src\"")
                    out += Tok.Op(op)
                    i += op.length
                }
            }
        }
        out += Tok.End
        return out
    }

    companion object {
        private val COMPARE = setOf("==", "!=", "<", "<=", ">", ">=")
        // Longest first, so "**" wins over "*".
        private val OPS = listOf("**", "//", "==", "!=", "<=", ">=", "+", "-", "*", "/", "%", "<", ">", "(", ")", "[", "]", ",", ".", "=")

        fun parse(text: String): Node {
            val p = FormulaParser(text.trim())
            val n = p.expression()
            if (p.peek() != Tok.End) throw FormulaError("unexpected text after the expression in \"$text\"")
            return n
        }
    }
}
