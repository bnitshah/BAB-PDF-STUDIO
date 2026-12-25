package com.bab.pdfstudio

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import com.tom_roush.pdfbox.util.Matrix
import java.io.File

/** A recognised word; position as fractions of the page image, measured from the top left. */
class Word(val text: String, val left: Float, val top: Float, val right: Float, val bottom: Float)

/** One output page: a JPEG, the page size in points, and its text. */
class Sheet(val jpeg: File, val pageWidth: Float, val pageHeight: Float, val words: List<Word>)

// ===== Text recognition (on the phone) =====
fun recognise(bitmap: Bitmap): List<Word> {
    val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    try {
        val found = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)))
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        return found.textBlocks.flatMap { it.lines }.flatMap { it.elements }.mapNotNull { e ->
            e.boundingBox?.let { Word(e.text, it.left / w, it.top / h, it.right / w, it.bottom / h) }
        }
    } finally {
        recognizer.close()
    }
}

// The built-in PDF font covers Latin characters only
private fun printable(s: String) = s.replace("₹", "Rs").replace('‘', '\'').replace('’', '\'')
    .replace('“', '"').replace('”', '"').replace('–', '-').replace('—', '-')
    .filter { it.code in 32..126 || it.code in 160..255 }

// ===== Writing =====
fun writeSearchable(sheets: List<Sheet>, target: File) {
    PDDocument(MemoryUsageSetting.setupTempFileOnly()).use { doc ->
        val font = PDType1Font.HELVETICA
        for (sheet in sheets) {
            val page = PDPage(PDRectangle(sheet.pageWidth, sheet.pageHeight))
            doc.addPage(page)
            val image = sheet.jpeg.inputStream().use { JPEGFactory.createFromStream(doc, it) }
            val scale = minOf(sheet.pageWidth / image.width, sheet.pageHeight / image.height)
            val w = image.width * scale
            val h = image.height * scale
            val x = (sheet.pageWidth - w) / 2
            val y = (sheet.pageHeight - h) / 2
            PDPageContentStream(doc, page).use { out ->
                out.drawImage(image, x, y, w, h)
                for (word in sheet.words) {
                    val text = printable(word.text)
                    val size = (word.bottom - word.top) * h
                    if (text.isEmpty() || size <= 0f) continue
                    val natural = font.getStringWidth(text) / 1000f * size
                    if (natural <= 0f) continue
                    out.beginText()
                    out.setRenderingMode(RenderingMode.NEITHER) // invisible, but searchable
                    out.setFont(font, size)
                    out.setTextMatrix(Matrix((word.right - word.left) * w / natural, 0f, 0f, 1f,
                        x + word.left * w, y + (1 - word.bottom) * h + size * 0.2f))
                    out.showText(text)
                    out.endText()
                }
            }
        }
        doc.save(target)
    }
}

/** Saves a bitmap as a full-quality master copy and reads its text. */
fun prepare(bitmap: Bitmap, jpeg: File, pageWidth: Float, pageHeight: Float): Sheet {
    saveJpeg(bitmap, jpeg, 92)
    return Sheet(jpeg, pageWidth, pageHeight, recognise(bitmap))
}

/** Writes the sheets with pictures no larger than [side] pixels at JPEG [quality]. */
fun writeAt(sheets: List<Sheet>, side: Int, quality: Int, work: File, target: File) {
    val resized = sheets.mapIndexed { n, sheet ->
        val out = File(work, "v$n.jpg")
        val bitmap = loadBitmap(sheet.jpeg, side)
        saveJpeg(bitmap, out, quality)
        bitmap.recycle()
        Sheet(out, sheet.pageWidth, sheet.pageHeight, sheet.words)
    }
    writeSearchable(resized, target)
    resized.forEach { it.jpeg.delete() }
}

private val LADDER = listOf(2480 to 85, 2200 to 75, 1800 to 70, 1650 to 60, 1400 to 55,
    1240 to 45, 1100 to 40, 900 to 35, 750 to 30)

/** Best quality that fits in [limit] bytes; false if even the smallest setting is too large. */
fun writeWithin(sheets: List<Sheet>, limit: Long, work: File, target: File): Boolean {
    var low = 0
    var high = LADDER.size - 1
    var best: Int? = null
    var last = -1
    while (low <= high) {
        val mid = (low + high) / 2
        writeAt(sheets, LADDER[mid].first, LADDER[mid].second, work, target)
        last = mid
        if (target.length() <= limit) {
            best = mid
            high = mid - 1
        } else low = mid + 1
    }
    val choice = best ?: (LADDER.size - 1)
    if (choice != last) writeAt(sheets, LADDER[choice].first, LADDER[choice].second, work, target)
    return best != null
}

// ===== Reading =====
/** Calls [use] for each page, rendered with its long side at [side] pixels. */
fun renderPages(source: File, side: Int, use: (Int, Bitmap, Int, Int) -> Unit) {
    ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
        PdfRenderer(fd).use { pdf ->
            for (n in 0 until pdf.pageCount) pdf.openPage(n).use { page ->
                val scale = side.toFloat() / maxOf(page.width, page.height)
                val bitmap = Bitmap.createBitmap(maxOf(1, (page.width * scale).toInt()),
                    maxOf(1, (page.height * scale).toInt()), Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                use(n, bitmap, page.width, page.height)
            }
        }
    }
}

// ===== Page operations (text stays as it was) =====
fun copyPages(source: File, order: List<Int>, target: File) {
    PDDocument.load(source, MemoryUsageSetting.setupTempFileOnly()).use { from ->
        PDDocument(MemoryUsageSetting.setupTempFileOnly()).use { to ->
            for (n in order) {
                val page = from.getPage(n)
                val copy = to.importPage(page)
                copy.resources = page.resources
                copy.mediaBox = page.mediaBox
                copy.cropBox = page.cropBox
                copy.rotation = page.rotation
            }
            to.save(target)
        }
    }
}
