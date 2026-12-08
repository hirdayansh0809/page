package com.allinone.docs

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private val DOT = RegexOption.DOT_MATCHES_ALL
private const val XML = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
private const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
private const val PKG = "http://schemas.openxmlformats.org/package/2006/relationships"
private const val CT = "http://schemas.openxmlformats.org/package/2006/content-types"

// ---- safety limits (protect against zip bombs / huge crafted files) ----
const val MAX_PART = 40_000_000L        // one XML part inside docx/xlsx
const val MAX_OFFICE_FILE = 60_000_000L // docx / xlsx file
const val MAX_TEXT_FILE = 20_000_000L
private const val MAX_ZIP_TOTAL = 1_000_000_000L
private const val MAX_ZIP_ENTRIES = 20_000
const val MAX_ROWS = 5000
const val MAX_COLS = 120

fun displayName(ctx: Context, uri: Uri): String =
    ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (c.moveToFirst() && i >= 0) c.getString(i) else null
    } ?: (uri.lastPathSegment ?: "file")

fun fileSize(ctx: Context, uri: Uri): Long =
    ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
        val i = c.getColumnIndex(OpenableColumns.SIZE)
        if (c.moveToFirst() && i >= 0 && !c.isNull(i)) c.getLong(i) else -1L
    } ?: -1L

fun readLimited(ins: InputStream, limit: Long): ByteArray {
    val bo = ByteArrayOutputStream(); val buf = ByteArray(16384); var tot = 0L
    while (true) {
        val n = ins.read(buf); if (n < 0) break
        tot += n; if (tot > limit) error("file is too large or looks malicious")
        bo.write(buf, 0, n)
    }
    return bo.toByteArray()
}

fun String.withExt(e: String) = if (endsWith(".$e", true)) this else substringBeforeLast('.', this) + ".$e"

/** Removes characters that are illegal in XML 1.0 (they make Word/Excel report a damaged file). */
private fun clean(s: String) = s.filter { (it.code >= 32 || it == '\t' || it == '\n' || it == '\r') && it != '\uFFFE' && it != '\uFFFF' }
fun esc(s: String) = clean(s).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
fun escAttr(s: String) = esc(s).replace("\"", "&quot;")

private val NUMENT = Regex("&#(x?)([0-9A-Fa-f]{1,6});")
fun unesc(s: String): String {
    if ('&' !in s) return s
    return NUMENT.replace(s) { m ->
        val cp = m.groupValues[2].toIntOrNull(if (m.groupValues[1].isEmpty()) 10 else 16)
        if (cp != null && cp > 31 && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
    }.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
}

fun zipText(ctx: Context, uri: Uri, name: String): String? {
    ctx.contentResolver.openInputStream(uri)?.use { ins ->
        ZipInputStream(ins).use { z ->
            var e = z.nextEntry
            while (e != null) {
                if (e.name == name) return readLimited(z, MAX_PART).toString(Charsets.UTF_8)
                e = z.nextEntry
            }
        }
    }
    return null
}

/** Copies a zip, swapping some entries and dropping others. Everything else is kept byte-for-byte (with size limits). */
fun copyZip(ctx: Context, src: Uri, out: OutputStream, replace: Map<String, String>, skip: Set<String> = emptySet()) {
    ZipOutputStream(out).use { z ->
        ctx.contentResolver.openInputStream(src)!!.use { ins ->
            ZipInputStream(ins).use { zi ->
                var e = zi.nextEntry; var total = 0L; var count = 0; val buf = ByteArray(16384)
                while (e != null) {
                    if (++count > MAX_ZIP_ENTRIES) error("too many entries in file")
                    if (e.name !in skip) {
                        z.putNextEntry(ZipEntry(e.name))
                        val r = replace[e.name]
                        if (r != null) z.write(r.toByteArray())
                        else while (true) {
                            val n = zi.read(buf); if (n < 0) break
                            total += n; if (total > MAX_ZIP_TOTAL) error("file expands to an unreasonable size")
                            z.write(buf, 0, n)
                        }
                        z.closeEntry()
                    }
                    e = zi.nextEntry
                }
            }
        }
    }
}

private fun zipWrite(out: OutputStream, parts: List<Pair<String, String>>) = ZipOutputStream(out).use { z ->
    parts.forEach { (n, s) -> z.putNextEntry(ZipEntry(n)); z.write(s.toByteArray()); z.closeEntry() }
}

// ---- linear-time tag scanner (replaces slow regexes; also handles self-closing <w:p/>, <c .../>) ----
class Block(val start: Int, val end: Int, val attrs: String, val inner: String)

fun blocks(xml: String, tag: String): List<Block> {
    val out = ArrayList<Block>(); val open = "<$tag"; val close = "</$tag>"
    var i = 0
    while (true) {
        val s = xml.indexOf(open, i); if (s < 0) break
        val after = s + open.length
        val ch = xml.getOrNull(after)
        if (ch == null || !(ch == ' ' || ch == '>' || ch == '/' || ch == '\n' || ch == '\r' || ch == '\t')) { i = after; continue }
        val gt = xml.indexOf('>', after); if (gt < 0) break
        if (xml[gt - 1] == '/') { out.add(Block(s, gt + 1, xml.substring(after, gt - 1).trim(), "")); i = gt + 1; continue }
        val e = xml.indexOf(close, gt + 1); if (e < 0) break
        out.add(Block(s, e + close.length, xml.substring(after, gt).trim(), xml.substring(gt + 1, e)))
        i = e + close.length
    }
    return out
}

// =====================  WORD  =====================
class Para(t: String, val orig: Int = -1, b: Boolean = false, i: Boolean = false, s: Int = 0, val rpr: String? = null) {
    var text by mutableStateOf(t)
    var bold by mutableStateOf(b)
    var italic by mutableStateOf(i)
    var size by mutableStateOf(s) // half-points, 0 = document default
    private val ot = t; private val ob = b; private val oi = i; private val os = s
    fun changed() = text != ot || !fmtSame()
    fun fmtSame() = bold == ob && italic == oi && size == os
}

fun readDocx(ctx: Context, uri: Uri): Pair<String, List<Para>> {
    val xml = zipText(ctx, uri, "word/document.xml") ?: error("not a valid .docx")
    val tre = Regex("<w:t(?:\\s[^>]*)?>(.*?)</w:t>|<w:tab/>|<w:br/>", DOT)
    val run = Regex("<w:r[ >].*?</w:r>", DOT)
    val ps = blocks(xml, "w:p").mapIndexed { k, b ->
        val p = xml.substring(b.start, b.end)
        val text = tre.findAll(p).joinToString("") {
            when { it.value.startsWith("<w:tab") -> "\t"; it.value.startsWith("<w:br") -> "\n"; else -> unesc(it.groupValues[1]) }
        }
        val rpr = run.find(p)?.value?.let { Regex("<w:rPr>(.*?)</w:rPr>", DOT).find(it)?.groupValues?.get(1) }
        Para(text, k, rpr?.contains("<w:b/>") == true, rpr?.contains("<w:i/>") == true,
            Regex("<w:sz w:val=\"(\\d+)\"").find(rpr ?: "")?.groupValues?.get(1)?.toIntOrNull() ?: 0, rpr)
    }
    return xml to ps.ifEmpty { listOf(Para("")) }
}

private val rprStrip = Regex("<w:(?:b|i|sz|szCs)(?:\\s[^>]*)?/>")
private fun rprFor(p: Para): String {
    if (p.fmtSame() && p.rpr != null) return if (p.rpr.isEmpty()) "" else "<w:rPr>${p.rpr}</w:rPr>"
    var base = (p.rpr ?: "").replace(rprStrip, "")
    val fl = (if (p.bold) "<w:b/>" else "") + (if (p.italic) "<w:i/>" else "")
    val at = Regex("^(?:<w:(?:rStyle|rFonts)[^>]*/>)*").find(base)!!.value.length
    base = base.substring(0, at) + fl + base.substring(at)
    if (p.size > 0) {
        val sz = "<w:sz w:val=\"${p.size}\"/><w:szCs w:val=\"${p.size}\"/>"
        val j = Regex("<w:(?:highlight|u|effect|bdr|shd|fitText|vertAlign|lang)[ />]").find(base)?.range?.first ?: base.length
        base = base.substring(0, j) + sz + base.substring(j)
    }
    return if (base.isEmpty()) "" else "<w:rPr>$base</w:rPr>"
}

private fun paraXml(p: Para, orig: String?): String {
    val ppr = orig?.let { Regex("<w:pPr>.*?</w:pPr>", DOT).find(it)?.value } ?: ""
    val t = esc(p.text).replace("\r", "").replace("\t", "</w:t><w:tab/><w:t xml:space=\"preserve\">")
        .replace("\n", "</w:t><w:br/><w:t xml:space=\"preserve\">")
    return "<w:p>$ppr<w:r>${rprFor(p)}<w:t xml:space=\"preserve\">$t</w:t></w:r></w:p>"
}

/** Edits the original document.xml in place: untouched paragraphs, tables, images, styles stay exactly as they were. */
private fun mergeDocx(xml: String, paras: List<Para>): String {
    val ms = blocks(xml, "w:p")
    val tcs = blocks(xml, "w:tc")
    val byOrig = paras.filter { it.orig >= 0 }.associateBy { it.orig }
    val after = mutableMapOf<Int, MutableList<Para>>()
    var last = -1
    paras.forEach { if (it.orig >= 0) last = it.orig else after.getOrPut(last) { mutableListOf() }.add(it) }
    val sb = StringBuilder(); var pos = 0
    ms.forEachIndexed { k, m ->
        sb.append(xml, pos, m.start)
        if (k == 0) after[-1]?.forEach { sb.append(paraXml(it, null)) }
        val p = byOrig[k]
        val raw = xml.substring(m.start, m.end)
        sb.append(when {
            p == null -> if (tcs.any { m.start >= it.start && m.start < it.end }) "<w:p/>" else ""
            p.changed() -> paraXml(p, raw)
            else -> raw
        })
        after[k]?.forEach { sb.append(paraXml(it, null)) }
        pos = m.end
    }
    sb.append(xml, pos, xml.length)
    return sb.toString()
}

/** document.xml of a Word doc with the user's edits applied (null for new documents). */
fun mergedDocxXml(d: WordDoc): String? = if (d.src != null && d.xml.isNotEmpty()) mergeDocx(d.xml, d.paras) else null

fun writeDocx(ctx: Context, d: WordDoc, out: OutputStream) {
    val src = d.src
    if (src != null && d.xml.isNotEmpty()) {
        copyZip(ctx, src, out, mapOf("word/document.xml" to mergeDocx(d.xml, d.paras)))
        return
    }
    val body = d.paras.joinToString("") { paraXml(it, null) }
    zipWrite(out, listOf(
        "[Content_Types].xml" to "$XML<Types xmlns=\"$CT\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>",
        "_rels/.rels" to "$XML<Relationships xmlns=\"$PKG\"><Relationship Id=\"rId1\" Type=\"$REL/officeDocument\" Target=\"word/document.xml\"/></Relationships>",
        "word/document.xml" to "$XML<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>$body</w:body></w:document>"
    ))
}

fun wordHtml(paras: List<Para>) = paras.joinToString("") {
    val st = "white-space:pre-wrap;" + (if (it.bold) "font-weight:bold;" else "") + (if (it.italic) "font-style:italic;" else "") +
        (if (it.size > 0) "font-size:${it.size / 2f}pt;" else "")
    "<p style=\"$st\">${esc(it.text).ifEmpty { "&nbsp;" }}</p>"
}

// =====================  EXCEL  =====================
typealias Key = Pair<Int, Int>

class Sheet(
    val name: String, val path: String?, val grid: SnapshotStateList<SnapshotStateList<String>>,
    val origText: Map<Key, String> = emptyMap(), val origCell: Map<Key, String> = emptyMap(),
    val style: Map<Key, String> = emptyMap(), val rowAttrs: Map<Int, String> = emptyMap(), val xml: String = ""
) {
    fun dirty() = grid.indices.any { r -> grid[r].indices.any { c -> grid[r][c] != (origText[r to c] ?: "") } }
}

fun newGrid() = List(30) { List(8) { "" }.toMutableStateList() }.toMutableStateList()

fun colName(i: Int): String { var n = i; var s = ""; do { s = ('A' + n % 26) + s; n = n / 26 - 1 } while (n >= 0); return s }
fun colIndex(l: String) = l.fold(0) { a, c -> a * 26 + (c - 'A' + 1) } - 1

// strict number test: stops "NaN", "1d", "007", very long digit strings from being saved as (corrupt / lossy) numbers
private val NUM = Regex("^-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?$")
fun isNum(v: String) = v.length <= 15 && NUM.matches(v)
// formulas that can call out of Excel (DDE "|", web calls, native calls) are never written as formulas
private val RISKY = Regex("(?i)(webservice|\\bcall\\(|register|\\bexec\\(|\\||\\bdde)")

private fun parseSheet(name: String, path: String, xml: String, ss: List<String>): Sheet {
    val tag = Regex("<t(?:\\s[^>]*)?>(.*?)</t>", DOT)
    val cells = mutableMapOf<Key, String>(); val orig = mutableMapOf<Key, String>()
    val sty = mutableMapOf<Key, String>(); val rowA = mutableMapOf<Int, String>()
    for (rb in blocks(xml, "row")) {
        val rIdx = Regex("(?:^|\\s)r=\"(\\d+)\"").find(rb.attrs)?.groupValues?.get(1)?.toIntOrNull()?.minus(1) ?: continue
        if (rIdx > MAX_ROWS) error("sheet \"$name\" is too large to edit on a phone (limit $MAX_ROWS rows)")
        rowA[rIdx] = rb.attrs
        for (cb in blocks(rb.inner, "c")) {
            if (cells.size > 300_000) error("sheet \"$name\" has too many cells")
            val attrs = cb.attrs; val body = cb.inner
            val ref = Regex("r=\"([A-Z]{1,3})(\\d+)\"").find(attrs) ?: continue
            val type = Regex("t=\"(\\w+)\"").find(attrs)?.groupValues?.get(1)
            val v = Regex("<v>(.*?)</v>", DOT).find(body)?.groupValues?.get(1)?.let { unesc(it) } ?: ""
            val f = Regex("<f[^>]*>(.*?)</f>", DOT).find(body)?.groupValues?.get(1)
            var text = when {
                f != null -> "=" + unesc(f)
                type == "s" -> ss.getOrElse(v.toIntOrNull() ?: -1) { "" }
                type == "inlineStr" -> tag.find(body)?.groupValues?.get(1)?.let { unesc(it) } ?: ""
                else -> v
            }
            // text that merely starts with "=" must stay text (a leading ' is Excel's own convention)
            if (f == null && (type == "s" || type == "inlineStr" || type == "str") && text.startsWith("=")) text = "'$text"
            val k = ref.groupValues[2].toInt() - 1 to colIndex(ref.groupValues[1])
            cells[k] = text; orig[k] = rb.inner.substring(cb.start, cb.end)
            Regex("(?:^|\\s)s=\"(\\d+)\"").find(attrs)?.groupValues?.get(1)?.let { sty[k] = it }
        }
    }
    val rows = maxOf(30, (cells.keys.maxOfOrNull { it.first } ?: 0) + 5)
    val cols = maxOf(8, (cells.keys.maxOfOrNull { it.second } ?: 0) + 2)
    if (rows > MAX_ROWS + 10 || cols > MAX_COLS) error("sheet \"$name\" is too large to edit on a phone (limit $MAX_ROWS rows x $MAX_COLS columns)")
    val grid = List(rows) { r -> List(cols) { c -> cells[r to c] ?: "" }.toMutableStateList() }.toMutableStateList()
    return Sheet(name, path, grid, cells, orig, sty, rowA, xml)
}

fun readXlsx(ctx: Context, uri: Uri): List<Sheet> {
    val tag = Regex("<t(?:\\s[^>]*)?>(.*?)</t>", DOT)
    val ss = zipText(ctx, uri, "xl/sharedStrings.xml")?.let { x ->
        blocks(x, "si").map { si -> tag.findAll(si.inner.replace(Regex("<rPh.*?</rPh>", DOT), "")).joinToString("") { unesc(it.groupValues[1]) } }
    } ?: emptyList()
    val wb = zipText(ctx, uri, "xl/workbook.xml") ?: error("not a valid .xlsx")
    val rels = zipText(ctx, uri, "xl/_rels/workbook.xml.rels") ?: ""
    val targets = Regex("<Relationship\\s([^>]*?)/>", DOT).findAll(rels).associate { m ->
        val a = m.groupValues[1]
        (Regex("Id=\"([^\"]*)\"").find(a)?.groupValues?.get(1) ?: "") to (Regex("Target=\"([^\"]*)\"").find(a)?.groupValues?.get(1) ?: "")
    }
    val out = mutableListOf<Sheet>()
    Regex("<sheet\\s([^>]*?)/>", DOT).findAll(wb).forEach { m ->
        val a = m.groupValues[1]
        val name = unesc(Regex("name=\"([^\"]*)\"").find(a)?.groupValues?.get(1) ?: "Sheet")
        val rid = Regex("r:id=\"([^\"]*)\"").find(a)?.groupValues?.get(1) ?: return@forEach
        val t = targets[rid] ?: return@forEach
        val path = if (t.startsWith("/")) t.trimStart('/') else "xl/$t"
        val xml = zipText(ctx, uri, path) ?: return@forEach // chart sheets etc. are skipped
        out.add(parseSheet(name, path, xml, ss))
    }
    return out.ifEmpty { error("no worksheets found") }
}

private fun newCellXml(ref: String, st: String, v: String): String {
    fun text(t: String) = "<c r=\"$ref\"$st t=\"inlineStr\"><is><t xml:space=\"preserve\">${esc(t)}</t></is></c>"
    return when {
        v.startsWith("'") -> text(v.drop(1))
        v.startsWith("=") && v.length > 1 && !RISKY.containsMatchIn(v) -> "<c r=\"$ref\"$st><f>${esc(v.drop(1))}</f></c>"
        isNum(v) -> "<c r=\"$ref\"$st><v>$v</v></c>"
        else -> text(v)
    }
}

private fun sheetRows(s: Sheet): String {
    val dirty = s.dirty()
    return s.grid.mapIndexedNotNull { r, row ->
        val cs = row.mapIndexedNotNull { c, v ->
            val k = r to c; val o = s.origCell[k]; val ref = colName(c) + (r + 1)
            val st = s.style[k]?.let { " s=\"$it\"" } ?: ""
            when {
                o != null && v == (s.origText[k] ?: "") -> if (dirty && o.contains("<f")) o.replace(Regex("<v>.*?</v>", DOT), "") else o
                v.isEmpty() -> if (st.isEmpty()) null else "<c r=\"$ref\"$st/>"
                else -> newCellXml(ref, st, v)
            }
        }.joinToString("")
        val ra = s.rowAttrs[r]?.replace(Regex("\\s*(?:r|spans)=\"[^\"]*\""), "")?.trim()
        if (cs.isEmpty() && ra == null) null else "<row r=\"${r + 1}\"${if (ra.isNullOrEmpty()) "" else " $ra"}>$cs</row>"
    }.joinToString("")
}

private fun replaceSheetData(xml: String, rows: String): String {
    val s = xml.indexOf("<sheetData"); if (s < 0) return xml
    val gt = xml.indexOf('>', s); if (gt < 0) return xml
    val end = if (xml[gt - 1] == '/') gt + 1 else { val e = xml.indexOf("</sheetData>", gt); if (e < 0) return xml; e + "</sheetData>".length }
    return xml.substring(0, s) + "<sheetData>$rows</sheetData>" + xml.substring(end)
}

fun writeXlsx(ctx: Context, d: SheetDoc, out: OutputStream) {
    val src = d.src
    if (src != null) {
        val rep = mutableMapOf<String, String>()
        d.sheets.forEach { s -> if (s.path != null && s.dirty()) rep[s.path] = replaceSheetData(s.xml, sheetRows(s)) }
        if (rep.isEmpty()) { copyZip(ctx, src, out, rep); return }
        zipText(ctx, src, "xl/workbook.xml")?.let { w ->
            if (!w.contains("fullCalcOnLoad")) rep["xl/workbook.xml"] = w.replace("<calcPr", "<calcPr fullCalcOnLoad=\"1\"")
        }
        // a stale calculation chain makes Excel "repair" the file, so drop it (Excel rebuilds it)
        zipText(ctx, src, "[Content_Types].xml")?.let { rep["[Content_Types].xml"] = it.replace(Regex("<Override[^>]*calcChain[^>]*/>"), "") }
        zipText(ctx, src, "xl/_rels/workbook.xml.rels")?.let { rep["xl/_rels/workbook.xml.rels"] = it.replace(Regex("<Relationship\\s[^>]*calcChain[^>]*/>"), "") }
        copyZip(ctx, src, out, rep, setOf("xl/calcChain.xml"))
        return
    }
    val ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    val n = d.sheets.size
    val parts = mutableListOf(
        "[Content_Types].xml" to "$XML<Types xmlns=\"$CT\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>" +
            (1..n).joinToString("") { "<Override PartName=\"/xl/worksheets/sheet$it.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" } + "</Types>",
        "_rels/.rels" to "$XML<Relationships xmlns=\"$PKG\"><Relationship Id=\"rId1\" Type=\"$REL/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>",
        "xl/workbook.xml" to "$XML<workbook xmlns=\"$ns\" xmlns:r=\"$REL\"><sheets>" +
            d.sheets.mapIndexed { i, s -> "<sheet name=\"${escAttr(s.name)}\" sheetId=\"${i + 1}\" r:id=\"rId${i + 1}\"/>" }.joinToString("") + "</sheets></workbook>",
        "xl/_rels/workbook.xml.rels" to "$XML<Relationships xmlns=\"$PKG\">" +
            (1..n).joinToString("") { "<Relationship Id=\"rId$it\" Type=\"$REL/worksheet\" Target=\"worksheets/sheet$it.xml\"/>" } + "</Relationships>"
    )
    d.sheets.forEachIndexed { i, s -> parts.add("xl/worksheets/sheet${i + 1}.xml" to "$XML<worksheet xmlns=\"$ns\"><sheetData>${sheetRows(s)}</sheetData></worksheet>") }
    zipWrite(out, parts)
}

/** Preview calculator: =SUM/AVERAGE/MIN/MAX/COUNT(A1:B5). Excel recalculates every formula when it opens the file. */
fun evalCell(g: List<List<String>>, text: String): String {
    if (!text.startsWith("=")) return text
    val m = Regex("=(SUM|AVERAGE|MIN|MAX|COUNT)\\(([A-Z]{1,3})(\\d{1,5}):([A-Z]{1,3})(\\d{1,5})\\)", RegexOption.IGNORE_CASE)
        .matchEntire(text.trim()) ?: return "(calculated when opened in Excel)"
    val (fn, c1, r1, c2, r2) = m.destructured
    val nums = mutableListOf<Double>()
    for (r in r1.toInt() - 1..r2.toInt() - 1) for (c in colIndex(c1.uppercase())..colIndex(c2.uppercase()))
        g.getOrNull(r)?.getOrNull(c)?.takeIf { isNum(it) }?.toDoubleOrNull()?.let { nums.add(it) }
    val v = when (fn.uppercase()) {
        "SUM" -> nums.sum(); "AVERAGE" -> if (nums.isEmpty()) 0.0 else nums.average()
        "MIN" -> nums.minOrNull() ?: 0.0; "MAX" -> nums.maxOrNull() ?: 0.0; else -> nums.size.toDouble()
    }
    return if (v % 1.0 == 0.0) v.toLong().toString() else "%.4f".format(v).trimEnd('0')
}

fun sheetHtml(s: Sheet): String {
    val g = s.grid
    val lastR = g.indexOfLast { r -> r.any { it.isNotEmpty() } }
    val lastC = g.maxOfOrNull { r -> r.indexOfLast { it.isNotEmpty() } } ?: -1
    if (lastR < 0) return "<p>(empty sheet)</p>"
    return "<h3>${esc(s.name)}</h3><table>" + (0..lastR).joinToString("") { r ->
        "<tr>" + (0..lastC).joinToString("") { c -> "<td>${esc(evalCell(g, g[r][c]))}</td>" } + "</tr>"
    } + "</table>"
}
