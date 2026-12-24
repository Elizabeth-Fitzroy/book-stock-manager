package com.example.bookstock

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.bookstock.modules.market.MarketResearcher
import com.example.bookstock.modules.market.MarketSearchLinks
import com.example.bookstock.modules.matcher.MatchedSeriesStatus
import com.example.bookstock.modules.matcher.SetMatcher
import com.example.bookstock.modules.stock.GoogleAuthHelper
import com.example.bookstock.modules.stock.TokenResult
import com.example.bookstock.modules.stock.StockItem
import com.example.bookstock.modules.stock.StockProvider
import com.example.bookstock.modules.vision.GeminiModelInfo
import com.example.bookstock.modules.vision.ShelfAnalyzer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream

class MainActivity : ComponentActivity() {
    private val stockProvider = StockProvider()
    private val shelfAnalyzer = ShelfAnalyzer()
    private val setMatcher = SetMatcher()
    private val marketResearcher = MarketResearcher()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        shelfAnalyzer.apiKey = prefs.getString("gemini_api_key", "") ?: ""
        shelfAnalyzer.modelName = prefs.getString("gemini_model_name", "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite"
        shelfAnalyzer.fallbackModelName = prefs.getString("gemini_fallback_model_name", "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite"
        shelfAnalyzer.enableDecisionPrecheck = prefs.getBoolean("use_gemini_decision", true)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xFF0F172A)
                ) {
                    MainScreen(
                        stockProvider = stockProvider,
                        shelfAnalyzer = shelfAnalyzer,
                        setMatcher = setMatcher,
                        marketResearcher = marketResearcher,
                        onSaveConfig = { key, model, fallbackModel, useDecision ->
                            shelfAnalyzer.apiKey = key
                            shelfAnalyzer.modelName = model
                            shelfAnalyzer.fallbackModelName = fallbackModel
                            shelfAnalyzer.enableDecisionPrecheck = useDecision
                            prefs.edit()
                                .putString("gemini_api_key", key)
                                .putString("gemini_model_name", model)
                                .putString("gemini_fallback_model_name", fallbackModel)
                                .putBoolean("use_gemini_decision", useDecision)
                                .apply()
                        }
                    )
                }
            }
        }
    }
}

data class CardDisplayItem(
    val match: MatchedSeriesStatus,
    val links: MarketSearchLinks
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    stockProvider: StockProvider,
    shelfAnalyzer: ShelfAnalyzer,
    setMatcher: SetMatcher,
    marketResearcher: MarketResearcher,
    onSaveConfig: (String, String, String, Boolean) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val googleAuthHelper = remember { GoogleAuthHelper(context) }
    var currentAccount by remember { mutableStateOf(googleAuthHelper.getSavedAccountName()) }

    var selectedTab by remember { mutableStateOf(0) }
    var isLoading by remember { mutableStateOf(false) }
    var loadingMessage by remember { mutableStateOf("") }
    var showSettingsDialog by remember { mutableStateOf(false) }

    var displayCards by remember { mutableStateOf<List<CardDisplayItem>>(emptyList()) }
    var lastShareImageUri by remember { mutableStateOf<Uri?>(null) }

    var searchQuery by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<StockItem>>(emptyList()) }
    var stockCount by remember { mutableStateOf(0) }

    // Google 権限同意画面（初回認証）ランチャー
    var pendingConsentIntent by remember { mutableStateOf<Intent?>(null) }
    val consentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            Log.d("BookStock", "ユーザーによるSheetsアクセス同意を確認しました")
            Toast.makeText(context, "Google権限が付与されました。同期中...", Toast.LENGTH_SHORT).show()
            // 同意完了後に同期を再実行
            scope.launch {
                isLoading = true
                loadingMessage = "Google Sheets API (v4) からデータ取得中..."
                val tokenRes = googleAuthHelper.fetchToken(currentAccount)
                if (tokenRes is TokenResult.Success) {
                    val res = stockProvider.syncFromSheet(tokenRes.token)
                    isLoading = false
                    if (res.isSuccess) {
                        stockCount = res.getOrDefault(0)
                        searchResults = stockProvider.searchByKeyword("")
                        val stats = stockProvider.lastSyncStats
                        val toastMsg = "同期完了: ${stockCount}種 (実在庫${stats.totalPhysicalBooks}冊 / Sold${stats.soldExcluded}冊除外) [Sheets API]"
                        Toast.makeText(context, toastMsg, Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(context, "同期エラー: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                    }
                } else {
                    isLoading = false
                    Toast.makeText(context, "トークン再取得失敗", Toast.LENGTH_LONG).show()
                }
            }
        } else {
            Log.w("BookStock", "権限同意がキャンセルまたは失敗しました: resultCode=${result.resultCode}")
            Toast.makeText(context, "Google権限の許可がキャンセルされました", Toast.LENGTH_LONG).show()
        }
    }

    // スプレッドシート同期用関数
    val syncStockData: () -> Unit = {
        scope.launch {
            isLoading = true
            loadingMessage = if (currentAccount != null) {
                "Googleアカウント認証中 (${currentAccount})..."
            } else {
                "スプレッドシート(Ledger)を同期中..."
            }

            var token: String? = null
            if (currentAccount != null) {
                when (val tokenRes = googleAuthHelper.fetchToken(currentAccount)) {
                    is TokenResult.Success -> {
                        token = tokenRes.token
                        loadingMessage = "Google Sheets API (v4) から非公開データを取得中..."
                    }
                    is TokenResult.NeedConsent -> {
                        isLoading = false
                        Log.d("BookStock", "初回同意画面を起動します")
                        consentLauncher.launch(tokenRes.intent)
                        return@launch
                    }
                    is TokenResult.Error -> {
                        Log.e("BookStock", "トークン取得エラー: ${tokenRes.message}")
                        loadingMessage = "トークン取得失敗。公開URLから試行中..."
                    }
                }
            }

            var res = stockProvider.syncFromSheet(token)
            // 401エラー（トークン期限切れ・無効化）の場合は古いキャッシュを破棄して1度だけリトライ
            if (res.isFailure && token != null && res.exceptionOrNull()?.message?.contains("401") == true) {
                Log.w("BookStock", "401エラーを検出したため、OAuthトークンを破棄して再取得します")
                loadingMessage = "認証トークンを更新中..."
                googleAuthHelper.clearToken(token)
                when (val retryTokenRes = googleAuthHelper.fetchToken(currentAccount)) {
                    is TokenResult.Success -> {
                        token = retryTokenRes.token
                        loadingMessage = "Google Sheets API (v4) から再取得中..."
                        res = stockProvider.syncFromSheet(token)
                    }
                    is TokenResult.NeedConsent -> {
                        isLoading = false
                        consentLauncher.launch(retryTokenRes.intent)
                        return@launch
                    }
                    is TokenResult.Error -> {
                        Log.e("BookStock", "トークン再取得エラー: ${retryTokenRes.message}")
                    }
                }
            }
            isLoading = false
            if (res.isSuccess) {
                stockCount = res.getOrDefault(0)
                searchResults = stockProvider.searchByKeyword("")
                val stats = stockProvider.lastSyncStats
                val methodDesc = if (token != null) "Sheets API" else "公開CSV"
                val toastMsg = "同期完了: ${stockCount}種 (実在庫${stats.totalPhysicalBooks}冊 / Sold${stats.soldExcluded}冊除外) [$methodDesc]"
                Toast.makeText(context, toastMsg, Toast.LENGTH_LONG).show()
            } else {
                val err = res.exceptionOrNull()?.message ?: "不明なエラー"
                Log.e("BookStock", "同期失敗: $err")
                Toast.makeText(context, "同期エラー: $err", Toast.LENGTH_LONG).show()
            }
        }
    }

    // Google アカウント選択ランチャー
    val accountPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val accountName = result.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)
            if (!accountName.isNullOrEmpty()) {
                googleAuthHelper.saveAccountName(accountName)
                currentAccount = accountName
                Toast.makeText(context, "連携アカウント: $accountName", Toast.LENGTH_SHORT).show()
                syncStockData()
            }
        }
    }

    // 初回自動同期（保存済みアカウントがある場合は認証トークン付きで取得）
    LaunchedEffect(Unit) {
        syncStockData()
    }

    // カメラ撮影後の解析処理（メインAPI 背表紙読み取り → Decision-1 作品判定 → 在庫突合）
    val processBitmap: (Bitmap) -> Unit = { bitmap ->
        // 外部アプリ（Googleレンズ/Gemini等）へいつでも共有できるよう直近画像を1枚キャッシュ保存
        lastShareImageUri = saveShareBitmapToCache(context, bitmap)

        scope.launch {
            isLoading = true
            loadingMessage = "AIが背表紙を読み取り中..."
            Log.d("BookStock", "画像解析開始: 幅=${bitmap.width}, 高さ=${bitmap.height}, Decision後処理=${shelfAnalyzer.enableDecisionPrecheck}")
            val visionRes = shelfAnalyzer.analyzeShelf(bitmap) { progressMsg ->
                scope.launch(Dispatchers.Main) {
                    loadingMessage = progressMsg
                }
            }
            if (visionRes.isSuccess) {
                val output = visionRes.getOrNull()
                val scannedBooks = output?.spines ?: emptyList()
                val decisionsByKey = output?.decisionsByKey ?: emptyMap()

                Log.d("BookStock", "背表紙認識成功: ${scannedBooks.size} 冊検出, Decision=${decisionsByKey.size}作品")
                loadingMessage = "在庫突合＆検索リンクを生成中..."
                val matches = setMatcher.match(scannedBooks, stockProvider, decisionsByKey)

                val cards = matches.map { match ->
                    val links = marketResearcher.buildSearchLinks(
                        title = match.title,
                        formatType = match.formatType,
                        isCompleteSet = match.canCompleteByStore || match.canCompleteByMerged || match.canCompleteByB || match.canCompleteByBS
                    )
                    CardDisplayItem(match = match, links = links)
                }
                displayCards = cards
                selectedTab = 0
            } else {
                val err = visionRes.exceptionOrNull()?.message ?: "解析エラー"
                Log.e("BookStock", "Vision解析エラー: $err")
                Toast.makeText(context, err, Toast.LENGTH_LONG).show()
            }
            isLoading = false
        }
    }

    // フル解像度カメラ撮影用の一時ファイルとURI
    var pendingPhotoFile by remember { mutableStateOf<File?>(null) }
    var pendingPhotoUri by remember { mutableStateOf<Uri?>(null) }

    // カメラ起動ランチャー（TakePicture によりフル解像度画像を取得）
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { isSuccess ->
        val uri = pendingPhotoUri
        val file = pendingPhotoFile
        pendingPhotoUri = null
        pendingPhotoFile = null

        if (isSuccess && uri != null) {
            val bitmap = loadCorrectedBitmap(context, uri, maxDimension = 2560)
            file?.delete()
            if (bitmap != null) {
                processBitmap(bitmap)
            } else {
                Toast.makeText(context, "撮影した画像の読み込みに失敗しました", Toast.LENGTH_SHORT).show()
            }
        } else {
            file?.delete()
            Log.d("BookStock", "カメラ撮影がキャンセルされました")
        }
    }

    // フル解像度カメラを起動する共通処理
    val launchFullResCamera: () -> Unit = {
        try {
            val imageFile = File.createTempFile("shelf_", ".jpg", context.cacheDir)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", imageFile)
            pendingPhotoFile = imageFile
            pendingPhotoUri = uri
            cameraLauncher.launch(uri)
        } catch (e: Exception) {
            Log.e("BookStock", "カメラ一時ファイル作成エラー: ${e.message}", e)
            Toast.makeText(context, "カメラの起動に失敗しました: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // カメラ権限ランチャー
    val cameraPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
        if (isGranted) {
            Log.d("BookStock", "カメラ権限が付与されました。カメラを起動します。")
            launchFullResCamera()
        } else {
            Log.e("BookStock", "カメラ権限が拒否されました")
            Toast.makeText(context, "カメラの使用権限が必要です", Toast.LENGTH_LONG).show()
        }
    }

    // 画像ギャラリー選択ランチャー（回転補正・適切なリサイズを実施）
    val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            val bitmap = loadCorrectedBitmap(context, uri, maxDimension = 2560)
            if (bitmap != null) {
                processBitmap(bitmap)
            } else {
                Toast.makeText(context, "画像の読み込みに失敗しました", Toast.LENGTH_SHORT).show()
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Book Stock Manager", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Color.White)
                        Text("在庫: ${stockCount}件 (Ledger)", fontSize = 11.sp, color = Color(0xFF94A3B8))
                    }
                },
                actions = {
                    IconButton(onClick = {
                        scope.launch {
                            isLoading = true
                            loadingMessage = "スプレッドシート再同期中..."
                            val res = stockProvider.syncFromSheet()
                            isLoading = false
                            if (res.isSuccess) {
                                stockCount = res.getOrDefault(0)
                                searchResults = stockProvider.searchByKeyword(searchQuery)
                                Toast.makeText(context, "最新化完了！", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }) {
                        Text("🔄", fontSize = 18.sp)
                    }
                    IconButton(onClick = { showSettingsDialog = true }) {
                        Text("⚙️", fontSize = 18.sp)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF1E293B))
            )
        },
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF1E293B)) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Text("📸") },
                    label = { Text("棚判定＆検索") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Text("🔍") },
                    label = { Text("在庫検索") }
                )
            }
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            when (selectedTab) {
                0 -> {
                    // スキャン・判定画面
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = {
                                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                        launchFullResCamera()
                                    } else {
                                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB))
                            ) {
                                Text("📷 棚を撮影", fontWeight = FontWeight.Bold)
                            }
                            Button(
                                onClick = { galleryLauncher.launch("image/*") },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF334155))
                            ) {
                                Text("🖼️ 写真選択")
                            }
                        }

                        if (lastShareImageUri != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = {
                                    lastShareImageUri?.let { uri ->
                                        val promptText = "写っている本の作品名と刊行形態（文庫、単行本、愛蔵版）を判定して、全何巻かとメルカリ・Amazonの相場を教えてください"
                                        copyTextToClipboard(context, promptText)
                                        Toast.makeText(context, "質問文をコピーしました。共有先(Googleレンズ/Gemini等)で貼り付けてください", Toast.LENGTH_LONG).show()
                                        shareImageWithPrompt(context, uri, promptText)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFF38BDF8))
                            ) {
                                Text("🔍 この画像＋質問文をGoogle等へ共有", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        if (displayCards.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color(0xFF1E293B), RoundedCornerShape(12.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "ブックオフの棚を撮影すると、\n作品名・全巻数・店頭巻・自宅在庫・\n帯付き(B/BS)判定・精査リンクが一瞬で出ます！\n(メインAI認識 → Decision-1作品判定＋Google検索対応)",
                                    color = Color(0xFF94A3B8),
                                    fontSize = 13.sp,
                                    lineHeight = 20.sp
                                )
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                items(displayCards) { card ->
                                    ResultCardView(
                                        card = card,
                                        onCopyAndGoogleSearch = { queryText, searchUrl ->
                                            copyTextToClipboard(context, queryText)
                                            Toast.makeText(context, "コピー完了: $queryText", Toast.LENGTH_SHORT).show()
                                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(searchUrl))
                                            context.startActivity(intent)
                                        },
                                        onCopyOnly = { queryText ->
                                            copyTextToClipboard(context, queryText)
                                            Toast.makeText(context, "クリップボードにコピーしました:\n$queryText", Toast.LENGTH_SHORT).show()
                                        },
                                        onOpenUrl = { url ->
                                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                            context.startActivity(intent)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                1 -> {
                    // 在庫検索画面
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp)
                    ) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = {
                                searchQuery = it
                                searchResults = stockProvider.searchByKeyword(it)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("書名、シリーズ、ISBNで検索...") },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = Color(0xFF1E293B),
                                unfocusedContainerColor = Color(0xFF1E293B),
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White
                            )
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text("${searchResults.size} 件ヒット", fontSize = 12.sp, color = Color(0xFF94A3B8))
                        Spacer(modifier = Modifier.height(8.dp))

                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(searchResults.take(60)) { item ->
                                StockRowView(item = item)
                            }
                        }
                    }
                }
            }

            if (isLoading) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xCC0F172A)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Color(0xFF38BDF8))
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(loadingMessage, color = Color.White, fontSize = 14.sp)
                    }
                }
            }
        }
    }

    if (showSettingsDialog) {
        var tempKey by remember { mutableStateOf(shelfAnalyzer.apiKey) }
        var tempModel by remember { mutableStateOf(shelfAnalyzer.modelName) }
        var tempFallbackModel by remember { mutableStateOf(shelfAnalyzer.fallbackModelName) }
        var tempUseDecision by remember { mutableStateOf(shelfAnalyzer.enableDecisionPrecheck) }
        var availableModels by remember { mutableStateOf<List<GeminiModelInfo>>(emptyList()) }
        var isFetchingModels by remember { mutableStateOf(false) }
        var modelFetchError by remember { mutableStateOf<String?>(null) }
        var showAllModels by remember { mutableStateOf(false) }
        var selectingForFallback by remember { mutableStateOf(false) }

        val fetchModelsAction: (Boolean) -> Unit = { includeAll ->
            scope.launch {
                isFetchingModels = true
                modelFetchError = null
                val res = shelfAnalyzer.fetchAvailableModels(tempKey, includeLegacyAndSpecialized = includeAll)
                isFetchingModels = false
                if (res.isSuccess) {
                    val list = res.getOrDefault(emptyList())
                    availableModels = list
                    if (list.isEmpty()) {
                        modelFetchError = "対象モデルが見つかりませんでした（「すべて表示」をお試しください）"
                    }
                } else {
                    modelFetchError = res.exceptionOrNull()?.message ?: "モデル一覧の取得に失敗しました"
                }
            }
        }

        AlertDialog(
            onDismissRequest = { showSettingsDialog = false },
            title = { Text("アプリ設定") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    Text("Gemini APIキー:", fontSize = 12.sp)
                    OutlinedTextField(
                        value = tempKey,
                        onValueChange = { tempKey = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("メインAIモデル:", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Button(
                            onClick = { fetchModelsAction(showAllModels) },
                            enabled = !isFetchingModels && tempKey.isNotBlank(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7))
                        ) {
                            Text(
                                if (isFetchingModels) "取得中..." else "モデル一覧を取得",
                                fontSize = 11.sp
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    OutlinedTextField(
                        value = tempModel,
                        onValueChange = { tempModel = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("gemini-3.5-flash-lite") },
                        singleLine = true
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    Text("予備AIモデル (503混雑時の自動切替先):", fontSize = 12.sp, color = Color(0xFFCBD5E1))
                    Spacer(modifier = Modifier.height(4.dp))
                    OutlinedTextField(
                        value = tempFallbackModel,
                        onValueChange = { tempFallbackModel = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("空欄で自動切替なし (例: gemini-3.5-flash-lite)") },
                        singleLine = true
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = showAllModels,
                            onCheckedChange = { checked ->
                                showAllModels = checked
                                if (tempKey.isNotBlank() && availableModels.isNotEmpty()) {
                                    fetchModelsAction(checked)
                                }
                            }
                        )
                        Text("旧世代(1.5等)や画像生成系等もすべて表示", fontSize = 11.sp, color = Color(0xFF94A3B8))
                    }

                    if (modelFetchError != null) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = modelFetchError ?: "",
                            fontSize = 11.sp,
                            color = Color(0xFFF87171)
                        )
                    }

                    if (availableModels.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("タップ設定先:", fontSize = 11.sp, color = Color(0xFF94A3B8))
                            Button(
                                onClick = { selectingForFallback = false },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (!selectingForFallback) Color(0xFF2563EB) else Color(0xFF334155)
                                )
                            ) {
                                Text("メイン", fontSize = 11.sp)
                            }
                            Button(
                                onClick = { selectingForFallback = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (selectingForFallback) Color(0xFF0D9488) else Color(0xFF334155)
                                )
                            ) {
                                Text("予備(503用)", fontSize = 11.sp)
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "候補 (${availableModels.size}件) - タップで選択:",
                            fontSize = 11.sp,
                            color = Color(0xFF94A3B8)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 200.dp)
                                .background(Color(0xFF0F172A), RoundedCornerShape(8.dp))
                                .padding(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(availableModels) { model ->
                                val isPrimary = tempModel.trim() == model.id
                                val isFallback = tempFallbackModel.trim() == model.id
                                val containerCol = when {
                                    isPrimary -> Color(0xFF2563EB)
                                    isFallback -> Color(0xFF0F766E)
                                    else -> Color(0xFF1E293B)
                                }
                                Button(
                                    onClick = {
                                        if (selectingForFallback) {
                                            tempFallbackModel = model.id
                                        } else {
                                            tempModel = model.id
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = containerCol),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        val prefix = buildString {
                                            if (isPrimary) append("[メイン] ")
                                            if (isFallback) append("[予備] ")
                                        }
                                        Text(
                                            text = prefix + model.displayName,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White
                                        )
                                        Text(
                                            text = model.id,
                                            fontSize = 10.sp,
                                            color = if (isPrimary || isFallback) Color(0xFFDBEAFE) else Color(0xFF94A3B8)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = tempUseDecision,
                            onCheckedChange = { tempUseDecision = it }
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Column {
                            Text("Gemini Decision-1 作品情報判定", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White)
                            Text("メインAIの後処理として動作。入力のみ課金で認識全作品の全巻数(1〜255)・完結・形態を一括判定します", fontSize = 11.sp, color = Color(0xFF94A3B8))
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    HorizontalDivider(color = Color(0xFF334155))
                    Spacer(modifier = Modifier.height(12.dp))

                    Text("Googleアカウント連携 (非公開シート同期):", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Spacer(modifier = Modifier.height(6.dp))
                    if (currentAccount != null) {
                        Text("連携中: $currentAccount", fontSize = 12.sp, color = Color(0xFF34D399))
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { syncStockData() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("今すぐ再同期", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    googleAuthHelper.signOut()
                                    currentAccount = null
                                    Toast.makeText(context, "Google連携を解除しました", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("解除", fontSize = 12.sp, color = Color(0xFFF87171))
                            }
                        }
                    } else {
                        Text("非公開スプレッドシートを安全に同期するにはGoogleアカウントを選択してください", fontSize = 11.sp, color = Color(0xFF94A3B8))
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            onClick = {
                                val intent = googleAuthHelper.newChooseAccountIntent()
                                accountPickerLauncher.launch(intent)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB))
                        ) {
                            Text("Googleアカウントを選択して連携", fontSize = 13.sp)
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    onSaveConfig(tempKey.trim(), tempModel.trim(), tempFallbackModel.trim(), tempUseDecision)
                    showSettingsDialog = false
                    Toast.makeText(context, "設定を保存しました", Toast.LENGTH_SHORT).show()
                }) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSettingsDialog = false }) { Text("閉じる") }
            }
        )
    }
}

@Composable
fun ResultCardView(
    card: CardDisplayItem,
    onCopyAndGoogleSearch: (String, String) -> Unit,
    onCopyOnly: (String) -> Unit,
    onOpenUrl: (String) -> Unit
) {
    val match = card.match
    val links = card.links

    val borderColor = when {
        match.canCompleteByBS -> Color(0xFFFBBF24) // 初版帯付きコンプ: ゴールド枠
        match.canCompleteByB -> Color(0xFFEC4899)  // 重版帯付きコンプ: ピンク/ローズ枠
        match.canCompleteByStore -> Color(0xFF22C55E)
        match.canCompleteByMerged -> Color(0xFF38BDF8)
        else -> Color(0xFF334155)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
        border = androidx.compose.foundation.BorderStroke(1.5.dp, borderColor)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            match.title,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            color = Color.White
                        )
                        // 刊行形態（判型）バッジ
                        match.formatType?.let { format ->
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = Color(0xFF0369A1),
                                modifier = Modifier.padding(0.dp)
                            ) {
                                Text(
                                    text = format,
                                    color = Color(0xFFE0F2FE),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    if (match.note.isNotBlank()) {
                        Text(
                            match.note,
                            fontSize = 11.sp,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }
                
                // 優先コンプバッジ表示
                if (match.canCompleteByBS) {
                    Text("👑 全巻初版帯付き(BS)コンプ!", color = Color(0xFFFBBF24), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                } else if (match.canCompleteByB) {
                    Text("🎀 全巻帯付き(B重版)コンプ!", color = Color(0xFFEC4899), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                } else if (match.canCompleteByStore) {
                    Text("🎉 店頭で全巻揃う!", color = Color(0xFF22C55E), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                } else if (match.canCompleteByMerged) {
                    Text("⚡ 在庫合体で全巻コンプ!", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                } else if (match.missingVolumes.isNotEmpty()) {
                    Text("残${match.missingVolumes.size}巻で完結", color = Color(0xFFF59E0B), fontSize = 12.sp)
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF0F172A), RoundedCornerShape(8.dp))
                    .padding(8.dp)
            ) {
                Text("🏪 店頭: ${match.storeVolumes.joinToString(", ") { "${it}巻" }}", fontSize = 12.sp, color = Color(0xFF93C5FD))
                Text("📦 在庫: ${if (match.stockVolumes.isEmpty()) "なし" else match.stockVolumes.joinToString(", ") { "${it}巻" }}", fontSize = 12.sp, color = Color(0xFF6EE7B7))
                if (match.storeObiVolumes.isNotEmpty()) {
                    Text("🎗️ 店頭帯付き: ${match.storeObiVolumes.joinToString(", ") { "${it}巻" }}", fontSize = 11.sp, color = Color(0xFFFDE68A))
                }
                if (match.stockBVolumes.isNotEmpty()) {
                    Text("🎀 在庫帯付き(B): ${match.stockBVolumes.joinToString(", ") { "${it}巻" }}", fontSize = 11.sp, color = Color(0xFFF472B6))
                }
                if (match.stockBSVolumes.isNotEmpty()) {
                    Text("👑 在庫初版帯付き(BS): ${match.stockBSVolumes.joinToString(", ") { "${it}巻" }}", fontSize = 11.sp, color = Color(0xFFFCD34D))
                }
                if (match.missingVolumes.isNotEmpty()) {
                    Text("❌ 不足: ${match.missingVolumes.joinToString(", ") { "${it}巻" }}", fontSize = 12.sp, color = Color(0xFFFCA5A5))
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF172554), RoundedCornerShape(8.dp))
                    .padding(10.dp)
            ) {
                Text(
                    "🔎 質問クエリ: ${links.googleQueryText}",
                    fontSize = 11.sp,
                    color = Color(0xFFCBD5E1)
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onCopyAndGoogleSearch(links.googleQueryText, links.googleSearchUrl) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7))
                    ) {
                        Text("🌐 コピー＆Google検索", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = { onCopyOnly(links.googleQueryText) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFF93C5FD))
                    ) {
                        Text("📋 コピー", fontSize = 11.sp)
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "［メルカリで精査］",
                    color = Color(0xFF38BDF8),
                    fontSize = 11.sp,
                    modifier = Modifier.clickable { onOpenUrl(links.mercariDetailUrl) }
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    "［Amazonで精査］",
                    color = Color(0xFFFBBF24),
                    fontSize = 11.sp,
                    modifier = Modifier.clickable { onOpenUrl(links.amazonDetailUrl) }
                )
            }
        }
    }
}

/**
 * 在庫一覧行（画像通りのコンディション内訳バッジ表示: D 2, B 3, BS 1, ST 1 等）
 */
@Composable
fun StockRowView(item: StockItem) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        item.title,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        color = Color.White
                    )
                    if (!item.volume.isNullOrBlank()) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            item.volume,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            color = Color(0xFF38BDF8) // タイトルの右に同じ大きさで鮮明に表示
                        )
                    }
                }
                Text(
                    "在庫: ${item.totalCount}冊",
                    color = Color(0xFF34D399),
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
            }

            Spacer(modifier = Modifier.height(3.dp))

            val subDetails = buildList {
                if (item.subTitle.isNotBlank()) add(item.subTitle)
                if (item.seriesTitle.isNotBlank() && item.seriesTitle != item.title) add("[${item.seriesTitle}]")
                if (item.publisher.isNotBlank()) add(item.publisher)
            }.joinToString(" ・ ")

            if (subDetails.isNotBlank()) {
                Text(
                    subDetails,
                    fontSize = 11.sp,
                    color = Color(0xFF94A3B8)
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            // コンディション記号ごとの冊数バッジ（横スクロール可能）
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 表示順: D, B, BS, その他
                val sortedKeys = item.conditionCounts.keys.sortedWith(Comparator { a, b ->
                    val orderA = when (a) { "D" -> 0; "B" -> 1; "BS" -> 2; else -> 3 }
                    val orderB = when (b) { "D" -> 0; "B" -> 1; "BS" -> 2; else -> 3 }
                    if (orderA != orderB) orderA.compareTo(orderB) else a.compareTo(b)
                })

                items(sortedKeys) { condKey ->
                    val count = item.conditionCounts[condKey] ?: 0
                    ConditionCountBadge(conditionKey = condKey, count = count)
                }
            }
        }
    }
}

/**
 * 記号別バッジ（画像通りのカラーリング）
 * D 2: グレー/スレート系
 * B 3: ゴールド/黄褐色系
 * BS 1: ブルー/濃紺系
 * ST 1: ワインレッド/パープル系
 */
@Composable
fun ConditionCountBadge(conditionKey: String, count: Int) {
    val (bgColor, textColor) = when (conditionKey) {
        "D" -> Pair(Color(0xFF334155), Color(0xFFCBD5E1))
        "B" -> Pair(Color(0xFF854D0E), Color(0xFFFEF08A))
        "BS" -> Pair(Color(0xFF1E3A8A), Color(0xFF93C5FD))
        "ST", "S" -> Pair(Color(0xFF831843), Color(0xFFFBCFE8))
        else -> Pair(Color(0xFF374151), Color(0xFFE5E7EB))
    }

    Surface(
        shape = RoundedCornerShape(4.dp),
        color = bgColor,
        modifier = Modifier.padding(0.dp)
    ) {
        Text(
            text = "$conditionKey $count",
            color = textColor,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

/**
 * URIから画像を読み込み、EXIFの回転情報に従って正立させたうえで適切な解像度にデコードする
 */
private fun loadCorrectedBitmap(context: Context, uri: Uri, maxDimension: Int = 2560): Bitmap? {
    return try {
        val orientation = context.contentResolver.openInputStream(uri)?.use { stream ->
            ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } ?: ExifInterface.ORIENTATION_NORMAL

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        }

        val maxSide = maxOf(boundsOpts.outWidth, boundsOpts.outHeight)
        var sampleSize = 1
        while (maxSide / (sampleSize * 2) >= maxDimension) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }

        if (degrees == 0f) {
            decoded
        } else {
            val matrix = Matrix().apply { postRotate(degrees) }
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (rotated != decoded) decoded.recycle()
            rotated
        }
    } catch (e: Exception) {
        Log.e("BookStock", "画像読み込み・回転補正エラー: ${e.message}", e)
        null
    }
}

/**
 * 外部アプリ（Googleレンズ/Gemini等）共有用に、直近画像を1枚だけキャッシュ保存し URI を返す
 */
private fun saveShareBitmapToCache(context: Context, bitmap: Bitmap): Uri? {
    return try {
        val shareFile = File(context.cacheDir, "last_shelf_share.jpg")
        FileOutputStream(shareFile).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shareFile)
    } catch (e: Exception) {
        Log.e("BookStock", "共有用画像キャッシュ保存エラー: ${e.message}", e)
        null
    }
}

/**
 * テキストを端末のクリップボードへコピーする
 */
private fun copyTextToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = ClipData.newPlainText("book_query", text)
    clipboard.setPrimaryClip(clip)
}

/**
 * 撮影画像と質問テキストを外部アプリ（Googleレンズ/Gemini等）の共有シートへ渡す
 */
private fun shareImageWithPrompt(context: Context, imageUri: Uri, promptText: String) {
    try {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, imageUri)
            putExtra(Intent.EXTRA_TEXT, promptText)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, "画像と質問を送るアプリを選択")
        context.startActivity(chooser)
    } catch (e: Exception) {
        Log.e("BookStock", "画像共有起動エラー: ${e.message}", e)
        Toast.makeText(context, "共有画面を開けませんでした: ${e.message}", Toast.LENGTH_SHORT).show()
    }
}
