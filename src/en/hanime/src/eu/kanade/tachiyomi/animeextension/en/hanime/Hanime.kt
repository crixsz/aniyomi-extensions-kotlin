package eu.kanade.tachiyomi.animeextension.en.hanime

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.util.parseAs
import extensions.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.Locale

class Hanime : ConfigurableAnimeSource, AnimeHttpSource() {

    override val name = "hanime.tv"

    override val baseUrl = "https://hanime.tv"

    override val lang = "en"

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)

    /** Headers used for stream requests (playlists, segments and AES key). */
    private fun videoHeaders(): Headers = headers.newBuilder()
        .set("Accept", "*/*")
        .set("Referer", "https://player.hanime.tv/")
        .set("Origin", "https://player.hanime.tv")
        .removeAll("Content-Type")
        .build()

    // ── Search API (v11) ───────────────────────────────────────────────

    /** The v11 endpoint returns the whole catalogue in one response. */
    @Volatile
    private var cachedSearchHits: List<HitsModel>? = null

    @Volatile
    private var cachedSearchHitsTimestamp = 0L

    private val searchCacheMutex = Mutex()

    private suspend fun fetchSearchHits(): List<HitsModel> {
        val now = System.currentTimeMillis()
        cachedSearchHits?.let { cached ->
            if (now - cachedSearchHitsTimestamp < SEARCH_CACHE_TTL_MS) return cached
        }

        return searchCacheMutex.withLock {
            val nowLocked = System.currentTimeMillis()
            cachedSearchHits?.let { cached ->
                if (nowLocked - cachedSearchHitsTimestamp < SEARCH_CACHE_TTL_MS) return@withLock cached
            }

            val signature = HanimeSignature.generate()
            val searchHeaders = headers.newBuilder().apply {
                add("x-signature-version", "web2")
                add("x-signature", signature.signature)
                add("x-time", signature.time)
                add("x-csrf-token", "null")
            }.build()

            val result = client.newCall(GET(SEARCH_URL, searchHeaders)).await().use { response ->
                response.body.string().ifEmpty { "{}" }.parseAs<SearchResponse>().data
            }

            cachedSearchHits = result
            cachedSearchHitsTimestamp = System.currentTimeMillis()
            result
        }
    }

    // ── Popular / Search / Latest ──────────────────────────────────────

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        return paginateHits(fetchSearchHits(), page, orderBy = "likes", ordering = "desc")
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val (includedTags, blackListedTags, brands, tagsMode, orderBy, ordering) = getSearchParameters(filters)
        return paginateHits(
            hits = fetchSearchHits(),
            page = page,
            query = query,
            includedTags = includedTags,
            blackListedTags = blackListedTags,
            brands = brands,
            tagsMode = tagsMode,
            orderBy = orderBy,
            ordering = ordering,
        )
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        return paginateHits(fetchSearchHits(), page, orderBy = "created_at_unix", ordering = "desc")
    }

    override fun popularAnimeRequest(page: Int): Request = throw UnsupportedOperationException()

    override fun popularAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request =
        throw UnsupportedOperationException()

    override fun searchAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()

    override fun latestUpdatesParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    // ── Hit parsing & pagination ───────────────────────────────────────

    private fun parseHitsToAnimeList(hits: List<HitsModel>): List<SAnime> =
        hits.groupBy { getTitle(it.name) }.map { (_, items) -> items.first() }.map { item ->
            SAnime.create().apply {
                title = getTitle(item.name)
                thumbnail_url = item.coverUrl
                author = item.brand
                description = item.description?.replace(HTML_TAG_REGEX, "")
                status = SAnime.UNKNOWN
                genre = item.tags.joinToString { it }
                initialized = true
                setUrlWithoutDomain("$baseUrl/videos/hentai/${item.slug}")
            }
        }

    private fun paginateHits(
        hits: List<HitsModel>,
        page: Int,
        query: String = "",
        includedTags: List<String> = emptyList(),
        blackListedTags: List<String> = emptyList(),
        brands: List<String> = emptyList(),
        tagsMode: String = "OR",
        orderBy: String = "likes",
        ordering: String = "desc",
    ): AnimesPage {
        var filtered = hits

        if (query.isNotEmpty()) {
            val lowerQuery = query.lowercase(Locale.US)
            filtered = filtered.filter { hit ->
                hit.name.lowercase(Locale.US).contains(lowerQuery) ||
                    hit.tags.any { tag -> tag.lowercase(Locale.US).contains(lowerQuery) } ||
                    (hit.brand?.lowercase(Locale.US)?.contains(lowerQuery) == true)
            }
        }

        if (includedTags.isNotEmpty()) {
            val lowerTags = includedTags.map { it.lowercase(Locale.US) }
            val isAndMode = tagsMode.equals("and", ignoreCase = true)
            filtered = filtered.filter { hit ->
                if (isAndMode) {
                    lowerTags.all { tag -> hit.tags.any { it.lowercase(Locale.US) == tag } }
                } else {
                    lowerTags.any { tag -> hit.tags.any { it.lowercase(Locale.US) == tag } }
                }
            }
        }

        if (blackListedTags.isNotEmpty()) {
            val lowerBlacklist = blackListedTags.map { it.lowercase(Locale.US) }
            filtered = filtered.filterNot { hit ->
                lowerBlacklist.any { tag -> hit.tags.any { it.lowercase(Locale.US) == tag } }
            }
        }

        if (brands.isNotEmpty()) {
            val lowerBrands = brands.map { it.lowercase(Locale.US) }
            filtered = filtered.filter { hit -> hit.brand?.lowercase(Locale.US) in lowerBrands }
        }

        val sorted = if (orderBy == "random") {
            val seed = if (cachedSearchHitsTimestamp != 0L) cachedSearchHitsTimestamp else 1337L
            val shuffled = filtered.distinctBy { getTitle(it.name) }.shuffled(kotlin.random.Random(seed))
            if (ordering == "asc") shuffled.reversed() else shuffled
        } else {
            val comparator: Comparator<HitsModel> = when (orderBy) {
                "views" -> compareByDescending { it.views ?: 0L }
                "likes" -> compareByDescending { it.likes ?: 0L }
                "created_at_unix", "published_at_unix" -> compareByDescending { it.createdAtUnix ?: 0L }
                "released_at_unix" -> compareByDescending { it.releasedAtUnix ?: 0L }
                "title_sortable" -> compareByDescending { it.name.lowercase(Locale.US) }
                else -> compareByDescending { it.likes ?: 0L }
            }
            val sortedList = if (ordering == "asc") filtered.sortedWith(comparator.reversed()) else filtered.sortedWith(comparator)
            sortedList.distinctBy { getTitle(it.name) }
        }

        val fromIndex = (page - 1) * PAGE_SIZE
        val toIndex = minOf(fromIndex + PAGE_SIZE, sorted.size)
        val pageItems = if (fromIndex < sorted.size) sorted.subList(fromIndex, toIndex) else emptyList()

        return AnimesPage(parseHitsToAnimeList(pageItems), toIndex < sorted.size)
    }

    private fun getTitle(title: String): String {
        val trimmed = title.trim()
        if (trimmed.contains(" Ep ")) return trimmed.split(" Ep ")[0].trim()

        val match = EPISODE_SUFFIX_REGEX.find(trimmed) ?: return trimmed
        val beforeNumber = trimmed.substring(0, match.range.first)
        return when {
            beforeNumber.trimEnd().endsWith("Season", ignoreCase = true) -> trimmed
            PREFIX_REGEX.containsMatchIn(beforeNumber) -> trimmed
            else -> beforeNumber.trim()
        }
    }

    private fun formatEpisodeTitle(rawName: String?, seriesName: String, index: Int, format: String): String {
        val fallback = "Episode ${index + 1}"
        if (rawName == null) return fallback
        if (format == "full") return rawName

        val trimmed = rawName.trim()
        val seasonMatch = SEASON_PATTERN_REGEX.find(trimmed)
        if (seasonMatch != null) return "Season ${seasonMatch.groupValues[1]} - $fallback"

        val epMatch = EP_PATTERN_REGEX.find(trimmed)
        if (epMatch != null) return "Episode ${epMatch.groupValues[1]}"

        val numMatch = TRAILING_NUMBER_REGEX.find(trimmed)
        if (numMatch != null) {
            val beforeNumber = trimmed.substring(0, numMatch.range.first)
            if (beforeNumber.trim().equals(seriesName, ignoreCase = true)) {
                return "Episode ${numMatch.groupValues[1]}"
            }
        }
        return trimmed
    }

    // ── Anime details ──────────────────────────────────────────────────

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        fetchSearchHits()
        return buildAnimeFromSlug(extractSlugFromUrl(anime.url)) ?: anime
    }

    override fun animeDetailsParse(response: Response): SAnime = throw UnsupportedOperationException()

    private fun buildAnimeFromSlug(slug: String): SAnime? {
        val hit = cachedSearchHits?.firstOrNull { it.slug == slug } ?: return null
        return SAnime.create().apply {
            title = getTitle(hit.name)
            thumbnail_url = hit.coverUrl
            author = hit.brand
            description = hit.description?.replace(HTML_TAG_REGEX, "")
            status = SAnime.UNKNOWN
            genre = hit.tags.joinToString { it }
            initialized = true
            setUrlWithoutDomain("$baseUrl/videos/hentai/${hit.slug}")
        }
    }

    // ── Episodes ───────────────────────────────────────────────────────

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val hits = fetchSearchHits()
        val slug = extractSlugFromUrl(anime.url)
        val current = hits.firstOrNull { it.slug == slug } ?: return listOf(singleEpisode(slug, anime.title))

        val seriesName = getTitle(current.name)
        val titleFormat = preferences.getString(PREF_EP_TITLE_FORMAT_KEY, PREF_EP_TITLE_FORMAT_DEFAULT)
            ?: PREF_EP_TITLE_FORMAT_DEFAULT

        return hits
            .filter { getTitle(it.name) == seriesName }
            .sortedByDescending { it.createdAtUnix ?: it.releasedAtUnix ?: 0L }
            .mapIndexed { idx, hit ->
                SEpisode.create().apply {
                    episode_number = parseEpisodeNumber(hit.name, seriesName, idx + 1)
                    name = formatEpisodeTitle(hit.name, seriesName, idx, titleFormat)
                    date_upload = (hit.createdAtUnix ?: hit.releasedAtUnix ?: 0L) * 1000
                    setUrlWithoutDomain("$baseUrl/videos/hentai/${hit.slug}")
                }
            }
    }

    private fun singleEpisode(slug: String, seriesName: String): SEpisode = SEpisode.create().apply {
        episode_number = 1f
        name = seriesName
        setUrlWithoutDomain("$baseUrl/videos/hentai/$slug")
    }

    override fun episodeListParse(response: Response): List<SEpisode> = throw UnsupportedOperationException()

    // ── Videos ─────────────────────────────────────────────────────────

    override suspend fun getVideoList(episode: SEpisode): List<Video> = fetchHandshakeVideos(extractSlugFromUrl(episode.url))

    private suspend fun fetchHandshakeVideos(slug: String): List<Video> {
        val signature = HanimeSignature.generate()
        val payload = buildJsonObject {
            put("timestamp_unix", signature.time.toLong())
            put("directive", "htv_player_handshake")
            put("slug", slug)
        }.toString()
        val token = HandshakeCipher.seal(payload)

        val requestHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Content-Type", "application/json")
            .set("x-signature-version", "web2")
            .set("x-signature", signature.signature)
            .set("x-time", signature.time)
            .set("x-csrf-token", "null")
            .build()

        val requestBody = """{"token":"$token"}""".toRequestBody("application/json".toMediaType())

        return client.newCall(POST("$AUTH_BASE_URL/api/v11/handshake", requestHeaders, requestBody))
            .await()
            .use { response ->
                if (!response.isSuccessful) return emptyList()
                val xToken = response.header("x-token").orEmpty()
                if (xToken.isEmpty()) return emptyList()

                val manifest = HandshakeCipher.open(xToken).parseAs<HandshakePayload>()
                val playerHeaders = videoHeaders()
                withContext(Dispatchers.IO) {
                    manifest.sources
                        .filter { it.kind == "normal" && it.src.isNotBlank() }
                        .flatMap { stream ->
                            val streamUrl = resolveSourceUrl(stream.src)
                            runCatching {
                                playlistUtils.extractFromHls(
                                    playlistUrl = streamUrl,
                                    referer = "https://player.hanime.tv/",
                                    masterHeaders = playerHeaders,
                                    videoHeaders = playerHeaders,
                                    videoNameGen = { quality ->
                                        if (quality == "Video") "${stream.height ?: 0}p" else quality
                                    },
                                )
                            }.getOrElse {
                                listOf(
                                    Video(
                                        streamUrl,
                                        stream.label ?: "${stream.height ?: "?"}p",
                                        streamUrl,
                                        playerHeaders,
                                    ),
                                )
                            }
                        }
                }
            }
    }

    private fun resolveSourceUrl(src: String): String =
        if (src.startsWith("http")) src else baseUrl.trimEnd('/') + src

    override fun List<Video>.sort(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return this.sortedWith(
            compareBy(
                { it.quality.contains(quality) },
                { QUALITY_RESOLUTION_REGEX.find(it.quality)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    // ── URL helpers ────────────────────────────────────────────────────

    private fun extractSlugFromUrl(url: String): String = when {
        url.contains("id=") -> url.substringAfter("id=").substringBefore("&")
        else -> url.substringBefore("?").substringAfterLast("/")
    }

    // Filters
    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        TagList(getTags()),
        BrandList(getBrands()),
        SortFilter(sortableList.map { it.first }.toTypedArray()),
        TagInclusionMode(),
    )

    internal class Tag(val id: String, name: String) : AnimeFilter.TriState(name)
    internal class Brand(val id: String, name: String) : AnimeFilter.CheckBox(name)
    private class TagList(tags: List<Tag>) : AnimeFilter.Group<Tag>("Tags", tags)
    private class BrandList(brands: List<Brand>) : AnimeFilter.Group<Brand>("Brands", brands)
    private class TagInclusionMode : AnimeFilter.Select<String>("Included tags mode", arrayOf("And", "Or"), 0)

    private fun getSearchParameters(filters: AnimeFilterList): SearchParameters {
        val includedTags = mutableListOf<String>()
        val blackListedTags = mutableListOf<String>()
        val brands = mutableListOf<String>()
        var tagsMode = "AND"
        var orderBy = "likes"
        var ordering = "desc"
        filters.forEach { filter ->
            when (filter) {
                is TagList -> {
                    filter.state.forEach { tag ->
                        if (tag.isIncluded()) {
                            includedTags.add(tag.id.lowercase(Locale.US))
                        } else if (tag.isExcluded()) {
                            blackListedTags.add(tag.id.lowercase(Locale.US))
                        }
                    }
                }
                is TagInclusionMode -> {
                    tagsMode = filter.values[filter.state].uppercase(Locale.US)
                }
                is SortFilter -> {
                    if (filter.state != null) {
                        val query = sortableList[filter.state!!.index].second
                        ordering = if (filter.state!!.ascending) "asc" else "desc"
                        orderBy = query
                    }
                }
                is BrandList -> {
                    filter.state.forEach { brand ->
                        if (brand.state) brands.add(brand.id.lowercase(Locale.US))
                    }
                }
                else -> {}
            }
        }
        return SearchParameters(includedTags, blackListedTags, brands, tagsMode, orderBy, ordering)
    }

    private fun getBrands() = listOf(
        Brand("37c-Binetsu", "37c-binetsu"),
        Brand("Adult Source Media", "adult-source-media"),
        Brand("Ajia-Do", "ajia-do"),
        Brand("Almond Collective", "almond-collective"),
        Brand("Alpha Polis", "alpha-polis"),
        Brand("Ameliatie", "ameliatie"),
        Brand("Amour", "amour"),
        Brand("Animac", "animac"),
        Brand("Antechinus", "antechinus"),
        Brand("APPP", "appp"),
        Brand("Arms", "arms"),
        Brand("Bishop", "bishop"),
        Brand("Blue Eyes", "blue-eyes"),
        Brand("BOMB! CUTE! BOMB!", "bomb-cute-bomb"),
        Brand("Bootleg", "bootleg"),
        Brand("BreakBottle", "breakbottle"),
        Brand("BugBug", "bugbug"),
        Brand("Bunnywalker", "bunnywalker"),
        Brand("Celeb", "celeb"),
        Brand("Central Park Media", "central-park-media"),
        Brand("ChiChinoya", "chichinoya"),
        Brand("Chocolat", "chocolat"),
        Brand("ChuChu", "chuchu"),
        Brand("Circle Tribute", "circle-tribute"),
        Brand("CoCoans", "cocoans"),
        Brand("Collaboration Works", "collaboration-works"),
        Brand("Comet", "comet"),
        Brand("Comic Media", "comic-media"),
        Brand("Cosmos", "cosmos"),
        Brand("Cranberry", "cranberry"),
        Brand("Crimson", "crimson"),
        Brand("D3", "d3"),
        Brand("Daiei", "daiei"),
        Brand("demodemon", "demodemon"),
        Brand("Digital Works", "digital-works"),
        Brand("Discovery", "discovery"),
        Brand("Dollhouse", "dollhouse"),
        Brand("EBIMARU-DO", "ebimaru-do"),
        Brand("Echo", "echo"),
        Brand("ECOLONUN", "ecolonun"),
        Brand("Edge", "edge"),
        Brand("Erozuki", "erozuki"),
        Brand("evee", "evee"),
        Brand("FINAL FUCK 7", "final-fuck-7"),
        Brand("Five Ways", "five-ways"),
        Brand("Friends Media Station", "friends-media-station"),
        Brand("Front Line", "front-line"),
        Brand("fruit", "fruit"),
        Brand("Godoy", "godoy"),
        Brand("GOLD BEAR", "gold-bear"),
        Brand("gomasioken", "gomasioken"),
        Brand("Green Bunny", "green-bunny"),
        Brand("Groover", "groover"),
        Brand("Hoods Entertainment", "hoods-entertainment"),
        Brand("Hot Bear", "hot-bear"),
        Brand("Hykobo", "hykobo"),
        Brand("IRONBELL", "ironbell"),
        Brand("Ivory Tower", "ivory-tower"),
        Brand("J.C.", "j-c"),
        Brand("Jellyfish", "jellyfish"),
        Brand("Jewel", "jewel"),
        Brand("Jumondo", "jumondo"),
        Brand("kate_sai", "kate_sai"),
        Brand("KENZsoft", "kenzsoft"),
        Brand("King Bee", "king-bee"),
        Brand("Kitty Media", "kitty-media"),
        Brand("Knack", "knack"),
        Brand("Kuril", "kuril"),
        Brand("L.", "l"),
        Brand("Lemon Heart", "lemon-heart"),
        Brand("Lilix", "lilix"),
        Brand("Lune Pictures", "lune-pictures"),
        Brand("Magic Bus", "magic-bus"),
        Brand("Magin Label", "magin-label"),
        Brand("Majin Petit", "majin-petit"),
        Brand("Marigold", "marigold"),
        Brand("Mary Jane", "mary-jane"),
        Brand("MediaBank", "mediabank"),
        Brand("Media Blasters", "media-blasters"),
        Brand("Metro Notes", "metro-notes"),
        Brand("Milky", "milky"),
        Brand("MiMiA Cute", "mimia-cute"),
        Brand("Moon Rock", "moon-rock"),
        Brand("Moonstone Cherry", "moonstone-cherry"),
        Brand("Mousou Senka", "mousou-senka"),
        Brand("MS Pictures", "ms-pictures"),
        Brand("Muse", "muse"),
        Brand("N43", "n43"),
        Brand("Nihikime no Dozeu", "nihikime-no-dozeu"),
        Brand("Nikkatsu Video", "nikkatsu-video"),
        Brand("nur", "nur"),
        Brand("NuTech Digital", "nutech-digital"),
        Brand("Obtain Future", "obtain-future"),
        Brand("Otodeli", "otodeli"),
        Brand("@ OZ", "oz"),
        Brand("Pashmina", "pashmina"),
        Brand("Passione", "passione"),
        Brand("Peach Pie", "peach-pie"),
        Brand("Pinkbell", "pinkbell"),
        Brand("Pink Pineapple", "pink-pineapple"),
        Brand("Pix", "pix"),
        Brand("Pixy Soft", "pixy-soft"),
        Brand("Pocomo Premium", "pocomo-premium"),
        Brand("PoRO", "poro"),
        Brand("Project No.9", "project-no-9"),
        Brand("Pumpkin Pie", "pumpkin-pie"),
        Brand("Queen Bee", "queen-bee"),
        Brand("Rabbit Gate", "rabbit-gate"),
        Brand("sakamotoJ", "sakamotoj"),
        Brand("Sakura Purin", "sakura-purin"),
        Brand("SANDWICHWORKS", "sandwichworks"),
        Brand("Schoolzone", "schoolzone"),
        Brand("seismic", "seismic"),
        Brand("SELFISH", "selfish"),
        Brand("Seven", "seven"),
        Brand("Shadow Prod. Co.", "shadow-prod-co"),
        Brand("Shelf", "shelf"),
        Brand("Shinyusha", "shinyusha"),
        Brand("ShoSai", "shosai"),
        Brand("Showten", "showten"),
        Brand("SoftCell", "softcell"),
        Brand("Soft on Demand", "soft-on-demand"),
        Brand("SPEED", "speed"),
        Brand("STARGATE3D", "stargate3d"),
        Brand("Studio 9 Maiami", "studio-9-maiami"),
        Brand("Studio Akai Shohosen", "studio-akai-shohosen"),
        Brand("Studio Deen", "studio-deen"),
        Brand("Studio Fantasia", "studio-fantasia"),
        Brand("Studio FOW", "studio-fow"),
        Brand("studio GGB", "studio-ggb"),
        Brand("Studio Houkiboshi", "studio-houkiboshi"),
        Brand("Studio Zealot", "studio-zealot"),
        Brand("Suiseisha", "suiseisha"),
        Brand("Suzuki Mirano", "suzuki-mirano"),
        Brand("SYLD", "syld"),
        Brand("TDK Core", "tdk-core"),
        Brand("t japan", "t-japan"),
        Brand("TNK", "tnk"),
        Brand("TOHO", "toho"),
        Brand("Toranoana", "toranoana"),
        Brand("T-Rex", "t-rex"),
        Brand("Triangle", "triangle"),
        Brand("Trimax", "trimax"),
        Brand("TYS Work", "tys-work"),
        Brand("U-Jin", "u-jin"),
        Brand("Umemaro-3D", "umemaro-3d"),
        Brand("Union Cho", "union-cho"),
        Brand("Valkyria", "valkyria"),
        Brand("Vanilla", "vanilla"),
        Brand("White Bear", "white-bear"),
        Brand("X City", "x-city"),
        Brand("yosino", "yosino"),
        Brand("Y.O.U.C.", "y-o-u-c"),
        Brand("ZIZ", "ziz"),
    )

    private fun getTags() = listOf(
        Tag("3D", "3D"),
        Tag("AHEGAO", "AHEGAO"),
        Tag("ANAL", "ANAL"),
        Tag("BDSM", "BDSM"),
        Tag("BIG BOOBS", "BIG BOOBS"),
        Tag("BLOW JOB", "BLOW JOB"),
        Tag("BONDAGE", "BONDAGE"),
        Tag("BOOB JOB", "BOOB JOB"),
        Tag("CENSORED", "CENSORED"),
        Tag("COMEDY", "COMEDY"),
        Tag("COSPLAY", "COSPLAY"),
        Tag("CREAMPIE", "CREAMPIE"),
        Tag("DARK SKIN", "DARK SKIN"),
        Tag("FACIAL", "FACIAL"),
        Tag("FANTASY", "FANTASY"),
        Tag("FILMED", "FILMED"),
        Tag("FOOT JOB", "FOOT JOB"),
        Tag("FUTANARI", "FUTANARI"),
        Tag("GANGBANG", "GANGBANG"),
        Tag("GLASSES", "GLASSES"),
        Tag("HAND JOB", "HAND JOB"),
        Tag("HAREM", "HAREM"),
        Tag("HD", "HD"),
        Tag("HORROR", "HORROR"),
        Tag("INCEST", "INCEST"),
        Tag("INFLATION", "INFLATION"),
        Tag("LACTATION", "LACTATION"),
        Tag("LOLI", "LOLI"),
        Tag("MAID", "MAID"),
        Tag("MASTURBATION", "MASTURBATION"),
        Tag("MILF", "MILF"),
        Tag("MIND BREAK", "MIND BREAK"),
        Tag("MIND CONTROL", "MIND CONTROL"),
        Tag("MONSTER", "MONSTER"),
        Tag("NEKOMIMI", "NEKOMIMI"),
        Tag("NTR", "NTR"),
        Tag("NURSE", "NURSE"),
        Tag("ORGY", "ORGY"),
        Tag("PLOT", "PLOT"),
        Tag("POV", "POV"),
        Tag("PREGNANT", "PREGNANT"),
        Tag("PUBLIC SEX", "PUBLIC SEX"),
        Tag("RAPE", "RAPE"),
        Tag("REVERSE RAPE", "REVERSE RAPE"),
        Tag("RIMJOB", "RIMJOB"),
        Tag("SCAT", "SCAT"),
        Tag("SCHOOL GIRL", "SCHOOL GIRL"),
        Tag("SHOTA", "SHOTA"),
        Tag("SOFTCORE", "SOFTCORE"),
        Tag("SWIMSUIT", "SWIMSUIT"),
        Tag("TEACHER", "TEACHER"),
        Tag("TENTACLE", "TENTACLE"),
        Tag("THREESOME", "THREESOME"),
        Tag("TOYS", "TOYS"),
        Tag("TRAP", "TRAP"),
        Tag("TSUNDERE", "TSUNDERE"),
        Tag("UGLY BASTARD", "UGLY BASTARD"),
        Tag("UNCENSORED", "UNCENSORED"),
        Tag("VANILLA", "VANILLA"),
        Tag("VIRGIN", "VIRGIN"),
        Tag("WATERSPORTS", "WATERSPORTS"),
        Tag("X-RAY", "X-RAY"),
        Tag("YAOI", "YAOI"),
        Tag("YURI", "YURI"),
    )

    private val sortableList = listOf(
        Pair("Uploads", "created_at_unix"),
        Pair("Views", "views"),
        Pair("Likes", "likes"),
        Pair("Release", "released_at_unix"),
        Pair("Alphabetical", "title_sortable"),
        Pair("Random", "random"),
    )

    class SortFilter(sortables: Array<String>) : AnimeFilter.Sort("Sort", sortables, Selection(2, false))

    // Preferences
    companion object {
        private const val SEARCH_URL = "https://guest.freeanimehentai.net/api/v11/search_hvs"
        private const val AUTH_BASE_URL = "https://auth.hanime.tv"

        private const val PAGE_SIZE = 24
        private const val SEARCH_CACHE_TTL_MS = 10 * 60 * 1000L

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val QUALITY_LIST = arrayOf("1080p", "720p", "480p", "360p")

        private const val PREF_EP_TITLE_FORMAT_KEY = "episode_title_format"
        private const val PREF_EP_TITLE_FORMAT_DEFAULT = "clean"

        private val HTML_TAG_REGEX by lazy { Regex("<[^>]*>") }
        private val EPISODE_SUFFIX_REGEX by lazy { Regex("""\s(\d{1,3})$""") }
        private val SEASON_PATTERN_REGEX by lazy { Regex("""\s+Season\s+(\d{1,3})$""", RegexOption.IGNORE_CASE) }
        private val EP_PATTERN_REGEX by lazy { Regex("""\s+Ep\s+(\d{1,3})$""", RegexOption.IGNORE_CASE) }
        private val TRAILING_NUMBER_REGEX by lazy { Regex("""\s+(\d{1,3})$""") }
        private val PREFIX_REGEX by lazy { Regex("""[\s\-×x]$""", RegexOption.IGNORE_CASE) }
        private val QUALITY_RESOLUTION_REGEX by lazy { Regex("""(\d+)p""") }

        fun parseEpisodeNumber(rawName: String?, seriesName: String, fallback: Int): Float {
            if (rawName == null) return fallback.toFloat()
            val trimmed = rawName.trim()
            if (SEASON_PATTERN_REGEX.containsMatchIn(trimmed)) return fallback.toFloat()
            EP_PATTERN_REGEX.find(trimmed)?.let { return it.groupValues[1].toFloat() }
            TRAILING_NUMBER_REGEX.find(trimmed)?.let { match ->
                val beforeNumber = trimmed.substring(0, match.range.first)
                if (beforeNumber.trim().equals(seriesName, ignoreCase = true)) {
                    return match.groupValues[1].toFloat()
                }
            }
            return fallback.toFloat()
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }
        screen.addPreference(videoQualityPref)

        val episodeTitlePref = ListPreference(screen.context).apply {
            key = PREF_EP_TITLE_FORMAT_KEY
            title = "Episode title format"
            entries = arrayOf("Clean (Episode N)", "Full (Series Name N)")
            entryValues = arrayOf("clean", "full")
            setDefaultValue(PREF_EP_TITLE_FORMAT_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }
        screen.addPreference(episodeTitlePref)
    }
}
