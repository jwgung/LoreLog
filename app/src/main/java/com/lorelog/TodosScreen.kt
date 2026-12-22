package com.lorelog

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lorelog.net.DiaryClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate

/**
 * 할 일. 비서가 기록(메일·통화·메신저·일정)에서 찾은 것은 제안으로 보이고, 사용자가 받아야 할 일이 된다.
 * 사용자는 끝냈으면 누르고 아니면 지운다. 지운 것은 다시 제안하지 않는다. 아래 입력창으로 직접 말해 넣을 수도 있다.
 */
@Composable
internal fun TodosScreen(onCount: (Int) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var todos by remember { mutableStateOf<DiaryClient.Todos?>(null) }
    var failed by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    // 이름이 틀린 할 일을 고치는 중: (id, 지금 이름)
    var editing by remember { mutableStateOf<Pair<String, String>?>(null) }
    var editText by remember { mutableStateOf("") }
    var changed by remember { mutableStateOf("") }

    suspend fun reload() {
        val t = DiaryClient.fetchTodos(context)
        if (t == null) failed = true else { failed = false; todos = t; onCount(t.open.size + t.proposed.size) }
    }
    LaunchedEffect(Unit) {
        reload()
        DiaryClient.refreshTodos(context) // 서버가 새 할 일을 뽑는 동안 목록을 다시 읽는다
        repeat(25) {
            delay(3_000)
            reload()
            if (todos?.extracting == false && it >= 1) return@LaunchedEffect
        }
    }
    fun act(id: String, action: String) = scope.launch { DiaryClient.actTodo(context, id, action); reload() }
    fun edit(item: DiaryClient.Todo) { editing = item.id to item.title; editText = item.title; changed = "" }
    fun saveEdit() {
        val (id, old) = editing ?: return
        val right = editText.trim()
        editing = null
        if (right.isEmpty() || right == old) return
        scope.launch {
            changed = DiaryClient.correct(context, old, right, "todo:$id") ?: "고치지 못했어요. 연결을 확인하고 다시 해 주세요."
            reload()
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(Lore.ground).safeDrawingPadding().imePadding()) {
        ScreenHeader("할 일")
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "기록에서 찾은 할 일은 먼저 제안으로 보입니다. 제외한 제안은 다시 보이지 않습니다. 이름은 눌러서 고칠 수 있습니다.",
                color = Lore.sub, fontSize = Lore.small, lineHeight = 20.sp, modifier = Modifier.padding(vertical = 6.dp),
            )
            if (changed.isNotEmpty()) Text(changed, color = Lore.accent, fontSize = Lore.small, lineHeight = 20.sp)
            editing?.let {
                Column(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(Lore.radius)).border(1.dp, Lore.accent, RoundedCornerShape(Lore.radius)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("맞는 이름으로 고쳐 주세요", color = Lore.sub, fontSize = Lore.small)
                    BasicTextField(
                        value = editText, onValueChange = { editText = it }, maxLines = 3,
                        textStyle = TextStyle(fontFamily = Lore.font, color = Lore.ink, fontSize = Lore.body, lineHeight = 24.sp),
                        cursorBrush = SolidColor(Lore.accent), modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        TextButton(onClick = { saveEdit() }) { Text("고치기") }
                        TextButton(onClick = { editing = null }) { Text("취소", color = Lore.sub) }
                    }
                }
            }
            val t = todos
            when {
                t == null && failed -> Notice("서버에 연결하지 못했습니다.", onRetry = { failed = false; scope.launch { reload() } })
                t == null -> Notice("불러오는 중…")
                else -> {
                    if (t.proposed.isNotEmpty()) {
                        SectionTitle("확인할 제안 ${t.proposed.size}건")
                        t.proposed.forEach { item -> ProposedRow(item, onAccept = { act(item.id, "accept") }, onDismiss = { act(item.id, "dismiss") }, onEdit = { edit(item) }) }
                        androidx.compose.foundation.layout.Spacer(Modifier.size(6.dp))
                    }
                    if (t.open.isEmpty() && t.proposed.isEmpty()) {
                        Notice(if (t.extracting) "기록에서 할 일을 찾는 중…" else "할 일이 없습니다. 아래에서 추가할 수 있습니다.")
                    }
                    if (t.open.isNotEmpty()) SectionTitle("할 일 ${t.open.size}건")
                    t.open.forEach { item ->
                        TodoRow(item, done = false, onToggle = { act(item.id, "done") }, onDismiss = { act(item.id, "dismiss") }, onEdit = { edit(item) })
                    }
                    if (t.open.isNotEmpty() && t.extracting) Text("더 찾고 있어요…", color = Lore.sub, fontSize = Lore.small)
                    if (t.done.isNotEmpty()) {
                        SectionTitle("완료")
                        t.done.forEach { item -> TodoRow(item, done = true, onToggle = { act(item.id, "reopen") }, onDismiss = null) }
                    }
                }
            }
            androidx.compose.foundation.layout.Spacer(Modifier.size(12.dp))
        }
        InputBar {
            Box(modifier = Modifier.weight(1f).padding(vertical = 8.dp)) {
                if (input.isEmpty()) Text("할 일 추가", color = Lore.sub, fontSize = Lore.body)
                BasicTextField(
                    value = input, onValueChange = { input = it }, maxLines = 2,
                    textStyle = TextStyle(fontFamily = Lore.font, color = Lore.ink, fontSize = Lore.body, lineHeight = 24.sp),
                    cursorBrush = SolidColor(Lore.accent), modifier = Modifier.fillMaxWidth(),
                )
            }
            IconCircle(label = "추가", enabled = input.isNotBlank(), filled = true, onClick = {
                val text = input.trim(); input = ""
                scope.launch { DiaryClient.addTodo(context, text); reload() }
            }) { Icon(Lucide.Up, contentDescription = null, tint = if (input.isNotBlank()) Lore.onAccent else Lore.sub, modifier = Modifier.size(22.dp)) }
        }
    }
}

/** 기록에서 찾은 제안: 추가하면 할 일이 되고, 제외하면 다시 올리지 않는다. */
@Composable
private fun ProposedRow(item: DiaryClient.Todo, onAccept: () -> Unit, onDismiss: () -> Unit, onEdit: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(Lore.radius)).background(Lore.card).padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 6.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().clickable(onClickLabel = "이름 고치기", role = Role.Button, onClick = onEdit).padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(item.title, style = MaterialTheme.typography.titleSmall, color = Lore.ink)
            Meta(item)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onAccept, shape = MaterialTheme.shapes.small) { Text("추가") }
            OutlinedButton(onClick = onDismiss, shape = MaterialTheme.shapes.small) { Text("제외") }
        }
    }
}

/** 어디서 찾았고 언제까지인지. 기한이 오늘이거나 지났으면 강조한다. */
@Composable
private fun Meta(item: DiaryClient.Todo) {
    val meta = listOf(item.source, item.due).filter { it.isNotBlank() }.joinToString(" · ")
    if (meta.isEmpty()) return
    val due = runCatching { LocalDate.parse(item.due) }.getOrNull()
    val late = due != null && !due.isAfter(LocalDate.now())
    Text(meta, style = MaterialTheme.typography.bodySmall, color = if (late) Lore.danger else Lore.sub)
}

@Composable
private fun TodoRow(item: DiaryClient.Todo, done: Boolean, onToggle: () -> Unit, onDismiss: (() -> Unit)?, onEdit: (() -> Unit)? = null) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier.size(Lore.touch).clip(CircleShape).clickable(onClick = onToggle)
                .semantics { contentDescription = if (done) "다시 열기" else "끝냈어요" },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier.size(22.dp).clip(RoundedCornerShape(6.dp))
                    .then(if (done) Modifier.background(Lore.sub) else Modifier.border(2.dp, Lore.edge, RoundedCornerShape(6.dp))),
                contentAlignment = Alignment.Center,
            ) { if (done) Icon(Lucide.Check, contentDescription = null, tint = Lore.ground, modifier = Modifier.size(15.dp)) }
        }
        Column(
            modifier = Modifier.weight(1f)
                .then(if (onEdit != null) Modifier.clickable(onClick = onEdit).semantics { contentDescription = "이름 고치기" } else Modifier)
                .padding(vertical = 8.dp, horizontal = 6.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                item.title, fontSize = Lore.body, lineHeight = 24.sp,
                color = if (done) Lore.sub else Lore.ink, textDecoration = if (done) TextDecoration.LineThrough else null,
            )
            if (done && item.auto) Text("답장을 보내서 자동으로 끝냈어요", fontSize = Lore.small, color = Lore.sub)
            if (!done) Meta(item)
        }
        if (onDismiss != null) {
            Box(
                modifier = Modifier.size(Lore.touch).clip(CircleShape).clickable(onClick = onDismiss).semantics { contentDescription = "지우기" },
                contentAlignment = Alignment.Center,
            ) { Icon(Lucide.Close, contentDescription = null, tint = Lore.sub, modifier = Modifier.size(18.dp)) }
        }
    }
    HorizontalDivider(color = Lore.line)
}
