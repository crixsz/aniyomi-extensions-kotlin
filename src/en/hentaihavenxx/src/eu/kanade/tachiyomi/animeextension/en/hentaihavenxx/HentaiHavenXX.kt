package eu.kanade.tachiyomi.animeextension.en.hentaihavenxx

import android.app.Application
import android.util.Log
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.ParsedAnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import extensions.utils.getPreferencesLazy
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.Locale
import kotlin.math.roundToLong

class HentaiHavenXX : ConfigurableAnimeSource, ParsedAnimeHttpSource() {

    override val name = "HentaiHavenXX"

    override val baseUrl = "https://hentaihaven.xxx"

    override val lang = "en"

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val context = Injekt.get<Application>()

    override fun headersBuilder(): Headers.Builder {
        return super.headersBuilder()
            .add("Referer", "$baseUrl/")
    }

    // Popular Anime

    override fun popularAnimeSelector(): String = "a[href^=\"/watch/\"]:has(img)"

    override fun popularAnimeRequest(page: Int): Request {
        val url = if (page == 1) {
            "$baseUrl/?m_orderby=rating"
        } else {
            "$baseUrl/page/$page/?m_orderby=rating"
        }
        return GET(url, headers)
    }

    override fun popularAnimeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.attr("href"))
        val img = element.selectFirst("img")
        anime.title = img?.attr("alt")?.ifEmpty { null } ?: element.text()
        anime.thumbnail_url = img?.attr("src").toThumbnailUrl()
            ?: img?.attr("data-src").toThumbnailUrl()
            ?: img?.attr("srcset").firstSrcsetUrl().toThumbnailUrl()
        return anime
    }

    override fun popularAnimeNextPageSelector(): String = "a[href*=\"/page/\"]"

    override fun popularAnimeParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animes = document.select(popularAnimeSelector())
            .mapNotNull {
                try {
                    popularAnimeFromElement(it)
                } catch (e: Exception) {
                    null
                }
            }
            .distinctBy { it.url }

        val hasNextPage = animes.size >= 20
        return AnimesPage(animes, hasNextPage)
    }

    // Latest Updates

    override fun latestUpdatesSelector(): String = popularAnimeSelector()

    override fun latestUpdatesRequest(page: Int): Request {
        val url = if (page == 1) {
            "$baseUrl/?m_orderby=latest"
        } else {
            "$baseUrl/page/$page/?m_orderby=latest"
        }
        return GET(url, headers)
    }

    override fun latestUpdatesFromElement(element: Element): SAnime = popularAnimeFromElement(element)

    override fun latestUpdatesNextPageSelector(): String = popularAnimeNextPageSelector()

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // Search

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val cleanQuery = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        return GET("$baseUrl/api/manga/?search=$cleanQuery&page=$page&per_page=24&live=1&locale=en", headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val body = response.body.string()
        val animes = mutableListOf<SAnime>()
        // Cloudflare challenges and error pages are HTML, not JSON.
        val json = try {
            JSONObject(body)
        } catch (e: Exception) {
            Log.w(TAG, "searchAnimeParse: response is not JSON (${body.length} chars)", e)
            return AnimesPage(emptyList(), false)
        }
        val data = json.optJSONArray("data")
        if (data != null) {
            for (i in 0 until data.length()) {
                val item = data.getJSONObject(i)
                val slug = item.optString("slug")
                val titleObj = item.optJSONObject("title")
                val title = titleObj?.optString("rendered") ?: item.optString("title")
                val meta = item.optJSONObject("meta")
                val thumb = meta?.optString("vraven_remote_thumbnail").toThumbnailUrl(IMAGE_HOST)
                val anime = SAnime.create().apply {
                    this.title = Parser.unescapeEntities(title, false)
                    this.setUrlWithoutDomain("/watch/$slug/")
                    this.thumbnail_url = thumb
                }
                animes.add(anime)
            }
        }
        val totalPages = json.optInt("totalPages", 1)
        val page = response.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        return AnimesPage(animes, page < totalPages)
    }

    override fun searchAnimeSelector() = throw UnsupportedOperationException()
    override fun searchAnimeFromElement(element: Element) = throw UnsupportedOperationException()
    override fun searchAnimeNextPageSelector() = throw UnsupportedOperationException()

    // Details

    override fun animeDetailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        val title = document.selectFirst("h1")?.text()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")
            ?: "Unknown"
        anime.title = title

        val thumbnail = document.selectFirst("meta[property=og:image]")?.attr("content").toThumbnailUrl()
            ?: document.selectFirst("meta[name=twitter:image]")?.attr("content").toThumbnailUrl()
            ?: document.selectFirst("link[rel=preload][as=image][href*=coverlanyvd.org]")
                ?.attr("href").toThumbnailUrl()
            ?: document.selectFirst("img[src*=coverlanyvd.org]")?.attr("src").toThumbnailUrl()
        anime.thumbnail_url = thumbnail

        val description = document.selectFirst("meta[property=og:description]")?.attr("content")
            ?: document.selectFirst("meta[name=description]")?.attr("content")
            ?: document.selectFirst("p")?.text()
        anime.description = description

        val genres = document.select("a[href^=\"/series/\"]")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString()
        anime.genre = genres

        anime.status = SAnime.UNKNOWN
        return anime
    }

    /**
     * Resolves a thumbnail URL scraped from the site into an absolute URL.
     * Returns null for values that would result in a broken cover
     * (empty strings, JSON `null` serialized as "null", data URIs, generic OG images).
     */
    private fun String?.toThumbnailUrl(relativeBase: String = baseUrl): String? {
        val url = this?.trim()?.takeIf {
            it.isNotEmpty() &&
                !it.equals("null", ignoreCase = true) &&
                !it.startsWith("data:") &&
                !it.contains("/opengraph-image")
        } ?: return null

        return when {
            url.startsWith("http://") || url.startsWith("https://") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$relativeBase$url"
            else -> "$relativeBase/$url"
        }
    }

    private fun String?.firstSrcsetUrl(): String? = this
        ?.substringBefore(',')
        ?.trim()
        ?.substringBefore(' ')
        ?.trim()

    // Episodes

    override fun episodeListParse(response: Response): List<SEpisode> {
        Log.d(TAG, "episodeListParse: ${response.request.url}")
        val document = response.asJsoup()
        val episodes = mutableListOf<SEpisode>()
        val currentPath = response.request.url.encodedPath.trimEnd('/')
        val seriesSlug = currentPath.substringAfter("/watch/").substringBefore('/')

        val epLinks = document.select("a[href*=/watch/$seriesSlug/episode-]")
            .map { it.attr("href") }
            .distinct()

        Log.d(TAG, "episodeListParse: seriesSlug=$seriesSlug, found ${epLinks.size} episode link(s): $epLinks")

        if (epLinks.isNotEmpty()) {
            epLinks.forEach { href ->
                val episode = SEpisode.create()
                episode.setUrlWithoutDomain(href)
                val epNum = Regex("""episode-(\d+)""").find(href)?.groupValues?.get(1)?.toFloatOrNull() ?: 1F
                episode.episode_number = epNum
                episode.name = "Episode ${epNum.toInt()}"
                episodes.add(episode)
            }
        } else {
            Log.d(TAG, "episodeListParse: no episode links found, falling back to single episode for $currentPath")
            val episode = SEpisode.create().apply {
                setUrlWithoutDomain(response.request.url.encodedPath)
                name = "Episode 1"
                episode_number = 1F
            }
            episodes.add(episode)
        }

        // The site lists episodes newest-first (e.g. 8 → 1). Aniyomi sorts the
        // player playlist by descending source order, so returning the site order
        // keeps playback ascending (1 → 8) and makes "next" the higher episode.
        return episodes
    }

    override fun episodeListSelector() = throw UnsupportedOperationException()
    override fun episodeFromElement(element: Element) = throw UnsupportedOperationException()

    // Video Extractor

    override fun videoListParse(response: Response): List<Video> {
        val html = response.body.string()
        val videoList = mutableListOf<Video>()

        Log.d(TAG, "videoListParse: episode page ${response.request.url}")
        Log.d(TAG, "videoListParse: episode page body ${html.length} chars")

        val videoHeaders = headersBuilder()
            .set("Referer", "$baseUrl/")
            .build()

        // The episode page embeds the master playlist URL directly in its payload.
        val embeddedMasterUrl = Regex("""indexableSource\\?":\\?"(https?://[^"\\]+\.m3u8)""").find(html)?.groupValues?.get(1)
            ?: Regex("""contentUrl\\?":\\?"(https?://[^"\\]+\.m3u8)""").find(html)?.groupValues?.get(1)
        // Slug is not hex-only (e.g. "creamy-pie-1-720p-v1x"), so match a broad charset.
        val slug = Regex("""\\?"slug\\?":\\?"([A-Za-z0-9\-_]{5,})\\?"""").find(html)?.groupValues?.get(1)

        val masterUrl = embeddedMasterUrl
            ?: slug?.let { "https://master-lengs.org/api/v3/hh/$it/master.m3u8" }

        Log.d(TAG, "videoListParse: slug=$slug, masterUrl=$masterUrl")

        if (masterUrl != null) {
            Log.d(TAG, "videoListParse: requesting master playlist $masterUrl")
            try {
                val playlistRes = client.newCall(GET(masterUrl, videoHeaders)).execute()
                val playlist = playlistRes.body.string()
                Log.d(TAG, "videoListParse: master playlist response code=${playlistRes.code} (${playlist.length} chars):\n$playlist")
                if (playlistRes.isSuccessful) {
                    val masterHttpUrl = masterUrl.toHttpUrlOrNull()
                    // The master playlist keeps video and audio as separate renditions.
                    // Handing the player a variant URL alone plays it silently.
                    val audioTracks = masterHttpUrl?.let { parseAudioTracks(playlist, it) }.orEmpty()
                    Log.d(TAG, "videoListParse: found ${audioTracks.size} audio track(s): ${audioTracks.map { it.url }}")

                    // mpv's HLS demuxer scans this provider's separate audio rendition
                    // from the first segment on seek, which stalls playback for minutes.
                    // A DASH manifest built from the same segments lets mpv seek by
                    // segment index instead. Keep the HLS master below as a fallback.
                    val audioPlaylistUrl = audioTracks.firstOrNull()?.url
                    val dashVariants = masterHttpUrl?.let { parseDashVariants(playlist, it) }.orEmpty()
                    if (audioPlaylistUrl != null && dashVariants.isNotEmpty()) {
                        addDashVideos(videoList, masterUrl, dashVariants, audioPlaylistUrl, videoHeaders)
                    }

                    val separator = "#EXT-X-STREAM-INF:"
                    if (playlist.contains(separator)) {
                        if (audioTracks.isNotEmpty()) {
                            // Side-loading the audio rendition makes the player add it
                            // out of band, which drifts from the video timeline. Passing
                            // the master playlist keeps audio and video muxed by the HLS
                            // demuxer, so playback stays in sync.
                            val bestResolution = playlist.split(separator)
                                .mapNotNull { RESOLUTION_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() }
                                .maxOrNull()
                            val label = if (bestResolution != null) "HLS: Auto (${bestResolution}p)" else "HLS: Auto"
                            Log.d(TAG, "videoListParse: using master playlist with muxed audio as $label")
                            videoList.add(Video(masterUrl, label, masterUrl, headers = videoHeaders))
                        } else {
                            playlist.substringAfter(separator).split(separator).forEach { entry ->
                                val resolution = entry.substringAfter("RESOLUTION=")
                                    .substringAfter("x")
                                    .substringBefore(",")
                                    .substringBefore("\n")
                                    .substringBefore("\r")
                                    .trim()

                                val relUrl = entry.substringAfter("\n").substringBefore("\n").substringBefore("\r").trim()
                                if (relUrl.isNotEmpty()) {
                                    val streamUrl = masterHttpUrl?.resolve(relUrl)?.toString() ?: relUrl
                                    val label = if (resolution.isNotEmpty()) "HLS: ${resolution}p" else "HLS: Auto"
                                    Log.d(TAG, "videoListParse: adding master playlist variant $label -> $streamUrl")
                                    videoList.add(Video(streamUrl, label, streamUrl, headers = videoHeaders))
                                }
                            }
                        }
                    } else {
                        Log.d(TAG, "videoListParse: no variants found, adding master URL as HLS: Auto")
                        videoList.add(Video(masterUrl, "HLS: Auto", masterUrl, headers = videoHeaders))
                    }
                } else {
                    Log.w(TAG, "videoListParse: master playlist request failed with code ${playlistRes.code}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "videoListParse: error fetching master playlist $masterUrl", e)
                videoList.add(Video(masterUrl, "HLS: Auto", masterUrl, headers = videoHeaders))
            }
        }

        if (videoList.isEmpty()) {
            Log.d(TAG, "videoListParse: falling back to API stream extraction")
            val permalinkMatch = Regex("""\\?"permalink\\?":\\?"([^"\\]+)\\?"""").find(html)
            val posterMatch = Regex("""\\?"poster\\?":\\?"([^"\\]+)\\?"""").find(html)
            Log.d(TAG, "videoListParse: permalink=${permalinkMatch?.groupValues?.get(1)}, poster=${posterMatch?.groupValues?.get(1)}")
            if (slug != null && permalinkMatch != null) {
                try {
                    val payload = JSONObject().apply {
                        put("slug", slug)
                        put("permalink", permalinkMatch.groupValues[1])
                        put("poster", posterMatch?.groupValues?.get(1) ?: "")
                    }
                    val reqBody = payload.toString().toRequestBody("application/json".toMediaTypeOrNull())
                    val apiReq = Request.Builder()
                        .url("$baseUrl/api/stream/")
                        .headers(headers)
                        .post(reqBody)
                        .build()
                    Log.d(TAG, "videoListParse: posting to ${apiReq.url} with body $payload")
                    val apiRes = client.newCall(apiReq).execute()
                    val apiBody = apiRes.body.string()
                    Log.d(TAG, "videoListParse: API stream response code=${apiRes.code} (${apiBody.length} chars):\n$apiBody")
                    if (apiRes.isSuccessful) {
                        val apiData = JSONObject(apiBody)
                        val dataObj = apiData.optJSONObject("data")
                        val sources = dataObj?.optJSONArray("sources")
                        if (sources != null) {
                            for (i in 0 until sources.length()) {
                                val srcObj = sources.getJSONObject(i)
                                val src = srcObj.optString("src")
                                val label = srcObj.optString("label", "Auto")
                                if (src.isNotEmpty()) {
                                    Log.d(TAG, "videoListParse: adding API source HLS: $label -> $src")
                                    videoList.add(Video(src, "HLS: $label", src, headers = videoHeaders))
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "videoListParse: error during API stream extraction", e)
                }
            } else {
                Log.w(TAG, "videoListParse: cannot use API fallback (slug=$slug, permalink=${permalinkMatch != null})")
            }
        }

        Log.d(TAG, "videoListParse: resolved ${videoList.size} video(s): ${videoList.map { "${it.quality} -> ${it.url}" }}")

        return videoList
    }

    /**
     * Extracts the separate audio renditions declared in an HLS master playlist,
     * e.g. `#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",URI="snd/a.m3u8"`.
     */
    private fun parseAudioTracks(masterPlaylist: String, masterUrl: HttpUrl): List<Track> {
        return masterPlaylist.lineSequence()
            .filter { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") }
            .mapNotNull { line ->
                val uri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                    ?: return@mapNotNull null
                val name = Regex("NAME=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                    ?: "Audio"
                val trackUrl = masterUrl.resolve(uri)?.toString() ?: uri
                Track(trackUrl, name)
            }
            .distinctBy { it.url }
            .toList()
    }

    private data class HlsMedia(
        val initUrl: String,
        val segmentUrls: List<String>,
        val durationsUs: List<Long>,
    ) {
        val totalUs: Long get() = durationsUs.sum()
    }

    private data class DashVariant(
        val url: String,
        val width: Int?,
        val height: Int?,
        val bandwidth: Int?,
        val codecs: String?,
    )

    private data class SegmentTemplate(
        val baseUrl: String,
        val prefix: String,
        val startNumber: Int,
        val suffix: String,
    )

    private fun parseDashVariants(masterPlaylist: String, masterUrl: HttpUrl): List<DashVariant> {
        val separator = "#EXT-X-STREAM-INF:"
        return masterPlaylist.split(separator)
            .drop(1)
            .mapNotNull { entry ->
                val attributes = entry.substringBefore("\n").trim()
                val relUrl = entry.lineSequence()
                    .drop(1)
                    .firstOrNull { it.isNotBlank() && !it.trimStart().startsWith("#") }
                    ?.trim()
                    ?: return@mapNotNull null
                val resolution = Regex("""RESOLUTION=(\d+)x(\d+)""").find(attributes)
                DashVariant(
                    url = masterUrl.resolve(relUrl)?.toString() ?: relUrl,
                    width = resolution?.groupValues?.get(1)?.toIntOrNull(),
                    height = resolution?.groupValues?.get(2)?.toIntOrNull(),
                    bandwidth = Regex("""BANDWIDTH=(\d+)""").find(attributes)?.groupValues?.get(1)?.toIntOrNull(),
                    codecs = Regex("""CODECS="([^"]+)"""").find(attributes)?.groupValues?.get(1),
                )
            }
    }

    private fun fetchHlsMedia(url: String, headers: Headers): HlsMedia? {
        val body = try {
            client.newCall(GET(url, headers)).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "videoListParse: media playlist $url failed with code ${response.code}")
                    return null
                }
                response.body.string()
            }
        } catch (e: Exception) {
            Log.e(TAG, "videoListParse: error fetching media playlist $url", e)
            return null
        }

        if (!body.contains("#EXT-X-ENDLIST")) return null

        val init = Regex("""#EXT-X-MAP:URI="([^"]+)"""").find(body)?.groupValues?.get(1) ?: return null
        val durations = Regex("""#EXTINF:\s*([0-9.]+)""")
            .findAll(body)
            .map { (it.groupValues[1].toDouble() * 1_000_000).roundToLong() }
            .toList()
        val segmentUrls = body.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (durations.size != segmentUrls.size || segmentUrls.isEmpty()) return null

        val playlistUrl = url.toHttpUrlOrNull() ?: return null
        val resolvedSegments = segmentUrls.map { playlistUrl.resolve(it)?.toString() ?: return null }
        val initUrl = playlistUrl.resolve(init)?.toString() ?: return null
        return HlsMedia(initUrl, resolvedSegments, durations)
    }

    private fun extractSegmentTemplate(segmentUrls: List<String>): SegmentTemplate? {
        val first = segmentUrls.first().substringAfterLast('/')
        val match = Regex("""^(.+?)(\d+)(\D*)$""").find(first) ?: return null
        val prefix = match.groupValues[1]
        val startNumber = match.groupValues[2].toInt()
        val suffix = match.groupValues[3]
        val baseUrl = segmentUrls.first().substringBeforeLast('/', "")
        if (baseUrl.isEmpty()) return null

        segmentUrls.forEachIndexed { index, url ->
            if (url.substringBeforeLast('/', "") != baseUrl) return null
            val name = url.substringAfterLast('/')
            val current = Regex("""^(.+?)(\d+)(\D*)$""").find(name) ?: return null
            if (current.groupValues[1] != prefix || current.groupValues[3] != suffix) return null
            if (current.groupValues[2].toInt() != startNumber + index) return null
        }

        return SegmentTemplate(baseUrl, prefix, startNumber, suffix)
    }

    private fun dashTimeline(durations: List<Long>): String {
        val builder = StringBuilder()
        var index = 0
        while (index < durations.size) {
            val duration = durations[index]
            var repeats = 1
            while (index + repeats < durations.size && durations[index + repeats] == duration) {
                repeats++
            }
            builder.append("<S")
            if (index == 0) builder.append(""" t="0"""")
            builder.append(""" d="$duration"""")
            if (repeats > 1) builder.append(""" r="${repeats - 1}"""")
            builder.append("/>")
            index += repeats
        }
        return builder.toString()
    }

    private fun buildDashManifest(
        video: HlsMedia,
        audio: HlsMedia,
        variant: DashVariant,
    ): String? {
        val videoTemplate = extractSegmentTemplate(video.segmentUrls) ?: return null
        val audioTemplate = extractSegmentTemplate(audio.segmentUrls) ?: return null
        val codecs = variant.codecs?.split(',')
        val videoCodecs = codecs?.firstOrNull() ?: "avc1.4d4028"
        val audioCodecs = codecs?.getOrNull(1) ?: "mp4a.40.2"
        val duration = String.format(Locale.US, "%.3f", video.totalUs / 1_000_000.0)
        val videoMedia = "${videoTemplate.baseUrl}/${videoTemplate.prefix}\$Number\$${videoTemplate.suffix}"
        val audioMedia = "${audioTemplate.baseUrl}/${audioTemplate.prefix}\$Number\$${audioTemplate.suffix}"

        val width = variant.width?.let { """ width="$it"""" } ?: ""
        val height = variant.height?.let { """ height="$it"""" } ?: ""
        val bandwidth = variant.bandwidth?.let { """ bandwidth="$it"""" } ?: ""

        return """<?xml version="1.0" encoding="utf-8"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT${duration}S" minBufferTime="PT2S" profiles="urn:mpeg:dash:profile:isoff-live:2011">
 <Period start="PT0S">
  <AdaptationSet contentType="video" mimeType="video/mp4" segmentAlignment="true" startWithSAP="1">
   <Representation id="v"$bandwidth$width$height codecs="${xmlEscape(videoCodecs)}">
    <SegmentTemplate timescale="1000000" initialization="${xmlEscape(video.initUrl)}" media="${xmlEscape(videoMedia)}" startNumber="${videoTemplate.startNumber}">
     <SegmentTimeline>${dashTimeline(video.durationsUs)}</SegmentTimeline>
    </SegmentTemplate>
   </Representation>
  </AdaptationSet>
  <AdaptationSet contentType="audio" mimeType="audio/mp4" segmentAlignment="true" startWithSAP="1">
   <Representation id="a" codecs="${xmlEscape(audioCodecs)}">
    <SegmentTemplate timescale="1000000" initialization="${xmlEscape(audio.initUrl)}" media="${xmlEscape(audioMedia)}" startNumber="${audioTemplate.startNumber}">
     <SegmentTimeline>${dashTimeline(audio.durationsUs)}</SegmentTimeline>
    </SegmentTemplate>
   </Representation>
  </AdaptationSet>
 </Period>
</MPD>"""
    }

    private fun addDashVideos(
        videoList: MutableList<Video>,
        masterUrl: String,
        variants: List<DashVariant>,
        audioUrl: String,
        headers: Headers,
    ) {
        val audio = fetchHlsMedia(audioUrl, headers) ?: run {
            Log.w(TAG, "videoListParse: could not parse audio playlist for DASH manifest")
            return
        }

        variants.forEach { variant ->
            val video = fetchHlsMedia(variant.url, headers) ?: return@forEach
            val manifest = buildDashManifest(video, audio, variant) ?: return@forEach
            val file = cacheDashManifest(masterUrl, variant.height, manifest) ?: return@forEach
            val label = variant.height?.let { "DASH: ${it}p" } ?: "DASH: Auto"
            Log.d(TAG, "videoListParse: adding $label -> ${file.absolutePath}")
            videoList.add(Video(masterUrl, label, "file://${file.absolutePath}", headers = headers))
        }
    }

    private fun cacheDashManifest(masterUrl: String, height: Int?, manifest: String): File? {
        return try {
            val directory = File(context.cacheDir, CACHE_DIR).apply { mkdirs() }
            val file = File(directory, "${masterUrl.hashCode()}_${height ?: 0}.mpd")
            file.writeText(manifest)
            file
        } catch (e: Exception) {
            Log.e(TAG, "videoListParse: failed to cache DASH manifest", e)
            null
        }
    }

    private fun xmlEscape(value: String): String = value
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    override fun videoListSelector() = throw UnsupportedOperationException()
    override fun videoFromElement(element: Element) = throw UnsupportedOperationException()
    override fun videoUrlParse(document: Document) = throw UnsupportedOperationException()

    override fun List<Video>.sort(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, null)
        if (quality != null) {
            val newList = mutableListOf<Video>()
            var preferred = 0
            for (video in this) {
                if (video.quality.contains(quality)) {
                    newList.add(preferred, video)
                    preferred++
                } else {
                    newList.add(video)
                }
            }
            return newList
        }
        return this
    }

    // Settings

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue("720p")
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }
        screen.addPreference(videoQualityPref)
    }

    companion object {
        private const val TAG = "HentaiHavenXX"
        private const val IMAGE_HOST = "https://img.hentaihaven.xxx"
        private const val CACHE_DIR = "hentaihavenxx"
        private val RESOLUTION_REGEX = Regex("""RESOLUTION=\d+x(\d+)""")
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred video quality"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")
    }
}
