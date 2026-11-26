package com.example.csicollector

import android.net.Network
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class SdEndpoint(val address: String, val network: Network, val bootId: Long)
internal data class SdEntry(val name: String, val path: String, val directory: Boolean,
                            val size: Long, val modified: Long)
internal data class SdPage(val entries: List<SdEntry>, val nextOffset: Int?)
internal class SdApiException(val status: Int, val code: String, message: String) : IOException(message)
internal data class SdProgress(val file: String, val bytes: Long, val fileBytes: Long,
                               val totalBytes: Long, val completedFiles: Int)

/** Synchronous, bounded streaming transport. The screen runs it on its own serial worker. */
internal class SdCardClient(private val endpointSupplier: () -> SdEndpoint?) {
    private var endpoint: SdEndpoint? = null
    private var token: String? = null
    private val cancelled = AtomicBoolean()
    private val connection = AtomicReference<HttpURLConnection?>()
    /* This client runs on one worker. Reuse the buffer for every file in a ZIP. */
    private val transferBuffer by lazy { ByteArray(32 * 1024) }
    @Volatile var hasLease = false
        private set
    // A lost acquire reply can leave a server lease whose token never reached the phone.
    private var leaseUncertain = false

    fun beginOperation() { cancelled.set(false) }
    fun cancel() {
        cancelled.set(true)
        connection.getAndSet(null)?.disconnect()
    }

    fun acquire() {
        checkCancelled()
        val target = endpointSupplier() ?: throw IOException("Reconnect to the collector to manage the SD card.")
        endpoint = target
        leaseUncertain = true
        val reply = try { json("POST", "/api/sd/lease", authenticated = false) }
        catch (error: SdApiException) {
            if (error.code != "lease_busy") leaseUncertain = false
            throw error
        }
        val acquired = reply.optString("token")
        val boot = reply.optString("bootId")
        if (!acquired.matches(Regex("[a-fA-F0-9]{32}")) || !boot.equals(bootHeader(target.bootId), true))
            throw IOException("The collector restarted. Reconnect before managing files.")
        token = acquired
        hasLease = true
        leaseUncertain = false
    }

    fun renew() { json("POST", "/api/sd/lease") }

    fun release() {
        // Cancellation ends a transfer. Release is a fresh request made after that transfer unwinds.
        beginOperation()
        try {
            if (hasLease) {
                leaseUncertain = true
                json("DELETE", "/api/sd/lease")
                leaseUncertain = false
            } else if (leaseUncertain) throw IOException("The collector may still be closing its SD card lease. Wait up to 60 seconds before starting collection.")
        }
        finally { hasLease = false; token = null; endpoint = null }
    }

    fun list(path: String, offset: Int = 0): SdPage {
        SdPaths.canonical(path)
        require(offset >= 0)
        val reply = json("GET", "/api/sd/list?path=${encoded(path)}&offset=$offset&limit=40")
        if (reply.optString("path") != path) throw IOException("The collector returned a different folder.")
        val items = reply.getJSONArray("entries")
        if (items.length() > 40) throw IOException("The collector returned too many files in one page.")
        val entries = ArrayList<SdEntry>(items.length())
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val itemPath = item.getString("path")
            val name = item.getString("name")
            if (!SdPaths.isDirectChild(path, itemPath) || SdPaths.name(itemPath) != name)
                throw IOException("The collector returned an invalid file path.")
            entries.add(SdEntry(name, itemPath, item.getBoolean("directory"),
                item.getLong("size").coerceAtLeast(0L), item.optLong("modified", 0L)))
        }
        val next = if (reply.isNull("nextOffset")) null else reply.getInt("nextOffset")
        if (next != null && (next <= offset || entries.isEmpty())) throw IOException("The collector returned invalid folder pagination.")
        return SdPage(entries, next)
    }

    fun mkdir(path: String) = mutate("mkdir", JSONObject().put("path", SdPaths.canonical(path)))
    fun rename(path: String, newPath: String) = mutate("rename", JSONObject()
        .put("path", SdPaths.canonical(path)).put("newPath", SdPaths.canonical(newPath)))
    fun delete(path: String) = mutate("delete", JSONObject().put("path", SdPaths.canonical(path)))
    fun clear() = mutate("clear", JSONObject().put("confirm", "CLEAR SD CARD"))

    private fun mutate(action: String, body: JSONObject) { json("POST", "/api/sd/$action", body) }

    fun download(entry: SdEntry, output: OutputStream, progress: (SdProgress) -> Unit) {
        require(!entry.directory)
        copyFile(entry, output) { bytes -> progress(SdProgress(entry.name, bytes, entry.size, bytes, 0)) }
        progress(SdProgress(entry.name, entry.size, entry.size, entry.size, 1))
    }

    fun downloadFolder(root: String, output: OutputStream, progress: (SdProgress) -> Unit) {
        SdPaths.canonical(root)
        var total = 0L
        var completed = 0
        var count = 0
        ZipOutputStream(output).use { zip ->
            // No compression keeps the phone CPU cool and is appropriate for large CSI CSV sessions.
            zip.setLevel(0)
            if (root != "/") { zip.putNextEntry(ZipEntry(SdPaths.archivePath(root, root) + "/")); zip.closeEntry() }
            fun walk(folder: String, depth: Int) {
                checkCancelled()
                if (depth > 80) throw IOException("This folder has too many nested levels to download.")
                var offset = 0
                do {
                    val page = list(folder, offset)
                    for (entry in page.entries) {
                        checkCancelled()
                        if (++count > 100_000) throw IOException("This folder has too many entries to download at once.")
                        val archiveName = SdPaths.archivePath(root, entry.path)
                        zip.putNextEntry(ZipEntry(archiveName + if (entry.directory) "/" else "").apply {
                            if (entry.modified > 0) time = entry.modified * 1000L
                        })
                        if (entry.directory) {
                            zip.closeEntry()
                            walk(entry.path, depth + 1)
                        } else {
                            copyFile(entry, zip) { bytes ->
                                progress(SdProgress(archiveName, bytes, entry.size, total + bytes, completed))
                            }
                            zip.closeEntry()
                            total += entry.size
                            completed++
                            progress(SdProgress(archiveName, entry.size, entry.size, total, completed))
                        }
                    }
                    offset = page.nextOffset ?: -1
                } while (offset >= 0)
            }
            walk(root, 0)
            checkCancelled()
            zip.finish()
        }
    }

    private fun copyFile(entry: SdEntry, output: OutputStream, progress: (Long) -> Unit) {
        request("GET", "/api/sd/download?path=${encoded(SdPaths.canonical(entry.path))}") { input ->
            val buffer = transferBuffer
            var bytes = 0L
            var lastUpdate = 0L
            while (true) {
                checkCancelled()
                val length = input.read(buffer)
                if (length < 0) break
                output.write(buffer, 0, length)
                bytes += length
                if (bytes > entry.size) throw IOException("The file changed while downloading. Download it again.")
                val now = System.nanoTime()
                if (now - lastUpdate >= 200_000_000L) { progress(bytes); lastUpdate = now }
            }
            if (bytes != entry.size) throw IOException("Download incomplete. Reconnect and download it again.")
        }
    }

    private fun json(method: String, path: String, body: JSONObject? = null,
                     authenticated: Boolean = true): JSONObject = request(method, path, body, authenticated) { input ->
        val bytes = boundedBytes(input, 64 * 1024)
        if (bytes.isEmpty()) JSONObject() else JSONObject(String(bytes, Charsets.UTF_8))
    }

    private fun <T> request(method: String, path: String, body: JSONObject? = null,
                            authenticated: Boolean = true, read: (InputStream) -> T): T {
        checkCancelled()
        val target = endpoint ?: throw IOException("Open the SD card manager again to reconnect.")
        val current = endpointSupplier()
        if (method != "DELETE" && (current == null || current.bootId != target.bootId || current.address != target.address || current.network != target.network))
            throw IOException("Collector connection changed. Reopen the SD card manager.")
        val http = target.network.openConnection(URL("http://${target.address}$path")) as HttpURLConnection
        connection.set(http)
        try {
            http.connectTimeout = 10_000
            // Recursive removal can legitimately take minutes on a large card. The activity's
            // live-status guard and explicit cancellation still close this connection on loss.
            http.readTimeout = if (path == "/api/sd/delete" || path == "/api/sd/clear") 0 else 15_000
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.requestMethod = method
            http.setRequestProperty("X-Collector-Boot", bootHeader(target.bootId))
            if (authenticated) http.setRequestProperty("X-SD-Token", token ?: throw IOException("Open the SD card manager again to reconnect."))
            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                http.doOutput = true
                http.setFixedLengthStreamingMode(bytes.size)
                http.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                http.outputStream.use { it.write(bytes) }
            }
            checkCancelled()
            val status = http.responseCode
            if (status !in 200..299) {
                val reply = runCatching { http.errorStream?.use { JSONObject(String(boundedBytes(it, 4096), Charsets.UTF_8)) } }.getOrNull()
                throw SdApiException(status, reply?.optString("error") ?: "http_error",
                    reply?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: if (status == 404) "Update the collector firmware to enable SD card management."
                        else "The collector could not complete this action (HTTP $status).")
            }
            return http.inputStream.use(read)
        } catch (error: Exception) {
            if (cancelled.get()) throw InterruptedIOException("Cancelled.")
            throw error
        } finally {
            connection.compareAndSet(http, null)
            http.disconnect()
        }
    }

    private fun boundedBytes(input: InputStream, max: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            checkCancelled()
            val length = input.read(buffer)
            if (length < 0) break
            if (output.size() + length > max) throw IOException("The collector response was too large.")
            output.write(buffer, 0, length)
        }
        return output.toByteArray()
    }

    private fun checkCancelled() { if (cancelled.get()) throw InterruptedIOException("Cancelled.") }
    private fun encoded(value: String) = URLEncoder.encode(value, "UTF-8")
    private fun bootHeader(bootId: Long) = String.format(Locale.US, "%016x", bootId)
}
