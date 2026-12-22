package com.lorelog

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/* 화면들이 함께 쓰는 부품. 색과 글자는 토큰(Theme.kt)에서만 읽는다. */

/** 화면의 제목 줄. 왼쪽 [onBack] 이 있으면 뒤로 버튼, 오른쪽에 [actions]. */
@Composable
internal fun ScreenHeader(title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = if (onBack == null) 20.dp else 4.dp, end = 8.dp, top = 8.dp, bottom = 4.dp).heightIn(min = Lore.touch),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) IconAction(Lucide.Back, "뒤로", onClick = onBack)
        Text(title, style = MaterialTheme.typography.titleLarge, color = Lore.ink, modifier = Modifier.weight(1f).semantics { heading() })
        actions()
    }
}

/** 테두리 없는 아이콘 버튼. 누르는 영역은 48dp. */
@Composable
internal fun IconAction(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier = Modifier.size(Lore.touch).clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, contentDescription = label, tint = if (enabled) Lore.ink else Lore.line, modifier = Modifier.size(22.dp)) }
}

/** 묶음의 이름. */
@Composable
internal fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = Lore.sub, modifier = Modifier.padding(top = 12.dp).semantics { heading() })
}

/** 수집 중단·연결 오류를 알리고 바로 조치하는 자리. */
@Composable
internal fun Alert(title: String, detail: String, action: String? = null, onAction: () -> Unit = {}) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(Lore.radius)).background(Lore.colors.errorContainer).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Lucide.Warning, contentDescription = null, tint = Lore.danger, modifier = Modifier.size(20.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = Lore.danger)
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = Lore.ink)
        }
        if (action != null) {
            Button(
                onClick = onAction, shape = MaterialTheme.shapes.small,
                colors = ButtonDefaults.buttonColors(containerColor = Lore.danger, contentColor = Lore.colors.onError),
            ) { Text(action) }
        }
    }
}

/** 설정의 한 줄: 아이콘, 이름, 지금 값, 화살표. */
@Composable
internal fun SettingRow(title: String, value: String = "", icon: ImageVector? = null, danger: Boolean = false, onClick: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)) {
        Row(
            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (icon != null) Icon(icon, contentDescription = null, tint = Lore.sub, modifier = Modifier.size(20.dp))
            Text(title, style = MaterialTheme.typography.bodyLarge, color = Lore.ink, modifier = Modifier.weight(1f))
            if (value.isNotEmpty()) Text(value, style = MaterialTheme.typography.bodySmall, color = if (danger) Lore.danger else Lore.sub)
            Icon(Lucide.Right, contentDescription = null, tint = Lore.sub, modifier = Modifier.size(18.dp))
        }
        HorizontalDivider(color = Lore.line)
    }
}

internal enum class Tab(val label: String) { RECORDS("기록"), SCHEDULE("일정"), TODOS("할 일"), ASK("질문"), SETTINGS("설정") }

/** 하단 탭. 다섯 화면을 언제나 한 번에 연다. */
@Composable
internal fun TabBar(selected: Tab, todos: Int, onSelect: (Tab) -> Unit) {
    Column {
        HorizontalDivider(color = Lore.line)
        Row(modifier = Modifier.fillMaxWidth().background(Lore.ground)) {
            Tab.entries.forEach { tab ->
                val on = tab == selected
                val icon = when (tab) {
                    Tab.RECORDS -> Lucide.Clock
                    Tab.SCHEDULE -> Lucide.Calendar
                    Tab.TODOS -> Lucide.Todo
                    Tab.ASK -> Lucide.Chat
                    Tab.SETTINGS -> Lucide.Sliders
                }
                Column(
                    modifier = Modifier.weight(1f).selectable(selected = on, role = Role.Tab, onClick = { onSelect(tab) }).padding(top = 8.dp, bottom = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Box(contentAlignment = Alignment.TopEnd, modifier = Modifier.size(width = 44.dp, height = 24.dp)) {
                        Icon(icon, contentDescription = null, tint = if (on) Lore.accent else Lore.sub, modifier = Modifier.size(22.dp).align(Alignment.Center))
                        if (tab == Tab.TODOS && todos > 0) Badge(todos)
                    }
                    Text(
                        tab.label, style = MaterialTheme.typography.labelSmall, color = if (on) Lore.accent else Lore.sub,
                        fontWeight = if (on) androidx.compose.ui.text.font.FontWeight.SemiBold else null,
                    )
                }
            }
        }
    }
}

@Composable
private fun Badge(count: Int) {
    Box(
        modifier = Modifier.defaultMinSize(minWidth = 16.dp, minHeight = 16.dp).clip(CircleShape).background(Lore.accent).padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) { Text(if (count > 99) "99+" else "$count", style = MaterialTheme.typography.labelSmall, color = Lore.onAccent) }
}

/** 입력칸의 겉모양(질문, 할 일 추가). */
@Composable
internal fun InputBar(content: @Composable RowScope.() -> Unit) {
    val shape = RoundedCornerShape(Lore.radius)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(shape).background(Lore.card).border(1.dp, Lore.line, shape).padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
    )
}

/** 화면 가운데 줄의 안내(불러오는 중, 비어 있음, 오류). 오류면 [onRetry] 로 다시 시도한다. */
@Composable
internal fun Notice(text: String, onRetry: (() -> Unit)? = null) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(text, style = MaterialTheme.typography.bodySmall, color = Lore.sub, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (onRetry != null) androidx.compose.material3.OutlinedButton(onClick = onRetry, shape = MaterialTheme.shapes.small) { Text("다시 시도") }
    }
}
