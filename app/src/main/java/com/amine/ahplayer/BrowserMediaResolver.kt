package com.amine.ahplayer

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import java.net.URI
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Executes provider JavaScript in Chromium and observes the actual media requests. */
internal object BrowserMediaResolver {
    private const val MAX_WAIT_MS = 22_000L

    private fun isGoFileDownload(candidate: String): Boolean = runCatching {
        val uri = URI(candidate)
        uri.scheme.equals("https", true) &&
            uri.host.orEmpty().lowercase().endsWith(".gofile.io") &&
            uri.path.orEmpty().contains("/download/", ignoreCase = true)
    }.getOrDefault(false)

    /**
     * Verify the exact GoFile URL Chromium requested before giving it to Media3.
     * A short byte-range read distinguishes an MP4 response from a 200 HTML/JSON
     * download wrapper, which otherwise surfaces as PARSING_CONTAINER_UNSUPPORTED.
     */
    internal fun verifyGoFileMedia(result: ExternalSourceResolver.Result): ExternalSourceResolver.Result {
        return if (isGoFileDownload(result.url)) {
            probeGoFileMedia(result.url, result.headers)
        } else result
    }

    private fun probeGoFileMedia(url: String, headers: Map<String, String>): ExternalSourceResolver.Result {
        var current = URI(url)
        var previousHost = current.host.orEmpty().lowercase()
        var currentHeaders = headers.toMutableMap()
        val visited = HashSet<String>()
        repeat(6) { hop ->
            if (!current.scheme.equals("https", true) || current.host.isNullOrBlank()) {
                throw IllegalStateException("رابط تحويل GoFile غير آمن")
            }
            if (!visited.add(current.toString())) {
                throw IllegalStateException("اكتُشفت حلقة تحويل في رابط GoFile")
            }
            val currentHost = current.host.lowercase()
            val isGoFileHost = currentHost == "gofile.io" || currentHost.endsWith(".gofile.io")
            val isKnownMediaCdn = currentHost.contains("gofile", true) ||
                currentHost.endsWith(".cloudfront.net") ||
                currentHost.endsWith(".r2.dev")
            if (!isGoFileHost && !isKnownMediaCdn) {
                throw IllegalStateException("رفض تحويل GoFile إلى نطاق غير موثوق: $currentHost")
            }
            if (!currentHost.equals(previousHost, true)) {
                currentHeaders.keys.removeAll { it.equals("Cookie", true) || it.equals("Authorization", true) }
                currentHeaders.keys.removeAll { it.equals("Origin", true) }
                currentHeaders["Referer"] = "https://gofile.io/"
            }
            val connection = current.toURL().openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.requestMethod = "GET"
                connection.connectTimeout = 12_000
                connection.readTimeout = 12_000
                currentHeaders.forEach { (name, value) ->
                    if (!name.equals("Range", true) && !name.equals("Accept-Encoding", true)) {
                        connection.setRequestProperty(name, value)
                    }
                }
                connection.setRequestProperty("Range", "bytes=0-31")
                connection.setRequestProperty("Accept-Encoding", "identity")
                val status = connection.responseCode
                if (status in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw IllegalStateException("GoFile أعاد تحويلًا بلا Location")
                    previousHost = currentHost
                    current = current.resolve(location)
                    if (hop == 5) throw IllegalStateException("تجاوز GoFile عدد التحويلات")
                    return@repeat
                }
                if (status !in 200..299) {
                    throw IllegalStateException("فحص ملف GoFile أعاد HTTP $status")
                }
                val input = connection.inputStream
                val prefix = ByteArray(32)
                val count = input.use { stream ->
                    var total = 0
                    while (total < prefix.size) {
                        val n = stream.read(prefix, total, prefix.size - total)
                        if (n < 0) break
                        total += n
                    }
                    total
                }
                val bytes = prefix.copyOf(count)
                val mp4 = bytes.size >= 8 &&
                    String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp"
                val matroska = bytes.size >= 4 &&
                    bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
                    bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()
                val contentType = connection.contentType.orEmpty().substringBefore(';').trim().lowercase()
                val mime = when {
                    mp4 -> "video/mp4"
                    matroska -> "video/x-matroska"
                    contentType.startsWith("video/") -> contentType
                    else -> null
                }
                if (mime == null) {
                    val prefixText = bytes.take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    throw IllegalStateException(
                        "رابط GoFile لا يعيد حاوية فيديو: HTTP $status، Content-Type=${contentType.ifBlank { "unknown" }}، bytes=$prefixText"
                    )
                }
                return ExternalSourceResolver.Result(
                    current.toString(),
                    currentHeaders,
                    mime
                )
            } finally {
                connection.disconnect()
            }
        }
        throw IllegalStateException("تعذر التحقق من ملف GoFile")
    }

    suspend fun resolve(context: Context, pageUrl: String): ExternalSourceResolver.Result =
        suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            val candidates = LinkedHashSet<String>()
            val visibleVideoCandidates = LinkedHashSet<String>()
            // shouldInterceptRequest runs off the main thread.
            val sentHeaders = ConcurrentHashMap<String, Map<String, String>>()
            val cookieManager = CookieManager.getInstance().apply { setAcceptCookie(true) }
            val view = WebView(context.applicationContext)
            var done = false
            var resolvingStreamTape = false
            var origin = runCatching {
                val uri = URI(pageUrl)
                "${uri.scheme}://${uri.host}"
            }.getOrDefault(pageUrl)

            fun finish(result: ExternalSourceResolver.Result?, error: Throwable?) {
                if (done) return
                done = true
                handler.removeCallbacksAndMessages(view)
                runCatching { view.stopLoading(); view.loadUrl("about:blank"); view.destroy() }
                if (!continuation.isActive) return
                if (result != null) continuation.resume(result)
                else continuation.resumeWithException(error ?: IllegalStateException("لم يُعثر على رابط فيديو"))
            }

            fun inspect() {
                if (done) return
                val js = """
                    (function(){
                      var a=[];
                      // Never force playback during extraction: this can trigger an ad
                      // player and make its media URL look like the requested episode.
                      document.querySelectorAll('video').forEach(function(v){
                        var box=v.getBoundingClientRect();
                        var marker=((v.id||'')+' '+(v.className||'')+' '+(v.parentElement&&v.parentElement.id||'')+' '+(v.parentElement&&v.parentElement.className||'')).toLowerCase();
                        if(box.width*box.height<12000 || /(^|[\\s_-])(ad|ads|advert|banner|preroll)([\\s_-]|$)/i.test(marker)) return;
                        var u=v.currentSrc||v.src;
                        if(u && /^https:\/\//i.test(u) && v.readyState>=1) a.push(u);
                        v.querySelectorAll('source').forEach(function(s){
                          var su=s.src||s.getAttribute('src');
                          if(su && /^https:\/\//i.test(su)) a.push(su);
                        });
                      });
                      return JSON.stringify(a);
                    })();
                """.trimIndent()
                view.evaluateJavascript(js) { raw ->
                    if (done) return@evaluateJavascript
                    runCatching {
                        val array = JSONArray(raw ?: "[]")
                        for (i in 0 until array.length()) {
                            val candidate = array.optString(i)
                            if (candidate.startsWith("https://", true) &&
                                (PlaybackSupport.hasMediaExtension(candidate) || ExternalSourceResolver.supports(candidate) ||
                                 ExternalSourceResolver.isStreamTapeMediaUrl(candidate) || isGoFileDownload(candidate))) {
                                visibleVideoCandidates.add(candidate)
                                candidates.add(candidate)
                            }
                        }
                    }
                    // Prefer an actual media request over an iframe/provider page.
                    // Provider pages are only parsed by the timeout fallback below, after
                    // Chromium has had time to execute their player scripts and request media.
                    // Prefer the visible, metadata-ready video element over background
                    // network requests, which can include preroll or banner advertisements.
                    val selected = PlaybackSupport.selectMediaCandidate(
                        (if (visibleVideoCandidates.isNotEmpty()) visibleVideoCandidates else candidates).filter { candidate ->
                            if (PlaybackSupport.hasMediaExtension(candidate)) return@filter true
                            // StreamWish/VidHide CDNs often issue signed, extensionless
                            // media URLs. Keep these only when Chromium requested them
                            // as video/HLS, or when they use a GoFile download endpoint.
                            val captured = sentHeaders[candidate]
                            val accept = captured?.entries
                                ?.firstOrNull { it.key.equals("Accept", true) }
                                ?.value.orEmpty().lowercase()
                            val path = runCatching { URI(candidate).path.orEmpty().lowercase() }
                                .getOrDefault("")
                            accept.contains("video/") ||
                                accept.contains("application/vnd.apple.mpegurl") ||
                                accept.contains("application/x-mpegurl") ||
                                isGoFileDownload(candidate)
                        }
                    )
                    if (selected != null) {
                        val captured = sentHeaders[selected]
                        if (ExternalSourceResolver.supports(selected) && !ExternalSourceResolver.isStreamTapeMediaUrl(selected)) {
                            CoroutineScope(Dispatchers.IO).launch {
                                val resolved = runCatching { ExternalSourceResolver.resolve(selected, context.applicationContext) }
                                handler.post { finish(resolved.getOrNull(), resolved.exceptionOrNull()) }
                            }
                        } else if (ExternalSourceResolver.isStreamTapeMediaUrl(selected)) {
                            if (resolvingStreamTape) return@evaluateJavascript
                            resolvingStreamTape = true
                            val streamReferer = captured?.entries
                                ?.firstOrNull { it.key.equals("Referer", true) }?.value
                                ?.takeIf { it.isNotBlank() } ?: "$origin/"
                            CoroutineScope(Dispatchers.IO).launch {
                                val resolved = runCatching {
                                    ExternalSourceResolver.resolveStreamTapeMedia(selected, streamReferer)
                                }
                                handler.post {
                                    finish(resolved.getOrNull(), resolved.exceptionOrNull())
                                }
                            }
                        } else {
                            val headers = PlaybackSupport.mediaHeaders(
                                captured = captured,
                                userAgent = view.settings.userAgentString,
                                pageOrigin = origin,
                                cookie = cookieManager.getCookie(selected).orEmpty()
                            )
                            if (isGoFileDownload(selected)) {
                                CoroutineScope(Dispatchers.IO).launch {
                                    val checked = runCatching { probeGoFileMedia(selected, headers) }
                                    handler.post { finish(checked.getOrNull(), checked.exceptionOrNull()) }
                                }
                            } else {
                                finish(ExternalSourceResolver.Result(selected, headers), null)
                            }
                        }
                    } else {
                        handler.postAtTime({ inspect() }, view, SystemClock.uptimeMillis() + 800L)
                    }
                }
            }

            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.mediaPlaybackRequiresUserGesture = false
            view.settings.allowFileAccess = false
            view.settings.allowContentAccess = false
            view.webChromeClient = WebChromeClient()
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean =
                    !request.url.scheme.equals("https", true)

                override fun onPageFinished(v: WebView, url: String) {
                    runCatching {
                        val uri = URI(url)
                        origin = "${uri.scheme}://${uri.host}"
                    }
                    inspect()
                }

                override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val url = request.url.toString()
                    // Signed provider/CDN media URLs are frequently extensionless.
                    // Capture HTTPS subrequest headers, then forward only safe playback
                    // headers selected by PlaybackSupport.mediaHeaders().
                    if (!request.isForMainFrame && request.url.scheme.equals("https", true) &&
                        sentHeaders.size < 512) {
                        sentHeaders[url] = HashMap(request.requestHeaders)
                        val path = request.url.path.orEmpty().lowercase()
                        val accept = request.requestHeaders.entries
                            .firstOrNull { it.key.equals("Accept", true) }?.value.orEmpty().lowercase()
                        val host = request.url.host.orEmpty().lowercase()
                        val goFileDownload = host.endsWith(".gofile.io") && path.contains("/download/")
                        val providerEmbed = ExternalSourceResolver.supports(url)
                        val destination = request.requestHeaders.entries
                            .firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value.orEmpty().lowercase()
                        val looksLikeMedia = goFileDownload || providerEmbed ||
                            destination == "video" ||
                            accept.contains("video/") || accept.contains("application/vnd.apple.mpegurl") ||
                            accept.contains("application/x-mpegurl")
                        if (looksLikeMedia) candidates.add(url)
                    }
                    return null // observe only; Chromium performs the request unchanged
                }

                }
            continuation.invokeOnCancellation {
                handler.post { finish(null, IllegalStateException("تم إلغاء استخراج المصدر")) }
            }
            handler.postAtTime(
                {
                    val goFileDownload = visibleVideoCandidates.firstOrNull(::isGoFileDownload)
                        ?: candidates.firstOrNull { candidate ->
                            isGoFileDownload(candidate) && run {
                                val requestHeaders = sentHeaders[candidate].orEmpty()
                                val destination = requestHeaders.entries
                                    .firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value.orEmpty()
                                val accept = requestHeaders.entries
                                    .firstOrNull { it.key.equals("Accept", true) }?.value.orEmpty().lowercase()
                                destination.equals("video", true) || accept.contains("video/")
                            }
                        }
                        ?: candidates.firstOrNull(::isGoFileDownload)
                    if (goFileDownload != null) {
                        val captured = sentHeaders[goFileDownload]
                        val headers = PlaybackSupport.mediaHeaders(
                            captured = captured,
                            userAgent = view.settings.userAgentString,
                            pageOrigin = origin,
                            cookie = cookieManager.getCookie(goFileDownload).orEmpty()
                        )
                        CoroutineScope(Dispatchers.IO).launch {
                            val checked = runCatching { probeGoFileMedia(goFileDownload, headers) }
                            handler.post { finish(checked.getOrNull(), checked.exceptionOrNull()) }
                        }
                    } else if (ExternalSourceResolver.isStreamWishOrVidHidePage(pageUrl)) {
                        // Provider aliases such as swhoi.com/swdyu.com do not contain
                        // "streamwish" in their hostname. Resolve all supported aliases
                        // through the same fallback instead of returning a false timeout.
                        CoroutineScope(Dispatchers.IO).launch {
                            val fallback = runCatching {
                                ExternalSourceResolver.resolve(pageUrl, context.applicationContext)
                            }
                            handler.post {
                                if (fallback.isSuccess) finish(fallback.getOrNull(), null)
                                else finish(null, IllegalStateException(
                                    "انتهت مهلة استخراج المصدر ولم ينجح التحليل الاحتياطي: " +
                                        (fallback.exceptionOrNull()?.message ?: "لا يوجد رابط فيديو")
                                ))
                            }
                        }
                    } else {
                        finish(null, IllegalStateException("انتهت مهلة صفحة المصدر دون اكتشاف رابط فيديو"))
                    }
                },
                view,
                SystemClock.uptimeMillis() + MAX_WAIT_MS
            )
            handler.post { view.loadUrl(pageUrl) }
        }
}
