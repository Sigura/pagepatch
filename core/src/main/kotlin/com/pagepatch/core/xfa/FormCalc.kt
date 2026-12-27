package com.pagepatch.core.xfa

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** A FormCalc value: null, a number or a string. Booleans are the numbers 1 and 0. */
sealed class Fc {
    object Null : Fc() { override fun toString() = "null" }
    data class Num(val v: Double) : Fc() { override fun toString() = fcNumText(v) }
    data class Str(val v: String) : Fc() { override fun toString() = v }
}

class FormCalcError(message: String) : Exception(message)

/** How a step of a reference picks among same-named nodes: one by number, or all (`[*]`). */
enum class FcStepKind { CHILD, DESCENDANT, CLASS }

class FcStep(val name: String, val kind: FcStepKind, val index: Int?, val all: Boolean)

/** A node a reference names: its value, which an assignment sets. */
interface FcNode {
    fun get(): Fc
    fun set(v: Fc)
}

/** What a script's references resolve against: the XFA form here, see [runXfaScripts]. */
fun interface FcHost {
    /** The nodes a reference names, or an empty list; [steps] starts with a name, `$`, `$form`, `$data`, `$record` or `!`. */
    fun resolve(steps: List<FcStep>): List<FcNode>

    /** The locales the date and picture functions read, and the script's own locale (null: the default). */
    val locales: XfaLocales get() = XfaLocales(emptyMap())
    val locale: String? get() = null
}

private val NUMBER_TEXT = Regex("^[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?$")

/** FormCalc's number to text: no trailing zeros, at most 15 significant digits, so 0.1 + 0.2 gives "0.3". */
fun fcNumText(v: Double): String {
    if (v.isNaN() || v.isInfinite()) return v.toString()
    if (v == Math.rint(v) && Math.abs(v) < 1e15) return v.toLong().toString()
    return BigDecimal(v).round(MathContext(15, RoundingMode.HALF_UP)).stripTrailingZeros().toPlainString()
}

fun fcNum(v: Fc): Double = when (v) {
    Fc.Null -> 0.0
    is Fc.Num -> v.v
    is Fc.Str -> v.v.trim().takeIf { NUMBER_TEXT.matches(it) }?.toDouble() ?: 0.0
}

fun fcText(v: Fc): String = when (v) {
    Fc.Null -> ""
    is Fc.Num -> fcNumText(v.v)
    is Fc.Str -> v.v
}

private fun bool(b: Boolean) = Fc.Num(if (b) 1.0 else 0.0)

private fun finite(v: Double): Fc.Num = if (v.isFinite()) Fc.Num(v) else throw FormCalcError("The number is out of range")


private enum class T { NUM, STR, NAME, KEYWORD, OP, EOF }

private class Tok(val t: T, val text: String, val pos: Int) {
    fun kw(k: String) = t == T.KEYWORD && text == k
    fun op(o: String) = t == T.OP && text == o
    override fun toString() = if (t == T.EOF) "end of script" else "\"$text\""
}

private val KEYWORDS = setOf(
    "if", "then", "elseif", "else", "endif", "while", "do", "endwhile", "for", "upto", "downto", "step", "endfor",
    "foreach", "in", "func", "endfunc", "var", "break", "continue", "end", "and", "or", "not", "eq", "ne", "lt", "le",
    "gt", "ge", "null",
)

private val OPS = listOf("..", ".#", "==", "<>", "<=", ">=", "(", ")", "[", "]", ",", ".", "=", "<", ">", "+", "-", "*", "/", "&", "|")

private fun lex(src: String): List<Tok> {
    val out = ArrayList<Tok>()
    var i = 0
    while (i < src.length) {
        val c = src[i]
        when {
            c.isWhitespace() -> i++
            // `;` and `//` both start a comment that runs to the end of the line.
            c == ';' || src.startsWith("//", i) -> while (i < src.length && src[i] != '\n') i++
            c == '"' -> {
                val sb = StringBuilder()
                var j = i + 1
                while (true) {
                    if (j >= src.length) throw FormCalcError("Unterminated string")
                    val ch = src[j]
                    if (ch == '"') {
                        if (src.getOrNull(j + 1) == '"') { sb.append('"'); j += 2; continue }
                        j++; break
                    }
                    if (ch == '\\' && src.getOrNull(j + 1) == 'u' && j + 6 <= src.length) {
                        src.substring(j + 2, j + 6).toIntOrNull(16)?.let { sb.append(it.toChar()); j += 6; continue }
                    }
                    sb.append(ch); j++
                }
                out.add(Tok(T.STR, sb.toString(), i)); i = j
            }
            c.isDigit() || (c == '.' && src.getOrNull(i + 1)?.isDigit() == true && out.lastOrNull()?.t != T.NAME) -> {
                val m = Regex("\\d*\\.?\\d*([eE][+-]?\\d+)?").find(src, i)!!
                out.add(Tok(T.NUM, m.value, i)); i += m.value.length
            }
            c.isLetter() || c == '_' || c == '$' || c == '!' -> {
                var j = i + 1
                if (c != '!') while (j < src.length && (src[j].isLetterOrDigit() || src[j] == '_' || src[j] == '$')) j++
                val word = src.substring(i, j)
                out.add(if (word.lowercase() in KEYWORDS) Tok(T.KEYWORD, word.lowercase(), i) else Tok(T.NAME, word, i))
                i = j
            }
            else -> {
                val o = OPS.firstOrNull { src.startsWith(it, i) } ?: throw FormCalcError("Unexpected \"$c\"")
                out.add(Tok(T.OP, o, i)); i += o.length
            }
        }
    }
    out.add(Tok(T.EOF, "", src.length))
    return out
}


private sealed class E
private class Lit(val v: Fc) : E()
private class Seg(val name: String, val kind: FcStepKind, val index: E?, val all: Boolean)
private class Ref(val segs: List<Seg>) : E()
private class Call(val name: String, val args: List<E>) : E()
private class Unary(val op: String, val e: E) : E()
private class Bin(val op: String, val a: E, val b: E) : E()
private class Assign(val target: Ref, val value: E) : E()
private class Block(val body: List<E>) : E()
private class If(val branches: List<Pair<E, List<E>>>, val otherwise: List<E>?) : E()
private class While(val cond: E, val body: List<E>) : E()
private class For(val name: String, val start: E, val end: E, val down: Boolean, val step: E?, val body: List<E>) : E()
private class ForEach(val name: String, val items: List<E>, val body: List<E>) : E()
private class VarDecl(val name: String, val init: E?) : E()
private class Func(val name: String, val params: List<String>, val body: List<E>) : E()
private object Break : E()
private object Continue : E()

private class Parser(src: String) {
    private val toks = lex(src)
    private var p = 0
    private val peek get() = toks[p]
    private fun next() = toks[p++]

    private fun fail(what: String): Nothing = throw FormCalcError("Expected $what, found $peek")
    private fun expectOp(o: String) { if (!peek.op(o)) fail("\"$o\""); p++ }
    private fun expectKw(k: String) { if (!peek.kw(k)) fail("\"$k\""); p++ }
    private fun name(): String { if (peek.t != T.NAME) fail("a name"); return next().text }

    fun script(): List<E> = list(emptySet()).also { if (peek.t != T.EOF) fail("an expression") }

    private fun list(until: Set<String>): List<E> {
        val out = ArrayList<E>()
        while (peek.t != T.EOF && !(peek.t == T.KEYWORD && peek.text in until)) out.add(expr())
        return out
    }

    private fun expr(): E {
        val left = or()
        if (peek.op("=")) {
            p++
            if (left !is Ref) throw FormCalcError("Only a variable or a field can be assigned")
            return Assign(left, expr())
        }
        return left
    }

    private fun binary(ops: Map<String, String>, operand: () -> E): E {
        var a = operand()
        while (true) {
            val t = peek
            val op = (if (t.t == T.OP || t.t == T.KEYWORD) ops[t.text] else null) ?: return a
            p++
            a = Bin(op, a, operand())
        }
    }

    private fun or() = binary(mapOf("|" to "or", "or" to "or")) { and() }
    private fun and() = binary(mapOf("&" to "and", "and" to "and")) { equality() }
    private fun equality() = binary(mapOf("==" to "==", "eq" to "==", "<>" to "<>", "ne" to "<>")) { relational() }
    private fun relational() = binary(mapOf("<" to "<", "lt" to "<", "<=" to "<=", "le" to "<=", ">" to ">", "gt" to ">", ">=" to ">=", "ge" to ">=")) { additive() }
    private fun additive() = binary(mapOf("+" to "+", "-" to "-")) { multiplicative() }
    private fun multiplicative() = binary(mapOf("*" to "*", "/" to "/")) { unary() }

    private fun unary(): E = when {
        peek.op("-") || peek.op("+") -> Unary(next().text, unary())
        peek.kw("not") -> { p++; Unary("not", unary()) }
        else -> primary()
    }

    private fun primary(): E {
        val t = next()
        return when {
            t.t == T.NUM -> Lit(finite(t.text.toDouble()))
            t.t == T.STR -> Lit(Fc.Str(t.text))
            t.kw("null") -> Lit(Fc.Null)
            t.op("(") -> expr().also { expectOp(")") }
            t.kw("if") -> ifExpr()
            t.kw("while") -> {
                expectOp("("); val c = expr(); expectOp(")"); expectKw("do")
                While(c, list(setOf("endwhile"))).also { expectKw("endwhile") }
            }
            t.kw("for") -> forExpr()
            t.kw("foreach") -> {
                val n = name(); expectKw("in"); expectOp("(")
                val items = ArrayList<E>()
                if (!peek.op(")")) { items.add(expr()); while (peek.op(",")) { p++; items.add(expr()) } }
                expectOp(")"); expectKw("do")
                ForEach(n, items, list(setOf("endfor"))).also { expectKw("endfor") }
            }
            t.kw("do") -> Block(list(setOf("end"))).also { expectKw("end") }
            t.kw("var") -> { val n = name(); VarDecl(n, if (peek.op("=")) { p++; expr() } else null) }
            t.kw("func") -> {
                val n = name(); expectOp("(")
                val ps = ArrayList<String>()
                if (!peek.op(")")) { ps.add(name()); while (peek.op(",")) { p++; ps.add(name()) } }
                expectOp(")"); expectKw("do")
                Func(n, ps, list(setOf("endfunc"))).also { expectKw("endfunc") }
            }
            t.kw("break") -> Break
            t.kw("continue") -> Continue
            t.t == T.NAME -> reference(t.text)
            else -> { p--; fail("an expression") }
        }
    }

    private fun ifExpr(): If {
        val branches = ArrayList<Pair<E, List<E>>>()
        expectOp("("); var c = expr(); expectOp(")"); expectKw("then")
        branches.add(c to list(setOf("elseif", "else", "endif")))
        while (peek.kw("elseif")) {
            p++; expectOp("("); c = expr(); expectOp(")"); expectKw("then")
            branches.add(c to list(setOf("elseif", "else", "endif")))
        }
        val otherwise = if (peek.kw("else")) { p++; list(setOf("endif")) } else null
        expectKw("endif")
        return If(branches, otherwise)
    }

    private fun forExpr(): For {
        if (peek.kw("var")) p++
        val n = name(); expectOp("=")
        val start = expr()
        val down = when { peek.kw("upto") -> false; peek.kw("downto") -> true; else -> fail("\"upto\" or \"downto\"") }
        p++
        val end = expr()
        val step = if (peek.kw("step")) { p++; expr() } else null
        expectKw("do")
        return For(n, start, end, down, step, list(setOf("endfor"))).also { expectKw("endfor") }
    }

    private fun reference(first: String): E {
        if (peek.op("(")) {
            p++
            val args = ArrayList<E>()
            if (!peek.op(")")) { args.add(expr()); while (peek.op(",")) { p++; args.add(expr()) } }
            expectOp(")")
            return Call(first, args)
        }
        val segs = arrayListOf(Seg(first, FcStepKind.CHILD, null, false))
        while (true) {
            when {
                peek.op("[") -> {
                    p++
                    val last = segs.removeAt(segs.size - 1)
                    if (peek.op("*")) { p++; segs.add(Seg(last.name, last.kind, null, true)) }
                    else {
                        if (peek.op("+") || peek.op("-")) throw FormCalcError("Relative indexes aren't supported")
                        segs.add(Seg(last.name, last.kind, expr(), false))
                    }
                    expectOp("]")
                }
                peek.op(".") || peek.op("..") || peek.op(".#") -> {
                    val kind = when (next().text) { "." -> FcStepKind.CHILD; ".." -> FcStepKind.DESCENDANT; else -> FcStepKind.CLASS }
                    val n = name()
                    if (peek.op("(")) throw FormCalcError("Method calls (\"$n()\") aren't supported")
                    segs.add(Seg(n, kind, null, false))
                }
                else -> return Ref(segs)
            }
        }
    }
}

/** Parses a FormCalc script; throws [FormCalcError] on a syntax error. */
fun checkFormCalc(src: String) { Parser(src).script() }


private class BreakSignal : RuntimeException(null, null, false, false)
private class ContinueSignal : RuntimeException(null, null, false, false)

private class Scope(val parent: Scope?) {
    val vars = HashMap<String, Fc>()
    fun find(n: String): Scope? = if (n in vars) this else parent?.find(n)
}

private const val CALL_DEPTH = 200

/**
 * Runs FormCalc scripts against [host]. A script stops with a [FormCalcError] after [stepLimit] steps, past
 * [CALL_DEPTH] nested calls of its own functions, on a function it doesn't know, or on anything with side effects
 * outside the form (the I/O functions aren't there).
 */
class FormCalc(private val host: FcHost, private val stepLimit: Int = 100_000) {
    private var steps = 0
    private var depth = 0
    private val funcs = HashMap<String, Func>()

    /** The value of the script: its last expression's, or null. */
    fun run(src: String): Fc {
        steps = 0
        depth = 0
        funcs.clear()
        val body = Parser(src).script()
        return try { list(body, Scope(null)) } catch (_: BreakSignal) { Fc.Null } catch (_: ContinueSignal) { Fc.Null }
    }

    private fun list(body: List<E>, scope: Scope): Fc {
        var v: Fc = Fc.Null
        for (e in body) v = eval(e, scope)
        return v
    }

    private fun tick() { if (++steps > stepLimit) throw FormCalcError("The script ran more than $stepLimit steps") }

    private fun eval(e: E, s: Scope): Fc {
        tick()
        return when (e) {
            is Lit -> e.v
            is Ref -> values(e, s).let { if (it.size == 1) it[0] else if (it.isEmpty()) throw FormCalcError("\"${refText(e)}\" names nothing") else throw FormCalcError("\"${refText(e)}\" names ${it.size} nodes") }
            is Call -> call(e, s)
            is Unary -> unary(e.op, eval(e.e, s))
            is Bin -> binary(e.op, eval(e.a, s), eval(e.b, s))
            is Assign -> assign(e, eval(e.value, s), s)
            is Block -> list(e.body, Scope(s))
            is If -> {
                for ((c, body) in e.branches) if (truthy(eval(c, s))) return list(body, Scope(s))
                e.otherwise?.let { list(it, Scope(s)) } ?: Fc.Null
            }
            is While -> {
                var v: Fc = Fc.Null
                while (truthy(eval(e.cond, s))) {
                    try { v = list(e.body, Scope(s)) } catch (_: BreakSignal) { break } catch (_: ContinueSignal) { }
                }
                v
            }
            is For -> forLoop(e, s)
            is ForEach -> {
                val items = e.items.flatMap { argValues(it, s) }
                var v: Fc = Fc.Null
                for (item in items) {
                    val inner = Scope(s).also { it.vars[e.name] = item }
                    try { v = list(e.body, inner) } catch (_: BreakSignal) { break } catch (_: ContinueSignal) { }
                }
                v
            }
            is VarDecl -> (e.init?.let { eval(it, s) } ?: Fc.Null).also { s.vars[e.name] = it }
            is Func -> { funcs[e.name.lowercase()] = e; Fc.Null }
            Break -> throw BreakSignal()
            Continue -> throw ContinueSignal()
        }
    }

    private fun forLoop(e: For, s: Scope): Fc {
        val start = fcNum(eval(e.start, s))
        val end = fcNum(eval(e.end, s))
        val step = e.step?.let { fcNum(eval(it, s)) } ?: 1.0
        if (step <= 0) throw FormCalcError("A for loop's step must be above 0")
        val inner = Scope(s)
        var i = start
        var v: Fc = Fc.Null
        while (if (e.down) i >= end else i <= end) {
            inner.vars[e.name] = Fc.Num(i)
            try { v = list(e.body, Scope(inner)) } catch (_: BreakSignal) { break } catch (_: ContinueSignal) { }
            i = fcNum(inner.vars.getValue(e.name)) + if (e.down) -step else step
        }
        return v
    }

    private fun refText(r: Ref) = r.segs.joinToString(".") { it.name + if (it.all) "[*]" else "" }

    private fun variable(r: Ref, s: Scope): Scope? = if (r.segs.size == 1 && r.segs[0].index == null && !r.segs[0].all) s.find(r.segs[0].name) else null

    private fun nodes(r: Ref, s: Scope): List<FcNode> = host.resolve(r.segs.map { seg ->
        val index = seg.index?.let { fcNum(eval(it, s)).toInt() }
        FcStep(seg.name, seg.kind, index, seg.all)
    })

    private fun values(r: Ref, s: Scope): List<Fc> {
        variable(r, s)?.let { return listOf(it.vars.getValue(r.segs[0].name)) }
        return nodes(r, s).map { it.get() }
    }

    private fun assign(e: Assign, v: Fc, s: Scope): Fc {
        variable(e.target, s)?.let { it.vars[e.target.segs[0].name] = v; return v }
        val ns = nodes(e.target, s)
        if (ns.isEmpty()) throw FormCalcError("\"${refText(e.target)}\" names nothing")
        for (n in ns) n.set(v)
        return v
    }

    /** An argument's values: every node a reference names (`row[*].qty`), else the one value. */
    private fun argValues(e: E, s: Scope): List<Fc> = if (e is Ref) { tick(); values(e, s) } else listOf(eval(e, s))

    private fun call(c: Call, s: Scope): Fc {
        funcs[c.name.lowercase()]?.let { f ->
            if (f.params.size != c.args.size) throw FormCalcError("${f.name} takes ${f.params.size} arguments")
            val inner = Scope(null)
            for ((i, p) in f.params.withIndex()) inner.vars[p] = eval(c.args[i], s)
            // The step limit comes too late for recursion: the JVM stack runs out first.
            if (++depth > CALL_DEPTH) throw FormCalcError("${f.name} calls itself more than $CALL_DEPTH times deep")
            return try { list(f.body, inner) } catch (_: BreakSignal) { Fc.Null } catch (_: ContinueSignal) { Fc.Null } finally { depth-- }
        }
        val name = c.name.lowercase()
        if (name == "exists") {
            val a = c.args.singleOrNull() ?: throw FormCalcError("Exists takes 1 argument")
            return bool(a is Ref && (variable(a, s) != null || nodes(a, s).isNotEmpty()))
        }
        DATE_BUILTINS[name]?.let { f -> return f(c.args.map { eval(it, s) }, host) }
        val fn = BUILTINS[name] ?: throw FormCalcError("The function ${c.name} isn't supported")
        val args = if (name in LIST_FUNCTIONS) c.args.flatMap { argValues(it, s) } else c.args.map { eval(it, s) }
        return fn(args)
    }
}

private fun truthy(v: Fc) = v != Fc.Null && fcNum(v) != 0.0

private fun unary(op: String, v: Fc): Fc = when {
    v == Fc.Null -> Fc.Null
    op == "-" -> Fc.Num(-fcNum(v))
    op == "+" -> Fc.Num(fcNum(v))
    else -> bool(fcNum(v) == 0.0)
}

private fun binary(op: String, a: Fc, b: Fc): Fc {
    val bothNull = a == Fc.Null && b == Fc.Null
    return when (op) {
        "or" -> if (bothNull) Fc.Null else bool(truthy(a) || truthy(b))
        "and" -> if (bothNull) Fc.Null else bool(truthy(a) && truthy(b))
        // Null equals only null; two strings compare as text, anything else as numbers.
        "==", "<>" -> {
            val eq = when {
                a == Fc.Null || b == Fc.Null -> bothNull
                a is Fc.Str && b is Fc.Str -> a.v == b.v
                else -> fcNum(a) == fcNum(b)
            }
            bool(if (op == "==") eq else !eq)
        }
        "<", "<=", ">", ">=" -> {
            val cmp = when {
                bothNull -> 0
                a is Fc.Str && b is Fc.Str -> a.v.compareTo(b.v)
                else -> fcNum(a).compareTo(fcNum(b))
            }
            bool(when (op) { "<" -> cmp < 0; "<=" -> cmp <= 0; ">" -> cmp > 0; else -> cmp >= 0 })
        }
        else -> {
            if (bothNull) return Fc.Null
            val x = fcNum(a)
            val y = fcNum(b)
            finite(when (op) {
                "+" -> x + y
                "-" -> x - y
                "*" -> x * y
                else -> { if (y == 0.0) throw FormCalcError("Division by zero"); x / y }
            })
        }
    }
}


private val LIST_FUNCTIONS = setOf("sum", "avg", "count", "max", "min", "concat", "oneof")

private fun numbers(args: List<Fc>) = args.filter { it != Fc.Null }.map { fcNum(it) }

private fun arity(name: String, args: List<Fc>, min: Int, max: Int = min) {
    if (args.size < min || args.size > max) throw FormCalcError("$name takes ${if (min == max) "$min" else "$min to $max"} arguments")
}

private fun num1(name: String, args: List<Fc>, f: (Double) -> Double): Fc {
    arity(name, args, 1)
    return if (args[0] == Fc.Null) Fc.Null else Fc.Num(f(fcNum(args[0])))
}

private fun str1(name: String, args: List<Fc>, f: (String) -> String): Fc {
    arity(name, args, 1)
    return if (args[0] == Fc.Null) Fc.Null else Fc.Str(f(fcText(args[0])))
}

// Round half away from zero, as FormCalc does, at a number of decimals from 0 to 12.
private fun round(x: Double, decimals: Int): Double =
    BigDecimal(fcNumText(x)).setScale(decimals.coerceIn(0, 12), RoundingMode.HALF_UP).toDouble()

private val BUILTINS: Map<String, (List<Fc>) -> Fc> = mapOf(
    "abs" to { a -> num1("Abs", a) { Math.abs(it) } },
    "ceil" to { a -> num1("Ceil", a) { Math.ceil(it) } },
    "floor" to { a -> num1("Floor", a) { Math.floor(it) } },
    "round" to { a ->
        arity("Round", a, 1, 2)
        if (a[0] == Fc.Null) Fc.Null else Fc.Num(round(fcNum(a[0]), a.getOrNull(1)?.let { fcNum(it).toInt() } ?: 0))
    },
    "mod" to { a ->
        arity("Mod", a, 2)
        if (a[0] == Fc.Null || a[1] == Fc.Null) Fc.Null else {
            val d = fcNum(a[1])
            if (d == 0.0) throw FormCalcError("Division by zero")
            Fc.Num(fcNum(a[0]) % d)
        }
    },
    "sum" to { a -> numbers(a).let { if (it.isEmpty()) Fc.Null else Fc.Num(it.sum()) } },
    "avg" to { a -> numbers(a).let { if (it.isEmpty()) Fc.Null else Fc.Num(it.sum() / it.size) } },
    "count" to { a -> Fc.Num(a.count { it != Fc.Null }.toDouble()) },
    "max" to { a -> numbers(a).maxOrNull()?.let { Fc.Num(it) } ?: Fc.Null },
    "min" to { a -> numbers(a).minOrNull()?.let { Fc.Num(it) } ?: Fc.Null },
    "concat" to { a -> if (a.all { it == Fc.Null }) Fc.Null else Fc.Str(a.joinToString("") { fcText(it) }) },
    "left" to { a ->
        arity("Left", a, 2)
        if (a[0] == Fc.Null) Fc.Null else fcText(a[0]).let { s -> Fc.Str(s.take(fcNum(a[1]).toInt().coerceIn(0, s.length))) }
    },
    "right" to { a ->
        arity("Right", a, 2)
        if (a[0] == Fc.Null) Fc.Null else fcText(a[0]).let { s -> Fc.Str(s.takeLast(fcNum(a[1]).toInt().coerceIn(0, s.length))) }
    },
    "len" to { a -> arity("Len", a, 1); Fc.Num(fcText(a[0]).length.toDouble()) },
    "lower" to { a -> str1("Lower", a) { it.lowercase() } },
    "upper" to { a -> str1("Upper", a) { it.uppercase() } },
    "ltrim" to { a -> str1("Ltrim", a) { it.trimStart() } },
    "rtrim" to { a -> str1("Rtrim", a) { it.trimEnd() } },
    "substr" to { a ->
        arity("Substr", a, 3)
        if (a[0] == Fc.Null) Fc.Null else {
            val s = fcText(a[0])
            val start = (fcNum(a[1]).toInt() - 1).coerceIn(0, s.length)
            Fc.Str(s.substring(start, (start + fcNum(a[2]).toInt().coerceAtLeast(0)).coerceAtMost(s.length)))
        }
    },
    "replace" to { a ->
        arity("Replace", a, 2, 3)
        if (a[0] == Fc.Null) Fc.Null else {
            val find = fcText(a[1])
            if (find.isEmpty()) Fc.Str(fcText(a[0])) else Fc.Str(fcText(a[0]).replace(find, a.getOrNull(2)?.let { fcText(it) }.orEmpty()))
        }
    },
    // Str(n, width = 10, precision = 0): right-aligned in width; asterisks when it doesn't fit.
    "str" to { a ->
        arity("Str", a, 1, 3)
        if (a[0] == Fc.Null) Fc.Null else {
            val width = a.getOrNull(1)?.let { fcNum(it).toInt() } ?: 10
            val precision = (a.getOrNull(2)?.let { fcNum(it).toInt() } ?: 0).coerceIn(0, 15)
            val s = BigDecimal(fcNumText(fcNum(a[0]))).setScale(precision, RoundingMode.HALF_UP).toPlainString()
            Fc.Str(if (s.length > width) "*".repeat(width.coerceAtLeast(0)) else s.padStart(width))
        }
    },
    "at" to { a ->
        arity("At", a, 2)
        if (a[0] == Fc.Null || a[1] == Fc.Null) Fc.Null else {
            val s2 = fcText(a[1])
            Fc.Num(if (s2.isEmpty()) 1.0 else (fcText(a[0]).indexOf(s2) + 1).toDouble())
        }
    },
    "hasvalue" to { a -> arity("HasValue", a, 1); bool(a[0] != Fc.Null && fcText(a[0]).isNotBlank()) },
    "oneof" to { a ->
        if (a.isEmpty()) throw FormCalcError("Oneof takes 2 or more arguments")
        bool(a.drop(1).any { binary("==", a[0], it) == Fc.Num(1.0) })
    },
    "within" to { a ->
        arity("Within", a, 3)
        if (a[0] == Fc.Null) Fc.Null else bool(truthy(binary(">=", a[0], a[1])) && truthy(binary("<=", a[0], a[2])))
    },
)

// Day 1 is 1 January 1900; a time number is the milliseconds after midnight plus 1. Times have no zone here: GMT and
// local time are the same.
private val EPOCH = LocalDate.of(1899, 12, 31)
private const val DAY_MS = 86_400_000

private fun localeName(args: List<Fc>, at: Int, host: FcHost) = args.getOrNull(at)?.takeIf { it != Fc.Null }?.let { fcText(it) } ?: host.locale

private fun pattern(patterns: Map<String, String>, n: Int) = patterns[when (n) { 1 -> "short"; 3 -> "long"; 4 -> "full"; else -> "med" }].orEmpty()

private fun fmtArg(args: List<Fc>, at: Int, host: FcHost, patterns: (XfaLocale) -> Map<String, String>): String =
    args.getOrNull(at)?.takeIf { it != Fc.Null }?.let { fcText(it) } ?: pattern(patterns(host.locales[localeName(args, at + 1, host)]), 0)

private fun dayNumber(canonical: String?): Fc.Num = Fc.Num(canonical?.let { canonicalDate(it) }?.let { ChronoUnit.DAYS.between(EPOCH, it).toDouble() }?.takeIf { it >= 1 } ?: 0.0)

private fun timeNumber(canonical: String?): Fc.Num = Fc.Num(canonical?.let { canonicalTime(it) }?.let { it + 1.0 } ?: 0.0)

private val ISO_PARTIAL_DATE = Regex("^(\\d{4})(?:-?(\\d{2}))?(?:-?(\\d{2}))?(?:T.*)?$")

private fun num2time(name: String, a: List<Fc>, host: FcHost): Fc {
    arity(name, a, 1, 3)
    if (a[0] == Fc.Null) return Fc.Null
    val n = fcNum(a[0])
    if (n < 1) return Fc.Str("")
    val f = fmtArg(a, 1, host) { it.timePatterns }
    return Fc.Str(formatPicture(categoryPicture("time", f), timeText(((n.toLong() - 1) % DAY_MS).toInt()), host.locales, localeName(a, 2, host), XfaValueKind.TIME).orEmpty())
}

private val DATE_BUILTINS: Map<String, (List<Fc>, FcHost) -> Fc> = mapOf(
    "date" to { a, _ -> arity("Date", a, 0); Fc.Num(ChronoUnit.DAYS.between(EPOCH, LocalDate.now()).toDouble()) },
    "date2num" to { a, h ->
        arity("Date2Num", a, 1, 3)
        if (a[0] == Fc.Null) Fc.Null else dayNumber(parsePicture(categoryPicture("date", fmtArg(a, 1, h) { it.datePatterns }), fcText(a[0]), h.locales, localeName(a, 2, h), XfaValueKind.DATE))
    },
    "datefmt" to { a, h -> arity("DateFmt", a, 0, 2); Fc.Str(pattern(h.locales[localeName(a, 1, h)].datePatterns, a.getOrNull(0)?.let { fcNum(it).toInt() } ?: 0)) },
    "localdatefmt" to { a, h -> arity("LocalDateFmt", a, 0, 2); Fc.Str(pattern(h.locales[localeName(a, 1, h)].datePatterns, a.getOrNull(0)?.let { fcNum(it).toInt() } ?: 0)) },
    "isodate2num" to { a, _ ->
        arity("IsoDate2Num", a, 1)
        if (a[0] == Fc.Null) Fc.Null else ISO_PARTIAL_DATE.matchEntire(fcText(a[0]).trim())?.let { m ->
            dayNumber("${m.groupValues[1]}-${m.groupValues[2].ifEmpty { "01" }}-${m.groupValues[3].ifEmpty { "01" }}")
        } ?: Fc.Num(0.0)
    },
    "num2date" to { a, h ->
        arity("Num2Date", a, 1, 3)
        if (a[0] == Fc.Null) Fc.Null else {
            val n = fcNum(a[0])
            if (n < 1) Fc.Str("") else Fc.Str(formatPicture(categoryPicture("date", fmtArg(a, 1, h) { it.datePatterns }), dateText(EPOCH.plusDays(n.toLong())), h.locales, localeName(a, 2, h), XfaValueKind.DATE).orEmpty())
        }
    },
    "time" to { a, _ -> arity("Time", a, 0); Fc.Num(System.currentTimeMillis().toDouble()) },
    "time2num" to { a, h ->
        arity("Time2Num", a, 1, 3)
        if (a[0] == Fc.Null) Fc.Null else timeNumber(parsePicture(categoryPicture("time", fmtArg(a, 1, h) { it.timePatterns }), fcText(a[0]), h.locales, localeName(a, 2, h), XfaValueKind.TIME))
    },
    "timefmt" to { a, h -> arity("TimeFmt", a, 0, 2); Fc.Str(pattern(h.locales[localeName(a, 1, h)].timePatterns, a.getOrNull(0)?.let { fcNum(it).toInt() } ?: 0)) },
    "localtimefmt" to { a, h -> arity("LocalTimeFmt", a, 0, 2); Fc.Str(pattern(h.locales[localeName(a, 1, h)].timePatterns, a.getOrNull(0)?.let { fcNum(it).toInt() } ?: 0)) },
    "isotime2num" to { a, _ -> arity("IsoTime2Num", a, 1); if (a[0] == Fc.Null) Fc.Null else timeNumber(fcText(a[0]).substringAfter('T')) },
    "num2time" to { a, h -> num2time("Num2Time", a, h) },
    "num2gmtime" to { a, h -> num2time("Num2GMTime", a, h) },
    "format" to { a, h ->
        if (a.size < 2) throw FormCalcError("Format takes 2 or more arguments")
        Fc.Str(formatPicture(fcText(a[0]), fcText(a[1]), h.locales, h.locale, null).orEmpty())
    },
    "parse" to { a, h ->
        arity("Parse", a, 2)
        Fc.Str(parsePicture(fcText(a[0]), fcText(a[1]), h.locales, h.locale, null).orEmpty())
    },
)
