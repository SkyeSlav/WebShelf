package dev.webshelf.app

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Whole-library backup as a single ZIP file:
 *   webshelf-backup.json   manifest with every library entry
 *   apps/<id>/...          local project files for LOCAL entries
 *   thumbs/<id>.png        card thumbnail, when one exists
 *
 * Restore merges into the current library: entries whose id already
 * exists are skipped, everything else is added. Nothing is overwritten.
 */
class BackupManager(private val context: Context) {
    private val webappsRoot = File(context.filesDir, "webapps")
    private val thumbsRoot = File(context.filesDir, "thumbs")

    data class RestoreResult(val added: Int, val skipped: Int, val failed: Int)

    suspend fun exportBackup(uri: Uri, apps: List<WebApp>) = withContext(Dispatchers.IO) {
        val manifest = JSONObject().apply {
            put("format", "webshelf-backup")
            put("version", 1)
            put("exportedAt", System.currentTimeMillis())
            put("apps", JSONArray().apply {
                apps.forEach { app ->
                    put(JSONObject().apply {
                        put("id", app.id)
                        put("name", app.name)
                        put("category", app.category)
                        put("kind", app.kind)
                        put("location", app.location)
                        put("addedAt", app.addedAt)
                    })
                }
            })
        }
        val out = context.contentResolver.openOutputStream(uri)
            ?: error("Couldn't open the backup file for writing.")
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST_NAME))
            zip.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            apps.forEach { app ->
                if (app.kind == "LOCAL") {
                    val dir = File(webappsRoot, app.id)
                    if (dir.isDirectory) {
                        dir.walkTopDown().filter { it.isFile }.forEach { file ->
                            val rel = file.relativeTo(dir).invariantSeparatorsPath
                            zip.putNextEntry(ZipEntry("apps/${app.id}/$rel"))
                            file.inputStream().use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                }
                val thumb = File(thumbsRoot, "${app.id}.png")
                if (thumb.isFile) {
                    zip.putNextEntry(ZipEntry("thumbs/${app.id}.png"))
                    thumb.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
    }

    suspend fun restoreBackup(uri: Uri, dao: WebAppDao): RestoreResult =
        withContext(Dispatchers.IO) {
            val staging = File(context.cacheDir, "backup-restore-${UUID.randomUUID()}")
                .apply { mkdirs() }
            try {
                var manifestText: String? = null
                var totalBytes = 0L
                val input = context.contentResolver.openInputStream(uri)
                    ?: error("Couldn't open the backup file.")
                ZipInputStream(input).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (entry.isDirectory) continue
                        if (entry.name == MANIFEST_NAME) {
                            manifestText = zip.readBytes().toString(Charsets.UTF_8)
                            continue
                        }
                        if (!entry.name.startsWith("apps/") &&
                            !entry.name.startsWith("thumbs/")) continue
                        val out = File(staging, entry.name).canonicalFile
                        require(out.path.startsWith(staging.canonicalPath + File.separator)) {
                            "Unsafe path in backup: ${entry.name}"
                        }
                        out.parentFile?.mkdirs()
                        out.outputStream().buffered().use { output ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                val read = zip.read(buffer)
                                if (read <= 0) break
                                totalBytes += read
                                require(totalBytes <= MAX_RESTORE_BYTES) {
                                    "Backup expands beyond the 2 GB restore limit."
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                        zip.closeEntry()
                    }
                }
                val manifest = JSONObject(
                    manifestText ?: error("That file is not a WebShelf backup.")
                )
                require(manifest.optString("format") == "webshelf-backup") {
                    "That file is not a WebShelf backup."
                }
                require(manifest.optInt("version", 1) <= 1) {
                    "This backup was made by a newer version of WebShelf."
                }
                val existingIds = dao.getAll().map { it.id }.toSet()
                val appsJson = manifest.optJSONArray("apps") ?: JSONArray()
                var added = 0
                var skipped = 0
                var failed = 0
                for (i in 0 until appsJson.length()) {
                    val item = appsJson.optJSONObject(i) ?: continue
                    val app = WebApp(
                        id = item.optString("id"),
                        name = item.optString("name").ifBlank { "Restored app" },
                        category = item.optString("category").ifBlank { "Uncategorized" },
                        kind = item.optString("kind"),
                        location = item.optString("location"),
                        addedAt = item.optLong("addedAt", System.currentTimeMillis())
                    )
                    if (app.id in existingIds) {
                        skipped++
                        continue
                    }
                    val restored = runCatching {
                        require(ID_PATTERN.matches(app.id)) { "Invalid app id in backup." }
                        require(app.kind == "LOCAL" || app.kind == "ONLINE") {
                            "Unknown app kind in backup."
                        }
                        require(app.location.isNotBlank()) { "Missing app location." }
                        if (app.kind == "ONLINE") {
                            require(isValidOnlineWebAddress(app.location)) {
                                "Invalid online app location in backup."
                            }
                        }
                        if (app.kind == "LOCAL") {
                            val staged = File(staging, "apps/${app.id}")
                            require(staged.isDirectory) {
                                "Backup is missing files for ${app.name}."
                            }
                            require(isSafeLocalBackupLocation(app.location, staged)) {
                                "Invalid local app location in backup."
                            }
                            val destination = File(webappsRoot, app.id)
                            if (destination.exists()) destination.deleteRecursively()
                            check(staged.copyRecursively(destination)) {
                                "Couldn't restore files for ${app.name}."
                            }
                        }
                        val stagedThumb = File(staging, "thumbs/${app.id}.png")
                        if (stagedThumb.isFile) {
                            thumbsRoot.mkdirs()
                            stagedThumb.copyTo(File(thumbsRoot, "${app.id}.png"),
                                overwrite = true)
                        }
                        dao.upsert(app)
                    }
                    if (restored.isSuccess) added++ else failed++
                }
                RestoreResult(added, skipped, failed)
            } finally {
                staging.deleteRecursively()
            }
        }

    private companion object {
        const val MANIFEST_NAME = "webshelf-backup.json"
        const val MAX_RESTORE_BYTES = 2L * 1024L * 1024L * 1024L
        val ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9-]*")
    }
}

internal fun isValidOnlineWebAddress(location: String): Boolean {
    val uri = Uri.parse(location)
    val scheme = uri.scheme?.lowercase()
    return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
}

private fun isSafeLocalBackupLocation(location: String, stagedAppDir: File): Boolean {
    if (location.startsWith("/") || location.startsWith("\\")) return false
    if ('\\' in location) return false
    if (File(location).isAbsolute) return false
    if (location.split('/').any { it == ".." }) return false
    val root = stagedAppDir.canonicalFile
    val resolved = File(root, location).canonicalFile
    if (!resolved.path.startsWith(root.path + File.separator)) return false
    return resolved.isFile
}
