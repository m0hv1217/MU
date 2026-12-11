package com.example.visualrecorder.video

/**
 * 是否把现场声音一起录进视频。
 *
 * 用内存开关而不是每次读 DataStore：录制路径在协程里高频调用，
 * 由 EventController 在设置变化时同步进来即可。
 */
object AudioSettings {
    @Volatile
    private var enabled: Boolean = true

    fun isEnabled(): Boolean = enabled

    fun set(enabled: Boolean) {
        this.enabled = enabled
    }
}
