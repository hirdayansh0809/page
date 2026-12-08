package com.allinone.docs

import android.content.Context
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

private var keep: WebView? = null

/** Prints (or "Save as PDF") an HTML body through Android's system print dialog. */
fun printHtml(ctx: Context, name: String, body: String, attrs: PrintAttributes? = null) {
    val html = "<html><head><meta charset=\"utf-8\"><style>body{font-family:sans-serif;font-size:12pt}" +
        "table{border-collapse:collapse}td{border:1px solid #888;padding:3px 6px;font-size:10pt}p{margin:0 0 6px}</style></head><body>$body</body></html>"
    printHtmlRaw(ctx, name, html, attrs)
}

/** Prints a complete HTML document as-is (used for Word documents, which bring their own CSS). */
fun printHtmlRaw(ctx: Context, name: String, html: String, attrs: PrintAttributes? = null) {
    val wv = WebView(ctx); keep = wv
    wv.settings.javaScriptEnabled = false
    wv.settings.allowFileAccess = false
    wv.settings.allowContentAccess = false
    var done = false
    wv.webViewClient = object : WebViewClient() {
        override fun onPageFinished(view: WebView?, url: String?) {
            if (view == null || done) return
            done = true
            val inner = view.createPrintDocumentAdapter(name)
            // wrapper frees the WebView when printing is finished
            val wrap = object : PrintDocumentAdapter() {
                override fun onStart() = inner.onStart()
                override fun onLayout(o: PrintAttributes?, n: PrintAttributes?, c: CancellationSignal?, cb: LayoutResultCallback?, e: Bundle?) = inner.onLayout(o, n, c, cb, e)
                override fun onWrite(p: Array<out PageRange>?, d: ParcelFileDescriptor?, c: CancellationSignal?, cb: WriteResultCallback?) = inner.onWrite(p, d, c, cb)
                override fun onFinish() { inner.onFinish(); view.post { view.destroy() }; keep = null }
            }
            (ctx.getSystemService(Context.PRINT_SERVICE) as PrintManager).print(name, wrap, attrs ?: PrintAttributes.Builder().build())
        }
    }
    wv.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
}

/** Prints an existing PDF file; the temporary file is deleted when printing ends. */
fun printPdfFile(ctx: Context, name: String, f: File) {
    val adapter = object : PrintDocumentAdapter() {
        override fun onLayout(o: PrintAttributes?, n: PrintAttributes?, c: CancellationSignal?, cb: LayoutResultCallback, e: Bundle?) {
            if (c?.isCanceled == true) { cb.onLayoutCancelled(); return }
            cb.onLayoutFinished(PrintDocumentInfo.Builder(name).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(PrintDocumentInfo.PAGE_COUNT_UNKNOWN).build(), true)
        }
        override fun onWrite(p: Array<out PageRange>?, d: ParcelFileDescriptor, c: CancellationSignal?, cb: WriteResultCallback) {
            try {
                FileInputStream(f).use { i -> FileOutputStream(d.fileDescriptor).use { o -> i.copyTo(o) } }
                cb.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
            } catch (e: Exception) { cb.onWriteFailed(e.message) }
        }
        override fun onFinish() { f.delete() }
    }
    (ctx.getSystemService(Context.PRINT_SERVICE) as PrintManager).print(name, adapter, null)
}
