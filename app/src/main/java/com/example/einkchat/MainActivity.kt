package com.example.einkchat

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession.LlmInferenceSessionOptions
import java.io.File
import java.util.concurrent.Executors

/** BUILTIN = model bundled in the APK (set in app/build.gradle.kts). SMART = optional bigger model you drop in as smart.task (Gemma template).
 *  TUNED = the model you fine-tuned on a PC from this app's own exported data; drop it in as tuned.task. */
enum class Tier(val file: String, val label: String, val maxTokens: Int, val template: String) {
    BUILTIN("builtin.task", "Built-in", BuildConfig.BUILTIN_CTX, BuildConfig.BUILTIN_TEMPLATE),
    SMART("smart.task", "Smart", 4096, "gemma"),
    TUNED("tuned.task", "Tuned", BuildConfig.TUNED_CTX, BuildConfig.TUNED_TEMPLATE)   // your fine-tuned model (tools/finetune/)
}

class MainActivity : Activity() {

    companion object {
        const val RAW_PROMPTS = false    // set true if replies show stray template tokens (model already adds its own template)
        const val LIVE_UPDATE_MS = 3000L // E Ink: repaint at most this often while generating (0 = only at end)
        const val PICK_MODEL = 42
        const val PICK_TREE = 43
        val FILE_RE = Regex("```file:([^\\n]+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL)
        val PLAN_RE = Regex("<plan>.*?</plan>\\s*", RegexOption.DOT_MATCHES_ALL)
    }

    private val bg = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var skills: List<Skill>

    private lateinit var scroll: ScrollView
    private lateinit var transcript: TextView
    private lateinit var input: EditText
    private lateinit var statusView: TextView
    private lateinit var btnSend: Button
    private lateinit var btnModel: Button
    private lateinit var btnThink: Button
    private lateinit var btnTier: Button

    private var tier = Tier.BUILTIN
    private var ctxChars = 0
    private var think = false
    private lateinit var learn: Learn
    private var lastPrompt = ""
    private var lastAnswer = ""
    private lateinit var tuner: Tuner
    private var cur: Exchange? = null
    private var answeredAt = 0L
    private var pagesSinceAnswer = 0
    private lateinit var vaultDir: File
    private lateinit var notebooks: Notebooks
    private var privateMode = false     // /private: nothing is logged or learned
    private var netClean = true         // verified at launch: this APK holds no internet permission
    private var retentionDays = 30
    private var llm: LlmInference? = null
    @Volatile private var session: LlmInferenceSession? = null
    private var firstTurn = true
    private var busy = false
    private var gen = 0
    private var lastPaint = 0L
    private var answerStart = 0
    private val log = StringBuilder()
    private val reply = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setWindowAnimations(0)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("p", 0)
        tier = try { Tier.valueOf(prefs.getString("tier", "BUILTIN")!!) } catch (_: Throwable) { Tier.BUILTIN }
        think = prefs.getBoolean("think", false)
        skills = Skills.load(this)
        vaultDir = File(filesDir, "vault").apply { mkdirs() }       // app-private storage; contents are encrypted (Vault.kt)
        Vault.selfTest(File(vaultDir, ".probe"))
        migrateOldFiles()
        privateMode = prefs.getBoolean("private", false)
        retentionDays = prefs.getInt("retention", 30)
        if (prefs.getBoolean("secure", true))                      // no screenshots, blank preview in the recents list
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        netClean = try {
            packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS).requestedPermissions
                ?.none { it == "android.permission.INTERNET" } ?: true
        } catch (_: Throwable) { false }
        notebooks = Notebooks(this, prefs, { outDir() }, File(vaultDir, "notebooks.tsv"))
        learn = Learn(File(vaultDir, "lessons.tsv"))
        tuner = Tuner(vaultDir)
        if (retentionDays > 0) tuner.purge(retentionDays)

        scroll = findViewById(R.id.scroll); transcript = findViewById(R.id.transcript)
        transcript.setTextIsSelectable(true)   // long-press to select/copy; copying a recent answer counts as a positive signal
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).addPrimaryClipChangedListener {
            val e = cur
            if (e != null && !e.finalized && answeredAt > 0 && System.currentTimeMillis() - answeredAt < 300_000 &&
                e.signals.none { it.startsWith("copied") }) signal("copied", 0.4)
        }
        input = findViewById(R.id.input); statusView = findViewById(R.id.status)
        btnSend = findViewById(R.id.btnSend); btnModel = findViewById(R.id.btnModel)
        btnThink = findViewById(R.id.btnThink); btnTier = findViewById(R.id.btnTier)

        btnSend.setOnClickListener { if (busy) stopGeneration() else send() }
        findViewById<Button>(R.id.btnUp).setOnClickListener { page(-1) }
        findViewById<Button>(R.id.btnDown).setOnClickListener { page(1) }
        findViewById<Button>(R.id.btnNew).setOnClickListener { newChat() }
        btnThink.setOnClickListener {
            think = !think; prefs.edit().putBoolean("think", think).apply(); refreshButtons()
            if (think && System.currentTimeMillis() - answeredAt < 30_000) signal("wanted_more_thought", -0.2)
        }
        btnTier.setOnClickListener {
            if (busy) return@setOnClickListener
            tier = Tier.values()[(tier.ordinal + 1) % Tier.values().size]
            prefs.edit().putString("tier", tier.name).apply(); refreshButtons(); loadModel()
        }
        findViewById<Button>(R.id.btnFolder).setOnClickListener {
            try {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), PICK_TREE)
            } catch (_: ActivityNotFoundException) { setStatus("No folder picker here. Files go to ${outDir().path}") }
        }
        btnModel.setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, PICK_MODEL)
        }
        findViewById<Button>(R.id.btnGood).setOnClickListener { learnFrom("example", lastAnswer) }
        findViewById<Button>(R.id.btnFix).setOnClickListener { learnFrom("fix", takeInput()) }
        findViewById<Button>(R.id.btnTeach).setOnClickListener { learnFrom("rule", takeInput()) }
        findViewById<Button>(R.id.btnLessons).setOnClickListener { say(learn.list()) }
        refreshButtons(); loadModel()
    }

    private fun refreshButtons() { btnThink.text = if (think) "Think: on" else "Think: off"; btnTier.text = tier.label }
    private fun setStatus(s: String) { statusView.text = s }
    private fun ready() = setStatus(
        if (!netClean) "WARNING: this build has the internet permission (see /privacy)"
        else "Ready (offline${if (privateMode) ", private" else ""}) · ${tier.label}")
    private fun outDir() = File(getExternalFilesDir(null), "outputs").apply { mkdirs() }

    private fun findModel(t: Tier): File? =
        (getExternalFilesDirs(null).filterNotNull() + filesDir).map { File(it, t.file) }
            .firstOrNull { it.exists() && it.length() > 1_000_000 }

    private fun assetLen(name: String): Long = try { assets.openFd(name).use { it.length } } catch (_: Throwable) { -1L }

    private fun loadModel() {
        val t = tier
        val al = if (t == Tier.BUILTIN) assetLen(t.file) else -1L          // > 0 means the model is bundled in the APK
        val f: File? = if (al > 0) File(filesDir, t.file).takeIf { it.exists() && it.length() == al } else findModel(t)
        if (f == null) {
            if (al > 0) { unpack(t); return }
            btnModel.text = "Choose ${t.file}…"; btnModel.visibility = View.VISIBLE
            setStatus("${t.label} model not found. Copy ${t.file} into ${getExternalFilesDir(null)?.path} (see README), or tap the button."); return
        }
        startLoad(f, t)
    }

    /** First launch only: copy the bundled model out of the APK (the engine needs a real file). */
    private fun unpack(t: Tier) {
        btnModel.visibility = View.GONE
        setStatus("First run: unpacking the built-in model (one time, about a minute)…")
        bg.execute {
            try {
                val dst = File(filesDir, t.file); val tmp = File(filesDir, t.file + ".tmp")
                val src = try { assets.openFd(t.file).createInputStream() } catch (_: Throwable) { assets.open(t.file) }
                src.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
                dst.delete(); tmp.renameTo(dst)
                ui.post { startLoad(dst, t) }
            } catch (e: Throwable) { ui.post { setStatus("Unpack failed: ${e.message}") } }
        }
    }

    private fun startLoad(f: File, t: Tier) {
        btnModel.visibility = View.GONE
        setStatus("Loading ${t.label} model… (30–90 s)")
        bg.execute {
            try {
                session?.close(); session = null; llm?.close(); llm = null   // free RAM before loading the next one
                llm = LlmInference.createFromOptions(applicationContext,
                    LlmInference.LlmInferenceOptions.builder()
                        .setModelPath(f.absolutePath).setMaxTokens(t.maxTokens).setMaxTopK(40).build())
                makeSession()
                ui.post { ready() }
            } catch (e: Throwable) { ui.post { setStatus("Load failed: ${e.message}") } }
        }
    }

    private fun makeSession(resetFlags: Boolean = true) {
        session?.close()
        session = LlmInferenceSession.createFromOptions(llm!!,
            LlmInferenceSessionOptions.builder().setTopK(40).setTopP(0.95f).setTemperature(0.5f).build())
        if (resetFlags) { firstTurn = true; ctxChars = 0 }
    }

    private fun send() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        if (text.startsWith("remember:", true)) { input.setText(""); learnFrom("rule", text.substringAfter(":").trim()); return }
        if (text == "/tune") { input.setText(""); say(tuneNow()); return }
        if (text == "/signals") { input.setText(""); say(tuner.stats()); return }
        if (privacyCommand(text)) return
        if (notebookCommand(text)) return
        if (text == "/export") {
            input.setText("")
            say("Export writes your past chats as UNENCRYPTED files into your output folder, outside this app's protection. Type /export yes to continue.")
            return
        }
        if (text == "/export yes") { input.setText(""); say(exportTraining()); return }
        if (text == "/lessons") { input.setText(""); say(learn.list()); return }
        if (text.startsWith("/forget ")) {
            input.setText("")
            say(if (learn.forget(text.substring(8).trim().toIntOrNull() ?: 0)) "Forgot it." else "No such lesson."); return
        }
        if (session == null) return
        // ---- implicit signals: what the user does next tells us how the previous answer went ----
        var retryOf: Long? = null
        val prev = cur
        if (prev != null && !prev.finalized) {
            when (Implicit.styleHint(text)) {   // "shorter" / "more detail" = direct, implicit style feedback
                -1 -> { prev.add("too_long", -0.3); tuner.nudge(prev.bucket, 0) }
                1 -> { prev.add("too_short", -0.3); tuner.nudge(prev.bucket, 2) }
            }
            when {
                Implicit.isThanks(text) -> {
                    prev.add("thanks", 0.8); finishExchange(prev); input.setText("")
                    setStatus("Glad it helped. Noted."); return
                }
                Implicit.isNegative(text) -> {
                    prev.add("rejected", -0.7)
                    if (text.length >= 25) learn.add("afix", prev.prompt, text)   // the correction itself becomes a lesson
                }
                System.currentTimeMillis() - prev.ts < 180_000 && Implicit.similarity(prev.prompt, text) >= 0.5 -> {
                    prev.add("retried", -0.6); retryOf = prev.id
                }
                else -> prev.add("continued", 0.2)
            }
            if (pagesSinceAnswer > 0) prev.add("read", 0.1)
            finishExchange(prev)
        }
        input.setText("")
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)

        val nbCtx = notebooks.context(text)    // the text names a notebook: its latest notes go into the prompt
        // ---- instant paths, no model call: exact arithmetic/time, or an answer you already liked to the same question ----
        if (!think) {
            Instant.tryAnswer(text)?.let { answerLocal(text, it, "LOCAL", null); return }
            if (retryOf == null && nbCtx.isEmpty() && !Implicit.isNegative(text) && !Implicit.timeSensitive(text)) {
                tuner.cached(text)?.let {
                    answerLocal(text, it.answer, "CACHE", it.id)
                    setStatus("From memory (instant). Ask again for a fresh answer."); return
                }
            }
        }

        val myGen = ++gen
        setBusy(true)
        if (log.isNotEmpty()) log.append("\n\n")
        log.append("You: ").append(text).append("\n\nAI: ")
        answerStart = log.length
        reply.setLength(0); lastPaint = SystemClock.uptimeMillis()
        setStatus(if (think) "Thinking… (Stop to cancel)" else "Working… (Stop to cancel)")
        render()

        val reset = ctxChars + text.length + nbCtx.length + 2200 > tier.maxTokens * 3   // keep chat inside the model's small window
        if (reset) { firstTurn = true; ctxChars = 0 }
        val bucket = tuner.bucketOf(text); val arm = tuner.pickArm(bucket, text)
        // short prompts prefill faster on the phone's CPU, so each part is capped
        val sk = listOf(Skills.pick(skills, text, think, firstTurn).take(700), learn.recall(text, firstTurn).take(500), nbCtx, Tuner.ARM_TEXT[arm])
            .filter { it.isNotEmpty() }.joinToString("\n\n")
        val usedLessons = learn.lastUsed
        lastPrompt = text
        val t0 = System.currentTimeMillis()
        if (privateMode) cur = null    // private: no exchange object, so no signals, lessons, cache or log can come from this turn
        else { val ex = Exchange(t0, t0, text, tier.name, think, bucket, arm, retryOf); ex.used.addAll(usedLessons); cur = ex; tuner.records.add(ex) }
        pagesSinceAnswer = 0
        firstTurn = false
        val body = (if (sk.isNotEmpty()) "$sk\n\n" else "") + text
        val prompt = if (RAW_PROMPTS) body
            else if (tier.template == "gemma") "<start_of_turn>user\n$body<end_of_turn>\n<start_of_turn>model\n"
            else "<|im_start|>user\n$body<|im_end|>\n<|im_start|>assistant\n"
        ctxChars += prompt.length

        bg.execute {
            try {
                if (reset) makeSession(false)
                val s = session!!
                s.addQueryChunk(prompt)
                s.generateResponseAsync { partial, done ->
                    ui.post {
                        if (myGen != gen) return@post
                        reply.append(partial)
                        if (done) finishReply()
                        else if (cutShort()) return@post
                        else if (LIVE_UPDATE_MS > 0 && SystemClock.uptimeMillis() - lastPaint > LIVE_UPDATE_MS) {
                            lastPaint = SystemClock.uptimeMillis(); render()
                        }
                    }
                }
            } catch (t: Throwable) { ui.post { if (myGen == gen) fail(t) } }
        }
    }

    /** Hides the private <plan> and any half-streamed file block so the screen only shows the answer. */
    private fun visible(s: String): String {
        var t = PLAN_RE.replace(s, "")
        val p = t.indexOf("<plan>"); if (p >= 0) t = t.substring(0, p)
        val j = t.indexOf("```file:")
        if (j >= 0 && FILE_RE.find(t, j) == null) t = t.substring(0, j) + "[writing file…]"
        return t
    }

    private fun finishReply() {
        var raw = PLAN_RE.replace(reply.toString(), "")
        if (Regex("```").findAll(raw).count() % 2 == 1) raw += "\n```"   // model hit the token limit mid-file
        val shown = FILE_RE.replace(raw) { m ->
            val r = try { saveFile(m.groupValues[1].trim(), m.groupValues[2]) } catch (e: Throwable) { "save failed: ${e.message}" }
            "[File: $r]"
        }
        cur?.let { it.answer = raw; answeredAt = System.currentTimeMillis(); if (FILE_RE.containsMatchIn(raw)) it.add("file_made", 0.3); tuner.persist() }
        ctxChars += reply.length
        lastAnswer = shown.trim(); log.append(lastAnswer); reply.setLength(0)
        setBusy(false); ready(); render()
    }

    private fun saveFile(name: String, content: String): String {
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifEmpty { "output.txt" }
        val bytes = when {
            safe.endsWith(".xlsx") -> Office.xlsx(content)
            safe.endsWith(".docx") -> Office.docx(content)
            else -> content.trim('\n').toByteArray()
        }
        prefs.getString("tree", null)?.let { s ->
            try {
                val tree = Uri.parse(s)
                val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(safe.substringAfterLast('.', "")) ?: "application/octet-stream"
                val u = DocumentsContract.createDocument(contentResolver, parent, mime, safe)!!
                contentResolver.openOutputStream(u)!!.use { it.write(bytes) }
                return "$safe saved to your folder"
            } catch (_: Throwable) { /* fall through to app folder */ }
        }
        File(outDir(), safe).writeBytes(bytes)
        return "$safe saved to ${outDir().path} (tap Folder to choose another)"
    }

    private fun fail(t: Throwable) {
        log.append(visible(reply.toString()).trim()).append("\n[Error: ${t.message}. Chat was reset.]")
        reply.setLength(0); setBusy(false); ready(); render()
        bg.execute { try { makeSession() } catch (_: Throwable) {} }
    }

    private fun stopGeneration() {
        gen++
        try { session?.cancelGenerateResponseAsync() } catch (_: Throwable) {}
        cur?.let { it.answer = visible(reply.toString()); it.add("stopped", -0.4); answeredAt = System.currentTimeMillis(); tuner.persist() }
        log.append(visible(reply.toString()).trim()).append(" [stopped]"); reply.setLength(0)
        setBusy(false); ready(); render()
    }

    private fun newChat() {
        if (busy || llm == null) return
        cur?.let { if (!it.finalized) { if (System.currentTimeMillis() - answeredAt < 20_000) it.add("abandoned", -0.2); finishExchange(it) } }
        cur = null
        log.setLength(0); reply.setLength(0); render()
        bg.execute { try { makeSession() } catch (_: Throwable) {} }
    }

    private fun setBusy(b: Boolean) { busy = b; btnSend.text = if (b) "Stop" else "Send" }

    private fun render() {
        transcript.text = log.toString() + visible(reply.toString())
        transcript.post {
            val l = transcript.layout ?: return@post
            scroll.scrollTo(0, l.getLineTop(l.getLineForOffset(minOf(answerStart, transcript.text.length))))
        }
    }

    private fun signal(name: String, w: Double) { cur?.let { it.add(name, w); tuner.persist() } }

    /** An exchange is settled: very good ones become auto-lessons, and the style bandit learns from the outcome. */
    private fun finishExchange(e: Exchange) {
        if (e.tier == "LOCAL") { e.finalized = true; return }
        if (e.tier == "CACHE") { e.finalized = true; if (e.score < -0.15) e.cacheOf?.let { tuner.demote(it) }; return }
        learn.feedback(e.used, e.score)
        if (e.score >= 0.7 && !e.autoSaved && e.answer.isNotBlank()) { e.autoSaved = true; learn.add("aexample", e.prompt, e.answer) }
        tuner.finalize(e)
        if (++sinceTune >= 25) { sinceTune = 0; tuneNow() }
    }

    private var sinceTune = 0

    /** Old versions kept plain-text files in the external app folder; move them into the encrypted vault and shred the originals. */
    private fun migrateOldFiles() {
        val old = getExternalFilesDir(null) ?: return
        for (n in listOf("lessons.tsv", "lessons.tsv.util", "signals.jsonl", "style.tsv", "policy.tsv")) {
            val f = File(old, n)
            if (!f.exists()) continue
            val dst = File(vaultDir, n)
            if (dst.exists() || Vault.write(dst, try { f.readText() } catch (_: Throwable) { "" })) Vault.shred(f)
        }
    }

    private val NB_START = Regex("^(?:please\\s+)?(?:start|begin|open|set up|keep)\\s+(?:me\\s+)?(?:a\\s+|an\\s+|the\\s+)?(?:new\\s+)?" +
        "(?:notebook|journal|notes file|note file|notes|file|doc|document|log)\\s+(?:for|on|about|called|named|titled)\\s+(.{2,60}?)[.!]?$", RegexOption.IGNORE_CASE)
    private val NB_ADD = Regex("^(?:please\\s+)?(?:add|append|jot|note|put|log)\\s+(?:this\\s+|the following\\s+)?(?:down\\s+)?(?:to|in|into)\\s+(?:my\\s+|the\\s+)?" +
        "(.{2,60}?)\\s*(?::|\\s[-–]\\s)\\s*(.+)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val NB_SAVE = Regex("^(?:please\\s+)?(?:save|add|append|put|send|copy)\\s+(?:that|this|it|the answer|the reply|your answer)\\s+(?:to|in|into)\\s+(?:my\\s+|the\\s+)?" +
        "(.{2,60}?)[.!]?$", RegexOption.IGNORE_CASE)
    private val NB_SHOW = Regex("^(?:show|read|view|open)\\s+(?:me\\s+)?(?:my\\s+|the\\s+)?(.{2,60}?)[.!]?$", RegexOption.IGNORE_CASE)

    /** Notebooks: "start a notebook for notes on Dune", "add to dune: ch 2 was slow", "save that to dune", "show dune", /note, /notes, /notebooks. */
    private fun notebookCommand(text: String): Boolean {
        fun done(msg: String): Boolean { input.setText(""); say(msg); return true }
        when {
            text == "/notebooks" -> return done(notebooks.list())
            text.startsWith("/notebook ") -> return done(notebooks.create(text.removePrefix("/notebook ")))
            text == "/notes" || text.startsWith("/notes ") -> {
                val nb = notebooks.find(text.removePrefix("/notes").trim(), true) ?: return done("No notebook found. " + notebooks.list())
                return done("'${nb.title}':\n" + notebooks.view(nb))
            }
            text.startsWith("/note ") -> {
                val nb = notebooks.find("", true) ?: return done("No active notebook. Say: start a notebook for notes on Dune.")
                return done(notebooks.append(nb, text.removePrefix("/note ")))
            }
        }
        NB_START.matchEntire(text)?.let { return done(notebooks.create(it.groupValues[1])) }
        NB_ADD.matchEntire(text)?.let { m -> notebooks.find(m.groupValues[1], true)?.let { nb -> return done(notebooks.append(nb, m.groupValues[2])) } }
        NB_SAVE.matchEntire(text)?.let { m ->
            notebooks.find(m.groupValues[1], true)?.let { nb ->
                if (lastAnswer.isBlank()) return done("There is no answer to save yet.")
                signal("saved_to_notebook", 0.6)     // saving an answer is a strong implicit "this was good"
                return done(notebooks.append(nb, lastAnswer))
            }
        }
        NB_SHOW.matchEntire(text)?.let { m -> notebooks.find(m.groupValues[1], false)?.let { nb -> return done("'${nb.title}':\n" + notebooks.view(nb)) } }
        return false
    }

    private fun retentionText() = if (retentionDays > 0) "$retentionDays days" else "until you /wipe"

    private fun setPrivate(on: Boolean) {
        privateMode = on; prefs.edit().putBoolean("private", on).apply()
        if (on) { cur?.let { if (!it.finalized) finishExchange(it) }; cur = null }
        ready()
        say(if (on) "Private mode ON. From now on nothing is logged or learned and this chat lives only on screen. Type /private to turn it off."
            else "Private mode OFF. Normal learning resumes.")
    }

    private fun setSecure(on: Boolean) {
        prefs.edit().putBoolean("secure", on).apply()
        if (on) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        say(if (on) "Screenshots and the recents preview are blocked." else "Screenshots are allowed.")
    }

    /** /privacy /private /secure /retention /wipe. Returns true if the text was one of these commands. */
    private fun privacyCommand(text: String): Boolean {
        when {
            text == "/privacy" -> say(privacyReport())
            text == "/private" -> setPrivate(!privateMode)
            text == "/secure" -> setSecure(!prefs.getBoolean("secure", true))
            text.startsWith("/retention") -> {
                val a = text.removePrefix("/retention").trim()
                val d = if (a == "off") 0 else a.toIntOrNull()
                if (d == null || d < 0 || d > 3650) say("Usage: /retention 30 (days to keep the answer log; 0 or off = until /wipe). Now: ${retentionText()}.")
                else { retentionDays = d; prefs.edit().putInt("retention", d).apply(); if (d > 0) tuner.purge(d); say("Answer log is kept for ${retentionText()}.") }
            }
            text == "/wipe" -> say("This permanently erases everything the app learned (answer log, lessons, style model) and destroys its encryption key. " +
                "Files you exported or the app created for you are not touched. Type /wipe yes to confirm.")
            text == "/wipe yes" -> say(wipeAll())
            else -> return false
        }
        input.setText("")
        return true
    }

    private fun wipeAll(): String {
        tuner.clearAll(); learn.clearAll()
        cur = null; lastPrompt = ""; lastAnswer = ""; log.setLength(0); reply.setLength(0)
        vaultDir.listFiles()?.forEach { Vault.shred(it) }
        Vault.destroyKey()
        return "Done. Everything learned was erased and the encryption key destroyed. Settings, the model and files in your output folder are unchanged."
    }

    private fun privacyReport(): String = listOf(
        if (netClean) "Network: this app has no internet permission (checked just now), so Android itself stops it sending anything anywhere."
        else "WARNING: this build has the internet permission. Rebuild; the manifest is meant to strip it.",
        "Storage: " + (if (Vault.healthy) "encrypted (AES-256, key held in Android Keystore) in app-private storage"
            else "ENCRYPTION UNAVAILABLE, so nothing is being saved"),
        "Private mode: " + (if (privateMode) "ON, nothing logged or learned" else "off") + " (/private)",
        "Answer log kept: ${retentionText()} (/retention N)",
        "Screenshots and recents preview blocked: " + (if (prefs.getBoolean("secure", true)) "yes" else "no") + " (/secure)",
        "Cloud backup and device-to-device transfer: disabled",
        "Keyboard: asked not to learn from or suggest on your typing",
        "Not covered: files you export, notebooks and files the app creates (your folder), and your keyboard app's own settings.",
        "/wipe erases everything learned and destroys the key.").joinToString("\n")

    /** On-device "tuning": replay all rated answers into the style model and drop lessons that kept hurting. Runs by itself every 25 answers. */
    private fun tuneNow(): String {
        val n = tuner.retrain(); val k = learn.prune()
        return "Tuned on this phone: replayed $n rated answers into the style model, removed $k lessons that kept hurting."
    }

    /** Replies without calling the model: exact calculator/time answers (LOCAL) or a replay of a liked answer (CACHE). */
    private fun answerLocal(text: String, ans: String, src: String, cacheOf: Long?) {
        if (log.isNotEmpty()) log.append("\n\n")
        log.append("You: ").append(text).append("\n\nAI: ")
        answerStart = log.length
        log.append(ans.trim())
        lastPrompt = text; lastAnswer = ans.trim()
        val t0 = System.currentTimeMillis()
        val ex = Exchange(t0, t0, text, src, false, tuner.bucketOf(text), 1, null)
        ex.answer = ans; ex.cacheOf = cacheOf
        cur = if (privateMode) null else ex; answeredAt = t0; pagesSinceAnswer = 0
        ready(); render()
    }

    /** "Short" style only: stop at the first sentence end after ~600 characters instead of rambling (saves seconds on a slow CPU). */
    private fun cutShort(): Boolean {
        val e = cur ?: return false
        if (e.arm != 0 || think || reply.length < 600) return false
        if (reply.contains("```") || reply.contains("<plan>")) return false
        val c = reply[reply.length - 1]
        if (c != '.' && c != '!' && c != '?' && c != '\n') return false
        gen++
        try { session?.cancelGenerateResponseAsync() } catch (_: Throwable) {}
        finishReply()
        return true
    }

    /** /export: writes fine-tuning data (for a PC/server; the phone cannot train the model itself). */
    private fun exportTraining(): String = try {
        val sft = tuner.exportSft(); val pairs = tuner.exportPairs()
        if (sft.isEmpty() && pairs.isEmpty()) "Nothing to export yet. Keep using the app; good and bad answers are logged automatically."
        else {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
            listOf("Exported ${sft.size} examples and ${pairs.size} preference pairs. Copy them to your PC and run tools/finetune/ (see README).",
                if (sft.isNotEmpty()) saveFile("finetune_sft_$stamp.jsonl", sft.joinToString("\n")) else "",
                if (pairs.isNotEmpty()) saveFile("finetune_pairs_$stamp.jsonl", pairs.joinToString("\n")) else "").filter { it.isNotEmpty() }.joinToString("\n")
        }
    } catch (e: Throwable) { "Export failed: ${e.message}" }

    private fun say(s: String) { log.append("\n\n"); answerStart = log.length; log.append(s); render() }
    private fun takeInput(): String { val t = input.text.toString().trim(); input.setText(""); return t }

    /** Good = save last answer as an example; Fix = save typed correction for the last request; Teach/remember: = permanent rule. */
    private fun learnFrom(type: String, text: String) {
        if (privateMode) { setStatus("Private mode: nothing is saved. Type /private to turn it off."); return }
        if (text.isBlank()) { setStatus(if (type == "example") "Nothing to mark yet." else "Type it in the box first."); return }
        if (type != "rule" && lastPrompt.isEmpty()) { setStatus("Ask something first."); return }
        setStatus(if (learn.add(type, lastPrompt, text)) "Learned. I'll use this next time." else "Already learned.")
        if (type == "example") signal("good_btn", 1.0)
        if (type == "fix") signal("fix_btn", -0.8)
    }

    private fun page(dir: Int) { pagesSinceAnswer++; scroll.scrollBy(0, dir * (scroll.height - 40)) }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_DOWN -> { page(1); true }
        KeyEvent.KEYCODE_VOLUME_UP -> { page(-1); true }
        else -> super.onKeyDown(keyCode, event)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        if (requestCode == PICK_MODEL) copyModel(uri)
        if (requestCode == PICK_TREE) {
            contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            prefs.edit().putString("tree", uri.toString()).apply()
            setStatus("Output folder set. Generated files will be saved there.")
        }
    }

    private fun copyModel(uri: Uri) {
        val t = tier
        btnModel.visibility = View.GONE; setStatus("Copying model…")
        bg.execute {
            try {
                val tmp = File(filesDir, "${t.file}.tmp"); var total = 0L
                contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { o ->
                    val buf = ByteArray(1 shl 20); var n = i.read(buf)
                    while (n >= 0) {
                        o.write(buf, 0, n); total += n
                        if ((total shr 20) % 64L == 0L) { val mb = total shr 20; ui.post { setStatus("Copying… $mb MB") } }
                        n = i.read(buf)
                    } } }
                val dst = File(filesDir, t.file); dst.delete(); tmp.renameTo(dst)
                ui.post { loadModel() }
            } catch (e: Throwable) { ui.post { setStatus("Copy failed: ${e.message}"); btnModel.visibility = View.VISIBLE } }
        }
    }

    override fun onPause() { super.onPause(); tuner.persist() }

    override fun onDestroy() {
        super.onDestroy()
        try { session?.close(); llm?.close() } catch (_: Throwable) {}
        bg.shutdown()
    }
}
