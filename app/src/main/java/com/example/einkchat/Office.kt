package com.example.einkchat

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object Office {
    private const val XML = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
    private const val OD = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val CT_REL = "application/vnd.openxmlformats-package.relationships+xml"
    private const val OFF = "application/vnd.openxmlformats-officedocument"

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun zip(files: List<Pair<String, String>>): ByteArray {
        val b = ByteArrayOutputStream()
        ZipOutputStream(b).use { z -> for ((n, c) in files) { z.putNextEntry(ZipEntry(n)); z.write(c.toByteArray()); z.closeEntry() } }
        return b.toByteArray()
    }

    private fun types(vararg ov: Pair<String, String>) = XML +
        "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
        "<Default Extension=\"rels\" ContentType=\"$CT_REL\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
        ov.joinToString("") { "<Override PartName=\"${it.first}\" ContentType=\"${it.second}\"/>" } + "</Types>"

    private fun rels(type: String, target: String) = XML +
        "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
        "<Relationship Id=\"rId1\" Type=\"$OD/$type\" Target=\"$target\"/></Relationships>"

    private fun col(i: Int): String { var n = i; var s = ""; do { s = ('A' + n % 26) + s; n = n / 26 - 1 } while (n >= 0); return s }

    private fun parseCsv(t: String): List<List<String>> {
        val rows = ArrayList<List<String>>(); var row = ArrayList<String>(); val sb = StringBuilder(); var q = false; var i = 0
        while (i < t.length) {
            val c = t[i]
            when {
                q && c == '"' && i + 1 < t.length && t[i + 1] == '"' -> { sb.append('"'); i++ }
                c == '"' -> q = !q
                !q && c == ',' -> { row.add(sb.toString()); sb.setLength(0) }
                !q && c == '\n' -> { row.add(sb.toString()); sb.setLength(0); rows.add(row); row = ArrayList() }
                c == '\r' -> {}
                else -> sb.append(c)
            }
            i++
        }
        if (sb.isNotEmpty() || row.isNotEmpty()) { row.add(sb.toString()); rows.add(row) }
        return rows
    }

    fun xlsx(csv: String): ByteArray {
        val num = Regex("-?\\d+(\\.\\d+)?")
        val sb = StringBuilder()
        parseCsv(csv.trim('\n')).forEachIndexed { r, row ->
            sb.append("<row r=\"${r + 1}\">")
            row.forEachIndexed { c, raw ->
                val v = raw.trim(); val ref = col(c) + (r + 1)
                sb.append(when {
                    v.startsWith("=") -> "<c r=\"$ref\"><f>${esc(v.substring(1))}</f></c>"
                    num.matches(v) -> "<c r=\"$ref\"><v>$v</v></c>"
                    else -> "<c r=\"$ref\" t=\"inlineStr\"><is><t>${esc(v)}</t></is></c>"
                })
            }
            sb.append("</row>")
        }
        val ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
        return zip(listOf(
            "[Content_Types].xml" to types("/xl/workbook.xml" to "$OFF.spreadsheetml.sheet.main+xml",
                "/xl/worksheets/sheet1.xml" to "$OFF.spreadsheetml.worksheet+xml"),
            "_rels/.rels" to rels("officeDocument", "xl/workbook.xml"),
            "xl/workbook.xml" to "$XML<workbook xmlns=\"$ns\" xmlns:r=\"$OD\"><sheets><sheet name=\"Sheet1\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to rels("worksheet", "worksheets/sheet1.xml"),
            "xl/worksheets/sheet1.xml" to "$XML<worksheet xmlns=\"$ns\"><sheetData>$sb</sheetData></worksheet>"))
    }

    fun docx(text: String): ByteArray {
        val sb = StringBuilder()
        for (line in text.lines()) {
            var t = line.trim(); if (t.isEmpty()) continue
            var rpr = ""
            when {
                t.startsWith("## ") -> { t = t.substring(3); rpr = "<w:rPr><w:b/><w:sz w:val=\"28\"/></w:rPr>" }
                t.startsWith("# ") -> { t = t.substring(2); rpr = "<w:rPr><w:b/><w:sz w:val=\"36\"/></w:rPr>" }
                t.startsWith("- ") -> t = "\u2022 " + t.substring(2)
            }
            sb.append("<w:p><w:r>$rpr<w:t xml:space=\"preserve\">${esc(t)}</w:t></w:r></w:p>")
        }
        return zip(listOf(
            "[Content_Types].xml" to types("/word/document.xml" to "$OFF.wordprocessingml.document.main+xml"),
            "_rels/.rels" to rels("officeDocument", "word/document.xml"),
            "word/document.xml" to "$XML<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>$sb</w:body></w:document>"))
    }
}
