package com.lorelog

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lorelog.collect.CollectorPrefs
import com.lorelog.collect.UsageAccess

/**
 * 수집 항목 하나의 상태. [on] 은 사용자가 켜 둔 항목인지, [granted] 는 필요한 권한이 있는지.
 * 켜 두었는데 권한이 없으면([blocked]) 수집이 중단된 것이므로 화면이 알린다. 직접 끈 것은 알리지 않는다.
 */
internal data class Collector(val key: String, val label: String, val on: Boolean, val granted: Boolean) {
    val blocked: Boolean get() = on && !granted
    val collecting: Boolean get() = on && granted
}

/** 알림은 켜고 끄는 설정이 따로 없고 시스템의 알림 접근 권한이 곧 스위치다. */
internal const val NOTIFICATION = "notification"

internal object CollectStatus {
    fun of(context: Context): List<Collector> {
        fun has(vararg permissions: String) =
            permissions.any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
        return CollectorPrefs.ALL.map { (key, label) ->
            val granted = when (key) {
                CollectorPrefs.VOICE -> has(Manifest.permission.RECORD_AUDIO)
                CollectorPrefs.SCREEN -> screenGranted(context)
                CollectorPrefs.APPS -> UsageAccess.isGranted(context)
                CollectorPrefs.LOCATION -> has(Manifest.permission.ACCESS_FINE_LOCATION)
                CollectorPrefs.COMMS -> has(Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_SMS)
                CollectorPrefs.CALENDAR -> has(Manifest.permission.READ_CALENDAR)
                CollectorPrefs.CONTACTS -> has(Manifest.permission.READ_CONTACTS)
                else -> true
            }
            Collector(key, label, CollectorPrefs.enabled(context, key), granted)
        } + Collector(NOTIFICATION, "알림", on = true, granted = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName))
    }

    fun screenGranted(context: Context): Boolean {
        val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.contains("${context.packageName}/") && enabled.contains("ScreenContentService")
    }

    /** 항목의 권한을 켜는 시스템 화면. 일반 권한은 앱 정보에서 켠다(한 번 거부하면 앱에서 다시 물을 수 없다). */
    fun openPermission(context: Context, key: String) {
        val intent = when (key) {
            CollectorPrefs.SCREEN -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            CollectorPrefs.APPS -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            NOTIFICATION -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            else -> return openAppInfo(context)
        }
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun openAppInfo(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** 처음 시작할 때 한꺼번에 묻는 권한 중 아직 없는 것. */
    fun missing(context: Context): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.READ_CALL_LOG)
        add(Manifest.permission.READ_SMS)
        add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.READ_CALENDAR)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
    }.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
}

/** 수집 항목의 상태와, 스위치를 바꾼 뒤 다시 읽게 하는 함수. 설정에서 권한을 켜고 돌아오면(화면이 다시 보일 때) 다시 읽는다. */
@Composable
internal fun rememberCollectors(): Pair<List<Collector>, () -> Unit> {
    val context = LocalContext.current
    var read by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) read++ }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return remember(read) { CollectStatus.of(context) } to { read++ }
}

/** 기록을 시작하는 함수. 없는 권한은 먼저 한 번에 묻고, 마이크만 허용해도 시작한다. */
@Composable
internal fun rememberStart(): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            LoggerService.start(context)
        }
    }
    return {
        val needed = CollectStatus.missing(context)
        if (needed.isEmpty()) LoggerService.start(context) else launcher.launch(needed.toTypedArray())
    }
}
