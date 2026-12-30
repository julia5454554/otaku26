package eu.kanade.tachiyomi.extension.pt.universohentai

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
abstract class UniversoHentai : KeiSource() {

    // Recentes (getLatestUpdates) usa /ultimos/; Navegar/Popular (getPopularManga) usa /popular/.
    override val supportsLatest = true

    // Limite so nas paginas HTML; imagens em /wp-content/ ficam de fora.
    override fun OkHttpClient.Builder.configureClient() = rateLimit(4, 1.seconds) {
        !it.encodedPath.startsWith("/wp-content/")
    }

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ENGLISH)

    private val resizedImageRegex = Regex(
        "-\\d+x\\d+(?=\\.(?:webp|jpe?g|png|gif)(?:\\?|$))",
        RegexOption.IGNORE_CASE,
    )

    private val nonContentPaths = setOf(
        "category", "tag", "tags", "parodia", "cor", "tradutor", "page",
        "galeria", "categorias", "categoria", "ultimos", "popular",
        "entrar", "cadastro", "feed", "wp-content", "wp-json", "wp-admin",
        "wp-includes", "topviews", "toprating", "melhores-hqs",
    )

    private fun isContentUrl(href: String): Boolean {
        val host = href.substringAfter("://", "").substringBefore("/").substringBefore("?").lowercase()
        if (host != "universohentai.com" && host != "www.universohentai.com") return false
        val path = href.substringAfter("://", "").substringAfter("/", "")
            .substringBefore("?").substringBefore("#").trim('/')
        if (path.isEmpty()) return false
        val first = path.substringBefore("/").lowercase()
        return first !in nonContentPaths
    }

    private fun normalizeImageUrl(raw: String): String = raw.trim().replace(resizedImageRegex, "")

    private fun relativeUrl(href: String): String {
        val normalized = href.replaceFirst("https://www.universohentai.com", baseUrl)
        return normalized.removePrefix(baseUrl).ifBlank { "/" }
    }

    private fun metaContent(document: Document, selector: String): String =
        document.selectFirst(selector)?.attr("content")?.trim().orEmpty()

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
        document.selectFirst("h1.post-titulo")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }

        val og = metaContent(document, "meta[property=og:title]")
        if (og.isNotEmpty()) return og.substringBefore(" - Universo Hentai").trim()
        return document.title().substringBefore(" - Universo Hentai").trim()
    }

    private fun parseDate(document: Document): Long {
        val raw = metaContent(document, "meta[property=article:published_time]")
        if (raw.isBlank()) return 0L
        return runCatching { dateFormat.parse(raw.take(19))?.time }.getOrNull() ?: 0L
    }

    // --- Listagem ---

    private fun Element.toSManga(): SManga? {
        // Cards de anuncio (filmeshentai.com) trazem span.thumb-ads e sao descartados.
        if (selectFirst("span.thumb-ads") != null) return null
        val a = selectFirst("a.thumb[href]") ?: selectFirst("a[href]") ?: return null
        val href = a.absUrl("href")
        if (href.isBlank() || !isContentUrl(href)) return null

        val title = selectFirst("span.video-titulo")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: a.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null

        // Capa em maior qualidade: maior candidato do srcset e, se faltar, remove o sufixo -WxH.
        val thumb = selectFirst("img.wp-post-image")?.bestImageUrl()?.takeIf { it.isNotBlank() }
            ?: selectFirst("img")?.bestImageUrl().orEmpty()

        return SManga.create().apply {
            this.title = title
            this.thumbnail_url = thumb
            this.url = relativeUrl(href)
        }
    }

    // Tags do WP que marcam video (anime/filme/JAV/3D), nao HQ. IDs fixos do site:
    // 58 hentai-3d, 59 animes-hentai, 91 jav, 92 filmes-hentai, 107 hentai-legendado, 1002 jav-legendado.
    private val nonMangaTagIds = setOf(58, 59, 91, 92, 107, 1002)

    // A listagem HTML nao mostra o tipo do post; a REST do WP devolve tags por slug em uma chamada.
    // Falha na REST nao derruba a lista: mantem os cards como vieram.
    private suspend fun filterNonManga(mangas: List<SManga>): List<SManga> {
        val slugs = mangas.mapNotNull { manga ->
            val path = manga.url.trim('/')
            path.takeIf { it.isNotEmpty() && !it.contains('/') }
        }.distinct()
        if (slugs.isEmpty()) return mangas

        val body = runCatching {
            val restUrl = "$baseUrl/wp-json/wp/v2/posts" +
                "?slug=${slugs.joinToString(",")}&_fields=slug,tags&per_page=100"
            client.get(restUrl).use { it.body?.string().orEmpty() }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return mangas

        val blockedSlugs = runCatching {
            val array = JSONArray(body)
            val blocked = mutableSetOf<String>()
            for (i in 0 until array.length()) {
                val post = array.getJSONObject(i)
                val tags = post.optJSONArray("tags") ?: continue
                for (j in 0 until tags.length()) {
                    if (tags.optInt(j) in nonMangaTagIds) {
                        blocked.add(post.optString("slug"))
                        break
                    }
                }
            }
            blocked
        }.getOrNull() ?: return mangas

        if (blockedSlugs.isEmpty()) return mangas
        return mangas.filter { it.url.trim('/') !in blockedSlugs }
    }

    private suspend fun fetchListing(url: String): MangasPage {
        val document = client.get(url).asJsoup()
        val cards = document.select("div.videos div.video")
            .mapNotNull { it.toSManga() }
            .distinctBy { it.url }
        val mangas = filterNonManga(cards)
        val hasNext = document.selectFirst("ul.paginacao li.next a[href]") != null ||
            document.selectFirst("link[rel=next][href]") != null
        return MangasPage(mangas, hasNext)
    }

    override suspend fun getPopularManga(page: Int): MangasPage =
        fetchListing("$baseUrl/popular/" + if (page > 1) "page/$page/" else "")

    override suspend fun getLatestUpdates(page: Int): MangasPage =
        fetchListing("$baseUrl/ultimos/" + if (page > 1) "page/$page/" else "")

    // --- Filtros (aba Navegar) ---

    private val categoryOptions = arrayOf(
        "Todas" to "",
        "Ahegao" to "category/ahegao",
        "Amigos de Infância" to "category/amigos-de-infancia",
        "Anal" to "category/anal",
        "Biquíni" to "category/biquini",
        "Bissexual" to "category/bissexual",
        "Bondage" to "category/bondage",
        "Boquete" to "category/boquete",
        "Brinquedos Sexuais" to "category/brinquedos-sexuais",
        "Camisinha" to "category/camisinha",
        "Colegial" to "category/colegial",
        "Comédia" to "category/comedia",
        "Controle da Mente" to "category/controle-da-mente",
        "Cosplay" to "category/cosplay",
        "Creampie" to "category/creampie",
        "Crossdressing" to "category/crossdressing",
        "Dark Skin" to "category/dark-skin",
        "Dilf" to "category/dilf",
        "Dona de Casa" to "category/dona-de-casa",
        "Dormindo" to "category/dormindo",
        "Drogas" to "category/drogas",
        "Dupla Penetração" to "category/dupla-penetracao",
        "Elfa" to "category/elfa",
        "Empregada" to "category/empregada",
        "Enfermeira" to "category/enfermeira",
        "Espanhola" to "category/espanhola",
        "Estupro" to "category/estupro",
        "Exibicionismo" to "category/exibicionismo",
        "Femboy" to "category/femboy",
        "Footjob" to "category/footjob",
        "Freira" to "category/freira",
        "Furry" to "category/furry",
        "Futanari" to "category/futanari",
        "Garota Demônio" to "category/garota-demonio",
        "Gender Bender" to "category/gender-bender",
        "Gordinha" to "category/gordinha",
        "Gravidez" to "category/gravidez",
        "Grupal" to "category/grupal",
        "Gyaru" to "category/gyaru",
        "Harém" to "category/harem",
        "Humilhação" to "category/humilhacao",
        "Incesto" to "category/incesto",
        "Inseki" to "category/inseki",
        "Lingerie" to "category/lingerie",
        "Maiô" to "category/maio",
        "Masturbação" to "category/masturbacao",
        "Meia-Calça" to "category/meia-calca",
        "Milf" to "category/milf",
        "Militar" to "category/militar",
        "Natal" to "category/natal",
        "Netorare" to "category/netorare",
        "Paizuri" to "category/paizuri",
        "Pau Grande" to "category/pau-grande",
        "Peitinhos" to "category/peitinhos",
        "Peitões" to "category/peitoes",
        "Pelos Pubianos" to "category/pelos-pubianos",
        "Policial" to "category/policial",
        "Primos" to "category/primos",
        "Professor" to "category/professor",
        "Professora" to "category/professora",
        "Prostituição" to "category/prostituicao",
        "Raio-X" to "category/raio-x",
        "Romance" to "category/romance",
        "Sexo Anal" to "category/sexo-anal",
        "Sexo em Público" to "category/sexo-em-publico",
        "Sexo Grupal" to "category/sexo-grupal",
        "Succubus" to "category/succubus",
        "Suor" to "category/suor",
        "Tentáculos" to "category/tentaculos",
        "Tomboy" to "category/tomboy",
        "Tomgirl" to "category/tomgirl",
        "Trap" to "category/trap",
        "Tsundere" to "category/tsundere",
        "Uncategorized" to "category/uncategorized",
        "Virgem" to "category/virgem",
        "Vizinha" to "category/vizinha",
        "Yandere" to "category/yandere",
        "Yaoi" to "category/yaoi",
        "Yuri" to "category/yuri",
        "Zoofilia" to "category/zoofilia",
        "Óculos" to "category/oculos",
    )

    // Tags de video (animes-hentai, filmes-hentai, hentai-3d) ficam fora: o filtro e so de HQ.
    private val tagOptions = arrayOf(
        "Todas" to "",
        "Doujinshi" to "tag/doujinshi",
        "One-shot" to "tag/one-shot",
        "Sem Censura" to "tag/hentai-sem-censura",
        "Comics" to "tag/comics",
        "Mangá Hentai" to "tag/manga-hentai",
        "Quadrinhos Eróticos" to "tag/quadrinhos-eroticos",
    )

    private val colorOptions = arrayOf(
        "Todas" to "",
        "Colorido" to "cor/colorido",
        "Preto e Branco" to "cor/preto-e-branco",
    )

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filtros do Universo Hentai"),
        SelectFilter("Categoria", categoryOptions),
        SelectFilter("Tag", tagOptions),
        SelectFilter("Cor", colorOptions),
    )

    private fun selectedPath(filters: FilterList, name: String): String =
        filters.filterIsInstance<SelectFilter>()
            .firstOrNull { it.name == name }
            ?.selectedPath()
            .orEmpty()

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val category = selectedPath(filters, "Categoria")
        val tag = selectedPath(filters, "Tag")
        val color = selectedPath(filters, "Cor")
        val q = query.trim()

        // O site aceita uma taxonomia por vez; prioridade: Categoria > Tag > Cor.
        val taxonomy = category.ifEmpty { tag.ifEmpty { color } }
        if (taxonomy.isEmpty() && q.isEmpty()) return getPopularManga(page)

        val url = buildString {
            append(baseUrl)
            if (taxonomy.isNotEmpty()) append("/").append(taxonomy)
            if (page > 1) append("/page/").append(page)
            append("/")
            if (q.isNotEmpty()) append("?s=").append(URLEncoder.encode(q, "UTF-8"))
        }
        return fetchListing(url)
    }

    // --- Detalhes + capitulo ---

    private fun mangaUrlFor(manga: SManga): String {
        val url = manga.url
        return if (url.startsWith("http")) url else "$baseUrl/${url.trimStart('/')}"
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val fullUrl = url.toString()
        if (!isContentUrl(fullUrl)) return null
        val manga = SManga.create().apply { this.url = url.encodedPath }
        return fetchMangaUpdate(manga, emptyList(), true, false).manga.takeIf { it.title.isNotBlank() }
    }

    private fun factLi(document: Document, label: String): Element? =
        document.select("ul.paginaPostItens li").firstOrNull {
            it.text().trim().startsWith("$label:", ignoreCase = true)
        }

    private fun factLinks(document: Document, label: String): List<String> =
        factLi(document, label)?.select("a")
            ?.map { it.text().trim() }
            ?.filter {
                it.isNotEmpty() &&
                    !it.equals("Login", ignoreCase = true) &&
                    !it.equals("Registre-se", ignoreCase = true)
            }
            .orEmpty()

    private fun factText(document: Document, label: String): String =
        factLi(document, label)?.text()?.trim()?.substringAfter(":", "")?.trim().orEmpty()

    private fun findGalleryUrl(document: Document): String? {
        val candidates = buildList {
            document.selectFirst("div.post a[title=Abrir galeria][href]")?.let { add(it.absUrl("href")) }
            document.select("a[href*=/galeria]").forEach { add(it.absUrl("href")) }
        }
        return candidates.firstOrNull { it.isNotBlank() && it.contains("/galeria?id=") }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(mangaUrlFor(manga)).asJsoup()

        val date = parseDate(document)
        val altTitle = document.selectFirst("ul.paginaPostItens li i")?.text()?.trim().orEmpty()
        val pagesCount = factText(document, "Páginas")

        val genres = buildList {
            addAll(factLinks(document, "Categorias"))
            addAll(factLinks(document, "Paródia"))
            addAll(factLinks(document, "Cor"))
            addAll(factLinks(document, "Tags"))
        }.distinct()

        val description = buildList {
            if (altTitle.isNotEmpty()) add(altTitle)
            if (pagesCount.isNotEmpty()) add("Páginas: $pagesCount")
        }.joinToString("\n")

        val cover = document.selectFirst("div.paginaPostThumb img.wp-post-image")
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

        val author = factLinks(document, "Artista").joinToString(", ")
        if (author.isNotEmpty()) updated.author = author

        val chapterList = if (fetchChapters) parseChapters(document, date) else emptyList()
        return SMangaUpdate(updated, chapterList)
    }

    private fun parseChapters(document: Document, date: Long): List<SChapter> {
        // Paginas de video (animes/filmes) nao tem "Abrir galeria" e ficam sem capitulo.
        val galleryHref = findGalleryUrl(document) ?: return emptyList()
        val scanlator = factLinks(document, "Tradutor").joinToString(", ")

        return listOf(
            SChapter.create().apply {
                this.name = "Capítulo único"
                this.url = relativeUrl(galleryHref)
                this.scanlator = scanlator.ifBlank { null }
                this.date_upload = date
                this.chapter_number = 1f
            },
        )
    }

    // --- Paginas ---

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = if (chapter.url.startsWith("http")) chapter.url else "$baseUrl${chapter.url}"
        var document = client.get(chapterUrl).asJsoup()

        if (document.selectFirst("div.galeria-foto") == null) {
            val galleryUrl = findGalleryUrl(document)
            if (galleryUrl != null) document = client.get(galleryUrl).asJsoup()
        }

        val images = document.select("div.galeria-foto img[src]")
            .mapNotNull { img ->
                val raw = img.absUrl("src").ifBlank { img.absUrl("data-src") }
                if (raw.isBlank() || raw.startsWith("data:")) return@mapNotNull null
                val alt = img.attr("alt").trim()
                if (alt.equals("Imagem final", ignoreCase = true)) return@mapNotNull null
                if (raw.substringAfterLast('/').startsWith("Credito-", ignoreCase = true)) return@mapNotNull null
                normalizeImageUrl(raw)
            }
            .distinct()

        return images.mapIndexed { index, imageUrl ->
            Page(index, url = chapterUrl, imageUrl = imageUrl)
        }
    }

    // --- Imagem ---

    override fun imageRequest(page: Page): Request {
        return Request.Builder()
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
