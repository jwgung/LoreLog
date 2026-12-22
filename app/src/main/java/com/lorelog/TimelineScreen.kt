package com.lorelog

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lorelog.audio.VoiceAudio
import com.lorelog.data.DayTimeline
import com.lorelog.data.LogRepository
import com.lorelog.data.TimelineItem
import com.lorelog.net.DiaryClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val hourMinute: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val dayTitle: DateTimeFormatter = DateTimeFormatter.ofPattern("M월 d일 EEEE", Locale.KOREAN)

private fun hm(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(hourMinute)
private fun midnight(day: LocalDate): Long = day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

/** 펼친 블록에 한 번에 보이는 원본 수. */
private const val ROWS = 50

/**
 * 앱의 첫 화면. 하루 동안 수집한 기록을 시간순 블록으로 보여 준다([DayTimeline]). 위에는 수집 상태와 하루 요약이 있고,
 * 블록을 누르면 원본이 펼쳐진다. 기록은 폰의 DB에서 읽으므로 서버에 닿지 않아도 보인다. 요약만 서버가 만든다.
 */
@Composable
internal fun TimelineScreen(onStatus: () -> Unit, onAsk: () -> Unit, onConnect: () -> Unit) {
    val context = LocalContext.current
    val running by LoggerService.isRunning.collectAsStateWithLifecycle()
    var today by remember { mutableStateOf(LocalDate.now()) }
    var day by remember { mutableStateOf(today) }
    var blocks by remember { mutableStateOf<List<DayTimeline.Block>?>(null) }
    val open = remember(day) { mutableStateMapOf<Long, Boolean>() }
    val (collectors, _) = rememberCollectors()
    val start = rememberStart()

    LaunchedEffect(day) {
        blocks = null
        // 기록은 몇 초마다 들어온다. 바뀔 때마다 읽되 2초에 한 번을 넘기지 않는다(그 사이 바뀐 것은 한 번으로 묶인다)
        LogRepository.changes.conflate().collect {
            val now = LocalDate.now()
            if (now != today) { if (day == today) day = now; today = now }
            blocks = LogRepository.day(midnight(day), midnight(day.plusDays(1)))
            delay(2_000)
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(Lore.ground)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconAction(Lucide.Left, "이전 날", onClick = { day = day.minusDays(1) })
            Text(
                day.format(dayTitle), style = MaterialTheme.typography.titleLarge, color = Lore.ink, textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f).clip(RoundedCornerShape(Lore.radius))
                    .clickable(enabled = day != today, onClickLabel = "오늘로", role = Role.Button) { day = today }.padding(vertical = 8.dp),
            )
            IconAction(Lucide.Right, "다음 날", enabled = day < today, onClick = { day = day.plusDays(1) })
        }
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            item("status") { StatusStrip(running, collectors, onStatus, start) }
            item("summary") { SummaryCard(day, onAsk, onConnect) }
            val shown = blocks
            when {
                shown == null -> item("loading") { Notice("불러오는 중…") }
                shown.isEmpty() -> item("empty") {
                    Notice(if (day == today && !running) "기록을 시작하면 여기에 시간순으로 보입니다." else "이 날에는 기록이 없습니다.")
                }
                else -> items(shown) { b ->
                    val id = b.startMs * 10 + b.kind.ordinal
                    BlockRow(b, open[id] == true, onToggle = { open[id] = open[id] != true })
                }
            }
        }
    }
}

/** 수집 상태 한 줄. 중단된 항목이 있거나 기록이 멈췄으면 바로 조치하는 버튼을 보인다. */
@Composable
private fun StatusStrip(running: Boolean, collectors: List<Collector>, onStatus: () -> Unit, onStart: () -> Unit) {
    val context = LocalContext.current
    val blocked = collectors.filter { it.blocked }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 12.dp)) {
        if (!running) {
            Alert("기록이 중지되어 있습니다", "시작해야 새 기록이 쌓입니다.", "시작", onStart)
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = Lore.touch).clickable(onClickLabel = "수집 상태 보기", role = Role.Button, onClick = onStatus),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("기록 중", style = MaterialTheme.typography.labelLarge, color = Lore.ink)
                Text(
                    "${collectors.size}개 항목 중 ${collectors.count { it.collecting }}개 수집",
                    style = MaterialTheme.typography.bodySmall, color = Lore.sub, modifier = Modifier.weight(1f),
                )
                Icon(Lucide.Right, contentDescription = null, tint = Lore.sub, modifier = Modifier.size(18.dp))
            }
            if (blocked.size == 1) {
                val c = blocked.first()
                Alert("${c.label} 수집 중단", "권한이 꺼져 있습니다.", "켜기") { CollectStatus.openPermission(context, c.key) }
            } else if (blocked.isNotEmpty()) {
                Alert("${blocked.size}개 항목 수집 중단", blocked.joinToString(", ") { it.label }, "보기", onStatus)
            }
        }
    }
}

/**
 * 하루 요약. 서버가 만들므로 오늘 것만 저절로 부르고, 지난 날은 누를 때 부른다(없던 요약은 그때 새로 만들어진다).
 * 누구와 나눈 대화인지 확인할 것이 남아 있으면 먼저 확인하게 한다. 그래야 요약에 이름이 들어간다.
 */
@Composable
private fun SummaryCard(day: LocalDate, onAsk: () -> Unit, onConnect: () -> Unit) {
    val context = LocalContext.current
    val conversations by LogRepository.conversations.collectAsStateWithLifecycle()
    val segments by LogRepository.voiceSegments.collectAsStateWithLifecycle()
    val isToday = day.toString() == DiaryPrefs.diaryDay()
    val toReview = if (isToday) askable(conversations, segments).size else 0
    var draft by remember(day) { mutableStateOf<DiaryClient.Draft?>(null) }
    var asked by remember(day) { mutableStateOf(false) }
    var attempt by remember(day) { mutableIntStateOf(0) }
    var unsent by remember { mutableIntStateOf(0) }

    LaunchedEffect(day, asked, attempt, isToday && toReview == 0) {
        if (draft is DiaryClient.Draft.Ready) return@LaunchedEffect
        if (!asked && !(isToday && toReview == 0)) return@LaunchedEffect
        draft = DiaryClient.Draft.Generating
        if (isToday) {
            // 최신 기록과 대화 상태를 먼저 보낸다. 그래야 요약에 오늘 것이 들어간다
            LogRepository.pushToHttp(context)
            LogRepository.pushConversations(context)
        }
        repeat(100) {
            val d = DiaryClient.fetchDraft(context, day.toString())
            draft = d
            if (d !is DiaryClient.Draft.Generating) {
                if (d is DiaryClient.Draft.Error) unsent = LogRepository.unsent(context)
                return@LaunchedEffect
            }
            delay(3_000)
        }
        draft = DiaryClient.Draft.Error("요약이 오래 걸립니다. 잠시 뒤에 다시 시도해 주세요.")
    }

    val d = draft
    if (d is DiaryClient.Draft.Error) {
        val kept = if (unsent > 0) " 기록 ${unsent}건은 폰에 저장되어 있고, 연결되면 전송합니다." else ""
        Box(Modifier.padding(bottom = 16.dp)) { Alert("하루 요약을 불러오지 못했습니다", d.message + kept, "다시 시도") { asked = true; attempt++ } }
        return
    }
    val ready = d is DiaryClient.Draft.Ready
    Column(
        modifier = Modifier.padding(bottom = 16.dp).fillMaxWidth().clip(RoundedCornerShape(Lore.radius)).background(Lore.card)
            .clickable(enabled = ready && isToday, onClickLabel = "요약 확인하고 수정하기", role = Role.Button, onClick = onAsk)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("하루 요약", style = MaterialTheme.typography.labelLarge, color = Lore.sub)
        when {
            d is DiaryClient.Draft.Ready ->
                if (d.summary.isEmpty()) Text("요약할 기록이 거의 없습니다.", style = MaterialTheme.typography.bodyLarge, color = Lore.ink)
                else d.summary.forEach { Text(it, style = MaterialTheme.typography.bodyLarge, color = Lore.ink) }
            d == DiaryClient.Draft.NotConnected -> {
                Text("서버에 연결하면 하루 요약을 만듭니다. 수집한 기록은 아래에서 볼 수 있습니다.", style = MaterialTheme.typography.bodyLarge, color = Lore.ink)
                TextButton(onClick = onConnect) { Text("서버 연결하기") }
            }
            d == DiaryClient.Draft.Generating -> Text("요약을 만드는 중…", style = MaterialTheme.typography.bodyLarge, color = Lore.sub)
            toReview > 0 -> {
                Text("상대를 확인할 대화가 ${toReview}건 있습니다. 확인하면 요약에 이름이 들어갑니다.", style = MaterialTheme.typography.bodyLarge, color = Lore.ink)
                Row {
                    TextButton(onClick = onAsk) { Text("확인하기") }
                    TextButton(onClick = { asked = true }) { Text("바로 요약 보기") }
                }
            }
            else -> TextButton(onClick = { asked = true }) { Text("요약 불러오기") }
        }
    }
}

private fun iconOf(kind: DayTimeline.Kind): ImageVector = when (kind) {
    DayTimeline.Kind.VOICE -> Lucide.Mic
    DayTimeline.Kind.CALL -> Lucide.Phone
    DayTimeline.Kind.MESSAGE -> Lucide.Chat
    DayTimeline.Kind.APP -> Lucide.Apps
    DayTimeline.Kind.PLACE -> Lucide.Pin
    DayTimeline.Kind.NOTIFICATION -> Lucide.Bell
    DayTimeline.Kind.EVENT -> Lucide.Calendar
    DayTimeline.Kind.GAP -> Lucide.Clock
}

@Composable
private fun colorOf(kind: DayTimeline.Kind): Color = when (kind) {
    DayTimeline.Kind.VOICE -> Lore.kinds.voice
    DayTimeline.Kind.CALL, DayTimeline.Kind.MESSAGE -> Lore.kinds.call
    DayTimeline.Kind.APP -> Lore.kinds.app
    DayTimeline.Kind.PLACE -> Lore.kinds.place
    DayTimeline.Kind.NOTIFICATION -> Lore.kinds.notification
    DayTimeline.Kind.EVENT, DayTimeline.Kind.GAP -> Lore.sub
}

@Composable
private fun BlockRow(b: DayTimeline.Block, open: Boolean, onToggle: () -> Unit) {
    val color = colorOf(b.kind)
    val lasted = DayTimeline.duration(b.endMs - b.startMs)
    Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(hm(b.startMs), style = MaterialTheme.typography.bodySmall, color = Lore.sub, modifier = Modifier.width(44.dp).padding(top = 2.dp))
        if (b.kind == DayTimeline.Kind.GAP) {
            val line = Lore.edge
            Box(
                Modifier.width(4.dp).fillMaxHeight().padding(bottom = 6.dp).drawBehind {
                    drawLine(line, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())))
                },
            )
            Text("${b.title} · $lasted", style = MaterialTheme.typography.bodySmall, color = Lore.sub, modifier = Modifier.weight(1f).padding(top = 2.dp, bottom = 22.dp))
            return@Row
        }
        Box(Modifier.width(4.dp).fillMaxHeight().padding(bottom = 6.dp).clip(RoundedCornerShape(2.dp)).background(color))
        Column(
            modifier = Modifier.weight(1f)
                .then(if (b.items.isEmpty()) Modifier else Modifier.clickable(onClickLabel = if (open) "접기" else "원본 보기", role = Role.Button, onClick = onToggle))
                .heightIn(min = Lore.touch).padding(bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(iconOf(b.kind), contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
                Text(b.title, style = MaterialTheme.typography.titleSmall, color = Lore.ink, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (lasted.isNotEmpty()) Text(lasted, style = MaterialTheme.typography.labelSmall, color = Lore.sub)
            }
            if (b.detail.isNotEmpty() && !open) {
                Text(b.detail, style = MaterialTheme.typography.bodySmall, color = Lore.sub, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (open) {
                b.items.take(ROWS).forEach { SourceRow(it) }
                if (b.items.size > ROWS) Text("외 ${b.items.size - ROWS}건", style = MaterialTheme.typography.bodySmall, color = Lore.sub)
            }
        }
    }
}

/** 펼친 블록 안의 원본 한 건: 시각, 이름, 내용. 보관한 음성은 들을 수 있다. */
@Composable
private fun SourceRow(item: TimelineItem) {
    val context = LocalContext.current
    val (label, text) = when (item) {
        is TimelineItem.Voice -> item.seg.speaker.orEmpty() to item.seg.text
        is TimelineItem.Pending -> "" to "전사 대기 · ${VoiceAudio.formatDuration(item.audio.durationMs)}"
        is TimelineItem.App -> item.event.label to ""
        is TimelineItem.Screen -> "${item.event.label} 화면" to item.event.text.take(140)
        is TimelineItem.Notification -> item.event.title to item.event.text.take(140)
        is TimelineItem.Comm -> DayTimeline.direction(item.event) to item.event.content
        is TimelineItem.Calendar -> item.entry.title to item.entry.location
        is TimelineItem.Location -> "" to ""
    }
    Row(modifier = Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(hm(item.timestampMs), style = MaterialTheme.typography.bodySmall, color = Lore.sub)
        Column(modifier = Modifier.weight(1f)) {
            if (label.isNotBlank()) Text(label, style = MaterialTheme.typography.labelLarge, color = Lore.ink)
            if (text.isNotBlank()) Text(text, style = MaterialTheme.typography.bodySmall, color = Lore.ink)
        }
        when (item) {
            is TimelineItem.Voice -> item.seg.audio?.let { PlayButton(VoiceAudio.file(context, it), item.seg.text) }
            is TimelineItem.Pending -> PlayButton(File(item.audio.path))
            else -> {}
        }
    }
}
