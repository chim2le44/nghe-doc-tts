package com.local.ttsreader.ingest

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.dankito.readability4j.Readability4J
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.jsoup.Jsoup

class WebArticleFetcher(private val client: OkHttpClient) {

    suspend fun fetch(url: String): ParsedDocument {
        val httpUrl = url.trim().toHttpUrlOrNull()
            ?.takeIf { it.scheme == "http" || it.scheme == "https" }
            ?: throw ImportException("URL không hợp lệ. Vui lòng nhập đường dẫn http:// hoặc https://.")

        return withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(httpUrl)
                .header("User-Agent", BROWSER_USER_AGENT)
                .get()
                .build()

            val html = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw ImportException("Không thể tải trang web (mã lỗi ${response.code}).")
                }
                val contentType = response.header("Content-Type")?.lowercase()
                if (!contentType.isNullOrBlank() &&
                    !contentType.contains("text/") &&
                    !contentType.contains("html") &&
                    !contentType.contains("xml") &&
                    !contentType.contains("xhtml")
                ) {
                    throw ImportException("Đường dẫn này không phải trang văn bản/HTML.")
                }
                val body = response.body ?: return@use ""
                readBoundedString(body)
            }

            if (html.isBlank()) {
                throw ImportException(JS_OR_LOGIN_ERROR)
            }

            val rawDoc = Jsoup.parse(html)
            rawDoc.select("script, style, noscript, template").remove()
            if (rawDoc.body()?.text()?.any(Char::isLetterOrDigit) != true) {
                throw ImportException(JS_OR_LOGIN_ERROR)
            }

            val article = Readability4J(httpUrl.toString(), html).parse()
            val contentHtml = article.content?.takeIf { it.isNotBlank() }
            val contentDoc = contentHtml?.let { Jsoup.parse(it) }
            val extracted = contentDoc?.let(::extractReadableBlocks).orEmpty()
            val title = article.title?.trim()?.takeIf { it.isNotEmpty() } ?: httpUrl.host

            val onlyEchoedTitle = contentDoc != null &&
                extracted == article.title?.trim() &&
                contentDoc.select("p, li, blockquote").isEmpty()

            if (!extracted.any(Char::isLetterOrDigit) || onlyEchoedTitle) {
                throw ImportException(JS_OR_LOGIN_ERROR)
            }

            ParsedDocument(
                title = title,
                chapters = listOf(RawChapter(title = title, rawText = extracted))
            )
        }
    }

    private fun readBoundedString(body: ResponseBody): String {
        val declaredLen = body.contentLength()
        if (declaredLen > MAX_HTML_BYTES) {
            throw ImportException("Trang web quá lớn (vượt quá 5 MB).")
        }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > MAX_HTML_BYTES) {
                    throw ImportException("Trang web quá lớn (vượt quá 5 MB).")
                }
                out.write(buf, 0, read)
            }
        }
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        return out.toString(charset.name())
    }

    private companion object {
        const val MAX_HTML_BYTES = 5L * 1024L * 1024L
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        const val JS_OR_LOGIN_ERROR =
            "Trang này cần JavaScript hoặc đăng nhập; bạn có thể bôi đen chữ rồi chọn 'Đọc ngay' hoặc copy dán vào app."
    }
}
