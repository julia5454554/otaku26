package eu.kanade.tachiyomi.extension.pt.tankouhentai

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.asJsoup
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.time.Duration.Companion.seconds

@Source
abstract class TankouHentai : KeiSource() {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient() = rateLimit(4, 1.seconds)

    private val chapterNumberRegex = Regex("""(\d+(?:[.,]\d+)?)""")
    private val thumbnailSizeRegex = Regex("""-\d+x\d+(?=\.(?:jpe?g|png|webp|gif))""", RegexOption.IGNORE_CASE)

    // ─── Listagens ───────────────────────────────────────────────────────

    private fun listUrl(path: String, page: Int): String {
        if (page <= 1) return "$baseUrl$path"
        return "$baseUrl${path.trimEnd('/')}/page/$page/"
    }

    override suspend fun getPopularManga(page: Int): MangasPage = parseListing(client.get(listUrl("/manga/", page)).asJsoup())

    override suspend fun getLatestUpdates(page: Int): MangasPage = parseListing(client.get(listUrl("/", page)).asJsoup())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val q = query.trim()
        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.let {
            genreSlugs.getOrNull(it.state)
        }

        if (q.isNotEmpty()) {
            val base = if (page <= 1) "$baseUrl/" else "$baseUrl/page/$page/"
            val url = base.toHttpUrl().newBuilder()
                .addQueryParameter("s", q)
                .addQueryParameter("post_type", "wp-manga")
                .build()
            return parseListing(client.get(url).asJsoup())
        }

        if (genre != null) {
            return parseListing(client.get(listUrl("/manga-genre/$genre/", page)).asJsoup())
        }

        return getPopularManga(page)
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(GenreFilter())

    private fun parseListing(document: Document): MangasPage {
        val mangas = document.select("div.page-item-detail, div.c-tabs-item__content")
            .mapNotNull { it.toSManga() }
            .distinctBy { it.url }

        val hasNext = document.selectFirst(
            "link[rel=next], a[rel=next][href], .nav-previous a[href], " +
                "a.next.page-numbers[href], .pagination a.next[href]",
        ) != null

        return MangasPage(mangas, hasNext)
    }

    private fun Element.toSManga(): SManga? {
        val link = selectFirst(".post-title a[href]")
            ?: selectFirst(".item-thumb a[href]")
            ?: selectFirst(".tab-thumb a[href]")
            ?: return null

        val href = link.absUrl("href").trim()
        if (!href.startsWith(baseUrl)) return null

        val path = href.removePrefix(baseUrl)
        val segments = path.trim('/').split('/')
        if (segments.size != 2 || segments[0] != "manga") return null

        val title = selectFirst(".post-title a")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: link.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null

        val img = selectFirst(".item-thumb img, .tab-thumb img, img")
        val thumb = img?.let {
            it.attr("data-src").trim().ifBlank { it.attr("src").trim() }
        }?.let { absoluteUrl(it) }?.let { upgradeThumbnail(it) }.orEmpty()

        return SManga.create().apply {
            this.title = title
            thumbnail_url = thumb
            url = path
        }
    }

    // ─── Detalhes e capítulos ────────────────────────────────────────────

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val segments = url.encodedPath.trim('/').split('/')
        if (segments.size < 2 || segments[0] != "manga") return null

        val mangaPath = "/manga/${segments[1]}/"
        return fetchMangaUpdate(
            SManga.create().apply { this.url = mangaPath },
            emptyList(),
            fetchDetails = true,
            fetchChapters = false,
        ).manga
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val pageUrl = getMangaUrl(manga)
        val document = client.get(pageUrl).asJsoup()
        val updated = parseDetails(document, manga.url)

        val chapterList = if (fetchChapters) {
            val chaptersUrl = "${pageUrl.trimEnd('/')}/ajax/chapters/?t=1"
            val chapterDocument = client.post(chaptersUrl, "".toRequestBody(null)).asJsoup()
            parseChapters(chapterDocument, manga.url)
        } else {
            emptyList()
        }

        return SMangaUpdate(updated, chapterList)
    }

    private fun parseDetails(document: Document, mangaUrl: String): SManga = SManga.create().apply {
        url = mangaUrl

        title = document.selectFirst(".post-title h1")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore(" - ")?.trim().orEmpty()

        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            .orEmpty()
            .ifBlank {
                document.selectFirst(".summary_image img")?.absUrl("src").orEmpty()
            }
            .let { upgradeThumbnail(it) }

        val genres = document.select("div.genres-content a")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
        val tags = document.select("div.tags-content a")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
        genre = (genres + tags).distinct().joinToString(", ")

        val statusText = document.select("div.post-content_item").firstOrNull { item ->
            item.selectFirst(".summary-heading")?.text()?.contains("Status", ignoreCase = true) == true
        }?.selectFirst(".summary-content")?.text()?.trim().orEmpty()

        status = when {
            statusText.contains("andamento", ignoreCase = true) ||
                statusText.contains("ongoing", ignoreCase = true) -> SManga.ONGOING

            statusText.contains("finaliz", ignoreCase = true) ||
                statusText.contains("completo", ignoreCase = true) ||
                statusText.contains("completed", ignoreCase = true) -> SManga.COMPLETED

            statusText.contains("hiato", ignoreCase = true) ||
                statusText.contains("pausa", ignoreCase = true) -> SManga.ONGOING

            statusText.contains("cancel", ignoreCase = true) -> SManga.CANCELLED

            else -> SManga.UNKNOWN
        }

        description = if (statusText.isNotBlank()) "Status: $statusText" else ""
    }

    private fun parseChapters(document: Document, mangaUrl: String): List<SChapter> {
        val mangaPrefix = "$baseUrl${mangaUrl.trimEnd('/')}/"

        return document.select("li.wp-manga-chapter a[href]")
            .mapNotNull { a ->
                val href = a.absUrl("href").trim()
                if (!href.startsWith(mangaPrefix)) return@mapNotNull null

                val name = a.text().trim().ifBlank { "Capítulo" }
                SChapter.create().apply {
                    this.name = name
                    url = href.removePrefix(baseUrl)
                    chapter_number = chapterNumberRegex.find(name)
                        ?.groupValues?.get(1)
                        ?.replace(',', '.')
                        ?.toFloatOrNull()
                        ?: -1f
                }
            }
            .distinctBy { it.url }
    }

    // ─── Páginas do capítulo ─────────────────────────────────────────────

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val pageUrl = getChapterUrl(chapter)
        val document = client.get(pageUrl).asJsoup()

        val selected = document.select("div.reading-content img.wp-manga-chapter-img")
        val nodes = if (selected.isEmpty()) document.select("div.reading-content img") else selected

        val images = nodes.mapNotNull { img ->
            val raw = img.attr("data-src").trim().ifBlank { img.attr("src").trim() }
            if (raw.isBlank()) return@mapNotNull null

            val url = absoluteUrl(raw)
            if (!url.contains("/wp-content/uploads/")) return@mapNotNull null
            url
        }

        return images.mapIndexed { i, imageUrl ->
            Page(i, url = pageUrl, imageUrl = imageUrl)
        }
    }

    // Cards da listagem servem miniaturas (ex.: -175x238.jpg); o original fica sem o sufixo.
    private fun upgradeThumbnail(url: String): String = thumbnailSizeRegex.replace(url, "")

    private fun absoluteUrl(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$baseUrl$trimmed"
            else -> "$baseUrl/$trimmed"
        }
    }

    override fun getMangaUrl(manga: SManga): String = absoluteUrl(manga.url)

    override fun getChapterUrl(chapter: SChapter): String = absoluteUrl(chapter.url)

    // ─── Requests de imagem ──────────────────────────────────────────────

    override fun imageRequest(page: Page): Request = Request.Builder()
        .url(page.imageUrl!!)
        .header("Referer", page.url)
        .header(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36",
        )
        .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
        .header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.8")
        .header("Sec-Fetch-Dest", "image")
        .header("Sec-Fetch-Mode", "no-cors")
        .header("Sec-Fetch-Site", "same-origin")
        .build()

    private class GenreFilter :
        Filter.Select<String>(
            "Gênero",
            arrayOf(
                "Todos",
                "Bissexual",
                "Furry",
                "Futanari",
                "Gay-Yaoi",
                "Harém",
                "Incesto",
                "Lésbicas-Yuri",
                "Lolicon",
                "Sexo a Três",
                "Shotacon",
                "Tentáculos",
                "Traição",
                "Travesti",
                "Vanilla",
                "Zoofilia",
            ),
        )

    companion object {
        private val genreSlugs = arrayOf(
            null,
            "bissexual",
            "furry",
            "futanari",
            "gay-yaoi",
            "harem",
            "incesto",
            "lesbicas-yuri",
            "lolicon",
            "sexo-a-tres",
            "shotacon",
            "tentaculos",
            "traicao",
            "travesti",
            "vanilla",
            "zoofilia",
        )
    }
}
