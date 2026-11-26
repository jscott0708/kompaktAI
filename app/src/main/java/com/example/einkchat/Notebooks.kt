package com.example.einkchat

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Named, growing text files ("notebooks"): start one for a topic, add notes to it later, save AI answers into it, read it back.
 * The notebook itself is a plain .txt in your chosen folder (so you can open it anywhere); only the list of titles is kept encrypted.
 * Reads and writes are whole-file, which works on every storage provider and keeps the code simple for small note files.
 */
class Notebooks(private val ctx: Context, private val prefs: SharedPreferences, private val outDir: () -> File, private val reg: File) {
    class Nb(val file: String, val title: String)

    private val items = ArrayList<Nb>()
    var active: String? = null
        private set

    init {
        Vault.read(reg)?.lines()?.forEach { l ->
            val p = l.split("\t")
            if (p.size == 2) {
                if (p[0] == "*") { active = p[1] } else { items.add(Nb(p[0], p[1])) }
            }
        }
    }

    private fun persist() {
        val lines = ArrayList<String>()
        active?.let { lines.add("*\t$it") }
        items.forEach { lines.add("${it.file}\t${it.title}") }
        Vault.write(reg, lines.joinToString("\n"))
    }

    private val filler = setOf("my", "the", "a", "an", "notes", "note", "notebook", "file", "doc", "document", "journal", "log", "on", "for", "about", "of")
    private fun words(s: String) = s.lowercase(Locale.US).split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
    private fun fileFor(title: String) = title.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().take(60).ifEmpty { "Notes" } + ".txt"

    /** Finds a notebook by the words you used ("dune", "my book notes"). Filler-only names mean the active notebook if allowActive. */
    fun find(name: String, allowActive: Boolean): Nb? {
        val q = words(name).filter { it !in filler }
        if (q.isEmpty()) return if (allowActive) items.firstOrNull { it.file == active } else null
        return items.filter { nb -> val tw = words(nb.title); q.all { it in tw } }.minByOrNull { it.title.length }
    }

    // ---- storage: your chosen folder if there is one, else the app's outputs folder ----
    private fun tree(): Uri? = prefs.getString("tree", null)?.let { Uri.parse(it) }

    private fun findInTree(tree: Uri, name: String): Uri? {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        ctx.contentResolver.query(kids, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
        }
        return null
    }

    private fun readText(file: String): String? {
        tree()?.let { t ->
            try {
                findInTree(t, file)?.let { u -> return ctx.contentResolver.openInputStream(u)?.use { it.readBytes().toString(Charsets.UTF_8) } }
            } catch (_: Throwable) {}
        }
        val f = File(outDir(), file)
        return if (f.exists()) f.readText() else null
    }

    /** Returns where it was written, or null on failure. */
    private fun writeText(file: String, text: String): String? {
        val bytes = text.toByteArray(Charsets.UTF_8)
        tree()?.let { t ->
            try {
                val u = findInTree(t, file) ?: DocumentsContract.createDocument(ctx.contentResolver,
                    DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t)), "text/plain", file)!!
                ctx.contentResolver.openOutputStream(u, "wt")!!.use { it.write(bytes) }
                return "your folder"
            } catch (_: Throwable) {}
        }
        return try { File(outDir(), file).writeBytes(bytes); "the app folder" } catch (_: Throwable) { null }
    }

    // ---- actions ----
    fun create(title0: String): String {
        val title = title0.trim().trim('"', '\'', '.', '!').replaceFirstChar { it.uppercase() }
        if (title.length < 2) return "Give the notebook a name, e.g. start a notebook for notes on Dune."
        val file = fileFor(title)
        val existing = items.firstOrNull { it.file == file }
        if (existing != null) { active = file; persist(); return "'${existing.title}' already exists, so I switched to it. Add to it: add to ${existing.title}: your note" }
        val where = writeText(file, title + "\n" + "=".repeat(minOf(title.length, 40)) + "\n") ?: return "Couldn't create the file."
        items.add(Nb(file, title)); active = file; persist()
        return "Started '$title' ($file in $where) and made it the active notebook.\n" +
            "Add a note: add to $title: your note (or /note your note)\nSave my last answer: save that to $title\nRead it: show $title"
    }

    fun append(nb: Nb, text: String): String {
        val old = readText(nb.file)
            ?: return "Couldn't find ${nb.file} in your current folder. It may be in a folder you used before (tap Folder to switch back)."
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val body = old.trimEnd() + "\n\n[" + stamp + "]\n" + text.trim() + "\n"
        if (writeText(nb.file, body) == null) return "Couldn't write to ${nb.file}."
        active = nb.file; persist()
        return "Added to '${nb.title}' (${body.split(Regex("\\s+")).size} words now)."
    }

    fun view(nb: Nb): String {
        val t = readText(nb.file) ?: return "Couldn't find ${nb.file} in your current folder."
        return if (t.length > 1500) "…" + t.takeLast(1500) else t
    }

    fun list(): String =
        if (items.isEmpty()) "No notebooks yet. Say: start a notebook for notes on Dune."
        else "Notebooks (* = active):\n" + items.joinToString("\n") { (if (it.file == active) "* " else "  ") + it.title }

    /** If your message names a notebook, hand its latest notes to the model as context. */
    fun context(text: String): String {
        if (items.isEmpty()) return ""
        val tw = words(text)
        val nb = items.filter { n -> val q = words(n.title).filter { it !in filler }; q.isNotEmpty() && q.all { it in tw } }
            .maxByOrNull { it.title.length } ?: return ""
        val t = readText(nb.file) ?: return ""
        return "[Your notebook '${nb.title}', latest part. Use it to answer.]\n" + t.takeLast(900).trim()
    }
}
