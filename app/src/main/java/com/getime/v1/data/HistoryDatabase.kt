package com.getime.v1.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.getime.v1.model.AppMode
import com.getime.v1.model.LapRecord
import com.getime.v1.model.SessionRecord

/**
 * Zero-ORM SQLite WAL HistoryDatabase.
 * - BUG-11 fixed: SQLiteStatement is closed safely via .use {}
 * - BUG-12 fixed: querySessionSummaries() eliminates N+1 queries via single LEFT JOIN aggregation
 */
class HistoryDatabase(context: Context) :
    SQLiteOpenHelper(context, "getime_v1_history.db", null, 1) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                tag TEXT NOT NULL DEFAULT '',
                mode TEXT NOT NULL,
                total_nanos INTEGER NOT NULL,
                downtime_nanos INTEGER NOT NULL DEFAULT 0,
                created_epoch_ms INTEGER NOT NULL,
                distance_meters REAL NOT NULL DEFAULT 0.0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE laps (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id INTEGER NOT NULL,
                lap_index INTEGER NOT NULL,
                split_nanos INTEGER NOT NULL,
                lap_nanos INTEGER NOT NULL,
                delta_nanos INTEGER,
                note TEXT NOT NULL DEFAULT '',
                recorded_epoch_ms INTEGER NOT NULL,
                FOREIGN KEY(session_id) REFERENCES sessions(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_sessions_created ON sessions(created_epoch_ms DESC)")
        db.execSQL("CREATE INDEX idx_sessions_tag ON sessions(tag)")
        db.execSQL("CREATE INDEX idx_laps_session ON laps(session_id, lap_index ASC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
    }

    fun insertSession(session: SessionRecord): Long {
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val sv = ContentValues().apply {
                put("title", session.title)
                put("tag", session.tag)
                put("mode", session.mode.name)
                put("total_nanos", session.totalNanos)
                put("downtime_nanos", session.downtimeNanos)
                put("created_epoch_ms", session.createdEpochMillis)
                put("distance_meters", session.distanceMeters)
            }
            val sessionId = db.insert("sessions", null, sv)
            if (sessionId > 0L && session.laps.isNotEmpty()) {
                // BUG-11 fix: always close compiled native SQLiteStatement via use {}
                db.compileStatement(
                    "INSERT INTO laps (session_id, lap_index, split_nanos, lap_nanos, delta_nanos, note, recorded_epoch_ms) VALUES (?, ?, ?, ?, ?, ?, ?)"
                ).use { stmt ->
                    for (lap in session.laps) {
                        stmt.clearBindings()
                        stmt.bindLong(1, sessionId)
                        stmt.bindLong(2, lap.index.toLong())
                        stmt.bindLong(3, lap.splitNanos)
                        stmt.bindLong(4, lap.lapNanos)
                        if (lap.deltaFromPrevNanos != null) {
                            stmt.bindLong(5, lap.deltaFromPrevNanos)
                        } else {
                            stmt.bindNull(5)
                        }
                        stmt.bindString(6, lap.note)
                        stmt.bindLong(7, lap.recordedEpochMillis)
                        stmt.executeInsert()
                    }
                }
            }
            db.setTransactionSuccessful()
            sessionId
        } finally {
            db.endTransaction()
        }
    }

    fun updateSessionMeta(id: Long, title: String, tag: String) {
        val cv = ContentValues().apply {
            put("title", title)
            put("tag", tag)
        }
        writableDatabase.update("sessions", cv, "id = ?", arrayOf(id.toString()))
    }

    fun deleteSession(id: Long) {
        writableDatabase.delete("sessions", "id = ?", arrayOf(id.toString()))
    }

    fun deleteAllSessions() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("laps", null, null)
            db.delete("sessions", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * BUG-12 fix: Single-query session summary loader (eliminates N+1 queries for instant scroll).
     */
    fun querySessionSummaries(searchQuery: String = "", tagFilter: String = ""): List<SessionRecord> {
        val db = readableDatabase
        val whereParts = mutableListOf<String>()
        val args = mutableListOf<String>()

        if (searchQuery.isNotBlank()) {
            whereParts.add("(s.title LIKE ? OR s.tag LIKE ?)")
            val q = "%${searchQuery.trim()}%"
            args.add(q)
            args.add(q)
        }
        if (tagFilter.isNotBlank()) {
            whereParts.add("s.tag = ?")
            args.add(tagFilter)
        }

        val whereSql = if (whereParts.isEmpty()) "" else "WHERE ${whereParts.joinToString(" AND ")}"
        val sql = """
            SELECT s.id, s.title, s.tag, s.mode, s.total_nanos, s.downtime_nanos, s.created_epoch_ms, s.distance_meters,
                   COUNT(l.id) AS lap_cnt
            FROM sessions s
            LEFT JOIN laps l ON l.session_id = s.id
            $whereSql
            GROUP BY s.id
            ORDER BY s.created_epoch_ms DESC
        """.trimIndent()

        val sessions = mutableListOf<SessionRecord>()
        db.rawQuery(sql, if (args.isEmpty()) null else args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val mode = try {
                    AppMode.valueOf(c.getString(3))
                } catch (_: Throwable) {
                    AppMode.STOPWATCH
                }
                sessions.add(
                    SessionRecord(
                        id = c.getLong(0),
                        title = c.getString(1),
                        tag = c.getString(2),
                        mode = mode,
                        totalNanos = c.getLong(4),
                        downtimeNanos = c.getLong(5),
                        createdEpochMillis = c.getLong(6),
                        distanceMeters = c.getDouble(7),
                        lapCount = c.getInt(8),
                        laps = emptyList()
                    )
                )
            }
        }
        return sessions
    }

    fun loadSessionWithLaps(sessionId: Long): SessionRecord? {
        val db = readableDatabase
        db.query(
            "sessions",
            arrayOf("id", "title", "tag", "mode", "total_nanos", "downtime_nanos", "created_epoch_ms", "distance_meters"),
            "id = ?",
            arrayOf(sessionId.toString()),
            null, null, null
        ).use { c ->
            if (!c.moveToFirst()) return null
            val mode = try {
                AppMode.valueOf(c.getString(3))
            } catch (_: Throwable) {
                AppMode.STOPWATCH
            }
            val laps = queryLapsForSession(db, sessionId)
            return SessionRecord(
                id = c.getLong(0),
                title = c.getString(1),
                tag = c.getString(2),
                mode = mode,
                totalNanos = c.getLong(4),
                downtimeNanos = c.getLong(5),
                createdEpochMillis = c.getLong(6),
                distanceMeters = c.getDouble(7),
                lapCount = laps.size,
                laps = laps
            )
        }
    }

    fun queryAllTags(): List<String> {
        val tags = mutableListOf<String>()
        readableDatabase.rawQuery(
            "SELECT DISTINCT tag FROM sessions WHERE tag != '' ORDER BY tag ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                tags.add(c.getString(0))
            }
        }
        return tags
    }

    private fun queryLapsForSession(db: SQLiteDatabase, sessionId: Long): List<LapRecord> {
        val list = mutableListOf<LapRecord>()
        db.query(
            "laps",
            arrayOf("lap_index", "split_nanos", "lap_nanos", "delta_nanos", "note", "recorded_epoch_ms"),
            "session_id = ?",
            arrayOf(sessionId.toString()),
            null,
            null,
            "lap_index ASC"
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    LapRecord(
                        index = c.getInt(0),
                        splitNanos = c.getLong(1),
                        lapNanos = c.getLong(2),
                        deltaFromPrevNanos = if (c.isNull(3)) null else c.getLong(3),
                        note = c.getString(4),
                        recordedEpochMillis = c.getLong(5)
                    )
                )
            }
        }
        return list
    }
}
