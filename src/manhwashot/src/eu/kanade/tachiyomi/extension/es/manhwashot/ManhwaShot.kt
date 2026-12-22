package eu.kanade.tachiyomi.extension.es.manhwashot

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import java.net.URLEncoder

class ManhwaShot : HttpSource() {

    override val name = "ManhwaShot"

    override val lang = "es"

    override val baseUrl = "https://manhwashox.org"

    override val supportsLatest = false

    // Mismo cliente que la 1.4.1 (comparte cookies con el WebView de la app),
    // más el interceptor de páginas protegidas.
    override val client: OkHttpClient = network.cloudflareClient.newBuilder()
        .addInterceptor(ProtectedPages.Interceptor({ origin }) { headers })
        .build()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    /**
     * Dominio real del sitio. ManhwaShot cambia de dominio a menudo (manhwashot.lat →
     * manhwashots.com → manhwashox.org) y redirige el antiguo con un 301. OkHttp sigue
     * esas redirecciones en las páginas, pero no en las llamadas POST de las páginas
     * protegidas; por eso se recuerda el dominio final de la última respuesta y se usa
     * para la API. Así una mudanza futura no rompe la extensión.
     */
    @Volatile
    private var origin: String = baseUrl

    // ===== Catálogo =====

    override fun popularMangaRequest(page: Int): Request = get(catalogueUrl(page))

    override fun popularMangaParse(response: Response): MangasPage = parseCatalogue(response)

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request =
        get(catalogueUrl(page, query))

    override fun searchMangaParse(response: Response): MangasPage = parseCatalogue(response)

    override fun latestUpdatesRequest(page: Int): Request =
        throw UnsupportedOperationException("No hay un listado independiente de novedades.")

    override fun latestUpdatesParse(response: Response): MangasPage =
        throw UnsupportedOperationException("No utilizado.")

    // ===== Serie y capítulos =====

    override fun mangaDetailsParse(response: Response): SManga {
        val html = html(response)
        val data = InitialData.from(html)
        if (data != null && data.page == "series") {
            val d = data.details()
            return SManga.create().apply {
                url = d.url
                title = d.title
                thumbnail_url = d.cover
                description = d.description
                genre = d.genre
                status = d.status
                initialized = true
            }
        }
        checkData(data, html, response)
        return toManga(ManhwaShotParser.details(Jsoup.parse(html, response.request.url.toString())))
            .apply { initialized = true }
    }

    override fun chapterListParse(response: Response): List<SChapter> {
        val html = html(response)
        val data = InitialData.from(html)
        if (data != null && data.page == "series") {
            val chapters = data.chapters()
            require(chapters.isNotEmpty()) { "No se encontraron capítulos; abre la fuente en el navegador integrado." }
            return chapters.map { chapter ->
                SChapter.create().apply {
                    url = chapter.url
                    name = "Capítulo ${chapter.number}"
                    chapter_number = chapter.number.toFloat()
                    date_upload = chapter.date
                    scanlator = when (chapter.level) {
                        "login" -> "🔒 Requiere iniciar sesión"
                        "vip" -> "👑 Solo VIP"
                        else -> null
                    }
                }
            }
        }
        checkData(data, html, response)
        // Formato anterior (HTML).
        val doc = Jsoup.parse(html, response.request.url.toString())
        // Fecha exacta de subida (mapa "dates" de la ficha); si falta, la aproximada de "hace X días".
        val dates = runCatching { ReaderData.chapterDates(html) }.getOrDefault(emptyMap())
        return ManhwaShotParser.chapters(doc).map { chapter ->
            SChapter.create().apply {
                url = chapter.url
                name = chapter.name
                chapter_number = chapter.number
                date_upload = dates[chapter.url.trimEnd('/').substringAfterLast("capitulo-")] ?: chapter.date
            }
        }
    }

    // ===== Páginas =====

    override fun pageListParse(response: Response): List<Page> {
        val location = response.request.url.toString()
        val html = html(response)

        // Formato actual: datos del lector en el JSON initial-data.
        val initial = InitialData.from(html)
        if (initial != null && initial.page == "chapter") return readerPages(initial.reader())
        checkData(initial, html, response)

        // Formato anterior (HTML / datos de Next.js).
        val doc = Jsoup.parse(html, location)

        // 1) Capítulos libres: <img> normales, igual que en la 1.4.1.
        val images = ManhwaShotParser.pages(doc)
        if (images.isNotEmpty()) return images.mapIndexed { i, url -> Page(i, "", url) }

        val data = ReaderData.extract(html)
            ?: throw IllegalArgumentException(NO_IMAGES)

        // 2) Lista de imágenes dentro de los datos del lector.
        val listed = data.images.filter { it.isNotBlank() }.map { ProtectedPages.absolute(origin, it) }
        if (listed.isNotEmpty()) return listed.mapIndexed { i, url -> Page(i, "", url) }

        // 3) Páginas protegidas (usuario con sesión).
        if ((data.pgUrls.isNotEmpty() || data.pgCount > 0) && data.postId > 0 && data.num.isNotEmpty()) {
            val pages = if (data.pgUrls.isNotEmpty()) {
                ProtectedPages.Urls(data.pgUrls.map { ProtectedPages.absolute(origin, it) }, data.pgKey)
            } else {
                ProtectedPages.parseUrls(
                    client.newCall(ProtectedPages.urlsRequest(origin, headers, data.postId, data.num)).execute(),
                    origin,
                )
            }
            return pages.urls.mapIndexed { i, url ->
                Page(i, "", ProtectedPages.encode(url, ProtectedPages.Ref(data.postId, data.num, i, pages.key)))
            }
        }

        // 4) Bloqueado y sin sesión.
        if (data.locked) throw IllegalArgumentException(ProtectedPages.LOGIN_REQUIRED)

        throw IllegalArgumentException(NO_IMAGES)
    }

    private fun readerPages(data: InitialData.Reader): List<Page> {
        // 1) Capítulo libre: imágenes directas.
        val images = data.images.map { ProtectedPages.absolute(origin, it) }
        if (images.isNotEmpty()) return images.mapIndexed { i, url -> Page(i, "", url) }

        // 2) Páginas protegidas (usuario con sesión).
        if ((data.pgUrls.isNotEmpty() || data.pgCount > 0) && data.postId > 0 && data.num.isNotEmpty()) {
            val pages = if (data.pgUrls.isNotEmpty()) {
                ProtectedPages.Urls(data.pgUrls.map { ProtectedPages.absolute(origin, it) }, data.pgKey)
            } else {
                ProtectedPages.parseUrls(
                    client.newCall(ProtectedPages.urlsRequest(origin, headers, data.postId, data.num)).execute(),
                    origin,
                )
            }
            return pages.urls.mapIndexed { i, url ->
                Page(i, "", ProtectedPages.encode(url, ProtectedPages.Ref(data.postId, data.num, i, pages.key)))
            }
        }

        // 3) Bloqueado.
        if (!data.allowed || data.lockLevel.isNotEmpty()) {
            throw IllegalArgumentException(
                when {
                    data.banned -> "ManhwaShot ha bloqueado tu cuenta para este capítulo."
                    data.lockLevel == "vip" -> VIP_REQUIRED
                    else -> ProtectedPages.LOGIN_REQUIRED
                },
            )
        }
        throw IllegalArgumentException(NO_IMAGES)
    }

    override fun imageUrlParse(response: Response): String =
        throw UnsupportedOperationException("Las páginas contienen la URL de imagen.")

    // ===== Utilidades =====

    private fun catalogueUrl(page: Int, query: String = ""): String =
        "$baseUrl/explorar/" +
            (if (page > 1) "page/$page/" else "") +
            (if (query.isNotBlank()) "?q=" + URLEncoder.encode(query, "UTF-8") else "")

    private fun get(url: String): Request = Request.Builder().url(url).headers(headers).get().build()

    private fun html(response: Response): String {
        val url = response.request.url
        val defaultPort = if (url.scheme == "https") 443 else 80
        origin = "${url.scheme}://${url.host}" + if (url.port != defaultPort) ":${url.port}" else ""
        return response.body?.string() ?: throw IllegalStateException("Respuesta vacía.")
    }

    /**
     * Si la página trae el JSON pero de otro tipo (p. ej. "not-found"), o es la
     * verificación de Cloudflare, se avisa con un mensaje claro.
     */
    private fun checkData(data: InitialData?, html: String, response: Response) {
        ManhwaShotParser.checkProtection(Jsoup.parse(html, response.request.url.toString()))
        if (data != null) {
            throw IllegalArgumentException(
                "ManhwaShot devolvió una página inesperada (\"${data.page}\"). Ábrela en WebView para comprobarla.",
            )
        }
    }

    private fun parseCatalogue(response: Response): MangasPage {
        val html = html(response)
        val data = InitialData.from(html)
        if (data != null && data.page == "explore") {
            val catalogue = data.catalogue()
            return MangasPage(
                catalogue.items.map { item ->
                    SManga.create().apply {
                        url = item.url
                        title = item.title
                        thumbnail_url = item.cover
                    }
                },
                catalogue.hasNext,
            )
        }
        checkData(data, html, response)
        val catalogue = ManhwaShotParser.catalogue(Jsoup.parse(html, response.request.url.toString()))
        return MangasPage(catalogue.mangas.map { toManga(it) }, catalogue.hasNext)
    }

    private fun toManga(item: ManhwaShotParser.Manga): SManga = SManga.create().apply {
        url = item.url
        title = item.title
        thumbnail_url = item.cover
        description = item.description
        genre = item.genre
        status = item.status
    }

    private companion object {
        const val NO_IMAGES = "No se encontraron imágenes; revisa este capítulo en el navegador integrado."
        const val VIP_REQUIRED = "Capítulo adelantado solo para usuarios VIP de ManhwaShot."
    }
}
