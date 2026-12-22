package com.lorelog

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lorelog.audio.VoicePlayer
import com.lorelog.net.DiaryClient
import com.lorelog.net.EndpointConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/** 알림에서 질문 화면을 열라는 요청. 화면이 읽고 나면 false 로 되돌린다. */
internal object DiaryNav {
    val requested = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** 비서 알림(#60)을 눌렀을 때 질문 입력란에 넣을 질문. 화면이 넣고 나면 null. */
    val question = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    fun from(intent: android.content.Intent) {
        if (intent.getBooleanExtra(com.lorelog.work.DiaryReminderWorker.EXTRA_OPEN_DIARY, false)) requested.value = true
        intent.getStringExtra(com.lorelog.work.AheadWorker.EXTRA_ASK)?.takeIf { it.isNotBlank() }?.let {
            question.value = it.take(500)
            requested.value = true
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        DiaryNav.from(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiaryNav.from(intent)
        enableEdgeToEdge()
        setContent {
            LoreTheme { Surface(modifier = Modifier.fillMaxSize()) { App() } }
        }
    }
}

internal val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

/** 앱의 틀: 다섯 탭과 하단 탭. 첫 화면은 기록이고, 다른 탭에서 뒤로 가면 기록으로 온다. */
@Composable
private fun App() {
    val context = LocalContext.current
    var tab by rememberSaveable { mutableStateOf(Tab.RECORDS) }
    var page by rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    var todos by remember { mutableIntStateOf(0) }
    fun settings(to: SettingsPage?) { page = to; tab = Tab.SETTINGS }

    val requested by DiaryNav.requested.collectAsStateWithLifecycle()
    LaunchedEffect(requested) {
        if (requested) { tab = Tab.ASK; DiaryNav.requested.value = false }
    }
    LaunchedEffect(Unit) { DiaryClient.fetchTodos(context)?.let { todos = it.open.size + it.proposed.size } }
    BackHandler(enabled = tab != Tab.RECORDS) { tab = Tab.RECORDS }

    // 여백을 여기서 한 번 소비하므로 안쪽 화면의 safeDrawingPadding 과 imePadding 은 더하지 않는다
    Column(modifier = Modifier.fillMaxSize().background(Lore.ground).safeDrawingPadding()) {
        Box(modifier = Modifier.weight(1f)) {
            when (tab) {
                Tab.RECORDS -> TimelineScreen(
                    onStatus = { settings(SettingsPage.COLLECT) }, onAsk = { tab = Tab.ASK }, onConnect = { settings(SettingsPage.SERVER) },
                )
                // 일정을 누르면 그 일정·건 질문을 입력란에 넣고 질문 탭으로 간다(비서 알림의 EXTRA_ASK 와 같은 길)
                Tab.SCHEDULE -> ScheduleScreen(onAsk = { q ->
                    DiaryNav.question.value = q.take(500)
                    tab = Tab.ASK
                })
                Tab.TODOS -> TodosScreen(onCount = { todos = it })
                Tab.ASK -> ChatScreen(onConnect = { settings(SettingsPage.SERVER) })
                Tab.SETTINGS -> SettingsScreen(page, onPage = { page = it })
            }
        }
        // 글을 쓰는 동안에는 키보드 위에 탭을 두지 않는다
        if (WindowInsets.ime.getBottom(LocalDensity.current) == 0) {
            TabBar(tab, todos, onSelect = { page = null; tab = it })
        }
    }
    ConnectPrompt(onConnect = { settings(SettingsPage.SERVER) })
}

/** 처음 켰을 때 서버 주소가 없으면 한 번 묻는다(#69). '나중에'를 누르면 다시 묻지 않는다(설정의 '서버 연결'은 그대로). */
@Composable
private fun ConnectPrompt(onConnect: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("first_run", android.content.Context.MODE_PRIVATE) }
    var open by remember { mutableStateOf(!EndpointConfig.isConfigured(context) && !prefs.getBoolean("connect_asked", false)) }
    if (!open) return
    val close = { prefs.edit().putBoolean("connect_asked", true).apply(); open = false }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("서버에 연결할까요?") },
        text = {
            Text(
                "기록은 이 폰에 쌓이고, 서버(데스크톱 앱이나 내 서버)에 연결하면 그리로 보냅니다. " +
                    "데스크톱 앱의 '처음 설정' ④에서 연결 코드를 복사해 '서버 연결'에 붙여 넣으세요. " +
                    "폰과 PC가 같은 와이파이에 있거나, 둘 다 Tailscale에 같은 계정으로 로그인해 두어야 합니다.",
            )
        },
        confirmButton = { TextButton(onClick = { close(); onConnect() }) { Text("연결하기") } },
        dismissButton = { TextButton(onClick = close) { Text("나중에") } },
    )
}

/** 음성 조각 옆 "▶ 듣기 / ■ 정지" 버튼. 보관 오디오가 있을 때만 그린다. */
@Composable
internal fun PlayButton(file: File, text: String? = null) {
    val playing by VoicePlayer.playing.collectAsStateWithLifecycle()
    val isThis = playing == file.absolutePath
    TextButton(onClick = { VoicePlayer.toggle(file, text) }) {
        Text(if (isThis) "■ 정지" else "▶ 듣기", style = MaterialTheme.typography.labelMedium)
    }
}
