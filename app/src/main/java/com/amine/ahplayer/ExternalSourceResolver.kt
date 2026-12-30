package com.amine.ahplayer

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.regex.Pattern

/** Resolves the external hosts used by the AnimeHub server list. */
internal object ExternalSourceResolver {
    data class Result(val url: String, val headers: Map<String, String> = emptyMap())

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    private const val GOFILE_WEBSITE_TOKEN = "4fd6sg89d7s6"
    private const val GOFILE_TOKEN_TTL_MS = 45 * 60 * 1000L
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
        val streamTapePage = isStreamTapeHost(host) && uri.path.matches(Regex("^/(?:e|v|f)/[A-Za-z0-9_-]+/?$"))
        return goFileSharePage || streamTapePage || isStreamWishHost(host) || isVidHideHost(host)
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
            mediaType in setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "application/dash+xml")
        val leftProvider = !isStreamTapeHost(finalHost)
        // A 200 response from /get_video on streamtape.com can still be an HTML
        // challenge/error page. Never hand that provider page to Media3 as a file.
        if (!isMediaType && !leftProvider) {
            throw IllegalStateException("Streamtape لم يُحوّل طلب get_video إلى ملف فيديو (Content-Type: ${mediaType.ifBlank { "unknown" }})")
        }
        return Result(
            finalUri.toString(),
            mapOf("User-Agent" to USER_AGENT, "Referer" to safeReferer)
        )
    }

    fun requiresBrowser(input: String): Boolean {
        val uri = runCatching { URI(input) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        val goFileSharePage = isHost(host, "gofile.io") &&
            uri.path.matches(Regex("^/d/[A-Za-z0-9_-]+/?$"))
        // Public GoFile shares use the normal browser preview flow.
        // The /contents listing API is Premium-only; a guest token cannot access it.
        // FireStream exposes signed media only after its player scripts run.
        return goFileSharePage || isStreamWishHost(host) || isVidHideHost(host) ||
            isFireStreamHost(host)
    }

    fun resolve(input: String, context: Context? = null): Result {
        val uri = safeHttps(input)
        val host = uri.host.lowercase(Locale.ROOT)
        return when {
            host == "gofile.io" && uri.path.matches(Regex("^/d/[A-Za-z0-9_-]+/?$")) -> resolveGoFile(uri, context)
            isStreamTapeHost(host) && uri.path.equals("/get_video", ignoreCase = true) ->
                resolveStreamTapeMedia(uri.toString(), "https://$host/")
            isStreamTapeHost(host) -> resolveStreamTape(uri)
            isStreamWishHost(host) || isVidHideHost(host) -> resolveStreamPage(uri)
            else -> Result(uri.toString())
        }
    }

    private fun resolveGoFile(page: URI, context: Context?): Result {
        if (!isHost(page.host.lowercase(Locale.ROOT), "gofile.io") ||
            !page.path.matches(Regex("^/d/[A-Za-z0-9_-]+/?$"))) {
            throw IllegalArgumentException("رابط GoFile غير صالح")
        }
        val contentId = page.path.trimEnd('/').substringAfterLast('/')
        // Reuse the account token instead of creating a new GoFile account on every play.
        // Refresh once when GoFile invalidates an expired token.
        var token = getGoFileToken(context)
        var headers = goFileHeaders(token)
        var content = request(
            "https://api.gofile.io/contents/" + contentId + "?wt=" + GOFILE_WEBSITE_TOKEN,
            "GET",
            headers
        )
        if (content.code == 401 || content.code == 403) {
            token = getGoFileToken(context, forceRefresh = true)
            headers = goFileHeaders(token)
            content = request(
                "https://api.gofile.io/contents/" + contentId + "?wt=" + GOFILE_WEBSITE_TOKEN,
                "GET",
                headers
            )
        }
        if (content.code !in 200..299) throw IllegalStateException("تعذر قراءة ملفات GoFile (HTTP " + content.code + ")")
        val data = JSONObject(content.body).optJSONObject("data")
            ?: throw IllegalStateException("استجابة GoFile لا تحتوي بيانات الملف")
        val files = ArrayList<Pair<String, String>>()
        collectGoFileLinks(data.optJSONObject("children"), files, 0)
        if (files.isEmpty()) throw IllegalStateException("لم يُعثر على فيديو داخل مجلد GoFile")
        val selected = files.maxByOrNull { qualityScore(it.first) }!!
        return Result(
            selected.second,
            mapOf(
                "Cookie" to "accountToken=$token",
                "Authorization" to "Bearer $token",
                "Referer" to "https://gofile.io/",
                "User-Agent" to USER_AGENT
            )
        )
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
            val account = request(
                "https://api.gofile.io/accounts",
                "POST",
                mapOf("X-Website-Token" to GOFILE_WEBSITE_TOKEN, "Accept" to "application/json")
            )
            if (account.code !in 200..299) {
                throw IllegalStateException("تعذر إنشاء جلسة GoFile (HTTP " + account.code + ")")
            }
            val token = JSONObject(account.body).optJSONObject("data")?.optString("token").orEmpty()
            if (token.isBlank()) throw IllegalStateException("لم يُرجع GoFile رمز جلسة صالحاً")
            val expiresAt = System.currentTimeMillis() + GOFILE_TOKEN_TTL_MS
            cachedGoFileToken = token
            goFileTokenExpiresAt = expiresAt
            prefs?.edit()?.putString("account_token", token)?.putLong("expires_at", expiresAt)?.apply()
            token
        }
    }

    private fun goFileHeaders(token: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer $token",
        "X-Website-Token" to GOFILE_WEBSITE_TOKEN,
        "User-Agent" to USER_AGENT
    )

    private fun collectGoFileLinks(children: JSONObject?, out: MutableList<Pair<String, String>>, depth: Int) {
        if (children == null || depth > 3) return
        val keys = children.keys()
        while (keys.hasNext()) {
            val item = children.optJSONObject(keys.next()) ?: continue
            val name = item.optString("name")
            val link = item.optString("link")
            val lower = name.lowercase(Locale.ROOT)
            if (link.startsWith("https://") &&
                lower.matches(Regex(".*\\.(mp4|mkv|webm|m4v|mov|avi)$")) &&
                !lower.endsWith(".zip") && !lower.endsWith(".rar") && !lower.endsWith(".7z")) {
                out.add(name to link)
            }
            collectGoFileLinks(item.optJSONObject("children"), out, depth + 1)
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
        if (mediaResponse.finalUrl == mediaUrl && !mediaResponse.contentType.startsWith("video/") &&
            !mediaResponse.contentType.contains("octet-stream")) {
            throw IllegalStateException("لم يحوّل Streamtape رابط الفيديو إلى ملف قابل للتشغيل")
        }
        return Result(
            mediaResponse.finalUrl,
            mapOf("User-Agent" to USER_AGENT, "Referer" to embedUrl)
        )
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

    private fun request(url: String, method: String, headers: Map<String, String>): HttpReply {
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
                val mediaResponse = isPublicMediaUrl(current) ||
                    contentType.startsWith("video/") ||
                    contentType in setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "application/dash+xml")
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
