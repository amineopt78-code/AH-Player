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
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Executes provider JavaScript in Chromium and observes the actual media requests. */
internal object BrowserMediaResolver {
    private const val MAX_WAIT_MS = 22_000L

    suspend fun resolve(context: Context, pageUrl: String): ExternalSourceResolver.Result =
        suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            val candidates = LinkedHashSet<String>()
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
                      document.querySelectorAll('video,video source,source').forEach(function(e){
                        var u=e.currentSrc||e.src||e.getAttribute('src'); if(u) a.push(u);
                      });
                      try { performance.getEntriesByType('resource').forEach(function(e){
                        if(/\\.(m3u8|mp4|webm)(\\?|$)/i.test(e.name)) a.push(e.name);
                      }); } catch(e){}
                      return JSON.stringify(a);
                    })();
                """.trimIndent()
                view.evaluateJavascript(js) { raw ->
                    if (done) return@evaluateJavascript
                    runCatching {
                        val array = JSONArray(raw ?: "[]")
                        for (i in 0 until array.length()) candidates.add(array.optString(i))
                    }
                    val selected = PlaybackSupport.selectMediaCandidate(candidates)
                    if (selected != null) {
                        val captured = sentHeaders[selected]
                        if (ExternalSourceResolver.isStreamTapeMediaUrl(selected)) {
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
                            finish(ExternalSourceResolver.Result(selected, headers), null)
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
                    }
                    return null // observe only; Chromium performs the request unchanged
                }

                override fun onLoadResource(v: WebView, url: String) {
                    if (url.startsWith("https://", true) && PlaybackSupport.hasMediaExtension(url)) {
                        candidates.add(url)
                    }
                }
            }
            continuation.invokeOnCancellation {
                handler.post { finish(null, IllegalStateException("تم إلغاء استخراج المصدر")) }
            }
            handler.postAtTime(
                { finish(null, IllegalStateException("انتهت مهلة صفحة المصدر دون اكتشاف رابط فيديو")) },
                view,
                SystemClock.uptimeMillis() + MAX_WAIT_MS
            )
            handler.post { view.loadUrl(pageUrl) }
        }
}
