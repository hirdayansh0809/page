package com.allinone.docs

import android.content.Context
import android.net.Uri
import android.print.PrintAttributes
import android.util.Base64
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.abs
import kotlin.math.max

/** Minimal DOM node built with the Android XML pull parser (no external entities are resolved). */
class XNode(val name: String, val attrs: Map<String, String>) {
    val kids = ArrayList<XNode>()
    var text = ""
    fun child(n: String) = kids.firstOrNull { it.name == n }
    fun w(n: String): String? = attrs["w:$n"]
    fun find(n: String): XNode? { for (k in kids) { if (k.name == n) return k; k.find(n)?.let { return it } }; return null }
}

fun parseXml(xml: String): XNode {
    val p = Xml.newPullParser()
    p.setInput(StringReader(xml))
    val root = XNode("#root", emptyMap()); val stack = ArrayList<XNode>(); stack.add(root)
    var ev = p.eventType; var count = 0
    while (ev != XmlPullParser.END_DOCUMENT) {
        when (ev) {
            XmlPullParser.START_TAG -> {
                val a = HashMap<String, String>()
                for (i in 0 until p.attributeCount) a[p.getAttributeName(i)] = p.getAttributeValue(i)
                val n = XNode(p.name, a); stack.last().kids.add(n); stack.add(n)
                if (++count > 3_000_000) error("document is too complex")
            }
            XmlPullParser.END_TAG -> stack.removeAt(stack.size - 1)
            XmlPullParser.TEXT -> stack.last().text += p.text
        }
        ev = p.next()
    }
    return root.kids.firstOrNull() ?: root
}

fun zipBytes(ctx: Context, uri: Uri, name: String, limit: Long): ByteArray? {
    ctx.contentResolver.openInputStream(uri)?.use { ins ->
        ZipInputStream(ins).use { z ->
            var e = z.nextEntry
            while (e != null) { if (e.name == name) return readLimited(z, limit); e = z.nextEntry }
        }
    }
    return null
}

class DocxResult(val html: String, val wTw: Int, val hTw: Int, val mt: Int, val mb: Int, val ml: Int, val mr: Int) {
    /** Page size and margins of the Word document, for the print / "Save as PDF" dialog. */
    fun attrs(): PrintAttributes {
        fun mils(t: Int) = t * 1000 / 1440
        val w = mils(minOf(wTw, hTw)); val h = mils(maxOf(wTw, hTw))
        val known = listOf(PrintAttributes.MediaSize.ISO_A4, PrintAttributes.MediaSize.ISO_A3, PrintAttributes.MediaSize.ISO_A5,
            PrintAttributes.MediaSize.NA_LETTER, PrintAttributes.MediaSize.NA_LEGAL)
        var ms = known.firstOrNull { abs(it.widthMils - w) < 120 && abs(it.heightMils - h) < 120 } ?: PrintAttributes.MediaSize("doc", "Document", w, h)
        if (wTw > hTw) ms = ms.asLandscape()
        return PrintAttributes.Builder().setMediaSize(ms).setMinMargins(PrintAttributes.Margins(mils(ml), mils(mt), mils(mr), mils(mb))).build()
    }
}

fun docxToHtml(ctx: Context, uri: Uri, xmlOverride: String?): DocxResult = DocxHtml(ctx, uri).convert(xmlOverride)

/**
 * Converts a .docx into HTML + CSS that keeps the source formatting as closely as practical:
 * styles (incl. inheritance), fonts, sizes, colours, bold/italic/underline/strike, highlight, alignment, indents,
 * spacing, borders, numbered/bulleted lists, tables (spans, borders, shading), images, hyperlinks, page breaks,
 * page size and margins. Not supported: headers/footers, footnotes, floating-object positions, WordArt, charts,
 * conditional table styles (banding), tab stops.
 */
class DocxHtml(private val ctx: Context, private val uri: Uri) {
    private class Lvl(val fmt: String, val text: String, val start: Int, val left: Int?, val hang: Int?)

    private val styles = HashMap<String, XNode>()
    private var defR: XNode? = null
    private var defP: XNode? = null
    private val rels = HashMap<String, Pair<String, Boolean>>()
    private val abstracts = HashMap<String, Map<Int, Lvl>>()
    private val nums = HashMap<String, String>()
    private val counters = HashMap<String, IntArray>()
    private val imgCache = HashMap<String, String?>()
    private var imgBudget = 80_000_000L
    private var depth = 0

    private val HL = mapOf("yellow" to "#FFFF00", "green" to "#00FF00", "cyan" to "#00FFFF", "magenta" to "#FF00FF", "blue" to "#0000FF",
        "red" to "#FF0000", "darkBlue" to "#000080", "darkCyan" to "#008080", "darkGreen" to "#008000", "darkMagenta" to "#800080",
        "darkRed" to "#800000", "darkYellow" to "#808000", "darkGray" to "#808080", "lightGray" to "#C0C0C0", "black" to "#000000", "white" to "#FFFFFF")

    fun convert(override: String?): DocxResult {
        val docXml = override ?: zipText(ctx, uri, "word/document.xml") ?: error("not a valid .docx")
        if (docXml.length > 15_000_000) error("document is too large to convert on a phone")
        zipText(ctx, uri, "word/styles.xml")?.let { loadStyles(parseXml(it)) }
        zipText(ctx, uri, "word/numbering.xml")?.let { loadNumbering(parseXml(it)) }
        zipText(ctx, uri, "word/_rels/document.xml.rels")?.let { loadRels(parseXml(it)) }
        val body = parseXml(docXml).child("w:body") ?: error("empty document")
        val sb = StringBuilder()
        renderBlocks(body.kids, sb, emptyList())
        val sect = body.child("w:sectPr")
        val sz = sect?.child("w:pgSz"); val mar = sect?.child("w:pgMar")
        fun n(x: XNode?, k: String, d: Int) = x?.w(k)?.toFloatOrNull()?.toInt() ?: d
        val bodyCss = LinkedHashMap<String, String>(); applyRpr(defR, bodyCss)
        val html = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><style>*{box-sizing:border-box}body{margin:0}p{margin:0}" +
            "table{border-collapse:collapse}</style></head><body style=\"${cssOf(bodyCss)}\">$sb</body></html>"
        return DocxResult(html, n(sz, "w", 11906), n(sz, "h", 16838), n(mar, "top", 1440), n(mar, "bottom", 1440), n(mar, "left", 1440), n(mar, "right", 1440))
    }

    // ---------- loading ----------
    private fun loadStyles(root: XNode) {
        val dd = root.child("w:docDefaults")
        defR = dd?.child("w:rPrDefault")?.child("w:rPr"); defP = dd?.child("w:pPrDefault")?.child("w:pPr")
        for (s in root.kids) if (s.name == "w:style") s.w("styleId")?.let { styles[it] = s }
    }

    private fun loadNumbering(root: XNode) {
        for (a in root.kids) {
            if (a.name == "w:abstractNum") {
                val id = a.w("abstractNumId") ?: continue
                val m = HashMap<Int, Lvl>()
                for (l in a.kids) if (l.name == "w:lvl") {
                    val il = l.w("ilvl")?.toIntOrNull() ?: continue
                    val ind = l.child("w:pPr")?.child("w:ind")
                    m[il] = Lvl(l.child("w:numFmt")?.w("val") ?: "decimal", l.child("w:lvlText")?.w("val") ?: "",
                        l.child("w:start")?.w("val")?.toIntOrNull() ?: 1,
                        (ind?.w("left") ?: ind?.w("start"))?.toIntOrNull(), ind?.w("hanging")?.toIntOrNull())
                }
                abstracts[id] = m
            } else if (a.name == "w:num") {
                val id = a.w("numId") ?: continue
                a.child("w:abstractNumId")?.w("val")?.let { nums[id] = it }
            }
        }
    }

    private fun loadRels(root: XNode) {
        for (r in root.kids) {
            val id = r.attrs["Id"] ?: continue; val t = r.attrs["Target"] ?: continue
            rels[id] = t to (r.attrs["TargetMode"] == "External")
        }
    }

    // ---------- helpers ----------
    private fun f2(v: Float) = String.format(Locale.US, "%.2f", v)
    private fun pt(v: Float) = f2(v) + "pt"
    private fun clr(s: String?): String? = if (s != null && Regex("[0-9A-Fa-f]{6}").matches(s)) "#$s" else null
    private fun on(n: XNode) = n.w("val").let { it == null || (it != "0" && it != "false" && it != "off") }

    private fun family(name: String): String {
        val n = name.filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }.trim()
        val l = n.lowercase()
        val generic = when {
            "courier" in l || "mono" in l || "consolas" in l || "code" in l -> "monospace"
            "sans" !in l && listOf("times", "cambria", "georgia", "garamond", "book", "palatino", "serif", "minion").any { it in l } -> "serif"
            else -> "sans-serif"
        }
        return if (n.isEmpty()) generic else "'$n', $generic"
    }

    private fun chain(id: String?): List<XNode> {
        val out = ArrayList<XNode>(); var cur = id; var guard = 0
        while (cur != null && guard++ < 20) { val s = styles[cur] ?: break; out.add(0, s); cur = s.child("w:basedOn")?.w("val") }
        return out
    }
    private fun defaultId(type: String) = styles.values.firstOrNull { it.w("type") == type && it.w("default") == "1" }?.w("styleId")

    private fun applyRpr(r: XNode?, m: MutableMap<String, String>) {
        if (r == null) return
        for (k in r.kids) when (k.name) {
            "w:b" -> m["font-weight"] = if (on(k)) "bold" else "normal"
            "w:i" -> m["font-style"] = if (on(k)) "italic" else "normal"
            "w:u" -> if (k.w("val") == "none") m.remove("_u") else m["_u"] = "1"
            "w:strike", "w:dstrike" -> if (on(k)) m["_s"] = "1" else m.remove("_s")
            "w:color" -> { val c = clr(k.w("val")); if (c != null) m["color"] = c else m.remove("color") }
            "w:sz" -> k.w("val")?.toFloatOrNull()?.let { m["font-size"] = pt(it / 2) }
            "w:highlight" -> HL[k.w("val")]?.let { m["background-color"] = it }
            "w:shd" -> clr(k.w("fill"))?.let { m["background-color"] = it }
            "w:rFonts" -> (k.w("ascii") ?: k.w("hAnsi") ?: k.w("cs"))?.let { m["font-family"] = family(it) }
            "w:caps" -> if (on(k)) m["text-transform"] = "uppercase"
            "w:smallCaps" -> if (on(k)) m["font-variant"] = "small-caps"
            "w:vertAlign" -> when (k.w("val")) {
                "superscript" -> { m["vertical-align"] = "super"; m["font-size"] = "smaller" }
                "subscript" -> { m["vertical-align"] = "sub"; m["font-size"] = "smaller" }
                else -> m.remove("vertical-align")
            }
            "w:spacing" -> k.w("val")?.toFloatOrNull()?.let { m["letter-spacing"] = pt(it / 20) }
            "w:vanish" -> if (on(k)) m["display"] = "none"
        }
    }

    private fun border(n: XNode?): String? {
        val v = n?.w("val") ?: return null
        if (v == "nil" || v == "none") return null
        val w = max(0.5f, (n.w("sz")?.toFloatOrNull() ?: 4f) / 8f)
        val style = if (v == "dotted" || v == "dashed" || v == "double") v else "solid"
        return "${pt(w)} $style ${clr(n.w("color")) ?: "#000000"}"
    }

    private fun applyPpr(p: XNode?, m: MutableMap<String, String>) {
        if (p == null) return
        for (k in p.kids) when (k.name) {
            "w:jc" -> m["text-align"] = when (k.w("val")) { "center" -> "center"; "right", "end" -> "right"; "both", "distribute" -> "justify"; else -> "left" }
            "w:ind" -> {
                (k.w("left") ?: k.w("start"))?.toFloatOrNull()?.let { m["margin-left"] = pt(it / 20) }
                (k.w("right") ?: k.w("end"))?.toFloatOrNull()?.let { m["margin-right"] = pt(it / 20) }
                k.w("firstLine")?.toFloatOrNull()?.let { m["text-indent"] = pt(it / 20) }
                k.w("hanging")?.toFloatOrNull()?.let { m["text-indent"] = pt(-it / 20) }
            }
            "w:spacing" -> {
                k.w("before")?.toFloatOrNull()?.let { m["margin-top"] = pt(it / 20) }
                k.w("after")?.toFloatOrNull()?.let { m["margin-bottom"] = pt(it / 20) }
                k.w("line")?.toFloatOrNull()?.let { l ->
                    val rule = k.w("lineRule")
                    m["line-height"] = if (rule == null || rule == "auto") f2(l / 240f * 1.15f) else pt(l / 20)
                }
            }
            "w:shd" -> clr(k.w("fill"))?.let { m["background-color"] = it }
            "w:pBdr" -> for (s in listOf("top", "bottom", "left", "right")) border(k.child("w:$s"))?.let { m["border-$s"] = it }
            "w:pageBreakBefore" -> if (on(k)) m["break-before"] = "page"
        }
    }

    private fun cssOf(m: Map<String, String>): String {
        val sb = StringBuilder()
        for ((k, v) in m) if (!k.startsWith("_")) sb.append(k).append(':').append(v).append(';')
        val deco = listOfNotNull(if ("_u" in m) "underline" else null, if ("_s" in m) "line-through" else null)
        if (deco.isNotEmpty()) sb.append("text-decoration:").append(deco.joinToString(" ")).append(';')
        return sb.toString()
    }

    // ---------- numbering ----------
    private fun roman(n: Int): String {
        var v = n.coerceIn(1, 3999); val sb = StringBuilder()
        for ((a, s) in listOf(1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC", 50 to "L", 40 to "XL", 10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I"))
            while (v >= a) { sb.append(s); v -= a }
        return sb.toString()
    }
    private fun letters(n: Int): String { var v = n; val sb = StringBuilder(); while (v > 0) { v--; sb.insert(0, 'a' + v % 26); v /= 26 }; return sb.toString() }
    private fun fmtNum(v: Int, fmt: String) = when (fmt) {
        "lowerLetter" -> letters(v); "upperLetter" -> letters(v).uppercase()
        "lowerRoman" -> roman(v).lowercase(); "upperRoman" -> roman(v)
        "decimalZero" -> "%02d".format(v); else -> v.toString()
    }
    private fun bullet(t: String): String = when {
        t.isBlank() -> "\u2022"
        t[0].code in 0xF000..0xF0FF -> if (t[0].code == 0xF0A7) "\u25AA" else "\u2022"
        t == "o" -> "\u25E6"
        else -> t
    }
    private fun nextPrefix(numId: String, il: Int): String {
        val lv = abstracts[nums[numId]] ?: return ""
        val cur = lv[il] ?: return ""
        if (cur.fmt == "bullet") return bullet(cur.text)
        val c = counters.getOrPut(numId) { IntArray(9) { -1 } }
        val i = il.coerceIn(0, 8)
        c[i] = if (c[i] < 0) cur.start else c[i] + 1
        for (j in i + 1..8) c[j] = -1
        return Regex("%([1-9])").replace(cur.text) { m ->
            val j = m.groupValues[1].toInt() - 1
            fmtNum(if (c[j] < 0) (lv[j]?.start ?: 1) else c[j], lv[j]?.fmt ?: "decimal")
        }
    }

    // ---------- blocks ----------
    private fun renderBlocks(kids: List<XNode>, sb: StringBuilder, tblStyle: List<XNode>) {
        if (depth > 6) return
        depth++
        for (k in kids) when (k.name) {
            "w:p" -> para(k, tblStyle, sb)
            "w:tbl" -> table(k, sb)
            "w:sdt" -> k.child("w:sdtContent")?.let { renderBlocks(it.kids, sb, tblStyle) }
            "w:ins", "w:customXml" -> renderBlocks(k.kids, sb, tblStyle)
        }
        depth--
    }

    private fun para(p: XNode, tblStyle: List<XNode>, sb: StringBuilder) {
        val ppr = p.child("w:pPr")
        val chain = chain(ppr?.child("w:pStyle")?.w("val") ?: defaultId("paragraph"))
        val m = LinkedHashMap<String, String>()
        val pm = LinkedHashMap<String, String>(); val rm = LinkedHashMap<String, String>()
        applyPpr(defP, pm); applyRpr(defR, rm)
        for (s in tblStyle) { applyPpr(s.child("w:pPr"), pm); applyRpr(s.child("w:rPr"), rm) }
        for (s in chain) { applyPpr(s.child("w:pPr"), pm); applyRpr(s.child("w:rPr"), rm) }
        val numPr = ppr?.child("w:numPr") ?: chain.asReversed().firstNotNullOfOrNull { it.child("w:pPr")?.child("w:numPr") }
        val numId = numPr?.child("w:numId")?.w("val")
        var prefix = ""; var hang = 0f
        if (numId != null && numId != "0") {
            val il = numPr.child("w:ilvl")?.w("val")?.toIntOrNull() ?: 0
            val lv = abstracts[nums[numId]]?.get(il)
            if (lv != null) {
                prefix = nextPrefix(numId, il)
                lv.left?.let { pm["margin-left"] = pt(it / 20f) }
                lv.hang?.let { pm["text-indent"] = pt(-it / 20f); hang = it / 20f }
            }
        }
        applyPpr(ppr, pm)
        val inner = StringBuilder(); runs(p, inner)
        if (inner.isEmpty()) {
            val mark = LinkedHashMap<String, String>(); applyRpr(ppr?.child("w:rPr"), mark)
            mark["font-size"]?.let { rm["font-size"] = it }
            if (prefix.isEmpty()) inner.append("<br>")
        }
        m.putAll(pm); m.putAll(rm)
        sb.append("<p style=\"white-space:pre-wrap;").append(cssOf(m)).append("\">")
        if (prefix.isNotEmpty()) sb.append("<span style=\"display:inline-block;min-width:").append(pt(if (hang > 0) hang else 18f)).append("\">").append(esc(prefix)).append("</span>")
        sb.append(inner).append("</p>")
    }

    // ---------- runs ----------
    private fun runs(parent: XNode, sb: StringBuilder) {
        for (k in parent.kids) when (k.name) {
            "w:r" -> run(k, sb)
            "w:hyperlink" -> {
                val t = k.attrs["r:id"]?.let { rels[it] }
                val href = if (t != null && t.second && Regex("^(https?://|mailto:)", RegexOption.IGNORE_CASE).containsMatchIn(t.first)) t.first else null
                if (href != null) { sb.append("<a href=\"").append(escAttr(href)).append("\">"); runs(k, sb); sb.append("</a>") } else runs(k, sb)
            }
            "w:ins", "w:smartTag", "w:fldSimple", "w:customXml", "w:bdo", "w:dir" -> runs(k, sb)
            "w:sdt" -> k.child("w:sdtContent")?.let { runs(it, sb) }
            "mc:AlternateContent" -> (k.child("mc:Choice") ?: k.child("mc:Fallback"))?.let { runs(it, sb) }
        }
    }

    private fun run(r: XNode, sb: StringBuilder) {
        val rm = LinkedHashMap<String, String>()
        for (s in chain(r.child("w:rPr")?.child("w:rStyle")?.w("val"))) applyRpr(s.child("w:rPr"), rm)
        applyRpr(r.child("w:rPr"), rm)
        val c = StringBuilder(); runContent(r, c)
        if (c.isEmpty()) return
        val css = cssOf(rm)
        if (css.isEmpty()) sb.append(c) else sb.append("<span style=\"").append(css).append("\">").append(c).append("</span>")
    }

    private fun runContent(r: XNode, c: StringBuilder) {
        for (k in r.kids) when (k.name) {
            "w:t" -> c.append(esc(k.text))
            "w:tab" -> c.append("<span style=\"display:inline-block;width:36pt\"></span>")
            "w:br" -> if (k.w("type") == "page") c.append("<span style=\"display:block;height:0;break-after:page;page-break-after:always\"></span>") else c.append("<br>")
            "w:cr" -> c.append("<br>")
            "w:noBreakHyphen" -> c.append("\u2011")
            "w:drawing" -> drawing(k, c)
            "w:pict" -> pict(k, c)
            "mc:AlternateContent" -> (k.child("mc:Choice") ?: k.child("mc:Fallback"))?.let { runContent(it, c) }
        }
    }

    private fun dataUri(rid: String): String? = imgCache.getOrPut(rid) {
        val t = rels[rid]?.takeIf { !it.second }?.first ?: return@getOrPut null
        var path = if (t.startsWith("/")) t.trimStart('/') else "word/$t"
        while (path.contains("/../")) path = path.replace(Regex("[^/]+/\\.\\./"), "")
        val mime = when (path.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "gif" -> "image/gif"; "bmp" -> "image/bmp"; "webp" -> "image/webp"; else -> return@getOrPut null
        }
        val bytes = zipBytes(ctx, uri, path, 8_000_000) ?: return@getOrPut null
        if (bytes.size > imgBudget) return@getOrPut null
        imgBudget -= bytes.size
        "data:$mime;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun textBox(tb: XNode, c: StringBuilder) {
        c.append("<span style=\"display:inline-block;vertical-align:top;border:0.75pt solid #000;padding:3pt\">")
        renderBlocks(tb.kids, c, emptyList()); c.append("</span>")
    }

    private fun drawing(k: XNode, c: StringBuilder) {
        val ext = k.find("wp:extent")
        val cx = ext?.attrs?.get("cx")?.toFloatOrNull()
        val blip = k.find("a:blip")
        val src = blip?.attrs?.get("r:embed")?.let { dataUri(it) }
        if (src != null) {
            val w = if (cx != null) "width:${pt(cx / 12700f)};" else ""
            c.append("<img src=\"").append(src).append("\" style=\"").append(w).append("max-width:100%;height:auto\">"); return
        }
        k.find("w:txbxContent")?.let { textBox(it, c) }
    }

    private fun pict(k: XNode, c: StringBuilder) {
        val img = k.find("v:imagedata")
        val src = (img?.attrs?.get("r:id"))?.let { dataUri(it) }
        if (src != null) {
            val w = k.find("v:shape")?.attrs?.get("style")?.let { Regex("width:([0-9.]+)pt").find(it)?.groupValues?.get(1)?.toFloatOrNull() }
            c.append("<img src=\"").append(src).append("\" style=\"").append(if (w != null) "width:${pt(w)};" else "").append("max-width:100%;height:auto\">"); return
        }
        k.find("w:txbxContent")?.let { textBox(it, c) }
    }

    // ---------- tables ----------
    private class Cell(val node: XNode, val col: Int, val span: Int, val vm: Int)

    private fun table(t: XNode, sb: StringBuilder) {
        val tp = t.child("w:tblPr")
        val tchain = chain(tp?.child("w:tblStyle")?.w("val"))
        val borders = HashMap<String, XNode>(); val mar = HashMap<String, Float>()
        fun absorb(pr: XNode?) {
            pr?.child("w:tblBorders")?.kids?.forEach { borders[it.name.removePrefix("w:").replace("start", "left").replace("end", "right")] = it }
            pr?.child("w:tblCellMar")?.kids?.forEach { k -> k.w("w")?.toFloatOrNull()?.let { mar[k.name.removePrefix("w:").replace("start", "left").replace("end", "right")] = it / 20 } }
        }
        tchain.forEach { absorb(it.child("w:tblPr")) }; absorb(tp)
        val cols = t.child("w:tblGrid")?.kids?.filter { it.name == "w:gridCol" }?.map { (it.w("w")?.toFloatOrNull() ?: 0f) / 20f } ?: emptyList()
        val tw = tp?.child("w:tblW")
        val width = when (tw?.w("type")) {
            "dxa" -> tw.w("w")?.toFloatOrNull()?.let { pt(it / 20) }
            "pct" -> tw.w("w")?.toFloatOrNull()?.let { "${f2(it / 50f)}%" }
            else -> null
        } ?: if (cols.isNotEmpty()) pt(cols.sum()) else "100%"
        val jc = tp?.child("w:jc")?.w("val")
        val ind = tp?.child("w:tblInd")?.w("w")?.toFloatOrNull()?.let { "margin-left:${pt(it / 20)};" } ?: ""
        sb.append("<table style=\"border-collapse:collapse;table-layout:fixed;width:").append(width).append(';').append(ind)
        if (jc == "center") sb.append("margin-left:auto;margin-right:auto;") else if (jc == "right") sb.append("margin-left:auto;")
        sb.append("\">")
        if (cols.isNotEmpty()) { sb.append("<colgroup>"); cols.forEach { sb.append("<col style=\"width:").append(pt(it)).append("\">") }; sb.append("</colgroup>") }
        val rows = t.kids.filter { it.name == "w:tr" }
        val grid = rows.map { tr ->
            var col = tr.child("w:trPr")?.child("w:gridBefore")?.w("val")?.toIntOrNull() ?: 0
            tr.kids.filter { it.name == "w:tc" }.map { tc ->
                val pr = tc.child("w:tcPr")
                val span = pr?.child("w:gridSpan")?.w("val")?.toIntOrNull() ?: 1
                val vmN = pr?.child("w:vMerge")
                val vm = if (vmN == null) 0 else if (vmN.w("val") == "restart") 1 else 2
                Cell(tc, col, span, vm).also { col += span }
            }
        }
        val ncols = max(cols.size, grid.maxOfOrNull { r -> r.sumOf { it.span } } ?: 1)
        for ((ri, tr) in rows.withIndex()) {
            val h = tr.child("w:trPr")?.child("w:trHeight")?.w("val")?.toFloatOrNull()?.let { "height:${pt(it / 20)}" } ?: ""
            sb.append("<tr style=\"").append(h).append("\">")
            for (cell in grid[ri]) {
                if (cell.vm == 2) continue
                var rowspan = 1
                if (cell.vm == 1) {
                    var r2 = ri + 1
                    while (r2 < rows.size && grid[r2].any { it.col == cell.col && it.vm == 2 }) { rowspan++; r2++ }
                }
                val pr = cell.node.child("w:tcPr"); val tcb = pr?.child("w:tcBorders")
                fun side(own: String, alt: String, key: String): String {
                    val o = tcb?.child("w:$own") ?: tcb?.child("w:$alt")
                    return if (o != null) (border(o) ?: "none") else (border(borders[key]) ?: "none")
                }
                val css = StringBuilder()
                css.append("border-top:").append(side("top", "top", if (ri == 0) "top" else "insideH")).append(';')
                css.append("border-bottom:").append(side("bottom", "bottom", if (ri + rowspan >= rows.size) "bottom" else "insideH")).append(';')
                css.append("border-left:").append(side("left", "start", if (cell.col == 0) "left" else "insideV")).append(';')
                css.append("border-right:").append(side("right", "end", if (cell.col + cell.span >= ncols) "right" else "insideV")).append(';')
                css.append("padding:").append(pt(mar["top"] ?: 0f)).append(' ').append(pt(mar["right"] ?: 5.4f)).append(' ')
                    .append(pt(mar["bottom"] ?: 0f)).append(' ').append(pt(mar["left"] ?: 5.4f)).append(";vertical-align:")
                    .append(when (pr?.child("w:vAlign")?.w("val")) { "center" -> "middle"; "bottom" -> "bottom"; else -> "top" }).append(';')
                clr(pr?.child("w:shd")?.w("fill"))?.let { css.append("background-color:").append(it).append(';') }
                sb.append("<td colspan=\"").append(cell.span).append("\" rowspan=\"").append(rowspan).append("\" style=\"").append(css).append("\">")
                val cb = StringBuilder(); renderBlocks(cell.node.kids, cb, tchain)
                sb.append(if (cb.isEmpty()) "&nbsp;" else cb).append("</td>")
            }
            sb.append("</tr>")
        }
        sb.append("</table>")
    }
}
