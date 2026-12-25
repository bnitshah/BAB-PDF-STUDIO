package com.bab.pdfstudio

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.view.WindowManager
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.core.content.FileProvider
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.io.File
import java.util.concurrent.Executors

private val BLUE = Color.parseColor("#1D4ED8")
private val RED = Color.parseColor("#DC2626")

class MainActivity : ComponentActivity() {
    private val pages = ArrayList<String>()
    private val worker = Executors.newSingleThreadExecutor()
    private var busy = false
    private var server: LaptopServer? = null
    private var serverDialog: AlertDialog? = null
    private lateinit var list: LinearLayout
    private lateinit var progress: ProgressBar
    private lateinit var filter: Spinner
    private lateinit var quality: Spinner
    private val buttons = mutableListOf<Button>()

    private val pageDir by lazy { File(filesDir, "pages").apply { mkdirs() } }
    private val store by lazy {
        @Suppress("DEPRECATION")
        val documents = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        Store(File(documents, "BAB PDF STUDIO"))
    }
    private val oldDir by lazy { File(filesDir, "docs") }

    // ===== Launchers =====
    private val scanner = registerForActivityResult(StartIntentSenderForResult()) { result ->
        val found = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
        addImages(found?.pages?.map { it.imageUri } ?: emptyList())
    }
    private val gallery = registerForActivityResult(OpenMultipleDocuments()) { addImages(it) }
    private val mergePicker = registerForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) copyPdfs(uris) { mergeDialog(it) }
    }
    private val compressPicker = registerForActivityResult(OpenDocument()) { uri ->
        if (uri != null) copyPdfs(listOf(uri)) { compress(it[0].second, it[0].first) }
    }
    private val editPicker = registerForActivityResult(OpenDocument()) { uri ->
        if (uri != null) copyPdfs(listOf(uri)) { openEditor(it[0].second, it[0].first, null) }
    }
    private val importPicker = registerForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) copyPdfs(uris) { files ->
            chooseClient("Import into folder") { client ->
                work({ files.forEach { (name, file) -> store.save(client, name) { file.copyTo(it, true) } } }) {
                    toast("Imported into $client")
                }
            }
        }
    }
    private val storagePermission = registerForActivityResult(RequestPermission()) { granted ->
        if (granted) moveOldFiles() else message("Storage permission is needed to keep PDFs in client folders.")
    }

    // ===== Screen =====
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        PDFBoxResourceLoader.init(applicationContext)
        state?.getStringArrayList("pages")?.let { saved -> pages.addAll(saved.filter { File(pageDir, it).exists() }) }
        val root = column().apply { setPadding(dp(12), dp(12), dp(12), dp(12)); setBackgroundColor(Color.WHITE) }
        root.addView(TextView(this).apply {
            text = "BAB PDF STUDIO"; textSize = 22f; setTextColor(BLUE); gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        root.addView(row(button("Scan") { scan() }, button("Gallery") { gallery.launch(arrayOf("image/*")) }))
        root.addView(row(button("Merge PDF") { withStorage { mergePicker.launch(arrayOf("application/pdf")) } },
            button("Compress") { withStorage { compressPicker.launch(arrayOf("application/pdf")) } }))
        root.addView(row(button("Edit pages") { withStorage { editPicker.launch(arrayOf("application/pdf")) } },
            button("Client files") { withStorage { clientFiles() } },
            button("Send to Laptop") { withStorage { sendToLaptop() } }))
        filter = spinner("Original", "Clear HD", "Grayscale", "Black & White").apply { setSelection(1) }
        quality = spinner("Best quality", "Medium size", "Small size").apply { setSelection(1) }
        root.addView(row(filter, quality))
        list = column()
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
        progress = ProgressBar(this).apply { visibility = View.GONE }
        root.addView(progress)
        root.addView(button("Create PDF", RED) { withStorage { createPdf() } })
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (busy) toast("Please wait for the task to finish") else finish()
            }
        })
        refresh()
        if (hasStorage()) moveOldFiles() else withStorage {}
    }

    override fun onStop() {
        super.onStop()
        stopServer()
    }

    // ===== Storage =====
    private fun hasStorage() = Build.VERSION.SDK_INT >= 30 ||
        checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun withStorage(action: () -> Unit) {
        if (hasStorage()) action() else storagePermission.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    // PDFs saved by version 1.0 go to the General folder
    private fun moveOldFiles() {
        val old = oldDir.listFiles()?.filter { it.name.endsWith(".pdf") } ?: return
        if (old.isEmpty()) return
        work({
            old.forEach { file ->
                store.save(GENERAL, file.name) { file.copyTo(it, true) }
                file.delete()
            }
        }) { toast("Earlier PDFs moved to the General folder") }
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putStringArrayList("pages", pages)
    }

    private fun refresh() {
        list.removeAllViews()
        if (pages.isEmpty()) list.addView(TextView(this).apply {
            text = "Tap Scan or Gallery to add pages."; gravity = Gravity.CENTER; setPadding(0, dp(40), 0, 0)
        })
        pages.forEachIndexed { i, name ->
            val file = File(pageDir, name)
            val thumb = ImageView(this).apply {
                setImageBitmap(loadBitmap(file, 160))
                setOnClickListener { preview(file) }
            }
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(4)) }
            line.addView(thumb, LinearLayout.LayoutParams(dp(64), dp(80)))
            line.addView(TextView(this).apply { text = "  ${i + 1}" }, LinearLayout.LayoutParams(0, -2, 1f))
            line.addView(small("↑") { move(pages, i, -1); refresh() })
            line.addView(small("↓") { move(pages, i, 1); refresh() })
            line.addView(small("⟳") { rotate(file) })
            line.addView(small("✕") { pages.removeAt(i); file.delete(); refresh() })
            list.addView(line)
        }
    }

    // ===== Pages =====
    private fun scan() {
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
        GmsDocumentScanning.getClient(options).getStartScanIntent(this)
            .addOnSuccessListener { scanner.launch(IntentSenderRequest.Builder(it).build()) }
            .addOnFailureListener { message("Scanner is not available on this phone. Use Gallery.\n${it.message}") }
    }

    private fun addImages(uris: List<Uri>) {
        if (uris.isEmpty()) return
        work({
            uris.mapIndexed { n, uri ->
                val raw = File(cacheDir, "import")
                copy(uri, raw)
                val name = "${System.currentTimeMillis()}_$n.jpg"
                saveJpeg(loadBitmap(raw, 2800), File(pageDir, name), 95)
                raw.delete()
                name
            }
        }) { pages.addAll(it); refresh() }
    }

    private fun rotate(file: File) = work({
        val b = loadBitmap(file, 2800)
        val m = android.graphics.Matrix().apply { postRotate(90f) }
        saveJpeg(Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true), file, 95)
    }) { refresh() }

    private fun preview(file: File) {
        val mode = filter.selectedItemPosition
        work({ enhance(loadBitmap(file, 1600), mode) }) { bitmap ->
            val view = ImageView(this).apply { setImageBitmap(bitmap); adjustViewBounds = true }
            AlertDialog.Builder(this).setTitle("Preview: ${filter.selectedItem}").setView(view)
                .setPositiveButton("Close", null).show()
        }
    }

    // ===== Create PDF =====
    private fun createPdf() {
        if (pages.isEmpty()) return toast("Add at least one page")
        val mode = filter.selectedItemPosition
        val (side, q) = levels()
        val names = pages.toList()
        chooseClient("Save for which client?") { client ->
            val name = input("Document name", "Document")
            val limit = input("Maximum size in MB (optional)", "", true)
            form("New PDF in $client", name, limit) {
                val bytes = megabytes(limit)
                work({
                    val temp = workFolder()
                    val sheets = names.mapIndexed { n, page ->
                        val clean = enhance(loadBitmap(File(pageDir, page), 2800), mode)
                        val wide = clean.width > clean.height
                        prepare(clean, File(temp, "m$n.jpg"), if (wide) 842f else 595f, if (wide) 595f else 842f)
                    }
                    var fits = true
                    val file = store.save(client, store.datedName(client, name.text.toString())) { target ->
                        if (bytes == null) writeAt(sheets, side, q, temp, target)
                        else fits = writeWithin(sheets, bytes, temp, target)
                    }
                    temp.deleteRecursively()
                    file to fits
                }) { (file, fits) ->
                    pages.forEach { File(pageDir, it).delete() }
                    pages.clear()
                    refresh()
                    if (!fits) message("Saved, but it could not be brought under the limit. Size: ${size(file.length())}")
                    else toast("Saved in $client")
                    actions(file)
                }
            }
        }
    }

    private fun levels() = listOf(2480 to 90, 1650 to 75, 1100 to 60)[quality.selectedItemPosition]

    // ===== Merge =====
    private fun mergeDialog(files: List<Pair<String, File>>) {
        val items = ArrayList(files)
        val box = column().apply { setPadding(dp(16), 0, dp(16), 0) }
        fun draw() {
            box.removeAllViews()
            items.forEachIndexed { i, item ->
                val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                line.addView(TextView(this).apply { text = item.first }, LinearLayout.LayoutParams(0, -2, 1f))
                line.addView(small("↑") { move(items, i, -1); draw() })
                line.addView(small("↓") { move(items, i, 1); draw() })
                line.addView(small("✕") { items.removeAt(i); draw() })
                box.addView(line)
            }
        }
        draw()
        AlertDialog.Builder(this).setTitle("Merge order").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Merge") { _, _ ->
                if (items.size < 2) toast("Select at least two PDFs") else unlock(items, 0, ArrayList(), "")
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun unlock(items: List<Pair<String, File>>, i: Int, passwords: ArrayList<String>, attempt: String) {
        if (i == items.size) return merge(items, passwords)
        work({
            try {
                PDDocument.load(items[i].second, attempt).close()
                true
            } catch (e: InvalidPasswordException) {
                false
            }
        }) { ok ->
            if (ok) {
                passwords.add(attempt)
                unlock(items, i + 1, passwords, "")
            } else ask("Password for ${items[i].first}", "", true) { unlock(items, i, passwords, it) }
        }
    }

    private fun merge(items: List<Pair<String, File>>, passwords: List<String>) = chooseClient("Save merged PDF for") { client ->
        work({
            val result = PDDocument()
            val sources = items.mapIndexed { n, item -> PDDocument.load(item.second, passwords[n]) }
            try {
                val merger = PDFMergerUtility()
                sources.forEach { merger.appendDocument(result, it) }
                store.save(client, store.datedName(client, "Merged")) { result.save(it) }
            } finally {
                result.close()
                sources.forEach { it.close() }
            }
        }) { actions(it) }
    }

    // ===== Compress to a chosen size =====
    private fun compress(source: File, name: String) {
        val limit = input("Maximum size in MB, for example 2", "", true)
        form("Compress $name (${size(source.length())})", limit, note =
            "Pages become pictures; the text is read again so that it stays searchable.") {
            val bytes = megabytes(limit)
            if (bytes == null) toast("Enter the size in MB")
            else if (source.length() <= bytes) message("This PDF is already within that size.")
            else chooseClient("Save compressed copy for") { client ->
                work({
                    val temp = workFolder()
                    val sheets = ArrayList<Sheet>()
                    renderPages(source, 2480) { n, bitmap, w, h ->
                        sheets.add(prepare(bitmap, File(temp, "m$n.jpg"), w.toFloat(), h.toFloat()))
                        bitmap.recycle()
                    }
                    var fits = true
                    val file = store.save(client, name.removeSuffix(".pdf") + "_compressed") {
                        fits = writeWithin(sheets, bytes, temp, it)
                    }
                    temp.deleteRecursively()
                    file to fits
                }) { (file, fits) ->
                    val text = "Original: ${size(source.length())}\nNew: ${size(file.length())}"
                    if (fits) AlertDialog.Builder(this).setMessage("$text\nPlease check that it is readable.")
                        .setPositiveButton("OK") { _, _ -> actions(file) }.show()
                    else AlertDialog.Builder(this)
                        .setMessage("$text\nThe limit could NOT be met without making it smaller than the app allows.")
                        .setPositiveButton("Keep") { _, _ -> actions(file) }
                        .setNegativeButton("Discard") { _, _ -> file.delete() }.show()
                }
            }
        }
    }

    // ===== Split, extract and reorder =====
    private class Thumb(val index: Int, val image: Bitmap) { var chosen = false }

    private fun openEditor(source: File, name: String, client: String?, password: String = "") {
        work({
            // A decrypted working copy, because the page preview cannot open protected files
            val plain = File(cacheDir, "edit.pdf")
            try {
                PDDocument.load(source, password).use { doc ->
                    if (doc.isEncrypted) doc.isAllSecurityToBeRemoved = true
                    doc.save(plain)
                }
                val thumbs = ArrayList<Thumb>()
                renderPages(plain, 220) { n, bitmap, _, _ -> thumbs.add(Thumb(n, bitmap)) }
                plain to thumbs
            } catch (e: InvalidPasswordException) {
                null
            }
        }) { result ->
            if (result == null) ask("Password for $name", "", true) { openEditor(source, name, client, it) }
            else editor(result.first, result.second, name.removeSuffix(".pdf"), client)
        }
    }

    private fun editor(plain: File, thumbs: ArrayList<Thumb>, stem: String, client: String?) {
        val box = column().apply { setPadding(dp(12), 0, dp(12), 0) }
        fun draw() {
            box.removeAllViews()
            thumbs.forEachIndexed { i, t ->
                val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(3), 0, dp(3)) }
                line.addView(CheckBox(this).apply {
                    isChecked = t.chosen
                    setOnCheckedChangeListener { _, value -> t.chosen = value }
                })
                line.addView(ImageView(this).apply { setImageBitmap(t.image) }, LinearLayout.LayoutParams(dp(56), dp(72)))
                line.addView(TextView(this).apply { text = " p.${t.index + 1}" }, LinearLayout.LayoutParams(0, -2, 1f))
                line.addView(small("↑") { move(thumbs, i, -1); draw() })
                line.addView(small("↓") { move(thumbs, i, 1); draw() })
                line.addView(small("✕") { thumbs.removeAt(i); draw() })
                box.addView(line)
            }
        }
        draw()
        fun inFolder(done: (String) -> Unit) = if (client != null) done(client) else chooseClient("Save in folder", done)
        fun write(parts: List<Pair<String, List<Int>>>) = inFolder { folder ->
            work({ parts.map { (title, order) -> store.save(folder, title) { copyPages(plain, order, it) } } }) {
                message("Saved in $folder:\n" + it.joinToString("\n") { f -> f.name } +
                    "\n\nThe original file is unchanged.")
            }
        }
        val dialog = AlertDialog.Builder(this).setTitle("Edit pages: $stem")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save all", null).setNeutralButton("Extract ticked", null)
            .setNegativeButton("Split", null).create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (thumbs.isNotEmpty()) write(listOf("${stem}_edited" to thumbs.map { it.index }))
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val order = thumbs.filter { it.chosen }.map { it.index }
            if (order.isEmpty()) toast("Tick the pages to extract") else write(listOf("${stem}_extract" to order))
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            val every = input("Pages in each part", "1", true)
            form("Split", every) {
                val n = every.text.toString().toIntOrNull() ?: 0
                if (n < 1 || thumbs.isEmpty()) toast("Enter a number of 1 or more")
                else if ((thumbs.size + n - 1) / n > 50) toast("That makes more than 50 files")
                else write(thumbs.map { it.index }.chunked(n).mapIndexed { i, part -> "${stem}_part${i + 1}" to part })
            }
        }
    }

    // ===== Client folders =====
    private fun chooseClient(title: String, done: (String) -> Unit) {
        val clients = store.clients()
        AlertDialog.Builder(this).setTitle(title)
            .setItems((listOf("+ New client folder") + clients).toTypedArray()) { _, i ->
                if (i > 0) done(clients[i - 1])
                else ask("Client name", "", false) {
                    val name = store.clean(it)
                    if (name.isEmpty()) toast("Enter a client name")
                    else runCatching { store.folder(name) }.onSuccess { done(name) }
                        .onFailure { e -> message(e.message ?: "Could not create the folder.") }
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun clientFiles() {
        val clients = store.clients()
        AlertDialog.Builder(this).setTitle("Documents/BAB PDF STUDIO")
            .setItems(clients.map { "$it  (${store.files(it).size})" }.toTypedArray()) { _, i ->
                val files = store.files(clients[i])
                if (files.isEmpty()) toast("No PDFs in this folder")
                else AlertDialog.Builder(this).setTitle(clients[i])
                    .setItems(files.map { "${it.name}  (${size(it.length())})" }.toTypedArray()) { _, n ->
                        actions(files[n])
                    }.show()
            }
            .setPositiveButton("Import PDF") { _, _ -> importPicker.launch(arrayOf("application/pdf")) }
            .setNegativeButton("Close", null).show()
    }

    private fun actions(file: File) {
        val client = file.parentFile!!.name
        AlertDialog.Builder(this).setTitle(file.name)
            .setItems(arrayOf("Share", "Open", "Edit pages", "Compress", "Move to another folder", "Delete")) { _, i ->
                when (i) {
                    0 -> send(file, Intent.ACTION_SEND)
                    1 -> send(file, Intent.ACTION_VIEW)
                    2 -> openEditor(file, file.name, client)
                    3 -> compress(file, file.name)
                    4 -> chooseClient("Move to") { target ->
                        if (target != client) work({
                            val moved = store.save(target, file.name) { file.copyTo(it, true) }
                            file.delete()
                            moved
                        }) { toast("Moved to $target") }
                    }
                    5 -> AlertDialog.Builder(this).setMessage("Delete ${file.name} permanently?")
                        .setPositiveButton("Delete") { _, _ -> file.delete() }
                        .setNegativeButton("Cancel", null).show()
                }
            }.show()
    }

    private fun send(file: File, action: String) {
        val uri = FileProvider.getUriForFile(this, "com.bab.pdfstudio.files", file)
        val intent = Intent(action).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (action == Intent.ACTION_SEND) {
            intent.type = "application/pdf"
            intent.putExtra(Intent.EXTRA_STREAM, uri)
        } else intent.setDataAndType(uri, "application/pdf")
        try {
            startActivity(Intent.createChooser(intent, file.name))
        } catch (e: Exception) {
            message("No app found for this action.")
        }
    }

    // ===== Send to Laptop =====
    // Wi-Fi, hotspot, USB tethering and cable networks only; never mobile data
    private fun localAddresses() = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && Regex("(wlan|swlan|softap|ap|eth|rndis|usb)\\d.*").matches(it.name) }
        .flatMap { it.inetAddresses.toList() }
        .filter { it is Inet4Address && it.isSiteLocalAddress }

    private fun sendToLaptop() {
        val addresses = localAddresses()
        if (addresses.isEmpty()) return message("Connect this phone and the laptop to the same Wi-Fi, " +
            "or turn on the phone's hotspot and connect the laptop to it.")
        stopServer()
        val pin = "%06d".format(SecureRandom().nextInt(1000000))
        val web = LaptopServer(store, pin, { it in localAddresses() }) {
            runOnUiThread { stopServer(); message("Sharing stopped after 5 wrong PINs.") }
        }
        val port = try { web.start() } catch (e: java.io.IOException) { return message("Could not start: ${e.message}") }
        server = web
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val urls = addresses.joinToString("\n") { "http://${it.hostAddress}:$port" }
        serverDialog = AlertDialog.Builder(this).setTitle("Send to Laptop")
            .setMessage("1. Keep this screen open.\n2. On the laptop browser type:\n\n$urls\n\n" +
                "3. Enter PIN:  $pin\n\nUse only on a trusted office network.")
            .setPositiveButton("Stop sharing", null)
            .setOnDismissListener { stopServer() }
            .setCancelable(false).show()
    }

    private fun stopServer() {
        server?.stop()
        server = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        serverDialog?.let { serverDialog = null; it.dismiss() }
    }

    // ===== Helpers =====
    private fun <T> work(job: () -> T, done: (T) -> Unit) {
        setBusy(true)
        worker.execute {
            val result = runCatching(job)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                setBusy(false)
                result.onSuccess(done).onFailure {
                    message(if (it is OutOfMemoryError) "Not enough memory. Try fewer pages or Small size."
                    else if (it is SecurityException) "This PDF is password protected. Use Edit pages to save an unprotected copy first."
                    else "The task failed: ${it.message}")
                }
            }
        }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        progress.visibility = if (value) View.VISIBLE else View.GONE
        buttons.forEach { it.isEnabled = !value }
        list.visibility = if (value) View.INVISIBLE else View.VISIBLE
    }

    private fun copy(uri: Uri, target: File) {
        contentResolver.openInputStream(uri)!!.use { input -> target.outputStream().use { input.copyTo(it) } }
    }

    private fun copyPdfs(uris: List<Uri>, done: (List<Pair<String, File>>) -> Unit) = work({
        uris.mapIndexed { n, uri ->
            var name = "File ${n + 1}.pdf"
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
            val file = File(cacheDir, "in$n.pdf")
            copy(uri, file)
            name to file
        }
    }, done)

    private fun workFolder() = File(cacheDir, "work").apply { deleteRecursively(); mkdirs() }

    // 1 MB is counted as 1,000,000 bytes, so the result is within either definition used by portals
    private fun megabytes(field: EditText) = field.text.toString().trim().toDoubleOrNull()
        ?.takeIf { it > 0 }?.let { (it * 1_000_000).toLong() }

    private fun input(hintText: String, value: String, number: Boolean = false) = EditText(this).apply {
        hint = hintText
        setText(value)
        if (number) inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
    }

    private fun form(title: String, vararg fields: EditText, note: String? = null, done: () -> Unit) {
        val box = column().apply { setPadding(dp(16), 0, dp(16), 0) }
        if (note != null) box.addView(TextView(this).apply { text = note })
        fields.forEach { box.addView(TextView(this).apply { text = it.hint }); box.addView(it) }
        AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> done() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun <T> move(items: MutableList<T>, i: Int, step: Int) {
        val j = i + step
        if (j in items.indices) items[i] = items[j].also { items[j] = items[i] }
    }

    private fun size(bytes: Long) =
        if (bytes < 1048576) "${bytes / 1024} KB" else "%.2f MB".format(bytes / 1048576.0)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    private fun message(text: String) {
        AlertDialog.Builder(this).setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun ask(title: String, value: String, secret: Boolean, done: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(value)
            if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this).setTitle(title).setView(input)
            .setPositiveButton("OK") { _, _ -> done(input.text.toString()) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        views.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
    }

    private fun spinner(vararg items: String) = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
    }

    private fun button(label: String, color: Int = BLUE, click: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        backgroundTintList = android.content.res.ColorStateList.valueOf(color)
        setOnClickListener { click() }
        buttons.add(this)
    }

    private fun small(label: String, click: () -> Unit) = Button(this).apply {
        text = label
        minWidth = 0
        minimumWidth = 0
        setOnClickListener { if (!busy) click() }
        layoutParams = LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT)
    }
}
