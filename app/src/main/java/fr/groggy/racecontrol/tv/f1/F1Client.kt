package fr.groggy.racecontrol.tv.f1

import android.net.Uri
import android.util.Log
import com.auth0.android.jwt.JWT
import com.squareup.moshi.Moshi
import fr.groggy.racecontrol.tv.core.settings.Settings
import fr.groggy.racecontrol.tv.f1tv.F1TvEntitlementResponse
import fr.groggy.racecontrol.tv.f1tv.F1TvTmeManifest
import fr.groggy.racecontrol.tv.f1tv.F1TvViewing
import fr.groggy.racecontrol.tv.f1tv.F1TvViewingResponse
import fr.groggy.racecontrol.tv.utils.DeviceInfo
import fr.groggy.racecontrol.tv.utils.http.execute
import fr.groggy.racecontrol.tv.utils.http.parseJsonBody
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class F1Client @Inject constructor(
    private val httpClient: OkHttpClient,
    moshi: Moshi,
    private val uhdDiscovery: UhdStreamDiscovery
) {

    @Volatile private var streamTypeProbeDone = false

    /**
     * Diagnostic (-Pf1.liveWidevineUhdTest): asks F1 for the stream types that decide the live 4K path
     * and checks what each manifest really is. Logs no URLs or tokens: only the type F1 answered with,
     * DRM, HTTP status, encryption and the largest picture.
     *
     * The full 21-name matrix was mapped on 2026-11-20 (live 4K exists only as Widevine
     * HDR_UHD_CMAFWV / HDR_UHD_DASHWV; clear UHD types 403 at the CDN; the other names are 1080 or
     * unknown), so the probe now only re-checks the names that can change the decision: the default
     * (no override), the two 4K Widevine types and the clear 4K type (watching the CDN 403 gate).
     * It runs on the official app's route only (BIG_SCREEN_HLS, player_tm); the 2026-11-20 run showed
     * both player identities get the same offers.
     */
    private suspend fun probeStreamTypes(channelId: String?, contentId: String, token: JWT, entitlementToken: String?) {
        val names = listOf(
            null,
            "HDR_UHD_DASHWV",
            "HDR_UHD_CMAFWV",
            "HDR_UHD_CMAF"
        )
        val routes = listOf(
            Triple(PLAY_API_V3, TV_PLATFORM, TILED_MEDIA_PLAYER)
        )
        for ((api, platform, player) in routes) for (name in names) {
            val tag = "PROBE $platform/$player override=${name ?: "-"}"
            runCatching {
                val url = PLAY_URL.format(api, platform, contentId, player) + (if (channelId != null) "&channelId=$channelId" else "")
                val builder = Request.Builder().url(url).get()
                    .withF1Identity()
                    .header("ascendonToken", token.toString())
                    .header("entitlementToken", entitlementToken.orEmpty())
                    .header("CD-DeviceType", CD_DEVICE_TYPE)
                    .header("CD-DistributionChannel", CD_DISTRIBUTION_CHANNEL)
                name?.let { builder.header("x-f1-override-video-stream", it) }
                val http = builder.build().execute(httpClient)
                F1Identity.recordCookies(http)
                val response = http.parseJsonBody(viewingResponseJsonAdapter)
                val r = response.resultObj
                val tmeKeys = r.tme?.let { describeTme(it) }
                val tmeUrl = ((r.tme?.get("feeds") as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("url") as? String
                val manifest = r.url?.takeIf { it.isNotBlank() }?.let { checkManifest(it) }
                    ?: tmeUrl?.let { "tme " + checkManifest(it) } ?: "no url"
                Log.i(TAG, "$tag -> result=${response.resultCode} type=${r.streamType} drm=${r.drmType} " +
                    "la=${r.laURL?.let { android.net.Uri.parse(it).let { u -> u.host + u.path + " q=" + u.queryParameterNames } }} tme=${tmeKeys ?: "-"} manifest[$manifest]")
            }.onFailure { Log.i(TAG, "$tag -> failed: ${it.javaClass.simpleName} ${it.message?.take(120)}") }
        }
    }

    private fun describeTme(tme: Map<String, Any?>, depth: Int = 0): String =
        tme.entries.joinToString(",", "{", "}") { (k, v) ->
            when {
                v is Map<*, *> && depth < 3 -> k + "=" + describeTme(v.entries.associate { it.key.toString() to it.value }, depth + 1)
                v is List<*> -> "$k=list(${v.size})" + ((v.firstOrNull() as? Map<*, *>)?.let { m ->
                    describeTme(m.entries.associate { it.key.toString() to it.value }, depth + 1) } ?: "").take(60)
                v is String && (v.startsWith("http") || v.length > 60) -> "$k=<${v.length}>"
                else -> "$k=$v"
            }
        }

    private suspend fun checkManifest(url: String): String = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching {
        val request = Request.Builder().url(url)
            .header("User-Agent", DeviceInfo.userAgent)
            .header("Origin", "https://f1tv.formula1.com")
            .header("Referer", "https://f1tv.formula1.com/")
            .build()
        httpClient.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty().take(400_000)
            val kind = when { text.trimStart().startsWith("#EXTM3U") -> "hls"; text.contains("<MPD") -> "dash"; else -> "other" }
            val heights = Regex("""(?:RESOLUTION=\d+x|height=")(\d+)""").findAll(text).map { it.groupValues[1].toInt() }.toList()
            val encrypted = Regex("""METHOD=(?!NONE)|ContentProtection|SESSION-KEY""").containsMatchIn(text)
            val ranges = Regex("""VIDEO-RANGE=(\w+)""").findAll(text).map { it.groupValues[1] }.toSet()
            "http=${resp.code} $kind len=${text.length} maxH=${heights.maxOrNull()} enc=$encrypted ranges=$ranges"
        }
    }.getOrElse { "error ${it.javaClass.simpleName}" } }

    private data class PlayRequestCandidate(
        val playApiVersion: String,
        val platform: String,
        val deviceInfo: String,
        val player: String,
        val profile: String,
        val overrideStreamType: String? = null,
        val userAgent: String = DeviceInfo.userAgent
    )

    companion object {
        private val TAG = F1Client::class.simpleName
        // The user API key the official app (ConfigurationImpl.userApiKey) uses.
        const val API_KEY = "hcbvo36UEyh3hH54l9H6w6lRVY5OW49z"
        const val PLAY_API_V2 = "2.0"
        const val PLAY_API_V3 = "3.0"
        private const val TV_PLATFORM = "BIG_SCREEN_HLS"
        private const val TILED_MEDIA_PLAYER = "player_tm"
        private const val PLAY_URL = "https://f1tv.formula1.com/%s/R/ENG/%s/ALL/CONTENT/PLAY?contentId=%s&player=%s"
        private const val ENTITLEMENT_URL = "https://f1tv.formula1.com/2.0/R/ENG/BIG_SCREEN_HLS/ALL/USER/ENTITLEMENT"
        private const val CD_DEVICE_TYPE = "49"
        private const val CD_DISTRIBUTION_CHANNEL = "e827264e-a81b-4f65-a567-2070850c128e"

        fun buildWidevineUrl(
            playApiVersion: String,
            platform: String,
            contentId: String,
            channelId: String?
        ): String {
            return "https://f1tv.formula1.com/$playApiVersion/R/ENG/$platform/ALL/CONTENT/PLAY/WIDEVINE?contentId=$contentId" +
                (if (channelId != null) "&channelId=$channelId" else "")
        }
    }

    private val viewingResponseJsonAdapter = moshi.adapter(F1TvViewingResponse::class.java)
    private val entitlementResponseJsonAdapter = moshi.adapter(F1TvEntitlementResponse::class.java)
    private val tmeManifestJsonAdapter = moshi.adapter(F1TvTmeManifest::class.java)

    @Volatile
    private var cachedEntitlementToken: String? = null

    suspend fun getViewing(
        channelId: String?,
        contentId: String,
        requestedStreamType: Settings.StreamType,
        token: JWT,
        preferHdrManifest: Boolean = true,
        /** Of the UHD variants, only the unencrypted one (live: the Widevine ones give a green picture). */
        clearUhdOnly: Boolean = false
    ): F1TvViewing {
        var lastError: Exception? = null
        var fallbackViewing: F1TvViewing? = null
        val entitlementToken = loadEntitlementToken(token)
        if (fr.groggy.racecontrol.tv.BuildConfig.LIVE_WIDEVINE_UHD_TEST && !streamTypeProbeDone) {
            streamTypeProbeDone = true
            probeStreamTypes(channelId, contentId, token, entitlementToken)
        }
        for (candidate in requestedCandidates(requestedStreamType, preferHdrManifest, clearUhdOnly)) {
            for (playApiVersion in requestedPlayApiVersions()) {
                if (playApiVersion != candidate.playApiVersion) {
                    continue
                }
                try {
                    val url = PLAY_URL.format(playApiVersion, candidate.platform, contentId, candidate.player) +
                        (if (channelId != null) "&channelId=$channelId" else "")

                    Log.i(
                        TAG,
                        "Requesting viewing details " +
                            "profile=${candidate.profile} api=$playApiVersion platform=${candidate.platform} " +
                            "player=${candidate.player} deviceInfo=${candidate.deviceInfo} " +
                            "contentId=$contentId channelId=$channelId url=$url"
                    )

                    // The official app sends one fixed identity on every play call (okhttp
                    // User-Agent, fresh correlation id, stable session id, cookies, device
                    // info), so the candidate no longer drives the request headers — its
                    // userAgent/deviceInfo fields remain for logging and the CDN manifest probe.
                    val requestBuilder = Request.Builder()
                        .url(url)
                        .get()
                        .withF1Identity()
                        .header("ascendonToken", token.toString())
                        .header("entitlementToken", entitlementToken.orEmpty())
                        .header("CD-DeviceType", CD_DEVICE_TYPE)
                        .header("CD-DistributionChannel", CD_DISTRIBUTION_CHANNEL)

                    candidate.overrideStreamType?.let {
                        requestBuilder.header("x-f1-override-video-stream", it)
                    }

                    val request = requestBuilder.build()

                    Log.d(TAG, "Executing request to get viewing details for profile=${candidate.profile} api=$playApiVersion platform=${candidate.platform} player=${candidate.player}...")
                    val http = request.execute(httpClient)
                    F1Identity.recordCookies(http)
                    val response = http.parseJsonBody(viewingResponseJsonAdapter)
                    Log.i(
                        TAG,
                        "Received viewing response " +
                            "profile=${candidate.profile} api=$playApiVersion platform=${candidate.platform} " +
                            "player=${candidate.player} " +
                            "resultCode=${response.resultCode} actualPlayApi=${response.resultObj.playApiVersion} " +
                            "actualChannelId=${response.resultObj.channelId} actualStreamType=${response.resultObj.streamType} " +
                            "overrideStreamType=${candidate.overrideStreamType} drmType=${response.resultObj.drmType} " +
                            "tmePresent=${response.resultObj.tme != null} laUrl=${response.resultObj.laURL} " +
                            "manifestUrl=${response.resultObj.url}"
                    )

                    if (response.resultCode.uppercase() != "OK") {
                        throw IllegalStateException("F1TV API error for profile=${candidate.profile} api=$playApiVersion platform=${candidate.platform}: ${response.resultCode} - ${response.errorDescription}")
                    }

                    val drmType = response.resultObj.drmType?.lowercase()
                    val unsupportedDrm = drmType != null && drmType != "widevine"
                    if (unsupportedDrm) {
                        throw UnsupportedOperationException(
                            "Unsupported DRM for Android playback: drmType=${response.resultObj.drmType} " +
                                "streamType=${response.resultObj.streamType} profile=${candidate.profile} " +
                                "platform=${candidate.platform}"
                        )
                    }

                    val manifestUrl = resolveManifestUrl(response, token, channelId, entitlementToken).orEmpty()
                    if (manifestUrl.isBlank()) {
                        throw UnsupportedOperationException(
                            "Content play returned no manifest URL for ExoPlayer " +
                                "profile=${candidate.profile} player=${candidate.player} " +
                                "streamType=${response.resultObj.streamType} tmePresent=${response.resultObj.tme != null}"
                        )
                    }

                    val selectedTmeFeed = manifestUrl.isNotBlank() && manifestUrl != response.resultObj.url.orEmpty()
                    if (selectedTmeFeed) {
                        Log.i(
                            TAG,
                            "Selected channel feed from TME response " +
                                "streamType=${response.resultObj.streamType} channelId=${response.resultObj.channelId ?: channelId} " +
                                "feedUrl=$manifestUrl"
                        )
                    }

                    val viewing = F1TvViewing(
                        url = Uri.parse(manifestUrl),
                        contentId = contentId,
                        channelId = response.resultObj.channelId ?: channelId,
                        platform = candidate.platform,
                        playApiVersion = response.resultObj.playApiVersion ?: playApiVersion,
                        ascendontoken = token.toString(),
                        entitlementtoken = response.resultObj.entitlementToken ?: entitlementToken.orEmpty(),
                        streamType = response.resultObj.streamType,
                        requestedOverrideStreamType = candidate.overrideStreamType,
                        laURL = response.resultObj.laURL,
                        drmDeviceInfo = candidate.deviceInfo
                    )

                    val clearUhdCandidate = uhdDiscovery.isCandidate(candidate.overrideStreamType) &&
                        drmType == null && response.resultObj.laURL.isNullOrBlank() &&
                        looksLikeUhdOrHdr(response.resultObj.streamType)
                    val acceptedHdrCandidate = if (clearUhdCandidate) {
                        // Only a manifest that really is unencrypted 4K/HDR counts (a renamed or retired
                        // type can come back as something else, or as a URL that does not exist)
                        uhdDiscovery.isClearUhdManifest(httpClient, manifestUrl, candidate.userAgent).also { ok ->
                            Log.i(TAG, "Unencrypted UHD candidate ${candidate.overrideStreamType} -> " +
                                "${response.resultObj.streamType} manifestOk=$ok")
                            if (ok) uhdDiscovery.remember(candidate.overrideStreamType!!)
                        }
                    } else {
                        isAcceptedHdrCandidate(
                            candidate = candidate,
                            streamType = response.resultObj.streamType,
                            drmType = drmType,
                            laURL = response.resultObj.laURL,
                            clearUhdOnly = clearUhdOnly
                        )
                    }
                    if (preferHdrManifest && !acceptedHdrCandidate) {
                        // The first standard (no override) answer is the fallback when no UHD variant is
                        // accepted. Standard streams are unencrypted DASH nowadays (no licence URL), so
                        // that must not be a condition; rejected UHD probes never become the viewing.
                        if (candidate.overrideStreamType == null && fallbackViewing == null) {
                            fallbackViewing = viewing
                        }
                        // The server ignored the HDR override and sent a standard Widevine stream; that is
                        // a valid standard viewing, so keep it without the override (which would otherwise
                        // route it to the HDR-only player).
                        val serverIgnoredHdrOverride = candidate.overrideStreamType != null &&
                            !response.resultObj.streamType.isNullOrBlank() &&
                            !looksLikeUhdOrHdr(response.resultObj.streamType)
                        if (serverIgnoredHdrOverride &&
                            fallbackViewing == null &&
                            !response.resultObj.laURL.isNullOrBlank()
                        ) {
                            fallbackViewing = viewing.copy(requestedOverrideStreamType = null)
                        }
                        Log.i(
                            TAG,
                            "Candidate rejected for HDR playback streamType=${response.resultObj.streamType}; " +
                                "overrideStreamType=${candidate.overrideStreamType} drmType=${response.resultObj.drmType} " +
                                "laUrlPresent=${!response.resultObj.laURL.isNullOrBlank()}; " +
                                "keepingAsFallback=${candidate.overrideStreamType == null}; " +
                                "continuing search for a Widevine UHD variant"
                        )
                        continue
                    }

                    return viewing
                } catch (e: Exception) {
                    lastError = e
                    Log.w(
                        TAG,
                        "Viewing request failed for profile=${candidate.profile} api=$playApiVersion " +
                            "platform=${candidate.platform} contentId=$contentId channelId=$channelId: ${e.message}"
                    )
                }
            }
        }

        if (preferHdrManifest) uhdDiscovery.nothingFound()
        return fallbackViewing ?: throw lastError ?: IllegalStateException("Unable to fetch viewing")
    }

    private suspend fun loadEntitlementToken(token: JWT): String? {
        cachedEntitlementToken?.takeIf { it.isNotBlank() }?.let { return it }

        return try {
            // The official app's USER_ENTITLEMENT call carries the identity headers plus only
            // the Ascendon token, a JSON Content-Type and the device type.
            val request = Request.Builder()
                .url(ENTITLEMENT_URL)
                .get()
                .withF1Identity()
                .header("Content-Type", "application/json")
                .header("ascendonToken", token.toString())
                .header("CD-DeviceType", CD_DEVICE_TYPE)
                .build()

            Log.d(TAG, "Loading entitlement token from official TV entitlement endpoint")
            val http = request.execute(httpClient)
            F1Identity.recordCookies(http)
            val response = http.parseJsonBody(entitlementResponseJsonAdapter)
            val entitlementToken = response.token().orEmpty()
            Log.i(TAG, "Entitlement response resultCode=${response.resultCode} tokenPresent=${entitlementToken.isNotBlank()}")
            if (response.resultCode?.uppercase() != "OK" || entitlementToken.isBlank()) {
                null
            } else {
                cachedEntitlementToken = entitlementToken
                entitlementToken
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to load entitlement token: ${e.message}")
            null
        }
    }

    /**
     * Resolve a viewing response to a manifest URL ExoPlayer can play.
     *
     * A plain top-level `url` is used as-is. The Tiled Media player (player_tm)
     * instead answers with an endpoint that itself returns a catalog of signed
     * feed manifests (a TME manifest); that endpoint is fetched here — it needs
     * the entitlement token — and the feed for the requested channel is
     * selected, so ExoPlayer receives a real DASH/HLS manifest rather than the
     * JSON catalog. A top-level url-less answer carrying an inline TME catalog
     * is handled as a fallback.
     *
     * @return the resolved manifest URL, or null when nothing usable was found.
     */
    private suspend fun resolveManifestUrl(
        response: F1TvViewingResponse,
        token: JWT,
        channelId: String?,
        entitlementToken: String?
    ): String? {
        val directUrl = response.resultObj.url.orEmpty()
        return when {
            directUrl.contains("/TMEMANIFEST/") -> {
                val manifest = fetchTmeCatalog(
                    tmeUrl = directUrl,
                    token = token,
                    entitlementToken = response.resultObj.entitlementToken ?: entitlementToken
                )
                selectTmeFeed(manifest, response.resultObj.channelId ?: channelId)?.url
            }
            directUrl.isNotBlank() -> directUrl
            else -> selectTmeFeedUrl(
                tme = response.resultObj.tme,
                channelId = response.resultObj.channelId ?: channelId
            )
        }
    }

    /**
     * The TME manifest endpoint (the player_tm PLAY answer) requires the
     * entitlement token, unlike the feed manifests it lists. Fetch it and
     * return the parsed catalog of feeds, or null when it cannot be fetched or
     * parsed.
     */
    private suspend fun fetchTmeCatalog(
        tmeUrl: String,
        token: JWT,
        entitlementToken: String?
    ): F1TvTmeManifest? {
        return try {
            val request = Request.Builder()
                .url(tmeUrl)
                .get()
                .withF1Identity()
                .header("ascendonToken", token.toString())
                .header("entitlementToken", entitlementToken.orEmpty())
                .header("CD-DeviceType", CD_DEVICE_TYPE)
                .build()
            val http = request.execute(httpClient)
            F1Identity.recordCookies(http)
            if (!http.isSuccessful) {
                Log.w(TAG, "TME catalog request failed with status ${http.code} for the player_tm manifest")
                null
            } else {
                val manifest = http.parseJsonBody(tmeManifestJsonAdapter)
                Log.i(
                    TAG,
                    "Fetched TME catalog with ${manifest?.feeds?.size ?: 0} feeds " +
                        "for contentId=${manifest?.metadata?.contentId} player_tm manifest"
                )
                manifest
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to fetch TME catalog: ${e.message}")
            null
        }
    }

    /**
     * Select the feed a TME catalog serves for the requested channel. A feed
     * that matches the requested channel wins; otherwise the main feeds (no
     * `optionality`) are preferred over the optional overlay feeds (driver
     * cam, data, car cams).
     */
    private fun selectTmeFeed(
        manifest: F1TvTmeManifest?,
        channelId: String?
    ): F1TvTmeManifest.Feed? {
        val feeds = manifest?.feeds ?: return null
        val requestedChannel = channelId?.toLongOrNull()
        return feeds.asSequence()
            .firstOrNull { requestedChannel != null && it.metadata?.channelId == requestedChannel }
            ?: feeds.asSequence().firstOrNull { it.optionality == null }
            ?: feeds.firstOrNull()
    }

    /**
     * TME responses contain a catalog of signed feed manifests rather than a
     * single `url`. Select the feed for the requested channel and leave the
     * actual demux/decrypt/render implementation to this app.
     */
    private fun selectTmeFeedUrl(
        tme: Map<String, Any?>?,
        channelId: String?
    ): String? {
        val feeds = tme?.get("feeds") as? List<*> ?: return null
        val requestedChannel = channelId?.toLongOrNull()

        fun feedChannelId(feed: Map<*, *>): Long? {
            val metadata = feed["metadata"] as? Map<*, *> ?: return null
            return when (val value = metadata["channel_id"]) {
                is Number -> value.toLong()
                is String -> value.toLongOrNull()
                else -> null
            }
        }

        val selected = feeds.asSequence()
            .mapNotNull { it as? Map<*, *> }
            .firstOrNull { requestedChannel != null && feedChannelId(it) == requestedChannel }
            ?: feeds.asSequence().mapNotNull { it as? Map<*, *> }.firstOrNull()

        return selected?.get("url") as? String
    }

    /**
     * DIAGNOSTIC: request exactly one PLAY variant and return whatever it gives,
     * bypassing the normal candidate loop and the HDR acceptance filter, so a
     * caller can enumerate every stream variant F1 will serve and try each one.
     * Returns null if the variant is unavailable/unusable.
     */
    suspend fun probeViewingVariant(
        channelId: String?,
        contentId: String,
        token: JWT,
        playApiVersion: String,
        platform: String,
        player: String,
        overrideStreamType: String?
    ): F1TvViewing? {
        val entitlementToken = loadEntitlementToken(token)
        return try {
            val url = PLAY_URL.format(playApiVersion, platform, contentId, player) +
                (if (channelId != null) "&channelId=$channelId" else "")
            val requestBuilder = Request.Builder()
                .url(url)
                .get()
                .withF1Identity()
                .header("ascendonToken", token.toString())
                .header("entitlementToken", entitlementToken.orEmpty())
                .header("CD-DeviceType", CD_DEVICE_TYPE)
                .header("CD-DistributionChannel", CD_DISTRIBUTION_CHANNEL)
            overrideStreamType?.let { requestBuilder.header("x-f1-override-video-stream", it) }

            val http = requestBuilder.build().execute(httpClient)
            F1Identity.recordCookies(http)
            val response = http.parseJsonBody(viewingResponseJsonAdapter)

            Log.i(
                TAG,
                "PROBE result override=$overrideStreamType api=$playApiVersion platform=$platform " +
                    "player=$player resultCode=${response.resultCode} " +
                    "actualStreamType=${response.resultObj.streamType} drmType=${response.resultObj.drmType} " +
                    "laUrlPresent=${!response.resultObj.laURL.isNullOrBlank()} " +
                    "tmePresent=${response.resultObj.tme != null} " +
                    "manifestPresent=${!response.resultObj.url.isNullOrBlank()}"
            )

            if (response.resultCode.uppercase() != "OK") return null
            // The Tiled Media player (player_tm) answers with a TME feed catalog endpoint instead of a
            // top-level url; resolve the channel feed the same way the main path does.
            val manifestUrl = resolveManifestUrl(response, token, channelId, entitlementToken).orEmpty()
            if (manifestUrl.isBlank()) return null

            F1TvViewing(
                url = Uri.parse(manifestUrl),
                contentId = contentId,
                channelId = response.resultObj.channelId ?: channelId,
                platform = platform,
                playApiVersion = response.resultObj.playApiVersion ?: playApiVersion,
                ascendontoken = token.toString(),
                entitlementtoken = response.resultObj.entitlementToken ?: entitlementToken.orEmpty(),
                streamType = response.resultObj.streamType,
                requestedOverrideStreamType = overrideStreamType,
                laURL = response.resultObj.laURL
            )
        } catch (e: Exception) {
            Log.w(TAG, "PROBE failed override=$overrideStreamType platform=$platform api=$playApiVersion: ${e.message}")
            null
        }
    }

    private fun requestedPlayApiVersions(): List<String> = listOf(PLAY_API_V3, PLAY_API_V2)

    private fun requestedCandidates(
        streamType: Settings.StreamType,
        preferHdrManifest: Boolean,
        clearUhdOnly: Boolean = false
    ): List<PlayRequestCandidate> {
        val standardCandidates = when (streamType) {
            Settings.StreamType.DASH -> listOf(
                PlayRequestCandidate(PLAY_API_V3, TV_PLATFORM, DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_tme"),
                PlayRequestCandidate(PLAY_API_V3, "WEB_DASH", DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_web_dash"),
                PlayRequestCandidate(PLAY_API_V3, "WEB_HLS", DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_web_hls"),
                PlayRequestCandidate(PLAY_API_V2, "BIG_SCREEN_DASH", DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_dash_v2"),
                PlayRequestCandidate(PLAY_API_V2, "WEB_DASH", DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_web_dash_v2"),
                PlayRequestCandidate(PLAY_API_V2, TV_PLATFORM, DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_hls_v2")
            )
            Settings.StreamType.DASH_HLS -> listOf(
                PlayRequestCandidate(PLAY_API_V3, TV_PLATFORM, DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_tme"),
                PlayRequestCandidate(PLAY_API_V3, "WEB_HLS", DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_web_hls"),
                PlayRequestCandidate(PLAY_API_V3, "WEB_DASH", DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_web_dash"),
                PlayRequestCandidate(PLAY_API_V2, "WEB_DASH", DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_web_dash_v2"),
                PlayRequestCandidate(PLAY_API_V2, "BIG_SCREEN_DASH", DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_dash_v2"),
                PlayRequestCandidate(PLAY_API_V2, TV_PLATFORM, DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_hls_v2")
            )
            Settings.StreamType.HLS -> listOf(
                // Regular Android TV BIG_SCREEN_HLS can currently return SDR_HD_DASHWV_SINGLE.
                // For explicit HLS fallback/companion audio requests, prefer WEB_HLS first.
                PlayRequestCandidate(PLAY_API_V3, "WEB_HLS", DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_web_hls"),
                PlayRequestCandidate(PLAY_API_V3, TV_PLATFORM, DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_tme"),
                PlayRequestCandidate(PLAY_API_V2, TV_PLATFORM, DeviceInfo.f1DeviceInfo, TILED_MEDIA_PLAYER, "android_tv_hls_v2")
            )
        }

        if (!preferHdrManifest) {
            return standardCandidates
        }

        val clearCandidates = uhdDiscovery.candidates().map { overrideStreamType ->
            PlayRequestCandidate(
                PLAY_API_V3,
                TV_PLATFORM,
                DeviceInfo.f1DeviceInfo,
                TILED_MEDIA_PLAYER,
                "android_tv_clear_$overrideStreamType",
                overrideStreamType
            )
        }
        val overrides = if (clearUhdOnly) emptyList() else hdrOverrideStreamTypes(streamType)
        val widevineCandidates = overrides.flatMap { overrideStreamType ->
            listOf(
                PlayRequestCandidate(
                    PLAY_API_V3,
                    TV_PLATFORM,
                    DeviceInfo.f1DeviceInfo,
                    TILED_MEDIA_PLAYER,
                    "android_tv_tme_$overrideStreamType",
                    overrideStreamType
                ),
                PlayRequestCandidate(
                    PLAY_API_V3,
                    "WEB_HLS",
                    DeviceInfo.f1DeviceInfo,
                    TILED_MEDIA_PLAYER,
                    "android_tv_web_hls_$overrideStreamType",
                    overrideStreamType
                ),
                PlayRequestCandidate(
                    PLAY_API_V3,
                    "WEB_DASH",
                    DeviceInfo.f1DeviceInfo,
                    TILED_MEDIA_PLAYER,
                    "android_tv_web_dash_$overrideStreamType",
                    overrideStreamType
                )
            )
        }

        // TV-tier DASH Widevine (BIG_SCREEN_HLS + android_tv/kirkwood) is tried FIRST:
        // it is the route that returns the TV "widevine_l1" license endpoint (the L1
        // grant path). The browser-tier TME route (device=web) returns a lower-tier
        // "widevine" (L3) license for the same content, so it is tried AFTER the TV
        // DASH/WEB Widevine candidates and only used if none of them yield a manifest.
        Log.i(
            TAG,
            "HDR manifest preference requested; probing TV DASH Widevine HDR"
        )

        return clearCandidates + widevineCandidates + standardCandidates
    }

    private fun requestedPlatforms(streamType: Settings.StreamType): List<String> {
        return when (streamType) {
            Settings.StreamType.DASH -> listOf(TV_PLATFORM)
            Settings.StreamType.DASH_HLS -> listOf(TV_PLATFORM)
            Settings.StreamType.HLS -> listOf(TV_PLATFORM)
        }
    }

    private fun isAcceptedHdrCandidate(
        candidate: PlayRequestCandidate,
        streamType: String?,
        drmType: String?,
        laURL: String?,
        clearUhdOnly: Boolean = false
    ): Boolean {
        val overrideLooksHdr = looksLikeUhdOrHdr(candidate.overrideStreamType)
        if (!overrideLooksHdr && !looksLikeUhdOrHdr(streamType)) {
            return false
        }
        // The server can ignore the override: on 2026-10-23 an HDR_UHD_DASHWV request came back as
        // streamType=HLS with only H.264 <=1080p renditions, which the HDR player can't decode (black
        // screen). Only treat the response as HDR when the returned stream type says so too.
        if (!streamType.isNullOrBlank() && !looksLikeUhdOrHdr(streamType)) {
            return false
        }

        val override = candidate.overrideStreamType.orEmpty().uppercase()
        val returned = streamType.orEmpty().uppercase()
        // HDR_UHD_CMAF is what F1's own TV app plays in 4K (2026-11-14, its ClearVR log: player_tm,
        // streamType=HDR_UHD_CMAF, no licence). It is plain HLS/CMAF without encryption: 4K HLG HEVC
        // plus a parallel SDR ladder, decoded on the ordinary (non-secure) decoder. The Widevine
        // variants below decode to a green picture on MediaTek (Google TV Streamer).
        if (returned == "HDR_UHD_CMAF" && drmType == null && laURL.isNullOrBlank()) {
            return true
        }
        if (clearUhdOnly) return false
        val isCmafHls = "CMAF" in override || "CMAF" in returned
        if (isCmafHls) {
            return ("WV" in override || "WV" in returned) &&
                drmType == "widevine" &&
                !laURL.isNullOrBlank()
        }

        // DASH HDR must also be Widevine for Android TV playback.
        val isDash = "DASH" in override || "DASH" in returned
        if (isDash) {
            return drmType == "widevine" && !laURL.isNullOrBlank()
        }

        return false
    }

    private fun looksLikeUhdOrHdr(streamType: String?): Boolean {
        val normalized = streamType?.uppercase() ?: return false
        return "UHD" in normalized || "2160" in normalized || "HDR" in normalized
    }

    private fun hdrOverrideStreamTypes(streamType: Settings.StreamType): List<String> {
        val dashWidevine = listOf(
            "HDR_UHD_DASHWV",
            "HDR_UHD_DASHWV_SINGLE",
            "HDR_UHD_DASH",
            "HDR_UHD_DASH_SINGLE"
        )
        // The unencrypted ones come first, from UhdStreamDiscovery (requestedCandidates)
        val hlsWidevine = listOf(
            "HDR_UHD_CMAFWV",
            "HDR_UHD_CMAFWV_SINGLE"
        )
        return when (streamType) {
            Settings.StreamType.DASH -> dashWidevine + hlsWidevine
            Settings.StreamType.DASH_HLS -> dashWidevine + hlsWidevine
            // Media3's DASH Widevine path is the next HDR presentation hypothesis after
            // HLS CMAF-WV still rendered green on Google TV Streamer.
            Settings.StreamType.HLS -> dashWidevine + hlsWidevine
        }
    }
}
