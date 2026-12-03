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
 * Fixes CORE-59..65:
 * - Uses applicationContext to prevent Activity leaks
 * - Correlated subquery count + LIMIT/OFFSET pagination preserves idx_sessions_created ordering
 * - Escapes SQL LIKE wildcards (%, _, \) with ESCAPE '\'
 * - Validates insertSession / lap inserts and rejects NaN/Infinity distance values
 * - Uses WAL non-exclusive write transactions and read-only snapshot transaction for loadSessionWithLaps
 * - Closes session cursor before loading laps to avoid holding double CursorWindows
 * - Adds UNIQUE(session_id, lap_index) index and CHECK constraints on schema v2
 */
class HistoryDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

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
                total_nanos INTEGER NOT NULL CHECK(total_nanos >= 0),
                downtime_nanos INTEGER NOT NULL DEFAULT 0 CHECK(downtime_nanos >= 0),
                created_epoch_ms INTEGER NOT NULL,
                distance_meters REAL NOT NULL DEFAULT 0.0 CHECK(distance_meters >= 0.0)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE laps (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id INTEGER NOT NULL,
                lap_index INTEGER NOT NULL CHECK(lap_index >= 1),
                split_nanos INTEGER NOT NULL CHECK(split_nanos >= 0),
                lap_nanos INTEGER NOT NULL CHECK(lap_nanos >= 0),
                delta_nanos INTEGER,
                note TEXT NOT NULL DEFAULT '',
                recorded_epoch_ms INTEGER NOT NULL,
                UNIQUE(session_id, lap_index),
                FOREIGN KEY(session_id) REFERENCES sessions(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_sessions_created ON sessions(created_epoch_ms DESC)")
        db.execSQL("CREATE INDEX idx_sessions_tag ON sessions(tag)")
        db.execSQL("CREATE UNIQUE INDEX idx_laps_session ON laps(session_id, lap_index ASC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // Normalize whitespace-only tags and duplicate lap indices if any existed in v1
            db.execSQL("UPDATE sessions SET tag = TRIM(tag), title = TRIM(title)")
            db.execSQL("UPDATE sessions SET distance_meters = 0.0 WHERE distance_meters IS NULL OR distance_meters < 0.0")
            db.execSQL("DROP INDEX IF EXISTS idx_laps_session")
            db.execSQL(
                """
                DELETE FROM laps
                WHERE id NOT IN (
                    SELECT MIN(id) FROM laps GROUP BY session_id, lap_index
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_laps_session ON laps(session_id, lap_index ASC)")
        }
    }

    fun insertSession(session: SessionRecord): Long {
        val db = writableDatabase
        val safeTitle = session.title.trim().ifEmpty { session.mode.shortCode }
        val safeTag = session.tag.trim()
        val safeDistance = if (session.distanceMeters.isFinite() && session.distanceMeters >= 0.0) {
            session.distanceMeters
        } else {
            0.0
        }
        val safeTotal = session.totalNanos.coerceAtLeast(0L)
        val safeDown = session.downtimeNanos.coerceAtLeast(0L)

        db.beginTransactionNonExclusive()
        return try {
            val sv = ContentValues().apply {
                put("title", safeTitle)
                put("tag", safeTag)
                put("mode", session.mode.name)
                put("total_nanos", safeTotal)
                put("downtime_nanos", safeDown)
                put("created_epoch_ms", session.createdEpochMillis)
                put("distance_meters", safeDistance)
            }
            val sessionId = db.insert("sessions", null, sv)
            if (sessionId <= 0L) {
                return -1L
            }
            if (session.laps.isNotEmpty()) {
                db.compileStatement(
                    "INSERT OR REPLACE INTO laps (session_id, lap_index, split_nanos, lap_nanos, delta_nanos, note, recorded_epoch_ms) VALUES (?, ?, ?, ?, ?, ?, ?)"
                ).use { stmt ->
                    for (lap in session.laps) {
                        stmt.clearBindings()
                        stmt.bindLong(1, sessionId)
                        stmt.bindLong(2, lap.index.coerceAtLeast(1).toLong())
                        stmt.bindLong(3, lap.splitNanos.coerceAtLeast(0L))
                        stmt.bindLong(4, lap.lapNanos.coerceAtLeast(0L))
                        if (lap.deltaFromPrevNanos != null) {
                            stmt.bindLong(5, lap.deltaFromPrevNanos)
                        } else {
                            stmt.bindNull(5)
                        }
                        stmt.bindString(6, lap.note.trim())
                        stmt.bindLong(7, lap.recordedEpochMillis)
                        if (stmt.executeInsert() <= 0L) {
                            return -1L
                        }
                    }
                }
            }
            db.setTransactionSuccessful()
            sessionId
        } finally {
            db.endTransaction()
        }
    }

    fun updateSessionMeta(id: Long, title: String, tag: String): Int {
        val safeTitle = title.trim()
        val safeTag = tag.trim()
        val cv = ContentValues().apply {
            if (safeTitle.isNotEmpty()) put("title", safeTitle)
            put("tag", safeTag)
        }
        return writableDatabase.update("sessions", cv, "id = ?", arrayOf(id.toString()))
    }

    fun deleteSession(id: Long): Int {
        return writableDatabase.delete("sessions", "id = ?", arrayOf(id.toString()))
    }

    fun deleteAllSessions(): Int {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        return try {
            db.delete("laps", null, null)
            val deleted = db.delete("sessions", null, null)
            db.setTransactionSuccessful()
            deleted
        } finally {
            db.endTransaction()
        }
    }

    fun querySessionSummaries(
        searchQuery: String = "",
        tagFilter: String = "",
        limit: Int = DEFAULT_PAGE_LIMIT,
        offset: Int = 0
    ): List<SessionRecord> {
        val db = readableDatabase
        val whereParts = mutableListOf<String>()
        val args = mutableListOf<String>()

        val trimmedQuery = searchQuery.trim()
        if (trimmedQuery.isNotEmpty()) {
            whereParts.add("(s.title LIKE ? ESCAPE '\\' OR s.tag LIKE ? ESCAPE '\\')")
            val escaped = "%${escapeLikePattern(trimmedQuery)}%"
            args.add(escaped)
            args.add(escaped)
        }
        val trimmedTag = tagFilter.trim()
        if (trimmedTag.isNotEmpty()) {
            whereParts.add("TRIM(s.tag) = ?")
            args.add(trimmedTag)
        }

        val whereSql = if (whereParts.isEmpty()) "" else "WHERE ${whereParts.joinToString(" AND ")}"
        val safeLimit = limit.coerceIn(1, MAX_PAGE_LIMIT)
        val safeOffset = offset.coerceAtLeast(0)
        args.add(safeLimit.toString())
        args.add(safeOffset.toString())

        // Correlated subquery preserves idx_sessions_created index order without temp B-tree GROUP BY
        val sql = """
            SELECT s.id, s.title, s.tag, s.mode, s.total_nanos, s.downtime_nanos, s.created_epoch_ms, s.distance_meters,
                   (SELECT COUNT(*) FROM laps l WHERE l.session_id = s.id) AS lap_cnt
            FROM sessions s
            $whereSql
            ORDER BY s.created_epoch_ms DESC
            LIMIT ? OFFSET ?
        """.trimIndent()

        val sessions = mutableListOf<SessionRecord>()
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val mode = parseAppMode(c.getString(3))
                val dist = c.getDouble(7)
                sessions.add(
                    SessionRecord(
                        id = c.getLong(0),
                        title = c.getString(1),
                        tag = c.getString(2),
                        mode = mode,
                        totalNanos = c.getLong(4),
                        downtimeNanos = c.getLong(5),
                        createdEpochMillis = c.getLong(6),
                        distanceMeters = if (dist.isFinite() && dist >= 0.0) dist else 0.0,
                        lapCount = c.getInt(8),
                        laps = emptyList()
                    )
                )
            }
        }
        return sessions
    }

    fun loadSessionWithLaps(sessionId: Long, maxLaps: Int = MAX_LAPS_PER_LOAD): SessionRecord? {
        val db = readableDatabase
        db.beginTransactionReadOnly()
        return try {
            var id = 0L
            var title = ""
            var tag = ""
            var mode = AppMode.STOPWATCH
            var totalNanos = 0L
            var downtimeNanos = 0L
            var createdMs = 0L
            var distanceMeters = 0.0
            var found = false

            // Close session cursor before querying laps so two CursorWindows aren't held simultaneously
            db.query(
                "sessions",
                arrayOf("id", "title", "tag", "mode", "total_nanos", "downtime_nanos", "created_epoch_ms", "distance_meters"),
                "id = ?",
                arrayOf(sessionId.toString()),
                null, null, null
            ).use { c ->
                if (c.moveToFirst()) {
                    found = true
                    id = c.getLong(0)
                    title = c.getString(1)
                    tag = c.getString(2)
                    mode = parseAppMode(c.getString(3))
                    totalNanos = c.getLong(4)
                    downtimeNanos = c.getLong(5)
                    createdMs = c.getLong(6)
                    val d = c.getDouble(7)
                    distanceMeters = if (d.isFinite() && d >= 0.0) d else 0.0
                }
            }
            if (!found) return null

            val totalLapCount = queryLapCount(db, sessionId)
            val laps = queryLapsChunked(db, sessionId, maxLaps.coerceAtLeast(1))
            db.setTransactionSuccessful()
            SessionRecord(
                id = id,
                title = title,
                tag = tag,
                mode = mode,
                totalNanos = totalNanos,
                downtimeNanos = downtimeNanos,
                createdEpochMillis = createdMs,
                distanceMeters = distanceMeters,
                lapCount = maxOf(totalLapCount, laps.size),
                laps = laps
            )
        } finally {
            db.endTransaction()
        }
    }

    fun queryAllTags(): List<String> {
        val tags = mutableListOf<String>()
        readableDatabase.rawQuery(
            "SELECT DISTINCT TRIM(tag) AS t FROM sessions WHERE TRIM(tag) != '' ORDER BY t ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                tags.add(c.getString(0))
            }
        }
        return tags
    }

    private fun queryLapCount(db: SQLiteDatabase, sessionId: Long): Int {
        db.rawQuery(
            "SELECT COUNT(*) FROM laps WHERE session_id = ?",
            arrayOf(sessionId.toString())
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    private fun queryLapsChunked(db: SQLiteDatabase, sessionId: Long, maxLaps: Int): List<LapRecord> {
        val list = mutableListOf<LapRecord>()
        var offset = 0
        val chunkSize = 2000
        while (list.size < maxLaps) {
            val take = minOf(chunkSize, maxLaps - list.size)
            var fetched = 0
            db.query(
                "laps",
                arrayOf("lap_index", "split_nanos", "lap_nanos", "delta_nanos", "note", "recorded_epoch_ms"),
                "session_id = ?",
                arrayOf(sessionId.toString()),
                null,
                null,
                "lap_index ASC",
                "$offset,$take"
            ).use { c ->
                while (c.moveToNext()) {
                    fetched++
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
            if (fetched < take) break
            offset += fetched
        }
        return list
    }

    companion object {
        private const val DB_NAME = "getime_v1_history.db"
        private const val DB_VERSION = 2
        private const val DEFAULT_PAGE_LIMIT = 500
        private const val MAX_PAGE_LIMIT = 2000
        private const val MAX_LAPS_PER_LOAD = 20_000

        fun escapeLikePattern(query: String): String {
            return buildString(query.length + 4) {
                for (ch in query) {
                    when (ch) {
                        '\\', '%', '_' -> {
                            append('\\')
                            append(ch)
                        }
                        else -> append(ch)
                    }
                }
            }
        }

        private fun parseAppMode(raw: String?): AppMode {
            if (raw == null) return AppMode.STOPWATCH
            return try {
                AppMode.valueOf(raw)
            } catch (_: IllegalArgumentException) {
                AppMode.STOPWATCH
            }
        }
    }
}
