package com.lorelog

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lorelog.data.Schedule
import com.lorelog.net.DiaryClient
import java.time.LocalDate

/**
 * 일정(#62). 캘린더를 만들지 않고 읽는다: 서랍에 들어온 일정을 오늘부터 7일 보여 주고 한 주씩 앞뒤로 넘긴다.
 * 일정마다 비서 메모(답하지 않은 요청, 같은 건의 마지막 상태, 그 사람과의 마지막 기록, 열린 할 일)가 서버의
 * 템플릿 문장으로 붙고, 확실한 것이 없으면 비어 있다. 일정을 누르면 그 일정·건 질문을 넣은 채로 질문 탭이 열린다.
 */
@Composable
internal fun ScheduleScreen(onAsk: (String) -> Unit) {
    val context = LocalContext.current
    val today = remember { LocalDate.now() }
    var offset by remember { mutableIntStateOf(0) }
    val span = remember(offset) { Schedule.page(today, offset) }
    var result by remember { mutableStateOf<DiaryClient.ScheduleResult?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(span, attempt) {
        result = null
        result = DiaryClient.schedule(context, span)
    }

    Column(modifier = Modifier.fillMaxSize().background(Lore.ground).safeDrawingPadding()) {
        ScreenHeader("일정") {
            IconAction(Lucide.Left, "이전 주", onClick = { offset-- })
            TextButton(enabled = offset != 0, onClick = { offset = 0 }) { Text("오늘") }
            IconAction(Lucide.Right, "다음 주", onClick = { offset++ })
        }
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (val r = result) {
                null -> Notice("불러오는 중…")
                DiaryClient.ScheduleResult.Failed ->
                    Notice("서버에 연결하지 못했습니다.", onRetry = { attempt++ })
                DiaryClient.ScheduleResult.NotReady ->
                    Notice("서버가 아직 기록을 색인하지 않았습니다.", onRetry = { attempt++ })
                is DiaryClient.ScheduleResult.Ready -> {
                    if (r.events.isEmpty()) {
                        Notice("이 주에는 일정이 없습니다.")
                    } else Schedule.byDay(span, r.events).forEach { d ->
                        SectionTitle(Schedule.dayLabel(d.day, today))
                        if (d.events.isEmpty()) Text("일정 없음", style = MaterialTheme.typography.bodySmall, color = Lore.sub)
                        d.events.forEach { e -> EventRow(e, onClick = { if (e.question.isNotBlank()) onAsk(e.question) }) }
                    }
                }
            }
            Spacer(Modifier.size(24.dp))
        }
    }
}

@Composable
private fun EventRow(e: Schedule.Event, onClick: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(Lore.radius)).background(Lore.card)
            .clickable(onClickLabel = "이 일정에 대해 질문하기", role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(e.title, style = MaterialTheme.typography.titleSmall, color = Lore.ink)
        val meta = listOf(Schedule.time(e), e.place.takeIf { it.isNotBlank() }, e.attendees.take(3).joinToString(", ").takeIf { it.isNotBlank() })
            .filterNotNull().joinToString(" · ")
        Text(meta, style = MaterialTheme.typography.bodySmall, color = Lore.sub)
        e.notes.forEach { n ->
            Text(n.text, style = MaterialTheme.typography.bodySmall, color = if (n.kind == "request") Lore.danger else if (n.guess) Lore.sub else Lore.ink)
        }
    }
}
