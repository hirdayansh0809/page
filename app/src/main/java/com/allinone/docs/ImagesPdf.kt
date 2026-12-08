package com.allinone.docs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import java.io.OutputStream

/** Reads an image, shrinks it to a sane size (memory safety) and applies the camera's EXIF rotation. */
fun decodeImage(ctx: Context, uri: Uri, maxSide: Int = 3000): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "not a readable image" }
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide * 2) sample *= 2
    var bmp = ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
        ?: error("cannot decode image")
    val big = maxOf(bmp.width, bmp.height)
    if (big > maxSide) {
        val f = maxSide.toFloat() / big
        bmp = Bitmap.createScaledBitmap(bmp, (bmp.width * f).toInt().coerceAtLeast(1), (bmp.height * f).toInt().coerceAtLeast(1), true)
    }
    val deg = ctx.contentResolver.openInputStream(uri)!!.use {
        runCatching {
            when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90; ExifInterface.ORIENTATION_ROTATE_180 -> 180; ExifInterface.ORIENTATION_ROTATE_270 -> 270; else -> 0
            }
        }.getOrDefault(0)
    }
    if (deg != 0) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
    return bmp
}

/** One image per page. a4 = fit inside an A4 page (portrait/landscape follows the image); otherwise the page takes the image's size. */
fun imagesToPdf(ctx: Context, uris: List<Uri>, a4: Boolean, out: OutputStream) {
    require(uris.isNotEmpty()) { "no images selected" }
    val doc = PDDocument()
    try {
        for (u in uris) {
            val bmp = decodeImage(ctx, u)
            val iw = bmp.width.toFloat(); val ih = bmp.height.toFloat()
            val img = if (bmp.hasAlpha()) LosslessFactory.createFromImage(doc, bmp) else JPEGFactory.createFromImage(doc, bmp)
            val pw: Float; val ph: Float; val margin: Float
            if (a4) {
                val s = PDRectangle.A4
                if (iw > ih) { pw = s.height; ph = s.width } else { pw = s.width; ph = s.height }
                margin = 24f
            } else {
                val k = minOf(0.75f, 14400f / maxOf(iw, ih))
                pw = iw * k; ph = ih * k; margin = 0f
            }
            val page = PDPage(PDRectangle(pw, ph)); doc.addPage(page)
            val sc = minOf((pw - 2 * margin) / iw, (ph - 2 * margin) / ih)
            val dw = iw * sc; val dh = ih * sc
            PDPageContentStream(doc, page).use { it.drawImage(img, (pw - dw) / 2, (ph - dh) / 2, dw, dh) }
            bmp.recycle()
        }
        doc.save(out)
    } finally { doc.close() }
}
