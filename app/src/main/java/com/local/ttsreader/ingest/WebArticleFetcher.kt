package com.local.ttsreader.ingest

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.dankito.readability4j.Readability4J
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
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
                response.body?.string().orEmpty()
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

    private companion object {
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        const val JS_OR_LOGIN_ERROR =
            "Trang này cần JavaScript hoặc đăng nhập; bạn có thể bôi đen chữ rồi chọn 'Đọc ngay' hoặc copy dán vào app."
    }
}
