package eu.kanade.tachiyomi.extension.en.pixibb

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
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Pixibb : KeiSource() {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient() = rateLimit(4, 1.seconds)

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private val imageRegex = Regex(
        "<img\\b[^>]*\\bsrc\\s*=\\s*[\"']([^\"']+)[\"']",
        RegexOption.IGNORE_CASE,
    )

    // -----------------------------------------------------------
    // DTOs
    // -----------------------------------------------------------

    @Serializable
    private class WPPostDto(
        val id: Int = 0,
        val slug: String = "",
        val date: String = "",
        val link: String = "",
        val title: Rendered = Rendered(),
        val content: Rendered? = null,
        val categories: List<Int>? = null,
        @SerialName("yoast_head_json") val yoast: YoastDto? = null,
    )

    @Serializable
    private class Rendered(val rendered: String = "")

    @Serializable
    private class YoastDto(
        @SerialName("og_image") val ogImage: List<OgImage>? = null,
    )

    @Serializable
    private class OgImage(val url: String = "")

    @Serializable
    private class WPCategoryDto(
        val id: Int = 0,
        val name: String = "",
        val slug: String = "",
    )

    // -----------------------------------------------------------
    // Listagens (REST via ?rest_route= — bypass Cloudflare)
    // -----------------------------------------------------------

    private suspend fun fetchListing(vararg params: String): MangasPage {
        val url = buildRestUrl(*params)
        val response = client.get(url)
        if (!response.isSuccessful) return MangasPage(emptyList(), false)

        val page = params.firstOrNull { it.startsWith("page=") }?.substringAfter('=')?.toIntOrNull() ?: 1
        val totalPages = response.headers["X-WP-TotalPages"]?.toIntOrNull()
        val posts = response.parseAs<List<WPPostDto>>()
        val hasNext = totalPages?.let { page < it } ?: (posts.size >= PER_PAGE)

        return MangasPage(posts.map(::toSManga), hasNext)
    }

    private fun toSManga(post: WPPostDto): SManga = SManga.create().apply {
        url = post.link.ifBlank { "/${post.slug}/" }
        title = Jsoup.parse(post.title.rendered).text().ifBlank { post.slug }
        thumbnail_url = post.yoast?.ogImage?.firstOrNull()?.url.orEmpty()
        initialized = true
    }

    override suspend fun getPopularManga(page: Int): MangasPage = fetchListing(
        "per_page=$PER_PAGE",
        "page=$page",
        "categories=$COSPLAY_CAT_ID",
        "orderby=date",
        "order=desc",
        "_fields=$LIST_FIELDS",
    )

    override suspend fun getLatestUpdates(page: Int): MangasPage = fetchListing(
        "per_page=$PER_PAGE",
        "page=$page",
        "orderby=date",
        "order=desc",
        "_fields=$LIST_FIELDS",
    )

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val order = filters.firstInstanceOrNull<OrderFilter>()?.selected().takeIf { !it.isNullOrBlank() } ?: "date"
        val categoryIds = filters.firstInstanceOrNull<GenreFilter>()?.checked().orEmpty()

        val params = mutableListOf(
            "per_page=$PER_PAGE",
            "page=$page",
            "orderby=$order",
            "order=desc",
            "_fields=$LIST_FIELDS",
        )
        if (query.isNotBlank()) params += "search=${encode(query.trim())}"
        if (categoryIds.isNotEmpty()) params += "categories=${categoryIds.joinToString(",")}"

        return fetchListing(*params.toTypedArray())
    }

    // -----------------------------------------------------------
    // Detalhes
    // -----------------------------------------------------------

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val slug = extractSlug(url.toString()) ?: return null
        return fetchMangaFromSlug(slug)
    }

    private suspend fun fetchMangaFromSlug(slug: String): SManga? {
        val url = buildRestUrl("slug=$slug", "_fields=$LIST_FIELDS")
        val response = client.get(url)
        if (!response.isSuccessful) return null
        val posts = response.parseAs<List<WPPostDto>>()
        return posts.firstOrNull()?.let(::toSManga)
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val slug = extractSlug(manga.url) ?: throw Exception("Album not found")
        val url = buildRestUrl("slug=$slug", "_fields=$DETAIL_FIELDS")
        val response = client.get(url)
        if (!response.isSuccessful) throw Exception("Album not found")

        val posts = response.parseAs<List<WPPostDto>>()
        val post = posts.firstOrNull() ?: throw Exception("Album not found")

        val html = post.content?.rendered.orEmpty()
        val imageCount = imageRegex.findAll(html).count { isValidImage(it.groupValues[1]) }
        val postUrl = post.link.ifBlank { manga.url }

        val sm = SManga.create().apply {
            this.url = postUrl
            this.title = Jsoup.parse(post.title.rendered).text().ifBlank { post.slug }
            this.thumbnail_url = post.yoast?.ogImage?.firstOrNull()?.url.orEmpty()
            this.genre = post.categories
                ?.mapNotNull { CATEGORY_NAMES[it] }
                ?.joinToString(", ")
                .orEmpty()
            this.description = when {
                imageCount <= 0 -> ""
                imageCount == 1 -> "Album with 1 photo."
                else -> "Album with $imageCount photos."
            }
            this.status = SManga.COMPLETED
            this.initialized = true
        }

        val chapterList = if (fetchChapters) {
            listOf(
                SChapter.create().apply {
                    this.url = postUrl
                    this.name = if (imageCount == 1) "Photo" else "Photos"
                    this.date_upload = parseDate(post.date)
                },
            )
        } else {
            emptyList()
        }

        return SMangaUpdate(sm, chapterList)
    }

    // -----------------------------------------------------------
    // Páginas (imagens)
    // -----------------------------------------------------------

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val slug = extractSlug(chapter.url) ?: return emptyList()
        val url = buildRestUrl("slug=$slug", "_fields=content")
        val response = client.get(url)
        if (!response.isSuccessful) return emptyList()

        val html = response.parseAs<List<WPPostDto>>()
            .firstOrNull()?.content?.rendered
            ?: return emptyList()

        val doc = Jsoup.parse(html, baseUrl)
        val images = doc.select("img[src]").mapNotNull { img ->
            val src = img.absUrl("src").ifBlank { img.attr("src") }
            if (isValidImage(src)) src else null
        }.distinct()

        return images.mapIndexed { i, src -> Page(i, url = chapter.url, imageUrl = src) }
    }

    override fun imageRequest(page: Page): Request = Request.Builder()
        .url(page.imageUrl!!)
        .header("Referer", page.url)
        .header("User-Agent", USER_AGENT)
        .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
        .header("Accept-Language", "en-US,en;q=0.9,pt-BR;q=0.8")
        .header("Sec-Fetch-Dest", "image")
        .header("Sec-Fetch-Mode", "no-cors")
        .header("Sec-Fetch-Site", "cross-site")
        .build()

    // -----------------------------------------------------------
    // Filtros (KeiSource 1.6)
    // -----------------------------------------------------------

    override val supportsFilterFetching get() = true

    override suspend fun fetchFilterData(): JsonElement {
        val genres = runCatching {
            val url = "$baseUrl/?rest_route=/wp/v2/categories&per_page=100&_fields=id,name,slug"
            val response = client.get(url)
            if (!response.isSuccessful) return@runCatching emptyList()
            response.parseAs<List<WPCategoryDto>>()
                .filter { it.id > 1 && it.name.isNotBlank() }
                .map { FilterOption(it.name, it.id.toString()) }
        }.getOrElse { DEFAULT_GENRES }

        return FilterData(
            order = DEFAULT_ORDER,
            genres = genres.ifEmpty { DEFAULT_GENRES },
        ).toJsonElement()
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

    // -----------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------

    private fun buildRestUrl(vararg params: String): String = "$baseUrl/?rest_route=/wp/v2/posts&" + params.joinToString("&")

    private fun extractSlug(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').trimEnd('/')
        if (path.isEmpty()) return null
        return path.substringAfterLast('/').takeIf { it.isNotBlank() }
    }

    private fun isValidImage(src: String): Boolean {
        if (src.isBlank() || !src.startsWith("http")) return false
        if (src.contains("/wp-content/plugins/", ignoreCase = true)) return false
        if (src.contains("/wp-content/themes/", ignoreCase = true)) return false
        if (src.endsWith("/logo.png", ignoreCase = true)) return false
        if (src.contains("/images/logo", ignoreCase = true)) return false
        val lower = src.lowercase()
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
            lower.endsWith(".png") || lower.endsWith(".webp")
    }

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun parseDate(dateStr: String?): Long {
        if (dateStr.isNullOrBlank()) return 0L
        return runCatching { dateFormat.parse(dateStr)?.time ?: 0L }.getOrDefault(0L)
    }

    private companion object {
        const val PER_PAGE = 30
        const val COSPLAY_CAT_ID = 10
        const val LIST_FIELDS =
            "id,slug,date,link,title,yoast_head_json.og_image,categories"
        const val DETAIL_FIELDS =
            "id,slug,date,link,title,content,yoast_head_json.og_image,categories"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"

        val CATEGORY_NAMES = mapOf(
            112 to "Sexy Girls",
            10 to "Cosplay",
            4426 to "Eu Girls",
            24 to "AI Lookbook",
            74 to "Anime",
            119 to "Almost Real",
            209 to "Toon Girls",
            97 to "Hot Games",
            1 to "Uncategorized",
        )

        val DEFAULT_ORDER = listOf(
            FilterOption("Recent", "date"),
            FilterOption("Modified", "modified"),
            FilterOption("Title (A-Z)", "title"),
            FilterOption("ID", "id"),
            FilterOption("Slug", "slug"),
        )

        val DEFAULT_GENRES = listOf(
            FilterOption("AI Lookbook", "24"),
            FilterOption("Almost Real", "119"),
            FilterOption("Anime", "74"),
            FilterOption("Cosplay", "10"),
            FilterOption("Eu Girls", "4426"),
            FilterOption("Hot Games", "97"),
            FilterOption("Sexy Girls", "112"),
            FilterOption("Toon Girls", "209"),
        )
    }
}
