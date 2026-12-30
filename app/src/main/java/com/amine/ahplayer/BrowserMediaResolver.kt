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
                      document.querySelectorAll('video').forEach(function(v){
                        if(v.paused){var p=v.play(); if(p&&p.catch)p.catch(function(){});}
                        var u=v.currentSrc||v.src;
                        if(u && /^https:\/\//i.test(u)) a.push(u);
                        v.querySelectorAll('source').forEach(function(s){
                          var su=s.src||s.getAttribute('src');
                          if(su && /^https:\/\//i.test(su)) a.push(su);
                        });
                      });
                      document.querySelectorAll('iframe').forEach(function(f){
                        var u=f.src||f.getAttribute('src');
                        if(u && /^https:\/\//i.test(u)) a.push(u);
                      });
                      // GoFile does not start the file request until its download control
                      // is activated; merely observing the preview page is insufficient.
                      if (/^(www\.)?gofile\.io$/i.test(location.hostname) &&
                          !window.__azGofileDownloadTriggered) {
                        var controls=Array.from(document.querySelectorAll('button,a,[role="button"]'));
                        var download=controls.find(function(el){
                          var label=((el.innerText||'')+' '+(el.getAttribute('aria-label')||'')+' '+(el.getAttribute('title')||'')).trim();
                          return /download|download file|تحميل|تنزيل/i.test(label) && el.getClientRects().length;
                        });
                        if(download){window.__azGofileDownloadTriggered=true;download.click();}
                      }
                      try { performance.getEntriesByType('resource').forEach(function(e){
                        if(/\.(m3u8|mp4|webm)(\?|$)/i.test(e.name)) a.push(e.name);
                      }); } catch(e){}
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
                                 ExternalSourceResolver.isStreamTapeMediaUrl(candidate))) candidates.add(candidate)
                        }
                    }
                    // Prefer an actual media request over an iframe/provider page.
                    // Provider pages are only parsed by the timeout fallback below, after
                    // Chromium has had time to execute their player scripts and request media.
                    val selected = PlaybackSupport.selectMediaCandidate(
                        candidates.filter { candidate ->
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
                                (path.contains("/download/") && candidate.contains("gofile", true))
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
                        val path = request.url.path.orEmpty().lowercase()
                        val accept = request.requestHeaders.entries
                            .firstOrNull { it.key.equals("Accept", true) }?.value.orEmpty().lowercase()
                        val host = request.url.host.orEmpty().lowercase()
                        val goFileDownload = host.endsWith(".gofile.io") && path.contains("/download/")
                        val providerEmbed = ExternalSourceResolver.supports(url)
                        val looksLikeMedia = path.endsWith(".m3u8") || path.endsWith(".mp4") ||
                            path.endsWith(".webm") || goFileDownload || providerEmbed ||
                            accept.contains("video/") || accept.contains("application/vnd.apple.mpegurl") ||
                            accept.contains("application/x-mpegurl")
                        if (looksLikeMedia) candidates.add(url)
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
                {
                    val goFileDownload = candidates.firstOrNull { candidate ->
                        runCatching {
                            val uri = URI(candidate)
                            uri.host.orEmpty().lowercase().endsWith(".gofile.io") &&
                                uri.path.orEmpty().contains("/download/", true)
                        }.getOrDefault(false)
                    }
                    if (goFileDownload != null) {
                        val captured = sentHeaders[goFileDownload]
                        val headers = PlaybackSupport.mediaHeaders(
                            captured = captured,
                            userAgent = view.settings.userAgentString,
                            pageOrigin = origin,
                            cookie = cookieManager.getCookie(goFileDownload).orEmpty()
                        )
                        finish(ExternalSourceResolver.Result(goFileDownload, headers), null)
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
