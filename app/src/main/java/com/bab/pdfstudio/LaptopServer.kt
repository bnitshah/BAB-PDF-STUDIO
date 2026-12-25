package com.bab.pdfstudio

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/** Small read-only web page for the laptop: PIN, client folders, downloads. */
class LaptopServer(
    private val store: Store,
    val pin: String,
    private val allowed: (InetAddress) -> Boolean,
    private val onLocked: () -> Unit
) {
    private val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val pool = Executors.newFixedThreadPool(8)
    private var socket: ServerSocket? = null
    private var wrong = 0

    fun start(preferred: Int = 8080): Int {
        val server = try { ServerSocket(preferred) } catch (e: java.io.IOException) { ServerSocket(0) }
        socket = server
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = try { server.accept() } catch (e: java.io.IOException) { break }
                try {
                    pool.execute { runCatching { client.use { serve(it) } } }
                } catch (e: java.util.concurrent.RejectedExecutionException) {
                    client.close()
                }
            }
        }
        return server.localPort
    }

    fun stop() {
        runCatching { socket?.close() }
        pool.shutdown()
    }

    private fun line(input: InputStream): String {
        val text = StringBuilder()
        while (text.length < 4096) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) text.append(c.toChar())
        }
        return text.toString()
    }

    private fun serve(client: Socket) {
        if (!allowed(client.localAddress)) return
        client.soTimeout = 15000
        val input = client.getInputStream().buffered()
        val out = client.getOutputStream().buffered()
        val first = line(input).split(" ")
        if (first.size < 2) return
        var cookie = ""
        var length = 0
        for (i in 0 until 60) {
            val h = line(input)
            if (h.isEmpty()) break
            val value = h.substringAfter(':').trim()
            if (h.startsWith("Cookie:", true)) cookie = value
            if (h.startsWith("Content-Length:", true)) length = value.toIntOrNull() ?: 0
        }
        val path = first[1].substringBefore('?')
        val query = params(first[1].substringAfter('?', ""))
        if (first[0] == "POST" && path == "/login") {
            val body = ByteArray(length.coerceIn(0, 200))
            var read = 0
            while (read < body.size) {
                val n = input.read(body, read, body.size - read)
                if (n < 0) break
                read += n
            }
            login(params(String(body, 0, read))["pin"] ?: "", out)
        } else if (first[0] != "GET") {
            page(out, "405 Method Not Allowed", "<p>Not allowed.</p>")
        } else if (cookie.split(";").none { it.trim() == "s=$token" }) {
            page(out, "200 OK", FORM)
        } else route(path, query, out)
        out.flush()
    }

    private fun params(text: String) = text.split("&").filter { it.contains('=') }.associate {
        val value = runCatching { URLDecoder.decode(it.substringAfter('='), "UTF-8") }.getOrDefault("")
        it.substringBefore('=') to value
    }

    private fun login(given: String, out: OutputStream) {
        val result = synchronized(this) {
            if (wrong >= 5) 2 else if (given.trim() == pin) 0 else { wrong++; if (wrong >= 5) 2 else 1 }
        }
        when (result) {
            0 -> head(out, "303 See Other", "Location: /\r\nSet-Cookie: s=$token; HttpOnly; SameSite=Strict\r\n" +
                "Content-Length: 0\r\n")
            1 -> page(out, "403 Forbidden", "<p><b>Wrong PIN.</b></p>$FORM")
            else -> {
                page(out, "403 Forbidden", "<p>Too many wrong PINs. Start again on the phone.</p>")
                out.flush()
                onLocked()
                stop()
            }
        }
    }

    private fun route(path: String, query: Map<String, String>, out: OutputStream) {
        // Only names found in the folder listing are served, never a path sent by the browser
        val client = store.clients().firstOrNull { it == query["c"] }
        val file = client?.let { c -> store.files(c).firstOrNull { it.name == query["f"] } }
        when {
            path == "/" -> page(out, "200 OK", "<h3>Client folders</h3><ul>" + store.clients().joinToString("") {
                "<li><a href=\"/folder?c=${enc(it)}\">${esc(it)}</a> (${store.files(it).size})</li>"
            } + "</ul>")
            path == "/folder" && client != null -> {
                val files = store.files(client)
                val all = if (files.isEmpty()) "<p>No PDFs.</p>"
                else "<p><a href=\"/zip?c=${enc(client)}\">Download whole folder (ZIP)</a></p>"
                page(out, "200 OK", "<p><a href=\"/\">&larr; All folders</a></p><h3>${esc(client)}</h3>$all<ul>" +
                    files.joinToString("") {
                        "<li><a href=\"/get?c=${enc(client)}&amp;f=${enc(it.name)}\">${esc(it.name)}</a> " +
                            "(${it.length() / 1024} KB)</li>"
                    } + "</ul>")
            }
            path == "/get" && file != null -> {
                head(out, "200 OK", "Content-Type: application/pdf\r\nContent-Length: ${file.length()}\r\n" +
                    attachment(file.name))
                file.inputStream().use { it.copyTo(out) }
            }
            path == "/zip" && client != null -> {
                head(out, "200 OK", "Content-Type: application/zip\r\n" + attachment("$client.zip"))
                val zip = ZipOutputStream(out)
                for (f in store.files(client)) {
                    zip.putNextEntry(ZipEntry(f.name))
                    f.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                zip.finish()
            }
            else -> page(out, "404 Not Found", "<p>Not found. <a href=\"/\">Home</a></p>")
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;")
    private fun attachment(name: String) = "Content-Disposition: attachment; filename*=UTF-8''${enc(name)}\r\n"

    private fun head(out: OutputStream, status: String, extra: String) =
        out.write(("HTTP/1.1 $status\r\n${extra}Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n\r\n").toByteArray())

    private fun page(out: OutputStream, status: String, body: String) {
        val html = ("<!DOCTYPE html><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\">" +
            "<title>BAB PDF STUDIO</title><body style=\"font-family:sans-serif;max-width:700px;margin:30px auto;" +
            "line-height:2\"><h2 style=\"color:#1D4ED8\">BAB PDF STUDIO</h2>$body").toByteArray()
        head(out, status, "Content-Type: text/html; charset=utf-8\r\nContent-Length: ${html.size}\r\n")
        out.write(html)
    }

    private companion object {
        const val FORM = "<form method=\"post\" action=\"/login\">Enter the PIN shown on the phone: " +
            "<input name=\"pin\" inputmode=\"numeric\" autocomplete=\"off\" autofocus> <button>Open</button></form>"
    }
}
