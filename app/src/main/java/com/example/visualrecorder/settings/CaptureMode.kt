package com.example.visualrecorder.settings

/**
 * 采集模式：画面和声音可以分开用。
 *
 * - [VISION_ONLY] 只看：只采样画面、录像不带声音
 * - [BOTH]        视听：既有画面也有声音（默认，行为与以前一致）
 * - [AUDIO_ONLY]  只听：相机完全不启动，只录一条声音
 */
enum class CaptureMode(val storedValue: String, val label: String, val hint: String) {
    VISION_ONLY("vision", "只看", "只采画面，录像不带声音"),
    BOTH("both", "视听", "画面和声音都采（默认）"),
    AUDIO_ONLY("audio", "只听", "相机不启动，只录声音（更省电）");

    companion object {
        fun fromStored(value: String?): CaptureMode =
            entries.firstOrNull { it.storedValue == value } ?: BOTH
    }
}
