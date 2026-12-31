package com.swordfish.lemuroid.app.mobile.feature.settings.general

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Drive snapshots, not a bidirectional synchronization engine. */
internal class DriveBackupManager(context: Context) {
    private val app = context.applicationContext
    private val backup = SaveBackupManager(app)

    data class RemoteBackup(val id: String, val name: String, val size: Long, val md5: String)

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    private fun connection(token: String, address: String, method: String): HttpURLConnection {
        val url = URL(address)
        check(url.protocol == "https" && url.host == "www.googleapis.com" &&
            url.userInfo == null && (url.port == -1 || url.port == 443)) { "Invalid Drive endpoint" }
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = 30000
            readTimeout = 120000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/json")
        }
    }

    private fun <T> request(
        token: String,
        address: String,
        method: String = "GET",
        action: (HttpURLConnection) -> T,
    ): T {
        val conn = connection(token, address, method)
        try {
            return action(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun checkResponse(conn: HttpURLConnection) {
        val status = conn.responseCode
        check(status in 200..299) { "Google Drive HTTP $status" }
    }

    private fun json(conn: HttpURLConnection): JSONObject {
        checkResponse(conn)
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use {
            val buffer = CharArray(4096)
            val out = StringBuilder()
            while (true) {
                val n = it.read(buffer)
                if (n < 0) break
                check(out.length + n <= 2 * 1024 * 1024) { "Drive response too large" }
                out.append(buffer, 0, n)
            }
            JSONObject(out.toString())
        }
    }

    private fun writeJson(conn: HttpURLConnection, metadata: JSONObject) {
        val bytes = metadata.toString().toByteArray(Charsets.UTF_8)
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        conn.setFixedLengthStreamingMode(bytes.size)
        conn.outputStream.use { it.write(bytes) }
    }

    private fun findFiles(token: String, query: String, fields: String, order: String = ""): List<JSONObject> {
        val files = mutableListOf<JSONObject>()
        var page = ""
        var pages = 0
        do {
            check(++pages <= 100) { "Too many Drive pages" }
            val address = "$API/files?spaces=drive&pageSize=100&fields=" +
                encode("nextPageToken,files($fields)") + "&q=" + encode(query) +
                (if (order.isNotEmpty()) "&orderBy=" + encode(order) else "") +
                (if (page.isNotEmpty()) "&pageToken=" + encode(page) else "")
            val result = request(token, address) { json(it) }
            val entries = result.getJSONArray("files")
            for (i in 0 until entries.length()) files.add(entries.getJSONObject(i))
            page = result.optString("nextPageToken", "")
        } while (page.isNotEmpty())
        return files
    }

    private fun tag(value: String) =
        "appProperties has { key='lemuroidRg477m' and value='$value' }"

    private fun metadataTag(value: String) = JSONObject().put("lemuroidRg477m", value)

    private fun folder(token: String): String {
        val query = "trashed=false and 'root' in parents and " +
            "mimeType='application/vnd.google-apps.folder' and " + tag("folder-v1")
        val found = findFiles(token, query, "id", "createdTime")
        if (found.isNotEmpty()) return found.first().getString("id")
        val metadata = JSONObject().put("name", "Lemuroid Backups")
            .put("mimeType", "application/vnd.google-apps.folder")
            .put("appProperties", metadataTag("folder-v1"))
        return request(token, "$API/files?fields=id", "POST") {
            writeJson(it, metadata)
            json(it).getString("id")
        }
    }

    private fun parseBackup(value: JSONObject) = RemoteBackup(
        value.getString("id"), value.getString("name"),
        value.getString("size").toLong(), value.getString("md5Checksum"),
    )

    fun list(token: String): List<RemoteBackup> =
        findFiles(token, "trashed=false and mimeType='application/zip' and " + tag("backup-v1"),
            FIELDS, "createdTime desc").map(::parseBackup)

    private fun md5(file: File): String {
        val md = MessageDigest.getInstance("MD5")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun upload(token: String): RemoteBackup {
        val archive = File.createTempFile("lemuroid-drive-", ".zip", app.cacheDir)
        try {
            backup.export(Uri.fromFile(archive), verify = true)
            return uploadArchive(token, archive, false)
        } finally {
            archive.delete()
        }
    }

    data class AutomaticResult(
        val fingerprint: String,
        val uploaded: RemoteBackup? = null,
        val limitReached: Boolean = false,
    )

    fun uploadAutomatic(token: String, previousFingerprint: String?, limit: Int): AutomaticResult {
        val archive = File.createTempFile("lemuroid-drive-auto-", ".zip", app.cacheDir)
        try {
            backup.export(Uri.fromFile(archive), verify = true)
            val fingerprint = contentFingerprint(archive)
            if (fingerprint == previousFingerprint) return AutomaticResult(fingerprint)
            val query = "trashed=false and mimeType='application/zip' and " + tag("backup-v1") +
                " and appProperties has { key='lemuroidRg477mAuto' and value='1' }"
            if (findFiles(token, query, "id").size >= limit) {
                return AutomaticResult(fingerprint, limitReached = true)
            }
            return AutomaticResult(fingerprint, uploaded = uploadArchive(token, archive, true))
        } finally {
            archive.delete()
        }
    }

    // Hash names, sizes and uncompressed contents, never ZIP timestamps or ordering.
    private fun contentFingerprint(archive: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        java.util.zip.ZipFile(archive).use { zip ->
            val entries = java.util.Collections.list(zip.entries())
                .filterNot { it.isDirectory }.sortedBy { it.name }
            val buffer = ByteArray(64 * 1024)
            for (entry in entries) {
                val name = entry.name.toByteArray(Charsets.UTF_8)
                md.update(java.nio.ByteBuffer.allocate(4).putInt(name.size).array())
                md.update(name)
                md.update(java.nio.ByteBuffer.allocate(8).putLong(entry.size).array())
                zip.getInputStream(entry).use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        md.update(buffer, 0, n)
                    }
                }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun uploadArchive(token: String, archive: File, automatic: Boolean): RemoteBackup {
        val hash = md5(archive)
        val size = archive.length()
        check(size in 1..MAX_ARCHIVE) { "Backup size invalid" }
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val prefix = if (automatic) "Lemuroid-auto" else "Lemuroid-backup"
        val name = "$prefix-$timestamp-${UUID.randomUUID()}.zip"
        val metadata = JSONObject()
            .put("name", name).put("mimeType", "application/zip")
            .put("parents", JSONArray().put(folder(token)))
            .put("appProperties", metadataTag("backup-v1").apply {
                if (automatic) put("lemuroidRg477mAuto", "1")
            })
        val session = request(token, "$UPLOAD?uploadType=resumable&fields=" + encode(FIELDS), "POST") {
            it.setRequestProperty("X-Upload-Content-Type", "application/zip")
            it.setRequestProperty("X-Upload-Content-Length", size.toString())
            writeJson(it, metadata)
            checkResponse(it)
            it.getHeaderField("Location") ?: error("Missing Drive upload session")
        }
        val uploaded = request(token, session, "PUT") {
            it.doOutput = true
            it.setRequestProperty("Content-Type", "application/zip")
            it.setFixedLengthStreamingMode(size)
            it.outputStream.buffered().use { out ->
                archive.inputStream().buffered().use { input -> input.copyTo(out) }
            }
            parseBackup(json(it))
        }
        check(uploaded.size == size && uploaded.md5.equals(hash, ignoreCase = true)) {
            "Drive checksum verification failed"
        }
        return uploaded
    }

    fun restore(token: String, selected: RemoteBackup): SaveBackupManager.RestoreResult {
        val address = "$API/files/${Uri.encode(selected.id)}"
        val current = request(token, address + "?fields=" + encode("$FIELDS,trashed,appProperties")) {
            val value = json(it)
            check(!value.getBoolean("trashed") &&
                value.optJSONObject("appProperties")?.optString("lemuroidRg477m") == "backup-v1") {
                "Backup is no longer available"
            }
            parseBackup(value)
        }
        check(current == selected && current.size in 1..MAX_ARCHIVE) {
            "Drive backup changed. Refresh the list."
        }
        val archive = File.createTempFile("lemuroid-drive-", ".zip", app.cacheDir)
        try {
            request(token, "$address?alt=media") {
                it.setRequestProperty("Accept", "application/octet-stream")
                checkResponse(it)
                it.inputStream.buffered().use { input ->
                    archive.outputStream().buffered().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            check(total <= current.size) { "Drive download size mismatch" }
                            out.write(buffer, 0, n)
                        }
                        check(total == current.size) { "Incomplete Drive download" }
                    }
                }
            }
            check(md5(archive).equals(current.md5, ignoreCase = true)) { "Drive checksum mismatch" }
            return backup.restore(Uri.fromFile(archive))
        } finally {
            archive.delete()
        }
    }

    companion object {
        private const val API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"
        private const val FIELDS = "id,name,size,md5Checksum"
        private const val MAX_ARCHIVE = 8L * 1024 * 1024 * 1024 + 64L * 1024 * 1024
    }
}
