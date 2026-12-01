package com.example.bookstock.modules.vision

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.bookstock.modules.matcher.SetMatcher
import com.example.bookstock.modules.matcher.VolumeUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * モジュール2: 背表紙・画像解析モジュール (Kotlin版)
 * 仕様書: docs/02_shelf_analyzer.md
 */

data class ScannedSpine(
    val title: String,
    val volume: String,
    val author: String? = null,
    val hasObi: Boolean = false, // 各巻の帯（オビ）の有無
    val formatHint: String? = null // 背表紙の見た目から分かる判型目安
)

/**
 * Gemini API から取得した利用可能モデル情報
 */
data class GeminiModelInfo(
    val id: String,
    val displayName: String,
    val description: String = ""
)

/**
 * 背表紙解析結果とDecision-1後処理判定結果をまとめたクラス
 */
data class ShelfAnalysisOutput(
    val spines: List<ScannedSpine>,
    val decisionsByKey: Map<String, DecisionResult> = emptyMap()
)

class ShelfAnalyzer(
    var apiKey: String = "",
    var modelName: String = "gemini-3.5-flash-lite",
    var fallbackModelName: String = "gemini-3.5-flash-lite",
    var enableDecisionPrecheck: Boolean = true
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    val decisionAnalyzer: DecisionAnalyzer by lazy {
        DecisionAnalyzer(apiKey = apiKey)
    }

    /**
     * Gemini API から現在利用可能なモデル一覧（generateContent対応モデル）を取得する
     * @param includeLegacyAndSpecialized true の場合は 1.5等の旧世代や画像生成系等も含めて全件返す
     */
    suspend fun fetchAvailableModels(
        targetApiKey: String = apiKey,
        includeLegacyAndSpecialized: Boolean = false
    ): Result<List<GeminiModelInfo>> = withContext(Dispatchers.IO) {
        val key = targetApiKey.trim()
        if (key.isBlank()) {
            return@withContext Result.failure(Exception("APIキーを入力してから取得してください。"))
        }

        try {
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models?key=$key&pageSize=100"
            val request = Request.Builder()
                .url(endpoint)
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("モデル一覧取得エラー (${response.code}): $bodyStr"))
                }

                val root = JSONObject(bodyStr)
                val modelsArr = root.optJSONArray("models") ?: JSONArray()
                val resultList = mutableListOf<GeminiModelInfo>()

                for (i in 0 until modelsArr.length()) {
                    val obj = modelsArr.optJSONObject(i) ?: continue
                    val fullName = obj.optString("name", "")
                    val id = fullName.removePrefix("models/").trim()
                    if (id.isBlank()) continue

                    val displayName = obj.optString("displayName", id).ifBlank { id }
                    val description = obj.optString("description", "")

                    // generateContent に対応しているモデルのみ抽出
                    val methods = obj.optJSONArray("supportedGenerationMethods") ?: JSONArray()
                    var supportsGenerateContent = false
                    for (m in 0 until methods.length()) {
                        if (methods.optString(m) == "generateContent") {
                            supportsGenerateContent = true
                            break
                        }
                    }
                    if (!supportsGenerateContent) continue

                    val lowerId = id.lowercase()
                    val lowerDisplay = displayName.lowercase()

                    // テキスト/画像理解に無関係なモデルを基本除外
                    if (lowerId.contains("embedding") || lowerId.contains("tts") ||
                        lowerId.contains("robotics") || lowerId.contains("aqa") ||
                        lowerId.contains("imagen") || lowerId.contains("veo") ||
                        lowerId.contains("lyria") || lowerId.contains("decision")
                    ) {
                        continue
                    }

                    if (!includeLegacyAndSpecialized) {
                        // カオス解消のため、旧世代・画像生成(NanoBanana等)・音声専用・Gemma等を除外
                        if (!lowerId.startsWith("gemini")) continue

                        val isLegacy = lowerId.startsWith("gemini-1.0") ||
                            lowerId.startsWith("gemini-1.5") ||
                            lowerId.startsWith("gemini-2.0") ||
                            lowerId.startsWith("gemini-2.5") ||
                            lowerId.startsWith("gemini-pro") ||
                            lowerId == "gemini-flash-latest" ||
                            lowerId == "gemini-pro-latest"

                        val isSpecializedNoise = lowerId.contains("banana") ||
                            lowerDisplay.contains("banana") ||
                            lowerId.contains("nano") ||
                            lowerDisplay.contains("nano") ||
                            lowerId.contains("image") ||
                            lowerId.contains("audio") ||
                            lowerId.contains("live") ||
                            lowerId.contains("computer-use") ||
                            lowerId.contains("deep-research")

                        if (isLegacy || isSpecializedNoise) continue
                    }

                    resultList.add(GeminiModelInfo(id = id, displayName = displayName, description = description))
                }

                // 新世代・実用モデルが上に並ぶようスコア付けしてソート
                val sorted = resultList.sortedWith(
                    compareByDescending<GeminiModelInfo> { modelPriorityScore(it.id) }
                        .thenByDescending { it.id }
                )
                Result.success(sorted)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun modelPriorityScore(id: String): Int {
        val lower = id.lowercase()
        var score = 0
        when {
            lower.startsWith("gemini-4") -> score += 400
            lower.startsWith("gemini-3.8") -> score += 380
            lower.startsWith("gemini-3.5") -> score += 350
            lower.startsWith("gemini-3") -> score += 300
            lower.startsWith("gemini-2.5") -> score += 250
            lower.startsWith("gemini-2.0") -> score += 200
            lower.startsWith("gemini-1.5") -> score += 150
        }
        if (lower.contains("flash")) score += 20
        if (lower.contains("hydrogen") || lower.contains("carbon") || lower.contains("neon") || lower.contains("pro")) score += 10
        if (lower.contains("preview") || lower.contains("exp")) score -= 5
        return score
    }

    /**
     * 503（混雑）/ 429（制限）時に待機リトライしながら Vision API を呼び出す
     */
    private suspend fun executeVisionWithRetry(
        targetModel: String,
        payloadJson: String,
        onProgress: ((String) -> Unit)?
    ): Pair<Int, String> {
        val cleanModel = targetModel.trim().removePrefix("models/")
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent?key=$apiKey"
        val waitMsList = listOf(2000L, 4000L)
        var lastCode = -1
        var lastBody = ""

        for (attempt in 0..waitMsList.size) {
            val request = Request.Builder()
                .url(endpoint)
                .post(payloadJson.toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                lastCode = response.code
                lastBody = response.body?.string() ?: ""
                if (response.isSuccessful) {
                    return Pair(lastCode, lastBody)
                }

                // 503 / 429 以外はリトライしても改善しないため即時終了
                if (lastCode != 503 && lastCode != 429) {
                    return Pair(lastCode, lastBody)
                }
            }

            if (attempt < waitMsList.size) {
                val waitSec = waitMsList[attempt] / 1000
                Log.w("ShelfAnalyzer", "[$cleanModel] HTTP $lastCode のため ${waitSec}秒後にリトライ (${attempt + 2}/${waitMsList.size + 1})")
                onProgress?.invoke("$cleanModel が混雑中 ($lastCode)... ${waitSec}秒後に再試行 (${attempt + 2}/${waitMsList.size + 1})")
                delay(waitMsList[attempt])
            }
        }
        return Pair(lastCode, lastBody)
    }

    /**
     * 背表紙の解析および事前判定を実行する
     */
    suspend fun analyzeShelf(
        bitmap: Bitmap,
        onProgress: ((String) -> Unit)? = null
    ): Result<ShelfAnalysisOutput> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(Exception("Gemini APIキーが設定されていません。右上の設定から入力してください。"))
        }

        try {
            // 画像をBase64にエンコード（細かい縦書き文字を潰さないよう長辺2048px・高品質JPEGにリサイズ）
            val resized = resizeBitmap(bitmap, 2048)
            val stream = ByteArrayOutputStream()
            resized.compress(Bitmap.CompressFormat.JPEG, 90, stream)
            val base64Image = Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)

            // 1. 先入観なしでメインAPIが背表紙の文字認識（タイトル・巻数・著者・帯・判型目安）を実行
            val prompt = """あなたはブックオフや古本屋の仕入れプロフェッショナルです。
提供された画像に写っている本の「背表紙」（または表紙）を、左から順に確認してください。
写っている本について、画像から実際に読み取れた作品タイトル、巻数、著者名、判型目安、および「帯（オビ）が巻かれているか(hasObi)」を特定し、以下の形式のJSON配列のみを出力してください。
Markdownコードブロック等は含めず、純粋なJSON文字列だけを返してください。

【重要な注意事項（厳守）】
1. ハルシネーション（捏造・当てずっぽう）は厳禁です！背表紙の文字が不鮮明・ピンボケ・見切れ等で確実に読めない本を、有名な別作品名に勝手に変換したり推測で補完したりしないでください。読めない本は出力から除外してください。
2. 必ず画像に印字されている実際の文字を忠実に読み取ってから作品名を判断してください。
3. 文庫レーベル全体の通し番号（例: 「吉川英治歴史時代文庫 33〜40」のような作家全集・レーベル全体の分類通し番号）は絶対に巻数にしないでください。
4. 必ず「その作品自体の巻数」（例: 三国志であれば『一』『二』または『1』『2』...）を特定してvolumeに入れてください。
5. タイトルにはレーベル名（「角川文庫」「新潮文庫」「吉川英治歴史時代文庫」など）を含めず、作品名のみを抽出してください。

[
  {
    "title": "画像から読み取った作品タイトル（シリーズ名。レーベル名や巻数、サブタイトルは除く）",
    "volume": "作品自体の巻数（半角数字、または'上','下','中','I','II'など。レーベル通し番号は不可）",
    "author": "著者名（読める場合）",
    "format": "見た目やレーベルから判断できる判型（'文庫', 'コミック単行本', '完全版＆愛蔵版', '大判コミック', 'コンビニコミック', '新書', '小説単行本', 'ムックサイズ', '不明' から選択）",
    "hasObi": true または false（背表紙の下部等に帯が巻かれていればtrue、なければfalse）
  }
]"""

            val jsonBody = JSONObject().apply {
                put("contents", JSONArray().apply {
                    put(JSONObject().apply {
                        put("parts", JSONArray().apply {
                            put(JSONObject().put("text", prompt))
                            put(JSONObject().apply {
                                put("inlineData", JSONObject().apply {
                                    put("mimeType", "image/jpeg")
                                    put("data", base64Image)
                                })
                            })
                        })
                    })
                })
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.1)
                    put("responseMimeType", "application/json")
                })
            }

            val payloadJson = jsonBody.toString()
            val primaryModel = modelName.trim().removePrefix("models/")
            onProgress?.invoke("$primaryModel で背表紙を読み取り中...")
            var (statusCode, bodyStr) = executeVisionWithRetry(primaryModel, payloadJson, onProgress)

            // メインモデルが 503 / 429 のまま通らず、別の予備モデルが設定されている場合は自動フォールバック
            val fallbackModel = fallbackModelName.trim().removePrefix("models/")
            if ((statusCode == 503 || statusCode == 429) &&
                fallbackModel.isNotBlank() &&
                fallbackModel != primaryModel
            ) {
                Log.w("ShelfAnalyzer", "$primaryModel が混雑 ($statusCode) のため予備モデル $fallbackModel へ自動切替")
                onProgress?.invoke("予備モデル ($fallbackModel) へ自動切替して再解析中...")
                val fallbackRes = executeVisionWithRetry(fallbackModel, payloadJson, onProgress)
                statusCode = fallbackRes.first
                bodyStr = fallbackRes.second
            }

            if (statusCode !in 200..299) {
                return@withContext Result.failure(Exception("APIエラー ($statusCode): $bodyStr"))
            }

            val root = JSONObject(bodyStr)
            val candidates = root.optJSONArray("candidates")
            val text = candidates?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text") ?: "[]"

            val cleanJson = text.replace("```json", "").replace("```", "").trim()
            Log.d("BookStockDebug", "Gemini Vision 生JSON: $cleanJson")
            val jsonArr = JSONArray(cleanJson)
            val spines = mutableListOf<ScannedSpine>()
            for (i in 0 until jsonArr.length()) {
                val item = jsonArr.getJSONObject(i)
                val rawTitle = item.optString("title").trim()
                val rawVol = item.optString("volume").trim()
                val author = item.optString("author").takeIf { it.isNotBlank() }
                val hasObi = item.optBoolean("hasObi", false)
                val formatHint = item.optString("format", "").trim().takeIf { it.isNotBlank() && it != "不明" }

                // タイトルから末尾の巻数をクリーンにし、巻数文字列を算用数字に正規化
                val cleanTitle = VolumeUtils.cleanTitleForGroup(rawTitle).ifEmpty { rawTitle }
                val normalizedVol = VolumeUtils.normalizeVolume(rawVol) ?: rawVol

                if (cleanTitle.isNotEmpty()) {
                    spines.add(
                        ScannedSpine(
                            title = cleanTitle,
                            volume = normalizedVol,
                            author = author,
                            hasObi = hasObi,
                            formatHint = formatHint
                        )
                    )
                }
            }

            // 2. 後処理: 読み取った各作品について Gemini Decision-1 で一括並列判定（全巻数・完結状況・判型）
            var decisionsByKey = emptyMap<String, DecisionResult>()
            if (enableDecisionPrecheck && spines.isNotEmpty()) {
                val groupedForDecision = spines.groupBy { SetMatcher.normalizeTitleKey(it.title) }
                val queryInputs = groupedForDecision.map { (normKey, list) ->
                    val rep = list.first()
                    val bestAuthor = list.firstNotNullOfOrNull { it.author?.takeIf { a -> a.isNotBlank() } }
                    val bestFormat = list.firstNotNullOfOrNull { it.formatHint?.takeIf { f -> f.isNotBlank() } }
                    val observed = list.mapNotNull { VolumeUtils.normalizeVolume(it.volume) }.distinct()
                    SeriesQueryInput(
                        key = normKey,
                        title = rep.title,
                        author = bestAuthor,
                        formatHint = bestFormat,
                        observedVolumes = observed
                    )
                }
                onProgress?.invoke("Decision-1 で ${queryInputs.size}作品の情報・全巻数を一括判定中...")
                decisionAnalyzer.apiKey = apiKey
                val decisionCall = decisionAnalyzer.evaluateSeriesBatch(queryInputs)
                if (decisionCall.isSuccess) {
                    decisionsByKey = decisionCall.getOrDefault(emptyMap())
                    Log.d("ShelfAnalyzer", "Decision-1 後処理判定成功: ${decisionsByKey.size}作品")
                } else {
                    Log.w("ShelfAnalyzer", "Decision-1 判定スキップ/失敗: ${decisionCall.exceptionOrNull()?.message}")
                }
            }

            Result.success(ShelfAnalysisOutput(spines = spines, decisionsByKey = decisionsByKey))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 従来の互換メソッド（List<ScannedSpine> のみ返す）
     */
    suspend fun analyzeShelfBitmap(bitmap: Bitmap): Result<List<ScannedSpine>> {
        return analyzeShelf(bitmap).map { it.spines }
    }

    private fun resizeBitmap(source: Bitmap, maxDimension: Int): Bitmap {
        val width = source.width
        val height = source.height
        if (width <= maxDimension && height <= maxDimension) return source

        val ratio = width.toFloat() / height.toFloat()
        val newWidth: Int
        val newHeight: Int
        if (width > height) {
            newWidth = maxDimension
            newHeight = (maxDimension / ratio).toInt()
        } else {
            newHeight = maxDimension
            newWidth = (maxDimension * ratio).toInt()
        }
        return Bitmap.createScaledBitmap(source, newWidth, newHeight, true)
    }
}
