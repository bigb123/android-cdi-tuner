package com.tuner.cdituner

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent storage for CDI timing maps.
 *
 * Maps are saved as human-readable JSON files in a public folder:
 *
 *   /storage/emulated/0/Documents/CDI Timing Maps/<name>.json
 *
 * The folder is public so the files:
 *   - survive app uninstall / reinstall
 *   - are visible in any file manager, on a PC via USB, etc.
 *   - can be shared, backed up or edited by the user
 *
 * On Android 10+ (API 29+) files are written via [MediaStore.Files] (scoped
 * storage, no permission required). On Android 9 (API 28) we fall back to
 * direct [File] access, which needs WRITE_EXTERNAL_STORAGE / READ_EXTERNAL_STORAGE.
 */
object TimingMapStorage {

  /** Folder (relative to /storage/emulated/0) where maps live. */
  const val CATALOG_DIR_NAME = "CDI Timing Maps"
  private const val RELATIVE_DIR = "Documents/$CATALOG_DIR_NAME"

  /** Current JSON file format version. Bump when breaking format changes occur. */
  const val FORMAT_VERSION = 1

  /** File extension (lowercased, with the leading dot). */
  const val FILE_EXTENSION = ".json"

  /** Special name used when auto-saving the map we just read from the CDI. */
  const val AUTO_SAVE_NAME = "Last read from CDI"

  private val timestampFormat: SimpleDateFormat
    get() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)

  // ---------------------------------------------------------------------------
  // Public data model
  // ---------------------------------------------------------------------------

  /**
   * A saved timing map, fully loaded from disk.
   */
  data class SavedTimingMap(
    val version: Int,
    val name: String,
    val savedAt: String,
    val notes: String,
    val points: List<TimingPoint>
  )

  /**
   * Metadata for a map listed in the catalog (without loading all points).
   * Points are still included so the catalog can render a preview sparkline
   * cheaply — each map is tiny (16 points).
   */
  data class SavedMapMeta(
    val name: String,
    val savedAt: String,
    val notes: String,
    val points: List<TimingPoint>,
    /** Storage descriptor that can be re-used for update/delete. */
    val location: MapLocation
  )

  /**
   * Opaque descriptor of where a saved map lives on disk.
   * Two flavours:
   *   - [MediaStoreLocation] for Android 10+ (carries a content:// Uri).
   *   - [LegacyFileLocation] for Android 9 (carries a java.io.File).
   */
  sealed class MapLocation {
    data class MediaStoreLocation(val uri: Uri) : MapLocation()
    data class LegacyFileLocation(val file: File) : MapLocation()
  }

  // ---------------------------------------------------------------------------
  // Serialization
  // ---------------------------------------------------------------------------

  /**
   * Convert a list of [TimingPoint]s to a pretty-printed JSON string.
   */
  fun serialize(name: String, notes: String, points: List<TimingPoint>): String {
    val json = JSONObject()
    json.put("version", FORMAT_VERSION)
    json.put("name", name)
    json.put("savedAt", timestampFormat.format(Date()))
    json.put("notes", notes)

    val arr = JSONArray()
    for (p in points) {
      val o = JSONObject()
      o.put("rpm", p.rpm)
      o.put("timingRaw", p.timingRaw)
      arr.put(o)
    }
    json.put("points", arr)

    return json.toString(2)
  }

  /**
   * Parse JSON produced by [serialize]. Throws on malformed input.
   */
  fun deserialize(jsonText: String): SavedTimingMap {
    val json = JSONObject(jsonText)
    val arr = json.getJSONArray("points")
    val points = ArrayList<TimingPoint>(arr.length())
    for (i in 0 until arr.length()) {
      val o = arr.getJSONObject(i)
      points.add(TimingPoint(rpm = o.getInt("rpm"), timingRaw = o.getInt("timingRaw")))
    }
    return SavedTimingMap(
      version = json.optInt("version", FORMAT_VERSION),
      name = json.optString("name", ""),
      savedAt = json.optString("savedAt", ""),
      notes = json.optString("notes", ""),
      points = points
    )
  }

  // ---------------------------------------------------------------------------
  // Public I/O (all suspend, run on Dispatchers.IO)
  // ---------------------------------------------------------------------------

  /**
   * Save (or silently overwrite) a map named [name].
   * @return the [MapLocation] where it was written, or null on failure.
   */
  suspend fun save(
    context: Context,
    name: String,
    notes: String,
    points: List<TimingPoint>
  ): MapLocation? = withContext(Dispatchers.IO) {
    val sanitized = sanitizeName(name)
    if (sanitized.isBlank()) return@withContext null
    val jsonText = serialize(sanitized, notes, points)
    val fileName = sanitized + FILE_EXTENSION

    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        saveViaMediaStore(context, fileName, jsonText)
      } else {
        saveViaLegacyFile(fileName, jsonText)
      }
    } catch (t: Throwable) {
      null
    }
  }

  /**
   * List every map in the catalog folder.
   * Returns an empty list if the folder doesn't exist yet or if listing fails.
   */
  suspend fun listMaps(context: Context): List<SavedMapMeta> = withContext(Dispatchers.IO) {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        listViaMediaStore(context)
      } else {
        listViaLegacyFile()
      }
    } catch (t: Throwable) {
      emptyList()
    }
  }

  /**
   * Fully load the map at [location].
   */
  suspend fun load(context: Context, location: MapLocation): SavedTimingMap? =
    withContext(Dispatchers.IO) {
      try {
        val text = when (location) {
          is MapLocation.MediaStoreLocation ->
            context.contentResolver.openInputStream(location.uri)?.bufferedReader()?.use { it.readText() }
          is MapLocation.LegacyFileLocation -> location.file.readText()
        } ?: return@withContext null
        deserialize(text)
      } catch (t: Throwable) {
        null
      }
    }

  /**
   * Delete the map at [location]. Returns true on success.
   */
  suspend fun delete(context: Context, location: MapLocation): Boolean =
    withContext(Dispatchers.IO) {
      try {
        when (location) {
          is MapLocation.MediaStoreLocation ->
            context.contentResolver.delete(location.uri, null, null) > 0
          is MapLocation.LegacyFileLocation -> location.file.delete()
        }
      } catch (t: Throwable) {
        false
      }
    }

  /**
   * Check whether a map with [name] already exists.
   */
  suspend fun exists(context: Context, name: String): Boolean =
    listMaps(context).any { it.name.equals(sanitizeName(name), ignoreCase = true) }

  /**
   * Rename the file corresponding to [location] to [newName].
   * Returns true on success. If a file with [newName] already exists, it will
   * be overwritten (consistent with our silent-overwrite policy).
   */
  suspend fun rename(
    context: Context,
    location: MapLocation,
    newName: String
  ): Boolean = withContext(Dispatchers.IO) {
    val sanitized = sanitizeName(newName)
    if (sanitized.isBlank()) return@withContext false
    val loaded = load(context, location) ?: return@withContext false
    val savedAt = save(context, sanitized, loaded.notes, loaded.points) ?: return@withContext false
    // If rename produced a new file path, remove the old one
    if (!sameLocation(location, savedAt)) {
      delete(context, location)
    }
    true
  }

  // ---------------------------------------------------------------------------
  // Filename sanitization
  // ---------------------------------------------------------------------------

  /**
   * Strip characters that are illegal in filenames on common filesystems, and
   * also strip a trailing `.json` in case the user typed it themselves.
   */
  fun sanitizeName(name: String): String {
    var s = name.trim()
    if (s.endsWith(FILE_EXTENSION, ignoreCase = true)) {
      s = s.dropLast(FILE_EXTENSION.length)
    }
    // Replace characters illegal on FAT/NTFS/exFAT.
    val illegal = Regex("""[\\/:*?"<>|\x00-\x1F]""")
    s = s.replace(illegal, "_").trim().trim('.')
    // Keep it reasonable length.
    if (s.length > 80) s = s.substring(0, 80)
    return s
  }

  // ---------------------------------------------------------------------------
  // MediaStore path (Android 10+)
  // ---------------------------------------------------------------------------

  private fun saveViaMediaStore(
    context: Context,
    fileName: String,
    jsonText: String
  ): MapLocation {
    val resolver = context.contentResolver
    val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    // Silently overwrite: if a row with the same display name + relative path
    // already exists, reuse its Uri.
    val existing = queryMediaStoreUri(context, fileName)
    val targetUri: Uri = if (existing != null) {
      // Truncate before rewriting.
      resolver.openOutputStream(existing, "wt")?.use { it.write(jsonText.toByteArray()) }
      existing
    } else {
      val values = ContentValues().apply {
        put(MediaStore.Files.FileColumns.DISPLAY_NAME, fileName)
        put(MediaStore.Files.FileColumns.MIME_TYPE, "application/json")
        put(MediaStore.Files.FileColumns.RELATIVE_PATH, RELATIVE_DIR)
      }
      val uri = resolver.insert(collection, values)
        ?: error("MediaStore.insert returned null for $fileName")
      resolver.openOutputStream(uri, "wt")?.use { it.write(jsonText.toByteArray()) }
        ?: error("Cannot open OutputStream for $uri")
      uri
    }
    return MapLocation.MediaStoreLocation(targetUri)
  }

  private fun queryMediaStoreUri(context: Context, fileName: String): Uri? {
    val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val projection = arrayOf(MediaStore.Files.FileColumns._ID)
    val selection =
      "${MediaStore.Files.FileColumns.RELATIVE_PATH} LIKE ? AND " +
      "${MediaStore.Files.FileColumns.DISPLAY_NAME} = ?"
    // RELATIVE_PATH values stored by MediaStore always end with "/"
    val args = arrayOf("$RELATIVE_DIR/%", fileName)
    context.contentResolver.query(collection, projection, selection, args, null)?.use { c ->
      if (c.moveToFirst()) {
        val id = c.getLong(0)
        return Uri.withAppendedPath(collection, id.toString())
      }
    }
    return null
  }

  private fun listViaMediaStore(context: Context): List<SavedMapMeta> {
    val out = ArrayList<SavedMapMeta>()
    val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val projection = arrayOf(
      MediaStore.Files.FileColumns._ID,
      MediaStore.Files.FileColumns.DISPLAY_NAME
    )
    val selection =
      "${MediaStore.Files.FileColumns.RELATIVE_PATH} LIKE ? AND " +
      "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?"
    val args = arrayOf("$RELATIVE_DIR/%", "%$FILE_EXTENSION")
    val sort = "${MediaStore.Files.FileColumns.DISPLAY_NAME} ASC"

    context.contentResolver.query(collection, projection, selection, args, sort)?.use { c ->
      while (c.moveToNext()) {
        val id = c.getLong(0)
        val displayName = c.getString(1) ?: continue
        val uri = Uri.withAppendedPath(collection, id.toString())
        val text = try {
          context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        } catch (t: Throwable) {
          null
        } ?: continue
        val parsed = try { deserialize(text) } catch (t: Throwable) { continue }
        out.add(
          SavedMapMeta(
            name = parsed.name.ifBlank { displayName.removeSuffix(FILE_EXTENSION) },
            savedAt = parsed.savedAt,
            notes = parsed.notes,
            points = parsed.points,
            location = MapLocation.MediaStoreLocation(uri)
          )
        )
      }
    }
    return out
  }

  // ---------------------------------------------------------------------------
  // Legacy File path (Android 9)
  // ---------------------------------------------------------------------------

  @Suppress("DEPRECATION")
  private fun catalogDirLegacy(): File {
    val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
    val dir = File(docs, CATALOG_DIR_NAME)
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun saveViaLegacyFile(fileName: String, jsonText: String): MapLocation {
    val file = File(catalogDirLegacy(), fileName)
    file.writeText(jsonText)
    return MapLocation.LegacyFileLocation(file)
  }

  private fun listViaLegacyFile(): List<SavedMapMeta> {
    val dir = catalogDirLegacy()
    val files = dir.listFiles { f -> f.isFile && f.name.endsWith(FILE_EXTENSION, ignoreCase = true) }
      ?: return emptyList()
    return files.sortedBy { it.name.lowercase(Locale.US) }.mapNotNull { file ->
      val text = try { file.readText() } catch (t: Throwable) { return@mapNotNull null }
      val parsed = try { deserialize(text) } catch (t: Throwable) { return@mapNotNull null }
      SavedMapMeta(
        name = parsed.name.ifBlank { file.nameWithoutExtension },
        savedAt = parsed.savedAt,
        notes = parsed.notes,
        points = parsed.points,
        location = MapLocation.LegacyFileLocation(file)
      )
    }
  }

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private fun sameLocation(a: MapLocation, b: MapLocation): Boolean = when {
    a is MapLocation.MediaStoreLocation && b is MapLocation.MediaStoreLocation -> a.uri == b.uri
    a is MapLocation.LegacyFileLocation && b is MapLocation.LegacyFileLocation ->
      a.file.absolutePath == b.file.absolutePath
    else -> false
  }
}
