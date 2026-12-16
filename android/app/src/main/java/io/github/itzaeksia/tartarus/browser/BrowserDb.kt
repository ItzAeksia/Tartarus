package io.github.itzaeksia.tartarus.browser

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class Site(val url: String, val title: String, val time: Long, val visits: Int = 0)

data class DownloadItem(
    val id: Long,
    val name: String,
    val uri: String,
    val mime: String,
    val size: Long,
    val time: Long,
    /** 0 running, 1 done, 2 failed */
    val status: Int,
)

/** History, bookmarks and downloads. Stored on the device only. */
class BrowserDb(context: Context) : SQLiteOpenHelper(context, "browser.db", null, 1) {
    private val _version = MutableStateFlow(0L)
    /** Bumped on every change, for the UI. */
    val version: StateFlow<Long> = _version
    private fun changed() {
        _version.value = _version.value + 1
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE history (url TEXT PRIMARY KEY, title TEXT, visits INTEGER, last INTEGER)")
        db.execSQL("CREATE INDEX history_last ON history(last)")
        db.execSQL("CREATE TABLE bookmarks (url TEXT PRIMARY KEY, title TEXT, added INTEGER)")
        db.execSQL(
            "CREATE TABLE downloads (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, uri TEXT, mime TEXT, " +
                "size INTEGER, time INTEGER, status INTEGER)",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    // ---- history

    @Synchronized
    fun visit(url: String, title: String?) {
        // Update-then-insert: Android 8-10 ship an SQLite without UPSERT.
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.execSQL(
            "UPDATE history SET visits = visits + 1, last = ?, title = CASE WHEN ? = '' THEN title ELSE ? END WHERE url = ?",
            arrayOf<Any>(now, title ?: "", title ?: "", url),
        )
        db.execSQL(
            "INSERT OR IGNORE INTO history (url, title, visits, last) VALUES (?, ?, 1, ?)",
            arrayOf<Any>(url, title ?: "", now),
        )
        changed()
    }

    @Synchronized
    fun setTitle(url: String, title: String) {
        if (title.isBlank()) return
        writableDatabase.update("history", ContentValues().apply { put("title", title) }, "url = ?", arrayOf(url))
    }

    fun history(limit: Int = 500): List<Site> = query("SELECT url, title, last, visits FROM history ORDER BY last DESC LIMIT $limit")

    fun topSites(limit: Int = 8): List<Site> =
        query("SELECT url, title, last, visits FROM history ORDER BY visits DESC, last DESC LIMIT $limit")

    fun search(text: String, limit: Int = 6): List<Site> {
        val like = "%" + text.replace("%", "").replace("_", "") + "%"
        val out = LinkedHashMap<String, Site>()
        for (s in query("SELECT url, title, added, 0 FROM bookmarks WHERE url LIKE ? OR title LIKE ? LIMIT $limit", like, like)) {
            out[s.url] = s
        }
        for (s in query(
            "SELECT url, title, last, visits FROM history WHERE url LIKE ? OR title LIKE ? ORDER BY visits DESC LIMIT $limit",
            like, like,
        )) {
            out.putIfAbsent(s.url, s)
        }
        return out.values.take(limit)
    }

    @Synchronized
    fun deleteHistory(url: String) {
        writableDatabase.delete("history", "url = ?", arrayOf(url))
        changed()
    }

    @Synchronized
    fun clearHistory() {
        writableDatabase.delete("history", null, null)
        changed()
    }

    // ---- bookmarks

    fun bookmarks(): List<Site> = query("SELECT url, title, added, 0 FROM bookmarks ORDER BY added DESC")

    fun isBookmarked(url: String): Boolean = query("SELECT url, title, added, 0 FROM bookmarks WHERE url = ?", url).isNotEmpty()

    @Synchronized
    fun addBookmark(url: String, title: String) {
        writableDatabase.insertWithOnConflict(
            "bookmarks", null,
            ContentValues().apply {
                put("url", url)
                put("title", title)
                put("added", System.currentTimeMillis())
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        changed()
    }

    @Synchronized
    fun removeBookmark(url: String) {
        writableDatabase.delete("bookmarks", "url = ?", arrayOf(url))
        changed()
    }

    // ---- downloads

    @Synchronized
    fun addDownload(name: String, mime: String): Long {
        val id = writableDatabase.insert(
            "downloads", null,
            ContentValues().apply {
                put("name", name)
                put("uri", "")
                put("mime", mime)
                put("size", 0L)
                put("time", System.currentTimeMillis())
                put("status", 0)
            },
        )
        changed()
        return id
    }

    @Synchronized
    fun finishDownload(id: Long, uri: String, size: Long, ok: Boolean) {
        writableDatabase.update(
            "downloads",
            ContentValues().apply {
                put("uri", uri)
                put("size", size)
                put("status", if (ok) 1 else 2)
            },
            "id = ?", arrayOf(id.toString()),
        )
        changed()
    }

    fun downloads(): List<DownloadItem> {
        val out = ArrayList<DownloadItem>()
        readableDatabase.rawQuery("SELECT id, name, uri, mime, size, time, status FROM downloads ORDER BY time DESC", null).use { c ->
            while (c.moveToNext()) {
                out += DownloadItem(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4), c.getLong(5), c.getInt(6))
            }
        }
        return out
    }

    @Synchronized
    fun deleteDownload(id: Long) {
        writableDatabase.delete("downloads", "id = ?", arrayOf(id.toString()))
        changed()
    }

    private fun query(sql: String, vararg args: String): List<Site> {
        val out = ArrayList<Site>()
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                out += Site(c.getString(0), c.getString(1) ?: "", c.getLong(2), c.getInt(3))
            }
        }
        return out
    }
}
