package eu.kanade.tachiyomi.extension.pt.hq18

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.serialization.json.JsonElement
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import java.net.URLEncoder
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Hq18 : KeiSource() {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient() = rateLimit(5, 1.seconds)

    // ========== LISTAGEM ==========

    override suspend fun getPopularManga(page: Int): MangasPage = fetchListing(page, "mais-lidos", emptyList())

    override suspend fun getLatestUpdates(page: Int): MangasPage = fetchListing(page, "recentes", emptyList())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val order = filters.firstInstanceOrNull<OrderFilter>()?.selected().orEmpty()
        val genres = filters.firstInstanceOrNull<GenreFilter>()?.checked().orEmpty()

        val url = buildString {
            append(baseUrl).append("/index.php?page=").append(page)
            if (order.isNotBlank()) append("&order=").append(order)
            if (query.isNotBlank()) append("&q=").append(URLEncoder.encode(query, "UTF-8"))
            if (genres.isNotEmpty()) {
                genres.first().let { append("&genre=").append(it.replace(" ", "+")) }
            }
        }
        val doc = client.get(url).asJsoup()
        return parseMangaList(doc)
    }

    private suspend fun fetchListing(page: Int, order: String, genres: List<String>): MangasPage {
        val url = buildString {
            append(baseUrl).append("/index.php?page=").append(page)
            if (order.isNotBlank()) append("&order=").append(order)
            if (genres.isNotEmpty()) {
                genres.first().let { append("&genre=").append(it.replace(" ", "+")) }
            }
        }
        val doc = client.get(url).asJsoup()
        return parseMangaList(doc)
    }

    private fun parseMangaList(doc: Document): MangasPage {
        val mangas = doc.select("div.manga-card").mapNotNull { card ->
            val onclick = card.attr("onclick")
            val href = Regex("""window\.location\.href='([^']+)'""").find(onclick)
                ?.groupValues?.get(1)
                ?: card.selectFirst("a[href^=/manga/]")?.attr("href")
                ?: return@mapNotNull null

            if (href.isBlank() || !href.startsWith("/manga/")) return@mapNotNull null

            val img = card.selectFirst("img.card-cover") ?: return@mapNotNull null
            val imgSrc = img.attr("src")
            if (imgSrc.startsWith("/GIFs/")) return@mapNotNull null

            val title = img.attr("alt").trim().ifBlank {
                card.selectFirst(".card-title")?.text()?.trim() ?: ""
            }
            if (title.isBlank()) return@mapNotNull null

            SManga.create().apply {
                this.url = href.removePrefix(baseUrl)
                this.title = title
                this.thumbnail_url = when {
                    imgSrc.startsWith("http") -> imgSrc
                    else -> "$baseUrl$imgSrc"
                }
            }
        }.distinctBy { it.url }

        val hasNext = mangas.size >= 20
        return MangasPage(mangas, hasNextPage = hasNext)
    }

    // ========== DETALHE / CAPÍTULOS ==========

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val url = getMangaUrl(manga)
        val doc = client.get(url.toString()).asJsoup()

        val ogTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")
        val titleText = ogTitle
            ?.substringBefore(" - ")
            ?.substringBefore(" | ")
            ?.trim()
            ?.ifBlank { doc.title().substringBefore(" - ").trim() }
            ?: doc.title().substringBefore(" - ").trim()

        val statusText = doc.selectFirst("#details-status")?.text().orEmpty()
        val statusValue = when {
            statusText.contains("Completo", true) -> SManga.COMPLETED
            statusText.contains("lançamento", true) -> SManga.ONGOING
            else -> SManga.UNKNOWN
        }

        val genreText = doc.select("a[href*=genre]").map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(", ")

        val updated = SManga.create().apply {
            this.url = manga.url
            this.title = titleText
            this.thumbnail_url = doc.selectFirst("meta[property=og:image]")?.attr("content")
            this.description = doc.selectFirst("meta[name=description]")?.attr("content")
            this.genre = genreText.ifBlank { null }
            this.status = statusValue
            this.update_strategy = UpdateStrategy.ALWAYS_UPDATE
        }

        val chapList = doc.select("a.chapter-card[href^=/read/]").map { a ->
            val chapUrl = a.attr("href").removePrefix(baseUrl)
            val chapName = a.selectFirst(".chapter-card-number")?.text()?.trim()
                ?: a.attr("data-chapter-number").trim()
            SChapter.create().apply {
                this.url = chapUrl
                this.name = chapName
                this.date_upload = 0L
            }
        }.distinctBy { it.url }.reversed()

        return SMangaUpdate(updated, chapList)
    }

    // ========== LEITOR / PÁGINAS ==========

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        pageListCache[chapter.url]?.let { return it }

        val url = getChapterUrl(chapter)
        val doc = client.get(url.toString()).asJsoup()

        val container = doc.selectFirst("#cascade-pages-container")
            ?: doc.selectFirst("[data-pages-json]")
            ?: return emptyList()

        var raw = container.attr("data-pages-json")
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace("&#039;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("\\/", "/")

        val paths: List<String> = raw
            .split("\"")
            .filter { it.contains("/uploads/") && it.contains(".webp") }
            .map { it.trim() }
            .filter { it.isNotBlank() }

        if (paths.isEmpty()) return emptyList()

        val pages = paths.map { path ->
            when {
                path.startsWith("http") -> path
                path.startsWith("//") -> "https:$path"
                else -> "$baseUrl$path"
            }
        }.toMutableList()

        val lastPath = paths.last()
        val lastNum = Regex("""(\d+)_opti""").find(lastPath)
            ?.groupValues?.get(1)?.toIntOrNull()
            ?: return buildPages(pages, url.toString())

        val capBase = lastPath.substringBeforeLast("/") + "/"
        val ref = url.toString()

        suspend fun exists(n: Int): Boolean = try {
            val req = Request.Builder()
                .url("${baseUrl}${capBase}${"%02d".format(n)}_opti.webp")
                .header("Referer", ref)
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }

        try {
            var low = lastNum
            var high = lastNum + 1
            var step = 10
            while (high <= 200 && exists(high)) {
                low = high
                high += step
                step *= 2
                if (step > 80) step = 80
            }

            var lo = low
            var hi = minOf(high, 200)
            while (lo + 1 < hi) {
                val mid = (lo + hi) / 2
                if (exists(mid)) lo = mid else hi = mid
            }
            val total = lo

            for (i in (lastNum + 1)..total) {
                pages.add("${baseUrl}${capBase}${"%02d".format(i)}_opti.webp")
            }
        } catch (_: Exception) {
            // fallback
        }

        val result = buildPages(pages, url.toString())
        pageListCache[chapter.url] = result
        return result
    }

    private fun buildPages(urls: List<String>, ref: String): List<Page> = urls.mapIndexed { i, u -> Page(i, ref, u) }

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

    // ========== FILTROS (KeiSource 1.6 — padrão novo) ==========

    override val supportsFilterFetching get() = true

    override suspend fun fetchFilterData(): JsonElement = FilterData(
        order = DEFAULT_ORDER,
        genres = DEFAULT_GENRES,
    ).toJsonElement()

    override fun getFilterList(data: JsonElement?): FilterList {
        val parsed = data?.let { runCatching { it.parseAs<FilterData>() }.getOrNull() }

        return FilterList(
            buildList<Filter<*>> {
                add(OrderFilter(parsed?.order?.takeIf { it.isNotEmpty() } ?: DEFAULT_ORDER))
                parsed?.genres?.takeIf { it.isNotEmpty() }?.let { add(GenreFilter(it)) }
            },
        )
    }

    companion object {
        private val pageListCache = mutableMapOf<String, List<Page>>()

        private val DEFAULT_ORDER = listOf(
            FilterOption("Mais lidos", "mais-lidos"),
            FilterOption("Recentes", "recentes"),
        )

        private val DEFAULT_GENRES = listOf(
            FilterOption("Anime", "Anime"),
            FilterOption("Ben 10", "Ben 10"),
            FilterOption("Cartoon", "Cartoon"),
            FilterOption("Censurado", "Censurado"),
            FilterOption("Chaves", "Chaves"),
            FilterOption("Colegial", "Colegial"),
            FilterOption("Colorido", "Colorido"),
            FilterOption("Comic", "Comic"),
            FilterOption("Contos", "Contos"),
            FilterOption("Death Note", "Death Note"),
            FilterOption("Doujinshi", "Doujinshi"),
            FilterOption("Dragon ball", "Dragon ball"),
            FilterOption("Drama", "Drama"),
            FilterOption("Fairy Tail", "Fairy Tail"),
            FilterOption("Familia Adams", "Familia Adams"),
            FilterOption("Hentai", "Hentai"),
            FilterOption("Hentai VIP", "Hentai VIP"),
            FilterOption("HQ Hentai", "hq hentai"),
            FilterOption("Incesto", "incesto"),
            FilterOption("Inteligência Artificial", "Inteligência Artificial"),
            FilterOption("Jujutsu Kaisen", "Jujutsu Kaisen"),
            FilterOption("Legend of Zelda", "Legend of Zelda"),
            FilterOption("Lésbica", "Lésbica"),
            FilterOption("Manga", "Manga"),
            FilterOption("Mangá Hentai", "Mangá Hentai"),
            FilterOption("Mangás", "Mangás"),
            FilterOption("Manhwa", "Manhwa"),
            FilterOption("Milf", "Milf"),
            FilterOption("Milftoon", "Milftoon"),
            FilterOption("Moana", "Moana"),
            FilterOption("Naruto", "Naruto"),
            FilterOption("One Piece", "one piece"),
            FilterOption("Original", "Original"),
            FilterOption("Pokemon", "Pokemon"),
            FilterOption("Série", "Serie"),
        )
    }
}
