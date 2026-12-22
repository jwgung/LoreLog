package com.lorelog.collect

/**
 * 말 구간을 한 전사 요청(배치)으로 언제 마감하나. 녹음 루프에서 떼어 둔 규칙이라 기기 없이 시험한다.
 *
 * 전에는 말이 3분 넘게 끊겨야 마감해서, 몇 분씩 떨어진 말들이 침묵만 잘린 채 한 파일로 이어 붙었다. 음성 모델은
 * 문맥이 갑자기 바뀌는 이어 붙인 소리를 잘못 받아 적고, 기록에는 첫마디 시각 하나만 남았다.
 *
 * 이제는 말이 [PAUSE_FRAMES](약 20초) 끊기면 그 자리에서 마감한다. 다만 모인 말소리가 [PAUSE_MIN_SAMPLES](15초)보다
 * 짧으면 마감하지 않고 예전처럼 [IDLE_FRAMES](약 3분)까지 다음 말을 기다려 합친다. 짧은 토막만 따로 보내면 잘못
 * 받아 적고 요청 수만 늘어서 묶었던 이력(짧은 토막 오인식, 요청 한도)이 있기 때문이다. 띄엄띄엄 한 한두 마디는 그래서
 * 예전처럼 묶이고, 이어진 대화가 끝난 자리에서만 끊는다. 이어지는 대화는 그대로 최대 4분까지 한 배치다
 * ([RecordingVoiceCollector]의 배치 목표 길이).
 */
object VoiceBatching {
    /** 프레임 하나는 32ms(16kHz, 512 샘플). */
    const val FRAME_MS = 32

    /** 이만큼 말이 끊기면 자연스러운 경계로 보고 마감한다. 32ms × 625 = 20초. */
    const val PAUSE_FRAMES = 625

    /** 모인 말이 짧아도 이만큼 끊기면 마감한다(예전 규칙). 32ms × 5625 = 180초. */
    const val IDLE_FRAMES = 5625

    /** 배치 안 말소리 합이 이보다 짧으면 마감 때 버린다(3초 @16kHz). */
    const val MIN_SAMPLES = 16000 * 3

    /** 20초 끊김에서 마감하려면 이만큼 말소리가 모여 있어야 한다(15초 @16kHz). */
    const val PAUSE_MIN_SAMPLES = 16000 * 15

    /** 말이 [silenceFrames] 프레임 끊겼고 배치에 말소리가 [batchSamples] 샘플 모였을 때 배치를 마감하나. */
    fun closeAfterSilence(silenceFrames: Int, batchSamples: Int): Boolean =
        (silenceFrames >= PAUSE_FRAMES && batchSamples >= PAUSE_MIN_SAMPLES) || silenceFrames >= IDLE_FRAMES
}
