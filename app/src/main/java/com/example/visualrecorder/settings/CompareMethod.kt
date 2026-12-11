package com.example.visualrecorder.settings

/**
 * 画面相似度用哪种方法算——决定"要不要录"的那一步用谁。
 *
 * - [PIXEL]：像素差（内置、最省电、最快；只看"画面变没变"，不懂内容）
 * - [SNN]：在线学习（懂"这个画面我见过没有"；需要几帧学习，启动稍慢）
 * - [BOTH]：两个都说"该录"才录（最保守，少误触发；漏录风险最小的是 PIXEL，最省心的是 BOTH）
 */
enum class CompareMethod(val key: String, val label: String, val hint: String) {
    PIXEL("pixel", "像素差", "最快最省电 · 只看画面变没变"),
    SNN("snn", "在线学习", "懂「这画面见过没」· 需先学几帧"),
    BOTH("both", "两者都判", "两个都说变才录 · 少误触发");

    companion object {
        fun from(raw: String?): CompareMethod =
            entries.firstOrNull { it.key == raw } ?: PIXEL
    }
}
