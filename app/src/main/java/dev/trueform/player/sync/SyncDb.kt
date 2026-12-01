package dev.trueform.player.sync

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.trueform.player.sync.SyncPlanner.Local
import dev.trueform.player.sync.SyncPlanner.Remote

/**
 * Music sync's own database (docs/plan/12-sync.md 6.1), apart from library.db so the library's tables never move for it.
 * libraries: the PC's music libraries this phone has a folder for. remote: the PC's index of those. local: what sync
 * placed or adopted here. rules: the chosen folders (SyncPlanner keys). log: what sync did, for Settings → Sync → Sync log.
 */
class SyncDb(context: Context) : SQLiteOpenHelper(context, "sync.db", null, 2) {
    data class Lib(val id: Long, val name: String, val folder: String, val cacheId: String, val cursor: Long)

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE libraries(id INTEGER PRIMARY KEY, name TEXT NOT NULL, folder TEXT NOT NULL, cache_id TEXT NOT NULL DEFAULT '', cursor INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE remote(library INTEGER NOT NULL, path TEXT NOT NULL, size INTEGER NOT NULL, mtime INTEGER NOT NULL, sha TEXT NOT NULL, deletable INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(library, path))")
        db.execSQL("CREATE TABLE local(library INTEGER NOT NULL, path TEXT NOT NULL, size INTEGER NOT NULL, mtime INTEGER NOT NULL, sha TEXT NOT NULL, phone_only INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(library, path))")
        db.execSQL("CREATE TABLE rules(path TEXT PRIMARY KEY, included INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE log(id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, text TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {   // remote.deletable: the change feed comes again whole to fill it
            db.execSQL("ALTER TABLE remote ADD COLUMN deletable INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE libraries SET cache_id = '', cursor = 0")
        }
    }

    private inline fun <T> tx(block: SQLiteDatabase.() -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            return db.block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    // --- libraries ---------------------------------------------------------------------------------------------------

    fun libraries(): List<Lib> = readableDatabase.rawQuery("SELECT id, name, folder, cache_id, cursor FROM libraries ORDER BY name", null).use { c ->
        buildList { while (c.moveToNext()) add(Lib(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4))) }
    }

    fun library(id: Long): Lib? = libraries().firstOrNull { it.id == id }

    /** Adds a library with its phone folder, or moves it to another folder (its index and cursor stay). */
    fun putLibrary(id: Long, name: String, folder: String) = tx {
        // no UPSERT: Android 10's SQLite (3.22) doesn't have it
        val n = compileStatement("UPDATE libraries SET name = ?, folder = ? WHERE id = ?").apply {
            bindString(1, name); bindString(2, folder); bindLong(3, id)
        }.executeUpdateDelete()
        if (n == 0) execSQL("INSERT INTO libraries(id, name, folder) VALUES (?, ?, ?)", arrayOf<Any>(id, name, folder))
    }

    fun rename(id: Long, name: String) = writableDatabase.execSQL("UPDATE libraries SET name = ? WHERE id = ?", arrayOf<Any>(name, id))

    /** Forgets a library: its index, its ledger, its rules. The files stay where they are. */
    fun dropLibrary(id: Long) = tx {
        delete("libraries", "id = ?", arrayOf("$id"))
        delete("remote", "library = ?", arrayOf("$id"))
        delete("local", "library = ?", arrayOf("$id"))
        delete("rules", "path = ? OR path LIKE ?", arrayOf("$id", "$id/%"))
    }

    // --- the PC's index ----------------------------------------------------------------------------------------------

    fun remote(lib: Long): Map<String, Remote> = readableDatabase.rawQuery("SELECT path, size, mtime, sha, deletable FROM remote WHERE library = ?", arrayOf("$lib")).use { c ->
        HashMap<String, Remote>(c.count).apply {
            while (c.moveToNext()) put(c.getString(0), Remote(c.getString(0), c.getLong(1), c.getLong(2), c.getString(3), c.getInt(4) != 0))
        }
    }

    /** Applies a page of the change feed; [reset] first forgets what was known. */
    fun applyChanges(lib: Long, reset: Boolean, entries: List<SyncApi.Entry>, cacheId: String, cursor: Long) = tx {
        if (reset) delete("remote", "library = ?", arrayOf("$lib"))
        val put = compileStatement("INSERT OR REPLACE INTO remote(library, path, size, mtime, sha, deletable) VALUES (?, ?, ?, ?, ?, ?)")
        val del = compileStatement("DELETE FROM remote WHERE library = ? AND path = ?")
        for (e in entries) {
            if (e.deleted) {
                del.clearBindings(); del.bindLong(1, lib); del.bindString(2, e.path); del.executeUpdateDelete()
            } else {
                put.clearBindings(); put.bindLong(1, lib); put.bindString(2, e.path); put.bindLong(3, e.size); put.bindLong(4, e.mtime)
                put.bindString(5, e.sha); put.bindLong(6, if (e.deletable) 1 else 0); put.executeInsert()
            }
        }
        execSQL("UPDATE libraries SET cache_id = ?, cursor = ? WHERE id = ?", arrayOf<Any>(cacheId, cursor, lib))
    }

    fun putRemote(lib: Long, r: Remote) = writableDatabase.execSQL("INSERT OR REPLACE INTO remote(library, path, size, mtime, sha, deletable) VALUES (?, ?, ?, ?, ?, ?)",
        arrayOf<Any>(lib, r.path, r.size, r.mtime, r.sha, if (r.deletable) 1 else 0))

    fun dropRemote(lib: Long, path: String) = writableDatabase.delete("remote", "library = ? AND path = ?", arrayOf("$lib", path))

    // --- the ledger ----------------------------------------------------------------------------------------------------

    fun local(lib: Long): Map<String, Local> = readableDatabase.rawQuery("SELECT path, size, mtime, sha, phone_only FROM local WHERE library = ?", arrayOf("$lib")).use { c ->
        HashMap<String, Local>(c.count).apply {
            while (c.moveToNext()) put(c.getString(0), Local(c.getString(0), c.getLong(1), c.getLong(2), c.getString(3), c.getInt(4) != 0))
        }
    }

    fun putLocal(lib: Long, l: Local) = writableDatabase.execSQL("INSERT OR REPLACE INTO local(library, path, size, mtime, sha, phone_only) VALUES (?, ?, ?, ?, ?, ?)",
        arrayOf<Any>(lib, l.path, l.size, l.mtime, l.sha, if (l.phoneOnly) 1 else 0))

    fun dropLocal(lib: Long, path: String) = writableDatabase.delete("local", "library = ? AND path = ?", arrayOf("$lib", path))

    // --- chosen folders ----------------------------------------------------------------------------------------------

    fun rules(): Map<String, Boolean> = readableDatabase.rawQuery("SELECT path, included FROM rules", null).use { c ->
        HashMap<String, Boolean>().apply { while (c.moveToNext()) put(c.getString(0), c.getInt(1) != 0) }
    }

    fun setRules(rules: Map<String, Boolean>) = tx {
        delete("rules", null, null)
        for ((k, v) in rules) execSQL("INSERT INTO rules(path, included) VALUES (?, ?)", arrayOf<Any>(k, if (v) 1 else 0))
    }

    // --- log -----------------------------------------------------------------------------------------------------------

    fun log(text: String) {
        writableDatabase.execSQL("INSERT INTO log(at, text) VALUES (?, ?)", arrayOf<Any>(System.currentTimeMillis(), text))
        writableDatabase.execSQL("DELETE FROM log WHERE id <= (SELECT MAX(id) FROM log) - 500")
    }

    fun logLines(): List<Pair<Long, String>> = readableDatabase.rawQuery("SELECT at, text FROM log ORDER BY id DESC LIMIT 300", null).use { c ->
        buildList { while (c.moveToNext()) add(c.getLong(0) to c.getString(1)) }
    }

    /** Unpaired: everything sync knew goes; the music on the phone stays. */
    fun clearAll() = tx { for (t in listOf("libraries", "remote", "local", "rules")) delete(t, null, null) }
}
