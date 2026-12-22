package com.lorelog

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.lorelog.collect.Dictation
import androidx.compose.material3.Icon
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lorelog.data.LogRepository
import com.lorelog.net.DiaryClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 대화 화면에 덧붙는 말풍선(서버 초안 뒤에 사용자가 주고받은 것). */
private sealed class Msg {
    data class Mine(val text: String) : Msg()
    /** [choices]: 비서가 되물은 후보(#108). 이 답이 대화의 마지막일 때만 버튼으로 보인다. */
    data class Assistant(
        val text: String,
        val sources: List<DiaryClient.Source> = emptyList(),
        val choices: DiaryClient.Choices? = null,
    ) : Msg()
    data class Fixed(val wrong: String, val right: String) : Msg()
    /** 사용자의 답이 바꾼 것 한 줄(구조 질문에 답했을 때, #63) */
    data class Changed(val text: String) : Msg()
    data object Typing : Msg()
}

/**
 * '질문' 탭. 하루 끝에 비서가 먼저 말을 건네고(오늘의 정리 + 질문 하나), 사용자는 한마디로 답하거나
 * 틀린 문장을 눌러 고친다. 보내면 저장되고 저장 버튼은 없다. 가만히 두면 정리는 맞는 것으로 본다.
 */
@Composable
internal fun ChatScreen(onConnect: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var day by remember { mutableStateOf(DiaryPrefs.diaryDay()) }
    val dayLabel = remember(day) {
        SimpleDateFormat("M월 d일 EEEE", Locale.KOREAN).format(SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(day) ?: Date())
    }
    // 앱을 켜 둔 채 날이 바뀌면(새벽 4시) 다음에 돌아올 때 새 날로 바꾼다.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) day = DiaryPrefs.diaryDay()
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    var pendingCards by remember { mutableStateOf(-1) }
    var started by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    var draft by remember { mutableStateOf<DiaryClient.Draft?>(null) }
    val extra = remember { mutableStateListOf<Msg>() }
    var selected by remember { mutableStateOf<Int?>(null) }
    var fixing by remember { mutableStateOf<String?>(null) }
    // 고치는 것이 정리의 문장인지("summary") 비서의 답인지("answer")
    var fixingAbout by remember { mutableStateOf("summary") }
    var pickedAnswer by remember { mutableStateOf<String?>(null) }
    var input by remember { mutableStateOf("") }
    val asked by DiaryNav.question.collectAsStateWithLifecycle()
    LaunchedEffect(asked) { asked?.let { input = it; DiaryNav.question.value = null } }
    // 앱을 다시 열어도 오늘 나눈 대화가 이어서 보이게 서버에서 불러온다.
    LaunchedEffect(day) {
        extra.clear(); selected = null; fixing = null
        var pendingFix: Msg.Fixed? = null
        val restored = mutableListOf<Msg>()
        for (l in DiaryClient.fetchChat(context, day)) {
            if (l.role == "user") {
                restored.add(Msg.Mine(l.text))
                pendingFix = l.wrong?.let { Msg.Fixed(it, l.text) }
            } else {
                restored.add(Msg.Assistant(l.text, l.sources, l.choices))
                pendingFix?.let { restored.add(it); pendingFix = null }
            }
        }
        if (restored.isNotEmpty() && extra.isEmpty()) extra.addAll(restored)
    }
    val scroll = rememberScrollState()
    val dictation by Dictation.state.collectAsStateWithLifecycle()
    var notice by remember { mutableStateOf("") }

    fun startListening() {
        notice = ""
        if (!Dictation.available(context)) {
            notice = "말로 남기려면 받아 적을 서버가 필요해요. 설정 → 서버 연결에서 주소를 넣어 주세요. 말은 내 서버 밖으로 나가지 않아요."
            return
        }
        scope.launch {
            val text = Dictation.listen(context)
            if (text == null) notice = "받아 적지 못했어요. 서버에 닿지 않았거나 말소리가 너무 짧았을 수 있어요. 다시 한 번 말해 주세요."
            else input = if (input.isBlank()) text else input.trimEnd() + " " + text
        }
    }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListening() else notice = "마이크 권한이 없어서 말로 남길 수 없어요."
    }
    fun onMic() {
        when (dictation) {
            Dictation.State.LISTENING -> Dictation.stop()
            Dictation.State.TRANSCRIBING -> {}
            Dictation.State.IDLE ->
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startListening()
                else askMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // 확인할 대화가 없으면 바로 정리를 가져온다. 있으면 사용자가 카드를 처리한 뒤 "정리 보기"를 누른다.
    LaunchedEffect(pendingCards) { if (pendingCards == 0) started = true }
    LaunchedEffect(started, reload, day) {
        if (!started) return@LaunchedEffect
        draft = DiaryClient.Draft.Generating
        // 최신 기록과 대화 상태를 서버로 먼저 보낸다. 그래야 정리에 오늘 것이 들어간다.
        LogRepository.pushToHttp(context)
        LogRepository.pushConversations(context)
        var refresh = reload > 0
        repeat(100) {
            val d = DiaryClient.fetchDraft(context, day, refresh)
            refresh = false
            draft = d
            if (d !is DiaryClient.Draft.Generating) return@LaunchedEffect
            delay(3_000)
        }
        draft = DiaryClient.Draft.Error("하루 요약이 오래 걸려요. 잠시 뒤에 다시 시도해 주세요.")
    }
    LaunchedEffect(extra.size, draft, selected) { scroll.animateScrollTo(scroll.maxValue) }

    /**
     * 한 말을 보내고 답을 받는다. [choice]: 되물은 후보에 버튼으로 답한 것(그때 [t]는 버튼의 글자, #108). 버튼으로 답하면
     * 고치려고 고른 문장은 보내지 않고 풀린다(정정과 후보 답은 함께 가지 않는다).
     */
    fun say(t: String, choice: Any? = null) {
        extra.add(Msg.Mine(t))
        val wrong = if (choice == null) fixing else null
        val about = fixingAbout
        fixing = null; selected = null; pickedAnswer = null; fixingAbout = "summary"
        extra.add(Msg.Typing)
        scope.launch {
            val r = DiaryClient.chat(context, day, t, wrong, about, choice)
            extra.remove(Msg.Typing)
            if (r == null) {
                extra.add(Msg.Assistant("연결이 안 돼서 답을 못 드렸어요. 말씀하신 건 다시 보내 주시면 남길게요."))
                return@launch
            }
            extra.add(Msg.Assistant(r.reply, r.sources, r.choices))
            if (wrong != null) extra.add(Msg.Fixed(wrong, t))
            else r.changed?.let { extra.add(Msg.Changed(it)) }
        }
    }

    fun send() {
        val t = input.trim()
        if (t.isEmpty()) return
        input = ""
        say(t)
    }

    Column(modifier = Modifier.fillMaxSize().background(Lore.ground).safeDrawingPadding().imePadding()) {
        ScreenHeader("질문")

        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(dayLabel, color = Lore.sub, fontSize = Lore.label, modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = 6.dp))

            if (!started) {
                AssistantBubble("먼저 확인하고 싶은 대화가 있어요. 누구와 나눈 얘기인지 알려 주시면 하루 요약에 쓸게요.")
                ConversationReview(onPendingChanged = { pendingCards = it })
                OutlinedButton(onClick = { started = true }) { Text("건너뛰고 하루 요약 보기", color = Lore.sub) }
            } else {
                // started 이후에도 카드 상태를 계속 알려야 하므로 숨은 형태로 유지한다.
                ConversationReview(onPendingChanged = { pendingCards = it })
            }

            when (val d = draft) {
                null -> {}
                DiaryClient.Draft.Generating -> AssistantBubble("하루 요약을 만들고 있어요…")
                // 처음 설치한 상태: 오류가 아니라 연결 안내를 보여준다
                DiaryClient.Draft.NotConnected -> {
                    AssistantBubble(
                        "아직 서버와 연결되지 않았어요. 기록은 이 기기에 쌓아 두고, 서버에 연결되면 하루 요약을 만들게요. " +
                            "데스크톱 앱의 '처음 설정' ④에서 연결 코드를 복사해 오세요.",
                    )
                    Button(onClick = onConnect) { Text("서버 연결하기") }
                }
                is DiaryClient.Draft.Error -> {
                    AssistantBubble(d.message)
                    OutlinedButton(onClick = { reload++ }) { Text("다시 시도", color = Lore.sub) }
                }
                is DiaryClient.Draft.Ready -> {
                    if (d.summary.isEmpty()) {
                        AssistantBubble("오늘은 요약할 기록이 거의 없어요. 하고 싶은 말이 있으면 남겨 주세요.")
                    } else {
                        AssistantBubble("오늘은 이런 하루였던 것 같아요.")
                        Box(
                            modifier = Modifier.widthIn(max = bubbleMax()).clip(RoundedCornerShape(Lore.radius)).background(Lore.card).padding(14.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                d.summary.forEachIndexed { i, line ->
                                    Text(
                                        styledSentence(line, Lore.sub), color = Lore.ink, fontSize = Lore.body, lineHeight = 24.sp,
                                        modifier = Modifier.clip(RoundedCornerShape(6.dp))
                                            .background(if (selected == i) Lore.picked else Color.Transparent)
                                            .clickable { selected = if (selected == i) null else i; fixing = null; pickedAnswer = null }
                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        selected?.let { i ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(start = 8.dp)) {
                                Button(onClick = { fixing = d.summary[i]; fixingAbout = "summary" }) { Text("이 문장이 틀렸어요") }
                                TextButton(onClick = { selected = null; fixing = null }) { Text("닫기", color = Lore.sub) }
                            }
                        }
                        Text(
                            "틀린 문장은 눌러서 알려 주세요. 가만히 두시면 맞는 걸로 둘게요.",
                            color = Lore.sub, fontSize = Lore.label, lineHeight = 18.sp, modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                    if (d.question.isNotBlank()) AssistantBubble(d.question, topGap = 8)
                }
            }

            extra.forEach { m ->
                when (m) {
                    is Msg.Mine -> Box(
                        modifier = Modifier.align(Alignment.End).widthIn(max = bubbleMax(0.78f))
                            .clip(RoundedCornerShape(Lore.radius)).background(Lore.accent).padding(horizontal = 16.dp, vertical = 12.dp),
                    ) { Text(m.text, color = Lore.onAccent, fontSize = Lore.body, lineHeight = 24.sp) }
                    is Msg.Assistant -> {
                        // 비서의 답도 눌러서 틀렸다고 알려 줄 수 있다(#10)
                        AssistantBubble(m.text, onClick = { pickedAnswer = if (pickedAnswer == m.text) null else m.text; selected = null; fixing = null })
                        // 답이 인용한 기록: 날짜·종류·제목만 작게(#64)
                        if (m.sources.isNotEmpty()) {
                            Text(
                                sourceLine(m.sources), color = Lore.sub, fontSize = Lore.label, lineHeight = 18.sp,
                                modifier = Modifier.widthIn(max = bubbleMax()).padding(start = 8.dp),
                            )
                        }
                        // 되물은 후보: 답하지 않은 마지막 되묻기에만 버튼으로. 글로 답해도 된다(#108)
                        val asked = m.choices
                        if (asked != null && m === extra.lastOrNull()) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.widthIn(max = bubbleMax()).padding(start = 8.dp),
                            ) {
                                DiaryClient.buttons(asked).forEach { b ->
                                    OutlinedButton(onClick = { say(b.label, b.value) }) {
                                        Text(b.label, color = Lore.ink, fontSize = Lore.small, lineHeight = 20.sp)
                                    }
                                }
                            }
                        }
                        if (pickedAnswer == m.text) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(start = 8.dp)) {
                                Button(onClick = { fixing = m.text; fixingAbout = "answer" }) { Text("이 답이 틀렸어요") }
                                TextButton(onClick = { pickedAnswer = null; fixing = null }) { Text("닫기", color = Lore.sub) }
                            }
                        }
                    }
                    Msg.Typing -> AssistantBubble("…")
                    is Msg.Fixed -> Column(
                        modifier = Modifier.padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text("고친 기록", color = Lore.sub, fontSize = Lore.label)
                        Text(m.wrong, color = Lore.sub, fontSize = Lore.small, textDecoration = TextDecoration.LineThrough)
                        Text(m.right, color = Lore.ink, fontSize = Lore.small)
                    }
                    is Msg.Changed -> Text(
                        m.text, color = Lore.sub, fontSize = Lore.label, lineHeight = 18.sp,
                        modifier = Modifier.widthIn(max = bubbleMax()).padding(start = 8.dp),
                    )
                }
            }
        }

        if (notice.isNotEmpty()) {
            Text(notice, color = Lore.sub, fontSize = Lore.label, lineHeight = 18.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
        }
        InputBar {
            Box(modifier = Modifier.weight(1f).padding(vertical = 8.dp)) {
                if (input.isEmpty()) {
                    Text(
                        when {
                            dictation == Dictation.State.LISTENING -> "듣고 있어요… 다 말하면 마이크를 다시 눌러 주세요"
                            dictation == Dictation.State.TRANSCRIBING -> "받아 적는 중…"
                            fixing != null -> "맞는 내용을 말씀해 주세요"
                            else -> "오늘 일이나 기록에 대해 묻기"
                        },
                        color = Lore.sub, fontSize = Lore.body,
                    )
                }
                BasicTextField(
                    value = input, onValueChange = { input = it },
                    textStyle = TextStyle(fontFamily = Lore.font, color = Lore.ink, fontSize = Lore.body, lineHeight = 24.sp),
                    cursorBrush = SolidColor(Lore.accent), maxLines = 4, modifier = Modifier.fillMaxWidth(),
                )
            }
            IconCircle(
                label = if (dictation == Dictation.State.LISTENING) "말하기 끝내기" else "말로 남기기",
                enabled = dictation != Dictation.State.TRANSCRIBING, filled = false, onClick = { onMic() },
            ) { Icon(if (dictation == Dictation.State.LISTENING) Lucide.Stop else Lucide.Mic, contentDescription = null, tint = if (dictation == Dictation.State.LISTENING) Lore.danger else Lore.ink, modifier = Modifier.size(22.dp)) }
            IconCircle(label = "보내기", enabled = input.isNotBlank(), filled = true, onClick = { send() }) { Icon(Lucide.Up, contentDescription = null, tint = if (input.isNotBlank()) Lore.onAccent else Lore.sub, modifier = Modifier.size(22.dp)) }
        }
    }
}

/** 출처 한 줄: "출처 · 3/5 보낸 메일 「배관 교체 견적」 · …", 셋까지 보이고 나머지는 "외 N건". */
private fun sourceLine(sources: List<DiaryClient.Source>, max: Int = 3): String {
    val year = SimpleDateFormat("yyyy", Locale.US).format(Date())
    fun day(d: String): String {
        val p = d.split("-")
        if (p.size != 3) return d
        val md = "${p[1].toIntOrNull() ?: p[1]}/${p[2].toIntOrNull() ?: p[2]}"
        return if (p[0] == year) md else "${p[0]}/$md"
    }
    val shown = sources.take(max).joinToString(" · ") { s ->
        val title = if (s.title.length > 30) s.title.take(30) + "…" else s.title
        listOf(day(s.day), s.kind, if (title.isEmpty()) "" else "「$title」").filter { it.isNotEmpty() }.joinToString(" ")
    }
    val more = sources.size - max
    return "출처 · $shown" + if (more > 0) " 외 ${more}건" else ""
}

@Composable
private fun AssistantBubble(text: String, topGap: Int = 0, onClick: (() -> Unit)? = null) {
    Box(
        modifier = Modifier.padding(top = topGap.dp).widthIn(max = bubbleMax())
            .clip(RoundedCornerShape(Lore.radius)).background(Lore.card)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) { Text(text, color = Lore.ink, fontSize = Lore.body, lineHeight = 24.sp) }
}

/** 말풍선 최대 폭: 화면 폭의 비율. 태블릿에서 너무 넓어지지 않게 560dp 까지. */
@Composable
private fun bubbleMax(ratio: Float = 0.86f): androidx.compose.ui.unit.Dp =
    minOf((androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp * ratio).dp, 560.dp)

private val TimeLead = Regex("^((?:오전|오후|저녁|아침|새벽|밤|정오)(?:부터)?\\s*(?:\\d{1,2}시)?(?:\\s*\\d{1,2}분)?(?:경)?)")

/** 정리 문장 앞의 시각 표현("오후 5시 36분경")을 흐리게 해서 무슨 일이었는지가 먼저 읽히게 한다. */
private fun styledSentence(line: String, faint: Color): androidx.compose.ui.text.AnnotatedString =
    androidx.compose.ui.text.buildAnnotatedString {
        val m = TimeLead.find(line)
        if (m == null) { append(line); return@buildAnnotatedString }
        withStyle(androidx.compose.ui.text.SpanStyle(color = faint, fontSize = Lore.small)) { append(m.value) }
        append(line.substring(m.value.length))
    }

/** 입력칸 안의 48dp 버튼. 채움(보내기)과 채우지 않음(마이크) 두 가지. */
@Composable
internal fun IconCircle(label: String, enabled: Boolean, filled: Boolean, onClick: () -> Unit, icon: @Composable () -> Unit) {
    Box(
        modifier = Modifier.size(Lore.touch).clip(MaterialTheme.shapes.small)
            .background(if (filled) (if (enabled) Lore.accent else Color.Transparent) else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { icon() }
}
