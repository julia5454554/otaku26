package eu.kanade.tachiyomi.extension.pt.nyakohentai

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.asJsoup
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class NyakoHentai : KeiSource() {

    override val supportsLatest = true

    // Rate limit so nas paginas HTML; capas em /wp-content/uploads/ e paginas no CDN ficam livres.
    override fun OkHttpClient.Builder.configureClient() = rateLimit(4, 1.seconds) {
        !it.host.endsWith("cdn.nyakohentai.com") && !it.encodedPath.startsWith("/wp-content/")
    }

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ENGLISH)

    private val resizedImageRegex = Regex(
        "-\\d+x\\d+(?=\\.(?:webp|jpe?g|png|gif)(?:\\?|$))",
        RegexOption.IGNORE_CASE,
    )

    private val chaptersJsonRegex = Regex(
        "<script[^>]*data-doujin-chapters-json[^>]*>([\\s\\S]*?)</script>",
    )

    private fun isContentUrl(href: String): Boolean {
        val host = href.substringAfter("://", "").substringBefore("/").substringBefore("?").lowercase()
        if (host != "nyakohentai.com" && host != "www.nyakohentai.com") return false
        val path = href.substringAfter("://", "").substringAfter("/", "")
            .substringBefore("?").substringBefore("#").trim('/')
        val segments = path.split("/").filter { it.isNotEmpty() }
        return segments.size >= 2 && segments[0].equals("manga", ignoreCase = true)
    }

    private fun normalizeImageUrl(raw: String): String = raw.trim().replace(resizedImageRegex, "")

    private fun relativeUrl(href: String): String {
        val normalized = href.replaceFirst("https://www.nyakohentai.com", baseUrl)
        return normalized.removePrefix(baseUrl).ifBlank { "/" }
    }

    private fun metaContent(document: Document, selector: String): String = document.selectFirst(selector)?.attr("content")?.trim().orEmpty()

    private fun Element.bestImageUrl(): String {
        val srcset = attr("srcset").ifBlank { attr("data-lazy-srcset") }
        val fromSrcset = srcset.split(",").mapNotNull { entry ->
            val parts = entry.trim().split(Regex("\\s+"))
            val candidate = parts.firstOrNull().orEmpty()
            val width = parts.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: 0
            candidate.takeIf { it.isNotEmpty() && !it.startsWith("data:") }?.let { it to width }
        }.maxByOrNull { it.second }?.first

        val raw = fromSrcset
            ?: absUrl("data-lazy-src").ifBlank { absUrl("data-src") }.ifBlank { absUrl("src") }
        if (raw.isBlank() || raw.startsWith("data:")) return ""
        val resolved = if (raw.startsWith("http")) raw else "$baseUrl/${raw.trimStart('/')}"
        return normalizeImageUrl(resolved)
    }

    private fun extractTitle(document: Document): String {
        document.selectFirst("h1#doujin-work-title")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }

        val og = metaContent(document, "meta[property=og:title]")
        if (og.isNotEmpty()) return og.substringBefore(" — ").substringBefore(" - ").trim()
        return document.title().substringBefore(" — ").substringBefore(" - ").trim()
    }

    private fun factValues(document: Document, label: String): List<String> {
        val dl = document.selectFirst("dl.doujin-work-summary__facts") ?: return emptyList()
        val dt = dl.select("dt").firstOrNull { it.text().trim().equals(label, ignoreCase = true) }
            ?: return emptyList()
        val dd = dt.nextElementSibling() ?: return emptyList()
        val links = dd.select("a").map { it.text().trim() }.filter { it.isNotEmpty() }
        return links.ifEmpty { listOf(dd.text().trim()).filter { it.isNotEmpty() } }
    }

    private fun parseDate(document: Document): Long {
        val raw = metaContent(document, "meta[property=article:published_time]").ifBlank {
            Regex("\"datePublished\"\\s*:\\s*\"([^\"]+)\"")
                .find(document.outerHtml())
                ?.groupValues
                ?.get(1)
                .orEmpty()
        }
        if (raw.isBlank()) return 0L
        return runCatching { dateFormat.parse(raw.take(19))?.time }.getOrNull() ?: 0L
    }

    // --- Listagem ---

    private fun Element.toSManga(): SManga? {
        val a = selectFirst("a.doujin-work__link[href]")
            ?: select("a[href]").firstOrNull { it.selectFirst("img") != null }
            ?: return null
        val href = a.absUrl("href")
        if (href.isBlank() || !isContentUrl(href)) return null

        val title = selectFirst(".doujin-work__title")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: a.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null

        val thumb = selectFirst(".doujin-work__cover img")?.bestImageUrl()?.takeIf { it.isNotBlank() }
            ?: selectFirst("img")?.bestImageUrl().orEmpty()

        return SManga.create().apply {
            this.title = title
            this.thumbnail_url = thumb
            this.url = relativeUrl(href)
        }
    }

    private fun hasNextPage(document: Document, page: Int): Boolean {
        val next = page + 1
        val paginaRegex = Regex("(?:\\?|&)pagina=(\\d+)")
        return document.select("a[href]").any { a ->
            val href = a.absUrl("href")
            paginaRegex.find(href)?.groupValues?.get(1)?.toIntOrNull() == next ||
                href.contains("/page/$next/")
        }
    }

    private fun parseWorkElements(elements: List<Element>): List<SManga> = elements.mapNotNull { it.toSManga() }.distinctBy { it.url }

    // Aba Popular/Navegar: widget "Populares do dia" da home (conteudo diferente de Recentes).
    override suspend fun getPopularManga(page: Int): MangasPage {
        if (page > 1) return MangasPage(emptyList(), false)
        val document = client.get("$baseUrl/").asJsoup()
        val mangas = parseWorkElements(document.select("section.doujin-popular article.doujin-work"))
        return MangasPage(mangas, false)
    }

    // Aba Recentes: "Lancamentos" da home, sem o widget de populares.
    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val url = if (page == 1) "$baseUrl/" else "$baseUrl/?pagina=$page"
        val document = client.get(url).asJsoup()
        val section = document.selectFirst("section.doujin-home__releases")
        val elements: List<Element> = section?.select("article.doujin-work")
            ?: document.select("article.doujin-work").filter { el ->
                el.parents().none { it.hasClass("doujin-popular") }
            }
        return MangasPage(parseWorkElements(elements), hasNextPage(document, page))
    }

    // --- Filtros (aba Navegar) ---

    private val categoryOptions = arrayOf(
        "Todas" to "",
        "Doujinshi" to "categoria-obra/doujinshi",
        "Mangá" to "categoria-obra/manga",
    )

    private val colorOptions = arrayOf(
        "Todas" to "",
        "Colorido" to "cor/colorido",
        "Preto e Branco" to "cor/preto-e-branco",
    )

    private val parodyOptions = arrayOf(
        "Todas" to "",
        "Azur Lane" to "parodia/azur-lane",
        "Blue Archive" to "parodia/blue-archive",
        "Boku no Hero Academia" to "parodia/boku-no-hero-academia",
        "Dragon Ball" to "parodia/dragon-ball",
        "Fairy Tail" to "parodia/fairy-tail",
        "Fate/Grand Order" to "parodia/fate-grand-order",
        "Fate/Grand Order (Game)" to "parodia/fate-grand-order-game",
        "Girls und Panzer" to "parodia/girls-und-panzer",
        "Granblue Fantasy" to "parodia/granblue-fantasy",
        "Kantai Collection" to "parodia/kantai-collection",
        "Konosuba" to "parodia/konosuba",
        "League of Legends" to "parodia/league-of-legends",
        "Love Live" to "parodia/love-live",
        "My Hero Academia" to "parodia/my-hero-academia",
        "Naruto" to "parodia/naruto",
        "One Piece" to "parodia/one-piece",
        "Original" to "parodia/original",
        "Pokémon" to "parodia/pokemon",
        "Puella Magi Madoka Magica" to "parodia/puella-magi-madoka-magica",
        "Street Fighter" to "parodia/street-fighter",
        "Sword Art Online" to "parodia/sword-art-online",
        "The Idolmaster" to "parodia/the-idolmaster",
        "To Love-Ru" to "parodia/to-love-ru",
        "Touhou Project" to "parodia/touhou-project",
    )

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filtros do NyakoHentai"),
        SelectFilter("Categoria", categoryOptions),
        SelectFilter("Cor", colorOptions),
        SelectFilter("Paródia", parodyOptions),
    )

    private fun selectedPath(filters: FilterList, name: String): String = filters.filterIsInstance<SelectFilter>()
        .firstOrNull { it.name == name }
        ?.selectedPath()
        .orEmpty()

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val category = selectedPath(filters, "Categoria")
        val color = selectedPath(filters, "Cor")
        val parody = selectedPath(filters, "Paródia")
        val q = query.trim()

        // O site so aplica uma taxonomia por vez; prioridade: Categoria > Parodia > Cor.
        val path = category.ifEmpty { parody.ifEmpty { color } }
        if (path.isEmpty() && q.isEmpty()) return getPopularManga(page)

        val url = buildString {
            append(baseUrl).append("/")
            if (path.isNotEmpty()) append(path).append("/")
            val params = mutableListOf<String>()
            if (q.isNotEmpty()) {
                params.add("s=" + URLEncoder.encode(q, "UTF-8"))
                params.add("post_type=wp-manga")
                params.add("doujin_search=1")
            }
            if (page > 1) params.add("pagina=$page")
            if (params.isNotEmpty()) append("?").append(params.joinToString("&"))
        }
        val document = client.get(url).asJsoup()
        val mangas = parseWorkElements(document.select("article.doujin-work"))
        return MangasPage(mangas, hasNextPage(document, page))
    }

    // --- Detalhes + capitulos ---

    private fun mangaUrlFor(manga: SManga): String {
        val url = manga.url
        return if (url.startsWith("http")) url else "$baseUrl/${url.trimStart('/')}"
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val fullUrl = url.toString()
        if (!isContentUrl(fullUrl)) return null
        return fetchMangaUpdate(
            SManga.create().apply { this.url = url.encodedPath },
            emptyList(),
            true,
            false,
        ).manga
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(mangaUrlFor(manga)).asJsoup()

        val date = parseDate(document)
        val genres = buildList {
            addAll(factValues(document, "Categoria"))
            addAll(factValues(document, "Cor"))
            addAll(factValues(document, "Paródia"))
            addAll(factValues(document, "Tags"))
        }.distinct()

        val description = metaContent(document, "meta[name=description]")
            .ifBlank { metaContent(document, "meta[property=og:description]") }

        val cover = document.selectFirst(".doujin-work-summary__cover img")
            ?.bestImageUrl()
            ?.takeIf { it.isNotBlank() }
            ?: metaContent(document, "meta[property=og:image]")

        val updated = SManga.create().apply {
            this.url = manga.url
            this.title = extractTitle(document)
            this.thumbnail_url = cover
            this.description = description
            this.genre = genres.joinToString(", ")
            this.status = SManga.COMPLETED
        }

        val chapterList = if (fetchChapters) parseChapters(document, manga.url, date) else emptyList()
        return SMangaUpdate(updated, chapterList)
    }

    private fun parseChapters(document: Document, mangaUrl: String, date: Long): List<SChapter> {
        val raw = chaptersJsonRegex.find(document.outerHtml())?.groupValues?.get(1)?.trim().orEmpty()
        if (raw.isNotEmpty()) {
            val array = runCatching { JSONArray(raw) }.getOrNull()
            if (array != null && array.length() > 0) {
                val base = mangaUrl.substringBefore("?")
                return (0 until array.length()).map { i ->
                    val obj = array.getJSONObject(i)
                    val index = obj.optInt("index", i + 1)
                    val name = obj.optString("full_name").ifBlank { obj.optString("name") }
                        .ifBlank { "Capítulo $index" }
                    SChapter.create().apply {
                        this.name = name
                        this.url = "$base?cap=$index"
                        this.date_upload = date
                        this.chapter_number = index.toFloat()
                    }
                }.reversed()
            }
        }

        return listOf(
            SChapter.create().apply {
                this.name = "Capítulo Único"
                this.url = mangaUrl.substringBefore("?")
                this.date_upload = date
                this.chapter_number = 1f
            },
        )
    }

    // --- Paginas ---

    private fun fallbackPages(document: Document, chapterUrl: String): List<String> {
        val raw = chaptersJsonRegex.find(document.outerHtml())?.groupValues?.get(1)?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        val cap = Regex("[?&]cap=(\\d+)").find(chapterUrl)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        return runCatching {
            val array = JSONArray(raw)
            val chapters = (0 until array.length()).map { array.getJSONObject(it) }
            val chapter = chapters.firstOrNull { it.optInt("index", -1) == cap } ?: chapters.firstOrNull()
            val pages = chapter?.optJSONArray("pages") ?: return emptyList()
            (0 until pages.length()).mapNotNull { i ->
                pages.optJSONObject(i)?.optString("url")?.takeIf { it.isNotBlank() }
            }
        }.getOrDefault(emptyList())
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = if (chapter.url.startsWith("http")) chapter.url else "$baseUrl${chapter.url}"
        val separator = if (chapterUrl.contains("?")) "&" else "?"
        val document = client.get("$chapterUrl${separator}paginas=todas").asJsoup()

        val anchors = document.select(".doujin-gallery a[data-reader-page][href]")
            .mapNotNull { a ->
                val number = a.attr("data-reader-page").toIntOrNull() ?: return@mapNotNull null
                val href = a.absUrl("href")
                if (href.isBlank() || !href.contains("/chapters/")) return@mapNotNull null
                number to normalizeImageUrl(href)
            }
            .sortedBy { it.first }

        val images = anchors.map { it.second }.ifEmpty { fallbackPages(document, chapterUrl) }.distinct()
        return images.mapIndexed { index, imageUrl ->
            Page(index, url = chapterUrl, imageUrl = imageUrl)
        }
    }

    // --- Imagem ---

    override fun imageRequest(page: Page): Request = Request.Builder()
        .url(page.imageUrl!!)
        .header("Referer", "$baseUrl/")
        .header(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36",
        )
        .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
        .header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.8")
        .build()
}

private class SelectFilter(
    name: String,
    private val options: Array<Pair<String, String>>,
) : Filter.Select<String>(
    name,
    options.map { it.first }.toTypedArray(),
) {
    fun selectedPath(): String = options.getOrNull(state)?.second.orEmpty()
}
