package eu.kanade.tachiyomi.extension.pt.mundohentai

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
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import kotlin.time.Duration.Companion.seconds

@Source
abstract class MundoHentai : KeiSource() {

    // Recentes = todos os mangas/HQs em ordem de lancamento; Popular/Navegar padrao = categoria "Manga Hentai".
    override val supportsLatest = true

    // Imagens em /wp-content/ ficam fora do rate limit.
    override fun OkHttpClient.Builder.configureClient() = rateLimit(4, 1.seconds) {
        !it.encodedPath.startsWith("/wp-content/")
    }

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"

    private val resizedImageRegex = Regex(
        "-\\d+x\\d+(?=\\.(?:webp|jpe?g|png|gif)(?:\\?|$))",
        RegexOption.IGNORE_CASE,
    )

    // Categorias de leitura (Doujinshi, One-Shot, Manga Hentai, Comics, Quadrinhos Eroticos, Hentai 3D).
    // Ficam de fora animes-hentai, jav, jav-sem-censura e hentai-sem-censura (videos).
    private val mangaCategories = "5,12,11,4,13,7"

    // Categoria usada no Popular / Navegar sem filtro (nao repete o Recentes).
    private val popularCategory = "11"

    private val perPage = 15

    // --- Listagem via WP REST (capa em resolucao original) ---

    private fun normalizeImageUrl(raw: String): String = raw.trim().replace(resizedImageRegex, "")

    private fun restUrl(page: Int, category: String, tag: String, query: String): String = buildString {
        append(baseUrl)
        append("/wp-json/wp/v2/posts?per_page=").append(perPage)
        if (page > 1) append("&page=").append(page)
        append("&_embed=wp:featuredmedia&_fields=slug,title,featured_media,_links,_embedded")
        if (category.isNotEmpty()) append("&categories=").append(category)
        if (tag.isNotEmpty()) append("&tags=").append(tag)
        if (query.isNotEmpty()) append("&search=").append(URLEncoder.encode(query, "UTF-8"))
    }

    private fun coverFromJson(obj: JSONObject): String {
        val media = obj.optJSONObject("_embedded")
            ?.optJSONArray("wp:featuredmedia")
            ?.optJSONObject(0)
            ?: return ""
        val source = media.optString("source_url").trim()
        if (source.isNotEmpty()) return source
        return media.optJSONObject("media_details")
            ?.optJSONObject("sizes")
            ?.optJSONObject("full")
            ?.optString("source_url")
            ?.trim()
            .orEmpty()
    }

    private fun parseListing(body: String): List<SManga> {
        val trimmed = body.trim()
        if (!trimmed.startsWith("[")) return emptyList()
        return runCatching {
            val array = JSONArray(trimmed)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val slug = obj.optString("slug").trim()
                    if (slug.isEmpty()) continue
                    val rawTitle = obj.optJSONObject("title")?.optString("rendered").orEmpty()
                    val title = Jsoup.parse(rawTitle).text().trim().ifEmpty { slug }
                    add(
                        SManga.create().apply {
                            this.title = title
                            this.thumbnail_url = coverFromJson(obj)
                            this.url = "/$slug/"
                        },
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private suspend fun fetchListing(page: Int, category: String, tag: String, query: String): MangasPage {
        val response = client.get(restUrl(page, category, tag, query))
        val totalPages = response.header("X-WP-TotalPages")?.toIntOrNull()
        val body = response.use { it.body?.string().orEmpty() }
        val mangas = parseListing(body)
        val hasNext = if (totalPages != null) page < totalPages else mangas.size >= perPage
        return MangasPage(mangas, hasNext)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = fetchListing(page, mangaCategories, "", "")

    override suspend fun getPopularManga(page: Int): MangasPage = fetchListing(page, popularCategory, "", "")

    // --- Filtros (aba Navegar) ---

    private val categoryOptions = arrayOf(
        "Todas" to "",
        "Doujinshi" to "5",
        "Mangá Hentai" to "11",
        "One-Shot" to "12",
        "Comics" to "4",
        "Quadrinhos Eróticos" to "13",
        "Hentai 3D" to "7",
    )

    private val tagOptions = arrayOf(
        "Todas" to "",
        "Ahegao" to "14",
        "Anal" to "15",
        "Bara" to "16",
        "Beijo Grego" to "1997",
        "Biquíni" to "17",
        "Bissexual" to "18",
        "Bondage" to "19",
        "Boquete" to "20",
        "Brinquedos Sexuais" to "21",
        "Camisinha" to "22",
        "Colegial" to "23",
        "Comédia" to "24",
        "Controle da Mente" to "25",
        "Creampie" to "26",
        "Dark Skin" to "27",
        "Dilf" to "28",
        "Dominatrix" to "29",
        "Dormindo" to "30",
        "Dupla Penetração" to "31",
        "Elfa" to "32",
        "Empregada" to "33",
        "Enfermeira" to "34",
        "Estupro" to "35",
        "Exibicionismo" to "36",
        "Footjob" to "37",
        "Freira" to "38",
        "Furry" to "39",
        "Futanari" to "40",
        "Garota Demônio" to "41",
        "Garota Monstro" to "1507",
        "Gordinha" to "42",
        "Gore" to "43",
        "Gravidez" to "44",
        "Grupal" to "45",
        "Gyaru" to "1418",
        "Harém" to "46",
        "Humilhação" to "47",
        "Incesto" to "48",
        "Incesto hentai" to "3037",
        "Inseki" to "2055",
        "Irmã" to "49",
        "Kogal" to "1411",
        "Lingerie" to "50",
        "Maiô" to "51",
        "Masturbação" to "52",
        "Meia-Calça" to "54",
        "MILF" to "55",
        "Médica" to "53",
        "Natal" to "56",
        "Netorare" to "57",
        "Netorase" to "3237",
        "Onahole" to "59",
        "Paizuri" to "60",
        "Pau Grande" to "61",
        "Peitinhos" to "62",
        "Peitões" to "63",
        "Pelos Pubianos" to "64",
        "Piercing" to "1410",
        "Policial" to "65",
        "Praia" to "66",
        "Professor" to "67",
        "Professora" to "68",
        "Prostituição" to "69",
        "Raio-X" to "70",
        "Romance" to "71",
        "Sexo em Público" to "72",
        "Succubus" to "74",
        "Suor" to "75",
        "Tentáculos" to "76",
        "Tia" to "3166",
        "Tomboy" to "77",
        "Tomgirl" to "78",
        "Trap" to "79",
        "Tsundere" to "80",
        "Virgem" to "81",
        "Vizinha" to "82",
        "Yandere" to "83",
        "Yaoi" to "84",
        "Yuri" to "85",
        "Óculos" to "58",
    )

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filtros do Mundo Hentai"),
        SelectFilter("Categoria", categoryOptions),
        SelectFilter("Tag", tagOptions),
    )

    private fun selectedValue(filters: FilterList, name: String): String = filters.filterIsInstance<SelectFilter>()
        .firstOrNull { it.name == name }
        ?.selectedValue()
        .orEmpty()

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val q = query.trim()
        val category = selectedValue(filters, "Categoria")
        val tag = selectedValue(filters, "Tag")

        if (q.isEmpty() && category.isEmpty() && tag.isEmpty()) return getPopularManga(page)

        val categories = category.ifEmpty { mangaCategories }
        return fetchListing(page, categories, tag, q)
    }

    // --- Detalhe + capitulos ---

    private fun mangaUrlFor(manga: SManga): String {
        val url = manga.url
        return if (url.startsWith("http")) url else "$baseUrl/${url.trimStart('/')}"
    }

    private fun fullUrl(path: String): String = if (path.startsWith("http")) path else "$baseUrl/${path.trimStart('/')}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val manga = SManga.create().apply { this.url = url.encodedPath }
        val update = fetchMangaUpdate(manga, emptyList(), true, true)
        return update.manga.takeIf { it.title.isNotBlank() }
    }

    private fun metaContent(document: Document, selector: String): String = document.selectFirst(selector)?.attr("content")?.trim().orEmpty()

    private fun Element.bestImageUrl(): String {
        val srcset = attr("srcset").ifBlank { attr("data-srcset") }
        val fromSrcset = srcset.split(",").mapNotNull { entry ->
            val parts = entry.trim().split(Regex("\\s+"))
            val candidate = parts.firstOrNull().orEmpty()
            val width = parts.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: 0
            candidate.takeIf { it.isNotEmpty() && !it.startsWith("data:") }?.let { it to width }
        }.maxByOrNull { it.second }?.first

        val raw = fromSrcset
            ?: absUrl("data-src").ifBlank { absUrl("src") }
        if (raw.isBlank() || raw.startsWith("data:")) return ""
        val resolved = if (raw.startsWith("http")) raw else "$baseUrl/${raw.trimStart('/')}"
        return normalizeImageUrl(resolved)
    }

    private fun extractTitle(document: Document): String {
        val h1 = document.selectFirst("h1.post-titulo")
        val span = h1?.selectFirst("span")?.text()?.trim()
        if (!span.isNullOrEmpty()) return span
        val raw = h1?.text()?.trim().orEmpty()
            .ifEmpty { metaContent(document, "meta[property=og:title]") }
            .ifEmpty { document.title().substringBefore(" - ").trim() }
        return raw.replace(Regex("^\\[[^\\]]*\\]\\s*"), "")
            .replace(Regex("\\s*\\[[^\\]]*\\]$"), "")
            .trim()
    }

    private fun parseChapters(document: Document, mangaUrl: String): List<SChapter> {
        val tabs = document.select("div.galeriaTab[data-id]")
        if (tabs.isNotEmpty()) {
            return tabs.mapNotNull { tab ->
                val id = tab.attr("data-id").trim()
                if (id.isEmpty()) return@mapNotNull null
                val number = id.toFloatOrNull() ?: return@mapNotNull null
                val title = tab.selectFirst("div.galeriaTabTitulo")?.text()?.trim().orEmpty()
                val name = if (title.isNotEmpty()) "Capítulo $id - $title" else "Capítulo $id"
                SChapter.create().apply {
                    this.name = name
                    this.url = "$mangaUrl?cap=$id"
                    this.chapter_number = number
                }
            }
                .distinctBy { it.url }
                .sortedBy { it.chapter_number }
        }

        val hasSingleGallery = document.selectFirst("ul.post-fotos") != null ||
            document.selectFirst("div.galeriaConteudo") != null
        if (!hasSingleGallery) return emptyList()

        return listOf(
            SChapter.create().apply {
                this.name = "Capítulo único"
                this.url = mangaUrl
                this.chapter_number = 1f
            },
        )
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(mangaUrlFor(manga)).asJsoup()

        val title = extractTitle(document)

        // Capa em resolucao original (post-capa img, srcset maior).
        val cover = document.selectFirst("div.post-capa img")
            ?.bestImageUrl()
            ?.takeIf { it.isNotBlank() }
            ?: metaContent(document, "meta[property=og:image]")

        val postItems = document.select("ul.post-itens li")
        val genres = postItems
            .firstOrNull { it.text().trim().startsWith("Tags:", ignoreCase = true) }
            ?.select("a")
            ?.map { it.text().trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            .orEmpty()

        val author = postItems
            .firstOrNull { it.text().trim().startsWith("Artista:", ignoreCase = true) }
            ?.select("a")
            ?.map { it.text().trim() }
            ?.filter {
                it.isNotEmpty() &&
                    !it.equals("Login", ignoreCase = true) &&
                    !it.equals("Registre-se", ignoreCase = true)
            }
            ?.joinToString(", ")
            .orEmpty()

        val description = document.selectFirst("div.post-conteudo div.form-group")
            ?.text()
            ?.trim()
            ?.ifEmpty { metaContent(document, "meta[name=description]") }
            ?: metaContent(document, "meta[name=description]")

        val updated = SManga.create().apply {
            this.url = manga.url
            this.title = title
            this.thumbnail_url = cover
            this.description = description
            this.genre = genres.joinToString(", ")
            this.status = SManga.COMPLETED
        }
        if (author.isNotEmpty()) updated.author = author

        val chapterList = if (fetchChapters) parseChapters(document, manga.url) else emptyList()
        return SMangaUpdate(updated, chapterList)
    }

    // --- Paginas ---

    private val capRegex = Regex("[?&]cap=([^&#]+)")

    private fun imageUrlFrom(img: Element): String {
        val src = img.absUrl("src").trim()
        val dataSrc = img.absUrl("data-src").trim()
        val raw = when {
            src.isNotBlank() && !src.startsWith("data:") -> src
            dataSrc.isNotBlank() && !dataSrc.startsWith("data:") -> dataSrc
            else -> return ""
        }
        val resolved = if (raw.startsWith("http")) raw else "$baseUrl/${raw.trimStart('/')}"
        return normalizeImageUrl(resolved)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = fullUrl(chapter.url)
        val document = client.get(chapterUrl).asJsoup()

        val cap = capRegex.find(chapter.url)?.groupValues?.get(1).orEmpty()
        val selector = when {
            cap.isNotEmpty() -> "div.galeriaConteudo#galeria-$cap img"
            document.selectFirst("ul.post-fotos") != null -> "ul.post-fotos img"
            else -> "div.galeriaConteudo img"
        }

        val images = document.select(selector)
            .mapNotNull { img ->
                val raw = imageUrlFrom(img)
                if (raw.isBlank()) return@mapNotNull null
                val fileName = raw.substringAfterLast('/').substringBefore('?')
                if (fileName.startsWith("Credito-MH", ignoreCase = true)) return@mapNotNull null
                raw
            }
            .distinct()

        return images.mapIndexed { index, imageUrl ->
            Page(index, url = chapterUrl, imageUrl = imageUrl)
        }
    }

    // --- Imagem ---

    override fun imageRequest(page: Page): Request = Request.Builder()
        .url(page.imageUrl!!)
        .header("Referer", "$baseUrl/")
        .header("User-Agent", userAgent)
        .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
        .header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.8")
        .build()
}
