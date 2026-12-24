package com.example.bookstock.modules.stock

import android.util.Log
import com.example.bookstock.modules.matcher.VolumeUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * モジュール1: 在庫データ連携モジュール (Kotlin版)
 * 参照先: Ledger シート (gid=70342279)
 * 
 * 1冊ずつの明細（Ledger）から「ステータスが Sold 以外」の在庫を集計。
 * コンディション列の空欄は「D」（総合ランクD・標準コンディション）とみなし、
 * コンディション記号（D, B, BS, ST 等）ごとに冊数を集計・保持します。
 */

data class StockItem(
    val isbn: String,
    val category: String,
    val seriesTitle: String,
    val title: String,
    val subTitle: String,
    val publisher: String,
    val volume: String?,
    val totalCount: Int,
    val actualCount: Int,
    // コンディション記号ごとの冊数内訳（例: "D" -> 2, "B" -> 3, "BS" -> 1, "ST" -> 1）
    val conditionCounts: Map<String, Int> = emptyMap(),
    // 互換用プロパティ
    val isUnmarked: Boolean = false,
    val hasObi: Boolean = false,
    val isFirstEdition: Boolean = false,
    val isDamaged: Boolean = false
)

data class SyncStats(
    val totalRowsInSheet: Int = 0,
    val validRows: Int = 0,
    val soldExcluded: Int = 0,
    val shortColumnsSkipped: Int = 0,
    val blankRowsSkipped: Int = 0,
    val totalPhysicalBooks: Int = 0,
    val distinctGroupCount: Int = 0,
    val statusBreakdown: Map<String, Int> = emptyMap()
)

class StockProvider(
    private val spreadsheetId: String = "1goIhHeIiuA5hBK-748TVNhwnR267KekETNyW_nrjZ9w",
    private val sheetGid: String = "70342279"
) {
    private val sheetCsvUrl: String = "https://docs.google.com/spreadsheets/d/$spreadsheetId/export?format=csv&gid=$sheetGid"
    private val sheetsApiUrl: String = "https://sheets.googleapis.com/v4/spreadsheets/$spreadsheetId/values/Ledger"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private var items = listOf<StockItem>()
    private val isbnMap = mutableMapOf<String, StockItem>()
    var lastSyncTime: Long? = null
        private set
    var lastSyncStats: SyncStats = SyncStats()
        private set

    /**
     * スプレッドシート（Ledger）からデータを非同期で取得して初期化・集計
     * accessToken が渡された場合は非公開スプレッドシート対応の Google Sheets API v4 を使用し、
     * 未指定の場合は公開CSVエクスポートURLからダウンロードします。
     */
    suspend fun syncFromSheet(accessToken: String? = null): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val parsedItems: List<StockItem> = if (!accessToken.isNullOrEmpty()) {
                Log.d("BookStock", "Google Sheets API (v4) 経由で取得開始: $sheetsApiUrl")
                val request = Request.Builder()
                    .url(sheetsApiUrl)
                    .addHeader("Authorization", "Bearer $accessToken")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val errMsg = "Sheets API エラー: ${response.code} ${response.message}"
                        Log.e("BookStock", errMsg)
                        throw Exception(errMsg)
                    }
                    val jsonStr = response.body?.string() ?: ""
                    
                    // P-Master の 841〜855行目（指輪物語など）を確認用に追加取得
                    try {
                        val pMasterUrl = "https://sheets.googleapis.com/v4/spreadsheets/$spreadsheetId/values/P-Master!A841:Z855"
                        val pReq = Request.Builder().url(pMasterUrl).addHeader("Authorization", "Bearer $accessToken").build()
                        client.newCall(pReq).execute().use { pRes ->
                            if (pRes.isSuccessful) {
                                val pJson = pRes.body?.string() ?: ""
                                Log.d("BookStockDebug", "=== P-Master A841:Z855 ===")
                                Log.d("BookStockDebug", pJson)
                            } else {
                                Log.w("BookStockDebug", "P-Master 取得失敗: ${pRes.code} ${pRes.message}")
                            }
                        }
                    } catch (e: Exception) {
                        Log.w("BookStockDebug", "P-Master 取得例外: ${e.message}")
                    }

                    parseSheetsApiJson(jsonStr)
                }
            } else {
                Log.d("BookStock", "公開CSVエクスポート経由で取得開始: $sheetCsvUrl")
                val request = Request.Builder().url(sheetCsvUrl).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val errMsg = "HTTPエラー: ${response.code} ${response.message}"
                        Log.e("BookStock", errMsg)
                        throw Exception(errMsg)
                    }
                    val csv = response.body?.string() ?: ""
                    parseLedgerCsv(csv)
                }
            }

            items = parsedItems
            lastSyncTime = System.currentTimeMillis()

            isbnMap.clear()
            for (item in items) {
                if (item.isbn.isNotEmpty()) {
                    isbnMap[item.isbn] = item
                }
            }
            Log.d("BookStock", "Ledger集計成功: ${items.size} 作品・巻数グループ")
            Result.success(items.size)
        } catch (e: Exception) {
            Log.e("BookStock", "スプレッドシート取得例外: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Google Sheets API v4 のレスポンス JSON から行データを抽出
     */
    private fun parseSheetsApiJson(jsonStr: String): List<StockItem> {
        val root = JSONObject(jsonStr)
        val values = root.optJSONArray("values") ?: return emptyList()
        val rows = mutableListOf<List<String>>()
        for (i in 0 until values.length()) {
            val rowArr = values.optJSONArray(i) ?: continue
            val row = mutableListOf<String>()
            for (j in 0 until rowArr.length()) {
                row.add(rowArr.optString(j, ""))
            }
            rows.add(row)
        }
        return processLedgerRows(rows)
    }

    /**
     * CSV文字列から行データを分割・パース
     */
    private fun parseLedgerCsv(csv: String): List<StockItem> {
        val lines = csv.lines().filter { it.isNotBlank() }
        val rows = lines.map { splitCsvLine(it) }
        return processLedgerRows(rows)
    }

    /**
     * 巻数のソート用優先度数値を計算
     * 1巻 -> 1, 2巻 -> 2, "上" -> 901, "中" -> 902, "下" -> 903, "外伝" -> 999
     */
    private fun getVolumeSortOrder(vol: String?): Int {
        if (vol.isNullOrBlank()) return 1000
        val v = vol.trim()
        val num = v.toIntOrNull()
        if (num != null) return num
        return when {
            v.contains("上") -> 901
            v.contains("中") -> 902
            v.contains("下") -> 903
            v.contains("外伝") -> 999
            else -> 1000
        }
    }

    /**
     * キーワード（書名・シリーズ名・ISBN・著者）による高速検索
     * タイトル順 ＋ 巻数昇順（1巻から最終巻まで綺麗に整列）でソートして返します
     */
    fun searchByKeyword(query: String): List<StockItem> {
        val filtered = if (query.isBlank()) {
            items
        } else {
            val q = query.trim().lowercase()
            items.filter { item ->
                item.title.lowercase().contains(q) ||
                item.seriesTitle.lowercase().contains(q) ||
                item.isbn.contains(q) ||
                item.publisher.lowercase().contains(q)
            }
        }

        return filtered.sortedWith(
            compareBy<StockItem> { it.title }
                .thenBy { getVolumeSortOrder(it.volume) }
                .thenBy { it.volume ?: "" }
        ).take(if (query.isBlank()) 100 else 300)
    }

    /**
     * 作品名またはシリーズ名から所持している巻数一覧を取得（通常在庫）
     */
    fun getOwnedVolumesByTitle(titleOrSeries: String): List<String> {
        if (titleOrSeries.isBlank()) return emptyList()
        val q = normalizeTitle(titleOrSeries)

        val matchedItems = items.filter { item ->
            val normTitle = normalizeTitle(item.title)
            val normSeries = normalizeTitle(item.seriesTitle)
            val match = (normTitle.isNotEmpty() && (normTitle.contains(q) || q.contains(normTitle))) ||
                        (normSeries.isNotEmpty() && (normSeries.contains(q) || q.contains(normSeries)))
            match && item.totalCount > 0 && item.volume != null
        }
        Log.d("BookStockDebug", "getOwnedVolumesByTitle('$titleOrSeries', q='$q') -> matched ${matchedItems.size} items: ${matchedItems.map { "${it.title}[vol=${it.volume}, cnt=${it.totalCount}]" }}")
        return matchedItems.mapNotNull { VolumeUtils.normalizeVolume(it.volume) }.distinct().sorted()
    }

    /**
     * 特定のコンディション（例: "B" = 初版ではない帯付き）を満たす所持巻数一覧を取得
     */
    fun getOwnedVolumesByCondition(titleOrSeries: String, conditionKey: String): List<String> {
        if (titleOrSeries.isBlank()) return emptyList()
        val q = normalizeTitle(titleOrSeries)

        return items.filter { item ->
            val normTitle = normalizeTitle(item.title)
            val normSeries = normalizeTitle(item.seriesTitle)
            val match = normTitle.contains(q) || q.contains(normTitle) ||
                        (normSeries.isNotEmpty() && (normSeries.contains(q) || q.contains(normSeries)))
            val count = item.conditionCounts[conditionKey] ?: 0
            match && count > 0 && item.volume != null
        }.mapNotNull { VolumeUtils.normalizeVolume(it.volume) }.distinct().sorted()
    }

    /**
     * 巻数ごとの詳細マップ（巻数 -> conditionCounts）を取得
     */
    fun getVolumeConditionMap(titleOrSeries: String): Map<String, Map<String, Int>> {
        if (titleOrSeries.isBlank()) return emptyMap()
        val q = normalizeTitle(titleOrSeries)

        val result = mutableMapOf<String, Map<String, Int>>()
        items.filter { item ->
            val normTitle = normalizeTitle(item.title)
            val normSeries = normalizeTitle(item.seriesTitle)
            val match = normTitle.contains(q) || q.contains(normTitle) ||
                        (normSeries.isNotEmpty() && (normSeries.contains(q) || q.contains(normSeries)))
            match && item.volume != null
        }.forEach { item ->
            item.volume?.let { vol ->
                result[vol] = item.conditionCounts
            }
        }
        return result
    }

    fun getTotalCount(): Int = items.size

    /**
     * Ledgerの個別行データ
     */
    private data class RawLedgerRow(
        val isbn: String,
        val author: String,
        val seriesTitle: String,
        val title: String,
        val subTitle: String,
        val condition: String,
        val status: String,
        val volume: String?
    )

    private fun processLedgerRows(rows: List<List<String>>): List<StockItem> {
        if (rows.size < 2) return emptyList()

        // 1行目のヘッダー文字列（ラベル）から各列のインデックスを動的に判定する
        // CSV先頭に付くBOM(\uFEFF)を除去し、前後空白と大小文字を正規化して比較する
        val header = rows[0].map { it.removePrefix("\uFEFF").trim().lowercase() }
        val usedIndices = mutableSetOf<Int>()
        fun findColIndex(
            candidates: List<String>,
            exclude: List<String> = emptyList()
        ): Int {
            // 1. まず完全一致を優先して探索する（割当済みの列はスキップ）
            for (c in candidates) {
                val target = c.lowercase()
                val exact = header.indices.firstOrNull { idx ->
                    idx !in usedIndices && header[idx] == target
                }
                if (exact != null) {
                    usedIndices.add(exact)
                    return exact
                }
            }
            // 2. 完全一致がなければ部分一致で探索する（除外語・割当済みの列はスキップ）
            for (c in candidates) {
                val target = c.lowercase()
                val partial = header.indices.firstOrNull { idx ->
                    val label = header[idx]
                    idx !in usedIndices &&
                        label.contains(target) &&
                        exclude.none { label.contains(it.lowercase()) }
                }
                if (partial != null) {
                    usedIndices.add(partial)
                    return partial
                }
            }
            return -1
        }

        val isbnIdx = findColIndex(listOf("isbn"))
        val authorIdx = findColIndex(listOf("著者", "author"))
        val seriesIdx = findColIndex(listOf("シリーズ", "series"))
        // サブタイトルを先に確定し、書名（タイトル）の部分一致による誤マッチを防ぐ
        val subTitleIdx = findColIndex(listOf("subtitle", "サブタイトル", "副題"))
        val titleIdx = findColIndex(
            candidates = listOf("書名", "タイトル", "title"),
            exclude = listOf("subtitle", "サブタイトル", "副題")
        )
        // 「巻」単体は他列名に含まれやすいため、「巻数」等より優先度を下げる
        val volIdx = findColIndex(listOf("vol", "巻数", "volume", "巻"))
        val conditionIdx = findColIndex(listOf("コンディション", "condition", "状態"))
        val statusIdx = findColIndex(listOf("ステータス", "status"))

        Log.d("BookStock", "ヘッダー列マッピング: isbn=$isbnIdx, author=$authorIdx, series=$seriesIdx, title=$titleIdx, vol=$volIdx, sub=$subTitleIdx, cond=$conditionIdx, status=$statusIdx")
        // 主要列が未検出の場合、将来のラベル変更にすぐ気付けるよう警告ログを出力する
        val missingColumns = buildList {
            if (isbnIdx < 0) add("ISBN")
            if (titleIdx < 0) add("書名")
            if (volIdx < 0) add("Vol")
            if (conditionIdx < 0) add("コンディション")
            if (statusIdx < 0) add("ステータス")
        }
        if (missingColumns.isNotEmpty()) {
            Log.w("BookStock", "未検出の主要列があります: $missingColumns / 実際のヘッダー: ${rows[0]}")
        }

        val rawRows = mutableListOf<RawLedgerRow>()
        var soldExcluded = 0
        var shortCols = 0
        var blankRows = 0
        val statusMap = mutableMapOf<String, Int>()

        for (i in 1 until rows.size) {
            val cols = rows[i]
            if (i in 1060..1070) {
                Log.d("BookStockDebug", "Ledger[$i]: cols=$cols")
            }
            if (cols.all { it.isBlank() }) {
                blankRows++
                continue
            }

            val rawTitle = if (titleIdx >= 0) cols.getOrElse(titleIdx) { "" } else ""
            val rawIsbn = if (isbnIdx >= 0) cols.getOrElse(isbnIdx) { "" } else ""
            if (rawTitle.isBlank() && rawIsbn.isBlank()) {
                shortCols++
                continue
            }

            val isbn = rawIsbn.replace(Regex("[^0-9X]"), "")
            val author = if (authorIdx >= 0) cols.getOrElse(authorIdx) { "" } else ""
            val seriesTitle = if (seriesIdx >= 0) cols.getOrElse(seriesIdx) { "" } else ""
            val title = rawTitle
            val volFromCol = if (volIdx >= 0) cols.getOrElse(volIdx) { "" }.trim() else ""
            val subTitle = if (subTitleIdx >= 0) cols.getOrElse(subTitleIdx) { "" } else ""
            var condition = if (conditionIdx >= 0) cols.getOrElse(conditionIdx) { "" }.trim() else ""
            val status = if (statusIdx >= 0) cols.getOrElse(statusIdx) { "" }.trim() else ""

            val normStatus = if (status.isBlank()) "(空欄)" else status
            statusMap[normStatus] = (statusMap[normStatus] ?: 0) + 1

            // 売却済み（Sold）や非売品（NotSale）は除外
            if (status.equals("Sold", ignoreCase = true) || status.equals("NotSale", ignoreCase = true)) {
                soldExcluded++
                continue
            }

            // 空欄は総合ランク「D」（標準コンディション）とみなす
            if (condition.isBlank()) {
                condition = "D"
            }

            // タイトルと巻数の決定（Vol列があれば優先し、空欄時はタイトル等から抽出）
            var resolvedTitle = cleanTitleForGroup(title)
            var resolvedVolume = if (volFromCol.isNotBlank()) {
                VolumeUtils.normalizeVolume(volFromCol) ?: volFromCol
            } else {
                extractVolume(title, subTitle)
            }
            var resolvedSubTitle = subTitle

            // seriesTitle から巻数を分離する汎用ロジック
            // 条件を全て満たす場合のみ seriesTitle を「作品名 + 通し番号」として扱う
            val seriesMatch = Regex("^(.+?)\\s*0?(\\d{1,2})$").find(seriesTitle.trim())
            if (seriesMatch != null) {
                val seriesBase = seriesMatch.groupValues[1].trim()
                val seriesVolStr = seriesMatch.groupValues[2]
                val seriesVolNum = seriesVolStr.toIntOrNull()

                // 汎用判定（全AND条件）
                val isValidSplit = seriesVolNum != null
                    && seriesVolNum in 1..99                           // 条件2: 1〜99の範囲（22XXの"22"など3桁以上を除外）
                    && seriesBase.length >= 2                           // 条件5: seriesBase が2文字以上
                    && !seriesBase.first().isDigit()                   // 条件3: seriesBase が数字で始まらない（"1Q84"→"1Q"を防ぐ）
                    && !seriesBase.endsWith("文庫")                    // レーベル略称（"獣文庫"等）を除外
                    && cleanTitleForGroup(seriesBase) != cleanTitleForGroup(title) // 条件4: title と実質同一でない

                if (isValidSplit) {
                    resolvedTitle = seriesBase
                    // Vol列に値がある場合はそちらを優先し、空欄時のみseriesTitle由来の巻数を使う
                    if (volFromCol.isBlank()) {
                        resolvedVolume = seriesVolNum.toString()
                    }
                    if (resolvedSubTitle.isBlank()) {
                        resolvedSubTitle = title // "1.旅の仲間 上1" などをサブタイトルへ
                    }
                }
            }

            if (title.contains("獣の奏者") || seriesTitle.contains("獣の奏者") || subTitle.contains("獣の奏者") ||
                title.contains("指輪") || seriesTitle.contains("指輪")) {
                Log.d("BookStockDebug", "Ledger行: title='$title', sub='$subTitle', series='$seriesTitle' -> resolvedTitle='$resolvedTitle', resolvedVol='$resolvedVolume', sub='$resolvedSubTitle'")
            }

            rawRows.add(
                RawLedgerRow(
                    isbn = isbn,
                    author = author,
                    seriesTitle = seriesTitle,
                    title = resolvedTitle,
                    subTitle = resolvedSubTitle,
                    condition = condition,
                    status = status,
                    volume = resolvedVolume
                )
            )
        }

        // 作品名 + 巻数 + 著者名ごとに集約（小説版とコミック版等の同一タイトル別著者を分離）
        val grouped = rawRows.groupBy {
            val baseTitle = cleanTitleForGroup(it.title)
            val vol = it.volume ?: ""
            val authorKey = it.author.trim().lowercase()
            "${baseTitle}___${vol}___${authorKey}"
        }

        lastSyncStats = SyncStats(
            totalRowsInSheet = rows.size - 1, // ヘッダー除く
            validRows = rawRows.size + soldExcluded,
            soldExcluded = soldExcluded,
            shortColumnsSkipped = shortCols,
            blankRowsSkipped = blankRows,
            totalPhysicalBooks = rawRows.size,
            distinctGroupCount = grouped.size,
            statusBreakdown = statusMap
        )

        Log.d("BookStock", "=== Ledger同期統計詳細 ===")
        Log.d("BookStock", "シート総行数: ${rows.size - 1} 行")
        Log.d("BookStock", "空行除外: $blankRows, 不正/短行除外: $shortCols")
        Log.d("BookStock", "ステータス内訳: $statusMap")
        Log.d("BookStock", "Sold/NotSale除外: $soldExcluded 行")
        Log.d("BookStock", "在庫物理冊数: ${rawRows.size} 冊")
        Log.d("BookStock", "重複集約後の作品・巻数グループ数: ${grouped.size} 件")
        Log.d("BookStock", "===========================")

        val result = mutableListOf<StockItem>()
        for ((_, rows) in grouped) {
            val first = rows.first()
            val baseTitle = cleanTitleForGroup(first.title)
            val volume = first.volume

            // コンディションごとの冊数を集計
            val condCounts = mutableMapOf<String, Int>()
            for (r in rows) {
                condCounts[r.condition] = (condCounts[r.condition] ?: 0) + 1
            }

            val total = rows.size
            val hasObi = condCounts.keys.any { it.contains("B", ignoreCase = true) }
            val hasFirst = condCounts.keys.any { it.contains("S", ignoreCase = true) }
            val isDamaged = condCounts.containsKey("D")

            result.add(
                StockItem(
                    isbn = first.isbn,
                    category = "",
                    seriesTitle = first.seriesTitle,
                    title = baseTitle,
                    subTitle = first.subTitle,
                    publisher = first.author, // 出版社または著者情報
                    volume = volume,
                    totalCount = total,
                    actualCount = total,
                    conditionCounts = condCounts,
                    isUnmarked = condCounts.containsKey("D") && condCounts.size == 1,
                    hasObi = hasObi,
                    isFirstEdition = hasFirst,
                    isDamaged = isDamaged
                )
            )
        }

        return result
    }

    private fun cleanTitleForGroup(title: String): String {
        return VolumeUtils.cleanTitleForGroup(title)
            .replace(Regex("\\s*外伝.*$"), "")
            .trim()
    }

    private fun normalizeTitle(t: String): String {
        return t.replace(Regex("[（(].*?[）)]"), "").replace("\\s+".toRegex(), "").lowercase()
    }

    private fun extractVolume(title: String, subTitle: String): String? {
        val cleanT = title.trim()

        // 1. 書名（title）の末尾数字を最優先（例: "三国志 01" -> "1", "獣の奏者 1" -> "1"）
        val titleNumMatch = Regex("(?:第)?\\s*0?(\\d+)\\s*(?:巻|話)?$").find(cleanT)
        if (titleNumMatch != null) {
            return VolumeUtils.normalizeVolume(titleNumMatch.groupValues[1])
        }

        // 2. 外伝の判定（例: "獣の奏者 外伝" -> "外伝"）
        if (cleanT.contains("外伝") || subTitle.contains("外伝")) {
            return "外伝"
        }

        // 3. 上下中巻の判定
        val text = "$title $subTitle"
        if (Regex("[（(]?上[）)]?$").containsMatchIn(title) || text.contains("上巻")) return "上"
        if (Regex("[（(]?下[）)]?$").containsMatchIn(title) || text.contains("下巻")) return "下"
        if (Regex("[（(]?中[）)]?$").containsMatchIn(title) || text.contains("中巻")) return "中"

        // 4. 書名（title）内の漢数字末尾（例: "三国志 一" -> "1"）
        val titleKanjiMatch = Regex("[（(]?([一二三四五六七八九十]+)[）)]?$").find(cleanT)
        if (titleKanjiMatch != null) {
            return VolumeUtils.normalizeVolume(titleKanjiMatch.groupValues[1])
        }

        // 5. ローマ数字（Ⅰ〜Ⅻ、I〜XII）の検出
        val romanRegex = Regex("(?:[（(［\\[【<＜]?([ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩⅪⅫ])[）)］\\]】>＞]?|(?:^|\\s|[（(])(III|II|IV|VIII|VII|VI|IX|XII|XI|X|V|I)(?:$|\\s|[）)巻話]))")
        val romanMatch = romanRegex.find(text)
        if (romanMatch != null) {
            val matchedRoman = romanMatch.groupValues[1].ifEmpty { romanMatch.groupValues[2] }
            val normalized = VolumeUtils.normalizeVolume(matchedRoman)
            if (normalized != null) return normalized
        }

        // 6. title+subTitle の末尾数字または途中の巻数表現
        val numMatch = Regex("(?:第)?\\s*0?(\\d+)\\s*(?:巻|話)?$").find(text)
            ?: Regex("(?:第)?\\s*0?(\\d+)\\s*(?:巻|話)").find(text)
        if (numMatch != null) return VolumeUtils.normalizeVolume(numMatch.groupValues[1])

        // 7. text 全体の漢数字
        val kanjiMatch = Regex("[（(]?([一二三四五六七八九十]+)[）)]?$").find(text)
        if (kanjiMatch != null) {
            return VolumeUtils.normalizeVolume(kanjiMatch.groupValues[1])
        }

        return null
    }

    private fun splitCsvLine(line: String): List<String> {
        val list = mutableListOf<String>()
        var insideQuote = false
        val sb = StringBuilder()
        for (c in line) {
            when (c) {
                '"' -> insideQuote = !insideQuote
                ',' -> {
                    if (insideQuote) sb.append(c)
                    else {
                        list.add(sb.toString().trim())
                        sb.clear()
                    }
                }
                else -> sb.append(c)
            }
        }
        list.add(sb.toString().trim())
        return list
    }
}
