package org.channeleditor

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.util.Locale

internal class LocalDiaryStore private constructor(c: Context) : SQLiteOpenHelper(c, "local-diary.db", null, 1) {
    private val app = c.applicationContext

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE entries (
            id INTEGER PRIMARY KEY AUTOINCREMENT, day TEXT NOT NULL, content TEXT NOT NULL,
            search_text TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL
        )""")
        db.execSQL("CREATE INDEX entries_day ON entries(day DESC, id ASC)")
        db.execSQL("""CREATE TABLE entry_photos (
            entry_id INTEGER NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
            name TEXT NOT NULL, PRIMARY KEY(entry_id, name)
        )""")
        db.execSQL("CREATE INDEX linked_photo_name ON entry_photos(name)")
        // Retain a deduplication marker even if the user later deletes an imported entry.
        db.execSQL("CREATE TABLE imported (source_key TEXT PRIMARY KEY NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw IllegalStateException("Нет подходящей миграции хранилища статей")
    }

    private fun entry(cursor: Cursor): DiaryEntry = EntryJson.entry(JSONObject()
        .put("id", cursor.getLong(0))
        .put("day", cursor.getString(1))
        .put("content", JSONObject(cursor.getString(2)))
        .put("created_at", cursor.getString(3))
        .put("updated_at", cursor.getString(4)))

    fun page(before: String): EntriesPage {
        val cursor = before.takeIf { it.isNotBlank() }?.split(':', limit = 2)
        val day = cursor?.firstOrNull()
        val id = cursor?.getOrNull(1)?.toLongOrNull()
        require(cursor == null || (day != null && id != null)) { "Некорректная страница записей" }
        val selection = if (day == null) null else "day < ? OR (day = ? AND id > ?)"
        val args = if (day == null) null else arrayOf(day, day, id.toString())
        val entries = readEntries(selection, args, PAGE_SIZE + 1)
        val visible = entries.take(PAGE_SIZE)
        val next = if (entries.size > PAGE_SIZE) visible.last().let { "${it.day}:${it.id}" } else ""
        return EntriesPage(visible, next)
    }

    fun search(query: String): EntriesPage {
        val needle = query.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return page("")
        return EntriesPage(readEntries("instr(search_text, ?) > 0", arrayOf(needle), 200), "")
    }

    private fun readEntries(where: String?, args: Array<String>?, limit: Int): List<DiaryEntry> =
        readableDatabase.query("entries", columns, where, args, null, null, "day DESC, id ASC", limit.toString()).use {
            val result = mutableListOf<DiaryEntry>()
            while (it.moveToNext()) result += entry(it)
            result
        }

    fun get(id: Long): DiaryEntry = readEntries("id = ?", arrayOf(id.toString()), 1)
        .singleOrNull() ?: throw Api.ApiError("Запись не найдена")

    private fun values(day: String, blocks: List<ContentBlock>, created: String?, updated: String): ContentValues {
        val validDay = LocalDate.parse(day).toString()
        return ContentValues().apply {
            put("day", validDay)
            put("content", EntryJson.content(blocks).toString())
            put("search_text", blocks.filter { it.type == "text" }.joinToString("\u0000") { it.text.lowercase(Locale.ROOT) })
            if (created != null) put("created_at", created)
            put("updated_at", updated)
        }
    }

    private fun linkedNames(db: SQLiteDatabase, id: Long): List<String> =
        db.query("entry_photos", arrayOf("name"), "entry_id = ?", arrayOf(id.toString()), null, null, null).use {
            val result = mutableListOf<String>()
            while (it.moveToNext()) result += it.getString(0)
            result
        }

    private fun linkPhotos(db: SQLiteDatabase, id: Long, blocks: List<ContentBlock>) {
        blocks.asSequence().filter { it.type == "photo" }.map { it.name }.distinct().forEach { name ->
            PhotoStore.fileSync(app, name)
            val row = ContentValues().apply { put("entry_id", id); put("name", name) }
            db.insertOrThrow("entry_photos", null, row)
        }
    }

    // Пока открыт редактор, удалённое фото может понадобиться для отмены.
    private val retained = mutableMapOf<String, Int>()
    @Synchronized fun retain(name: String) { retained[name] = (retained[name] ?: 0) + 1 }
    @Synchronized fun release(names: Set<String>) {
        names.forEach { name ->
            val count = retained[name] ?: return@forEach
            if (count == 1) retained.remove(name) else retained[name] = count - 1
        }
        cleanUnused(writableDatabase, names.toList())
    }

    private fun cleanUnused(db: SQLiteDatabase, names: List<String>) {
        names.forEach { name ->
            val linked = db.query("entry_photos", arrayOf("name"), "name = ?", arrayOf(name), null, null, null, "1").use {
                it.moveToFirst()
            }
            if (!linked && name !in retained) PhotoStore.removeUnlinked(app, name)
        }
    }

    @Synchronized fun save(id: Long, day: String, blocks: List<ContentBlock>): DiaryEntry {
        val now = Instant.now().toString()
        val db = writableDatabase
        var savedId = id
        val old = linkedNames(db, id)
        db.beginTransaction()
        try {
            if (id == 0L) {
                savedId = db.insertOrThrow("entries", null, values(day, blocks, now, now))
            } else {
                if (db.update("entries", values(day, blocks, null, now), "id = ?", arrayOf(id.toString())) != 1) {
                    throw Api.ApiError("Запись не найдена")
                }
                db.delete("entry_photos", "entry_id = ?", arrayOf(id.toString()))
            }
            linkPhotos(db, savedId, blocks)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        cleanUnused(db, old)
        return get(savedId)
    }

    @Synchronized fun delete(id: Long): Boolean {
        val db = writableDatabase
        val old = linkedNames(db, id)
        val changed = db.delete("entries", "id = ?", arrayOf(id.toString())) != 0
        if (changed) cleanUnused(db, old)
        return changed
    }

    fun wasImported(key: String): Boolean =
        readableDatabase.query("imported", arrayOf("source_key"), "source_key = ?", arrayOf(key), null, null, null, "1").use {
            it.moveToFirst()
        }

    @Synchronized fun import(day: String, blocks: List<ContentBlock>, key: String, createdAt: String?, updatedAt: String? = null): Boolean {
        require(key.isNotBlank())
        val db = writableDatabase
        db.beginTransaction()
        try {
            val marker = ContentValues().apply { put("source_key", key) }
            val inserted = db.insertWithOnConflict("imported", null, marker, SQLiteDatabase.CONFLICT_IGNORE) != -1L
            if (inserted) {
                val now = Instant.now().toString()
                val id = db.insertOrThrow("entries", null,
                    values(day, blocks, createdAt?.ifBlank { now } ?: now, updatedAt?.ifBlank { now } ?: now))
                linkPhotos(db, id, blocks)
            }
            db.setTransactionSuccessful()
            return inserted
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        private const val PAGE_SIZE = 100
        private val columns = arrayOf("id", "day", "content", "created_at", "updated_at")
        @Volatile private var instance: LocalDiaryStore? = null

        fun get(c: Context): LocalDiaryStore = instance ?: synchronized(this) {
            instance ?: LocalDiaryStore(c.applicationContext).also { instance = it }
        }
    }
}
