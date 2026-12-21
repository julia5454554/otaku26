package eu.kanade.tachiyomi.extension.pt.hentaiseason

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
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.time.Duration.Companion.seconds

@Source
abstract class HentaiSeason : KeiSource() {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient() = rateLimit(5, 1.seconds)

    override val supportsFilterFetching get() = true

    // ---------- DTOs ----------

    @Serializable
    data class WpPost(
        val id: Int = 0,
        val slug: String = "",
        val title: Rendered = Rendered(),
        val excerpt: Rendered = Rendered(),
        val content: Rendered = Rendered(),
        val categories: List<Int> = emptyList(),
        @SerialName("featured_media") val featuredMedia: Int = 0,
        @SerialName("_embedded") val embedded: Embedded? = null,
    )

    @Serializable
    data class Rendered(val rendered: String = "")

    @Serializable
    data class Embedded(
        @SerialName("wp:featuredmedia") val featuredMedia: List<FeaturedMedia> = emptyList(),
    )

    @Serializable
    data class FeaturedMedia(
        @SerialName("source_url") val sourceUrl: String = "",
    )

    @Serializable
    data class WpCategory(
        val id: Int = 0,
        val name: String = "",
        val slug: String = "",
        val count: Int = 0,
    )

    // ---------- Filtros ----------

    override suspend fun fetchFilterData(): JsonElement {
        val genres = runCatching {
            val url = "$baseUrl/wp-json/wp/v2/categories?per_page=100&_fields=id,name,slug,count"
            client.get(url).parseAs<List<WpCategory>>()
                .filter { it.id > 1 && it.name.isNotBlank() && it.count > 0 }
                .map { FilterOption(it.name, it.id.toString()) }
        }.getOrElse { DEFAULT_GENRES }

        return FilterData(order = DEFAULT_ORDER, genres = genres.ifEmpty { DEFAULT_GENRES }).toJsonElement()
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val parsed = data?.let { runCatching { it.parseAs<FilterData>() }.getOrNull() }
        return FilterList(
            buildList<Filter<*>> {
                add(OrderFilter(parsed?.order?.takeIf { it.isNotEmpty() } ?: DEFAULT_ORDER))
                parsed?.genres?.takeIf { it.isNotEmpty() }?.let { add(GenreFilter(it)) }
            },
        )
    }

    // ---------- Endpoints REST ----------

    private fun postsUrl(page: Int, extra: String = ""): String = "$baseUrl/wp-json/wp/v2/posts?per_page=24&page=$page&_embed=wp:featuredmedia$extra"

    private fun mapPost(dto: WpPost): SManga = SManga.create().apply {
        url = "/${dto.slug}/"
        title = dto.title.rendered.unescape()
        thumbnail_url = dto.embedded?.featuredMedia?.firstOrNull()?.sourceUrl?.takeIf { it.isNotBlank() }
        description = cleanDescription(dto)
        genre = joinGenres(dto.categories)
    }

    // ---------- Popular / Latest / Search ----------

    // O site/REST não expõe um critério de popularidade; por enquanto usa recentes.
    override suspend fun getPopularManga(page: Int): MangasPage = fetchList(postsUrl(page, "&orderby=date&order=desc"), page)

    override suspend fun getLatestUpdates(page: Int): MangasPage = fetchList(postsUrl(page, "&orderby=date&order=desc"), page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val order = filters.firstInstanceOrNull<OrderFilter>()?.selected()?.takeIf { it.isNotBlank() } ?: "date"
        val direction = if (order == "title") "asc" else "desc"
        val cats = filters.firstInstanceOrNull<GenreFilter>()?.checked().orEmpty()

        val extra = buildString {
            append("&orderby=").append(order)
            append("&order=").append(direction)
            if (query.isNotBlank()) append("&search=").append(query.urlEncode())
            if (cats.isNotEmpty()) append("&categories=").append(cats.joinToString(","))
        }
        return fetchList(postsUrl(page, extra), page)
    }

    private suspend fun fetchList(url: String, page: Int): MangasPage {
        val list = client.get(url).parseAs<List<WpPost>>()
        val mangas = list.map { mapPost(it) }
        val hasNext = list.size >= 24
        return MangasPage(mangas, hasNext)
    }

    // ---------- Detalhe ----------

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val slug = url.pathSegments.lastOrNull { it.isNotBlank() } ?: return null
        val list = runCatching {
            client.get("$baseUrl/wp-json/wp/v2/posts?slug=$slug&_embed=wp:featuredmedia").parseAs<List<WpPost>>()
        }.getOrNull() ?: return null
        val dto = list.firstOrNull() ?: return null
        return mapPost(dto)
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val slug = manga.url.trim('/').substringAfterLast('/')
        val list = client.get("$baseUrl/wp-json/wp/v2/posts?slug=$slug&_embed=wp:featuredmedia")
            .parseAs<List<WpPost>>()
        val dto = list.firstOrNull() ?: return SMangaUpdate(manga, emptyList())

        val updated = if (fetchDetails) mapPost(dto) else manga
        val chapterList = if (fetchChapters) {
            listOf(
                SChapter.create().apply {
                    url = manga.url
                    name = "Capítulo Único"
                    chapter_number = 1f
                },
            )
        } else {
            chapters
        }
        return SMangaUpdate(updated, chapterList)
    }

    // ---------- Páginas ----------

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val doc = client.get("$baseUrl${chapter.url}").asJsoup()
        return parsePageImages(doc)
    }

    private fun parsePageImages(doc: Document): List<Page> {
        // O site usa <ul class="post-fotos">; não ampliar o escopo para o documento
        // inteiro se a galeria não existir, para evitar capturar banners e thumbnails.
        val scope: Element = doc.selectFirst(".post-fotos") ?: return emptyList()
        val imgs = scope.select("img").mapNotNull { img ->
            val src = img.absUrl("src").ifBlank { img.attr("data-src") }
            if (src.isBlank()) return@mapNotNull null
            if (!src.contains("/wp-content/uploads/", ignoreCase = true)) return@mapNotNull null
            val alt = img.attr("alt").orEmpty()
            if (alt.contains("Hentai Season", ignoreCase = true)) return@mapNotNull null
            stripThumbSuffix(src)
        }.distinct()

        return imgs.mapIndexed { i, url ->
            Page(i, url, url)
        }
    }

    // ---------- Helpers ----------

    private fun cleanDescription(dto: WpPost): String {
        fun isBoilerplate(text: String): Boolean = listOf(
            "comissão de traduções",
            "sugestão de packs",
            "participe do nosso discord",
        ).any { text.contains(it, ignoreCase = true) }

        val fromExcerpt = dto.excerpt.rendered.stripHtml().trim()
            .takeUnless { it.isBlank() || isBoilerplate(it) }.orEmpty()
        if (fromExcerpt.length > 20) return fromExcerpt

        val fromContent = dto.content.rendered
            .replace(Regex("(?is)<br\\s*/?>"), "\n")
            .stripHtml()
            .lineSequence()
            .map { it.trim() }
            .filter { it.length > 30 }
            .filterNot(::isBoilerplate)
            .take(3)
            .joinToString("\n\n")
        return fromContent
    }

    private fun joinGenres(cats: List<Int>): String = cats
        .mapNotNull { CATEGORY_NAMES[it] }
        .distinct()
        .joinToString(", ")

    private fun stripThumbSuffix(url: String): String = url.replace(Regex("-\\d+x\\d+(?=\\.(webp|jpg|jpeg|png))", RegexOption.IGNORE_CASE), "")

    private fun String.stripHtml(): String = replace(Regex("(?is)<script.*?</script>"), "")
        .replace(Regex("(?is)<style.*?</style>"), "")
        .replace(Regex("(?is)<[^>]+>"), "")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#8211;", "–")
        .replace("&#8217;", "'")
        .replace("&#8230;", "...")
        .trim()

    private fun String.unescape(): String = stripHtml()

    private fun String.urlEncode(): String = java.net.URLEncoder.encode(this, "UTF-8")

    // ---------- imageRequest ----------

    override fun imageRequest(page: Page): Request = Request.Builder()
        .url(page.imageUrl!!)
        .header("Referer", "$baseUrl/")
        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36")
        .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
        .header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.8")
        .header("Sec-Fetch-Dest", "image")
        .header("Sec-Fetch-Mode", "no-cors")
        .header("Sec-Fetch-Site", "same-origin")
        .build()

    // ---------- Defaults ----------

    companion object {
        private val DEFAULT_ORDER = listOf(
            FilterOption("Mais recentes", "date"),
            FilterOption("Título A-Z", "title"),
        )

        private val DEFAULT_GENRES = listOf(
            FilterOption("Doujinshi", "4"),
            FilterOption("One-shot", "5"),
            FilterOption("Pack Imagens", "3"),
        )

        private val CATEGORY_NAMES = mapOf(
            4 to "Doujinshi",
            5 to "One-shot",
            3 to "Pack Imagens",
        )
    }
}
