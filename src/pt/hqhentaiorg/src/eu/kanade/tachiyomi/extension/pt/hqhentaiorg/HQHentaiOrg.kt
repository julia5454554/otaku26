package eu.kanade.tachiyomi.extension.pt.hqhentaiorg

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import kotlin.time.Instant

@Source
abstract class HQHentaiOrg : KeiSource() {

    override suspend fun getPopularManga(page: Int): MangasPage = fetchListing(page, listOf("ordem" to ORDER_POPULAR))

    override suspend fun getLatestUpdates(page: Int): MangasPage = fetchListing(page, listOf("ordem" to ORDER_UPDATED))

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val params = buildList<Pair<String, String>> {
            if (query.isNotBlank()) add("s" to query.trim())
            filters.firstInstanceOrNull<OrderFilter>()?.selected()?.takeIf { it.isNotBlank() }?.let { add("ordem" to it) }
            filters.firstInstanceOrNull<TypeFilter>()?.selected()?.takeIf { it.isNotBlank() }?.let { add("t" to it) }
            filters.firstInstanceOrNull<StatusFilter>()?.selected()?.takeIf { it.isNotBlank() }?.let { add("s_status" to it) }
            filters.firstInstanceOrNull<LetterFilter>()?.selected()?.takeIf { it.isNotBlank() }?.let { add("letra" to it) }
            filters.firstInstanceOrNull<GenreFilter>()?.checked()?.forEach { add("g[]" to it) }
        }

        return fetchListing(page, params)
    }

    private suspend fun fetchListing(page: Int, params: List<Pair<String, String>>): MangasPage {
        val builder = "$baseUrl/manga/".toHttpUrl().newBuilder()
        if (page > 1) {
            builder.encodedPath("/manga/page/$page/")
        }
        params.forEach { (key, value) -> builder.addQueryParameter(key, value) }

        return parseListing(client.get(builder.build()).asJsoup())
    }

    private fun parseListing(document: Document): MangasPage {
        val mangas = document.select("article.card").mapNotNull { card ->
            val link = card.selectFirst("h3.card__title a[href]") ?: return@mapNotNull null
            val title = link.text()
            val path = link.absUrl("href").toHttpUrl().encodedPath
            if (title.isBlank() || path.isBlank()) return@mapNotNull null

            SManga.create().apply {
                this.url = path
                this.title = title
                thumbnail_url = card.selectFirst("a.card__cover img[src]")?.absUrl("src")
            }
        }

        val hasNextPage = document.selectFirst("nav.pagination a.next.page-numbers") != null

        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null

        val segments = url.pathSegments
        if (segments.firstOrNull() != "manga") return null
        val slug = segments.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null

        val manga = SManga.create().apply { this.url = "/manga/$slug/" }

        return fetchMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(baseUrl + manga.url).asJsoup()

        val info = document.select("dl.info-list > div").mapNotNull { row ->
            val label = row.selectFirst("dt")?.text()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val value = row.selectFirst("dd")?.text()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            label to value
        }.toMap()

        val updatedManga = SManga.create().apply {
            this.url = manga.url
            title = document.selectFirst("h1.manga-hero__title")!!.text()
            thumbnail_url = document.selectFirst(".manga-hero__cover img[src]")?.absUrl("src")
            description = buildDescription(document, info)
            genre = buildGenre(document, info)
            status = if (info["Status"].equals("Completo", ignoreCase = true)) {
                SManga.COMPLETED
            } else {
                SManga.ONGOING
            }
        }

        val chapterList = if (fetchChapters) {
            document.select("ul.chapter-list li.chapter-list__item[data-number]").mapNotNull { item ->
                val link = item.selectFirst("a[href]") ?: return@mapNotNull null
                val path = link.absUrl("href").toHttpUrl().encodedPath
                if (path.isBlank()) return@mapNotNull null

                val rawNumber = item.attr("data-number")

                SChapter.create().apply {
                    this.url = path
                    name = item.selectFirst("span.chapter-list__num")?.text()?.takeIf { it.isNotBlank() }
                        ?: "Capítulo $rawNumber"
                    chapter_number = rawNumber.toFloatOrNull() ?: -1f
                    date_upload = item.selectFirst("time[datetime]")?.attr("datetime")
                        ?.let { Instant.parseOrNull(it)?.toEpochMilliseconds() }
                        ?: 0L
                }
            }
        } else {
            emptyList()
        }

        return SMangaUpdate(updatedManga, chapterList)
    }

    private fun buildDescription(document: Document, info: Map<String, String>): String = buildString {
        document.selectFirst("p.manga-hero__alt")?.text()?.takeIf { it.isNotBlank() }?.let {
            appendLine("Título alternativo: $it")
        }
        document.selectFirst(".synopsis__text")?.text()?.takeIf { it.isNotBlank() }?.let {
            appendLine(it)
        }
        info.forEach { (label, value) -> appendLine("$label: $value") }
    }.trim()

    private fun buildGenre(document: Document, info: Map<String, String>): String = buildList {
        info["Tipo"]?.let { add(it) }
        addAll(document.select(".manga-hero__info .tags a.tag").map { it.text() })
    }.joinToString()

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(baseUrl + chapter.url).asJsoup()

        return document.select("div.reader__pages figure.reader__page img[src]").mapIndexed { index, img ->
            Page(index, imageUrl = img.absUrl("src"))
        }
    }

    override val supportsFilterFetching get() = true

    override suspend fun fetchFilterData(): JsonElement {
        val document = client.get("$baseUrl/manga/").asJsoup()

        return FilterData(
            order = document.selectOptions("ordem"),
            type = document.selectOptions("t"),
            status = document.selectOptions("s_status"),
            genres = document.selectGenres(),
            letters = document.selectLetters(),
        ).toJsonElement()
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val parsed = data?.let { runCatching { it.parseAs<FilterData>() }.getOrNull() }

        return FilterList(
            buildList<Filter<*>> {
                add(OrderFilter(parsed?.order?.takeIf { it.isNotEmpty() } ?: DEFAULT_ORDER))
                add(TypeFilter(parsed?.type?.takeIf { it.isNotEmpty() } ?: DEFAULT_TYPE))
                add(StatusFilter(parsed?.status?.takeIf { it.isNotEmpty() } ?: DEFAULT_STATUS))
                parsed?.genres?.takeIf { it.isNotEmpty() }?.let { add(GenreFilter(it)) }
                add(LetterFilter(parsed?.letters?.takeIf { it.isNotEmpty() } ?: DEFAULT_LETTERS))
            },
        )
    }

    private fun Document.selectOptions(name: String): List<FilterOption> = select("select[name=$name] option")
        .mapNotNull { option ->
            val text = option.text()
            if (text.isBlank()) null else FilterOption(text, option.attr("value"))
        }

    private fun Document.selectGenres(): List<FilterOption> = select("input[type=checkbox]")
        .filter { it.attr("name") == "g[]" }
        .mapNotNull { input ->
            val value = input.attr("value")
            if (value.isBlank()) return@mapNotNull null
            FilterOption(input.parent()?.selectFirst("span")?.text()?.takeIf { it.isNotBlank() } ?: value, value)
        }

    private fun Document.selectLetters(): List<FilterOption> = select("nav.az a").mapNotNull { link ->
        val text = link.text()
        if (text.isBlank()) return@mapNotNull null
        FilterOption(text, link.absUrl("href").toHttpUrl().queryParameter("letra").orEmpty())
    }

    companion object {
        private const val ORDER_POPULAR = "populares"
        private const val ORDER_UPDATED = "atualizados"

        private val DEFAULT_ORDER = listOf(
            FilterOption("Populares", ORDER_POPULAR),
            FilterOption("Atualizados", ORDER_UPDATED),
            FilterOption("Recém-adicionados", "novos"),
            FilterOption("A–Z", "az"),
        )

        private val DEFAULT_TYPE = listOf(
            FilterOption("Todos", ""),
            FilterOption("Animação", "animacao"),
            FilterOption("Doujinshi", "doujinshi"),
            FilterOption("Gay", "gay"),
            FilterOption("Manga Hentai", "manga-hentai"),
            FilterOption("Manhwa", "manhwa"),
        )

        private val DEFAULT_STATUS = listOf(
            FilterOption("Todos", ""),
            FilterOption("Completo", "completo"),
        )

        private val DEFAULT_LETTERS = buildList {
            add(FilterOption("Todas", ""))
            add(FilterOption("#", "0"))
            ('a'..'z').forEach { add(FilterOption(it.uppercase(), it.toString())) }
        }
    }
}
