package com.lorelog.service

import android.accessibilityservice.AccessibilityService
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.lorelog.LoggerService
import com.lorelog.collect.ChatScreen
import com.lorelog.collect.CollectorPrefs
import com.lorelog.collect.SensitiveApps
import com.lorelog.data.LogRepository

/**
 * 앱 내 화면 내용 수집. 화면이 바뀔 때(typeWindowStateChanged)만 받아,
 * 잠깐 뒤에(디바운스) 한 번만 화면 텍스트를 읽는다. 고빈도 'typeWindowContentChanged'는
 * 받지 않으므로 영상 재생·내비 같은 화면에서도 부담이 적다.
 * - '기록 중'이고 화면 수집 설정이 켜져 있을 때만.
 * - 제외 목록(은행·결제 등) 앱은 건너뛴다. 사용자가 설정 > 접근성에서 직접 켜야 동작한다.
 * - 메신저([ChatScreen.MESSENGERS])는 채팅방 안에서 화면이 바뀔 때(새 메시지, 스크롤)도 읽는다. 이때는 글자와 위치를
 *   함께 남겨([LogRepository.addChatScreen]) 서랍이 보낸 사람과 내 메시지를 가린다. 글자가 같으면 남기지 않는다.
 */
class ScreenContentService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private val labelCache = HashMap<String, String>()
    private var lastPackage = ""
    private var lastText = ""
    private var pendingPackage = ""

    private val captureRunnable = Runnable { capture(pendingPackage) }
    private var chatPackage = ""
    private var lastChat: List<ChatScreen.Node> = emptyList()
    private val chatRunnable = Runnable { captureChat(chatPackage) }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return
        if (pkg in ChatScreen.MESSENGERS) {
            // 채팅방 안의 변화는 잦으므로 잠잠해진 뒤 한 번만 읽는다.
            chatPackage = pkg
            main.removeCallbacks(chatRunnable)
            main.postDelayed(chatRunnable, CHAT_DELAY_MS)
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        // 화면이 자리 잡을 시간을 조금 준 뒤 한 번만 읽는다(연속 전환은 마지막 것만).
        pendingPackage = pkg
        main.removeCallbacks(captureRunnable)
        main.postDelayed(captureRunnable, CAPTURE_DELAY_MS)
    }

    override fun onInterrupt() {
        main.removeCallbacks(captureRunnable)
        main.removeCallbacks(chatRunnable)
    }

    private fun captureChat(pkg: String) {
        if (pkg.isEmpty()) return
        if (!LoggerService.isRunning.value) return
        if (!CollectorPrefs.enabled(this, CollectorPrefs.SCREEN)) return
        if (SensitiveApps.isExcluded(this, pkg)) return
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != pkg) {
            try { root.recycle() } catch (_: Exception) {}
            return
        }
        val screen = Rect().also { root.getBoundsInScreen(it) }
        val nodes = ArrayList<ChatScreen.Node>()
        collectNodes(root, nodes, 0)
        try { root.recycle() } catch (_: Exception) {}
        if (nodes.isEmpty() || ChatScreen.sameText(nodes, lastChat)) return
        lastChat = nodes
        LogRepository.addChatScreen(pkg, label(pkg), ChatScreen.encode(nodes, screen.width(), screen.height()), System.currentTimeMillis())
    }

    /** 보이는 글자 조각과 화면 위 위치를 모은다. 노드 수·깊이를 제한한다. */
    private fun collectNodes(node: AccessibilityNodeInfo?, out: MutableList<ChatScreen.Node>, depth: Int) {
        if (node == null || depth > MAX_DEPTH || out.size >= ChatScreen.MAX_NODES) return
        val text = node.text?.toString()?.trim().orEmpty()
        // 입력 칸(아직 보내지 않은 글)은 남기지 않는다.
        if (text.isNotEmpty() && node.isVisibleToUser && !node.isEditable) {
            val r = Rect().also { node.getBoundsInScreen(it) }
            out.add(ChatScreen.Node(text, r.left, r.top, r.right, r.bottom))
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            collectNodes(child, out, depth + 1)
            try { child?.recycle() } catch (_: Exception) {}
        }
    }

    private fun capture(pkg: String) {
        if (pkg.isEmpty() || pkg == packageName) return
        if (!LoggerService.isRunning.value) return
        if (!CollectorPrefs.enabled(this, CollectorPrefs.SCREEN)) return
        if (SensitiveApps.isExcluded(this, pkg)) return

        val root = rootInActiveWindow ?: return
        val text = buildString { collectText(root, this, 0) }.trim().take(MAX_LEN)
        try { root.recycle() } catch (_: Exception) {}
        if (text.isEmpty()) return
        if (pkg == lastPackage && text == lastText) return

        lastPackage = pkg
        lastText = text
        LogRepository.addScreen(pkg, label(pkg), text, System.currentTimeMillis())
    }

    /** 노드 트리를 훑어 보이는 텍스트를 모은다. 노드 수·깊이를 제한한다. */
    private fun collectText(node: AccessibilityNodeInfo?, sb: StringBuilder, depth: Int) {
        if (node == null || depth > MAX_DEPTH || sb.length > MAX_LEN) return
        val piece = node.text?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
            ?: node.contentDescription?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
        if (piece != null && !sb.contains(piece)) {
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(piece)
        }
        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i)
            collectText(child, sb, depth + 1)
            try { child?.recycle() } catch (_: Exception) {}
        }
    }

    private fun label(pkg: String): String = labelCache.getOrPut(pkg) {
        try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            pkg
        }
    }

    companion object {
        private const val CAPTURE_DELAY_MS = 700L
        private const val CHAT_DELAY_MS = 1500L
        private const val MAX_LEN = 2000
        private const val MAX_DEPTH = 40
    }
}
