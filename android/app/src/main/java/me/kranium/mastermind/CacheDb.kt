package me.kranium.mastermind

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Offline cache — same model as client/src/cache.rs (Task 1.4d):
//   devices  — last-known device list snapshot (raw hub JSON per device row)
//   commands — every command we received + what we acked (local audit log)
// Local SQLite instead of rusqlite; schema is kept identical on purpose.
class CacheDb(context: Context) {

    private val db = context.openOrCreateDatabase("cache.db", Context.MODE_PRIVATE, null)

    init {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS devices (" +
                "id TEXT PRIMARY KEY, json TEXT NOT NULL, updated_at TEXT NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS commands (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, created_at TEXT NOT NULL, " +
                "action TEXT NOT NULL, ok INTEGER NOT NULL, result TEXT)"
        )
    }

    // Replace the whole device snapshot with a fresh hub list (transactional).
    fun storeDevices(rows: List<JSONObject>) {
        val ts = nowIso()
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM devices")
            for (row in rows) {
                val id = row.optString("id")
                if (id.isNotEmpty()) {
                    db.execSQL(
                        "INSERT OR REPLACE INTO devices (id, json, updated_at) VALUES (?, ?, ?)",
                        arrayOf(id, row.toString(), ts)
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun storeCommand(action: String, ok: Boolean, result: String) {
        db.execSQL(
            "INSERT INTO commands (created_at, action, ok, result) VALUES (?, ?, ?, ?)",
            arrayOf(nowIso(), action, if (ok) 1 else 0, result)
        )
    }

    fun deviceCount(): Int = count("SELECT COUNT(*) FROM devices")

    fun commandCount(): Int = count("SELECT COUNT(*) FROM commands")

    private fun count(sql: String): Int =
        db.rawQuery(sql, null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun close() {
        db.close()
    }

    private fun nowIso(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date())
}
