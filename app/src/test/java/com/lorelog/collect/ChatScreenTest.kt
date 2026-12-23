package com.lorelog.collect

import com.lorelog.collect.ChatScreen.Node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatScreenTest {
    @Test
    fun aScreenIsOneJsonLineTopToBottomWithoutBlankPieces() {
        val nodes = listOf(
            Node("네", 700, 900, 760, 960),
            Node("영업팀", 200, 50, 400, 100),
            Node(" ", 0, 0, 10, 10),
            Node("도면 \"2차\"\n보냈어요", 120, 500, 600, 600),
        )
        assertEquals(
            "{\"w\":1080,\"h\":2400,\"n\":[[\"영업팀\",200,50,400,100],[\"도면 \\\"2차\\\"\\n보냈어요\",120,500,600,600],[\"네\",700,900,760,960]]}",
            ChatScreen.encode(nodes, 1080, 2400),
        )
    }

    @Test
    fun aScrollThatShowsTheSameWordsIsTheSameScreen() {
        val a = listOf(Node("가", 0, 0, 1, 1), Node("나", 0, 10, 1, 11))
        val b = listOf(Node("가 ", 0, 5, 1, 6), Node("나", 0, 15, 1, 16))
        assertTrue(ChatScreen.sameText(a, b))
        assertFalse(ChatScreen.sameText(a, b + Node("다", 0, 20, 1, 21)))
    }

    @Test
    fun aControlCharacterIsEscaped() {
        assertEquals("\"a\\u0001b\"", ChatScreen.quote("a\u0001b"))
    }
}
