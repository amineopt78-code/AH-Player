package com.amine.ahplayer

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import java.net.URI
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Executes provider JavaScript in Chromium and observes the actual media requests. */
internal object BrowserMediaResolver {
    private const val MAX_WAIT_MS = 22_000L

    suspend fun resolve(context: Context, pageUrl: String): ExternalSourceResolver.Result =
        suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            val candidates = LinkedHashSet<String>()
            val cookieManager = CookieManager.getInstance().apply { setAcceptCookie(true) }
            val view = WebView(context.applicationContext)
            var done = false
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
                    val selected = candidates.firstOrNull { candidate ->
                        if (!candidate.startsWith("https://", true)) false
                        else runCatching {
                            val uri = URI(candidate)
                            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
                            host.isNotBlank() && host != "localhost" && host != "127.0.0.1"
                        }.getOrDefault(false)
                    }
                    if (selected != null) {
                        val cookie = cookieManager.getCookie(selected).orEmpty()
                        val headers = buildMap {
                            put("User-Agent", view.settings.userAgentString)
                            put("Referer", pageUrl)
                            put("Origin", origin)
                            if (cookie.isNotBlank()) put("Cookie", cookie)
                        }
                        finish(ExternalSourceResolver.Result(selected, headers), null)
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

                override fun onLoadResource(v: WebView, url: String) {
                    val path = url.substringBefore('?').lowercase(Locale.ROOT)
                    if (url.startsWith("https://", true) &&
                        (path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".webm"))) {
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
