package com.example.einkchat

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Random

/** One question+answer, with the implicit signals observed about it. score in [-1, 1]. */
class Exchange(val id: Long, val ts: Long, val prompt: String, val tier: String, val think: Boolean,
               val bucket: String, val arm: Int, val retryOf: Long?) {
    var answer = ""
    val signals = ArrayList<String>()
    var score = 0.0
    var autoSaved = false
    var finalized = false
    val used = ArrayList<String>()      // hashes of the lessons that were injected into this prompt
    var cacheOf: Long? = null           // set when this answer was replayed from memory (never saved)
    fun add(name: String, w: Double) { signals.add("$name:$w"); score = (score + w).coerceIn(-1.0, 1.0) }
    fun toJson(): JSONObject = JSONObject().put("id", id).put("ts", ts).put("prompt", prompt).put("answer", answer)
        .put("tier", tier).put("think", think).put("bucket", bucket).put("arm", arm)
        .put("retryOf", retryOf ?: JSONObject.NULL).put("score", score).put("signals", JSONArray(signals)).put("used", JSONArray(used))
    companion object {
        fun from(o: JSONObject): Exchange {
            val e = Exchange(o.getLong("id"), o.getLong("ts"), o.getString("prompt"), o.getString("tier"), o.getBoolean("think"),
                o.getString("bucket"), o.getInt("arm"), if (o.isNull("retryOf")) null else o.getLong("retryOf"))
            e.answer = o.getString("answer"); e.score = o.getDouble("score"); e.finalized = true; e.autoSaved = true
            val s = o.getJSONArray("signals"); for (i in 0 until s.length()) e.signals.add(s.getString(i))
            o.optJSONArray("used")?.let { u -> for (i in 0 until u.length()) e.used.add(u.getString(i)) }
            return e
        }
    }
}

/** Text-only heuristics that turn what the user does next into a quality signal. Nothing leaves the device. */
object Implicit {
    private val NEG = Regex("^(no\\b|nope|wrong|that'?s (not|wrong)|not what|incorrect|i meant|you misunderstood|try again|bad answer)", RegexOption.IGNORE_CASE)
    private val OKNO = Regex("^no (problem|worries)", RegexOption.IGNORE_CASE)
    private val THANKS = Regex("^(thanks?|thank you|thx|perfect|great|awesome|exactly|nice|good job|that works|works)\\b", RegexOption.IGNORE_CASE)
    fun words(s: String) = Regex("[a-z0-9]{3,}").findAll(s.lowercase()).map { it.value }.toSet()
    fun similarity(a: String, b: String): Double {
        val x = words(a); val y = words(b)
        return if (x.isEmpty() || y.isEmpty()) 0.0 else x.intersect(y).size.toDouble() / x.union(y).size
    }
    private val TIMELY = Regex("\\b(today|now|current|currently|latest|tonight|tomorrow|yesterday|this (week|month|year))\\b", RegexOption.IGNORE_CASE)
    fun timeSensitive(t: String) = TIMELY.containsMatchIn(t)
    fun isThanks(t: String) = THANKS.containsMatchIn(t.trim()) && t.trim().split(Regex("\\s+")).size <= 4
    fun isNegative(t: String) = NEG.containsMatchIn(t.trim()) && !OKNO.containsMatchIn(t.trim())
    private val SHORTER = Regex("\\b(shorter|too long|too wordy|too verbose|more concise|be brief|briefer|tl;?dr|less detail)\\b", RegexOption.IGNORE_CASE)
    private val LONGER = Regex("\\b(more detail|elaborate|expand on|go deeper|too short|too brief|explain more|more thorough|in depth|in more detail)\\b", RegexOption.IGNORE_CASE)
    /** -1 = the user wants shorter answers, +1 = wants more detail, 0 = neither. Only looks at short follow-ups. */
    fun styleHint(t: String): Int {
        val s = t.trim().take(80)
        return when { SHORTER.containsMatchIn(s) -> -1; LONGER.containsMatchIn(s) -> 1; else -> 0 }
    }
}

/**
 * On-device adaptation (no weight changes): records every exchange with its signals, and learns which answer STYLE works for you
 * per request type using a small epsilon-greedy bandit. Also exports the logged data as fine-tuning files for a PC/server.
 */
class Tuner(private val dir: File) {
    companion object {
        val ARM_TEXT = listOf("Style: answer very briefly (1-3 sentences) outside of files.", "",
            "Style: be thorough; add a short explanation outside of files.")
        val ARM_NAME = listOf("short", "default", "thorough")
    }
    val records = ArrayList<Exchange>()
    private val arms = HashMap<String, DoubleArray>()
    private val recFile = File(dir, "signals.jsonl")
    private val styleFile = File(dir, "style.tsv")
    private val rnd = Random()

    // Online logistic regression per style arm over hashed prompt features: generalises beyond the 4 fixed buckets
    // ("explain", "list", "steps"...). This is real on-device training (SGD), just of a small model, not the LLM.
    private val DIM = 512
    private val pol = Array(3) { DoubleArray(DIM) }
    private val polFile = File(dir, "policy.tsv")
    private fun feats(text: String, bucket: String): IntArray {
        val ids = HashSet<Int>()
        ids.add(Math.floorMod("b:$bucket".hashCode(), DIM))
        Implicit.words(text).forEach { ids.add(Math.floorMod(it.hashCode(), DIM)) }
        ids.add(Math.floorMod("len:${minOf(text.length / 40, 6)}".hashCode(), DIM))
        return ids.toIntArray()
    }
    private fun dot(arm: Int, f: IntArray): Double { var s = 0.0; for (i in f) s += pol[arm][i]; return s }
    private fun sigmoid(x: Double) = 1.0 / (1.0 + Math.exp(-x))
    private fun learnStep(arm: Int, f: IntArray, y: Double) {
        val g = 0.3 * (y - sigmoid(dot(arm, f))) / f.size
        for (i in f) pol[arm][i] += g
    }
    private fun savePolicy() {
        try {
            val sb = StringBuilder()
            for (a in 0..2) for (i in 0 until DIM) if (pol[a][i] != 0.0) sb.append("$a\t$i\t${pol[a][i]}\n")
            Vault.write(polFile, sb.toString())
        } catch (_: Throwable) {}
    }
    private fun loadPolicy() {
        try {
            Vault.read(polFile)?.lines()?.forEach {
                val p = it.split("\t")
                if (p.size == 3) pol[p[0].toInt()][p[1].toInt()] = p[2].toDouble()
            }
        } catch (_: Throwable) {}
    }

    /** "Tune now": retrain the policy from scratch by replaying every rated answer a few times. Returns how many were used. */
    fun retrain(): Int {
        for (a in 0..2) java.util.Arrays.fill(pol[a], 0.0)
        val data = records.filter { it.score > 0.15 || it.score < -0.15 }
        repeat(5) { data.shuffled(rnd).forEach { e -> learnStep(e.arm, feats(e.prompt, e.bucket), if (e.score > 0) 1.0 else 0.0) } }
        savePolicy()
        return data.size
    }

    /** Retention: forget exchanges older than this many days. */
    fun purge(days: Int) {
        val cut = System.currentTimeMillis() - days * 86_400_000L
        if (records.removeAll { it.ts < cut }) persist()
    }

    /** /wipe: forget everything in memory (the files are shredded by the caller). */
    fun clearAll() { records.clear(); arms.clear(); for (a in 0..2) java.util.Arrays.fill(pol[a], 0.0) }

    /** A replayed-from-memory answer turned out bad: mark the source answer so it is never replayed again. */
    fun demote(id: Long) { records.firstOrNull { it.id == id }?.let { it.add("cache_rejected", -1.0); persist() } }

    /** An earlier answer you clearly liked to (almost) the same question, if any. Lets the app reply instantly. */
    fun cached(text: String): Exchange? {
        if (Implicit.words(text).size < 3) return null
        val best = records.filter { it.finalized && it.score >= 0.7 && it.answer.isNotBlank() && !it.answer.contains("```file:") }
            .maxByOrNull { Implicit.similarity(it.prompt, text) } ?: return null
        return if (Implicit.similarity(best.prompt, text) >= 0.85) best else null
    }

    init {
        try {
            Vault.read(recFile)?.lines()?.forEach { try { records.add(Exchange.from(JSONObject(it))) } catch (_: Throwable) {} }
            loadPolicy()
            Vault.read(styleFile)?.lines()?.forEach {
                val p = it.split("\t"); if (p.size == 3) arms[p[0]] = doubleArrayOf(p[1].toDouble(), p[2].toDouble())
            }
        } catch (_: Throwable) {}
    }

    private fun ab(bucket: String, arm: Int) = arms.getOrPut("$bucket:$arm") { if (arm == 1) doubleArrayOf(2.0, 1.0) else doubleArrayOf(1.0, 1.0) }
    private fun mean(bucket: String, arm: Int) = ab(bucket, arm).let { it[0] / (it[0] + it[1]) }

    fun bucketOf(text: String): String {
        val w = Regex("[a-z0-9]+").findAll(text.lowercase()).map { it.value }.toList()
        fun has(vararg k: String) = w.any { x -> k.any { x.startsWith(it) } }
        return when {
            has("script", "python", "bash", "code", "function", "bug", "error", "javascript") -> "code"
            has("excel", "spreadsheet", "xlsx", "docx", "word", "html", "report", "memo", "letter", "resume") -> "docs"
            has("calculate", "math", "solve", "equation", "percent", "convert") -> "math"
            else -> "chat"
        }
    }

    fun pickArm(bucket: String, text: String): Int {
        if (rnd.nextDouble() < 0.15) return rnd.nextInt(3)
        val f = feats(text, bucket)
        return (0..2).maxByOrNull { mean(bucket, it) + 0.6 * (sigmoid(dot(it, f)) - 0.5) }!!
    }

    /** Direct style feedback ("make it shorter"): count a win for the arm the user is asking for. */
    fun nudge(bucket: String, toward: Int) {
        ab(bucket, toward)[0] += 1.0
        try { Vault.write(styleFile, arms.entries.joinToString("") { "${it.key}\t${it.value[0]}\t${it.value[1]}\n" }) } catch (_: Throwable) {}
    }

    /** Called once per exchange, when the user's next action reveals how it went. */
    fun finalize(e: Exchange) {
        if (e.finalized) return
        e.finalized = true
        if (e.score > 0.15) ab(e.bucket, e.arm)[0] += 1.0 else if (e.score < -0.15) ab(e.bucket, e.arm)[1] += 1.0
        if (e.score > 0.15 || e.score < -0.15) { learnStep(e.arm, feats(e.prompt, e.bucket), if (e.score > 0) 1.0 else 0.0); savePolicy() }
        try { Vault.write(styleFile, arms.entries.joinToString("") { "${it.key}\t${it.value[0]}\t${it.value[1]}\n" }) } catch (_: Throwable) {}
        persist()
    }

    fun persist() {
        try {
            while (records.size > 500) records.removeAt(0)
            dir.mkdirs(); Vault.write(recFile, records.joinToString("") { it.toJson().toString() + "\n" })
        } catch (_: Throwable) {}
    }

    fun stats(): String {
        val sb = StringBuilder("Exchanges ${records.size}: ${records.count { it.score > 0.15 }} good, ${records.count { it.score < -0.15 }} bad.\nStyle learning (win rate, tries):")
        for (b in listOf("chat", "code", "docs", "math")) {
            sb.append("\n$b: ").append((0..2).joinToString(" | ") { a ->
                val x = ab(b, a); "${ARM_NAME[a]} ${"%.2f".format(x[0] / (x[0] + x[1]))} (${(x[0] + x[1] - (if (a == 1) 3 else 2)).toInt()})" })
        }
        val n = exportSft().size; val pr = exportPairs().size
        sb.append("\nFine-tuning data ready: $n examples, $pr pairs. ")
        sb.append("(/tune retrains on-device now; it also runs by itself every 25 answers. /export is only for optional PC tuning.)")
        return sb.toString()
    }

    private fun q(s: String) = JSONObject.quote(s)

    /** Chat-format SFT lines: answers that earned a clearly positive score. */
    fun exportSft(): List<String> = records.filter { it.score >= 0.5 && it.answer.isNotBlank() }.map {
        """{"messages":[{"role":"user","content":${q(it.prompt)}},{"role":"assistant","content":${q(it.answer)}}],"score":${it.score}}"""
    }

    /** Preference pairs: you re-asked (rejected first answer), and the retry then did well (chosen). */
    fun exportPairs(): List<String> = records.mapNotNull { e ->
        val parent = e.retryOf?.let { id -> records.firstOrNull { it.id == id } }
        if (parent != null && parent.score <= -0.3 && e.score >= 0.3 && e.answer.isNotBlank() && parent.answer.isNotBlank())
            """{"prompt":${q(parent.prompt)},"chosen":${q(e.answer)},"rejected":${q(parent.answer)}}""" else null
    }
}
