package com.example.bookstock.modules.vision

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Gemini Decision-1 (Decisions API) 評価モジュール
 *
 * 公式エンドポイント: POST https://generativelanguage.googleapis.com/v1beta/decisions
 * メインAPIで背表紙から読み取った各作品（複数可）について、
 * 1リクエスト・出力トークン0（入力のみ課金）で並列に
 * ① 完結ステータス（5択）
 * ② 全巻数 / 既刊数（1〜255巻テーブル）
 * ③ 刊行形態・判型（9択）
 * を一括判定します。
 */
data class DecisionResult(
    val completionStatus: String? = null,
    val totalVolumes: Int? = null,
    val isStoreComplete: Boolean? = null,
    val formatType: String? = null,
    val hasObiInPhoto: Boolean? = null,
    val confidenceScores: Map<String, Double> = emptyMap(),
    val rawResponse: String = ""
)

/**
 * メインAPIの認識結果からDecision-1へ渡す作品ごとの情報
 */
data class SeriesQueryInput(
    val key: String,
    val title: String,
    val author: String? = null,
    val formatHint: String? = null,
    val observedVolumes: List<String> = emptyList()
)

class DecisionAnalyzer(
    var apiKey: String = "",
    var modelName: String = "gemini-decision-1"
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    // Decisions API choice の上限は 2〜255 択（1巻〜255巻の255個）
    private val totalVolumeCriteria: Map<String, String> = (1..255).associate { num ->
        num.toString() to "全${num}巻（または既刊${num}巻）"
    }

    // 完結ステータスの5択定義
    private val completionStatusCriteria: Map<String, String> = linkedMapOf(
        "完結済み" to "完結済み（最終巻まで刊行済み）",
        "現在進行系" to "現在進行系（連載中・定期的に新刊が刊行されている）",
        "更新停止" to "未完結だが作者逝去・無期限休載等で事実上完結扱い（例: NANA、イタズラなKiss）",
        "長期休載" to "未完結で刊行間隔が年単位・長期休載中（例: HUNTER×HUNTER、バガボンド、ガラスの仮面）",
        "変則連載" to "変則連載・新装版等で巻数把握が特殊（例: ファイブスター物語）"
    )

    // 刊行形態（判型）の9択定義
    private val formatTypeCriteria: Map<String, String> = linkedMapOf(
        "文庫" to "文庫版（文庫サイズの書籍・コミック文庫）",
        "コミック単行本" to "新書判・B6判等の通常のコミック単行本",
        "完全版＆愛蔵版" to "完全版・愛蔵版・新装版などの上位版",
        "大判コミック" to "ワイド判・大判コミック",
        "コンビニコミック" to "コンビニ廉価版コミック",
        "新書" to "新書（ノベルズ含む）",
        "小説単行本" to "四六判・ハードカバー等の小説単行本",
        "ムックサイズ" to "ムック・大型本",
        "その他特殊判型" to "上記に当てはまらない特殊判型"
    )

    /**
     * メインAPIが認識した複数作品を1回の Decisions API 呼び出しで並列判定する
     */
    suspend fun evaluateSeriesBatch(
        seriesList: List<SeriesQueryInput>
    ): Result<Map<String, DecisionResult>> = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isBlank()) {
            return@withContext Result.failure(Exception("APIキーが未設定のためDecision-1判定をスキップします"))
        }
        if (seriesList.isEmpty()) {
            return@withContext Result.success(emptyMap())
        }

        try {
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/decisions"

            // inputテキストとして認識された作品一覧を構築
            val inputText = buildString {
                append("以下は日本の書店・古本屋の棚から読み取った書籍シリーズの一覧です。各作品の日本国内における書籍情報（完結状態・最新の全巻数・刊行形態）を判定してください。\n\n")
                seriesList.forEachIndexed { idx, s ->
                    append("[作品$idx] 作品名: ${s.title}")
                    if (!s.author.isNullOrBlank()) append(" / 著者: ${s.author}")
                    if (!s.formatHint.isNullOrBlank()) append(" / 背表紙からの判型目安: ${s.formatHint}")
                    if (s.observedVolumes.isNotEmpty()) {
                        append(" / 店頭で今回確認できた巻: ${s.observedVolumes.joinToString(",")}")
                    }
                    append("\n")
                }
            }

            // 作品ごとに3問ずつ questions マップに追加（1〜1000問まで1回で処理可能）
            val questionsJson = JSONObject()
            val volumeCriteriaJson = JSONObject(totalVolumeCriteria)
            val statusCriteriaJson = JSONObject(completionStatusCriteria)
            val formatCriteriaJson = JSONObject(formatTypeCriteria)

            seriesList.forEachIndexed { idx, s ->
                val authorDesc = s.author?.takeIf { it.isNotBlank() }?.let { "（著者: $it）" } ?: ""
                val formatDesc = s.formatHint?.takeIf { it.isNotBlank() }?.let { "［判型目安: $it］" } ?: ""

                questionsJson.put("s${idx}_status", JSONObject().apply {
                    put("type", "choice")
                    put("instructions", "『${s.title}』$authorDesc$formatDesc の日本国内での刊行・連載ステータスはどれですか？")
                    put("criteria", statusCriteriaJson)
                })

                questionsJson.put("s${idx}_total", JSONObject().apply {
                    put("type", "choice")
                    put(
                        "instructions",
                        "『${s.title}』$authorDesc$formatDesc の作品全体の全巻数（完結済みなら最終巻数、連載中なら最新の既刊巻数）は何巻ですか？" +
                            "店頭で確認できた巻数に引っ張られず、その作品の実際の総巻数（例: 全20巻のうち11巻までしか店頭になくても 20）を選んでください。"
                    )
                    put("criteria", volumeCriteriaJson)
                })

                questionsJson.put("s${idx}_format", JSONObject().apply {
                    put("type", "choice")
                    put("instructions", "『${s.title}』$authorDesc$formatDesc の刊行形態・判型はどれですか？")
                    put("criteria", formatCriteriaJson)
                })
            }

            val requestJson = JSONObject().apply {
                put("model", modelName.removePrefix("models/"))
                put("input", inputText)
                put("questions", questionsJson)
            }

            val request = Request.Builder()
                .url(endpoint)
                .addHeader("x-goog-api-key", trimmedKey)
                .post(requestJson.toString().toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    Log.w("DecisionAnalyzer", "Decisions API応答エラー (${response.code}): $bodyStr")
                    return@withContext Result.failure(Exception("Decision-1 APIエラー (${response.code}): $bodyStr"))
                }

                val resultMap = parseBatchResponse(bodyStr, seriesList)
                Log.d("DecisionAnalyzer", "Decision-1 一括判定成功: ${resultMap.size}作品")
                Result.success(resultMap)
            }
        } catch (e: Exception) {
            Log.e("DecisionAnalyzer", "Decision-1 呼び出し例外: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Decisions API (/v1beta/decisions) のレスポンスJSONを作品ごとに解析
     */
    private fun parseBatchResponse(
        bodyStr: String,
        seriesList: List<SeriesQueryInput>
    ): Map<String, DecisionResult> {
        val out = mutableMapOf<String, DecisionResult>()
        try {
            val root = JSONObject(bodyStr)
            // 公式仕様: "answers" または "results" マップ
            val answersObj = root.optJSONObject("answers") ?: root.optJSONObject("results") ?: return out

            seriesList.forEachIndexed { idx, series ->
                val statusObj = answersObj.optJSONObject("s${idx}_status")
                val totalObj = answersObj.optJSONObject("s${idx}_total")
                val formatObj = answersObj.optJSONObject("s${idx}_format")

                val statusKey = extractChoiceValue(statusObj)
                val statusLabel = statusKey?.let { completionStatusCriteria[it] ?: it }

                val totalStr = extractChoiceValue(totalObj)
                val totalVol = totalStr?.toIntOrNull()

                val formatKey = extractChoiceValue(formatObj)

                val scores = mutableMapOf<String, Double>()
                statusObj?.optDouble("confidence", Double.NaN)?.takeIf { !it.isNaN() }?.let { scores["status"] = it }
                totalObj?.optDouble("confidence", Double.NaN)?.takeIf { !it.isNaN() }?.let { scores["total"] = it }
                formatObj?.optDouble("confidence", Double.NaN)?.takeIf { !it.isNaN() }?.let { scores["format"] = it }

                Log.d(
                    "DecisionAnalyzer",
                    "Decision-1[${series.title}]: status=$statusKey(${scores["status"]}), total=$totalVol(${scores["total"]}), format=$formatKey"
                )

                out[series.key] = DecisionResult(
                    completionStatus = statusLabel,
                    totalVolumes = totalVol,
                    formatType = formatKey,
                    confidenceScores = scores,
                    rawResponse = bodyStr
                )
            }
        } catch (e: Exception) {
            Log.w("DecisionAnalyzer", "Decisions APIレスポンスパース警告: ${e.message}")
        }
        return out
    }

    private fun extractChoiceValue(obj: JSONObject?): String? {
        if (obj == null) return null
        return obj.optString("choice", "")
            .ifBlank { obj.optString("value", "") }
            .ifBlank { obj.optString("selectedOption", "") }
            .takeIf { it.isNotBlank() }
    }
}
