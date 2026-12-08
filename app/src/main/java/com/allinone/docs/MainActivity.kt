package com.allinone.docs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PDFBoxResourceLoader.init(applicationContext)
        // remove temporary print copies left over from earlier sessions
        cacheDir.listFiles { f -> f.name.startsWith("print-") }?.forEach { it.delete() }
        val start = intent?.data
        setContent { MaterialTheme { App(start) } }
    }
}

sealed class Doc(val name: String)
class PdfDoc(name: String, val uri: Uri) : Doc(name)
class WordDoc(name: String, val paras: SnapshotStateList<Para>, val src: Uri?, val xml: String) : Doc(name)
class SheetDoc(name: String, val sheets: List<Sheet>, val src: Uri?) : Doc(name)
class TextDoc(name: String, val text: MutableState<String>) : Doc(name)
class ImgItem(val uri: Uri, val name: String)
class ImagesDoc : Doc("Images to PDF") { val items = mutableStateListOf<ImgItem>() }

typealias Saver = (String, (OutputStream) -> Unit) -> Unit

fun toastMain(ctx: Context, m: String) { Handler(Looper.getMainLooper()).post { Toast.makeText(ctx, m, Toast.LENGTH_LONG).show() } }

fun loadDoc(ctx: Context, uri: Uri): Doc {
    val name = displayName(ctx, uri)
    val size = fileSize(ctx, uri)
    return when (val ext = name.substringAfterLast('.', "").lowercase()) {
        "pdf" -> PdfDoc(name, uri)
        "docx" -> {
            if (size > MAX_OFFICE_FILE) error("file is too large for a phone (limit 60 MB)")
            val (xml, ps) = readDocx(ctx, uri); WordDoc(name, ps.toMutableStateList(), uri, xml)
        }
        "xlsx" -> {
            if (size > MAX_OFFICE_FILE) error("file is too large for a phone (limit 60 MB)")
            SheetDoc(name, readXlsx(ctx, uri), uri)
        }
        "txt", "csv", "md", "json", "xml", "log", "html", "" -> {
            if (size > MAX_TEXT_FILE) error("text file is too large (limit 20 MB)")
            TextDoc(name, mutableStateOf(ctx.contentResolver.openInputStream(uri)!!.use { readLimited(it, MAX_TEXT_FILE).toString(Charsets.UTF_8) }))
        }
        else -> error(".$ext is not supported yet. In Word/Excel use Save As -> .docx / .xlsx first")
    }
}

@Composable
fun App(startUri: Uri?) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var doc by remember { mutableStateOf<Doc?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<((Uri) -> Unit)?>(null) }
    fun toast(m: String) = Toast.makeText(ctx, m, Toast.LENGTH_LONG).show()
    fun open(uri: Uri) {
        if (uri.scheme != "content") { toast("Please open files through the file picker or 'Open with'"); return }
        scope.launch {
            busy = true
            try { doc = withContext(Dispatchers.IO) { loadDoc(ctx, uri) } }
            catch (e: CancellationException) { throw e }
            catch (e: Throwable) { toast("Cannot open: ${e.message ?: e.javaClass.simpleName}") }
            finally { busy = false }
        }
    }
    LaunchedEffect(Unit) { startUri?.let { open(it) } }
    val opener = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) open(u) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { u ->
        if (u != null) scope.launch {
            busy = true
            try { withContext(Dispatchers.IO) { pending?.invoke(u) }; toast("Saved") }
            catch (e: CancellationException) { throw e }
            catch (e: Throwable) { toast("Save failed: ${e.message ?: e.javaClass.simpleName}") }
            finally { busy = false }
        }
    }
    val save: Saver = { name, write -> pending = { u -> ctx.contentResolver.openOutputStream(u)!!.use(write) }; saver.launch(name) }

    fun exportPdf(uri: Uri) {
        if (uri.scheme != "content") { toast("Please pick the file through the file picker"); return }
        scope.launch {
            busy = true
            try {
                val name = displayName(ctx, uri)
                when (val ext = name.substringAfterLast('.', "").lowercase()) {
                    "docx" -> {
                        val r = withContext(Dispatchers.IO) {
                            if (fileSize(ctx, uri) > MAX_OFFICE_FILE) error("file is too large for a phone (limit 60 MB)")
                            docxToHtml(ctx, uri, null)
                        }
                        printHtmlRaw(ctx, name, r.html, r.attrs())
                        toast("Choose \"Save as PDF\" in the print window")
                    }
                    "xlsx" -> {
                        val sh = withContext(Dispatchers.IO) { readXlsx(ctx, uri) }
                        printHtml(ctx, name, sh.joinToString("<br>") { sheetHtml(it) })
                        toast("Choose \"Save as PDF\" in the print window")
                    }
                    "txt", "csv", "md", "log", "json", "xml" -> {
                        val t = withContext(Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)!!.use { readLimited(it, MAX_TEXT_FILE).toString(Charsets.UTF_8) } }
                        printHtml(ctx, name, "<pre style=\"white-space:pre-wrap\">${esc(t)}</pre>")
                        toast("Choose \"Save as PDF\" in the print window")
                    }
                    "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif" -> { val i = ImagesDoc(); i.items.add(ImgItem(uri, name)); doc = i }
                    "pdf" -> toast("That file is already a PDF")
                    else -> toast(".$ext cannot be converted yet. Supported: Word (.docx), Excel (.xlsx), text and images")
                }
            }
            catch (e: CancellationException) { throw e }
            catch (e: Throwable) { toast("Cannot create PDF: ${e.message ?: e.javaClass.simpleName}") }
            finally { busy = false }
        }
    }
    val filePdfPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) exportPdf(u) }

    val d = doc
    BackHandler(d != null) { doc = null }
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                if (d == null) Home({ opener.launch(arrayOf("*/*")) }, { doc = it }, { doc = ImagesDoc() }, { filePdfPicker.launch(arrayOf("*/*")) })
                else {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ doc = null }) { Text("← Home") }
                        Text(d.name, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                    when (d) {
                        is PdfDoc -> PdfScreen(d, save)
                        is WordDoc -> WordScreen(d, save)
                        is SheetDoc -> SheetScreen(d, save)
                        is TextDoc -> TextScreen(d, save)
                        is ImagesDoc -> ImagesScreen(d, save)
                    }
                }
            }
            if (busy) Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
        }
    }
}

@Composable
fun Home(onOpen: () -> Unit, onNew: (Doc) -> Unit, onImagesPdf: () -> Unit, onFilePdf: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Text("Pager", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Text("Read, edit & print PDF, Word, Excel and text", Modifier.padding(bottom = 32.dp))
        Button(onOpen, Modifier.fillMaxWidth().height(56.dp)) { Text("Open a file") }
        Text("Create new", Modifier.padding(top = 32.dp, bottom = 8.dp))
        OutlinedButton({ onNew(WordDoc("Untitled.docx", mutableStateListOf(Para("")), null, "")) }, Modifier.fillMaxWidth()) { Text("Word document") }
        OutlinedButton({ onNew(SheetDoc("Untitled.xlsx", listOf(Sheet("Sheet1", null, newGrid())), null)) }, Modifier.fillMaxWidth()) { Text("Excel spreadsheet") }
        OutlinedButton({ onNew(TextDoc("Untitled.txt", mutableStateOf(""))) }, Modifier.fillMaxWidth()) { Text("Text note") }
        Text("Create PDF", Modifier.padding(top = 24.dp, bottom = 8.dp))
        OutlinedButton(onImagesPdf, Modifier.fillMaxWidth()) { Text("From images (photos, scans)") }
        OutlinedButton(onFilePdf, Modifier.fillMaxWidth()) { Text("From Word / Excel / text file") }
        Text("Maintained by Ni30", Modifier.padding(top = 32.dp), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun Bar(content: @Composable RowScope.() -> Unit) =
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)

@Composable
fun Tog(on: Boolean, label: String, click: () -> Unit) = if (on) Button(click) { Text(label) } else OutlinedButton(click) { Text(label) }

// ===================== WORD =====================
@Composable
fun WordScreen(d: WordDoc, save: Saver) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var sel by remember { mutableIntStateOf(0) }
    val cur = d.paras.getOrNull(sel)
    Column(Modifier.fillMaxSize()) {
        Bar {
            Button({ save(d.name.withExt("docx")) { writeDocx(ctx, d, it) } }) { Text("Save") }
            OutlinedButton({
                val src = d.src
                if (src == null) printHtml(ctx, d.name, wordHtml(d.paras))
                else scope.launch {
                    try {
                        val r = withContext(Dispatchers.IO) { docxToHtml(ctx, src, mergedDocxXml(d)) }
                        printHtmlRaw(ctx, d.name, r.html, r.attrs())
                    } catch (e: CancellationException) { throw e }
                    catch (e: Throwable) {
                        Toast.makeText(ctx, "Exact layout not available (${e.message}); printing simplified text", Toast.LENGTH_LONG).show()
                        printHtml(ctx, d.name, wordHtml(d.paras))
                    }
                }
            }) { Text("Print / PDF") }
            Tog(cur?.bold == true, "B") { cur?.let { it.bold = !it.bold } }
            Tog(cur?.italic == true, "I") { cur?.let { it.italic = !it.italic } }
            Tog((cur?.size ?: 0) >= 32, "Heading") { cur?.let { if (it.size >= 32) { it.size = 0; it.bold = false } else { it.size = 32; it.bold = true } } }
            OutlinedButton({ d.paras.add(sel + 1, Para("")) }) { Text("+ Below") }
            OutlinedButton({ if (d.paras.size > 1 && cur != null) { d.paras.removeAt(sel); sel = 0 } else cur?.text = "" }) { Text("Delete") }
        }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            itemsIndexed(d.paras) { i, p ->
                OutlinedTextField(p.text, { p.text = it }, Modifier.fillMaxWidth().padding(vertical = 4.dp).onFocusChanged { if (it.isFocused) sel = i },
                    textStyle = TextStyle(fontSize = if (p.size > 0) (p.size / 2f).sp else 16.sp,
                        fontWeight = if (p.bold) FontWeight.Bold else FontWeight.Normal,
                        fontStyle = if (p.italic) FontStyle.Italic else FontStyle.Normal))
            }
        }
    }
}

// ===================== EXCEL =====================
@Composable
fun SheetScreen(d: SheetDoc, save: Saver) {
    val ctx = LocalContext.current
    var si by remember { mutableIntStateOf(0) }
    var sel by remember { mutableStateOf(0 to 0) }
    val s = d.sheets[si]; val g = s.grid
    Column(Modifier.fillMaxSize()) {
        Bar {
            Button({ save(d.name.withExt("xlsx")) { writeXlsx(ctx, d, it) } }) { Text("Save") }
            OutlinedButton({ printHtml(ctx, d.name, d.sheets.joinToString("<br>") { sheetHtml(it) }) }) { Text("Print") }
            OutlinedButton({ if (g.size < MAX_ROWS) g.add(List(g[0].size) { "" }.toMutableStateList()) }) { Text("+ Row") }
            OutlinedButton({ if (g[0].size < MAX_COLS) g.forEach { it.add("") } }) { Text("+ Col") }
        }
        if (d.sheets.size > 1) Bar { d.sheets.forEachIndexed { i, sh -> Tog(i == si, sh.name) { si = i; sel = 0 to 0 } } }
        val cur = g.getOrNull(sel.first)?.getOrNull(sel.second) ?: ""
        Text("${colName(sel.second)}${sel.first + 1}:  ${evalCell(g, cur)}", Modifier.padding(horizontal = 8.dp, vertical = 4.dp), fontWeight = FontWeight.Bold)
        Text("Start a cell with ' to keep it as plain text.", Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall)
        Box(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
            LazyColumn {
                item { Row { Spacer(Modifier.width(36.dp)); g[0].indices.forEach { c -> Box(Modifier.width(96.dp), Alignment.Center) { Text(colName(c), fontWeight = FontWeight.Bold) } } } }
                itemsIndexed(g) { r, row ->
                    Row {
                        Box(Modifier.width(36.dp).height(40.dp), Alignment.Center) { Text("${r + 1}") }
                        row.forEachIndexed { c, v ->
                            BasicTextField(v, { row[c] = it }, Modifier.width(96.dp).height(40.dp).border(0.5.dp, Color.Gray).padding(6.dp)
                                .onFocusChanged { if (it.isFocused) sel = r to c }, singleLine = true)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TextScreen(d: TextDoc, save: Saver) {
    val ctx = LocalContext.current
    Column(Modifier.fillMaxSize()) {
        Bar {
            Button({ save(d.name) { it.write(d.text.value.toByteArray()) } }) { Text("Save") }
            OutlinedButton({ printHtml(ctx, d.name, "<pre style=\"white-space:pre-wrap\">${esc(d.text.value)}</pre>") }) { Text("Print") }
        }
        OutlinedTextField(d.text.value, { d.text.value = it }, Modifier.fillMaxSize().padding(horizontal = 8.dp))
    }
}

// ===================== PDF =====================
/** kind: text | edit | pen | hl | cover | redact.  x,y,w,h are fractions of the page; size is in PDF points. */
class Ann(val kind: String, val page: Int, val x: Float, val y: Float, val w: Float = 0f, val h: Float = 0f,
          val text: String? = null, val size: Float = 14f, val pts: List<Offset> = emptyList(), val font: String = "", val color: Int = 0)

class Line(val text: String, val x: Float, val base: Float, val w: Float, val size: Float, val font: String = "", val color: Int = 0)

class LineGrabber(private val out: MutableList<Line>) : PDFTextStripper() {
    private val colors = java.util.IdentityHashMap<TextPosition, Int>()

    // remember the fill colour that was active when each character was drawn
    override fun processTextPosition(text: TextPosition) {
        colors[text] = runCatching { graphicsState.nonStrokingColor.toRGB() and 0xFFFFFF }.getOrDefault(0)
        super.processTextPosition(text)
    }

    override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
        if (textPositions.isEmpty() || text.isBlank()) return
        val f = textPositions.first(); val l = textPositions.last()
        out.add(Line(text, f.xDirAdj, f.yDirAdj, l.xDirAdj + l.widthDirAdj - f.xDirAdj, f.fontSizeInPt, f.font?.name ?: "", colors[f] ?: 0))
    }
}

fun pageLines(doc: PDDocument, i: Int): List<Line> {
    val out = mutableListOf<Line>(); val s = LineGrabber(out)
    s.startPage = i + 1; s.endPage = i + 1; s.getText(doc)
    return out
}

/** Thread-safe (PdfRenderer allows one open page at a time). Guards against zero / absurd page sizes. */
fun renderPage(r: PdfRenderer, i: Int): Pair<Bitmap, Float> = synchronized(r) {
    val p = r.openPage(i)
    try {
        require(p.width > 0 && p.height > 0) { "page has an invalid size" }
        val w = 1080; val h = (w.toFloat() * p.height / p.width).toInt().coerceIn(1, 6000)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        b.eraseColor(android.graphics.Color.WHITE)
        p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        b to p.width.toFloat()
    } finally { p.close() }
}

/** One page of the edited document. src = page index in the original file, or -1 for a new blank page. */
class PageRef(val id: Int, val src: Int, r: Int = 0) { var rot by mutableIntStateOf(r) }

fun blankPage(): Pair<Bitmap, Float> {
    val b = Bitmap.createBitmap(1080, 1528, Bitmap.Config.ARGB_8888); b.eraseColor(android.graphics.Color.WHITE)
    return b to 595f
}

/**
 * Chooses the font for edited text, best match first:
 * 1. the ORIGINAL font object from the PDF (if it contains every needed glyph)
 * 2. a font file the user supplied ("Font file" button)
 * 3. an Android system font of the same family/weight/style
 * 4. the closest standard PDF font (Times / Helvetica / Courier, bold/italic kept)
 */
private class FontPicker(val ctx: Context, val doc: PDDocument, val userUri: Uri?, val shrink: Boolean) {
    private var user: PDFont? = null
    private var userTried = false
    private val sys = mutableMapOf<String, PDFont?>()
    var substituted = 0

    private fun ok(f: PDFont, t: String) = runCatching { f.encode(t); true }.getOrDefault(false)
    private fun ascii(t: String) = t.filter { it.code in 32..126 }
    private fun has(n: String, vararg k: String) = k.any { it in n }
    private fun serif(n: String) = "sans" !in n && has(n, "times", "serif", "georgia", "garamond", "cambria", "minion", "palatino", "book")

    private fun userFont(): PDFont? {
        if (!userTried) {
            userTried = true
            user = userUri?.let { u -> runCatching { ctx.contentResolver.openInputStream(u)!!.use { PDType0Font.load(doc, it) } }.getOrNull() }
        }
        return user
    }

    private fun systemFont(name: String): PDFont? {
        val n = name.lowercase()
        val style = (if (has(n, "bold", "black", "heavy")) "Bold" else "") + (if (has(n, "italic", "oblique")) "Italic" else "")
        val file = when {
            has(n, "courier", "mono", "consolas") -> "DroidSansMono.ttf"
            serif(n) -> "NotoSerif-${style.ifEmpty { "Regular" }}.ttf"
            else -> "Roboto-${style.ifEmpty { "Regular" }}.ttf"
        }
        return sys.getOrPut(file) { File("/system/fonts/$file").takeIf { it.exists() }?.let { f -> runCatching { PDType0Font.load(doc, f) }.getOrNull() } }
    }

    private fun standard(name: String): PDFont {
        val n = name.lowercase()
        val b = has(n, "bold", "black", "heavy"); val i = has(n, "italic", "oblique")
        return when {
            has(n, "courier", "mono", "consolas") -> if (b && i) PDType1Font.COURIER_BOLD_OBLIQUE else if (b) PDType1Font.COURIER_BOLD else if (i) PDType1Font.COURIER_OBLIQUE else PDType1Font.COURIER
            serif(n) -> if (b && i) PDType1Font.TIMES_BOLD_ITALIC else if (b) PDType1Font.TIMES_BOLD else if (i) PDType1Font.TIMES_ITALIC else PDType1Font.TIMES_ROMAN
            else -> if (b && i) PDType1Font.HELVETICA_BOLD_OBLIQUE else if (b) PDType1Font.HELVETICA_BOLD else if (i) PDType1Font.HELVETICA_OBLIQUE else PDType1Font.HELVETICA
        }
    }

    /** Returns (font, isOriginal, text that can be written with it). */
    fun pick(page: PDPage, name: String, raw: String): Triple<PDFont, Boolean, String> {
        val t = raw.replace(Regex("[\\r\\n\\t]"), " ")
        if (name.isNotEmpty()) {
            val res = page.resources
            if (res != null) for (fn in res.fontNames) {
                val f = runCatching { res.getFont(fn) }.getOrNull()
                if (f != null && f.name == name && ok(f, t)) return Triple(f, true, t)
            }
        }
        if (name.isEmpty() && t == ascii(t)) return Triple(standard(""), false, t)
        userFont()?.let { if (ok(it, t)) return Triple(it, false, t) }
        systemFont(name)?.let { if (ok(it, t)) return Triple(it, false, t) }
        return Triple(standard(name), false, ascii(t))
    }
}

private fun stampPage(doc: PDDocument, page: PDPage, list: List<Ann>, fonts: FontPicker) {
    if (list.isEmpty()) return
    val cb = page.cropBox; val w = cb.width; val h = cb.height
    if (w <= 0f || h <= 0f) return
    fun px(f: Float) = cb.lowerLeftX + f * w
    fun py(f: Float) = cb.lowerLeftY + h - f * h
    PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
        list.forEach { a ->
            val t = a.text
            val edit = a.kind == "edit"
            val picked = if (t != null) fonts.pick(page, if (edit) a.font else "", t) else null
            var size = a.size
            var coverPt = a.w * w
            if (picked != null && edit) {
                if (!picked.second) fonts.substituted++
                // fit the new text to the original line: shrink (down to 60%) or widen the cover, never past the page edge
                val tw = runCatching { picked.first.getStringWidth(picked.third) / 1000f * a.size }.getOrDefault(0f)
                if (tw > coverPt + 0.5f) {
                    val maxW = (1f - a.x) * w - 2f
                    var sc = if (fonts.shrink) maxOf(0.6f, coverPt / tw) else 1f
                    var tw2 = tw * sc
                    if (tw2 > maxW) { sc *= maxW / tw2; tw2 = maxW }
                    size = a.size * sc
                    coverPt = maxOf(coverPt, tw2)
                }
            }
            when (a.kind) {
                "hl" -> {
                    val gs = PDExtendedGraphicsState(); gs.nonStrokingAlphaConstant = 0.4f
                    cs.saveGraphicsState(); cs.setGraphicsStateParameters(gs); cs.setNonStrokingColor(1f, 0.92f, 0f)
                    cs.addRect(px(a.x), py(a.y + a.h), a.w * w, a.h * h); cs.fill(); cs.restoreGraphicsState()
                }
                "cover", "edit" -> { cs.setNonStrokingColor(1f, 1f, 1f); cs.addRect(px(a.x), py(a.y + a.h), coverPt, a.h * h); cs.fill() }
                "redact" -> { cs.setNonStrokingColor(0f, 0f, 0f); cs.addRect(px(a.x), py(a.y + a.h), a.w * w, a.h * h); cs.fill() }
                "pen" -> if (a.pts.size > 1) {
                    cs.setStrokingColor(1f, 0f, 0f); cs.setLineWidth(2f)
                    a.pts.forEachIndexed { k, p -> if (k == 0) cs.moveTo(px(p.x), py(p.y)) else cs.lineTo(px(p.x), py(p.y)) }
                    cs.stroke()
                }
            }
            if (picked != null) {
                cs.beginText(); cs.setFont(picked.first, size)
                if (edit) cs.setNonStrokingColor(((a.color shr 16) and 255) / 255f, ((a.color shr 8) and 255) / 255f, (a.color and 255) / 255f)
                else cs.setNonStrokingColor(0f, 0f, 1f)
                cs.newLineAtOffset(px(a.x), py(a.y) - a.size * (if (edit) 0.95f else 0.85f)) // baseline stays where the original was
                cs.showText(picked.third); cs.endText()
            }
        }
    }
}

/**
 * TRUE redaction: the page is rendered to an image with black boxes burned in and replaces the original page,
 * so the hidden text no longer exists in the file (page text becomes non-searchable).
 */
private fun flattenPage(ctx: Context, uri: Uri, doc: PDDocument, src: Int, rects: List<Ann>): PDPage {
    ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { pfd ->
        val r = PdfRenderer(pfd)
        try {
            val p = r.openPage(src)
            try {
                require(p.width > 0 && p.height > 0) { "page has an invalid size" }
                val scale = minOf(150f / 72f, 3600f / p.width, 3600f / p.height)
                val bw = (p.width * scale).toInt().coerceAtLeast(1); val bh = (p.height * scale).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(android.graphics.Color.WHITE)
                p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                val canvas = android.graphics.Canvas(bmp)
                val paint = android.graphics.Paint().apply { color = android.graphics.Color.BLACK; style = android.graphics.Paint.Style.FILL }
                rects.forEach { a -> canvas.drawRect(a.x * bw, a.y * bh, (a.x + a.w) * bw, (a.y + a.h) * bh, paint) }
                val page = PDPage(PDRectangle(p.width.toFloat(), p.height.toFloat()))
                val img = LosslessFactory.createFromImage(doc, bmp)
                PDPageContentStream(doc, page).use { it.drawImage(img, 0f, 0f, p.width.toFloat(), p.height.toFloat()) }
                bmp.recycle()
                return page
            } finally { p.close() }
        } finally { r.close() }
    }
}

/** Rebuilds the PDF (page order + annotations). Returns how many edited lines had to use a substitute font. */
fun stampPdf(ctx: Context, uri: Uri, anns: List<Ann>, order: List<PageRef>, fontUri: Uri?, shrink: Boolean, out: OutputStream): Int {
    var subs = 0
    ctx.contentResolver.openInputStream(uri)!!.use { ins ->
        val doc = PDDocument.load(ins)
        try {
            val fonts = FontPicker(ctx, doc, fontUri, shrink)
            val orig = List(doc.numberOfPages) { doc.getPage(it) }
            for (i in orig.indices.reversed()) doc.removePage(i)
            order.forEach { ref ->
                val mine = anns.filter { it.page == ref.id }
                val redacts = mine.filter { it.kind == "redact" }
                val page = when {
                    ref.src >= 0 && redacts.isNotEmpty() -> flattenPage(ctx, uri, doc, ref.src, redacts)
                    ref.src >= 0 -> orig[ref.src]
                    else -> PDPage(PDRectangle.A4)
                }
                stampPage(doc, page, mine, fonts)
                if (ref.rot != 0) page.rotation = (page.rotation + ref.rot) % 360
                doc.addPage(page)
            }
            doc.save(out)
            subs = fonts.substituted
        } finally { doc.close() }
    }
    return subs
}

@Composable
fun PdfScreen(d: PdfDoc, save: Saver) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val pfd = remember { ctx.contentResolver.openFileDescriptor(d.uri, "r")!! }
    val renderer = remember { PdfRenderer(pfd) }
    val pdoc = remember { lazy { ctx.contentResolver.openInputStream(d.uri)!!.use { PDDocument.load(it) } } }
    val cache = remember { mutableMapOf<Int, List<Line>>() }
    DisposableEffect(Unit) {
        onDispose { synchronized(renderer) { renderer.close() }; pfd.close(); if (pdoc.isInitialized()) synchronized(pdoc) { pdoc.value.close() } }
    }
    val anns = remember { mutableStateListOf<Ann>() }
    val order = remember { mutableStateListOf<PageRef>().apply { repeat(renderer.pageCount) { add(PageRef(it, it)) } } }
    var nextId by remember { mutableIntStateOf(renderer.pageCount) }
    var mode by remember { mutableStateOf("view") }
    var ask by remember { mutableStateOf<Ann?>(null) }
    var input by remember { mutableStateOf("") }
    var userFont by remember { mutableStateOf<Uri?>(null) }
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) { userFont = u; Toast.makeText(ctx, "Font loaded. Used for edited text when the original font lacks a letter.", Toast.LENGTH_LONG).show() }
    }
    val density = LocalDensity.current
    var shrink by remember { mutableStateOf(true) }
    val tm = rememberTextMeasurer()
    // on-screen preview of the fit: (font scale, cover width in px). The saved file uses the real font's exact width.
    val fit = { a: Ann, bw: Int, pw: Float ->
        val ow = a.w * bw
        val t = a.text
        if (a.kind != "edit" || t == null) 1f to ow
        else {
            val mw = tm.measure(t, TextStyle(fontSize = with(density) { (a.size * bw / pw).toSp() }), softWrap = false, maxLines = 1).size.width.toFloat()
            if (mw <= ow) 1f to ow else {
                val maxW = (1f - a.x) * bw - 2f
                var sc = if (shrink) maxOf(0.6f, ow / mw) else 1f
                var w2 = mw * sc
                if (w2 > maxW) { sc *= maxW / w2; w2 = maxW }
                sc to maxOf(ow, w2)
            }
        }
    }
    fun toast(m: String) = Toast.makeText(ctx, m, Toast.LENGTH_SHORT).show()
    val hints = mapOf("view" to "Scroll and read.",
        "edit" to "Tap a line to change it. Old text stays hidden under the cover; use Redact for secrets.",
        "text" to "Tap where the text should go.", "pen" to "Draw with your finger.", "hl" to "Drag over text to highlight.",
        "cover" to "White-out only HIDES content. Use Redact to remove it for good.",
        "redact" to "Drag over text to remove it permanently. The page is flattened to an image (no longer searchable).",
        "pages" to "Move, rotate, delete pages or add a blank page. Rotate before annotating.")

    Column(Modifier.fillMaxSize()) {
        Bar {
            Button({
                val uf = userFont; val sh = shrink; val a = anns.toList(); val o = order.toList()
                save(d.name.withExt("pdf")) { out ->
                    val n = stampPdf(ctx, d.uri, a, o, uf, sh, out)
                    if (n > 0) toastMain(ctx, "$n edited line(s) used a substitute font. Use \"Font file\" to supply the original.")
                }
            }) { Text("Save") }
            OutlinedButton({
                val uf = userFont; val sh = shrink; val a = anns.toList(); val o = order.toList()
                scope.launch {
                    try {
                        val f = withContext(Dispatchers.IO) {
                            val f = File(ctx.cacheDir, "print-${System.nanoTime()}.pdf")
                            f.outputStream().use { stampPdf(ctx, d.uri, a, o, uf, sh, it) }; f
                        }
                        printPdfFile(ctx, d.name, f)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Throwable) { Toast.makeText(ctx, "Print failed: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show() }
                }
            }) { Text("Print") }
            Tog(shrink, if (shrink) "Long text: Shrink" else "Long text: Widen") { shrink = !shrink }
            Tog(userFont != null, "Font file") { fontPicker.launch(arrayOf("*/*")) }
            listOf("view" to "Read", "edit" to "Edit text", "text" to "Add text", "pen" to "Pen", "hl" to "Highlight", "cover" to "Cover", "redact" to "Redact", "pages" to "Pages")
                .forEach { (m, label) -> Tog(mode == m, label) { mode = m } }
            OutlinedButton({ anns.removeLastOrNull() }) { Text("Undo") }
        }
        Text(hints[mode] ?: "", Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(order, key = { it.id }) { ref ->
                val i = ref.id
                val idx = order.indexOf(ref)
                val loaded by produceState<Pair<Bitmap, Float>?>(null, ref.src) {
                    value = withContext(Dispatchers.IO) { runCatching { if (ref.src >= 0) renderPage(renderer, ref.src) else blankPage() }.getOrElse { blankPage() } }
                }
                val pd = loaded
                if (pd == null) { Box(Modifier.fillMaxWidth().height(240.dp), Alignment.Center) { CircularProgressIndicator() }; return@items }
                val (bmp0, pw) = pd
                val bmp = remember(bmp0, ref.rot) {
                    if (ref.rot == 0) bmp0 else Bitmap.createBitmap(bmp0, 0, 0, bmp0.width, bmp0.height, Matrix().apply { postRotate(ref.rot.toFloat()) }, true)
                }
                val ph = pw * bmp0.height / bmp0.width
                var box by remember { mutableStateOf(IntSize(1, 1)) }
                var live by remember { mutableStateOf<List<Offset>>(emptyList()) }
                var drag by remember { mutableStateOf<Pair<Offset, Offset>?>(null) }
                Column {
                    if (mode == "pages") Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        Text("  Page ${idx + 1}", fontWeight = FontWeight.Bold)
                        TextButton({ if (idx > 0) { order.removeAt(idx); order.add(idx - 1, ref) } }) { Text("Up") }
                        TextButton({ if (idx < order.size - 1) { order.removeAt(idx); order.add(idx + 1, ref) } }) { Text("Down") }
                        TextButton({ if (anns.any { it.page == i }) toast("Rotate first, then annotate") else ref.rot = (ref.rot + 90) % 360 }) { Text("Rotate") }
                        TextButton({ if (order.size > 1) { order.remove(ref); anns.removeAll { it.page == i } } else toast("A PDF needs at least one page") }) { Text("Delete") }
                        TextButton({ order.add(idx + 1, PageRef(nextId++, -1)) }) { Text("+ Blank after") }
                    }
                    Box(Modifier.fillMaxWidth().aspectRatio(bmp.width.toFloat() / bmp.height).onSizeChanged { box = it }
                        .pointerInput(mode, i, ref.rot) {
                            if (ref.rot != 0 || mode == "view" || mode == "pages") return@pointerInput
                            when (mode) {
                                "text" -> detectTapGestures { o -> ask = Ann("text", i, o.x / box.width, o.y / box.height); input = "" }
                                "edit" -> detectTapGestures { o ->
                                    val px = o.x / box.width * pw; val py = o.y / box.height * ph
                                    scope.launch {
                                        val lines = if (ref.src < 0) emptyList() else withContext(Dispatchers.IO) {
                                            synchronized(pdoc) { cache.getOrPut(ref.src) { runCatching { pageLines(pdoc.value, ref.src) }.getOrDefault(emptyList()) } }
                                        }
                                        val l = lines.firstOrNull { px in it.x - 3..it.x + it.w + 3 && py in it.base - it.size..it.base + it.size * 0.35f }
                                        if (l == null) toast("No editable text here (scanned page?)")
                                        else { ask = Ann("edit", i, l.x / pw, (l.base - l.size * 0.95f) / ph, l.w / pw, l.size * 1.3f / ph, null, l.size, font = l.font, color = l.color); input = l.text }
                                    }
                                }
                                "pen" -> detectDragGestures(
                                    onDragStart = { o -> live = listOf(Offset(o.x / box.width, o.y / box.height)) },
                                    onDrag = { ch, _ -> ch.consume(); live = live + Offset(ch.position.x / box.width, ch.position.y / box.height) },
                                    onDragEnd = { anns.add(Ann("pen", i, 0f, 0f, pts = live)); live = emptyList() })
                                "hl", "cover", "redact" -> detectDragGestures(
                                    onDragStart = { o -> drag = o to o },
                                    onDrag = { ch, _ -> ch.consume(); drag = drag?.let { it.first to ch.position } },
                                    onDragEnd = {
                                        drag?.let { (s, e) -> anns.add(Ann(mode, i, minOf(s.x, e.x) / box.width, minOf(s.y, e.y) / box.height, abs(s.x - e.x) / box.width, abs(s.y - e.y) / box.height)) }
                                        drag = null
                                    })
                            }
                        }) {
                        Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize())
                        Canvas(Modifier.fillMaxSize()) {
                            anns.filter { it.page == i }.forEach { a ->
                                val tl = Offset(a.x * box.width, a.y * box.height); val sz = Size(a.w * box.width, a.h * box.height)
                                when (a.kind) {
                                    "hl" -> drawRect(Color(0x66FFEB3B), tl, sz)
                                    "cover", "edit" -> drawRect(Color.White, tl, Size(fit(a, box.width, pw).second, sz.height))
                                    "redact" -> drawRect(Color.Black, tl, sz)
                                }
                            }
                            (anns.filter { it.page == i && it.kind == "pen" }.map { it.pts } + listOf(live)).forEach { pts ->
                                val path = Path()
                                pts.forEachIndexed { k, p -> val x = p.x * box.width; val y = p.y * box.height; if (k == 0) path.moveTo(x, y) else path.lineTo(x, y) }
                                drawPath(path, Color.Red, style = Stroke(width = 3f))
                            }
                            drag?.let { (s, e) -> drawRect(if (mode == "redact") Color.Black.copy(alpha = 0.5f) else Color.Gray, Offset(minOf(s.x, e.x), minOf(s.y, e.y)), Size(abs(s.x - e.x), abs(s.y - e.y)), style = Stroke(2f)) }
                        }
                        anns.filter { it.page == i && it.text != null }.forEach { a ->
                            val scale = box.width / pw
                            val f = fit(a, box.width, pw).first
                            val dy = if (a.kind == "edit") (0.95f * a.size - 0.85f * a.size * f) * scale else 0f
                            Text(a.text!!, color = if (a.kind == "edit") Color(0xFF000000.toInt() or a.color) else Color.Blue, fontSize = with(density) { (a.size * scale * f).toSp() },
                                modifier = Modifier.offset { IntOffset((a.x * box.width).toInt(), (a.y * box.height + dy).toInt()) })
                        }
                    }
                }
            }
        }
    }
    val a = ask
    if (a != null) AlertDialog(onDismissRequest = { ask = null },
        title = { Text(if (a.kind == "edit") "Edit text  (font: ${a.font.substringAfter('+').ifEmpty { "unknown" }})" else "Add text") },
        text = { OutlinedTextField(input, { input = it }) },
        confirmButton = {
            TextButton({
                if (input.isNotBlank() || a.kind == "edit") anns.add(Ann(a.kind, a.page, a.x, a.y, a.w, a.h, input, a.size, font = a.font, color = a.color))
                ask = null
            }) { Text(if (a.kind == "edit") "Replace" else "Add") }
        },
        dismissButton = { TextButton({ ask = null }) { Text("Cancel") } })
}

// ===================== IMAGES -> PDF =====================
@Composable
fun ImagesScreen(d: ImagesDoc, save: Saver) {
    val ctx = LocalContext.current
    var a4 by remember { mutableStateOf(true) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { list ->
        list.forEach { u -> if (d.items.size < 300) d.items.add(ImgItem(u, displayName(ctx, u))) }
    }
    LaunchedEffect(Unit) { if (d.items.isEmpty()) picker.launch(arrayOf("image/*")) }
    Column(Modifier.fillMaxSize()) {
        Bar {
            Button({ picker.launch(arrayOf("image/*")) }) { Text("Add images") }
            Tog(a4, "Page: A4") { a4 = true }
            Tog(!a4, "Page: Image size") { a4 = false }
            Button({
                if (d.items.isEmpty()) Toast.makeText(ctx, "Add at least one image", Toast.LENGTH_SHORT).show()
                else { val uris = d.items.map { it.uri }; val fit = a4; save("Images.pdf") { out -> imagesToPdf(ctx, uris, fit, out) } }
            }) { Text("Create PDF") }
        }
        Text("One image per page, in this order. Photos are rotated upright automatically.", Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            itemsIndexed(d.items) { i, m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${i + 1}. ${m.name}", Modifier.weight(1f), maxLines = 1)
                    TextButton({ if (i > 0) { d.items.removeAt(i); d.items.add(i - 1, m) } }) { Text("Up") }
                    TextButton({ if (i < d.items.size - 1) { d.items.removeAt(i); d.items.add(i + 1, m) } }) { Text("Down") }
                    TextButton({ d.items.removeAt(i) }) { Text("✕") }
                }
            }
        }
    }
}
