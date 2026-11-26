package com.example.einkchat

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Answers that need no model at all: arithmetic, "15% of 80", time and date. Instant, exact, and saves battery. */
object Instant {
    private val LEAD = Regex("^(what('s| is)|calculate|compute|solve|how much is|=)\\s*", RegexOption.IGNORE_CASE)
    private val PCT = Regex("^(\\d+(?:\\.\\d+)?)\\s*%\\s*of\\s*(\\d+(?:\\.\\d+)?)$")
    private val OPS = Regex("[+*/^]|\\s-\\s|\\)")
    private val TIME = setOf("what time is it", "what's the time", "what is the time", "time", "current time", "what time is it now")
    private val DATE = setOf("what's the date", "what is the date", "what day is it", "what's today's date",
        "what is today's date", "date", "today's date", "what's today", "what is today")

    fun tryAnswer(raw: String): String? {
        var t = raw.trim().replace('’', '\'').trimEnd('?', '.', '=', ' ').lowercase(Locale.US)
        if (t.isEmpty() || t.length > 60) return null
        if (t in TIME) return SimpleDateFormat("h:mm a", Locale.US).format(Date())
        if (t in DATE) return SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.US).format(Date())
        t = LEAD.replace(t, "").trim()
        PCT.matchEntire(t)?.let { return fmt(it.groupValues[1].toDouble() * it.groupValues[2].toDouble() / 100.0) }
        t = t.replace('x', '*').replace('×', '*').replace('÷', '/')
        if (!t.all { it.isDigit() || it in "+-*/^().,% " } || '%' in t) return null
        if (!t.any { it.isDigit() } || !OPS.containsMatchIn(t)) return null
        return try {
            val p = Parser(t)
            val v = p.expr()
            if (p.peek() != '\u0000' || v.isNaN() || v.isInfinite()) null else fmt(v)
        } catch (_: Exception) { null }
    }

    private fun fmt(v: Double): String =
        if (v == Math.rint(v) && Math.abs(v) < 1e15) v.toLong().toString()
        else java.math.BigDecimal(v).round(java.math.MathContext(10)).stripTrailingZeros().toPlainString()

    /** Tiny recursive-descent calculator: + - * / ^ parentheses, unary minus. -2^2 = -4 like in maths class. */
    private class Parser(val s: String) {
        var i = 0
        fun peek(): Char { while (i < s.length && s[i] == ' ') i++; return if (i < s.length) s[i] else '\u0000' }
        fun expr(): Double {
            var v = term()
            while (true) {
                val c = peek()
                if (c == '+') { i++; v += term() } else if (c == '-') { i++; v -= term() } else return v
            }
        }
        fun term(): Double {
            var v = unary()
            while (true) {
                val c = peek()
                if (c == '*') { i++; v *= unary() }
                else if (c == '/') { i++; val d = unary(); if (d == 0.0) throw ArithmeticException("div0"); v /= d }
                else return v
            }
        }
        fun unary(): Double {
            val c = peek()
            if (c == '-') { i++; return -unary() }
            if (c == '+') { i++; return unary() }
            return power()
        }
        fun power(): Double {
            val b = atom()
            if (peek() == '^') { i++; return Math.pow(b, unary()) }
            return b
        }
        fun atom(): Double {
            if (peek() == '(') {
                i++; val v = expr()
                if (peek() != ')') throw IllegalArgumentException("paren")
                i++; return v
            }
            peek(); val st = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == ',')) i++
            if (st == i) throw IllegalArgumentException("num")
            return s.substring(st, i).replace(",", "").toDouble()
        }
    }
}
