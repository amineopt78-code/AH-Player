package com.amine.ahplayer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.regex.Pattern

/** Resolves the external hosts used by the AnimeHub server list. */
internal object ExternalSourceResolver {
    data class Result(val url: String, val headers: Map<String, String> = emptyMap(), val mimeType: String? = null)

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    private const val GOFILE_WT_SALT = "12af056dacea0b"
    private const val GOFILE_LANGUAGE = "en-US"
    private const val GOFILE_WT_WINDOW_SECONDS = 14_400L
    private const val GOFILE_TOKEN_TTL_MS = 24 * 60 * 60 * 1000L
    private const val MAX_PAGE_BYTES = 2 * 1024 * 1024
    private const val TIMEOUT_MS = 15_000

    @Volatile private var cachedGoFileToken: String? = null
    @Volatile private var goFileTokenExpiresAt: Long = 0L
    private val goFileTokenLock = Any()

    fun supports(input: String): Boolean {
        val uri = runCatching { URI(input) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        // Only GoFile share pages need API resolution. Direct download links use
        // store*.gofile.io and must pass through to Media3 unchanged.
        val goFileSharePage = host == "gofile.io" &&
            uri.path.matches(Regex("^/d/[A-Za-z0-9_-]+/?$"))
        val goFileDirectLink = isGoFileDirectLink(input)
        val streamTapePage = isStreamTapeHost(host) && uri.path.matches(Regex("^/(?:e|v|f)/[A-Za-z0-9_-]+(?:/[^/]+)?/?$"))
        return goFileSharePage || goFileDirectLink || streamTapePage || isMegaEmbedUrl(input) || isStreamWishHost(host) || isVidHideHost(host) || (isFireStreamHost(host) && uri.path.matches(Regex("^/(?:d|e)/[A-Za-z0-9_-]+/?$")))
    }

    /** MEGA file/embed links carry the decryption key in the URL fragment. */
    fun isMegaEmbedUrl(input: String): Boolean {
        val uri = runCatching { URI(input) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (host !in setOf("mega.nz", "www.mega.nz", "mega.co.nz", "www.mega.co.nz")) return false
        val pathLink = uri.path.matches(Regex("^/(?:embed|file)/[A-Za-z0-9_-]+/?$")) &&
            !uri.fragment.isNullOrBlank()
        val legacyLink = uri.path == "/" &&
            uri.fragment.orEmpty().matches(Regex("^![A-Za-z0-9_-]+![A-Za-z0-9_-]+$"))
        return pathLink || legacyLink
    }

    /** A direct GoFile storage URL, not a share page or a lookalike hostname. */
    fun isGoFileDirectLink(input: String): Boolean {
        val uri = runCatching { URI(input) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (!MediaProbe.isGoFileHost(host) || host == "gofile.io") return false
        val fileName = uri.path.substringAfterLast('/')
        return Regex("""\.(mp4|mkv|webm|m4v|mov|avi|ts|m3u8)$""", RegexOption.IGNORE_CASE)
            .containsMatchIn(fileName)
    }

    fun isStreamTapeMediaUrl(input: String): Boolean {
        val uri = runCatching { URI(input) }.getOrNull() ?: return false
        return isStreamTapeHost(uri.host?.lowercase(Locale.ROOT).orEmpty()) &&
            uri.path.equals("/get_video", ignoreCase = true)
    }

    // Include current provider aliases (swhoi/swdyu and vidhide mirrors),
    // not only hostnames containing the words "streamwish" or "vidhide".
    fun isStreamWishOrVidHidePage(input: String): Boolean {
        val uri = runCatching { URI(input) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        return isStreamWishHost(host) || isVidHideHost(host)
    }

    fun resolveStreamTapeMedia(input: String, referer: String): Result {
        val uri = safeHttps(input)
        if (!isStreamTapeHost(uri.host.lowercase(Locale.ROOT)) ||
            !uri.path.equals("/get_video", ignoreCase = true)) {
            throw IllegalArgumentException("رابط Streamtape المباشر غير صالح")
        }
        val mediaUrl = if (Regex("[?&]stream=").containsMatchIn(uri.toString())) uri.toString()
            else uri.toString() + (if (uri.rawQuery.isNullOrBlank()) "?" else "&") + "stream=1"
        val safeReferer = runCatching { safeHttps(referer).toString() }.getOrElse { "https://${uri.host}/" }
        val response = request(
            mediaUrl,
            "GET",
            mapOf("User-Agent" to USER_AGENT, "Accept" to "*/*", "Referer" to safeReferer)
        )
        if (response.code !in 200..299) {
            throw IllegalStateException("رفض Streamtape رابط الفيديو (HTTP ${response.code})")
        }
        val finalUri = safeHttps(response.finalUrl)
        val finalHost = finalUri.host.lowercase(Locale.ROOT)
        val mediaType = response.contentType.lowercase(Locale.ROOT)
        val isMediaType = mediaType.startsWith("video/") ||
            mediaType in setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "application/dash+xml") ||
            mediaType == "application/octet-stream"
        // Require a media response even after a cross-host redirect: a CDN redirect
        // alone does not prove that the final resource is playable video.
        if (!isMediaType) {
            throw IllegalStateException("Streamtape لم يُحوّل طلب get_video إلى ملف فيديو (Content-Type: ${mediaType.ifBlank { "unknown" }})")
        }
        return Result(
            finalUri.toString(),
            mapOf("User-Agent" to USER_AGENT, "Referer" to safeReferer)
        )
    }

    fun isFireStreamPage(input: String): Boolean {
        val uri = runCatching { URI(input) }.getOrNull() ?: return false
        return isFireStreamHost(uri.host?.lowercase(Locale.ROOT).orEmpty()) &&
            uri.path.matches(Regex("^/(?:d|e)/[A-Za-z0-9_-]+/?$"))
    }

    fun isGoFileSharePage(input: String): Boolean {
        val uri = runCatching { URI(input) }.getOrNull() ?: return false
        return isHost(uri.host?.lowercase(Locale.ROOT).orEmpty(), "gofile.io") &&
            uri.path.matches(Regex("^/d/[A-Za-z0-9_-]+/?$"))
    }

    fun requiresBrowser(input: String): Boolean {
        val uri = runCatching { URI(input) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        // GoFile is resolved through its guest API first; MainActivity falls back
        // to Chromium only if the API is unavailable for this share.
        // FireStream is resolved directly through its page-token API.
        return isStreamWishHost(host) || isVidHideHost(host)
    }

    fun resolve(input: String, context: Context? = null): Result {
        val uri = safeHttps(input)
        val host = uri.host.lowercase(Locale.ROOT)
        return when {
            isMegaEmbedUrl(uri.toString()) -> {\n                val localUrl = MegaStreamServer.registerMegaStream(uri.toString())\n                    ?: throw IllegalStateException("تعذر قراءة ملف Mega أو مفتاح فك التشفير")\n                Result(localUrl, mimeType = "video/mp4")\n            }\n            isGoFileDirectLink(uri.toString()) -> resolveGoFileDirect(uri.toString(), context)
            host == "gofile.io" && uri.path.matches(Regex("^/d/[A-Za-z0-9_-]+/?$")) -> resolveGoFile(uri, context)
            isStreamTapeHost(host) && uri.path.equals("/get_video", ignoreCase = true) ->
                resolveStreamTapeMedia(uri.toString(), "https://$host/")
            isStreamTapeHost(host) -> resolveStreamTape(uri)
            isStreamWishHost(host) || isVidHideHost(host) -> resolveStreamPage(uri)
            isFireStreamHost(host) && uri.path.matches(Regex("^/(?:d|e)/[A-Za-z0-9_-]+/?$")) -> resolveFireStream(uri)
            else -> Result(uri.toString())
        }
    }

    /** Resolve a direct storage URL with a guest account session before probing its bytes. */
    fun resolveGoFileDirect(input: String, context: Context? = null): Result {
        val uri = safeHttps(input)
        if (!isGoFileDirectLink(uri.toString())) {
            throw IllegalArgumentException("رابط GoFile المباشر غير صالح")
        }
        val token = getGoFileToken(context)
        return try {
            MediaProbe.goFile(
                uri.toString(),
                mapOf(
                    "User-Agent" to USER_AGENT,
                    "Accept" to "*/*",
                    "Referer" to "https://gofile.io/",
                    "Cookie" to "accountToken=$token"
                )
            )
        } catch (error: MediaProbe.NotMediaException) {
            // The file server sends a session that has not opened the share to its
            // page. Open that share through the API, then fetch the same file.
            val share = goFileSharePageFrom(error.finalUrl) ?: throw error
            resolveGoFile(share, context, uri.path.substringAfterLast('/'))
        }
    }

    /** The share page a file server redirected to, or null for any other URL. */
    internal fun goFileSharePageFrom(url: String): URI? {
        val uri = runCatching { safeHttps(url) }.getOrNull() ?: return null
        return uri.takeIf { isGoFileSharePage(it.toString()) && it.host.equals("gofile.io", true) }
    }

    private fun resolveGoFile(page: URI, context: Context?, preferredName: String? = null): Result {
        if (!isHost(page.host.lowercase(Locale.ROOT), "gofile.io") ||
            !page.path.matches(Regex("^/d/[A-Za-z0-9_-]+/?$"))) {
            throw IllegalArgumentException("رابط GoFile غير صالح")
        }
        val contentId = page.path.trimEnd('/').substringAfterLast('/')
        var token = getGoFileToken(context)
        var lastFailure = "استجابة غير معروفة"

        // GoFile rotates its website-token input every four hours. Retry the
        // previous bucket once in case the device clock crossed a bucket boundary.
        for (windowOffset in listOf(0, -1)) {
            var response = requestWithRateLimitRetry(
                "https://api.gofile.io/contents/$contentId?page=1&pageSize=1000&maxdepth=4&sortField=createTime&sortDirection=-1",
                "GET",
                goFileHeaders(token, windowOffset)
            )
            var payload = runCatching { JSONObject(response.body) }.getOrNull()
            var status = payload?.optString("status").orEmpty()

            if (response.code == 401 || response.code == 403 || status == "error-token") {
                token = getGoFileToken(context, forceRefresh = true)
                response = requestWithRateLimitRetry(
                    "https://api.gofile.io/contents/$contentId?page=1&pageSize=1000&maxdepth=4&sortField=createTime&sortDirection=-1",
                    "GET",
                    goFileHeaders(token, windowOffset)
                )
                payload = runCatching { JSONObject(response.body) }.getOrNull()
                status = payload?.optString("status").orEmpty()
            }

            if (response.code in 200..299 && status == "ok") {
                val data = payload?.optJSONObject("data")
                    ?: throw IllegalStateException("استجابة GoFile لا تحتوي بيانات الملف")
                val files = ArrayList<GoFileEntry>()
                collectGoFileLinks(JSONObject().put("root", data), files, 0)
                // A folder can hold several videos: keep the one that was asked for.
                val selected = selectGoFileVideo(files.filter { it.name == preferredName })
                    ?: selectGoFileVideo(files)
                    ?: throw IllegalStateException("لم يُعثر على فيديو داخل مجلد GoFile")
                // The API's "link" can be a wrapper, so verify the real bytes. GoFile's
                // file servers expect the account token as the accountToken cookie;
                // MediaProbe never forwards it outside gofile.io.
                return MediaProbe.goFile(
                    selected.link,
                    mapOf(
                        "User-Agent" to USER_AGENT,
                        "Accept" to "*/*",
                        "Referer" to "https://gofile.io/",
                        "Cookie" to "accountToken=$token"
                    )
                )
            }

            lastFailure = when {
                status.isNotBlank() -> status
                response.code != 0 -> "HTTP ${response.code}"
                else -> "استجابة GoFile غير صالحة"
            }
            if (status != "error-notPremium" && response.code !in 401..403) break
        }
        throw IllegalStateException("تعذر قراءة ملفات GoFile: $lastFailure")
    }

    private fun getGoFileToken(context: Context?, forceRefresh: Boolean = false): String {
        val prefs = context?.getSharedPreferences("ah_player_gofile_session", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cachedGoFileToken?.takeIf { now < goFileTokenExpiresAt }?.let { return it }
            val savedToken = prefs?.getString("account_token", null)
            val savedExpiry = prefs?.getLong("expires_at", 0L) ?: 0L
            if (!savedToken.isNullOrBlank() && now < savedExpiry) {
                cachedGoFileToken = savedToken
                goFileTokenExpiresAt = savedExpiry
                return savedToken
            }
        }
        return synchronized(goFileTokenLock) {
            val lockedNow = System.currentTimeMillis()
            if (!forceRefresh) {
                cachedGoFileToken?.takeIf { lockedNow < goFileTokenExpiresAt }?.let { return@synchronized it }
                val savedToken = prefs?.getString("account_token", null)
                val savedExpiry = prefs?.getLong("expires_at", 0L) ?: 0L
                if (!savedToken.isNullOrBlank() && lockedNow < savedExpiry) {
                    cachedGoFileToken = savedToken
                    goFileTokenExpiresAt = savedExpiry
                    return@synchronized savedToken
                }
            } else {
                prefs?.edit()?.remove("account_token")?.remove("expires_at")?.apply()
                cachedGoFileToken = null
                goFileTokenExpiresAt = 0L
            }
            val account = requestWithRateLimitRetry(
                "https://api.gofile.io/accounts",
                "POST",
                mapOf(
                    "Accept" to "application/json",
                    "X-BL" to GOFILE_LANGUAGE,
                    "Origin" to "https://gofile.io",
                    "Referer" to "https://gofile.io/"
                )
            )
            val accountPayload = runCatching { JSONObject(account.body) }.getOrNull()
            if (account.code !in 200..299 || accountPayload?.optString("status") != "ok") {
                throw IllegalStateException(
                    "تعذر إنشاء جلسة GoFile: " +
                        (accountPayload?.optString("status")?.takeIf { it.isNotBlank() } ?: "HTTP ${account.code}")
                )
            }
            val token = accountPayload.optJSONObject("data")?.optString("token").orEmpty()
            if (token.isBlank()) throw IllegalStateException("لم يُرجع GoFile رمز جلسة صالحاً")
            val expiresAt = System.currentTimeMillis() + GOFILE_TOKEN_TTL_MS
            cachedGoFileToken = token
            goFileTokenExpiresAt = expiresAt
            prefs?.edit()?.putString("account_token", token)?.putLong("expires_at", expiresAt)?.apply()
            token
        }
    }

    private fun goFileHeaders(token: String, windowOffset: Int = 0): Map<String, String> {
        val window = System.currentTimeMillis() / 1000L / GOFILE_WT_WINDOW_SECONDS + windowOffset
        return mapOf(
            "Authorization" to "Bearer $token",
            "X-Website-Token" to PlaybackSupport.generateGoFileWebsiteToken(
                token, window, USER_AGENT, GOFILE_LANGUAGE, GOFILE_WT_SALT
            ),
            "X-BL" to GOFILE_LANGUAGE,
            "User-Agent" to USER_AGENT,
            "Accept" to "*/*",
            "Origin" to "https://gofile.io",
            "Referer" to "https://gofile.io/"
        )
    }

    internal data class GoFileEntry(
        val name: String,
        val link: String,
        val mimeType: String = "",
        val type: String = ""
    )

    internal fun selectGoFileVideo(items: List<GoFileEntry>): GoFileEntry? {
        return items.asSequence()
            .filter { item ->
                val filename = item.name.ifBlank {
                    runCatching { URI(item.link).path.substringAfterLast('/') }.getOrDefault("")
                }.substringBefore('?').substringBefore('#')
                val videoByName = Regex("""\.(mp4|mkv|webm|m4v|mov|avi|ts|m3u8)$""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(filename)
                val isVideo = videoByName || item.mimeType.startsWith("video/", ignoreCase = true)
                val isFile = item.type.isBlank() || item.type.equals("file", true) || item.type.equals("video", true)
                val uri = runCatching { safeHttps(item.link) }.getOrNull()
                uri != null && isHost(uri.host.lowercase(Locale.ROOT), "gofile.io") && isFile && isVideo
            }
            .distinctBy { it.link }
            .maxByOrNull { qualityScore(it.name) }
    }

    private fun collectGoFileLinks(children: JSONObject?, out: MutableList<GoFileEntry>, depth: Int) {
        if (children == null || depth > 8) return
        val keys = children.keys()
        while (keys.hasNext()) {
            val item = children.optJSONObject(keys.next()) ?: continue
            val name = item.optString("name").trim()
            val link = item.optString("directLink").ifBlank {
                item.optString("downloadUrl").ifBlank { item.optString("link") }
            }.trim()
            val mime = item.optString("mimetype").ifBlank { item.optString("mimeType") }
                .lowercase(Locale.ROOT)
            val type = item.optString("type").lowercase(Locale.ROOT)
            if (link.isNotBlank()) out.add(GoFileEntry(name, link, mime, type))
            item.optJSONObject("children")?.let { collectGoFileLinks(it, out, depth + 1) }
        }
    }

    private fun resolveStreamTape(page: URI): Result {
        val host = page.host.lowercase(Locale.ROOT)
        val origin = "https://$host"
        val id = Regex("""/(?:e|v|f)/([A-Za-z0-9_-]+)""")
            .find(page.path)?.groupValues?.get(1)
            ?: throw IllegalArgumentException("رابط Streamtape لا يحتوي معرّف الفيديو")
        val embedUrl = "$origin/e/$id/"
        val pageResponse = request(
            embedUrl,
            "GET",
            mapOf("User-Agent" to USER_AGENT, "Accept" to "text/html,application/xhtml+xml", "Referer" to "$origin/")
        )
        if (pageResponse.code !in 200..299) {
            throw IllegalStateException("تعذر فتح صفحة Streamtape (HTTP ${pageResponse.code})")
        }
        if (pageResponse.body.contains("Video not found", ignoreCase = true)) {
            throw IllegalStateException("فيديو Streamtape غير موجود أو انتهت صلاحيته")
        }
        val mediaUrl = PlaybackSupport.buildStreamTapeMediaUrl(pageResponse.body, origin)
            ?: throw IllegalStateException("تعذر استخراج رابط Streamtape من صفحة الفيديو")
        val mediaResponse = request(
            mediaUrl,
            "GET",
            mapOf("User-Agent" to USER_AGENT, "Accept" to "*/*", "Referer" to embedUrl)
        )
        if (mediaResponse.code !in 200..299) {
            throw IllegalStateException("رفض Streamtape رابط الفيديو (HTTP ${mediaResponse.code})")
        }
        val mediaType = mediaResponse.contentType.lowercase(Locale.ROOT)
        val playableType = mediaType.startsWith("video/") ||
            mediaType == "application/octet-stream" ||
            mediaType in setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "application/dash+xml")
        if (!playableType) {
            throw IllegalStateException("Streamtape أعاد استجابة غير قابلة للتشغيل (Content-Type: ${mediaType.ifBlank { "unknown" }})")
        }
        return Result(
            mediaResponse.finalUrl,
            mapOf("User-Agent" to USER_AGENT, "Referer" to embedUrl)
        )
    }

    /** Resolve FireStream using the embed page's token blob and signed-media endpoint. */
    private fun resolveFireStream(page: URI): Result {
        val host = page.host.lowercase(Locale.ROOT)
        if (!isFireStreamHost(host)) throw IllegalArgumentException("رابط FireStream غير صالح")
        val id = Regex("^/(?:d|e)/([A-Za-z0-9_-]+)/?$").find(page.path)?.groupValues?.get(1)
            ?: throw IllegalArgumentException("رابط FireStream لا يحتوي معرّف الفيديو")
        val embedUrl = "https://firestream.to/e/$id?parent_ref="
        val pageResponse = request(embedUrl, "GET", mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml",
            "Referer" to "https://firestream.to/"
        ))
        if (pageResponse.code !in 200..299) {
            throw IllegalStateException("تعذر فتح صفحة FireStream (HTTP ${pageResponse.code})")
        }
        val blob = Regex("""(?is)<[^>]*\bid=["']token-blob["'][^>]*>(.*?)</[^>]+>""")
            .find(pageResponse.body)?.groupValues?.get(1)?.trim().orEmpty()
        if (blob.isBlank()) throw IllegalStateException("صفحة FireStream لم تُرجع token-blob")
        val apiResponse = request(
            "https://firestream.to/api/videos/$id/resolve",
            "POST",
            mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "application/json",
                "Content-Type" to "application/json",
                "Origin" to "https://firestream.to",
                "Referer" to embedUrl
            ),
            JSONObject().put("blob", blob).toString()
        )
        if (apiResponse.code !in 200..299) {
            throw IllegalStateException("رفض FireStream طلب حل الفيديو (HTTP ${apiResponse.code})")
        }
        val payload = runCatching { JSONObject(apiResponse.body) }.getOrNull()
        val relativeUrl = payload?.let { resolveFireStreamPath(it, pageResponse.finalUrl) }
        val signedUrl = relativeUrl ?: payload?.let(::extractSignedVideoUrl).orEmpty()
        if (signedUrl.isBlank()) {
            val reason = payload?.optString("message")?.takeIf { it.isNotBlank() }
                ?: payload?.optString("error")?.takeIf { it.isNotBlank() }
                ?: "استجابة FireStream لا تحتوي signedVideoUrl"
            val fields = payload?.keys()?.asSequence()?.toList()?.joinToString().orEmpty()
            val status = payload?.optString("status").orEmpty()
            val signedFieldDetails = listOf(
                "signedVideoUrl", "signedVideoMp4Url", "signedVideoSdUrl", "signedVideoSdMp4Url"
            ).joinToString("; ") { key ->
                val value = payload?.opt(key)
                val shape = when (value) {
                    null, JSONObject.NULL -> "null"
                    is JSONObject -> "object(keys=${value.keys().asSequence().toList().joinToString()})"
                    is JSONArray -> "array(size=${value.length()})"
                    is String -> {
                        val parsed = runCatching { URI(value.trim().replace("\\\\/", "/").replace("\\/", "/")) }.getOrNull()
                        "string(length=${value.length}, scheme=${parsed?.scheme ?: "none"}, host=${parsed?.host ?: "none"}, blank=${value.isBlank()})"
                    }
                    else -> value.javaClass.simpleName
                }
                "$key=$shape"
            }
            throw IllegalStateException(
                "تعذر حل فيديو FireStream: $reason (HTTP ${apiResponse.code}, status=${status.ifBlank { "?" }}, fields=${fields.ifBlank { "غير JSON أو فارغة" }}, values=$signedFieldDetails, playbackFormat=${payload?.optString("playbackFormat")?.take(24)}, " +
                    "prefix=${(payload?.opt("signedVideoUrl") as? String)?.take(12)})"
            )
        }
        return MediaProbe.fireStream(
            safeHttps(signedUrl).toString(),
            mapOf(
                "User-Agent" to USER_AGENT,
                "Referer" to embedUrl,
                "Origin" to "https://firestream.to"
            )
        )
    }

    /**
     * FireStream may answer with a path relative to the player page. Resolve it the
     * way a browser would, against the page that was actually served. Anything else
     * without a scheme is left alone and reported by the diagnostic above.
     */
    internal fun resolveFireStreamPath(payload: JSONObject, playerPageUrl: String): String? {
        val value = listOf("signedVideoUrl", "signedVideoMp4Url", "signedVideoSdUrl", "signedVideoSdMp4Url")
            .mapNotNull { payload.opt(it) as? String }
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            ?: return null
        if (!value.startsWith("/") || value.startsWith("//")) return null
        return runCatching { safeHttps(URI(playerPageUrl).resolve(value).toString()).toString() }.getOrNull()
    }

    /** Find the best available signed media URL across FireStream response variants. */
    internal fun extractSignedVideoUrl(value: Any?): String? {
        val signedKeys = listOf("signedVideoUrl", "signedVideoMp4Url", "signedVideoSdUrl", "signedVideoSdMp4Url")
        val urlKeys = listOf("url", "href", "src", "file", "link", "value", "videoUrl", "signedUrl")
        fun valid(candidate: String?): String? {
            val raw = candidate?.trim().orEmpty()
            if (raw.isBlank()) return null
            val normalized = raw
                .replace("\\\\/", "/")
                .replace("\\/", "/")
                .replace("\\u002f", "/", ignoreCase = true)
                .replace("\\u003a", ":", ignoreCase = true)
                .replace("&amp;", "&")
            val candidates = buildList {
                add(normalized)
                if (normalized.startsWith("//")) add("https:$normalized")
                runCatching { URLDecoder.decode(normalized, "UTF-8") }.getOrNull()?.let { add(it) }
            }
            return candidates.firstNotNullOfOrNull { candidate ->
                candidate.takeIf {
                    it.startsWith("https://", true) &&
                        runCatching { safeHttps(it) }.isSuccess
                }
            }
        }
        fun nestedUrl(candidate: Any?, depth: Int = 0): String? {
            if (candidate == null || depth > 8) return null
            return when (candidate) {
                is String -> {
                    valid(candidate) ?: run {
                        val raw = candidate.trim()
                        val parsed: Any? = when {
                            raw.startsWith("{") && raw.endsWith("}") ->
                                runCatching { JSONObject(raw) }.getOrNull()
                            raw.startsWith("[") && raw.endsWith("]") ->
                                runCatching { JSONArray(raw) }.getOrNull()
                            else -> null
                        }
                        parsed?.let { nestedUrl(it, depth + 1) }
                            ?: Regex("""(?:https?:)?\\?/\\?/[^"'\s<>]+""", RegexOption.IGNORE_CASE)
                                .find(raw)?.value
                                ?.trimEnd(',', ';', ')')
                                ?.let(::valid)
                    }
                }
                is JSONObject -> {
                    val keys = candidate.keys().asSequence().toList()
                    keys.firstNotNullOfOrNull { key ->
                        if (key in urlKeys) nestedUrl(candidate.opt(key), depth + 1) else null
                    } ?: keys.firstNotNullOfOrNull { nestedUrl(candidate.opt(it), depth + 1) }
                }
                is JSONArray -> (0 until candidate.length()).firstNotNullOfOrNull {
                    nestedUrl(candidate.opt(it), depth + 1)
                }
                is Map<*, *> -> {
                    candidate.entries.firstNotNullOfOrNull { (key, item) ->
                        if (key?.toString() in urlKeys) nestedUrl(item, depth + 1) else null
                    } ?: candidate.values.firstNotNullOfOrNull { nestedUrl(it, depth + 1) }
                }
                is Iterable<*> -> candidate.firstNotNullOfOrNull { nestedUrl(it, depth + 1) }
                else -> null
            }
        }
        return when (value) {
            is JSONObject -> {
                val keys = value.keys().asSequence().toList()
                keys.firstNotNullOfOrNull { key ->
                    if (key in signedKeys) nestedUrl(value.opt(key)) else null
                } ?: keys.firstNotNullOfOrNull { nestedUrl(value.opt(it)) }
            }
            is Map<*, *> -> {
                value.entries.firstNotNullOfOrNull { (key, item) ->
                    if (key?.toString() in signedKeys) nestedUrl(item) else null
                } ?: value.values.firstNotNullOfOrNull { nestedUrl(it) }
            }
            is JSONArray, is Iterable<*> -> nestedUrl(value)
            is String -> nestedUrl(value)
            else -> null
        }
    }

    private fun resolveStreamPage(page: URI): Result {
        val host = page.host.lowercase(Locale.ROOT)
        if (!isStreamWishHost(host) && !isVidHideHost(host)) {
            throw IllegalArgumentException("نطاق مشغل الفيديو غير مدعوم")
        }
        val initialOrigin = page.scheme + "://" + page.host
        val response = request(
            page.toString(),
            "GET",
            mapOf("User-Agent" to USER_AGENT, "Accept" to "text/html,application/xhtml+xml", "Referer" to "$initialOrigin/")
        )
        if (response.code == 403 || response.code == 503) {
            throw IllegalStateException("$host يرفض الطلب أو يعرض تحدي حماية (HTTP " + response.code + ")")
        }
        if (response.code !in 200..299) throw IllegalStateException("تعذر فتح صفحة $host (HTTP " + response.code + ")")
        val finalPage = safeHttps(response.finalUrl)
        val origin = finalPage.scheme + "://" + finalPage.host

        // Some mirrors redirect the share page directly to a CDN media URL.
        // request() already validates that cross-host redirects are HTTPS and point
        // to a public media path; return that URL instead of trying to parse video bytes as HTML.
        if (isPublicMediaUrl(finalPage) || response.contentType.startsWith("video/") ||
            response.contentType in setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "application/dash+xml") ||
            (response.contentType == "application/octet-stream" && !finalPage.host.equals(page.host, true))) {
            return Result(
                finalPage.toString(),
                mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "$initialOrigin/",
                    "Origin" to initialOrigin
                )
            )
        }

        val combined = unpackPackedScripts(response.body)
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
        val candidates = LinkedHashSet<String>()
        // Stream pages may expose media in JS/JSON fields or HTML5 source tags.
        val keyPattern = Regex("""["']?(hls4|hls2|hls3|hls|file|src)["']?\s*[:=]\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val priority = listOf("hls4", "hls2", "hls3", "hls", "file", "src")
        val found = keyPattern.findAll(combined).map {
            it.groupValues[1].lowercase(Locale.ROOT) to it.groupValues[2]
        }.toList()
        for (key in priority) found.filter { it.first == key }.forEach { candidates.add(it.second) }
        Regex("""(?is)<(?:source|video)\b[^>]*?\bsrc\s*=\s*["']([^"']+)["']""")
            .findAll(combined).forEach { candidates.add(it.groupValues[1]) }
        Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|webm)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
            .findAll(combined).forEach { candidates.add(it.value) }

        for (raw in candidates) {
            val clean = decodeJsValue(raw)
            val target = runCatching {
                val absolute = if (clean.startsWith("//")) "https:$clean"
                    else URI(origin + "/").resolve(clean).toString()
                safeHttps(absolute)
            }.getOrNull() ?: continue
            val path = target.path.lowercase(Locale.ROOT)
            if (path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".webm")) {
                return Result(
                    target.toString(),
                    mapOf("User-Agent" to USER_AGENT, "Referer" to "$origin/", "Origin" to origin)
                )
            }
            if (isStreamTapeMediaUrl(target.toString())) {
                return resolveStreamTapeMedia(target.toString(), "$origin/")
            }
        }
        throw IllegalStateException("لم يُعثر على رابط فيديو مباشر في صفحة $host")
    }

    private data class HttpReply(
        val code: Int,
        val body: String,
        val finalUrl: String,
        val contentType: String
    )

    // GoFile can briefly rate-limit guest-session creation and content lookup.
    // Retry only HTTP 429 with bounded delays; do not create repeated sessions on other errors.
    private fun requestWithRateLimitRetry(url: String, method: String, headers: Map<String, String>): HttpReply {
        var reply = request(url, method, headers)
        for (delayMs in listOf(1_500L, 3_500L)) {
            if (reply.code != 429) return reply
            try { Thread.sleep(delayMs) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("تم إلغاء انتظار GoFile بعد تحديد الطلبات")
            }
            reply = request(url, method, headers)
        }
        return reply
    }

    private fun request(url: String, method: String, headers: Map<String, String>, body: String? = null): HttpReply {
        var current = safeHttps(url)
        val visited = HashSet<String>()
        var previousHost = current.host
        repeat(6) { hop ->
            if (!visited.add(current.toString())) throw IllegalStateException("اكتُشفت حلقة تحويل في رابط المصدر")
            val connection = current.toURL().openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.requestMethod = method
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = 30_000
                connection.setRequestProperty("User-Agent", USER_AGENT)
                connection.setRequestProperty("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
                val crossHost = !previousHost.equals(current.host, true)
                headers.forEach { (name, value) ->
                    // Never forward credentials/cookies to a different CDN host.
                    if (!crossHost || !name.equals("Authorization", true) && !name.equals("Cookie", true)) {
                        connection.setRequestProperty(name, value)
                    }
                }
                if (body != null) {
                    if (hop > 0) throw IllegalStateException("رفض تحويل طلب POST الخاص بالمصدر")
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
                }
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw IllegalStateException("أعاد المصدر تحويلاً بلا عنوان")
                    val next = safeHttps(current.resolve(location).toString())
                    val oldHost = current.host.lowercase(Locale.ROOT)
                    val newHost = next.host.lowercase(Locale.ROOT)
                    val sameProvider = (isStreamWishHost(oldHost) && isStreamWishHost(newHost)) ||
                        (isVidHideHost(oldHost) && isVidHideHost(newHost))
                    // Signed CDN URLs are often extensionless; verify the response before playback.
                    val publicMediaCdn = newHost != oldHost && isSafeExternalHost(next)
                    if (newHost != oldHost && !sameProvider && !publicMediaCdn) {
                        throw IllegalStateException("رفض تحويل المصدر إلى نطاق مختلف غير موثوق")
                    }
                    if (hop == 5) throw IllegalStateException("تجاوز المصدر عدد التحويلات المسموح")
                    previousHost = oldHost
                    current = next
                    return@repeat
                }
                val contentType = connection.contentType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
                val goFileBinaryDownload = contentType == "application/octet-stream" &&
                    isHost(current.host.lowercase(Locale.ROOT), "gofile.io") &&
                    current.path.contains("/download/", ignoreCase = true)
                val mediaResponse = isPublicMediaUrl(current) || goFileBinaryDownload ||
                    PlaybackSupport.isMediaResponse(contentType, current.host, previousHost)
                // Do not read video bytes into the bounded HTML parser (large MP4s
                // otherwise fail with "page exceeds size limit" before Media3 sees them).
                val stream = if (code in 200..299 && !mediaResponse) connection.inputStream
                    else if (code !in 200..299) connection.errorStream else null
                val body = if (stream == null) "" else stream.use { readLimited(it) }
                return HttpReply(code, body, current.toString(), contentType)
            } finally {
                connection.disconnect()
            }
        }
        throw IllegalStateException("تعذر إكمال تحويلات المصدر")
    }

    private fun readLimited(input: java.io.InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (output.size() + count > MAX_PAGE_BYTES) throw IllegalStateException("صفحة المصدر أكبر من الحد المسموح")
            output.write(buffer, 0, count)
        }
        return output.toString(StandardCharsets.UTF_8.name())
    }

    /** Decode common Dean Edwards P.A.C.K.E.R. blocks used by StreamWish/VidHide. */
    private fun unpackPackedScripts(html: String): String {
        val pattern = Regex(
            """(?s)eval\s*\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*[rd]\s*\)\s*\{.*?\}\s*\(\s*'((?:\\.|[^'])*)'\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*'((?:\\.|[^'])*)'\s*\.split\s*\(\s*'\|'\s*\)"""
        )
        val output = StringBuilder(html)
        for (match in pattern.findAll(html).take(8)) {
            val payload = decodeJsValue(match.groupValues[1])
            val radix = match.groupValues[2].toIntOrNull() ?: continue
            val count = (match.groupValues[3].toIntOrNull() ?: continue).coerceIn(0, 20_000)
            val dictionary = decodeJsValue(match.groupValues[4]).split('|')
            if (radix !in 2..62 || dictionary.isEmpty()) continue
            var unpacked = payload
            for (index in count - 1 downTo 0) {
                val word = dictionary.getOrNull(index).orEmpty()
                if (word.isEmpty()) continue
                val token = radixToken(index, radix)
                unpacked = unpacked.replace(Regex("\\b" + Pattern.quote(token) + "\\b"), word)
            }
            output.append('\n').append(unpacked)
        }
        return output.toString()
    }

    private fun radixToken(value: Int, radix: Int): String {
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        if (radix <= 36) return value.toString(radix)
        var number = value
        var result = ""
        do {
            result = alphabet[number % radix] + result
            number /= radix
        } while (number > 0)
        return result
    }

    private fun decodeJsValue(value: String): String = value
        .replace("\\\\/", "/")
        .replace("\\/", "/")
        .replace("\\u0026", "&")
        .replace("\\u003d", "=")
        .replace("\\u003a", ":")
        .replace("\\x2f", "/")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .trim()

    private fun qualityScore(name: String): Int {
        val match = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE).find(name)
        return match?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun safeHttps(value: String): URI {
        val uri = URI(value.trim())
        if (!uri.scheme.equals("https", true) || uri.host.isNullOrBlank() ||
            uri.userInfo != null || uri.host.equals("localhost", true)) {
            throw IllegalArgumentException("رابط HTTPS غير صالح")
        }
        return uri
    }

    private fun isSafeExternalHost(uri: URI): Boolean {
        if (!uri.scheme.equals("https", true) || uri.userInfo != null) return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (host.isBlank() || host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return false
        if (host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) {
            val octets = host.split('.').mapNotNull { it.toIntOrNull() }
            if (octets.size != 4 || octets.any { it !in 0..255 }) return false
            val a = octets[0]; val b = octets[1]
            if (a == 0 || a == 10 || a == 127 || (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) || (a == 192 && b == 168) || a >= 224) return false
        }
        return true
    }

    private fun isPublicMediaUrl(uri: URI): Boolean {
        val host = uri.host.lowercase(Locale.ROOT)
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") ||
            host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}""")) || host.contains(":") ||
            host == "0.0.0.0") return false
        val path = uri.path.lowercase(Locale.ROOT)
        return path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".webm")
    }

    private fun isStreamTapeHost(host: String): Boolean =
        Regex("""(^|\.)(streamtape\.(com|to|net|xyz|cc)|strtape\.cloud)$""", RegexOption.IGNORE_CASE).matches(host)

    private fun isStreamWishHost(host: String): Boolean =
        Regex("""(^|\.)(streamwish\.(fun|to|com|net|site|top|live|xyz|one)|swhoi\.com|swdyu\.com)$""", RegexOption.IGNORE_CASE).matches(host)

    private fun isVidHideHost(host: String): Boolean =
        Regex("""(^|\.)(vidhide(pro)?\.(com|net|site|to|me|org|tv)|vidhidehub\.com)$""", RegexOption.IGNORE_CASE).matches(host)

    private fun isFireStreamHost(host: String): Boolean =
        host == "firestream.to" || host.endsWith(".firestream.to")

    private fun isHost(host: String, domain: String): Boolean =
        host == domain || host.endsWith(".$domain")
}