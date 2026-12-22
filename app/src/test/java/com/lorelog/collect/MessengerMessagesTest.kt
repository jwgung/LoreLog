package com.lorelog.collect

import com.lorelog.collect.MessengerMessages.Msg
import com.lorelog.collect.MessengerMessages.Row
import org.junit.Assert.assertEquals
import org.junit.Test

class MessengerMessagesTest {
    @Test
    fun everyMessageOfABundleIsKeptNotOnlyTheLast() {
        val r = MessengerMessages.rows(
            listOf(Msg("김과장", "도면 보냈어요", 1000), Msg("김과장", "확인 부탁드려요", 2000)),
            room = null, group = false, lastSeenMs = 0,
        )
        assertEquals(listOf(Row("김과장", "도면 보냈어요", 1000), Row("김과장", "확인 부탁드려요", 2000)), r.rows)
        assertEquals(2000, r.lastSeenMs)
    }

    @Test
    fun aRepostKeepsOnlyWhatCameAfterTheLastOneKept() {
        val again = listOf(Msg("김과장", "도면 보냈어요", 1000), Msg("김과장", "확인 부탁드려요", 2000), Msg("김과장", "내일 뵙죠", 3000))
        val r = MessengerMessages.rows(again, room = null, group = false, lastSeenMs = 2000)
        assertEquals(listOf(Row("김과장", "내일 뵙죠", 3000)), r.rows)
        assertEquals(3000, r.lastSeenMs)
    }

    @Test
    fun aGroupMessageSaysWhoSentItAndInWhichRoom() {
        val r = MessengerMessages.rows(listOf(Msg("이대리", "회의 3시", 10)), room = "영업팀", group = true, lastSeenMs = 0)
        assertEquals(listOf(Row("이대리 (영업팀)", "회의 3시", 10)), r.rows)
    }

    @Test
    fun myOwnReplyAndAnEmptyOneAreNotKeptButStillCountAsSeen() {
        val r = MessengerMessages.rows(listOf(Msg(null, "네", 5), Msg("박과장", " ", 6)), room = null, group = false, lastSeenMs = 0)
        assertEquals(emptyList<Row>(), r.rows)
        assertEquals(6, r.lastSeenMs)
    }

    @Test
    fun aRoomIsKeyedByItsNameOrElseTheTag() {
        assertEquals("com.kakao.talk|영업팀", MessengerMessages.roomKey("com.kakao.talk", " 영업팀 ", "t1"))
        assertEquals("com.kakao.talk|t1", MessengerMessages.roomKey("com.kakao.talk", null, "t1"))
    }
}
