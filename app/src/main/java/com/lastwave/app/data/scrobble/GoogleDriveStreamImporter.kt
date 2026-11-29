package com.lastwave.app.data.scrobble

import android.util.Log
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup

private const val TAG = "GDriveStreamImport"
private const val BROWSER_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Mobile Safari/537.36"

/**
 * Streams Spotify Extended History or Google Takeout exports directly from Google Drive
 * over HTTPS into [ScrobbleImportExport] without writing the archive to local phone storage.
 */
@Singleton
class GoogleDriveStreamImporter @Inject constructor(
    okHttpClient: OkHttpClient,
) {
    private val baseClient = okHttpClient

    suspend fun streamAndParse(
        rawLinkOrId: String,
        onProgress: (String) -> Unit = {},
    ): ScrobbleImportExport.ImportResult = withContext(Dispatchers.IO) {
        val fileId = extractDriveFileId(rawLinkOrId)
            ?: throw IllegalArgumentException("That doesn't look like a Google Drive link or file ID.")

        val sessionCookies = mutableListOf<Cookie>()
        val cookieJar = object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                synchronized(sessionCookies) {
                    cookies.forEach { incoming ->
                        sessionCookies.removeAll { it.name == incoming.name && it.domain == incoming.domain }
                        sessionCookies.add(incoming)
                    }
                }
            }

            override fun loadForRequest(url: HttpUrl): List<Cookie> = synchronized(sessionCookies) {
                sessionCookies.filter { it.matches(url) }
            }
        }

        val streamClient = baseClient.newBuilder()
            .cookieJar(cookieJar)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()

        onProgress("Connecting to Google Drive…")
        val primaryUrl = "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"
        var response = streamClient.newCall(buildGet(primaryUrl)).execute()

        try {
            // If Drive returned an HTML virus-scan warning or login gate, resolve confirmation form.
            if (isHtmlResponse(response)) {
                val html = response.body?.string().orEmpty()
                val finalUrl = response.request.url.toString()
                response.close()

                if (isLoginGate(finalUrl, html)) {
                    throw IOException(
                        "This Google Drive file is private. Either set sharing to \"Anyone with the link\" " +
                            "or tap \"Pick from Google Drive\" to stream directly from your signed-in Drive account.",
                    )
                }

                val confirmedUrl = buildConfirmedDownloadUrl(html, fileId)
                    ?: "https://drive.google.com/uc?export=download&confirm=t&id=$fileId"
                onProgress("Confirming large Drive archive stream…")
                response = streamClient.newCall(buildGet(confirmedUrl)).execute()

                if (isHtmlResponse(response)) {
                    val secondHtml = response.body?.string().orEmpty()
                    val secondUrl = response.request.url.toString()
                    response.close()
                    if (isLoginGate(secondUrl, secondHtml)) {
                        throw IOException(
                            "Google Drive requires sign-in for this file. Use \"Pick from Google Drive\" " +
                                "or make the link accessible to \"Anyone with the link\".",
                        )
                    }
                    // Could actually be a Google Takeout HTML file! Parse it directly if it looks like MyActivity/Watch history.
                    if (secondHtml.contains("Watched", ignoreCase = true) ||
                        secondHtml.contains("YouTube", ignoreCase = true) ||
                        secondHtml.contains("content-cell", ignoreCase = true)
                    ) {
                        return@withContext ScrobbleImportExport.importFromText(secondHtml)
                    }
                    throw IOException("Google Drive did not return a downloadable archive. Check link sharing permissions.")
                }
            }

            if (!response.isSuccessful) {
                throw IOException("Google Drive returned HTTP ${response.code}. Check that the file is shared.")
            }

            val body = response.body ?: throw IOException("Empty response from Google Drive")
            val contentLength = body.contentLength()
            val fileName = parseContentDispositionFileName(response.header("Content-Disposition"))
                ?: "google-drive-export.zip"
            Log.i(TAG, "Streaming Google Drive file '$fileName' (${contentLength} bytes) directly with zero local download")

            val counting = ProgressCountingInputStream(
                delegate = body.byteStream(),
                totalBytes = contentLength,
                onBytes = { readBytes, total ->
                    val readMb = readBytes / (1024.0 * 1024.0)
                    val msg = if (total > 0L) {
                        val totalMb = total / (1024.0 * 1024.0)
                        val pct = ((readBytes * 100L) / total).coerceIn(0L, 100L)
                        String.format(java.util.Locale.US, "Streaming from Drive: %.1f / %.1f MB (%d%%)…", readMb, totalMb, pct)
                    } else {
                        String.format(java.util.Locale.US, "Streaming from Drive: %.1f MB…", readMb)
                    }
                    onProgress(msg)
                },
            )
            counting.use { input ->
                ScrobbleImportExport.importFromStream(
                    input = input,
                    fileNameHint = fileName,
                    onProgress = onProgress,
                )
            }
        } finally {
            runCatching { response.close() }
        }
    }

    private fun buildGet(url: String): Request = Request.Builder()
        .url(url)
        .header("User-Agent", BROWSER_UA)
        .header("Accept", "*/*")
        .get()
        .build()

    private fun isHtmlResponse(response: okhttp3.Response): Boolean {
        val ct = response.header("Content-Type").orEmpty().lowercase()
        val disp = response.header("Content-Disposition").orEmpty().lowercase()
        if (disp.contains("attachment") && !ct.startsWith("text/html")) return false
        return ct.startsWith("text/html")
    }

    private fun isLoginGate(url: String, html: String): Boolean {
        val lowerUrl = url.lowercase()
        if (lowerUrl.contains("accounts.google.com") || lowerUrl.contains("servicelogin")) return true
        val lowerHtml = html.lowercase()
        return lowerHtml.contains("accounts.google.com/servicelogin") ||
            (lowerHtml.contains("you need access") && lowerHtml.contains("request access"))
    }

    private class ProgressCountingInputStream(
        delegate: InputStream,
        private val totalBytes: Long,
        private val onBytes: (Long, Long) -> Unit,
    ) : FilterInputStream(delegate) {
        private var readBytes = 0L
        private var lastReportedBytes = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) advance(1L)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) advance(n.toLong())
            return n
        }

        private fun advance(delta: Long) {
            readBytes += delta
            if (readBytes - lastReportedBytes >= 256L * 1024L) {
                lastReportedBytes = readBytes
                onBytes(readBytes, totalBytes)
            }
        }
    }

    companion object {
        private val FILE_D_REGEX = Regex("""/file/d/([A-Za-z0-9_-]{15,})""")
        private val ID_QUERY_REGEX = Regex("""[?&]id=([A-Za-z0-9_-]{15,})""")
        private val BARE_ID_REGEX = Regex("""^[A-Za-z0-9_-]{20,80}$""")
        private val FILENAME_STAR_REGEX = Regex("""filename\*\s*=\s*UTF-8''([^;\r\n]+)""", RegexOption.IGNORE_CASE)
        private val FILENAME_REGEX = Regex("""filename\s*=\s*"?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE)

        fun isGoogleDriveUrl(raw: String?): Boolean {
            if (raw.isNullOrBlank()) return false
            val lower = raw.lowercase()
            return lower.contains("drive.google.com") || lower.contains("drive.usercontent.google.com")
        }

        fun extractDriveFileId(rawInput: String): String? {
            val trimmed = rawInput.trim()
            if (trimmed.isBlank()) return null
            FILE_D_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
            ID_QUERY_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
            if (BARE_ID_REGEX.matches(trimmed)) return trimmed
            return null
        }

        internal fun buildConfirmedDownloadUrl(html: String, fallbackFileId: String): String? {
            val doc = runCatching { Jsoup.parse(html) }.getOrNull() ?: return null
            val form = doc.selectFirst("form#download-form")
                ?: doc.selectFirst("form[action*=download]")
                ?: doc.selectFirst("form[action*=uc]")
            if (form != null) {
                val action = form.attr("action").takeIf { it.isNotBlank() }
                    ?: "https://drive.usercontent.google.com/download"
                val params = linkedMapOf<String, String>()
                form.select("input[name]").forEach { input ->
                    val name = input.attr("name")
                    val value = input.attr("value")
                    if (name.isNotBlank()) params[name] = value
                }
                if (!params.containsKey("id")) params["id"] = fallbackFileId
                if (!params.containsKey("confirm")) params["confirm"] = "t"
                val query = params.entries.joinToString("&") { (k, v) ->
                    "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
                }
                val sep = if (action.contains("?")) "&" else "?"
                return "$action$sep$query"
            }
            val confirmToken = Regex("""confirm=([0-9A-Za-z_-]+)""").find(html)?.groupValues?.getOrNull(1)
            val uuid = Regex("""uuid=([0-9A-Za-z_-]+)""").find(html)?.groupValues?.getOrNull(1)
            if (confirmToken != null || uuid != null) {
                val sb = StringBuilder("https://drive.usercontent.google.com/download?id=$fallbackFileId&export=download")
                sb.append("&confirm=").append(confirmToken ?: "t")
                if (!uuid.isNullOrBlank()) sb.append("&uuid=").append(uuid)
                return sb.toString()
            }
            return null
        }

        internal fun parseContentDispositionFileName(header: String?): String? {
            if (header.isNullOrBlank()) return null
            FILENAME_STAR_REGEX.find(header)?.groupValues?.getOrNull(1)?.let { encoded ->
                return runCatching { java.net.URLDecoder.decode(encoded.trim(), "UTF-8") }.getOrNull()
            }
            return FILENAME_REGEX.find(header)?.groupValues?.getOrNull(1)?.trim()
        }
    }
}
