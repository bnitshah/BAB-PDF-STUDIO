package com.bab.pdfstudio

import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val GENERAL = "General"

/** Client folders of PDFs under one root folder. */
class Store(val root: File) {
    fun clean(name: String) = name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
        .trim().trim('.').trim().take(60)

    fun folder(name: String): File {
        val dir = File(root, clean(name).ifEmpty { GENERAL })
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create the folder.")
        return dir
    }

    fun clients(): List<String> =
        (root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.map { it.name } ?: emptyList())
            .plus(GENERAL).distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)

    fun files(client: String): List<File> = File(root, client).listFiles()
        ?.filter { it.isFile && it.name.endsWith(".pdf", true) }
        ?.sortedByDescending { it.lastModified() } ?: emptyList()

    /** Client_Document_dd-MM-yyyy.pdf */
    fun datedName(client: String, document: String): String {
        val date = SimpleDateFormat("dd-MM-yyyy", Locale.US).format(Date())
        val doc = clean(document).ifEmpty { "Document" }
        return if (client == GENERAL) "${doc}_$date" else "${clean(client)}_${doc}_$date"
    }

    /** Creates an empty file with an unused name, so nothing is ever overwritten. */
    fun reserve(client: String, stem: String): File {
        val dir = folder(client)
        val safe = clean(stem.removeSuffix(".pdf")).ifEmpty { "Document" }
        var failure: IOException? = null
        for (n in 0..99) {
            val file = File(dir, if (n == 0) "$safe.pdf" else "$safe ($n).pdf")
            try {
                if (file.createNewFile()) return file
            } catch (e: IOException) {
                failure = e
            }
        }
        throw failure ?: IOException("Too many files with this name.")
    }

    /** Fills a new file in a client folder; removes it again if anything fails. */
    fun save(client: String, stem: String, write: (File) -> Unit): File {
        val target = reserve(client, stem)
        try {
            write(target)
        } catch (e: Throwable) {
            target.delete()
            throw e
        }
        return target
    }
}
