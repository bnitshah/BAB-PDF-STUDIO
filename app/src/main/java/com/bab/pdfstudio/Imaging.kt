package com.bab.pdfstudio

import android.graphics.*
import android.media.ExifInterface
import java.io.File

// ===== Load and save =====
fun loadBitmap(file: File, maxSide: Int): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
    val raw = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
        ?: throw IllegalStateException("This image could not be read.")
    val angle = when (ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
        3 -> 180f
        6 -> 90f
        8 -> 270f
        else -> 0f
    }
    val scale = minOf(1f, maxSide.toFloat() / maxOf(raw.width, raw.height))
    val matrix = Matrix().apply { postScale(scale, scale); postRotate(angle) }
    return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
}

fun saveJpeg(bitmap: Bitmap, file: File, quality: Int) {
    file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }
}

// ===== Clean-up: shadow removal, contrast, sharpening (no AI, no invented text) =====
private fun luminance(c: Int) = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000

fun enhance(source: Bitmap, mode: Int): Bitmap {
    if (mode == 0) return source
    val longSide = maxOf(source.width, source.height)
    val up = if (longSide < 2000) minOf(2f, 2000f / longSide) else 1f
    val src = if (up > 1f) Bitmap.createScaledBitmap(source, (source.width * up).toInt(),
        (source.height * up).toInt(), true) else source
    val w = src.width
    val h = src.height
    val pixels = IntArray(w * h)
    src.getPixels(pixels, 0, w, 0, 0, w, h)

    // Paper brightness estimated on a small copy
    val sw = maxOf(2, w / 24)
    val sh = maxOf(2, h / 24)
    val small = IntArray(sw * sh)
    Bitmap.createScaledBitmap(src, sw, sh, true).getPixels(small, 0, sw, 0, 0, sw, sh)
    val paper = IntArray(sw * sh) { i ->
        var best = 1
        for (dy in -2..2) for (dx in -2..2) {
            val x = (i % sw + dx).coerceIn(0, sw - 1)
            val y = (i / sw + dy).coerceIn(0, sh - 1)
            best = maxOf(best, luminance(small[y * sw + x]))
        }
        best
    }

    for (y in 0 until h) {
        val fy = y.toFloat() * (sh - 1) / maxOf(1, h - 1)
        val y0 = fy.toInt()
        val y1 = minOf(y0 + 1, sh - 1)
        val ty = fy - y0
        for (x in 0 until w) {
            val fx = x.toFloat() * (sw - 1) / maxOf(1, w - 1)
            val x0 = fx.toInt()
            val x1 = minOf(x0 + 1, sw - 1)
            val tx = fx - x0
            val top = paper[y0 * sw + x0] * (1 - tx) + paper[y0 * sw + x1] * tx
            val bottom = paper[y1 * sw + x0] * (1 - tx) + paper[y1 * sw + x1] * tx
            val gain = (240f / (top * (1 - ty) + bottom * ty)).coerceIn(1f, 2f)
            val c = pixels[y * w + x]
            fun fix(v: Int) = ((v * gain - 128) * 1.15f + 128).toInt().coerceIn(0, 255)
            pixels[y * w + x] = Color.rgb(fix(Color.red(c)), fix(Color.green(c)), fix(Color.blue(c)))
        }
    }

    val out = pixels.copyOf()
    for (y in 1 until h - 1) for (x in 1 until w - 1) {
        val i = y * w + x
        val c = pixels[i]
        val l = pixels[i - 1]
        val r = pixels[i + 1]
        val u = pixels[i - w]
        val d = pixels[i + w]
        fun sharp(s: Int): Int {
            val v = (c shr s) and 255
            val around = (((l shr s) and 255) + ((r shr s) and 255) + ((u shr s) and 255) + ((d shr s) and 255)) / 4
            return (v + (v - around) * 0.7f).toInt().coerceIn(0, 255)
        }
        out[i] = Color.rgb(sharp(16), sharp(8), sharp(0))
    }
    if (mode >= 2) for (i in out.indices) {
        var g = luminance(out[i])
        if (mode == 3) g = ((g - 130) * 3 + 100).coerceIn(0, 255)
        out[i] = Color.rgb(g, g, g)
    }
    return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
}
