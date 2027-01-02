package com.amine.ahplayer

import android.content.Intent
import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.view.GestureDetector
import android.view.MotionEvent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

private data class PlaybackRequest(
    val url: String,
    val title: String,
    val headersJson: String,
    val subtitleUrl: String?,
    val subtitleText: String?,
    val subtitleMimeType: String?,
    val subtitleFormat: String,
    val subtitleLanguage: String,
    val positionMs: Long,
    val progressKey: String,
    val watchtimeUrl: String,
    val watchtimeToken: String
)

class MainActivity : ComponentActivity() {
    private val requestState = mutableStateOf<PlaybackRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestState.value = requestFromIntent(intent)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xFF8B80FF),
                background = Color(0xFF08090D),
                surface = Color(0xFF11131A)
            )) {
                Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF08090D)) {
                    val request by requestState
                    if (request == null) WelcomeScreen() else PlayerScreen(request!!)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestState.value = requestFromIntent(intent)
    }

    private fun requestFromIntent(intent: Intent?): PlaybackRequest? {
        val source = intent ?: return null
        val data = source.data
        val url = source.getStringExtra("url") ?: data?.getQueryParameter("url") ?: return null
        if (!url.startsWith("https://", true)) return null
        return PlaybackRequest(
            url = url,
            title = source.getStringExtra("title") ?: data?.getQueryParameter("title") ?: "AH Player",
            headersJson = source.getStringExtra("headersJson") ?: data?.getQueryParameter("headersJson").orEmpty(),
            subtitleUrl = source.getStringExtra("subtitleUrl") ?: data?.getQueryParameter("subtitleUrl"),
            subtitleText = source.getStringExtra("subtitleText"),
            subtitleMimeType = source.getStringExtra("subtitleMimeType"),
            subtitleFormat = source.getStringExtra("subtitleFormat") ?: "",
            subtitleLanguage = source.getStringExtra("subtitleLanguage") ?: "ar",
            positionMs = source.getLongExtra("position", 0L).coerceAtLeast(0L),
            progressKey = source.getStringExtra("progressKey")?.takeIf { it.isNotBlank() } ?: url,
            watchtimeUrl = source.getStringExtra("watchtimeUrl").orEmpty(),
            watchtimeToken = source.getStringExtra("watchtimeToken").orEmpty()
        )
    }
}

@Composable
private fun WelcomeScreen() {
    Box(
        modifier = Modifier.fillMaxSize().background(Color(0xFF08090D)).padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Text("AH Player\n\nافتح حلقة من AnimeHub لتشغيلها هنا.", color = Color.White)
    }
}

@Composable
private fun PlayerScreen(request: PlaybackRequest) {
    val context = LocalContext.current
    val playbackScope = rememberCoroutineScope()
    val pendingWatchSeconds = remember(request.progressKey) { androidx.compose.runtime.mutableIntStateOf(0) }
    val activity = context as? Activity
    val progressKey = request.progressKey.ifBlank { request.url }
    val progressPrefs = remember(context) { context.getSharedPreferences("ah_player_progress", Context.MODE_PRIVATE) }
    var playbackError by remember(request.url) { mutableStateOf<String?>(null) }
    var fullscreen by remember(request.url) { mutableStateOf(false) }
    var showControls by remember(request.url) { mutableStateOf(false) }
    var locked by remember(request.url) { mutableStateOf(false) }
    var speed by remember(request.url) { mutableStateOf(1f) }
    var brightness by remember(request.url) { mutableStateOf(0.65f) }
    var volume by remember(request.url) { mutableStateOf(0.65f) }
    val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
    val playerViewHolder = remember { arrayOfNulls<PlayerView>(1) }

    val requestHeaders = remember(request.url, request.headersJson) {
        val parsed = try {
            val json = JSONObject(request.headersJson)
            buildMap {
                val keys = json.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = json.optString(key)
                    if (key.matches(Regex("[A-Za-z0-9-]+")) &&
                        !key.matches(Regex("(?i)^(host|content-length|connection|accept-encoding|range|transfer-encoding|upgrade)$")) &&
                        value.isNotBlank() && !value.contains('\r') && !value.contains('\n')) put(key, value)
                }
            }
        } catch (_: Exception) { emptyMap() }
        parsed.toMutableMap().apply {
            if (keys.none { it.equals("User-Agent", true) }) {
                put("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36")
            }
        }
    }
    val httpFactory = remember(request.url, request.headersJson) {
        DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(false)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setDefaultRequestProperties(requestHeaders)
    }
    // What was actually handed to Media3, for the GoFile/FireStream diagnostic.
    val sentHeaders = remember(request.url) { arrayOf<Map<String, String>>(emptyMap()) }
    val sentMime = remember(request.url) { arrayOfNulls<String>(1) }
    val player = remember(request.url, request.headersJson) {
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(DefaultDataSource.Factory(context, httpFactory)))
            .build()
            .apply {
                addListener(object : Player.Listener {
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        val http = generateSequence(error.cause) { it.cause }
                            .filterIsInstance<HttpDataSource.HttpDataSourceException>().firstOrNull()
                        val details = PlaybackSupport.describeFailure(
                            error.errorCodeName,
                            (http as? HttpDataSource.InvalidResponseCodeException)?.responseCode,
                            http?.dataSpec?.uri?.toString() ?: currentMediaItem?.localConfiguration?.uri?.toString()
                        )
                        Log.w("AHPlayer", "Playback failed: $details (${error.cause?.javaClass?.simpleName})")
                        playbackError = "تعذر تشغيل الحلقة\n$details"

                        val rejected = generateSequence(error.cause) { it.cause }
                            .filterIsInstance<androidx.media3.exoplayer.source.UnrecognizedInputFormatException>()
                            .firstOrNull()?.uri?.toString()
                        val mediaUrl = currentMediaItem?.localConfiguration?.uri?.toString()
                        val failing = rejected ?: mediaUrl ?: return
                        if (error.errorCodeName.startsWith("ERROR_CODE_PARSING") &&
                            PlaybackDiagnostic.applies(request.url, failing)
                        ) {
                            val headers = sentHeaders[0]
                            val head = "تعذر تشغيل الحلقة\n$details\n[${PlaybackDiagnostic.MARKER}]\n" +
                                "input=${PlaybackDiagnostic.shortUrl(request.url)}\n" +
                                "media=${mediaUrl?.let(PlaybackDiagnostic::shortUrl)}\n" +
                                "rejected=${rejected?.let(PlaybackDiagnostic::shortUrl)}\n" +
                                "mime=${sentMime[0]}\n" +
                                "headers=${headers.keys.joinToString()}"
                            playbackError = head
                            val main = android.os.Handler(android.os.Looper.getMainLooper())
                            Thread {
                                val report = PlaybackDiagnostic.inspect(failing, headers)
                                main.post { playbackError = head + "\n" + report }
                            }.start()
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        playerViewHolder[0]?.setControllerShowTimeoutMs(if (isPlaying) 4_000 else 0)
                        if (!isPlaying) playerViewHolder[0]?.showController()
                    }
                })
            }
    }

    val gestureDetector = remember(player) {
        GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(event: MotionEvent): Boolean {
                if (locked) return true
                val view = playerViewHolder[0] ?: return true
                val delta = if (event.x >= view.width / 2f) 10_000L else -10_000L
                val target = (player.currentPosition + delta).coerceIn(0L, player.duration.takeIf { it > 0L } ?: Long.MAX_VALUE)
                player.seekTo(target)
                view.showController()
                return true
            }
        })
    }

    LaunchedEffect(request, player) {
        playbackError = null
        try {
            val sourceHost = Uri.parse(request.url).host.orEmpty().lowercase()
            val resolution = if (ExternalSourceResolver.isGoFileSharePage(request.url)) {
                // Chromium already plays the GoFile preview using the exact browser
                // request (including its transient cookies and download headers).
                // Capture that request first; the API's metadata link can resolve to a
                // CDN URL that Media3 receives without the browser's session context.
                val browserResult = runCatching {
                    BrowserMediaResolver.resolve(context.applicationContext, request.url)
                }
                browserResult.getOrElse { browserError ->
                    // Keep the API resolver as a fallback for pages where Chromium
                    // does not expose the preview/download request.
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val apiResult = ExternalSourceResolver.resolve(request.url, context.applicationContext)
                            BrowserMediaResolver.verifyGoFileMedia(apiResult)
                        }
                    }.getOrElse { apiError ->
                        throw IllegalStateException(
                            "تعذر GoFile عبر صفحة المعاينة (" + browserError.message +
                                ") وكذلك عبر API (" + apiError.message + ")",
                            apiError
                        )
                    }
                }
            } else if (ExternalSourceResolver.requiresBrowser(request.url)) {
                BrowserMediaResolver.resolve(context, request.url)
            } else withContext(Dispatchers.IO) {
                val host = sourceHost
                when {
                    ExternalSourceResolver.supports(request.url) -> ExternalSourceResolver.resolve(request.url, context.applicationContext)
                    host == "mediafire.com" || host.endsWith(".mediafire.com") ->
                        ExternalSourceResolver.Result(MediaFireResolver.resolve(request.url))
                    (host == "pixeldrain.com" || host.endsWith(".pixeldrain.com") ||
                     host == "pixeldrain.net" || host.endsWith(".pixeldrain.net") ||
                     host == "pixeldrain.dev" || host.endsWith(".pixeldrain.dev")) -> {
                        val id = Regex("^/(?:u|api/file)/([A-Za-z0-9_-]+)/?$")
                            .find(Uri.parse(request.url).path.orEmpty())?.groupValues?.get(1)
                        ExternalSourceResolver.Result(if (id != null) "https://$host/api/file/$id" else request.url)
                    }
                    else -> ExternalSourceResolver.Result(request.url)
                }
            }
            val mergedHeaders = PlaybackSupport.mergeHeaders(requestHeaders, resolution.headers)
            sentHeaders[0] = mergedHeaders
            sentMime[0] = resolution.mimeType
            httpFactory.setDefaultRequestProperties(mergedHeaders)
            val resolvedUrl = resolution.url
            val itemBuilder = MediaItem.Builder().setUri(Uri.parse(resolvedUrl)).setMediaId(resolvedUrl)
            resolution.mimeType?.takeIf { it.isNotBlank() }?.let(itemBuilder::setMimeType)
            val subtitleUri = when {
                !request.subtitleUrl.isNullOrBlank() -> Uri.parse(request.subtitleUrl)
                !request.subtitleText.isNullOrBlank() -> {
                    val extension = if (request.subtitleFormat.equals("vtt", true)) "vtt" else "srt"
                    val file = File(context.cacheDir, "ahplayer-subtitle-${request.url.hashCode()}.$extension")
                    file.writeText(request.subtitleText)
                    Uri.fromFile(file)
                }
                else -> null
            }
            if (subtitleUri != null) {
                val mime = request.subtitleMimeType
                    ?: if (request.subtitleUrl?.endsWith(".vtt", true) == true) MimeTypes.TEXT_VTT
                    else MimeTypes.APPLICATION_SUBRIP
                itemBuilder.setSubtitleConfigurations(listOf(
                    MediaItem.SubtitleConfiguration.Builder(subtitleUri)
                        .setMimeType(mime)
                        .setLanguage(request.subtitleLanguage)
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build()
                ))
            }
            player.setMediaItem(itemBuilder.build())
            val savedPosition = progressPrefs.getLong(progressKey, 0L).coerceAtLeast(0L)
            val resumePosition = maxOf(request.positionMs, savedPosition)
            if (resumePosition > 0L) player.seekTo(resumePosition)
            player.playWhenReady = true
            player.prepare()
        } catch (error: Exception) {
            playbackError = error.message ?: "تعذر تجهيز الحلقة"
        }
    }

    LaunchedEffect(player, progressKey) {
        var lastWatchTick = SystemClock.elapsedRealtime()
        while (true) {
            delay(1_000)
            val now = SystemClock.elapsedRealtime()
            val elapsedSeconds = ((now - lastWatchTick) / 1000L).coerceIn(0L, 5L).toInt()
            lastWatchTick = now
            if (player.isPlaying && request.watchtimeUrl.startsWith("https://") && request.watchtimeToken.isNotBlank()) {
                pendingWatchSeconds.intValue += elapsedSeconds
                if (pendingWatchSeconds.intValue >= 15) {
                    val batch = pendingWatchSeconds.intValue.coerceAtMost(60)
                    val saved = withContext(Dispatchers.IO) { postWatchSeconds(request.watchtimeUrl, request.watchtimeToken, batch) }
                    if (saved) pendingWatchSeconds.intValue -= batch
                }
            }
            val position = player.currentPosition.coerceAtLeast(0L)
            val duration = player.duration
            if (position > 0L && duration > 0L && duration != androidx.media3.common.C.TIME_UNSET) {
                if (position >= duration - 8_000L) progressPrefs.edit().remove(progressKey).apply()
                else progressPrefs.edit().putLong(progressKey, position).apply()
            }
        }
    }

    DisposableEffect(player, progressKey) {
        onDispose {
            val remainingWatchSeconds = pendingWatchSeconds.intValue.coerceIn(0, 60)
            if (remainingWatchSeconds > 0 && request.watchtimeUrl.startsWith("https://") && request.watchtimeToken.isNotBlank()) {
                playbackScope.launch(Dispatchers.IO) { postWatchSeconds(request.watchtimeUrl, request.watchtimeToken, remainingWatchSeconds) }
                pendingWatchSeconds.intValue = 0
            }
            val position = player.currentPosition.coerceAtLeast(0L)
            val duration = player.duration
            if (position > 0L && (duration <= 0L || duration == androidx.media3.common.C.TIME_UNSET || position < duration - 8_000L)) {
                progressPrefs.edit().putLong(progressKey, position).apply()
            } else if (duration > 0L && position >= duration - 8_000L) {
                progressPrefs.edit().remove(progressKey).apply()
            }
            player.release()
        }
    }

    DisposableEffect(fullscreen) {
        val window = activity?.window
        if (fullscreen) {
            @Suppress("DEPRECATION")
            window?.decorView?.systemUiVisibility = (
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
        } else {
            @Suppress("DEPRECATION")
            window?.decorView?.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
        onDispose {
            @Suppress("DEPRECATION")
            window?.decorView?.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(Color(0xFF08090D)),
        verticalArrangement = Arrangement.Top
    ) {
        if (!fullscreen) {
            Text(
                text = request.title,
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)
            )
        }
        Box(
            modifier = if (fullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(16f / 9f)
        ) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
                        playerViewHolder[0] = this
                        useController = true
                        setControllerShowTimeoutMs(if (player.isPlaying) 4_000 else 0)
                        setControllerHideOnTouch(true)
                        setOnTouchListener { _, event ->
                            if (locked) true else {
                                gestureDetector.onTouchEvent(event)
                                false
                            }
                        }
                        setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
                            showControls = visibility == android.view.View.VISIBLE
                        })
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    }
                },
                update = {
                    it.player = player
                    playerViewHolder[0] = it
                    it.setControllerShowTimeoutMs(if (player.isPlaying) 4_000 else 0)
                },
                modifier = Modifier.fillMaxSize()
            )

            if (locked) {
                MiniControl("🔓 إلغاء القفل") {
                    locked = false
                    playerViewHolder[0]?.showController()
                }
                // Keep only the unlock control available while locked.
            } else if (showControls) {
                Row(
                    modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    MiniControl("− إضاءة") {
                        brightness = (brightness - 0.1f).coerceAtLeast(0.05f)
                        activity?.let { host ->
                            host.window.attributes = host.window.attributes.apply { screenBrightness = brightness }
                        }
                    }
                    MiniControl("+ إضاءة") {
                        brightness = (brightness + 0.1f).coerceAtMost(1f)
                        activity?.let { host ->
                            host.window.attributes = host.window.attributes.apply { screenBrightness = brightness }
                        }
                    }
                    MiniControl("− صوت") {
                        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
                    }
                    MiniControl("+ صوت") {
                        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
                    }
                    MiniControl("${speed}×") {
                        val next = (speeds.indexOf(speed).let { if (it < 0) 1 else it } + 1) % speeds.size
                        speed = speeds[next]
                        player.setPlaybackSpeed(speed)
                    }
                }
            }

            if (!locked && showControls) {
                Row(
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MiniControl("🔒 قفل") {
                        locked = true
                        playerViewHolder[0]?.hideController()
                    }
                }
            }

            // Fullscreen also rotates the device; a separate rotate button is unnecessary.
            if (!locked) {
                Row(
                    modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MiniControl(if (fullscreen) "تصغير" else "⛶ ملء الشاشة") {
                        fullscreen = !fullscreen
                        activity?.requestedOrientation =
                            if (fullscreen) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    }
                }
            }
        }
        if (!fullscreen) playbackError?.let {
            Text(it, color = Color(0xFFFF8A80), modifier = Modifier.padding(16.dp))
        }
    }
}


private fun postWatchSeconds(workerUrl: String, token: String, seconds: Int): Boolean {
    if (seconds !in 1..60 || !workerUrl.startsWith("https://") || token.isBlank()) return false
    var connection: HttpURLConnection? = null
    return try {
        connection = (URL(workerUrl.trimEnd('/') + "/v1/auth/watchtime").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = 8000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
        }
        connection.outputStream.use { it.write("{\"seconds\":$seconds}".toByteArray(Charsets.UTF_8)) }
        connection.responseCode in 200..299
    } catch (_: Exception) {
        false
    } finally {
        connection?.disconnect()
    }
}

@Composable
private fun MiniControl(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .background(Color(0xE61A2030), RoundedCornerShape(50))
            .border(1.dp, Color(0xFF3A4560), RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = Color.White, style = MaterialTheme.typography.labelMedium)
    }
}