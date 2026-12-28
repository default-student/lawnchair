package app.lawnchair.backup

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.util.Log
import android.util.Xml
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import app.lawnchair.util.PrivateSpaceUtils
import com.android.launcher3.pm.UserCache
import com.android.launcher3.util.PrivateProfileTracker
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import org.json.JSONException
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser

/**
 * Fork: keeps a locked private space out of the settings files of a backup.
 *
 * [LawnchairBackup] already drops the private rows of the layout database, but the settings name
 * the same apps again: custom labels (which for project shortcuts are the project titles), icon
 * overrides, hidden apps, per-app gestures and drawer folders are all stored against a
 * `package/class#userId` key. This class removes every entry that carries the private profile's
 * user id.
 *
 * It is deliberately independent of what the settings are called. It looks for the key format, not
 * for particular preferences or tables, so settings that upstream adds later are covered without
 * a change here, and [LawnchairBackup] only needs the single call to [open].
 */
object PrivateSpaceBackupScrubber {

    private const val TAG = "PrivateSpaceBackupScrub"
    private const val SQLITE_MAGIC = "SQLite format 3\u0000"

    /**
     * Opens [file] for writing into a backup. Returns the file as it is unless a private space
     * exists and is locked; then the returned stream is a copy without the private entries.
     *
     * Throws rather than falling back to the unscrubbed file: failing to strip is exactly the case
     * where leaking would be silent.
     */
    suspend fun open(context: Context, file: File): InputStream {
        val matcher = lockedPrivateSpaceMatcher(context) ?: return file.inputStream()
        val scrubbed = when {
            file.name.endsWith(".xml") -> scrubSharedPreferences(file, matcher)
            file.name.endsWith(".preferences_pb") -> scrubDataStore(context, file, matcher)
            isSqliteDatabase(file) -> scrubDatabase(context, file, matcher)
            else -> return file.inputStream()
        }
        return ByteArrayInputStream(scrubbed)
    }

    /**
     * The picture of the home screen to store in a backup.
     *
     * With "Allow on home screen" the icons of a locked private space stay on the home screen,
     * greyed out, and the picture shows their names and icons. An empty picture of the same size is
     * stored instead; the layout it would have shown is not in such a backup either.
     */
    fun preview(context: Context, screenshot: Bitmap): Bitmap {
        val showsPrivateIcons = PrivateSpaceUtils.isPrivateSpaceLocked(context) &&
            PrivateSpaceUtils.isPinningAllowed(context)
        if (!showsPrivateIcons) return screenshot
        return Bitmap.createBitmap(screenshot.width, screenshot.height, Bitmap.Config.ARGB_8888)
    }

    /** Matches text that names an app of the locked private space, or null if nothing is locked. */
    private fun lockedPrivateSpaceMatcher(context: Context): Regex? {
        if (!PrivateSpaceUtils.isPrivateSpaceLocked(context)) return null
        val userCache = UserCache.getInstance(context)
        val user = userCache.userProfiles.firstOrNull { userCache.getUserInfo(it).isPrivate }
            ?: PrivateProfileTracker.getKnownPrivateProfileUser(context)
            ?: error("Private space is locked but its user id is unknown")
        // ComponentKey.toString(): the flattened component, '#', then UserHandle.hashCode(). The
        // slash may be escaped, as it is inside the JSON maps kept in SharedPreferences.
        return Regex("[\\w.$]+\\\\?/[\\w.$]+#" + user.hashCode() + "(?!\\d)")
    }

    private fun Regex.names(text: String?) = text != null && containsMatchIn(text)

    /**
     * SharedPreferences XML: drops entries whose name or text names a private app, private members
     * of string sets, and private keys of maps that are stored as a JSON object in a string.
     */
    private fun scrubSharedPreferences(file: File, matcher: Regex): ByteArray {
        val output = ByteArrayOutputStream()
        val writer = Xml.newSerializer()
        writer.setOutput(output, Charsets.UTF_8.name())
        writer.startDocument(Charsets.UTF_8.name(), true)
        writer.startTag(null, "map")
        file.inputStream().use { input ->
            val reader = Xml.newPullParser()
            reader.setInput(input, null)
            reader.nextTag()
            reader.require(XmlPullParser.START_TAG, null, "map")
            while (reader.nextTag() == XmlPullParser.START_TAG) {
                val tag = reader.name
                val attributes = (0 until reader.attributeCount).map {
                    reader.getAttributeName(it) to reader.getAttributeValue(it)
                }
                var keep = !matcher.names(reader.getAttributeValue(null, "name"))
                var text: String? = null
                var members: List<String>? = null
                when (tag) {
                    "string" -> {
                        text = scrubText(reader.nextText(), matcher)
                        if (text == null) keep = false
                    }

                    "set" -> {
                        val kept = mutableListOf<String>()
                        while (reader.nextTag() == XmlPullParser.START_TAG) {
                            reader.require(XmlPullParser.START_TAG, null, "string")
                            val member = reader.nextText()
                            if (!matcher.names(member)) kept += member
                        }
                        members = kept
                    }

                    // int, long, float, boolean and null carry their value in attributes.
                    else -> reader.nextTag()
                }
                reader.require(XmlPullParser.END_TAG, null, tag)
                if (!keep) continue

                writer.startTag(null, tag)
                attributes.forEach { (name, value) -> writer.attribute(null, name, value) }
                text?.let { writer.text(it) }
                members?.forEach {
                    writer.startTag(null, "string")
                    writer.text(it)
                    writer.endTag(null, "string")
                }
                writer.endTag(null, tag)
            }
            reader.require(XmlPullParser.END_TAG, null, "map")
        }
        writer.endTag(null, "map")
        writer.endDocument()
        return output.toByteArray()
    }

    /** Returns [text] without private entries, or null if it has to be dropped as a whole. */
    private fun scrubText(text: String, matcher: Regex): String? {
        if (!matcher.names(text)) return text
        val map = try {
            JSONObject(text)
        } catch (_: JSONException) {
            return null
        }
        map.keys().asSequence().toList().forEach { if (matcher.names(it)) map.remove(it) }
        val result = map.toString()
        // Anything still naming a private app sits in a value we cannot take apart.
        return result.takeUnless { matcher.names(it) }
    }

    /**
     * Preferences DataStore: edits a copy through the DataStore API, so the file format stays the
     * library's business.
     */
    private suspend fun scrubDataStore(context: Context, file: File, matcher: Regex): ByteArray {
        val copy = File(context.cacheDir, "backup-scrub-${System.nanoTime()}.preferences_pb")
        val job = Job()
        try {
            file.copyTo(copy, overwrite = true)
            val store = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(Dispatchers.IO + job),
                produceFile = { copy },
            )
            store.edit { prefs ->
                prefs.asMap().toMap().forEach { (key, value) ->
                    when {
                        matcher.names(key.name) -> prefs -= key

                        value is Set<*> -> {
                            val kept = value.filterIsInstance<String>().filterNot { matcher.names(it) }
                            if (kept.size != value.size) {
                                prefs[stringSetPreferencesKey(key.name)] = kept.toSet()
                            }
                        }

                        value is String && matcher.names(value) -> prefs -= key
                    }
                }
            }
            // The store holds the file until its scope ends.
            job.cancelAndJoin()
            return copy.readBytes()
        } finally {
            job.cancel()
            copy.delete()
        }
    }

    /**
     * SQLite: deletes every row in which a text column names a private app, from a consistent
     * snapshot of the live database.
     */
    private fun scrubDatabase(context: Context, file: File, matcher: Regex): ByteArray {
        // VACUUM INTO refuses to overwrite, so hand it a path that does not exist yet.
        val copy = File(context.cacheDir, "backup-scrub-${System.nanoTime()}.db")
        try {
            SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                .use { it.execSQL("VACUUM INTO ?", arrayOf(copy.absolutePath)) }
            SQLiteDatabase.openDatabase(copy.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
                .use { db ->
                    var removed = 0
                    for (table in userTables(db)) {
                        val rowIds = mutableListOf<Long>()
                        db.rawQuery("SELECT rowid, * FROM \"$table\"", null).use { cursor ->
                            while (cursor.moveToNext()) {
                                val named = (1 until cursor.columnCount).any {
                                    cursor.getType(it) == Cursor.FIELD_TYPE_STRING &&
                                        matcher.names(cursor.getString(it))
                                }
                                if (named) rowIds += cursor.getLong(0)
                            }
                        }
                        rowIds.forEach {
                            removed += db.delete("\"$table\"", "rowid = ?", arrayOf(it.toString()))
                        }
                    }
                    Log.d(TAG, "Excluded $removed private space row(s) from ${file.name}")
                }
            return copy.readBytes()
        } finally {
            copy.delete()
            listOf("-journal", "-wal", "-shm").forEach { File(copy.path + it).delete() }
        }
    }

    private fun userTables(db: SQLiteDatabase): List<String> = db.rawQuery(
        "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'",
        null,
    ).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
    }

    private fun isSqliteDatabase(file: File): Boolean = try {
        file.inputStream().use { input ->
            val header = ByteArray(SQLITE_MAGIC.length)
            input.read(header) == header.size && String(header, Charsets.US_ASCII) == SQLITE_MAGIC
        }
    } catch (_: Exception) {
        false
    }
}
