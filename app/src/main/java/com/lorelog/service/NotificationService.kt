package com.lorelog.service

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.lorelog.LoggerService
import com.lorelog.collect.MessengerMessages
import com.lorelog.collect.SensitiveApps
import com.lorelog.data.LogRepository

/**
 * 받은 알림 수집. NotificationListenerService 로 올라오는 알림의 제목·본문을 기록한다.
 * - '기록 중'일 때만 수집.
 * - 제외 목록(은행·결제 등)·포그라운드 서비스 알림은 건너뛴다.
 * - 상시(ongoing) 알림(충전·음악·내비처럼 자주 갱신)은 버리지 않고 제목 기준으로 길게 스로틀해
 *   도배를 막는다(= 정보는 남되 가끔만). 일반 알림은 동일 내용 반복만 중복 제거.
 * - 메신저 알림(MessagingStyle)은 안의 메시지 목록을 한 건씩 남긴다([MessengerMessages]). 대화방마다 기록한 마지막
 *   시각을 저장해 두어, 같은 메시지가 담긴 알림이 다시 올라와도 한 번만 남긴다.
 * 사용자가 설정 > 알림 접근에서 직접 켜야 동작한다.
 */
class NotificationService : NotificationListenerService() {

    private val labelCache = HashMap<String, String>()
    private val recent = HashMap<String, Long>()

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (!LoggerService.isRunning.value) return

        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return
        if (SensitiveApps.isExcluded(this, pkg)) return

        val notification = sbn.notification ?: return
        val flags = notification.flags
        if (flags and Notification.FLAG_FOREGROUND_SERVICE != 0) return
        val ongoing = flags and Notification.FLAG_ONGOING_EVENT != 0

        if (!ongoing && messengerRows(sbn, notification, pkg)) return

        val extras = notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
        if (title.isEmpty() && text.isEmpty()) return

        val now = System.currentTimeMillis()
        // 상시 알림: 제목만으로 묶어 길게 스로틀(충전 %처럼 본문만 바뀌며 쏟아지는 것 방지).
        // 일반 알림: 동일 내용(제목+본문) 짧게 중복 제거.
        val key = if (ongoing) "$pkg|$title" else "$pkg|$title|$text"
        val window = if (ongoing) ONGOING_THROTTLE_MS else DEDUPE_MS
        val last = recent[key]
        if (last != null && now - last < window) return
        recent[key] = now
        if (recent.size > 200) {
            val cutoff = now - ONGOING_THROTTLE_MS
            recent.entries.removeAll { it.value < cutoff }
        }

        LogRepository.addNotification(pkg, label(pkg), title, text, now)
    }

    /** 메신저 알림이면 메시지마다 남기고 true. 메시지 목록이 없는 알림이면 false(제목·본문으로 남긴다). */
    private fun messengerRows(sbn: StatusBarNotification, notification: Notification, pkg: String): Boolean {
        val style = try {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        } catch (e: RuntimeException) {
            null
        } ?: return false
        if (style.messages.isEmpty()) return false
        val room = style.conversationTitle?.toString()
        val messages = style.messages.map {
            MessengerMessages.Msg(it.person?.name?.toString(), it.text?.toString().orEmpty(), it.timestamp)
        }
        // 방 이름이 암호화되지 않은 설정 파일에 남지 않도록 해시로 둔다.
        val key = sha256(MessengerMessages.roomKey(pkg, room, sbn.tag ?: sbn.id.toString()))
        val prefs = getSharedPreferences(SEEN_PREFS, MODE_PRIVATE)
        val result = MessengerMessages.rows(messages, room, style.isGroupConversation, prefs.getLong(key, 0L))
        val app = label(pkg)
        result.rows.forEach { LogRepository.addNotification(pkg, app, it.title, it.text, it.timeMs) }
        prefs.edit().putLong(key, result.lastSeenMs).apply()
        return true
    }

    private fun sha256(s: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun label(pkg: String): String = labelCache.getOrPut(pkg) {
        try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            pkg
        }
    }

    private companion object {
        const val DEDUPE_MS = 60_000L          // 일반 알림 동일 내용 중복 제거 창
        const val ONGOING_THROTTLE_MS = 600_000L // 상시 알림(충전 등) 제목 기준 10분에 1회
        const val SEEN_PREFS = "messenger_seen"   // 대화방마다 기록한 마지막 메시지 시각
    }
}
