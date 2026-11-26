package com.example.einkchat

import android.content.Context
import java.io.File

class Skill(val triggers: List<String>, val body: String)

/** Skills are small markdown files: line 1 "triggers: a, b, c" ("*" = always, "@think" = in Think mode), then instructions.
 *  Bundled in assets/skills; add your own as <SD or app files dir>/skills/ as .md files. Only matching skills are injected (saves RAM + time). */
object Skills {
    fun load(ctx: Context): List<Skill> {
        val out = ArrayList<Skill>()
        fun add(text: String) {
            val lines = text.trim().lines()
            if (lines.isEmpty() || !lines[0].startsWith("triggers:")) return
            out.add(Skill(lines[0].removePrefix("triggers:").split(",").map { it.trim().lowercase() },
                lines.drop(1).joinToString("\n").trim()))
        }
        ctx.assets.list("skills")?.sorted()?.forEach { n -> ctx.assets.open("skills/$n").bufferedReader().use { add(it.readText()) } }
        ctx.getExternalFilesDirs(null).filterNotNull().forEach { d ->
            File(d, "skills").listFiles { f -> f.extension == "md" }?.forEach { add(it.readText()) }
        }
        return out
    }

    fun pick(all: List<Skill>, text: String, think: Boolean, first: Boolean): String {
        val words = Regex("[a-z0-9.#+]+").findAll(text.lowercase()).map { it.value }.toList()
        val always = if (first) all.filter { "*" in it.triggers } else emptyList()
        val th = if (think) all.filter { "@think" in it.triggers } else emptyList()
        val hits = all.filter { s -> s.triggers.none { it == "*" || it == "@think" } }
            .map { s -> s to s.triggers.count { t -> words.any { it.startsWith(t) } } }
            .filter { it.second > 0 }.sortedByDescending { it.second }.take(2).map { it.first }
        return (always + th + hits).joinToString("\n\n") { it.body }
    }
}
