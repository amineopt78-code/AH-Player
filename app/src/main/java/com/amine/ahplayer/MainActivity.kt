package com.amine.ahplayer

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.io.File

private data class PlaybackRequest(
    val url: String,
    val title: String,
    val headersJson: String,
    val subtitleUrl: String?,
    val subtitleText: String?,
    val subtitleMimeType: String?,
    val subtitleFormat: String,
    val subtitleLanguage: String,
    val positionMs: Long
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
            positionMs = source.getLongExtra("position", 0L).coerceAtLeast(0L)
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
    var playbackError by remember(request.url) { mutableStateOf<String?>(null) }

    val player = remember(request.url, request.headersJson) {
        val headers = try {
            val json = JSONObject(request.headersJson)
            buildMap {
                val keys = json.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = json.optString(key)
                    if (key.matches(Regex("[A-Za-z0-9-]+")) &&
                        !key.matches(Regex("(?i)^(host|content-length|connection|accept-encoding|range|transfer-encoding|upgrade)$")) &&
                        value.isNotBlank() && !value.contains('\\r') && !value.contains('\\n')) {
                        put(key, value)
                    }
                }
            }
        } catch (_: Exception) { emptyMap() }
        val safeHeaders = headers.toMutableMap()
        if (!safeHeaders.keys.any { it.equals("User-Agent", true) }) {
            safeHeaders["User-Agent"] = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36"
        }
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(false)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setDefaultRequestProperties(safeHeaders)
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(DefaultDataSource.Factory(context, httpFactory)))
            .build()
            .apply {
                addListener(object : Player.Listener {
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        playbackError = error.message ?: "تعذر تشغيل الحلقة"
                    }
                })
            }
    }

    LaunchedEffect(request, player) {
        playbackError = null
        try {
            val resolvedUrl = withContext(Dispatchers.IO) {
                val host = Uri.parse(request.url).host.orEmpty().lowercase()
                when {
                    host == "mediafire.com" || host.endsWith(".mediafire.com") ->
                        MediaFireResolver.resolve(request.url)
                    (host == "pixeldrain.com" || host.endsWith(".pixeldrain.com") ||
                     host == "pixeldrain.net" || host.endsWith(".pixeldrain.net") ||
                     host == "pixeldrain.dev" || host.endsWith(".pixeldrain.dev")) -> {
                        val id = Regex("^/(?:u|api/file)/([A-Za-z0-9_-]+)/?$")
                            .find(Uri.parse(request.url).path.orEmpty())?.groupValues?.get(1)
                        if (id != null) "https://$host/api/file/$id" else request.url
                    }
                    else -> request.url
                }
            }
            val itemBuilder = MediaItem.Builder().setUri(Uri.parse(resolvedUrl)).setMediaId(resolvedUrl)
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
            if (request.positionMs > 0L) player.seekTo(request.positionMs)
            player.playWhenReady = true
            player.prepare()
        } catch (error: Exception) {
            playbackError = error.message ?: "تعذر تجهيز الحلقة"
        }
    }

    DisposableEffect(player) { onDispose { player.release() } }

    Column(
        modifier = Modifier.fillMaxSize().background(Color(0xFF08090D)),
        verticalArrangement = Arrangement.Top
    ) {
        Text(
            text = request.title,
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)
        )
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = true
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                }
            },
            update = { it.player = player },
            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)
        )
        playbackError?.let {
            Text(it, color = Color(0xFFFF8A80), modifier = Modifier.padding(16.dp))
        }
    }
}
