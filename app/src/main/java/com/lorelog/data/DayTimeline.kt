package com.lorelog.data

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 하루의 기록을 화면에 보이는 블록으로 묶는 규칙. 서버의 GET /timeline(server/src/assistant/timeline.rs)과 같은 규칙이라
 * 폰과 데스크톱이 같은 하루를 보여 준다. 규칙이나 문구를 바꾸면 두 곳을 함께 바꾼다.
 *
 * - 음성은 5분 넘게 끊기기 전까지 한 블록이고, 겹치는 대화의 일정 제목이나 상대 이름을 제목으로 쓴다.
 * - 앱 전환과 화면 내용은 10분 넘게 끊기기 전까지, 길어도 1시간까지 한 블록이다.
 * - 한 상대의 문자와 한 앱의 알림은 30분 넘게 끊기기 전까지 한 블록이다.
 * - 위치는 움직인 동안만 블록이 된다.
 * - 아무 기록도 없는 시간이 1시간 이상이면 '기록 없음'으로 보인다. 수집이 멈춘 것을 알아차리는 자리다.
 */
object DayTimeline {
    enum class Kind { VOICE, CALL, MESSAGE, APP, PLACE, NOTIFICATION, EVENT, GAP }

    /** [endMs] 는 한순간의 기록이면 [startMs] 와 같다. [items] 는 펼쳤을 때 보이는 원본이다. */
    data class Block(
        val kind: Kind,
        val startMs: Long,
        val endMs: Long,
        val title: String,
        val detail: String = "",
        val count: Int = 1,
        val items: List<TimelineItem> = emptyList(),
    )

    private const val MIN = 60_000L
    private const val VOICE_GAP = 5 * MIN
    private const val APP_GAP = 10 * MIN
    private const val APP_SPAN = 60 * MIN
    private const val SAME_GAP = 30 * MIN
    private const val MOVE_GAP = 20 * MIN
    private const val MOVE_METERS = 150.0
    private const val GAP = 60 * MIN

    /** 하루를 말해 주지 않는 시스템 앱(서버의 NOISE_PKGS 와 같다). */
    private val NOISE = setOf("com.android.systemui", "com.sec.android.app.launcher", "com.samsung.android.honeyboard")

    /** 하루치 [items] 를 시간순 블록으로. [untilMs] 는 그날의 끝이나 지금 중 이른 쪽(그 뒤는 '기록 없음'이 아니다). */
    fun of(items: List<TimelineItem>, conversations: List<Conversation>, untilMs: Long): List<Block> {
        val day = items.sortedBy { it.timestampMs }
        val voice = voice(day.filterIsInstance<TimelineItem.Voice>(), conversations)
        val blocks = voice + waiting(day.filterIsInstance<TimelineItem.Pending>()) +
            comms(day.filterIsInstance<TimelineItem.Comm>()) +
            notifications(day.filterIsInstance<TimelineItem.Notification>()) +
            apps(day) + moves(day.filterIsInstance<TimelineItem.Location>()) + gaps(day, untilMs)
        // 음성 블록의 제목이 된 일정은 따로 보이지 않는다
        val held = voice.map { it.title }.toSet()
        val events = events(day.filterIsInstance<TimelineItem.Calendar>()).filter { it.title !in held }
        return (blocks + events).sortedWith(compareBy({ it.startMs }, { it.endMs }))
    }

    /** 시간순 [items] 를 [joins] (묶음의 처음, 마지막, 다음 것)가 참인 동안 한 묶음으로. */
    private fun <T> runs(items: List<T>, joins: (T, T, T) -> Boolean): List<List<T>> {
        val out = ArrayList<MutableList<T>>()
        for (it in items) {
            val run = out.lastOrNull()
            if (run != null && joins(run.first(), run.last(), it)) run.add(it) else out.add(mutableListOf(it))
        }
        return out
    }

    private fun line(s: String, max: Int = 80) = s.trim().replace(Regex("\\s+"), " ").take(max)

    private fun voice(items: List<TimelineItem.Voice>, conversations: List<Conversation>): List<Block> =
        runs(items) { _, last, v -> v.timestampMs - last.timestampMs <= VOICE_GAP }.map { run ->
            val start = run.first().timestampMs
            val end = run.last().timestampMs
            val conv = conversations.firstOrNull { it.startMs <= end && it.endMs >= start }
            val (title, who) = if (conv == null) "음성 기록" to "" else named(conv)
            val detail = listOf(who, line(run.first().seg.text)).filter { it.isNotEmpty() }.joinToString(" · ")
            Block(Kind.VOICE, start, end, title, detail, run.size, run)
        }

    /** 대화의 제목(겹친 일정, 없으면 상대)과 제목에 없는 참석자. */
    private fun named(c: Conversation): Pair<String, String> = when {
        c.status == "ambient" -> "주변 소리" to ""
        c.context.isNotBlank() -> line(c.context) to c.participants.trim()
        c.participants.isNotBlank() -> "${c.participants.trim()} 대화" to ""
        else -> "음성 기록" to ""
    }

    private fun waiting(items: List<TimelineItem.Pending>): List<Block> =
        runs(items) { _, last, p -> p.timestampMs - (last.timestampMs + last.audio.durationMs) <= VOICE_GAP }.map { run ->
            Block(Kind.VOICE, run.first().timestampMs, run.last().let { it.timestampMs + it.audio.durationMs }, "음성 ${run.size}건", "전사 대기", run.size, run)
        }

    private fun callMs(e: CommEvent): Long =
        if (e.kind == "call") (e.content.trim().toLongOrNull() ?: 0L).coerceIn(0L, 86_400L) * 1000 else 0L

    fun direction(e: CommEvent): String = when (e.direction) { "in" -> "수신"; "out" -> "발신"; "missed" -> "부재중"; else -> "" }

    private fun comms(items: List<TimelineItem.Comm>): List<Block> {
        val (calls, messages) = items.partition { it.event.kind == "call" }
        return calls.map {
            val e = it.event
            Block(Kind.CALL, e.timestampMs, e.timestampMs + callMs(e), "${e.partyName ?: e.party} 통화".trim(), direction(e))
        } + messages.groupBy { it.event.partyName ?: it.event.party }.flatMap { (who, rows) ->
            runs(rows) { _, last, m -> m.timestampMs - last.timestampMs <= SAME_GAP }.map { run ->
                val title = if (run.size == 1) "$who 문자" else "$who 문자 ${run.size}건"
                Block(Kind.MESSAGE, run.first().timestampMs, run.last().timestampMs, title.trim(), line(run.last().event.content), run.size, run)
            }
        }
    }

    private fun notifications(items: List<TimelineItem.Notification>): List<Block> =
        items.filter { it.event.packageName !in NOISE }.groupBy { it.event.label }.flatMap { (app, rows) ->
            runs(rows) { _, last, n -> n.timestampMs - last.timestampMs <= SAME_GAP }.map { run ->
                val last = run.last().event
                val said = listOf(last.title, last.text).filter { it.isNotBlank() }.joinToString(" · ")
                val title = if (run.size == 1) "$app 알림" else "$app 알림 ${run.size}건"
                Block(Kind.NOTIFICATION, run.first().timestampMs, last.timestampMs, title.trim(), line(said), run.size, run)
            }
        }

    /** 앱 전환과 그동안 화면에서 읽은 내용. */
    private fun apps(day: List<TimelineItem>): List<Block> {
        val items = day.filter {
            (it is TimelineItem.App && it.event.packageName !in NOISE) || (it is TimelineItem.Screen && it.event.packageName !in NOISE)
        }
        return runs(items) { first, last, a -> a.timestampMs - last.timestampMs <= APP_GAP && a.timestampMs - first.timestampMs < APP_SPAN }.map { run ->
            val switches = run.count { it is TimelineItem.App }
            Block(
                Kind.APP, run.first().timestampMs, run.last().timestampMs, mostUsed(run),
                if (switches > 1) "앱 전환 ${switches}회" else "", run.size, run,
            )
        }
    }

    /** 가장 자주 나온 앱 둘과 나머지 수. */
    private fun mostUsed(run: List<TimelineItem>): String {
        val names = run.map { if (it is TimelineItem.App) it.event.label else (it as TimelineItem.Screen).event.label }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
        val top = names.take(2).joinToString(", ")
        return if (names.size > 2) "$top 외 ${names.size - 2}개" else top
    }

    private data class Leg(val fromMs: Long, val toMs: Long, val meters: Double)

    private fun moves(items: List<TimelineItem.Location>): List<Block> {
        val points = items.map { it.point }
        val legs = points.zipWithNext().mapNotNull { (a, b) ->
            val m = meters(a, b)
            if (m > max(MOVE_METERS, (a.accuracyM + b.accuracyM).toDouble())) Leg(a.timestampMs, b.timestampMs, m) else null
        }
        return runs(legs) { _, last, l -> l.fromMs - last.toMs <= MOVE_GAP }.map { run ->
            val start = run.first().fromMs
            val end = run.last().toMs
            val n = points.count { it.timestampMs in start..end }
            Block(Kind.PLACE, start, end, "이동 ${distance(run.sumOf { it.meters })}", "위치 기록 ${n}건", n)
        }
    }

    private fun meters(a: LocationPoint, b: LocationPoint): Double {
        val la = Math.toRadians(a.latitude)
        val lb = Math.toRadians(b.latitude)
        val dLon = Math.toRadians(b.longitude - a.longitude)
        val h = sin((lb - la) / 2).pow(2) + cos(la) * cos(lb) * sin(dLon / 2).pow(2)
        return 2 * 6_371_000.0 * asin(min(1.0, sqrt(h)))
    }

    private fun distance(m: Double): String =
        if (m < 1000) "${(m / 10).roundToInt() * 10}m" else String.format(java.util.Locale.US, "%.1fkm", m / 1000)

    /** 시각이 있는 일정. 하루 내내 이어지는 것(휴가, 마감)은 시간순 기록이 아니라서 뺀다. */
    private fun events(items: List<TimelineItem.Calendar>): List<Block> =
        items.map { it.entry }.filter { it.endMs - it.timestampMs < 20 * 60 * MIN }.distinctBy { it.timestampMs to it.title }.map {
            Block(Kind.EVENT, it.timestampMs, max(it.timestampMs, it.endMs), it.title.ifBlank { "(제목 없음)" }, it.location.trim())
        }

    /** 첫 기록부터 [untilMs] 까지, 아무 기록도 없던 1시간 이상. 미리 적어 둔 일정은 수집의 증거가 아니라서 세지 않는다. */
    private fun gaps(day: List<TimelineItem>, untilMs: Long): List<Block> {
        val seen = day.filter { it !is TimelineItem.Calendar }
        var reached = (seen.firstOrNull() ?: return emptyList()).let(::endOf)
        val out = ArrayList<Block>()
        fun until(ms: Long) {
            if (ms - reached >= GAP) out.add(Block(Kind.GAP, reached, ms, "기록 없음", count = 0))
        }
        for (it in seen.drop(1)) {
            until(it.timestampMs)
            reached = max(reached, endOf(it))
        }
        until(untilMs)
        return out
    }

    private fun endOf(it: TimelineItem): Long = it.timestampMs + when (it) {
        is TimelineItem.Comm -> callMs(it.event)
        is TimelineItem.Pending -> it.audio.durationMs
        else -> 0L
    }

    /** "1시간 5분", "40분". 1분이 안 되면 빈 문자열. */
    fun duration(ms: Long): String {
        val m = ms / MIN
        return when {
            m < 1 -> ""
            m < 60 -> "${m}분"
            m % 60 == 0L -> "${m / 60}시간"
            else -> "${m / 60}시간 ${m % 60}분"
        }
    }
}
