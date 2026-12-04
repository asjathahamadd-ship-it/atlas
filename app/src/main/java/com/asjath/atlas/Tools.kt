package com.asjath.atlas

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Everything Atlas can actually DO on the phone.
 * Each tool returns a JSONObject that always has a human-readable "message".
 */
class Tools(private val act: MainActivity) {

    private val ctx: Context get() = act
    private val root: File = Environment.getExternalStorageDirectory()
    private val atlasDir = File(root, "Atlas")
    private val backupDir = File(atlasDir, "Backups")
    private val trashDir = File(atlasDir, "Trash")
    private val notesDir = File(atlasDir, "Notes")

    private var pendingDuplicates: List<File> = emptyList()
    private var lastBigFiles: List<File> = emptyList()

    private val stamp get() = SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(Date())

    // ------------------------------------------------------------------ declarations

    private data class P(
        val name: String, val type: String, val desc: String,
        val required: Boolean = false, val enum: List<String>? = null
    )

    private fun fn(name: String, desc: String, vararg ps: P): JSONObject {
        val o = JSONObject().put("name", name).put("description", desc)
        if (ps.isNotEmpty()) {
            val props = JSONObject()
            val req = JSONArray()
            for (p in ps) {
                val s = JSONObject().put("type", p.type).put("description", p.desc)
                if (p.type == "array") s.put("items", JSONObject().put("type", "string"))
                if (p.enum != null) s.put("enum", JSONArray(p.enum))
                props.put(p.name, s)
                if (p.required) req.put(p.name)
            }
            o.put("parameters", JSONObject().put("type", "object").put("properties", props).put("required", req))
        }
        return o
    }

    fun declarations(): JSONArray = JSONArray(listOf(
        fn("device_status", "Battery %, charging, temperature, storage used/free, RAM used/free."),
        fn("storage_report", "Scan phone storage: biggest folders and the 15 largest files (numbered, so they can be deleted later)."),
        fn("delete_files", "Move files to the Atlas Trash (recoverable). Use paths from storage_report, or the numbers it listed like '1','3'. User is asked to confirm.",
            P("items", "array", "File paths (relative to internal storage) or numbers from the last storage_report", true)),
        fn("empty_trash", "Permanently delete everything in the Atlas Trash to free space. User is asked to confirm."),
        fn("clean_junk", "Delete thumbnail caches and empty folders. User is asked to confirm."),
        fn("backup_contacts", "Back up ALL contacts into one .vcf file in Atlas/Backups."),
        fn("restore_contacts", "Import contacts from the newest .vcf backup (opens the contacts app import)."),
        fn("backup_photos", "Back up photos (optionally videos) into a ZIP in Atlas/Backups.",
            P("days", "integer", "Only photos from the last N days. 0 = all photos."),
            P("include_videos", "boolean", "Also include videos")),
        fn("share_file", "Send a file to Google Drive, WhatsApp, or any app. Default file = the latest backup.",
            P("path", "string", "File path, or 'latest_backup'"),
            P("target", "string", "Where to send", enum = listOf("drive", "whatsapp", "any"))),
        fn("list_backups", "List backup files Atlas has made."),
        fn("organize_photos", "Organize (align) photos into folders by year and month under Pictures/Atlas. User is asked to confirm.",
            P("source", "string", "Which photos", true, listOf("camera", "screenshots", "downloads", "all"))),
        fn("find_duplicates", "Find duplicate photos and videos (identical files)."),
        fn("delete_duplicates", "Move the duplicates found by find_duplicates to the Atlas Trash. User is asked to confirm."),
        fn("clean_screenshots", "Move old screenshots to the Atlas Trash. User is asked to confirm.",
            P("older_than_days", "integer", "Only screenshots older than this many days (default 30)")),
        fn("app_usage", "Screen time: which apps were used most.",
            P("days", "integer", "1 = today (default), 7 = this week")),
        fn("list_apps", "List installed apps."),
        fn("open_app", "Open an installed app by name.", P("name", "string", "App name", true)),
        fn("uninstall_app", "Start uninstalling an app (Android asks the user to confirm).", P("name", "string", "App name", true)),
        fn("find_contact", "Look up a contact's phone numbers.", P("name", "string", "Contact name", true)),
        fn("call", "Phone call a contact name or number. User is asked to confirm.", P("to", "string", "Contact name or number", true)),
        fn("send_whatsapp", "Open WhatsApp chat with the message typed in, ready to send.",
            P("to", "string", "Contact name or number", true), P("message", "string", "Message text", true)),
        fn("send_sms", "Open SMS with the message typed in, ready to send.",
            P("to", "string", "Contact name or number", true), P("message", "string", "Message text", true)),
        fn("set_alarm", "Set an alarm.",
            P("hour", "integer", "Hour 0-23", true), P("minute", "integer", "Minute 0-59", true),
            P("label", "string", "Alarm label")),
        fn("set_timer", "Start a countdown timer.",
            P("seconds", "integer", "Length in seconds", true), P("label", "string", "Label")),
        fn("add_calendar_event", "Create a calendar event / reminder (opens calendar to save).",
            P("title", "string", "Event title", true),
            P("start", "string", "Start time 'yyyy-MM-dd HH:mm'", true),
            P("duration_minutes", "integer", "Length in minutes (default 60)"),
            P("location", "string", "Location")),
        fn("flashlight", "Turn the flashlight on or off.", P("on", "boolean", "true = on", true)),
        fn("set_volume", "Set volume level.",
            P("stream", "string", "Which volume", true, listOf("media", "ring", "alarm", "notification")),
            P("percent", "integer", "0-100", true)),
        fn("open_settings", "Open a settings page.",
            P("page", "string", "Page", true, listOf(
                "wifi", "internet", "bluetooth", "display", "sound", "volume", "battery", "location",
                "apps", "storage", "airplane", "nfc", "default_apps", "all_files_access", "usage_access", "main"))),
        fn("web_search", "Search the web in the browser.", P("query", "string", "Search text", true)),
        fn("open_url", "Open a website.", P("url", "string", "URL", true)),
        fn("play_youtube", "Search YouTube for a video or song.", P("query", "string", "What to play", true)),
        fn("navigate", "Open Google Maps directions to a place.", P("place", "string", "Destination", true)),
        fn("create_note", "Create a text file/note (lists, letters, plans, anything) in Atlas/Notes.",
            P("title", "string", "File name / title", true), P("content", "string", "Full text", true)),
        fn("list_notes", "List notes Atlas created."),
        fn("read_note", "Read a note's text.", P("title", "string", "Note name", true)),
        fn("shutdown_atlas", "Close Atlas completely so it uses no battery (when the user says shut down, exit, close, sleep, bye). It cannot power off the phone itself."),
    ))

    // ------------------------------------------------------------------ dispatcher

    suspend fun run(name: String, a: JSONObject): JSONObject = try {
        when (name) {
            "device_status" -> deviceStatus()
            "storage_report" -> storageReport()
            "delete_files" -> deleteFiles(a.optJSONArray("items") ?: JSONArray())
            "empty_trash" -> emptyTrash()
            "clean_junk" -> cleanJunk()
            "backup_contacts" -> backupContacts()
            "restore_contacts" -> restoreContacts()
            "backup_photos" -> backupPhotos(a.optInt("days", 0), a.optBoolean("include_videos", false))
            "share_file" -> shareFile(a.optString("path", "latest_backup"), a.optString("target", "any"))
            "list_backups" -> listBackups()
            "organize_photos" -> organizePhotos(a.optString("source", "camera"))
            "find_duplicates" -> findDuplicates()
            "delete_duplicates" -> deleteDuplicates()
            "clean_screenshots" -> cleanScreenshots(a.optInt("older_than_days", 30))
            "app_usage" -> appUsage(a.optInt("days", 1))
            "list_apps" -> listApps()
            "open_app" -> openApp(a.optString("name"))
            "uninstall_app" -> uninstallApp(a.optString("name"))
            "find_contact" -> findContact(a.optString("name"))
            "call" -> call(a.optString("to"))
            "send_whatsapp" -> sendWhatsapp(a.optString("to"), a.optString("message"))
            "send_sms" -> sendSms(a.optString("to"), a.optString("message"))
            "set_alarm" -> setAlarm(a.optInt("hour"), a.optInt("minute"), a.optString("label", "Atlas"))
            "set_timer" -> setTimer(a.optInt("seconds"), a.optString("label", "Atlas"))
            "add_calendar_event" -> addEvent(a.optString("title"), a.optString("start"),
                a.optInt("duration_minutes", 60), a.optString("location", ""))
            "flashlight" -> flashlight(a.optBoolean("on", true))
            "set_volume" -> setVolume(a.optString("stream", "media"), a.optInt("percent", 50))
            "open_settings" -> openSettings(a.optString("page", "main"))
            "web_search" -> view("https://www.google.com/search?q=" + Uri.encode(a.optString("query")), "Searching the web.")
            "open_url" -> openUrl(a.optString("url"))
            "play_youtube" -> view("https://www.youtube.com/results?search_query=" + Uri.encode(a.optString("query")), "Opening YouTube.")
            "navigate" -> view("google.navigation:q=" + Uri.encode(a.optString("place")), "Starting directions.")
            "create_note" -> createNote(a.optString("title"), a.optString("content"))
            "list_notes" -> listNotes()
            "read_note" -> readNote(a.optString("title"))
            "shutdown_atlas" -> { act.requestShutdown(); msg("Atlas will shut down after this reply.") }
            else -> msg("I don't have a tool called $name.", ok = false)
        }
    } catch (e: Exception) {
        msg("Error in $name: ${e.message ?: e.javaClass.simpleName}", ok = false)
    }

    // ------------------------------------------------------------------ helpers

    private fun msg(text: String, ok: Boolean = true) = JSONObject().put("ok", ok).put("message", text)

    private fun needAllFiles(): JSONObject? {
        if (Environment.isExternalStorageManager()) return null
        act.requestAllFilesAccess()
        return msg("I need storage access first. I opened the settings page: turn ON 'Allow access to manage all files' for Atlas, come back and ask again.", ok = false)
    }

    private fun rel(f: File) = f.absolutePath.removePrefix(root.absolutePath + "/")

    private fun scan(paths: List<String>) {
        if (paths.isEmpty()) return
        MediaScannerConnection.scanFile(ctx, paths.toTypedArray(), null, null)
    }

    private fun uniqueTarget(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "")
        var i = 1
        while (f.exists()) {
            f = File(dir, if (ext.isEmpty()) "$base ($i)" else "$base ($i).$ext")
            i++
        }
        return f
    }

    private fun move(src: File, destDir: File): File? {
        destDir.mkdirs()
        val dst = uniqueTarget(destDir, src.name)
        if (src.renameTo(dst)) return dst
        return try {
            src.copyTo(dst)
            if (src.delete()) dst else { dst.delete(); null }
        } catch (e: Exception) { null }
    }

    private fun toTrash(files: List<File>): Pair<Int, Long> {
        var n = 0
        var bytes = 0L
        val changed = mutableListOf<String>()
        for (f in files) {
            if (!f.exists()) continue
            val len = if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sumOf { it.length() } else f.length()
            val dst = move(f, trashDir)
            if (dst != null) {
                n++; bytes += len
                changed += f.absolutePath; changed += dst.absolutePath
            }
        }
        File(trashDir, ".nomedia").apply { if (!exists()) { trashDir.mkdirs(); createNewFile() } }
        scan(changed)
        return n to bytes
    }

    private data class Media(val file: File, val size: Long)

    private fun queryMedia(uri: Uri, sinceSec: Long = 0): List<Media> {
        val out = mutableListOf<Media>()
        val sel = if (sinceSec > 0) "${MediaStore.MediaColumns.DATE_ADDED} >= ?" else null
        val args = if (sinceSec > 0) arrayOf(sinceSec.toString()) else null
        ctx.contentResolver.query(
            uri, arrayOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.SIZE), sel, args, null
        )?.use { c ->
            while (c.moveToNext()) {
                val path = c.getString(0) ?: continue
                val f = File(path)
                if (path.startsWith(atlasDir.absolutePath)) continue
                if (f.exists()) out += Media(f, c.getLong(1))
            }
        }
        return out
    }

    private fun screenshotDirs() = listOf(
        File(root, "Pictures/Screenshots"), File(root, "DCIM/Screenshots"), File(root, "Screenshots")
    ).filter { it.isDirectory }

    // ------------------------------------------------------------------ status & storage

    private fun deviceStatus(): JSONObject {
        val s = DeviceInfo.snap(ctx)
        return msg(
            "Battery ${s.batteryPct}%${if (s.charging) " (charging)" else ""}, ${s.tempC}°C. " +
                "Storage ${DeviceInfo.size(s.storageUsed)} used of ${DeviceInfo.size(s.storageTotal)} " +
                "(${DeviceInfo.size(s.storageTotal - s.storageUsed)} free). " +
                "RAM ${DeviceInfo.size(s.ramUsed)} of ${DeviceInfo.size(s.ramTotal)} in use."
        )
    }

    private suspend fun storageReport(): JSONObject {
        needAllFiles()?.let { return it }
        act.progress("Scanning storage…")
        return withContext(Dispatchers.IO) {
            val skip = setOf(File(root, "Android").absolutePath, trashDir.absolutePath)
            val folderSizes = mutableMapOf<String, Long>()
            val big = mutableListOf<File>()
            root.walkTopDown()
                .onEnter { it.absolutePath !in skip }
                .filter { it.isFile }
                .forEach { f ->
                    val top = rel(f).substringBefore('/', "(root files)")
                    folderSizes[top] = (folderSizes[top] ?: 0L) + f.length()
                    if (f.length() > 5_000_000) big += f
                }
            lastBigFiles = big.sortedByDescending { it.length() }.take(15)
            val sb = StringBuilder("Biggest folders: ")
            sb.append(folderSizes.entries.sortedByDescending { it.value }.take(8)
                .joinToString(", ") { "${it.key} ${DeviceInfo.size(it.value)}" })
            sb.append(".\nLargest files:\n")
            lastBigFiles.forEachIndexed { i, f -> sb.append("${i + 1}. ${rel(f)} — ${DeviceInfo.size(f.length())}\n") }
            if (lastBigFiles.isEmpty()) sb.append("none over 5 MB.")
            msg(sb.toString().trim())
        }
    }

    private suspend fun deleteFiles(items: JSONArray): JSONObject {
        needAllFiles()?.let { return it }
        val files = mutableListOf<File>()
        for (i in 0 until items.length()) {
            val s = items.optString(i).trim()
            val n = s.toIntOrNull()
            val f = if (n != null && n in 1..lastBigFiles.size) lastBigFiles[n - 1]
            else if (s.startsWith("/")) File(s) else File(root, s)
            if (f.exists() && !f.absolutePath.startsWith(File(root, "Android").absolutePath)) files += f
        }
        if (files.isEmpty()) return msg("I couldn't find those files.", ok = false)
        val total = files.sumOf { it.length() }
        val list = files.take(10).joinToString("\n") { "• ${rel(it)}" } + if (files.size > 10) "\n…and ${files.size - 10} more" else ""
        if (!act.confirm("Move ${files.size} file(s) to Trash?", "$list\n\nTotal ${DeviceInfo.size(total)}. You can restore them from Atlas/Trash."))
            return msg("Cancelled by user.", ok = false)
        val (n, bytes) = withContext(Dispatchers.IO) { toTrash(files) }
        return msg("Moved $n file(s) (${DeviceInfo.size(bytes)}) to Atlas/Trash. Say 'empty trash' to free the space.")
    }

    private suspend fun emptyTrash(): JSONObject {
        needAllFiles()?.let { return it }
        val items = trashDir.listFiles()?.filter { it.name != ".nomedia" } ?: emptyList()
        if (items.isEmpty()) return msg("Trash is already empty.")
        val total = items.sumOf { f -> if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sumOf { it.length() } else f.length() }
        if (!act.confirm("Empty Trash?", "Permanently delete ${items.size} item(s), ${DeviceInfo.size(total)}. This can't be undone."))
            return msg("Cancelled by user.", ok = false)
        withContext(Dispatchers.IO) { items.forEach { it.deleteRecursively() } }
        return msg("Trash emptied. Freed ${DeviceInfo.size(total)}.")
    }

    private suspend fun cleanJunk(): JSONObject {
        needAllFiles()?.let { return it }
        act.progress("Looking for junk…")
        val (thumbs, empties) = withContext(Dispatchers.IO) {
            val t = listOf(File(root, "DCIM/.thumbnails"), File(root, "Pictures/.thumbnails"))
                .filter { it.isDirectory }
            val android = File(root, "Android").absolutePath
            val e = root.walkBottomUp()
                .onEnter { it.absolutePath != android && !it.absolutePath.startsWith(atlasDir.absolutePath) }
                .filter { it.isDirectory && it != root && it.absolutePath != android && (it.list()?.isEmpty() == true) }
                .toList()
            t to e
        }
        val thumbSize = thumbs.sumOf { d -> d.walkTopDown().filter { it.isFile }.sumOf { it.length() } }
        if (thumbSize == 0L && empties.isEmpty()) return msg("Your phone is already clean — no junk found.")
        if (!act.confirm("Clean junk?", "Thumbnail cache: ${DeviceInfo.size(thumbSize)}\nEmpty folders: ${empties.size}"))
            return msg("Cancelled by user.", ok = false)
        withContext(Dispatchers.IO) {
            thumbs.forEach { d -> d.listFiles()?.forEach { it.deleteRecursively() } }
            empties.forEach { it.delete() }
        }
        return msg("Cleaned ${DeviceInfo.size(thumbSize)} of thumbnails and ${empties.size} empty folders.")
    }

    // ------------------------------------------------------------------ backups

    private suspend fun backupContacts(): JSONObject {
        if (!act.ensurePermission(Manifest.permission.READ_CONTACTS))
            return msg("I need Contacts permission to back them up.", ok = false)
        needAllFiles()?.let { return it }
        act.progress("Backing up contacts…")
        return withContext(Dispatchers.IO) {
            backupDir.mkdirs()
            val out = File(backupDir, "Contacts_$stamp.vcf")
            var count = 0
            val cr = ctx.contentResolver
            FileOutputStream(out).use { os ->
                cr.query(ContactsContract.Contacts.CONTENT_URI, arrayOf(ContactsContract.Contacts.LOOKUP_KEY), null, null, null)
                    ?.use { c ->
                        while (c.moveToNext()) {
                            val key = c.getString(0) ?: continue
                            val uri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_VCARD_URI, key)
                            try {
                                cr.openAssetFileDescriptor(uri, "r")?.use { fd ->
                                    fd.createInputStream().use { it.copyTo(os) }
                                    count++
                                }
                            } catch (_: Exception) { }
                        }
                    }
            }
            if (count == 0) { out.delete(); return@withContext msg("No contacts found to back up.", ok = false) }
            scan(listOf(out.absolutePath))
            msg("Backed up $count contacts to ${rel(out)} (${DeviceInfo.size(out.length())}). Want me to send it to Google Drive?")
                .put("path", out.absolutePath)
        }
    }

    private fun latestBackup(prefix: String? = null): File? =
        backupDir.listFiles()?.filter { it.isFile && (prefix == null || it.name.startsWith(prefix)) }
            ?.maxByOrNull { it.lastModified() }

    private fun restoreContacts(): JSONObject {
        needAllFiles()?.let { return it }
        val f = latestBackup("Contacts_") ?: return msg("No contacts backup found yet.", ok = false)
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "text/x-vcard")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return try {
            act.startActivity(i); msg("Opening ${f.name} in your contacts app — confirm the import there.")
        } catch (e: ActivityNotFoundException) {
            msg("No app on this phone can import .vcf files.", ok = false)
        }
    }

    private suspend fun backupPhotos(days: Int, videos: Boolean): JSONObject {
        needAllFiles()?.let { return it }
        act.progress("Finding photos…")
        return withContext(Dispatchers.IO) {
            val since = if (days > 0) System.currentTimeMillis() / 1000 - days * 86400L else 0L
            val media = queryMedia(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, since).toMutableList()
            if (videos) media += queryMedia(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, since)
            if (media.isEmpty()) return@withContext msg("No photos found for that period.", ok = false)
            val total = media.sumOf { it.size }
            val free = root.usableSpace
            if (total > free - 200_000_000) {
                return@withContext msg(
                    "Not enough space: the backup needs ${DeviceInfo.size(total)} but only ${DeviceInfo.size(free)} is free. " +
                        "Try a shorter period (e.g. last 30 days) or free some space.", ok = false)
            }
            backupDir.mkdirs()
            val out = File(backupDir, "Photos_$stamp.zip")
            val used = HashSet<String>()
            ZipOutputStream(FileOutputStream(out).buffered()).use { zos ->
                zos.setLevel(Deflater.NO_COMPRESSION) // photos are already compressed – keep it fast
                media.forEachIndexed { i, m ->
                    var entry = "${m.file.parentFile?.name ?: "Photos"}/${m.file.name}"
                    var k = 1
                    while (!used.add(entry)) { entry = "${m.file.parentFile?.name}/${k++}_${m.file.name}" }
                    try {
                        zos.putNextEntry(ZipEntry(entry).apply { time = m.file.lastModified() })
                        FileInputStream(m.file).use { it.copyTo(zos, 256 * 1024) }
                        zos.closeEntry()
                    } catch (_: Exception) { }
                    if (i % 20 == 0) act.progress("Backing up photos… ${i + 1}/${media.size}")
                }
            }
            scan(listOf(out.absolutePath))
            msg("Backed up ${media.size} ${if (videos) "photos/videos" else "photos"} into ${rel(out)} (${DeviceInfo.size(out.length())}). Say 'send it to Google Drive' to keep it safe online.")
                .put("path", out.absolutePath)
        }
    }

    private fun shareFile(path: String, target: String): JSONObject {
        needAllFiles()?.let { return it }
        val f = if (path.isBlank() || path == "latest_backup") latestBackup()
        else if (path.startsWith("/")) File(path) else File(root, path)
        if (f == null || !f.exists()) return msg("I couldn't find that file. Make a backup first.", ok = false)
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        val mime = when (f.extension.lowercase()) {
            "vcf" -> "text/x-vcard"; "zip" -> "application/zip"; "txt" -> "text/plain"
            "jpg", "jpeg", "png" -> "image/*"; "mp4" -> "video/*"; else -> "*/*"
        }
        val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val pkg = when (target) { "drive" -> "com.google.android.apps.docs"; "whatsapp" -> "com.whatsapp"; else -> null }
        if (pkg != null) {
            try {
                act.startActivity(Intent(send).setPackage(pkg))
                return msg("Opening ${if (target == "drive") "Google Drive" else "WhatsApp"} to upload ${f.name} — tap Save/Send there.")
            } catch (_: ActivityNotFoundException) { }
        }
        act.startActivity(Intent.createChooser(send, "Send ${f.name}"))
        return msg("Choose where to send ${f.name}.")
    }

    private fun listBackups(): JSONObject {
        needAllFiles()?.let { return it }
        val files = backupDir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: emptyList()
        if (files.isEmpty()) return msg("No backups yet.")
        return msg("Backups in Atlas/Backups:\n" + files.take(20).joinToString("\n") { "• ${it.name} — ${DeviceInfo.size(it.length())}" })
    }

    // ------------------------------------------------------------------ photos

    private val dateInName = Regex("(20\\d{2})[-_]?(\\d{2})[-_]?(\\d{2})")
    private val imageExt = setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "dng", "mp4", "mov", "3gp", "mkv")

    private fun photoDate(f: File): Calendar {
        val cal = Calendar.getInstance()
        val m = dateInName.find(f.name)
        val y = m?.groupValues?.get(1)?.toIntOrNull()
        val mo = m?.groupValues?.get(2)?.toIntOrNull()
        if (y != null && mo != null && mo in 1..12) cal.set(y, mo - 1, 1) else cal.timeInMillis = f.lastModified()
        return cal
    }

    private suspend fun organizePhotos(source: String): JSONObject {
        needAllFiles()?.let { return it }
        val sources: List<Pair<String, File>> = when (source) {
            "camera" -> listOf("Camera" to File(root, "DCIM/Camera"))
            "screenshots" -> screenshotDirs().map { "Screenshots" to it }
            "downloads" -> listOf("Downloads" to File(root, "Download"))
            else -> listOf("Camera" to File(root, "DCIM/Camera"), "Downloads" to File(root, "Download")) +
                screenshotDirs().map { "Screenshots" to it }
        }
        val todo = withContext(Dispatchers.IO) {
            sources.flatMap { (label, dir) ->
                (dir.listFiles() ?: emptyArray()).filter { it.isFile && it.extension.lowercase() in imageExt }
                    .map { label to it }
            }
        }
        if (todo.isEmpty()) return msg("Nothing to organize in $source — it's already tidy.")
        val dest = File(root, "Pictures/Atlas")
        if (!act.confirm(
                "Organize ${todo.size} photos/videos?",
                "They will be moved into Pictures/Atlas/<Source>/<Year>/<Month> folders.\n\n" +
                    "Note: if you use Google Photos backup, turn on backup for the 'Atlas' folders too."
            )) return msg("Cancelled by user.", ok = false)
        val monthFmt = SimpleDateFormat("MM-MMMM", Locale.ENGLISH)
        val moved = withContext(Dispatchers.IO) {
            var n = 0
            val changed = mutableListOf<String>()
            todo.forEachIndexed { i, (label, f) ->
                val cal = photoDate(f)
                val dir = File(dest, "$label/${cal.get(Calendar.YEAR)}/${monthFmt.format(cal.time)}")
                val dst = move(f, dir)
                if (dst != null) { n++; changed += f.absolutePath; changed += dst.absolutePath }
                if (i % 25 == 0) act.progress("Organizing… ${i + 1}/${todo.size}")
            }
            scan(changed)
            n
        }
        return msg("Organized $moved files into Pictures/Atlas by year and month.")
    }

    private suspend fun findDuplicates(): JSONObject {
        needAllFiles()?.let { return it }
        act.progress("Looking for duplicates…")
        return withContext(Dispatchers.IO) {
            val all = queryMedia(MediaStore.Images.Media.EXTERNAL_CONTENT_URI) +
                queryMedia(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            val bySize = all.filter { it.size > 0 }.groupBy { it.size }.values.filter { it.size > 1 }
            val dupes = mutableListOf<File>()
            var checked = 0
            for (group in bySize) {
                val byHash = group.groupBy { md5(it.file) }
                for ((h, same) in byHash) {
                    if (h.isEmpty() || same.size < 2) continue
                    // keep the oldest copy, mark the rest
                    val keep = same.minByOrNull { it.file.lastModified() }!!
                    dupes += same.filter { it !== keep }.map { it.file }
                }
                checked++
                if (checked % 20 == 0) act.progress("Comparing files… $checked/${bySize.size}")
            }
            pendingDuplicates = dupes
            if (dupes.isEmpty()) return@withContext msg("No duplicate photos or videos found. 👌")
            val wasted = dupes.sumOf { it.length() }
            msg("Found ${dupes.size} duplicate files wasting ${DeviceInfo.size(wasted)}. Examples: " +
                dupes.take(5).joinToString(", ") { rel(it) } + ". Say 'delete duplicates' to clean them.")
        }
    }

    private fun md5(f: File): String = try {
        val md = MessageDigest.getInstance("MD5")
        FileInputStream(f).use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) { val r = ins.read(buf); if (r <= 0) break; md.update(buf, 0, r) }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    } catch (e: Exception) { "" }

    private suspend fun deleteDuplicates(): JSONObject {
        needAllFiles()?.let { return it }
        if (pendingDuplicates.isEmpty()) return msg("Run 'find duplicates' first.", ok = false)
        val total = pendingDuplicates.sumOf { it.length() }
        if (!act.confirm("Remove ${pendingDuplicates.size} duplicates?",
                "One copy of each photo is kept. Extra copies (${DeviceInfo.size(total)}) go to Atlas/Trash."))
            return msg("Cancelled by user.", ok = false)
        val (n, bytes) = withContext(Dispatchers.IO) { toTrash(pendingDuplicates) }
        pendingDuplicates = emptyList()
        return msg("Moved $n duplicates (${DeviceInfo.size(bytes)}) to Atlas/Trash. Say 'empty trash' to free the space.")
    }

    private suspend fun cleanScreenshots(days: Int): JSONObject {
        needAllFiles()?.let { return it }
        val cutoff = System.currentTimeMillis() - days.coerceAtLeast(0) * 86_400_000L
        val old = screenshotDirs().flatMap { d -> (d.listFiles() ?: emptyArray()).filter { it.isFile && it.lastModified() < cutoff } }
        if (old.isEmpty()) return msg("No screenshots older than $days days.")
        val total = old.sumOf { it.length() }
        if (!act.confirm("Remove ${old.size} old screenshots?", "Older than $days days, ${DeviceInfo.size(total)}. They go to Atlas/Trash first."))
            return msg("Cancelled by user.", ok = false)
        val (n, bytes) = withContext(Dispatchers.IO) { toTrash(old) }
        return msg("Moved $n screenshots (${DeviceInfo.size(bytes)}) to Atlas/Trash.")
    }

    // ------------------------------------------------------------------ apps

    private fun hasUsageAccess(): Boolean {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName) ==
            AppOpsManager.MODE_ALLOWED
    }

    private fun label(pkg: String): String = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) { pkg }

    private fun appUsage(days: Int): JSONObject {
        if (!hasUsageAccess()) {
            openSettings("usage_access")
            return msg("I need 'Usage access' to see screen time. I opened the page — turn it ON for Atlas and ask again.", ok = false)
        }
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
            add(Calendar.DAY_OF_YEAR, -(days.coerceAtLeast(1) - 1))
        }
        val stats = usm.queryAndAggregateUsageStats(cal.timeInMillis, System.currentTimeMillis())
        val top = stats.values.filter { it.totalTimeInForeground > 60_000 && it.packageName != ctx.packageName }
            .sortedByDescending { it.totalTimeInForeground }.take(10)
        if (top.isEmpty()) return msg("No app usage recorded yet for that period.")
        val total = top.sumOf { it.totalTimeInForeground }
        fun hm(ms: Long) = "${ms / 3_600_000}h ${(ms / 60_000) % 60}m"
        return msg("Screen time (${if (days <= 1) "today" else "last $days days"}), top apps: " +
            top.joinToString(", ") { "${label(it.packageName)} ${hm(it.totalTimeInForeground)}" } +
            ". Total for these: ${hm(total)}.")
    }

    private fun launchables(): List<Pair<String, String>> {
        val pm = ctx.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(i, 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }

    private fun findApp(name: String): Pair<String, String>? {
        val q = name.lowercase().trim()
        val apps = launchables()
        return apps.firstOrNull { it.first.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase().startsWith(q) }
            ?: apps.firstOrNull { it.first.lowercase().contains(q) }
            ?: apps.firstOrNull { q.contains(it.first.lowercase()) && it.first.length > 2 }
    }

    private fun listApps(): JSONObject {
        val apps = launchables().filter { it.second != ctx.packageName }
        return msg("${apps.size} apps: " + apps.joinToString(", ") { it.first })
    }

    private fun openApp(name: String): JSONObject {
        val app = findApp(name) ?: return msg("I couldn't find an app called '$name'.", ok = false)
        val i = ctx.packageManager.getLaunchIntentForPackage(app.second)
            ?: return msg("${app.first} can't be opened directly.", ok = false)
        act.startActivity(i)
        return msg("Opening ${app.first}.")
    }

    private fun uninstallApp(name: String): JSONObject {
        val app = findApp(name) ?: return msg("I couldn't find an app called '$name'.", ok = false)
        act.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.second}")))
        return msg("Android will ask you to confirm uninstalling ${app.first}.")
    }

    // ------------------------------------------------------------------ people

    private suspend fun lookup(name: String): List<Pair<String, String>> {
        if (!act.ensurePermission(Manifest.permission.READ_CONTACTS)) return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        val uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(name))
        ctx.contentResolver.query(
            uri, arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null
        )?.use { c -> while (c.moveToNext()) out += (c.getString(0) ?: "") to (c.getString(1) ?: "") }
        return out.distinctBy { it.second.filter { ch -> ch.isDigit() } }
    }

    /** Returns (display name, number) for a name or a raw number. */
    private suspend fun resolve(to: String): Pair<String, String>? {
        val digits = to.filter { it.isDigit() || it == '+' }
        if (digits.count { it.isDigit() } >= 5 && to.none { it.isLetter() }) return Pair(to, digits)
        return lookup(to).firstOrNull()
    }

    private suspend fun findContact(name: String): JSONObject {
        val r = lookup(name)
        if (r.isEmpty()) return msg("No contact matching '$name'.", ok = false)
        return msg(r.take(8).joinToString("; ") { "${it.first}: ${it.second}" })
    }

    private suspend fun call(to: String): JSONObject {
        val (who, num) = resolve(to) ?: return msg("I couldn't find '$to' in your contacts.", ok = false)
        if (!act.confirm("Call $who?", num)) return msg("Cancelled by user.", ok = false)
        val direct = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED ||
            act.ensurePermission(Manifest.permission.CALL_PHONE)
        act.startActivity(Intent(if (direct) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(num))))
        return msg("Calling $who.")
    }

    private fun intl(num: String): String {
        var d = num.filter { it.isDigit() || it == '+' }
        if (d.startsWith("+")) return d.drop(1)
        if (d.startsWith("00")) return d.drop(2)
        if (d.startsWith("0")) d = act.countryCode() + d.drop(1)
        return d
    }

    private suspend fun sendWhatsapp(to: String, message: String): JSONObject {
        val (who, num) = resolve(to) ?: return msg("I couldn't find '$to' in your contacts.", ok = false)
        val url = "https://wa.me/${intl(num)}?text=" + Uri.encode(message)
        return try {
            act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            msg("WhatsApp is open with your message to $who — tap send.")
        } catch (e: ActivityNotFoundException) { msg("WhatsApp isn't installed.", ok = false) }
    }

    private suspend fun sendSms(to: String, message: String): JSONObject {
        val (who, num) = resolve(to) ?: return msg("I couldn't find '$to' in your contacts.", ok = false)
        act.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(num))).putExtra("sms_body", message))
        return msg("Message to $who is ready — tap send.")
    }

    // ------------------------------------------------------------------ time

    private fun setAlarm(h: Int, m: Int, label: String): JSONObject {
        val i = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, m)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        act.startActivity(i)
        return msg(String.format(Locale.US, "Alarm set for %02d:%02d.", h, m))
    }

    private fun setTimer(sec: Int, label: String): JSONObject {
        val i = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, sec).putExtra(AlarmClock.EXTRA_MESSAGE, label)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        act.startActivity(i)
        return msg("Timer started for ${sec / 60} min ${sec % 60} s.")
    }

    private fun addEvent(title: String, start: String, minutes: Int, location: String): JSONObject {
        val t = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).parse(start)
            ?: return msg("I couldn't understand the time '$start'.", ok = false)
        val i = Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, t.time)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, t.time + minutes.coerceAtLeast(5) * 60_000L)
        if (location.isNotBlank()) i.putExtra(CalendarContract.Events.EVENT_LOCATION, location)
        act.startActivity(i)
        return msg("Calendar is open with '$title' filled in — tap Save.")
    }

    // ------------------------------------------------------------------ hardware

    private fun flashlight(on: Boolean): JSONObject {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return msg("This phone has no flashlight.", ok = false)
        cm.setTorchMode(id, on)
        return msg(if (on) "Flashlight on." else "Flashlight off.")
    }

    private fun setVolume(stream: String, pct: Int): JSONObject {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val s = when (stream) {
            "ring" -> AudioManager.STREAM_RING; "alarm" -> AudioManager.STREAM_ALARM
            "notification" -> AudioManager.STREAM_NOTIFICATION; else -> AudioManager.STREAM_MUSIC
        }
        val max = am.getStreamMaxVolume(s)
        return try {
            am.setStreamVolume(s, (max * pct.coerceIn(0, 100) / 100f).toInt(), AudioManager.FLAG_SHOW_UI)
            msg("${stream.replaceFirstChar { it.uppercase() }} volume set to $pct%.")
        } catch (e: SecurityException) {
            msg("Android blocked that (Do Not Disturb is probably on).", ok = false)
        }
    }

    fun openSettings(page: String): JSONObject {
        val i = when (page) {
            "wifi" -> Intent(Settings.Panel.ACTION_WIFI)
            "internet" -> Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            "volume" -> Intent(Settings.Panel.ACTION_VOLUME)
            "nfc" -> Intent(Settings.Panel.ACTION_NFC)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "battery" -> Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "apps" -> Intent(Settings.ACTION_APPLICATION_SETTINGS)
            "storage" -> Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
            "airplane" -> Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)
            "default_apps" -> Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
            "usage_access" -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            "all_files_access" -> Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}"))
            else -> Intent(Settings.ACTION_SETTINGS)
        }
        return try {
            act.startActivity(i); msg("Opened $page settings.")
        } catch (e: ActivityNotFoundException) {
            act.startActivity(Intent(Settings.ACTION_SETTINGS)); msg("Opened Settings.")
        }
    }

    private fun view(url: String, text: String): JSONObject = try {
        act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))); msg(text)
    } catch (e: ActivityNotFoundException) { msg("No app can open that.", ok = false) }

    private fun openUrl(url: String): JSONObject {
        val u = if (url.startsWith("http")) url else "https://$url"
        return view(u, "Opening $u")
    }

    // ------------------------------------------------------------------ notes

    private fun safeName(t: String) = t.replace(Regex("[^A-Za-z0-9 _.-]"), "").trim().ifEmpty { "Note_$stamp" }

    private fun createNote(title: String, content: String): JSONObject {
        needAllFiles()?.let { return it }
        notesDir.mkdirs()
        val name = safeName(title).let { if (it.contains('.')) it else "$it.txt" }
        val f = uniqueTarget(notesDir, name)
        f.writeText(content)
        scan(listOf(f.absolutePath))
        return msg("Saved ${rel(f)}.").put("path", f.absolutePath)
    }

    private fun listNotes(): JSONObject {
        needAllFiles()?.let { return it }
        val files = notesDir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
        if (files.isEmpty()) return msg("No notes yet.")
        return msg("Notes: " + files.joinToString(", ") { it.name })
    }

    private fun readNote(title: String): JSONObject {
        needAllFiles()?.let { return it }
        val q = title.lowercase()
        val f = notesDir.listFiles()?.firstOrNull { it.name.lowercase().contains(q) }
            ?: return msg("No note matching '$title'.", ok = false)
        return msg(f.readText().take(4000))
    }
}
