package com.local.ttsreader.ingest

import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.util.zip.ZipFile
import org.jsoup.Jsoup
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

object EpubParser {

    private data class ManifestItem(
        val id: String,
        val path: String,
        val mediaType: String,
        val properties: Set<String>
    )

    private data class SpineItem(
        val idref: String,
        val isLinear: Boolean
    )

    private data class OpfPackage(
        val title: String?,
        val manifest: Map<String, ManifestItem>,
        val spine: List<SpineItem>,
        val tocId: String?
    )

    fun parse(file: File, fallbackTitle: String): ParsedDocument {
        ZipFile(file).use { zip ->
            val containerEntry = zip.getEntry("META-INF/container.xml")
                ?: throw ImportException("File EPUB không hợp lệ (thiếu container.xml).")
            val rawOpfPath = zip.getInputStream(containerEntry).use(::parseContainerOpfPath)
                ?: throw ImportException("File EPUB không hợp lệ (thiếu rootfile).")
            val opfPath = resolveZipPath("", rawOpfPath)
            val opfEntry = zip.getEntry(opfPath)
                ?: throw ImportException("File EPUB không hợp lệ (thiếu tệp OPF).")

            val opfDir = opfPath.substringBeforeLast('/', "")
            val opf = zip.getInputStream(opfEntry).use { parseOpf(it, opfDir) }

            val tocTitles = loadTocTitles(zip, opf)
            val hasLinear = opf.spine.any { it.isLinear }
            val orderedSpine = if (hasLinear) opf.spine.filter { it.isLinear } else opf.spine

            val chapters = mutableListOf<RawChapter>()
            for (spineItem in orderedSpine) {
                val item = opf.manifest[spineItem.idref] ?: continue
                if (!isHtmlItem(item)) continue
                val entry = zip.getEntry(item.path) ?: continue

                val doc = zip.getInputStream(entry).use { Jsoup.parse(it, "UTF-8", "") }
                val rawText = extractReadableBlocks(doc)
                if (rawText.isBlank()) continue

                val chapterTitle = tocTitles[item.path]
                    ?: doc.selectFirst("h1, h2, h3")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "Chương ${chapters.size + 1}"
                chapters.add(RawChapter(title = chapterTitle, rawText = rawText))
            }

            if (chapters.isEmpty()) {
                throw ImportException("Không trích xuất được nội dung từ file EPUB.")
            }

            val title = opf.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackTitle.trim().ifEmpty { "Tài liệu" }
            return ParsedDocument(title = title, chapters = chapters)
        }
    }

    private fun parseContainerOpfPath(input: InputStream): String? {
        val parser = newPullParser(input)
        var firstPath: String? = null
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "rootfile") {
                val fullPath = parser.getAttributeValue(null, "full-path")
                val mediaType = parser.getAttributeValue(null, "media-type")
                if (!fullPath.isNullOrBlank()) {
                    if (mediaType == "application/oebps-package+xml") return fullPath
                    if (firstPath == null) firstPath = fullPath
                }
            }
            parser.next()
        }
        return firstPath
    }

    private fun parseOpf(input: InputStream, opfDir: String): OpfPackage {
        val parser = newPullParser(input)
        var title: String? = null
        val manifest = linkedMapOf<String, ManifestItem>()
        val spine = mutableListOf<SpineItem>()
        var tocId: String? = null
        var inMetadata = false

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "metadata" -> inMetadata = true
                    "title" -> if (inMetadata && title == null) {
                        title = parser.nextText().trim().takeIf { it.isNotEmpty() }
                    }
                    "item" -> {
                        val id = parser.getAttributeValue(null, "id").orEmpty()
                        val href = parser.getAttributeValue(null, "href").orEmpty()
                        val mediaType = parser.getAttributeValue(null, "media-type").orEmpty()
                        val props = parser.getAttributeValue(null, "properties")
                            ?.split(Regex("\\s+"))
                            ?.filter { it.isNotEmpty() }
                            ?.toSet()
                            .orEmpty()
                        if (id.isNotEmpty() && href.isNotEmpty() && !isExternalUri(href)) {
                            manifest[id] = ManifestItem(
                                id = id,
                                path = resolveZipPath(opfDir, href),
                                mediaType = mediaType,
                                properties = props
                            )
                        }
                    }
                    "spine" -> tocId = parser.getAttributeValue(null, "toc")
                    "itemref" -> {
                        val idref = parser.getAttributeValue(null, "idref").orEmpty()
                        val linear = parser.getAttributeValue(null, "linear") != "no"
                        if (idref.isNotEmpty()) {
                            spine.add(SpineItem(idref = idref, isLinear = linear))
                        }
                    }
                }
                XmlPullParser.END_TAG -> if (parser.name == "metadata") {
                    inMetadata = false
                }
            }
            parser.next()
        }
        return OpfPackage(title = title, manifest = manifest, spine = spine, tocId = tocId)
    }

    private fun loadTocTitles(zip: ZipFile, opf: OpfPackage): Map<String, String> {
        val titles = linkedMapOf<String, String>()

        val navItem = opf.manifest.values.firstOrNull { "nav" in it.properties }
        if (navItem != null) {
            zip.getEntry(navItem.path)?.let { entry ->
                val navDir = navItem.path.substringBeforeLast('/', "")
                val doc = zip.getInputStream(entry).use { Jsoup.parse(it, "UTF-8", "") }
                val navEl = doc.selectFirst("nav[epub|type=toc], nav[role=doc-toc]")
                    ?: doc.selectFirst("nav")
                navEl?.select("a[href]")?.forEach { link ->
                    val href = link.attr("href")
                    val text = link.text().trim()
                    if (href.isNotEmpty() && text.isNotEmpty() && !isExternalUri(href)) {
                        val path = resolveZipPath(navDir, href)
                        if (path.isNotEmpty()) titles.putIfAbsent(path, text)
                    }
                }
            }
        }

        if (titles.isNotEmpty()) return titles

        val ncxItem = opf.tocId?.let { opf.manifest[it] }
            ?: opf.manifest.values.firstOrNull { it.mediaType == "application/x-dtbncx+xml" }
        if (ncxItem != null) {
            zip.getEntry(ncxItem.path)?.let { entry ->
                val ncxDir = ncxItem.path.substringBeforeLast('/', "")
                zip.getInputStream(entry).use { parseNcx(it, ncxDir, titles) }
            }
        }
        return titles
    }

    private fun parseNcx(input: InputStream, ncxDir: String, out: MutableMap<String, String>) {
        val parser = newPullParser(input)
        var inNavLabel = false
        var currentLabel: String? = null

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "navPoint" -> currentLabel = null
                    "navLabel" -> inNavLabel = true
                    "text" -> if (inNavLabel) {
                        currentLabel = parser.nextText().trim().takeIf { it.isNotEmpty() }
                    }
                    "content" -> {
                        val src = parser.getAttributeValue(null, "src").orEmpty()
                        val label = currentLabel
                        if (src.isNotEmpty() && !label.isNullOrEmpty() && !isExternalUri(src)) {
                            val path = resolveZipPath(ncxDir, src)
                            if (path.isNotEmpty()) out.putIfAbsent(path, label)
                        }
                    }
                }
                XmlPullParser.END_TAG -> if (parser.name == "navLabel") {
                    inNavLabel = false
                }
            }
            parser.next()
        }
    }

    private fun newPullParser(input: InputStream): XmlPullParser =
        XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = true
        }.newPullParser().apply {
            setInput(input, "UTF-8")
        }

    private fun isHtmlItem(item: ManifestItem): Boolean {
        val mt = item.mediaType.lowercase()
        val ext = item.path.substringAfterLast('.', "").lowercase()
        return mt.contains("html") || ext in setOf("xhtml", "html", "htm")
    }

    private fun isExternalUri(href: String): Boolean =
        href.contains("://") || href.startsWith("mailto:", ignoreCase = true)

    private fun resolveZipPath(baseDir: String, rawHref: String): String {
        val cleanHref = rawHref.substringBefore('#').substringBefore('?').trim()
        if (cleanHref.isEmpty()) return ""
        val decoded = runCatching {
            URLDecoder.decode(cleanHref.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(cleanHref)

        if (decoded.startsWith('/') || decoded.startsWith('\\')) {
            throw ImportException("Đường dẫn trong file EPUB không hợp lệ.")
        }

        val stack = ArrayDeque<String>()
        if (baseDir.isNotEmpty()) {
            baseDir.split('/').filter { it.isNotEmpty() && it != "." }.forEach(stack::addLast)
        }
        for (segment in decoded.replace('\\', '/').split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    if (stack.isEmpty()) {
                        throw ImportException("Đường dẫn trong file EPUB không hợp lệ.")
                    }
                    stack.removeLast()
                }
                else -> stack.addLast(segment)
            }
        }
        return stack.joinToString("/")
    }
}
