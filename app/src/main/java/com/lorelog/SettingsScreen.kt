package com.lorelog

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lorelog.collect.AudioPrefs
import com.lorelog.collect.CallRecordingImporter
import com.lorelog.collect.CollectorPrefs
import com.lorelog.collect.PendingVoice
import com.lorelog.collect.RecordingVoiceCollector
import com.lorelog.data.LogRepository
import com.lorelog.net.ConnectCode
import com.lorelog.net.ConnectionCheck
import com.lorelog.net.EndpointConfig
import com.lorelog.net.UpdateChecker
import com.lorelog.work.PushPrefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/** 설정 안의 화면들. [title] 이 화면의 제목이다. */
internal enum class SettingsPage(val title: String) {
    COLLECT("수집 상태"), VOICE("음성"), SERVER("서버 연결"), CALL("통화 녹음 가져오기"), REMINDER("하루 요약 알림"),
    SENDERS("요약에 쓰는 메신저"), NOTIFICATION("알림·표시"), EXPORT("내보내기·삭제"), VERSION("버전·업데이트")
}

/**
 * 설정. 첫 화면은 기록 상태와 항목 목록이고([page] 가 null), 누르면 그 항목의 화면으로 들어간다.
 * 수집이 중단된 항목이 있으면 첫 화면 맨 위에서 알린다.
 */
@Composable
internal fun SettingsScreen(page: SettingsPage?, onPage: (SettingsPage?) -> Unit) {
    val context = LocalContext.current
    val running by LoggerService.isRunning.collectAsStateWithLifecycle()
    val status by LogRepository.status.collectAsStateWithLifecycle()
    val (collectors, reread) = rememberCollectors()

    val coroutineScope = rememberCoroutineScope()
    var showDeleteDialog by remember { mutableStateOf(false) }
    var endpointUrl by remember { mutableStateOf(EndpointConfig.url(context) ?: "") }
    var endpointToken by remember { mutableStateOf(EndpointConfig.token(context) ?: "") }
    var showToken by remember { mutableStateOf(false) }
    var connectCode by remember { mutableStateOf("") }
    // 서버 연결 화면에서 저장한 뒤 결과(저장됨 → 연결 확인 결과)를 그 자리에 보여준다
    var serverNote by remember { mutableStateOf("") }
    fun savedThenCheck(saved: String) {
        serverNote = "$saved 서버에 닿는지 확인하는 중…"
        coroutineScope.launch { serverNote = "$saved " + ConnectionCheck.run(context).message }
    }
    var wifiOnly by remember { mutableStateOf(PushPrefs.wifiOnly(context)) }
    var update by remember { mutableStateOf<UpdateChecker.Result?>(null) }
    var checking by remember { mutableStateOf(false) }
    var btMic by remember { mutableStateOf(AudioPrefs.btMic(context)) }
    var micClean by remember { mutableStateOf(AudioPrefs.micClean(context)) }
    var callFolder by remember { mutableStateOf(CallRecordingImporter.folder(context)?.toString()) }
    val callFolderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            CallRecordingImporter.setFolder(context, uri)
            callFolder = uri.toString()
            LogRepository.setStatus("통화 녹음 폴더 지정됨")
        }
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("전체 삭제") },
            text = { Text("이 기기에 쌓인 모든 기록을 지웁니다. 되돌릴 수 없습니다.") },
            confirmButton = {
                TextButton(onClick = {
                    LogRepository.deleteAll(context)
                    showDeleteDialog = false
                }) { Text("삭제") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) { Text("취소") }
            },
        )
    }

    // 상태 줄의 안내는 잠깐만 보인다. 지난 오류가 계속 남아 있으면 지금 일처럼 보인다.
    LaunchedEffect(status) {
        if (status.isNotEmpty()) {
            kotlinx.coroutines.delay(8_000)
            if (LogRepository.status.value == status) LogRepository.setStatus("")
        }
    }
    var hideNotif by remember { mutableStateOf(NotifPrefs.hide(context)) }
    var overlayBadge by remember { mutableStateOf(NotifPrefs.overlay(context)) }

    BackHandler(enabled = page != null) { onPage(null) }
    Column(modifier = Modifier.fillMaxSize().background(Lore.ground)) {
        ScreenHeader(page?.title ?: "설정", onBack = if (page != null) ({ onPage(null) }) else null)
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(remember(page) { ScrollState(0) }).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (status.isNotEmpty()) Text(status, color = Lore.sub, style = MaterialTheme.typography.bodySmall)
            when (page) {
                null -> Overview(running, collectors, callFolder != null, onPage)
                SettingsPage.COLLECT -> CollectPage(collectors, reread)
                SettingsPage.REMINDER -> DiaryReminderSettings()
                SettingsPage.SENDERS -> DiarySenderSettings()
                SettingsPage.CALL -> {
                Text(
                    "라이브 통화는 OS가 막습니다. 전화앱 설정에서 '통화 자동 녹음'을 켜 두고, " +
                        "그 저장 폴더(예: 내장메모리 Recordings/Call)를 지정하면 새 녹음을 전사합니다. " +
                        "전사는 서버가 합니다. 서버에 닿지 않으면 다음 확인 때 다시 보냅니다. 15분마다 새 녹음을 확인합니다.",
                    style = MaterialTheme.typography.bodySmall, color = Lore.sub,
                )
                Text(
                    if (callFolder != null) "지정됨: ${Uri.decode(callFolder)}" else "폴더 미지정",
                    style = MaterialTheme.typography.bodySmall, color = Lore.sub,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { callFolderPicker.launch(null) }) { Text("통화 녹음 폴더 선택") }
                    OutlinedButton(onClick = {
                        LogRepository.setStatus("통화 녹음 가져오는 중…")
                        coroutineScope.launch { CallRecordingImporter.importNew(context) }
                    }) { Text("지금 가져오기") }
                }
                }
                SettingsPage.NOTIFICATION -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("알림 숨기기 (가능한 만큼)", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = hideNotif,
                        onCheckedChange = {
                            hideNotif = it
                            NotifPrefs.setHide(context, it)
                            LoggerService.reapply(context)
                            LoggerService.showIdle(context)
                        },
                    )
                }
                Text(
                    "멈춤 알림은 숨겨집니다. 기록 중 알림은 OS 규칙상 완전히 못 숨기고 최소화만 됩니다" +
                        "(상태바 아이콘 없이 알림창 맨 아래로).",
                    style = MaterialTheme.typography.bodySmall, color = Lore.sub,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("플로팅 '감시중' 배지 (다른 앱 위에)", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = overlayBadge,
                        onCheckedChange = {
                            overlayBadge = it
                            NotifPrefs.setOverlay(context, it)
                            if (it && !Settings.canDrawOverlays(context)) {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}"),
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                            LoggerService.reapply(context)
                        },
                    )
                }
                TextButton(onClick = {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}"),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }) { Text("다른 앱 위에 표시 허용") }
                }
                SettingsPage.EXPORT -> {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        coroutineScope.launch {
                            val file = LogRepository.exportToFile(context)
                            val uri = FileProvider.getUriForFile(
                                context, "${context.packageName}.fileprovider", file,
                            )
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "application/json"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(
                                Intent.createChooser(send, "LoreLog 내보내기")
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    }) { Text("JSON 파일로 공유") }
                    OutlinedButton(onClick = {
                        LogRepository.setStatus("폴더에 쓰는 중…")
                        coroutineScope.launch {
                            val n = LogRepository.exportIncremental(context)
                            LogRepository.setStatus(if (n > 0) "폴더에 새 기록 ${n}줄 추가됨" else "폴더에 추가할 새 기록 없음")
                        }
                    }) { Text("폴더에 새 기록 추가") }
                    OutlinedButton(onClick = { showDeleteDialog = true }) { Text("전체 삭제", color = Lore.danger) }
                }
                Text(
                    "JSON 공유: 전체 기록을 파일 하나로 다른 앱에 보냅니다(복사본).\n" +
                        "폴더에 추가: 지난번 이후 새 기록만 앱 전용 폴더에 이어 씁니다(매일 자동).\n" +
                        "내보낸 기록은 보관 음성이 지워지고 30일 뒤 정리됩니다.",
                    style = MaterialTheme.typography.bodySmall, color = Lore.sub,
                )
                }
                SettingsPage.SERVER -> {
                Text("기록을 서버로 보내는 주소입니다. 음성 전사와 하루 요약도 같은 주소와 토큰을 씁니다.", style = MaterialTheme.typography.bodySmall, color = Lore.sub)
                Text(
                    "데스크톱 앱의 '처음 설정' ④ 폰 연결에서 '연결 코드 보기' → 복사한 한 줄을 여기에 붙여 넣으면 주소와 토큰이 채워집니다. " +
                        "같은 와이파이에 있거나, 폰과 PC 모두 Tailscale에 같은 계정으로 로그인해 두세요. 코드에는 토큰이 들어 있으니 남에게 보내지 마세요.",
                    style = MaterialTheme.typography.bodySmall, color = Lore.sub,
                )
                OutlinedTextField(
                    value = connectCode,
                    onValueChange = { connectCode = it },
                    label = { Text("연결 코드 붙여 넣기") },
                    placeholder = { Text("lorelog://connect?…") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(enabled = connectCode.isNotBlank(), onClick = {
                    when (val r = ConnectCode.parse(connectCode)) {
                        is ConnectCode.Parsed.Ok -> {
                            endpointUrl = r.url
                            endpointToken = r.token
                            EndpointConfig.set(context, r.url, r.token)
                            connectCode = ""
                            savedThenCheck("연결 코드로 주소와 토큰을 저장했어요.")
                        }
                        is ConnectCode.Parsed.Bad -> serverNote = "⚠ " + r.reason
                    }
                }) { Text("코드로 채우고 저장") }
                Text("또는 직접 넣기", style = MaterialTheme.typography.labelMedium)
                OutlinedTextField(
                    value = endpointUrl,
                    onValueChange = { endpointUrl = it },
                    label = { Text("서버 주소 (엔드포인트 URL)") },
                    singleLine = true,
                    // 같은 와이파이 주소: 암호화 없이 간다는 것을 주소 칸 바로 아래에 둔다
                    supportingText = if (ConnectCode.overSameWifi(endpointUrl)) {
                        { Text(ConnectCode.SAME_WIFI_NOTE) }
                    } else {
                        null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endpointToken,
                    onValueChange = { endpointToken = it },
                    label = { Text("토큰 (선택)") },
                    singleLine = true,
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { TextButton(onClick = { showToken = !showToken }) { Text(if (showToken) "숨김" else "표시") } },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val problem = ConnectCode.manualProblem(endpointUrl)
                        if (problem != null) {
                            serverNote = "⚠ $problem"
                        } else {
                            EndpointConfig.set(context, endpointUrl, endpointToken)
                            savedThenCheck("저장했어요.")
                        }
                    }) { Text("저장") }
                    OutlinedButton(onClick = {
                        coroutineScope.launch {
                            val n = LogRepository.pushToHttp(context, userAsked = true)
                            serverNote = when (n) {
                                -1 -> "⚠ 서버 주소가 없어요. 먼저 주소를 넣고 저장하세요."
                                -2 -> when (val c = ConnectionCheck.run(context)) {
                                    ConnectionCheck.Result.Connected -> "⚠ 서버에는 닿지만 보내기가 실패했어요. 잠시 뒤 다시 눌러 주세요."
                                    else -> "⚠ 보내지 못했어요. " + c.message.removePrefix("⚠ ")
                                }
                                else -> "✓ ${n}건을 서버로 보냈어요."
                            }
                        }
                    }) { Text("지금 전송") }
                }
                if (serverNote.isNotEmpty()) {
                    Text(
                        serverNote,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (serverNote.startsWith("⚠")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("와이파이에 연결됐을 때만 보내기", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = wifiOnly,
                        onCheckedChange = {
                            wifiOnly = it
                            PushPrefs.setWifiOnly(context, it)
                        },
                    )
                }
                Text(
                    "기록과 음성(녹음·통화 녹음)의 자동 전송을 데이터 요금이 없는 망(와이파이)에서만 합니다. 그동안은 폰에 쌓여 있다가 와이파이에 붙으면 보냅니다. '지금 전송', '밀린 음성 전사', 말하기는 바로 보냅니다.",
                    style = MaterialTheme.typography.bodySmall, color = Lore.sub,
                )
                }
                SettingsPage.VERSION -> {
                Text("현재 버전 ${UpdateChecker.currentVersion(context)}", style = MaterialTheme.typography.bodySmall, color = Lore.sub)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        enabled = !checking,
                        onClick = {
                            checking = true
                            LogRepository.setStatus("업데이트 확인 중…")
                            coroutineScope.launch {
                                val r = UpdateChecker.check(context)
                                update = r
                                checking = false
                                LogRepository.setStatus(
                                    when {
                                        r == null -> "업데이트 확인 실패(네트워크·제한)"
                                        r.newer -> "새 버전 ${r.latest} 있음 (현재 ${r.current})"
                                        else -> "최신 버전입니다 (${r.current})"
                                    },
                                )
                            }
                        },
                    ) { Text(if (checking) "확인 중…" else "업데이트 확인") }
                    update?.let { u ->
                        if (u.newer) {
                            Button(onClick = {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(u.apkUrl ?: u.pageUrl))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }) { Text("${u.latest} 받기") }
                        }
                    }
                }
                }
                SettingsPage.VOICE -> {
                Text(
                    "녹음은 VAD로 말할 때만, 화면 꺼져도 유지됩니다. 폰은 전사하지 않습니다. 말소리는 서버로 보내 서버에서 고른 음성 모델로 전사합니다. " +
                        "서버에 닿지 않으면 음성파일(voice_pending)로 쌓였다가 닿으면 보냅니다.",
                    style = MaterialTheme.typography.bodySmall, color = Lore.sub,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("블루투스 이어폰 마이크로 녹음", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = btMic,
                        onCheckedChange = {
                            btMic = it
                            AudioPrefs.setBtMic(context, it)
                            LoggerService.reapply(context)
                        },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("마이크 보정 (잡음 억제 · 자동 음량)", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = micClean,
                        onCheckedChange = {
                            micClean = it
                            AudioPrefs.setMicClean(context, it)
                            LoggerService.reapply(context)
                        },
                    )
                }
                Text(
                    "기기 내장 효과(NoiseSuppressor·AutomaticGainControl)를 녹음에 붙입니다. 배경 소음이 줄고 멀리서 하는 말이 커집니다. " +
                        "소리가 이상하게 뭉개지면 끄세요. 기기마다 지원이 다릅니다.",
                    style = MaterialTheme.typography.bodySmall, color = Lore.sub,
                )
                Text(
                    if (EndpointConfig.isConfigured(context)) "✓ 서버 주소 있음 — '서버 연결'의 주소와 토큰을 그대로 씁니다."
                    else "⚠ '서버 연결'에 주소가 없어 전사가 안 됩니다(음성은 쌓아 둡니다). 주소와 토큰을 넣으세요.",
                    style = MaterialTheme.typography.bodySmall, color = Lore.sub,
                )

                OutlinedButton(onClick = {
                    LogRepository.setStatus("밀린 음성 전사 중…")
                    coroutineScope.launch {
                        val done = PendingVoice.transcribePending(context)
                        LogRepository.setStatus(
                            if (done > 0) "밀린 음성 ${done}건 전사됨" else "전사할 밀린 음성이 없거나 서버에 닿지 않습니다",
                        )
                    }
                }) { Text("밀린 음성 전사 (${PendingVoice.pendingCount(context)}건 대기)") }
                OutlinedButton(onClick = {
                    coroutineScope.launch {
                        val n = LogRepository.buildConversations(context)
                        LogRepository.setStatus("대화 묶기: ${n}건")
                    }
                }) { Text("대화 묶기 지금 실행") }
                Text(
                    "음성 조각을 5분 간격으로 대화로 묶고 겹치는 통화·일정으로 참석자를 붙입니다. 15분마다 자동으로 돌며, 못 붙인 대화는 '태그할 대화'에 올라옵니다.",
                    style = MaterialTheme.typography.bodySmall, color = Lore.sub,
                )
                }
            }
            Spacer(Modifier.size(24.dp))
        }
    }
}

/** 설정의 첫 화면. */
@Composable
private fun Overview(running: Boolean, collectors: List<Collector>, callFolderSet: Boolean, onPage: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    val start = rememberStart()
    val blocked = collectors.filter { it.blocked }
    if (blocked.isNotEmpty()) {
        Alert("${blocked.size}개 항목 수집 중단", blocked.joinToString(", ") { it.label }, "보기") { onPage(SettingsPage.COLLECT) }
    }
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(Lore.radius)).background(Lore.card).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(if (running) "기록 중" else "기록 중지됨", style = MaterialTheme.typography.titleSmall, color = Lore.ink)
            Text(
                if (running) "${collectors.size}개 항목 중 ${collectors.count { it.collecting }}개 수집" else "시작해야 새 기록이 쌓입니다.",
                style = MaterialTheme.typography.bodySmall, color = Lore.sub,
            )
        }
        if (running) OutlinedButton(onClick = { LoggerService.stop(context) }, shape = MaterialTheme.shapes.small) { Text("중지") }
        else Button(onClick = start, shape = MaterialTheme.shapes.small) { Text("시작") }
    }
    if (running) MicYield()
    Column {
        SectionTitle("수집")
        SettingRow("수집 상태", if (blocked.isEmpty()) "${collectors.count { it.collecting }}개 수집 중" else "${blocked.size}개 중단", Lucide.Sliders, danger = blocked.isNotEmpty()) { onPage(SettingsPage.COLLECT) }
        SettingRow("음성", "서버에서 전사", Lucide.Mic) { onPage(SettingsPage.VOICE) }
        SettingRow("통화 녹음 가져오기", if (callFolderSet) "폴더 지정됨" else "지정 안 됨", Lucide.Phone) { onPage(SettingsPage.CALL) }
        SectionTitle("서버와 요약")
        SettingRow("서버 연결", if (EndpointConfig.isConfigured(context)) "주소 있음" else "주소 없음", Lucide.Server) { onPage(SettingsPage.SERVER) }
        SettingRow("하루 요약 알림", if (DiaryPrefs.enabled(context)) "%02d:%02d".format(DiaryPrefs.hour(context), DiaryPrefs.minute(context)) else "꺼짐", Lucide.Clock) { onPage(SettingsPage.REMINDER) }
        SettingRow("요약에 쓰는 메신저", icon = Lucide.Chat) { onPage(SettingsPage.SENDERS) }
        SectionTitle("앱")
        SettingRow("알림·표시", icon = Lucide.Bell) { onPage(SettingsPage.NOTIFICATION) }
        SettingRow("내보내기·삭제", icon = Lucide.Archive) { onPage(SettingsPage.EXPORT) }
        SettingRow("버전·업데이트", UpdateChecker.currentVersion(context), Lucide.Up) { onPage(SettingsPage.VERSION) }
    }
}

/** 다른 앱으로 녹음할 때 마이크를 잠시 놓는다. */
@Composable
private fun MicYield() {
    // 다른 앱(음성 녹음·카메라·통화 녹음)이 마이크를 써야 할 때. 녹음·카메라 앱은 열면 자동으로 양보되지만
    // 목록에 없는 앱이나 사용 정보 접근 권한이 없을 때는 여기서 수동으로.
    val yieldedUntil by RecordingVoiceCollector.yieldedUntil.collectAsStateWithLifecycle()
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(yieldedUntil) { while (yieldedUntil > System.currentTimeMillis()) { kotlinx.coroutines.delay(1000); now = System.currentTimeMillis() } }
    val left = yieldedUntil - now
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (left > 0) {
            Text("마이크 양보 중 · ${(left / 60000) + 1}분 남음", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { RecordingVoiceCollector.yieldMic(0) }) { Text("지금 재개") }
        } else {
            OutlinedButton(onClick = { RecordingVoiceCollector.yieldMic() }) { Text("마이크 10분 양보") }
            Text("다른 앱으로 녹음할 때", style = MaterialTheme.typography.bodySmall, color = Lore.sub)
        }
    }
}

/** 항목마다 마지막 기록 시각과 오늘 건수, 켜고 끄는 스위치. 권한이 없어 중단된 항목은 그 자리에서 켠다. */
@Composable
private fun CollectPage(collectors: List<Collector>, reread: () -> Unit) {
    val context = LocalContext.current
    var last by remember { mutableStateOf<Map<String, Pair<Long?, Int>>>(emptyMap()) }
    var unsent by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            val midnight = java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            last = LogRepository.lastCollected(midnight)
            unsent = LogRepository.unsent(context)
            kotlinx.coroutines.delay(30_000)
        }
    }
    Column {
        collectors.forEach { c ->
            CollectorRow(c, last[c.key]) { on ->
                CollectorPrefs.set(context, c.key, on)
                LoggerService.reapply(context)
                reread()
            }
        }
    }
    if (collectors.any { it.blocked && it.key == CollectorPrefs.SCREEN }) {
        Text(
            "접근성 스위치가 회색이면 앱 정보 → ⋮ → '제한된 설정 허용'을 먼저 누르세요. 새 버전 설치나 절전으로 꺼질 수 있고, 배터리를 '제한 없음'으로 두면 덜 꺼집니다.",
            style = MaterialTheme.typography.bodySmall, color = Lore.sub,
        )
        OutlinedButton(onClick = { CollectStatus.openAppInfo(context) }, shape = MaterialTheme.shapes.small) { Text("앱 정보 열기") }
    }
    if (EndpointConfig.isConfigured(context)) Text("서버로 보내지 않은 기록 ${unsent}건", style = MaterialTheme.typography.bodySmall, color = Lore.sub)
}

@Composable
private fun CollectorRow(c: Collector, last: Pair<Long?, Int>?, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    val icon = when (c.key) {
        CollectorPrefs.VOICE -> Lucide.Mic
        CollectorPrefs.SCREEN -> Lucide.Screen
        CollectorPrefs.APPS -> Lucide.Apps
        CollectorPrefs.LOCATION -> Lucide.Pin
        CollectorPrefs.COMMS -> Lucide.Phone
        CollectorPrefs.CALENDAR -> Lucide.Calendar
        CollectorPrefs.CONTACTS -> Lucide.People
        else -> Lucide.Bell
    }
    val at = last?.first
    val state = when {
        c.blocked -> "권한이 꺼져 있음"
        !c.on -> "수집 안 함"
        last == null -> "수집 중"
        at == null -> "아직 기록 없음"
        else -> "마지막 ${ago(at)} · 오늘 ${last.second}건"
    }
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.size(36.dp).clip(MaterialTheme.shapes.small).background(Lore.card), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, tint = Lore.ink, modifier = Modifier.size(18.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(c.label, style = MaterialTheme.typography.titleSmall, color = Lore.ink)
                Text(state, style = MaterialTheme.typography.bodySmall, color = if (c.blocked) Lore.danger else Lore.sub)
            }
            if (c.blocked) TextButton(onClick = { CollectStatus.openPermission(context, c.key) }) { Text("켜기") }
            // 알림은 시스템의 권한이 곧 스위치라 여기서 끄지 않는다
            if (c.key != NOTIFICATION) Switch(checked = c.on, onCheckedChange = onChange)
            else if (!c.blocked) TextButton(onClick = { CollectStatus.openPermission(context, c.key) }) { Text("권한") }
        }
        HorizontalDivider(color = Lore.line)
    }
}

/** "방금 전", "12분 전", "3시간 전", 하루가 넘으면 날짜. */
private fun ago(ms: Long): String {
    val m = (System.currentTimeMillis() - ms) / 60_000
    return when {
        m < 1 -> "방금 전"
        m < 60 -> "${m}분 전"
        m < 24 * 60 -> "${m / 60}시간 전"
        else -> SimpleDateFormat("M월 d일", Locale.KOREAN).format(Date(ms))
    }
}
