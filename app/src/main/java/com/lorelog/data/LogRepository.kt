package com.lorelog.data

import android.content.Context
import com.lorelog.audio.VoiceAudio
import com.lorelog.audio.VoiceRetention
import com.lorelog.net.EndpointConfig
import com.lorelog.net.HttpSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 수집 결과의 단일 출처. 화면은 여기 StateFlow 를 구독한다.
 * DB 쓰기는 IO 스레드에서, 화면용 목록은 메모리 StateFlow 로 즉시 갱신한다.
 */
object LogRepository {
    private const val KEEP = 500
    private const val CONV_GAP_MS = 5 * 60 * 1000L

    private lateinit var store: LogStore
    /** 앱 컨텍스트. 대화에 답한 뒤 그 음성의 보관 오디오를 지울 때 쓴다. */
    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _voiceSegments = MutableStateFlow<List<VoiceSegment>>(emptyList())
    val voiceSegments: StateFlow<List<VoiceSegment>> = _voiceSegments.asStateFlow()

    private val _appEvents = MutableStateFlow<List<AppEvent>>(emptyList())
    val appEvents: StateFlow<List<AppEvent>> = _appEvents.asStateFlow()

    private val _screenEvents = MutableStateFlow<List<ScreenContentEvent>>(emptyList())
    val screenEvents: StateFlow<List<ScreenContentEvent>> = _screenEvents.asStateFlow()

    private val _locations = MutableStateFlow<List<LocationPoint>>(emptyList())
    val locations: StateFlow<List<LocationPoint>> = _locations.asStateFlow()

    private val _notifications = MutableStateFlow<List<NotificationEvent>>(emptyList())
    val notifications: StateFlow<List<NotificationEvent>> = _notifications.asStateFlow()

    private val _commEvents = MutableStateFlow<List<CommEvent>>(emptyList())
    val commEvents: StateFlow<List<CommEvent>> = _commEvents.asStateFlow()

    private val _calendarEvents = MutableStateFlow<List<CalendarEntry>>(emptyList())
    val calendarEvents: StateFlow<List<CalendarEntry>> = _calendarEvents.asStateFlow()

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()

    /** 전사 대기 중인 음성 파일(PendingVoice 가 갱신). 타임라인에 "전사 대기"로 섞여 보인다. */
    private val _pendingVoice = MutableStateFlow<List<PendingAudio>>(emptyList())
    val pendingVoice: StateFlow<List<PendingAudio>> = _pendingVoice.asStateFlow()

    /**
     * 기록이 바뀔 때마다 달라지는 값. 타임라인 화면이 이것을 보고 하루를 다시 읽는다([day]). 값 자체는 뜻이 없다.
     */
    val changes: Flow<Int> =
        combine(
            combine(_voiceSegments, _appEvents, _screenEvents, _locations, _notifications) {
                voice, apps, screens, locs, notifs ->
                listOf(voice, apps.firstOrNull(), screens.firstOrNull(), locs.firstOrNull(), notifs.firstOrNull()).hashCode()
            },
            _commEvents,
            _calendarEvents,
            _pendingVoice,
            _conversations,
        ) { base, comms, cals, pending, convs -> listOf(base, comms.firstOrNull(), cals.firstOrNull(), pending, convs).hashCode() }
            .distinctUntilChanged()

    /** [fromMs] 이상 [toMs] 미만의 하루를 화면에 보일 블록으로([DayTimeline]). */
    suspend fun day(fromMs: Long, toMs: Long): List<DayTimeline.Block> = withContext(Dispatchers.IO) {
        if (!::store.isInitialized) return@withContext emptyList()
        val waiting = _pendingVoice.value.filter { it.timestampMs in fromMs until toMs }.map { TimelineItem.Pending(it) }
        val conversations = store.conversationsSince(fromMs).filter { it.startMs < toMs }
        DayTimeline.of(store.between(fromMs, toMs) + waiting, conversations, minOf(toMs, System.currentTimeMillis()))
    }

    /** 수집 항목의 마지막 기록 시각과 [sinceMs] 이후 건수([LogStore.lastCollected]). */
    suspend fun lastCollected(sinceMs: Long): Map<String, Pair<Long?, Int>> = withContext(Dispatchers.IO) {
        if (::store.isInitialized) store.lastCollected(sinceMs) else emptyMap()
    }

    /** 아직 서버로 보내지 않은 기록 수. */
    suspend fun unsent(context: Context): Int = withContext(Dispatchers.IO) {
        if (!::store.isInitialized) return@withContext 0
        val prefs = context.getSharedPreferences("http_state", Context.MODE_PRIVATE)
        store.countAfter(store.tables().associateWith { prefs.getLong("last_$it", 0L) })
    }

    /** 지금 맨 앞에 있는 앱 패키지(AppUsageCollector 가 갱신, 저장하지 않음). 마이크 양보 판단에 쓴다. */
    private val _foregroundApp = MutableStateFlow<String?>(null)
    val foregroundApp: StateFlow<String?> = _foregroundApp.asStateFlow()
    fun setForegroundApp(pkg: String?) { _foregroundApp.value = pkg }

    /** 아직 확정되지 않은 실시간 부분 인식 텍스트(저장하지 않음). */
    private val _partial = MutableStateFlow("")
    val partial: StateFlow<String> = _partial.asStateFlow()

    /** 엔진 상태 안내(예: 음성 인식 불가). 비어 있으면 정상. */
    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()

    fun init(context: Context) {
        app = context.applicationContext
        store = LogStore(app, DbKey.get(context))
        scope.launch {
            _voiceSegments.value = store.recentVoice(KEEP)
            _appEvents.value = store.recentApp(KEEP)
            _screenEvents.value = store.recentScreen(KEEP)
            _locations.value = store.recentLocation(KEEP)
            _notifications.value = store.recentNotification(KEEP)
            _commEvents.value = store.recentComm(KEEP)
            _calendarEvents.value = store.recentCalendar(KEEP)
            _conversations.value = store.recentConversation(KEEP)
        }
    }

    /**
     * 음성 기록 추가. timestampMs 는 실제 말한 시각(밀린 파일을 나중에 전사해도 그 시각으로 들어간다).
     * [audio] 는 다시 들어볼 보관 오디오 파일명(voice_kept/). 없으면 null.
     */
    fun addVoice(text: String, speaker: String? = null, timestampMs: Long = System.currentTimeMillis(), audio: String? = null) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        scope.launch {
            val id = store.insertVoice(timestampMs, trimmed, speaker, audio)
            val seg = VoiceSegment(id, timestampMs, trimmed, speaker, audio)
            _voiceSegments.update { (listOf(seg) + it).sortedByDescending { s -> s.timestampMs }.take(KEEP) }
        }
    }

    fun setPendingVoice(list: List<PendingAudio>) { _pendingVoice.value = list }

    /**
     * 보관 오디오 정리([VoiceRetention]): 그 음성이 든 대화가 답을 받았거나 7일이 넘은 오디오 파일을 지우고 행의
     * 참조를 비운다. 서랍으로 보냈는지는 보지 않는다(대화 확인 때 들어 보도록). 텍스트 행은 그대로. 지운 파일 수 반환.
     */
    suspend fun pruneVoiceAudio(context: Context): Int = withContext(Dispatchers.IO) {
        if (!::store.isInitialized) return@withContext 0
        val now = System.currentTimeMillis()
        val kept = store.voiceWithAudio()
        val drop = VoiceRetention.toDrop(
            kept.map { it.first to it.second },
            store.conversationsSince(now - VoiceAudio.RETENTION_MS),
            now,
        ).toSet()
        val rows = kept.filter { it.first in drop }
        var deleted = 0
        rows.forEach { if (VoiceAudio.file(context, it.third).delete()) deleted++ }
        store.clearVoiceAudio(rows.map { it.first })
        VoiceAudio.deleteUnreferenced(context, store.referencedVoiceAudio())
        if (rows.isNotEmpty()) _voiceSegments.value = store.recentVoice(KEEP)
        deleted
    }

    fun addApp(packageName: String, label: String, timestampMs: Long) {
        scope.launch {
            val id = store.insertApp(timestampMs, packageName, label)
            val event = AppEvent(id, timestampMs, packageName, label)
            _appEvents.update { (listOf(event) + it).take(KEEP) }
        }
    }

    fun addScreen(packageName: String, label: String, text: String, timestampMs: Long) {
        scope.launch {
            val id = store.insertScreen(timestampMs, packageName, label, text)
            val event = ScreenContentEvent(id, timestampMs, packageName, label, text)
            _screenEvents.update { (listOf(event) + it).take(KEEP) }
        }
    }

    /** 메신저 채팅방 화면 한 장(ChatScreen.encode). 화면 목록에는 보이지 않고 서랍으로만 간다. */
    fun addChatScreen(packageName: String, label: String, nodes: String, timestampMs: Long) {
        scope.launch { store.insertChatScreen(timestampMs, packageName, label, nodes) }
    }

    fun addLocation(lat: Double, lon: Double, accuracyM: Float, timestampMs: Long) {
        scope.launch {
            val id = store.insertLocation(timestampMs, lat, lon, accuracyM)
            val point = LocationPoint(id, timestampMs, lat, lon, accuracyM)
            _locations.update { (listOf(point) + it).take(KEEP) }
        }
    }

    fun addNotification(packageName: String, label: String, title: String, text: String, timestampMs: Long) {
        scope.launch {
            val id = store.insertNotification(timestampMs, packageName, label, title, text)
            val event = NotificationEvent(id, timestampMs, packageName, label, title, text)
            _notifications.update { (listOf(event) + it).take(KEEP) }
        }
    }

    /** 모든 기록을 JSON 파일로 내보내 반환한다(공유용, 캐시 폴더). */
    suspend fun exportToFile(context: Context): File = withContext(Dispatchers.IO) {
        val json = store.exportJson(System.currentTimeMillis())
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file = File(dir, "lifelog_${System.currentTimeMillis()}.json")
        file.writeText(json)
        file
    }

    /**
     * 증분 내보내기. 지난 내보내기 이후 새 기록만 NDJSON 으로 앱 전용 외부 폴더에 append 한다.
     * (Android/data/<pkg>/files/exports/lifelog-<날짜>.ndjson). 새로 쓴 줄 수를 반환.
     */
    suspend fun exportIncremental(context: Context): Int = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("export_state", Context.MODE_PRIVATE)
        val lastIds = store.tables().associateWith { prefs.getLong("last_$it", 0L) }
        val result = store.newRows(lastIds)
        if (result.lines.isEmpty()) return@withContext 0
        val dir = File(context.getExternalFilesDir(null), "exports").apply { mkdirs() }
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        File(dir, "lifelog-$date.ndjson").appendText(result.lines.joinToString("\n", postfix = "\n"))
        prefs.edit().apply {
            result.newLastIds.forEach { (table, id) -> putLong("last_$table", id) }
        }.apply()
        pruneVoiceAudio(context)
        result.lines.size
    }

    /**
     * 보존 정리. 이미 내보냈고 [retentionMs] 보다 오래된 원본을 지운다(대화는 유지).
     * 지운 행 수를 반환하고, 화면용 목록을 다시 읽는다.
     */
    suspend fun pruneExportedOlderThan(context: Context, retentionMs: Long): Int = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("export_state", Context.MODE_PRIVATE)
        val exportedIds = store.tables().associateWith { prefs.getLong("last_$it", 0L) }
        val cutoff = System.currentTimeMillis() - retentionMs
        val deleted = store.prune(cutoff, exportedIds)
        if (deleted > 0) {
            _voiceSegments.value = store.recentVoice(KEEP)
            _appEvents.value = store.recentApp(KEEP)
            _screenEvents.value = store.recentScreen(KEEP)
            _locations.value = store.recentLocation(KEEP)
            _notifications.value = store.recentNotification(KEEP)
            _commEvents.value = store.recentComm(KEEP)
            _calendarEvents.value = store.recentCalendar(KEEP)
        }
        deleted
    }

    /**
     * HTTP 엔드포인트로 증분 전송. 설정된 URL 로 지난 전송 이후 새 기록만 NDJSON 으로 POST.
     * 성공(2xx) 시에만 전송 커서를 전진시킨다(실패하면 다음에 다시 보냄). 오래 쌓였으면 [PUSH_CHUNK_BYTES]씩 나눠
     * 보내고, 한 번에 [PUSH_MAX_CHUNKS]개까지만 보낸다(나머지는 다음 주기에).
     * 반환: 보낸 줄 수(>=0), [PUSH_UNSET] 미설정, [PUSH_FAILED] 전송 실패(앞서 보낸 조각은 커서에 반영됨).
     * 폰 캘린더(#77)도 바뀐 것이 있으면 함께 보낸다. 처음에는 2년치라 크므로, [userAsked]가 아니면(자동 전송)
     * "와이파이에서만" 설정을 따른다([com.lorelog.work.PushPrefs.mayAutoSend]).
     */
    suspend fun pushToHttp(context: Context, userAsked: Boolean = false): Int =
        withContext(Dispatchers.IO) { pushLock.withLock { push(context, userAsked) } }

    /** 대화 화면과 주기 작업이 겹쳐도 같은 줄을 두 번 보내지 않게: 커서를 읽고 전진시키는 동안 하나만. */
    private val pushLock = kotlinx.coroutines.sync.Mutex()

    private suspend fun push(context: Context, userAsked: Boolean): Int {
        val url = EndpointConfig.url(context) ?: return PUSH_UNSET
        val prefs = context.getSharedPreferences("http_state", Context.MODE_PRIVATE)
        com.lorelog.collect.ContactsExport.push(context) // only when the address book changed; its result is its own
        // only what changed; its result is its own too. Held back off Wi-Fi when so set, but not the deletes after it
        // was turned off
        com.lorelog.collect.CalendarExport.push(context, mayUpsert = userAsked || com.lorelog.work.PushPrefs.mayAutoSend(context))
        var sent = 0
        repeat(PUSH_MAX_CHUNKS) {
            val lastIds = store.tables().associateWith { prefs.getLong("last_$it", 0L) }
            val result = store.newRows(lastIds, maxBytes = PUSH_CHUNK_BYTES)
            if (result.lines.isEmpty()) return@repeat
            val body = result.lines.joinToString("\n", postfix = "\n")
            if (!HttpSink.post(url, EndpointConfig.token(context), body)) return PUSH_FAILED
            prefs.edit().apply {
                result.newLastIds.forEach { (table, id) -> putLong("last_$table", id) }
            }.commit()
            sent += result.lines.size
        }
        if (sent > 0) pruneVoiceAudio(context)
        return sent
    }

    const val PUSH_UNSET = -1
    const val PUSH_FAILED = -2
    /** 서버 본문 한도(1MB)의 절반 */
    const val PUSH_CHUNK_BYTES = 500_000L
    const val PUSH_MAX_CHUNKS = 40

    /**
     * 최근 [days]일 대화의 현재 상태(참석자·status)를 통째로 다시 보낸다. 증분 전송은 새 행만 보내므로
     * 나중에 태그/주변 소리로 바뀐 상태는 이렇게 따로 알려야 서버가 알 수 있다. 서버는 같은 id의 마지막 줄을 쓴다.
     */
    suspend fun pushConversations(context: Context, days: Int = 3): Boolean = withContext(Dispatchers.IO) {
        val url = EndpointConfig.url(context) ?: return@withContext false
        val since = System.currentTimeMillis() - days * 86_400_000L
        val lines = store.recentConversation(KEEP).filter { it.startMs >= since }.map { c ->
            org.json.JSONObject().apply {
                put("type", "conversation"); put("id", c.id)
                put("start_ms", c.startMs); put("end_ms", c.endMs)
                put("participants", c.participants); put("source", c.source)
                put("status", c.status); put("context", c.context)
            }.toString()
        }
        if (lines.isEmpty()) return@withContext true
        HttpSink.post(url, EndpointConfig.token(context), lines.joinToString("\n", postfix = "\n"))
    }

    /** 모든 기록을 지운다(되돌릴 수 없음). 보관 오디오도 함께. */
    fun deleteAll(context: Context) {
        scope.launch {
            store.deleteAll()
            VoiceAudio.deleteAll(context)
            _pendingVoice.value = emptyList()
            _voiceSegments.value = emptyList()
            _appEvents.value = emptyList()
            _screenEvents.value = emptyList()
            _locations.value = emptyList()
            _notifications.value = emptyList()
            _commEvents.value = emptyList()
            _calendarEvents.value = emptyList()
            _conversations.value = emptyList()
            _partial.value = ""
        }
    }

    fun addComm(kind: String, direction: String, party: String, partyName: String?, content: String, timestampMs: Long) {
        scope.launch {
            val id = store.insertComm(timestampMs, kind, direction, party, partyName, content)
            val event = CommEvent(id, timestampMs, kind, direction, party, partyName, content)
            _commEvents.update { (listOf(event) + it).take(KEEP) }
        }
    }

    fun addCalendar(title: String, location: String, beginMs: Long, endMs: Long, attendees: String) {
        scope.launch {
            val id = store.insertCalendar(beginMs, title, location, endMs, attendees)
            val entry = CalendarEntry(id, beginMs, title, location, endMs, attendees)
            _calendarEvents.update { (listOf(entry) + it).take(KEEP) }
        }
    }

    /**
     * 음성 조각을 시간 간격으로 묶어 대화를 만들고, 겹치는 통화·회의(참석자)로 참석자를 자동 연결한다.
     * 자동으로 안 채워지면 pending 으로 둬 검토 큐에 올린다. 만든 대화 수 반환.
     */
    suspend fun buildConversations(context: Context): Int = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("conv_state", Context.MODE_PRIVATE)
        val builtUntil = prefs.getLong("built_until", 0L)
        val now = System.currentTimeMillis()
        val segs = store.recentVoice(KEEP).filter { it.timestampMs > builtUntil }.sortedBy { it.timestampMs }
        if (segs.isEmpty()) return@withContext 0
        var created = 0
        var newBuiltUntil = builtUntil
        var groupStart = segs.first().timestampMs
        var groupEnd = segs.first().timestampMs
        for (i in 1..segs.lastIndex) {
            val t = segs[i].timestampMs
            if (t - groupEnd > CONV_GAP_MS) {
                createConversation(groupStart, groupEnd)
                created++; newBuiltUntil = groupEnd
                groupStart = t; groupEnd = t
            } else {
                groupEnd = t
            }
        }
        if (groupEnd < now - CONV_GAP_MS) {
            createConversation(groupStart, groupEnd)
            created++; newBuiltUntil = groupEnd
        }
        prefs.edit().putLong("built_until", newBuiltUntil).apply()
        _conversations.value = store.recentConversation(KEEP)
        created
    }

    private fun createConversation(startMs: Long, endMs: Long) {
        val calls = store.commsBetween(startMs, endMs).filter { it.kind == "call" }
        val cals = store.calendarOverlapping(startMs, endMs)
        val names = LinkedHashSet<String>()
        calls.forEach { names.add(it.partyName ?: it.party) }
        cals.forEach { e -> if (e.attendees.isNotBlank()) e.attendees.split(",").forEach { names.add(it.trim()) } }
        val context = cals.joinToString("; ") { it.title }
        val (source, status) = when {
            calls.isNotEmpty() -> "call" to "auto"
            names.isNotEmpty() -> "calendar" to "auto"
            else -> "" to "pending"
        }
        store.insertConversation(startMs, endMs, names.joinToString(", "), source, status, context)
    }

    /** 검토 큐에서 참석자를 수동으로 채운다. */
    fun tagConversation(id: Long, participants: String) {
        scope.launch {
            store.tagConversation(id, participants)
            _conversations.value = store.recentConversation(KEEP)
            pruneVoiceAudio(app) // 답했으니 이 대화를 위해 남겨 둔 오디오는 지운다
        }
    }

    /** 검토 큐에서 "넘기기". 참석자 없이 닫는다(status=skipped). */
    fun skipConversation(id: Long) {
        scope.launch {
            store.skipConversation(id)
            _conversations.value = store.recentConversation(KEEP)
            pruneVoiceAudio(app) // 답했으니 이 대화를 위해 남겨 둔 오디오는 지운다
        }
    }

    /** 검토 큐에서 "내 대화 아님". 주변 소리로 표시한다(status=ambient). */
    fun ambientConversation(id: Long) {
        scope.launch {
            store.ambientConversation(id)
            _conversations.value = store.recentConversation(KEEP)
            pruneVoiceAudio(app) // 답했으니 이 대화를 위해 남겨 둔 오디오는 지운다
        }
    }

    fun setPartial(text: String) { _partial.value = text }
    fun setStatus(text: String) { _status.value = text }
}
