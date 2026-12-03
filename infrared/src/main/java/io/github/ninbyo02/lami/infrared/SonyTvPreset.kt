package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal

/**
 * Infrared keys on the Japanese RMF-TX400J layout. The voice-search key uses Bluetooth and is
 * deliberately absent. There is no dedicated recording key on this layout.
 *
 * Inventory: Sony X9000F instruction manual, pages 9-10:
 * https://www.sony.com/electronics/support/res/manuals/4734/0f20148ea1aca3fbcc57eb5be7e8a2ea/47346630M.pdf
 * Codes: the author's PIC-receiver measurements (TV table; measured remote model unspecified):
 * https://note.com/ukigumo1104/n/n81333e7ec999
 * These are compatible Sony TV commands, not manufacturer-certified RMF-TX400J firmware data.
 * Actual target support, including availability of the named streaming services, may differ.
 */
enum class SonyTvOperation(val displayName: String, val bitCount: Int, val code: Int) {
    INPUT("入力切換", 12, 0x00a5),
    POWER("電源", 12, 0x0095),
    HULU("Hulu", 20, 0x040f80),
    U_NEXT("U-NEXT", 20, 0x040f82),
    YOUTUBE("YouTube", 15, 0x6247),
    NETFLIX("NETFLIX", 15, 0x0d7c),
    ABEMA("AbemaTV", 20, 0x040f81),
    APPS("アプリ", 15, 0x622a),
    TERRESTRIAL_DIGITAL("地デジ", 15, 0x4bb2),
    BS_CS("BS・CS", 15, 0x4b90),
    TEN_KEY("10キー", 15, 0x4b8c),
    NUMBER_1("1", 12, 0x0080),
    NUMBER_2("2", 12, 0x0081),
    NUMBER_3("3", 12, 0x0082),
    NUMBER_4("4", 12, 0x0083),
    NUMBER_5("5", 12, 0x0084),
    NUMBER_6("6", 12, 0x0085),
    NUMBER_7("7", 12, 0x0086),
    NUMBER_8("8", 12, 0x0087),
    NUMBER_9("9", 12, 0x0088),
    NUMBER_10("10", 12, 0x0089),
    NUMBER_11("11", 12, 0x008a),
    NUMBER_12("12", 12, 0x008b),
    BLUE("青", 15, 0x4ba4),
    RED("赤", 15, 0x4ba5),
    GREEN("緑", 15, 0x4ba6),
    YELLOW("黄", 15, 0x4ba7),
    RECORDER_HOME("レコーダーホーム", 15, 0x6248),
    DATA("d（連動データ）", 15, 0x4b95),
    GUIDE("番組表", 15, 0x525b),
    CURRENT_MENU("視聴中メニュー", 15, 0x624b),
    UP("上", 12, 0x00f4),
    DOWN("下", 12, 0x00f5),
    LEFT("左", 12, 0x00b4),
    RIGHT("右", 12, 0x00b3),
    CONFIRM("決定", 12, 0x00e5),
    BACK("戻る", 15, 0x4ba3),
    HOME("ホーム", 12, 0x00e0),
    TV("テレビ", 12, 0x00a4),
    VOLUME_UP("音量アップ", 12, 0x0092),
    VOLUME_DOWN("音量ダウン", 12, 0x0093),
    CHANNEL_UP("チャンネルアップ", 12, 0x0090),
    CHANNEL_DOWN("チャンネルダウン", 12, 0x0091),
    MUTE("消音", 12, 0x0094),
    AUDIO("音声切換", 12, 0x0097),
    SUBTITLES("字幕", 15, 0x4ba8),
    DISPLAY("画面表示", 12, 0x00ba),
    REWIND("早戻し", 15, 0x4b9b),
    PLAY("再生", 15, 0x4b9a),
    FAST_FORWARD("早送り", 15, 0x4b9c),
    PREVIOUS("前", 15, 0x4bbc),
    PAUSE("一時停止", 15, 0x4b99),
    NEXT("次", 15, 0x4bbd),
    STOP("停止", 15, 0x4b98),
    HELP("ヘルプ", 15, 0x624d),
    RECORDINGS("録画リスト", 15, 0x0d65),
}

val SONY_TV_OPERATIONS: List<SonyTvOperation> = SonyTvOperation.values().toList()

/**
 * Builds one short press: three identical frames, 45 ms start-to-start, including the final OFF
 * period (135 ms total). SIRC transmits the complete value LSB first at nominal 40 kHz.
 * Timing and minimum-repetition reference:
 * https://github.com/Arduino-IRremote/Arduino-IRremote/blob/master/src/ir_Sony.hpp
 * This pure generator neither saves data nor sends infrared. A held-key plan uses the same
 * initial press and [sonyTvRepeatSignal] for subsequent periods.
 */
fun sonyTvSignal(operation: SonyTvOperation): RemoSignal = sonyTvPeriods(operation, 3)

/** One complete 45 ms SIRC period, including the final OFF interval, for an explicitly held key. */
internal fun sonyTvRepeatSignal(operation: SonyTvOperation): RemoSignal = sonyTvPeriods(operation, 1)

private fun sonyTvPeriods(operation: SonyTvOperation, periodCount: Int): RemoSignal {
    val frame = ArrayList<Int>(operation.bitCount * 2 + 1)
    frame.add(2_400)
    repeat(operation.bitCount) { bit ->
        frame.add(600)
        frame.add(if ((operation.code and (1 shl bit)) != 0) 1_200 else 600)
    }
    val gap = 45_000 - frame.sum()
    check(gap >= 5_000) { "Sony frame does not fit the repeat period." }
    val intervals = ArrayList<Int>((frame.size + 1) * periodCount)
    repeat(periodCount) {
        intervals.addAll(frame)
        intervals.add(gap)
    }
    return RemoSignal("us", 40, intervals.toList())
}

/** Exact generated timing and all three identical frames are required, not just a source tag. */
fun identifySonyTvPreset(signal: RemoSignal): SonyTvOperation? {
    if (signal.format != "us" || signal.freq != 40) return null
    val size = signal.data.size
    val operation = SONY_TV_OPERATIONS.firstOrNull { candidate ->
        size == (candidate.bitCount * 2 + 2) * 3 && sonyTvSignal(candidate).data == signal.data
    }
    return operation
}
