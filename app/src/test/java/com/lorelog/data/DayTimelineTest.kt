package com.lorelog.data

import com.lorelog.data.DayTimeline.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 하루를 블록으로 묶는 규칙. 서버의 server/tests/timeline.rs 와 같은 경우를 본다. */
class DayTimelineTest {
    private var id = 0L
    private fun at(hm: String): Long = hm.split(":").let { (h, m) -> (h.toLong() * 60 + m.toLong()) * 60_000 }

    private fun voice(hm: String, text: String) = TimelineItem.Voice(VoiceSegment(++id, at(hm), text))
    private fun app(hm: String, label: String, pkg: String = "x.$label") = TimelineItem.App(AppEvent(++id, at(hm), pkg, label))
    private fun comm(hm: String, kind: String, dir: String, name: String?, text: String) =
        TimelineItem.Comm(CommEvent(++id, at(hm), kind, dir, "0100", name, text))
    private fun note(hm: String, app: String, title: String, text: String) =
        TimelineItem.Notification(NotificationEvent(++id, at(hm), "x", app, title, text))
    private fun place(hm: String, lat: Double) = TimelineItem.Location(LocationPoint(++id, at(hm), lat, 127.0, 15f))
    private fun event(hm: String, end: String, title: String) =
        TimelineItem.Calendar(CalendarEntry(++id, at(hm), title, "3층", at(end)))

    private fun day(vararg items: TimelineItem, conversations: List<Conversation> = emptyList(), until: String = "23:59") =
        DayTimeline.of(items.toList(), conversations, at(until))

    private fun List<DayTimeline.Block>.of(kind: Kind) = filter { it.kind == kind }
    private fun List<DayTimeline.Block>.titles() = map { it.title }

    @Test
    fun anEmptyDayHasNoBlocks() = assertTrue(day().isEmpty())

    @Test
    fun voiceIsOneBlockUntilAPauseAndIsNamedAfterItsConversation() {
        val conv = Conversation(7, at("09:10"), at("09:14"), "이담당", "calendar", "tagged", "주간 회의")
        val got = day(
            voice("10:30", "혼잣말"), voice("09:10", "점검은 둘째 주로  하죠"), voice("09:14", "일정표는 제가 공유할게요"),
            conversations = listOf(conv),
        ).of(Kind.VOICE)
        assertEquals(listOf("주간 회의", "음성 기록"), got.titles())
        assertEquals("이담당 · 점검은 둘째 주로 하죠", got[0].detail)
        assertEquals(listOf(at("09:10"), at("09:14"), 2L), listOf(got[0].startMs, got[0].endMs, got[0].count.toLong()))
        assertEquals(2, got[0].items.size)
    }

    @Test
    fun soundsThatWereNotTheUsersConversationSaySo() {
        val conv = Conversation(1, at("09:10"), at("09:10"), "", "", "ambient", "")
        assertEquals(listOf("주변 소리"), day(voice("09:10", "뉴스"), conversations = listOf(conv)).of(Kind.VOICE).titles())
    }

    @Test
    fun voiceWaitingForTheServerIsShownAsWaiting() {
        val got = day(
            TimelineItem.Pending(PendingAudio("a.wav", at("08:00"), 120_000)),
            TimelineItem.Pending(PendingAudio("b.wav", at("08:05"), 60_000)),
        ).of(Kind.VOICE)
        assertEquals(listOf("음성 2건"), got.titles())
        assertEquals("전사 대기" to at("08:06"), got[0].detail to got[0].endMs)
    }

    @Test
    fun anEventTheVoiceIsNamedAfterIsNotShownTwice() {
        val conv = Conversation(1, at("09:10"), at("09:10"), "", "calendar", "auto", "주간 회의")
        val got = day(
            voice("09:10", "시작하죠"), event("09:00", "10:00", "주간 회의"), event("14:00", "15:00", "견적 검토"),
            event("14:00", "15:00", "견적 검토"), event("00:00", "23:59", "휴가"),
            conversations = listOf(conv),
        ).of(Kind.EVENT)
        assertEquals(listOf("견적 검토"), got.titles())
    }

    @Test
    fun callsLastAsLongAsTheyDidAndMessagesOfOnePersonAreTogether() {
        val got = day(
            comm("11:02", "call", "in", "박담당", "720"), comm("11:30", "call", "missed", null, ""),
            comm("12:00", "sms", "in", "이담당", "사진 보내 주세요"), comm("12:05", "sms", "in", "택배", "문 앞에 두었습니다"),
            comm("12:10", "sms", "out", "이담당", "네\n보냅니다"),
        )
        val calls = got.of(Kind.CALL)
        assertEquals(listOf("박담당 통화", "0100 통화"), calls.titles())
        assertEquals("수신" to at("11:14"), calls[0].detail to calls[0].endMs)
        assertEquals("부재중" to at("11:30"), calls[1].detail to calls[1].endMs)
        val sms = got.of(Kind.MESSAGE)
        assertEquals(listOf("이담당 문자 2건", "택배 문자"), sms.titles())
        assertEquals("네 보냅니다", sms[0].detail)
    }

    @Test
    fun appUseIsNamedAfterTheAppsUsedMostAndCutAfterAnHour() {
        val long = (0..8).map { app("%d:%02d".format(15 + it * 8 / 60, it * 8 % 60), "문서") }
        val got = day(
            app("13:20", "도면"), app("13:25", "메일"), app("13:30", "도면"), app("13:35", "지도"),
            TimelineItem.Screen(ScreenContentEvent(++id, at("13:31"), "x", "도면", "A구간")),
            app("13:32", "시스템 UI", "com.android.systemui"), app("13:50", "메일"),
            *long.toTypedArray(),
        ).of(Kind.APP)
        assertEquals(listOf("도면, 메일 외 1개", "메일", "문서", "문서"), got.titles())
        assertEquals("앱 전환 4회" to 5, got[0].detail to got[0].count)
        assertEquals("", got[1].detail)
        assertEquals(at("15:00") to at("15:56"), got[2].startMs to got[2].endMs)
    }

    @Test
    fun notificationsOfOneAppAreTogetherWhateverCameInBetween() {
        val got = day(note("16:00", "메신저", "가", "1"), note("16:04", "메일", "이담당", "변경 요청"), note("16:10", "메신저", "나", "2"))
            .of(Kind.NOTIFICATION)
        assertEquals(listOf("메신저 알림 2건", "메일 알림"), got.titles())
        assertEquals(listOf("나 · 2", "이담당 · 변경 요청"), got.map { it.detail })
    }

    @Test
    fun locationIsABlockOnlyWhileMoving() {
        val got = day(place("18:00", 37.0), place("18:10", 37.0004), place("18:20", 37.0054), place("18:25", 37.0104), place("18:40", 37.0105))
            .of(Kind.PLACE)
        assertEquals(listOf("이동 1.1km"), got.titles())
        assertEquals(at("18:10") to at("18:25"), got[0].startMs to got[0].endMs)
        assertEquals("위치 기록 3건", got[0].detail)
    }

    @Test
    fun anHourWithoutRecordsIsSaidUpToNowAndADayAheadIsNot() {
        val items = arrayOf(app("08:00", "메일"), app("08:59", "메일"), app("14:25", "메일"), event("16:00", "17:00", "회의"))
        fun gaps(until: String) = day(*items, until = until).of(Kind.GAP).map { it.startMs to it.endMs }
        assertEquals(listOf(at("08:59") to at("14:25")), gaps("15:00"))
        assertEquals(listOf(at("08:59") to at("14:25"), at("14:25") to at("18:00")), gaps("18:00"))
    }

    @Test
    fun blocksAreInTimeOrder() {
        val got = day(app("20:00", "문서"), place("07:00", 37.0), voice("08:00", "아침"), comm("12:00", "call", "out", "박담당", "60"))
        assertEquals(got.map { it.startMs }.sorted(), got.map { it.startMs })
    }

    @Test
    fun durationsAreSaidInHoursAndMinutes() {
        assertEquals(listOf("", "40분", "1시간", "1시간 5분"), listOf(59_000L, at("0:40"), at("1:00"), at("1:05")).map { DayTimeline.duration(it) })
    }
}
