package com.lorelog.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/**
 * 기기 로컬 저장. SQLCipher 로 DB 파일을 암호화한다. 암호는 [DbKey] 가
 * Android Keystore 로 보호해 둔 랜덤 키를 쓴다. 모든 DB 접근을 이 클래스로 모은다.
 */
class LogStore(context: Context, password: ByteArray) {

    private val db: SQLiteDatabase

    init {
        System.loadLibrary("sqlcipher")
        val file = context.applicationContext.getDatabasePath(DB_NAME)
        file.parentFile?.mkdirs()
        db = SQLiteDatabase.openOrCreateDatabase(file, password, null, null)
        createSchema(db)
    }

    private fun createSchema(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_VOICE (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, text TEXT NOT NULL, speaker TEXT)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_voice_ts ON $TABLE_VOICE(ts)")
        db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_APP (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, pkg TEXT NOT NULL, label TEXT NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_app_ts ON $TABLE_APP(ts)")
        db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_SCREEN (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, pkg TEXT NOT NULL, label TEXT NOT NULL, text TEXT NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_screen_ts ON $TABLE_SCREEN(ts)")
        db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_LOCATION (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, lat REAL NOT NULL, lon REAL NOT NULL, accuracy REAL NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_location_ts ON $TABLE_LOCATION(ts)")
        db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_NOTIF (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, pkg TEXT NOT NULL, label TEXT NOT NULL, title TEXT NOT NULL, text TEXT NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_notif_ts ON $TABLE_NOTIF(ts)")
        db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_COMM (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, kind TEXT NOT NULL, direction TEXT NOT NULL, party TEXT NOT NULL, party_name TEXT, content TEXT NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_comm_ts ON $TABLE_COMM(ts)")
        db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_CAL (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, title TEXT NOT NULL, location TEXT NOT NULL, end_ms INTEGER NOT NULL, attendees TEXT NOT NULL DEFAULT '')")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cal_ts ON $TABLE_CAL(ts)")
        db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_CONV (id INTEGER PRIMARY KEY AUTOINCREMENT, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, participants TEXT NOT NULL, source TEXT NOT NULL, status TEXT NOT NULL, context TEXT NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_conv_start ON $TABLE_CONV(start_ms)")
        // 메신저 채팅방 화면 한 장(보이는 글자와 위치, ChatScreen.encode). 해석은 서랍이 한다.
        db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_CHAT (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, pkg TEXT NOT NULL, label TEXT NOT NULL, nodes TEXT NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_chat_ts ON $TABLE_CHAT(ts)")
        // 기존 DB(열 없는 calendar_event)를 위한 보강. 이미 있으면 무시.
        runCatching { db.execSQL("ALTER TABLE $TABLE_CAL ADD COLUMN attendees TEXT NOT NULL DEFAULT ''") }
        // 음성 행에 보관 오디오 파일명(voice_kept/ 아래). 내보낸 뒤 또는 보존 기간 뒤 지우면 NULL.
        runCatching { db.execSQL("ALTER TABLE $TABLE_VOICE ADD COLUMN audio TEXT") }
        // 폰 요약은 없앴다(#67, 요약은 서랍에서). 예전 설치에 남은 요약 표를 지운다.
        db.execSQL("DROP TABLE IF EXISTS summary")
    }

    fun insertVoice(timestampMs: Long, text: String, speaker: String?, audio: String? = null): Long {
        val values = ContentValues().apply {
            put("ts", timestampMs)
            put("text", text)
            put("speaker", speaker)
            put("audio", audio)
        }
        return db.insert(TABLE_VOICE, null, values)
    }

    fun recentVoice(limit: Int): List<VoiceSegment> {
        val out = ArrayList<VoiceSegment>()
        db.query(TABLE_VOICE, arrayOf("id", "ts", "text", "speaker", "audio"), null, null, null, null, "ts DESC", limit.toString()).use { c ->
            while (c.moveToNext()) {
                out.add(
                    VoiceSegment(
                        id = c.getLong(0),
                        timestampMs = c.getLong(1),
                        text = c.getString(2),
                        speaker = if (c.isNull(3)) null else c.getString(3),
                        audio = if (c.isNull(4)) null else c.getString(4),
                    ),
                )
            }
        }
        return out
    }

    /** 보관 오디오가 붙은 음성 행 중 조건에 맞는 (id, 파일명). [maxId] 이하 또는 ts < [beforeMs]. */
    /** 보관 오디오가 있는 음성 행: (id, 녹음 시각, 파일명). */
    fun voiceWithAudio(): List<Triple<Long, Long, String>> {
        val out = ArrayList<Triple<Long, Long, String>>()
        db.query(TABLE_VOICE, arrayOf("id", "ts", "audio"), "audio IS NOT NULL", null, null, null, "id ASC").use { c ->
            while (c.moveToNext()) out.add(Triple(c.getLong(0), c.getLong(1), c.getString(2)))
        }
        return out
    }

    /** [fromMs] 이후에 끝나는 대화 전부(보관 오디오를 지울지 정할 때). */
    fun conversationsSince(fromMs: Long): List<Conversation> {
        val out = ArrayList<Conversation>()
        db.query(TABLE_CONV, arrayOf("id", "start_ms", "end_ms", "participants", "source", "status", "context"),
            "end_ms >= ?", arrayOf(fromMs.toString()), null, null, "start_ms ASC").use { c ->
            while (c.moveToNext()) {
                out.add(Conversation(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6)))
            }
        }
        return out
    }

    /** [fromMs] 이상 [toMs] 미만의 모든 기록(타임라인의 하루). 순서는 정하지 않는다. */
    fun between(fromMs: Long, toMs: Long): List<TimelineItem> {
        val out = ArrayList<TimelineItem>()
        fun read(table: String, cols: Array<String>, item: (Cursor) -> TimelineItem) {
            db.query(table, cols, "ts >= ? AND ts < ?", arrayOf(fromMs.toString(), toMs.toString()), null, null, "ts ASC").use { c ->
                while (c.moveToNext()) out.add(item(c))
            }
        }
        fun text(c: Cursor, i: Int): String? = if (c.isNull(i)) null else c.getString(i)
        read(TABLE_VOICE, arrayOf("id", "ts", "text", "speaker", "audio")) { c ->
            TimelineItem.Voice(VoiceSegment(c.getLong(0), c.getLong(1), c.getString(2), text(c, 3), text(c, 4)))
        }
        read(TABLE_APP, arrayOf("id", "ts", "pkg", "label")) { c ->
            TimelineItem.App(AppEvent(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3)))
        }
        // 화면 내용은 양이 많다. 목록에는 앞부분만 읽는다
        read(TABLE_SCREEN, arrayOf("id", "ts", "pkg", "label", "substr(text, 1, 300)")) { c ->
            TimelineItem.Screen(ScreenContentEvent(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4)))
        }
        read(TABLE_LOCATION, arrayOf("id", "ts", "lat", "lon", "accuracy")) { c ->
            TimelineItem.Location(LocationPoint(c.getLong(0), c.getLong(1), c.getDouble(2), c.getDouble(3), c.getFloat(4)))
        }
        read(TABLE_NOTIF, arrayOf("id", "ts", "pkg", "label", "title", "text")) { c ->
            TimelineItem.Notification(NotificationEvent(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5)))
        }
        read(TABLE_COMM, arrayOf("id", "ts", "kind", "direction", "party", "party_name", "content")) { c ->
            TimelineItem.Comm(CommEvent(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4), text(c, 5), c.getString(6)))
        }
        read(TABLE_CAL, arrayOf("id", "ts", "title", "location", "end_ms", "attendees")) { c ->
            TimelineItem.Calendar(CalendarEntry(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getLong(4), c.getString(5)))
        }
        return out
    }

    /** 수집 항목의 마지막 기록 시각(없으면 null)과 [sinceMs] 이후의 건수. 일정과 주소록은 시각이 수집 시각이 아니라 뺀다. */
    fun lastCollected(sinceMs: Long): Map<String, Pair<Long?, Int>> = mapOf(
        "voice" to TABLE_VOICE, "apps" to TABLE_APP, "screen" to TABLE_SCREEN, "location" to TABLE_LOCATION,
        "notification" to TABLE_NOTIF, "comms" to TABLE_COMM,
    ).mapValues { (_, table) ->
        db.query(table, arrayOf("MAX(ts)", "COALESCE(SUM(ts >= $sinceMs), 0)"), null, null, null, null, null).use { c ->
            if (!c.moveToFirst()) null to 0 else (if (c.isNull(0)) null else c.getLong(0)) to c.getInt(1)
        }
    }

    /** 표마다 [lastIds] 뒤에 쌓인 행 수의 합(아직 보내지 않은 기록). */
    fun countAfter(lastIds: Map<String, Long>): Int = lastIds.entries.sumOf { (table, id) ->
        db.query(table, arrayOf("COUNT(*)"), "id > ?", arrayOf(id.toString()), null, null, null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** 음성 행들의 보관 오디오 참조를 지운다(파일은 호출자가 지운다). */
    fun clearVoiceAudio(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        db.beginTransaction()
        try {
            val values = ContentValues().apply { putNull("audio") }
            ids.chunked(500).forEach { chunk ->
                db.update(TABLE_VOICE, values, "id IN (${chunk.joinToString(",")})", null)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 현재 보관 오디오로 참조 중인 파일명 전체(고아 파일 정리용). */
    fun referencedVoiceAudio(): Set<String> {
        val out = HashSet<String>()
        db.query(TABLE_VOICE, arrayOf("audio"), "audio IS NOT NULL", null, null, null, null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    fun insertApp(timestampMs: Long, packageName: String, label: String): Long {
        val values = ContentValues().apply {
            put("ts", timestampMs)
            put("pkg", packageName)
            put("label", label)
        }
        return db.insert(TABLE_APP, null, values)
    }

    fun recentApp(limit: Int): List<AppEvent> {
        val out = ArrayList<AppEvent>()
        db.query(TABLE_APP, arrayOf("id", "ts", "pkg", "label"), null, null, null, null, "ts DESC", limit.toString()).use { c ->
            while (c.moveToNext()) {
                out.add(AppEvent(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3)))
            }
        }
        return out
    }

    fun insertScreen(timestampMs: Long, packageName: String, label: String, text: String): Long {
        val values = ContentValues().apply {
            put("ts", timestampMs)
            put("pkg", packageName)
            put("label", label)
            put("text", text)
        }
        return db.insert(TABLE_SCREEN, null, values)
    }

    fun insertChatScreen(timestampMs: Long, packageName: String, label: String, nodes: String): Long {
        val values = ContentValues().apply {
            put("ts", timestampMs)
            put("pkg", packageName)
            put("label", label)
            put("nodes", nodes)
        }
        return db.insert(TABLE_CHAT, null, values)
    }

    fun recentScreen(limit: Int): List<ScreenContentEvent> {
        val out = ArrayList<ScreenContentEvent>()
        db.query(TABLE_SCREEN, arrayOf("id", "ts", "pkg", "label", "text"), null, null, null, null, "ts DESC", limit.toString()).use { c ->
            while (c.moveToNext()) {
                out.add(ScreenContentEvent(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4)))
            }
        }
        return out
    }

    fun insertLocation(timestampMs: Long, lat: Double, lon: Double, accuracyM: Float): Long {
        val values = ContentValues().apply {
            put("ts", timestampMs)
            put("lat", lat)
            put("lon", lon)
            put("accuracy", accuracyM)
        }
        return db.insert(TABLE_LOCATION, null, values)
    }

    fun recentLocation(limit: Int): List<LocationPoint> {
        val out = ArrayList<LocationPoint>()
        db.query(TABLE_LOCATION, arrayOf("id", "ts", "lat", "lon", "accuracy"), null, null, null, null, "ts DESC", limit.toString()).use { c ->
            while (c.moveToNext()) {
                out.add(LocationPoint(c.getLong(0), c.getLong(1), c.getDouble(2), c.getDouble(3), c.getFloat(4)))
            }
        }
        return out
    }

    fun insertNotification(timestampMs: Long, pkg: String, label: String, title: String, text: String): Long {
        val values = ContentValues().apply {
            put("ts", timestampMs)
            put("pkg", pkg)
            put("label", label)
            put("title", title)
            put("text", text)
        }
        return db.insert(TABLE_NOTIF, null, values)
    }

    fun recentNotification(limit: Int): List<NotificationEvent> {
        val out = ArrayList<NotificationEvent>()
        db.query(TABLE_NOTIF, arrayOf("id", "ts", "pkg", "label", "title", "text"), null, null, null, null, "ts DESC", limit.toString()).use { c ->
            while (c.moveToNext()) {
                out.add(
                    NotificationEvent(
                        c.getLong(0), c.getLong(1), c.getString(2),
                        c.getString(3), c.getString(4), c.getString(5),
                    ),
                )
            }
        }
        return out
    }

    /** 모든 기록을 JSON 문자열로. 지식그래프 등 외부로 내보낼 때 쓴다. */
    fun exportJson(exportedAtMs: Long): String {
        val root = JSONObject()
        root.put("exportedAt", exportedAtMs)
        root.put("voice", dump(TABLE_VOICE, arrayOf("id", "ts", "text", "speaker")))
        root.put("apps", dump(TABLE_APP, arrayOf("id", "ts", "pkg", "label")))
        root.put("screen", dump(TABLE_SCREEN, arrayOf("id", "ts", "pkg", "label", "text")))
        root.put("locations", dump(TABLE_LOCATION, arrayOf("id", "ts", "lat", "lon", "accuracy")))
        root.put("notifications", dump(TABLE_NOTIF, arrayOf("id", "ts", "pkg", "label", "title", "text")))
        root.put("comms", dump(TABLE_COMM, arrayOf("id", "ts", "kind", "direction", "party", "party_name", "content")))
        root.put("calendar", dump(TABLE_CAL, arrayOf("id", "ts", "title", "location", "end_ms", "attendees")))
        root.put("conversations", dump(TABLE_CONV, arrayOf("id", "start_ms", "end_ms", "participants", "source", "status", "context")))
        return root.toString(2)
    }

    private fun dump(table: String, cols: Array<String>): JSONArray {
        val arr = JSONArray()
        db.query(table, cols, null, null, null, null, "id ASC").use { c ->
            while (c.moveToNext()) {
                val o = JSONObject()
                for (i in cols.indices) o.put(cols[i], valueAt(c, i))
                arr.put(o)
            }
        }
        return arr
    }

    private fun valueAt(c: Cursor, i: Int): Any = when (c.getType(i)) {
        Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
        Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
        else -> c.getString(i)
    }

    fun insertComm(timestampMs: Long, kind: String, direction: String, party: String, partyName: String?, content: String): Long {
        val values = ContentValues().apply {
            put("ts", timestampMs)
            put("kind", kind)
            put("direction", direction)
            put("party", party)
            put("party_name", partyName)
            put("content", content)
        }
        return db.insert(TABLE_COMM, null, values)
    }

    fun recentComm(limit: Int): List<CommEvent> {
        val out = ArrayList<CommEvent>()
        db.query(TABLE_COMM, arrayOf("id", "ts", "kind", "direction", "party", "party_name", "content"), null, null, null, null, "ts DESC", limit.toString()).use { c ->
            while (c.moveToNext()) {
                out.add(
                    CommEvent(
                        c.getLong(0), c.getLong(1), c.getString(2), c.getString(3),
                        c.getString(4), if (c.isNull(5)) null else c.getString(5), c.getString(6),
                    ),
                )
            }
        }
        return out
    }

    fun insertCalendar(timestampMs: Long, title: String, location: String, endMs: Long, attendees: String): Long {
        val values = ContentValues().apply {
            put("ts", timestampMs)
            put("title", title)
            put("location", location)
            put("end_ms", endMs)
            put("attendees", attendees)
        }
        return db.insert(TABLE_CAL, null, values)
    }

    fun recentCalendar(limit: Int): List<CalendarEntry> {
        val out = ArrayList<CalendarEntry>()
        db.query(TABLE_CAL, arrayOf("id", "ts", "title", "location", "end_ms", "attendees"), null, null, null, null, "ts DESC", limit.toString()).use { c ->
            while (c.moveToNext()) {
                out.add(CalendarEntry(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getLong(4), c.getString(5)))
            }
        }
        return out
    }

    /** 대화 자동 연결용: 구간과 겹치는 통화. */
    fun commsBetween(startMs: Long, endMs: Long): List<CommEvent> {
        val out = ArrayList<CommEvent>()
        db.query(TABLE_COMM, arrayOf("id", "ts", "kind", "direction", "party", "party_name", "content"),
            "ts >= ? AND ts <= ?", arrayOf(startMs.toString(), endMs.toString()), null, null, "ts ASC").use { c ->
            while (c.moveToNext()) {
                out.add(CommEvent(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4), if (c.isNull(5)) null else c.getString(5), c.getString(6)))
            }
        }
        return out
    }

    /** 대화 자동 연결용: 구간과 겹치는 일정(begin < end AND end_ms > start). */
    fun calendarOverlapping(startMs: Long, endMs: Long): List<CalendarEntry> {
        val out = ArrayList<CalendarEntry>()
        db.query(TABLE_CAL, arrayOf("id", "ts", "title", "location", "end_ms", "attendees"),
            "ts <= ? AND end_ms >= ?", arrayOf(endMs.toString(), startMs.toString()), null, null, "ts ASC").use { c ->
            while (c.moveToNext()) {
                out.add(CalendarEntry(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getLong(4), c.getString(5)))
            }
        }
        return out
    }

    fun insertConversation(startMs: Long, endMs: Long, participants: String, source: String, status: String, context: String): Long {
        val values = ContentValues().apply {
            put("start_ms", startMs)
            put("end_ms", endMs)
            put("participants", participants)
            put("source", source)
            put("status", status)
            put("context", context)
        }
        return db.insert(TABLE_CONV, null, values)
    }

    fun recentConversation(limit: Int): List<Conversation> {
        val out = ArrayList<Conversation>()
        db.query(TABLE_CONV, arrayOf("id", "start_ms", "end_ms", "participants", "source", "status", "context"), null, null, null, null, "start_ms DESC", limit.toString()).use { c ->
            while (c.moveToNext()) {
                out.add(Conversation(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6)))
            }
        }
        return out
    }

    fun tagConversation(id: Long, participants: String) {
        val values = ContentValues().apply {
            put("participants", participants)
            put("source", "manual")
            put("status", "tagged")
        }
        db.update(TABLE_CONV, values, "id = ?", arrayOf(id.toString()))
    }

    /** 누구와였는지 모르겠다고 넘긴 대화. 검토 큐에서 빠지고 참석자는 비워 둔다. */
    fun skipConversation(id: Long) {
        val values = ContentValues().apply { put("status", "skipped") }
        db.update(TABLE_CONV, values, "id = ?", arrayOf(id.toString()))
    }

    /** 내 대화가 아니라 주변에서 들린 소리. 참석자는 비우고 검토 큐에서 빠진다(status=ambient). */
    fun ambientConversation(id: Long) {
        val values = ContentValues().apply { put("status", "ambient") }
        db.update(TABLE_CONV, values, "id = ?", arrayOf(id.toString()))
    }

    /** 증분 내보내기용 새 행(각 테이블에서 id > 마지막 내보낸 id). 줄마다 type 이 붙은 NDJSON. */
    data class NewRows(val lines: List<String>, val newLastIds: Map<String, Long>)

    /**
     * [lastIds] 이후 새 행을 줄로. [maxBytes]를 넘기 전까지만 담는다(한 줄은 넘어도 담는다): 커서는 담은 행까지만
     * 전진하므로, 나머지는 다음 호출에 이어서 나온다. 테이블마다 id 순이라 끊어도 빠지는 행이 없다.
     */
    fun newRows(lastIds: Map<String, Long>, maxBytes: Long = Long.MAX_VALUE): NewRows {
        val lines = ArrayList<String>()
        val newIds = HashMap(lastIds)
        var bytes = 0L
        var full = false
        fun emit(type: String, table: String, cols: Array<String>) {
            if (full) return
            val last = lastIds[table] ?: 0L
            db.query(table, cols, "id > ?", arrayOf(last.toString()), null, null, "id ASC").use { c ->
                while (c.moveToNext()) {
                    val o = JSONObject()
                    o.put("type", type)
                    for (i in cols.indices) o.put(cols[i], valueAt(c, i))
                    val line = o.toString()
                    val size = line.toByteArray(Charsets.UTF_8).size + 1L
                    if (lines.isNotEmpty() && bytes + size > maxBytes) {
                        full = true
                        return
                    }
                    lines.add(line)
                    bytes += size
                    val id = c.getLong(0)
                    if (id > (newIds[table] ?: 0L)) newIds[table] = id
                }
            }
        }
        emit("voice", TABLE_VOICE, arrayOf("id", "ts", "text", "speaker"))
        emit("app", TABLE_APP, arrayOf("id", "ts", "pkg", "label"))
XX, TABLE_LOCATION, arrayOf("id", "ts", "lat", "lon", "accuracy"))
        emit("notification", TABLE_NOTIF, arrayOf("id", "ts", "pkg", "label", "title", "text"))
        emit("comm", TABLE_COMM, arrayOf("id", "ts", "kind", "direction", "party", "party_name", "content"))
        emit("calendar", TABLE_CAL, arrayOf("id", "ts", "title", "location", "end_ms", "attendees"))
        emit("conversation", TABLE_CONV, arrayOf("id", "start_ms", "end_ms", "participants", "source", "status", "context"))
        emit("chat_screen", TABLE_CHAT, arrayOf("id", "ts", "pkg", "label", "nodes"))
        return NewRows(lines, newIds)
    }

    /** 증분 내보내기가 커서로 쓰는 테이블 이름들. */
    fun tables(): List<String> = listOf(TABLE_VOICE, TABLE_APP, TABLE_SCREEN, TABLE_LOCATION, TABLE_NOTIF, TABLE_COMM, TABLE_CAL, TABLE_CONV, TABLE_CHAT)

    /**
     * 보존 정리. 각 원본 테이블에서 ts < [cutoffMs] 이고 이미 내보낸(id <= 해당 테이블의
     * [exportedLastIds]) 행만 지운다. 대화는 건드리지 않는다. 지운 행 수를 반환.
     */
    fun prune(cutoffMs: Long, exportedLastIds: Map<String, Long>): Int {
        var deleted = 0
        for (table in listOf(TABLE_VOICE, TABLE_APP, TABLE_SCREEN, TABLE_LOCATION, TABLE_NOTIF, TABLE_COMM, TABLE_CAL, TABLE_CHAT)) {
            val lastExported = exportedLastIds[table] ?: 0L
            deleted += db.delete(table, "ts < ? AND id <= ?", arrayOf(cutoffMs.toString(), lastExported.toString()))
        }
        return deleted
    }

    /** 모든 기록을 지운다(되돌릴 수 없음). */
    fun deleteAll() {
        db.delete(TABLE_VOICE, null, null)
        db.delete(TABLE_APP, null, null)
        db.delete(TABLE_SCREEN, null, null)
        db.delete(TABLE_LOCATION, null, null)
        db.delete(TABLE_NOTIF, null, null)
        db.delete(TABLE_COMM, null, null)
        db.delete(TABLE_CAL, null, null)
        db.delete(TABLE_CONV, null, null)
        db.delete(TABLE_CHAT, null, null)
    }

    companion object {
        private const val DB_NAME = "lifelog_enc.db"
        private const val TABLE_VOICE = "voice_segment"
        private const val TABLE_APP = "app_event"
        private const val TABLE_SCREEN = "screen_content"
        private const val TABLE_LOCATION = "location_point"
        private const val TABLE_NOTIF = "notification_event"
        private const val TABLE_COMM = "comm_event"
        private const val TABLE_CAL = "calendar_event"
        private const val TABLE_CONV = "conversation"
        private const val TABLE_CHAT = "chat_screen"
    }
}
