package com.lorelog.collect

/**
 * 메신저 알림(MessagingStyle) 안의 메시지 목록을 기록 줄로 바꾼다.
 *
 * 카카오톡 같은 메신저는 메시지가 여러 개 쌓이면 알림 하나에 목록으로 담고, 제목·본문(EXTRA_TITLE·EXTRA_TEXT)에는
 * 마지막 것이나 "새 메시지 N개"만 둔다. 그래서 목록을 한 건씩 읽는다.
 * - 같은 알림이 이전 메시지를 담은 채 다시 올라오므로, 대화방마다 이미 기록한 마지막 시각 이후의 메시지만 남긴다.
 * - 보낸 사람이 없는 메시지(알림에서 바로 답한 내 메시지)는 상대 이름으로 셀 수 없으므로 남기지 않는다.
 * - 단톡방이면 제목을 "보낸 사람 (방 이름)"으로 둔다. 1:1이면 보낸 사람만.
 * 안드로이드 API를 쓰지 않으므로 단위 테스트로 확인한다.
 */
object MessengerMessages {
    data class Msg(val sender: String?, val text: String, val timeMs: Long)

    data class Row(val title: String, val text: String, val timeMs: Long)

    /** 남길 줄과, 이 대화방에서 기록한 마지막 시각. */
    data class Result(val rows: List<Row>, val lastSeenMs: Long)

    fun rows(messages: List<Msg>, room: String?, group: Boolean, lastSeenMs: Long): Result {
        val roomName = room?.trim().orEmpty()
        var last = lastSeenMs
        val out = ArrayList<Row>()
        for (m in messages.sortedBy { it.timeMs }) {
            if (m.timeMs <= lastSeenMs) continue
            last = maxOf(last, m.timeMs)
            val sender = m.sender?.trim().orEmpty()
            val text = m.text.trim()
            if (sender.isEmpty() || text.isEmpty()) continue
            val title = if (group && roomName.isNotEmpty() && roomName != sender) "$sender ($roomName)" else sender
            out += Row(title, text, m.timeMs)
        }
        return Result(out, last)
    }

    /** 대화방을 가리키는 열쇠(앱과 방 이름, 방 이름이 없으면 알림 태그). */
    fun roomKey(packageName: String, room: String?, fallback: String): String =
        packageName + "|" + (room?.trim()?.takeIf { it.isNotEmpty() } ?: fallback)
}
