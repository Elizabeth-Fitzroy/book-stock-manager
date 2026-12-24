package com.example.bookstock.modules.matcher

/**
 * 巻数・タイトルの正規化ユーティリティ
 * ローマ数字（Ⅰ〜Ⅻ、I〜XII）、漢数字（一〜十）、全角数字を算用数字に統一し、
 * タイトルと巻数の表記揺れによる突合ミスを防ぎます。
 */
object VolumeUtils {

    // ローマ数字（全角・半角）マッピング
    private val ROMAN_MAP = mapOf(
        "Ⅰ" to "1", "Ⅱ" to "2", "Ⅲ" to "3", "Ⅳ" to "4", "Ⅴ" to "5",
        "Ⅵ" to "6", "Ⅶ" to "7", "Ⅷ" to "8", "Ⅸ" to "9", "Ⅹ" to "10",
        "Ⅺ" to "11", "Ⅻ" to "12",
        "i" to "1", "ii" to "2", "iii" to "3", "iv" to "4", "v" to "5",
        "vi" to "6", "vii" to "7", "viii" to "8", "ix" to "9", "x" to "10",
        "xi" to "11", "xii" to "12"
    )

    // 漢数字マッピング
    private val KANJI_MAP = mapOf(
        "一" to "1", "二" to "2", "三" to "3", "四" to "4", "五" to "5",
        "六" to "6", "七" to "7", "八" to "8", "九" to "9", "十" to "10"
    )

    /**
     * 巻数文字列を正規化する（例: "Ⅰ" -> "1", "02" -> "2", "第3巻" -> "3", "上巻" -> "上"）
     */
    fun normalizeVolume(vol: String?): String? {
        if (vol.isNullOrBlank()) return null
        val v = vol.trim()

        // 上下中巻
        if (v == "上" || v == "上巻" || v.contains("上")) return "上"
        if (v == "下" || v == "下巻" || v.contains("下")) return "下"
        if (v == "中" || v == "中巻" || v.contains("中")) return "中"

        // 全角数字を半角に変換
        val zenkakuCleaned = v.map { c ->
            if (c in '０'..'９') (c - '０' + '0'.code).toChar() else c
        }.joinToString("")

        // ローマ数字単体または囲み文字
        val cleanRoman = zenkakuCleaned
            .replace(Regex("[（(［\\[【<＜]"), "")
            .replace(Regex("[）)］\\]】>＞]"), "")
            .trim()

        ROMAN_MAP[cleanRoman]?.let { return it }
        ROMAN_MAP[cleanRoman.lowercase()]?.let { return it }

        // 漢数字単体
        KANJI_MAP[cleanRoman]?.let { return it }

        // "第02巻", "vol.2", "02", "2巻" などの数字抽出
        val numMatch = Regex("(?:第|vol\\.?|volume)?\\s*0?(\\d+)\\s*(?:巻|話)?", RegexOption.IGNORE_CASE).find(zenkakuCleaned)
        if (numMatch != null) {
            val numStr = numMatch.groupValues[1]
            return numStr.toIntOrNull()?.toString() ?: numStr
        }

        return v
    }

    /**
     * タイトル末尾の巻数表現（算用数字、ローマ数字、漢数字、上下中）を削ってシリーズ本体のタイトルにする
     * 例: "獣の奏者 Ⅰ" -> "獣の奏者", "獣の奏者1" -> "獣の奏者"
     */
    fun cleanTitleForGroup(title: String): String {
        val cleaned = title
            // Unicodeローマ数字末尾（例: 獣の奏者Ⅰ, 獣の奏者 Ⅳ）
            .replace(Regex("\\s*[（(［\\[【<＜]?[ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩⅪⅫ][）)］\\]】>＞]?\\s*$"), "")
            // 半角英字ローマ数字末尾は前にスペースまたは開きカッコがあるときのみ（"22X"等を保護）
            .replace(Regex("(?:\\s+|[（(［\\[【<＜])(?:I|II|III|IV|V|VI|VII|VIII|IX|X|XI|XII)[）)］\\]】>＞]?\\s*$", RegexOption.IGNORE_CASE), "")
            // 算用数字末尾（例: 01, 1巻。ただし "1Q84" 等、半角英数字直後の数字はタイトルの一部として保護）
            .replace(Regex("(?:\\s+|(?<![A-Za-z0-9]))(?:第)?\\s*0?\\d+\\s*(?:巻|話)?$"), "")
            // 上下中巻末尾
            .replace(Regex("\\s*[（(]?\\s*(?:上|下|中)巻?\\s*[）)]?$"), "")
            // 漢数字末尾（例: 第一巻, 一）
            .replace(Regex("\\s*[（(]?(?:第)?\\s*[一二三四五六七八九十]+\\s*(?:巻|話)?[）)]?$"), "")
            .trim()
        return cleaned.ifEmpty { title.trim() }
    }
}
