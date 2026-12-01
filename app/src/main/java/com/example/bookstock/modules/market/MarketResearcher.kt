package com.example.bookstock.modules.market

import java.net.URLEncoder

/**
 * モジュール4: 外部精査・Google検索リンク生成モジュール
 * 仕様書: docs/04_market_researcher.md
 *
 * 機能していない自動相場スクレイピングを廃止し、
 * クリップボード質問コピー＋Google検索、およびメルカリ・Amazon精査用URLの生成のみを担当します。
 */

data class MarketSearchLinks(
    val title: String,
    val googleQueryText: String, // クリップボード転送用の質問文字列
    val googleSearchUrl: String, // Google検索URL
    val mercariDetailUrl: String,// 精査用メルカリURL
    val amazonDetailUrl: String  // 精査用AmazonURL
)

class MarketResearcher {
    /**
     * 作品名と刊行形態から、クリップボード転送用の質問文字列および精査用URLを生成する
     */
    fun buildSearchLinks(
        title: String,
        formatType: String? = null,
        isCompleteSet: Boolean = true
    ): MarketSearchLinks {
        val simplifiedFormat = simplifyFormatLabel(formatType)
        val googleQueryText = if (!simplifiedFormat.isNullOrBlank()) {
            "$title $simplifiedFormat 全何巻? メルカリとAmazonの相場は?"
        } else {
            "$title 全何巻? メルカリとAmazonの相場は?"
        }

        val mercariKeyword = buildString {
            append(title)
            if (!simplifiedFormat.isNullOrBlank()) {
                append(" ").append(simplifiedFormat)
            }
            if (isCompleteSet) {
                append(" 全巻")
            }
        }
        val encodedMercari = URLEncoder.encode(mercariKeyword, "UTF-8")
        val encodedGoogle = URLEncoder.encode(googleQueryText, "UTF-8")

        return MarketSearchLinks(
            title = title,
            googleQueryText = googleQueryText,
            googleSearchUrl = "https://www.google.com/search?q=$encodedGoogle",
            mercariDetailUrl = "https://jp.mercari.com/search?keyword=$encodedMercari&status=sold_out&sort=created_time&order=desc",
            amazonDetailUrl = "https://www.amazon.co.jp/s?k=$encodedMercari&i=stripbooks"
        )
    }

    /**
     * 判型名を検索しやすいシンプルな呼称へ整える
     */
    private fun simplifyFormatLabel(formatType: String?): String? {
        if (formatType.isNullOrBlank()) return null
        return when {
            formatType.contains("文庫") -> "文庫"
            formatType.contains("愛蔵版") || formatType.contains("完全版") -> "愛蔵版"
            formatType.contains("単行本") -> "単行本"
            formatType.contains("大判") -> "大判コミック"
            formatType.contains("コンビニ") -> "コンビニコミック"
            formatType.contains("新書") -> "新書"
            formatType.contains("ムック") -> "ムック"
            formatType.contains("その他") -> null
            else -> formatType
        }
    }
}
