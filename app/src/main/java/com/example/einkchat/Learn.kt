package com.example.einkchat

import java.io.File

class Lesson(val type: String, val keys: List<String>, val text: String) { var util = 0.0 }   // util: how answers fared when this lesson was used

/** On-device memory. Lines of lessons.tsv: type <TAB> keywords <TAB> text  (same format as the ClawBox, so files can be merged).
 *  rule = always-on preference (last 6 loaded each new chat) · fix = correction · example = answer you marked Good. */
class Learn(private val file: File) {
    private val items = ArrayList<Lesson>()
    private val utilFile = File(file.path + ".util")
    /** Hashes of the lessons the last recall() put into the prompt, so the outcome can be credited to them. */
    var lastUsed: List<String> = emptyList()
    init {
        Vault.read(file)?.lines()?.forEach { l ->
            val p = l.split("\t", limit = 3)
            if (p.size == 3) items.add(Lesson(p[0], p[1].split(" ").filter { it.isNotEmpty() }, p[2]))
        }
        if (utilFile.exists()) {
            val m = HashMap<String, Double>()
            Vault.read(utilFile)?.lines()?.forEach { l -> val p = l.split("\t"); if (p.size == 2) p[1].toDoubleOrNull()?.let { v -> m[p[0]] = v } }
            items.forEach { it.util = m[it.text.hashCode().toString()] ?: 0.0 }
        }
    }

    private fun saveUtil() { try { Vault.write(utilFile, items.filter { it.util != 0.0 }.joinToString("") { "${it.text.hashCode()}\t${it.util}\n" }) } catch (_: Throwable) {} }

    /** Implicit feedback: lessons that were in the prompt share the credit/blame for how the answer went. */
    fun feedback(used: List<String>, score: Double) {
        if (used.isEmpty() || Math.abs(score) < 0.15) return
        items.filter { it.text.hashCode().toString() in used }.forEach { it.util = (it.util + score * 0.5).coerceIn(-3.0, 3.0) }
        saveUtil()
    }

    /** Drops automatic lessons that kept making answers worse. Returns how many were removed. */
    fun prune(): Int {
        val before = items.size
        items.removeAll { (it.type == "aexample" || it.type == "afix") && it.util <= -1.5 }
        if (items.size != before) { save(); saveUtil() }
        return before - items.size
    }

    private fun clean(s: String) = s.replace(Regex("[\\t\\r\\n]+"), " ").trim()
    private fun words(s: String) = Regex("[a-z0-9]{4,}").findAll(s.lowercase()).map { it.value }.distinct().toList()
    private fun save() {
        file.parentFile?.mkdirs()
        Vault.write(file, items.joinToString("") { "${it.type}\t${it.keys.joinToString(" ")}\t${it.text}\n" })
    }

    fun add(type: String, prompt: String, text: String): Boolean {
        val p = clean(prompt)
        val kind = when (type) { "afix" -> "fix"; "aexample" -> "example"; else -> type }
        val t = clean(when (kind) {
            "fix" -> "When asked \"${p.take(80)}\": $text"
            "example" -> "For \"${p.take(80)}\" a good answer was: \"${clean(text).take(220)}\""
            else -> text
        }).take(400)
        if (clean(text).isEmpty() || items.any { it.type == type && it.text == t }) return false
        items.add(Lesson(type, words(if (type == "rule") t else "$p ${clean(text)}").take(14), t))
        while (items.size > 200) { val i = items.indexOfFirst { it.type == "aexample" }.takeIf { it >= 0 } ?: items.indexOfFirst { it.type == "example" }; items.removeAt(if (i >= 0) i else 0) }
        save(); return true
    }

    /** /wipe: forget everything in memory (the files are shredded by the caller). */
    fun clearAll() { items.clear(); lastUsed = emptyList() }

    fun forget(n: Int): Boolean { if (n < 1 || n > items.size) return false; items.removeAt(n - 1); save(); return true }

    fun list(): String = if (items.isEmpty()) "No lessons yet. Use Good, Fix or Teach."
        else items.mapIndexed { i, l -> "${i + 1}. [${l.type}] ${l.text.take(90)}" }.joinToString("\n") + "\n(type /forget N to delete)"

    /** Text to inject into the prompt: recent rules on a chat's first turn + the best keyword-matched lessons. */
    fun recall(prompt: String, first: Boolean): String {
        val w = Regex("[a-z0-9]+").findAll(prompt.lowercase()).map { it.value }.toList()
        val n = items.size
        val df = HashMap<String, Int>()
        items.forEach { l -> l.keys.forEach { k -> df[k] = (df[k] ?: 0) + 1 } }
        fun common(k: String) = n >= 10 && (df[k] ?: 0) * 10 > n * 3          // in >30% of lessons: no signal
        fun hit(k: String) = w.any { it.startsWith(k) || (k.startsWith(it) && it.length >= 4) }
        fun score(l: Lesson) = l.keys.count { k -> !common(k) && hit(k) }
        fun weight(l: Lesson): Double =
            l.keys.filter { k -> !common(k) && hit(k) }.map { k -> Math.log(1.0 + n.toDouble() / (df[k] ?: 1)) }.sum() + 0.5 * l.util
        val rules = if (first) items.filter { it.type == "rule" }.takeLast(6) else emptyList()
        val matched = items.filter { l -> rules.none { it === l } && l.util > -1.5 }.map { it to score(it) }
            .filter { it.second >= when (it.first.type) { "aexample" -> 3; "example", "afix" -> 2; else -> 1 } }
            .sortedByDescending { weight(it.first) }.take(4).map { it.first }
        lastUsed = matched.map { it.text.hashCode().toString() }
        val all = rules + matched
        return if (all.isEmpty()) "" else "[Learned from this user. Follow these.]\n" + all.joinToString("\n") { "- ${it.text}" }
    }
}
