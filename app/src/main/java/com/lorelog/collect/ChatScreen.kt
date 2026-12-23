package com.lorelog.collect

/**
 * 메신저 채팅방 화면 한 장: 보이는 글자 조각과 그 위치.
 *
 * 카카오톡은 개인 대화를 밖으로 주는 API가 없고, 알림에는 내가 보낸 메시지와 방을 보던 중 온 메시지가 없다.
 * 그래서 채팅방이 화면에 있는 동안 바뀔 때마다 보이는 글자와 위치를 남긴다. 누가 보냈는지·내 메시지인지·몇 시인지는
 * 서랍이 위치로 판단한다(오른쪽 말풍선이 내 메시지). 해석을 서랍에 두어, 판단을 고칠 때 폰 앱을 다시 깔지 않아도
 * 남은 기록을 다시 읽을 수 있다.
 * 안드로이드 API를 쓰지 않으므로 단위 테스트로 확인한다.
 */
object ChatScreen {
    /** 화면을 읽는 메신저. */
    val MESSENGERS = setOf("com.kakao.talk")

    /** 한 장에 남기는 조각 수와 조각 길이 상한. */
    const val MAX_NODES = 80
    const val MAX_TEXT = 1000

    data class Node(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** 화면 한 장을 JSON 한 줄로: {"w":폭,"h":높이,"n":[[글자,왼,위,오른,아래],...]}. 위에서 아래 순서. */
    fun encode(nodes: List<Node>, width: Int, height: Int): String {
        val sb = StringBuilder()
        sb.append("{\"w\":").append(width).append(",\"h\":").append(height).append(",\"n\":[")
        nodes.filter { it.text.isNotBlank() }
            .sortedWith(compareBy({ it.top }, { it.left }))
            .take(MAX_NODES)
            .forEachIndexed { i, n ->
                if (i > 0) sb.append(',')
                sb.append('[').append(quote(n.text.trim().take(MAX_TEXT))).append(',')
                    .append(n.left).append(',').append(n.top).append(',')
                    .append(n.right).append(',').append(n.bottom).append(']')
            }
        sb.append("]}")
        return sb.toString()
    }

    /** 위치는 빼고 글자만 같으면 같은 화면(스크롤로 조금 움직인 것)으로 본다. */
    fun sameText(a: List<Node>, b: List<Node>): Boolean = a.map { it.text.trim() } == b.map { it.text.trim() }

    fun quote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append(String.format("\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        return sb.append('"').toString()
    }
}
