package fr.groggy.racecontrol.tv.ui.channel.playback

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import fr.groggy.racecontrol.tv.f1.F1Client
import fr.groggy.racecontrol.tv.f1.F1Identity
import fr.groggy.racecontrol.tv.f1tv.F1TvViewing
import fr.groggy.racecontrol.tv.utils.DeviceInfo

object MediaSourceItemFactory {

    private const val TAG = "MediaSourceItemFactory"

    /**
     * F1's 2.0 ".../CONTENT/LA/widevine" licence endpoint answers 500 (ACN_1006) for live
     * content. Both the 1080 companion audio and the standard 1080 fallback get their laURL
     * from the 2.0 API (the 3.0 no-override PLAY fails with ACN_2008 on live), so the broken
     * endpoint kills every Widevine source in the merged player. The 3.0 "widevine_l1"
     * endpoint serves the same content keys (a licence is per contentId) and works, so every
     * F1 licence URL is normalised to it. The query (contentId, player) is preserved.
     */
    private fun normalizeF1WidevineLaUrl(laURL: String): String {
        if (!laURL.startsWith("https://f1tv.formula1.com/")) return laURL
        val uri = runCatching { Uri.parse(laURL) }.getOrNull() ?: return laURL
        val path = uri.path ?: return laURL
        if (!Regex("^/\\d\\.\\d/R/ENG/[^/]+/ALL/CONTENT/LA/widevine(_l1)?$").containsMatchIn(path)) {
            return laURL
        }
        val query = uri.encodedQuery?.takeIf { it.isNotBlank() }
        val normalized =
            "https://f1tv.formula1.com/3.0/R/ENG/BIG_SCREEN_HLS/ALL/CONTENT/LA/widevine_l1" +
                (if (query != null) "?$query" else "")
        if (normalized != laURL) {
            Log.i(TAG, "Normalising licence endpoint to 3.0 widevine_l1: $laURL -> $normalized")
        }
        return normalized
    }

    /** Build a DRM-enabled [MediaItem] for the main video stream. */
    fun newMediaItem(viewing: F1TvViewing): MediaItem {
        Log.d(TAG, "Creating MediaItem for URL: ${viewing.url}")
        return buildMediaItem(
            uri = viewing.url,
            contentId = viewing.contentId,
            channelId = viewing.channelId,
            playApiVersion = viewing.playApiVersion,
            platform = viewing.platform,
            streamType = viewing.streamType,
            laURL = viewing.laURL,
            ascendontoken = viewing.ascendontoken,
            entitlementtoken = viewing.entitlementtoken,
            drmDeviceInfo = viewing.drmDeviceInfo
        )
    }

    /**
     * Build a DRM-enabled [MediaItem] for the external audio (PRES/F1Live) stream.
     * Falls back to the main viewing tokens if the audio-specific ones are absent.
     */
    fun newExternalAudioMediaItem(viewing: F1TvViewing): MediaItem {
        val uri = requireNotNull(viewing.externalAudioUri) { "externalAudioUri must not be null" }
        Log.d(TAG, "Creating external audio MediaItem for URI: $uri")
        return buildMediaItem(
            uri = uri,
            contentId = viewing.externalAudioContentId ?: viewing.contentId,
            channelId = viewing.externalAudioChannelId ?: viewing.channelId,
            playApiVersion = viewing.externalAudioPlayApiVersion ?: viewing.playApiVersion,
            platform = viewing.platform,
            streamType = viewing.externalAudioStreamType ?: viewing.streamType,
            laURL = viewing.externalAudioLaURL ?: viewing.laURL,
            ascendontoken = viewing.ascendontoken,
            entitlementtoken = viewing.externalAudioEntitlementtoken ?: viewing.entitlementtoken,
            drmDeviceInfo = viewing.drmDeviceInfo
        )
    }

    private fun buildMediaItem(
        uri: Uri,
        contentId: String,
        channelId: String?,
        playApiVersion: String,
        platform: String,
        streamType: String?,
        laURL: String?,
        ascendontoken: String,
        entitlementtoken: String,
        drmDeviceInfo: String
    ): MediaItem {
        val builder = MediaItem.Builder().setUri(uri)
        val isDash = streamType?.contains("DASH", ignoreCase = true) == true ||
            uri.toString().contains(".mpd", ignoreCase = true)

        if (entitlementtoken.isNotBlank()) {
            val licenseUri: Uri? = when {
                !laURL.isNullOrBlank() -> {
                    val effectiveLaUrl = normalizeF1WidevineLaUrl(laURL)
                    Log.i(TAG, "Using laURL from API: $effectiveLaUrl")
                    runCatching { Uri.parse(effectiveLaUrl) }.onFailure {
                        Log.e(TAG, "Failed to parse laURL: $effectiveLaUrl", it)
                    }.getOrNull()
                }
                isDash -> {
                    Log.w(TAG, "laURL missing, constructing fallback DRM URL for contentId=$contentId")
                    runCatching {
                        Uri.parse(
                            F1Client.buildWidevineUrl(
                                playApiVersion = playApiVersion,
                                platform = platform,
                                contentId = contentId,
                                channelId = channelId
                            )
                        )
                    }.onFailure { Log.e(TAG, "Failed to build fallback DRM URL", it) }.getOrNull()
                }
                else -> {
                    Log.i(TAG, "Skipping DRM configuration for non-DASH stream without laURL: $uri")
                    null
                }
            }

            if (licenseUri != null) {
                Log.i(TAG, "Configuring Widevine DRM with license URI: $licenseUri multiSession=true")
                // The official app's license call carries the same identity headers as every other
                // request (User-Agent, correlation id, session id, cookies) plus the three
                // licence-specific headers below.
                val licenseHeaders = mutableMapOf<String, String>()
                licenseHeaders += F1Identity.baseHeaders(includeDeviceInfo = false)
                licenseHeaders["x-f1-device-info"] = drmDeviceInfo.ifBlank { DeviceInfo.f1DeviceInfo }
                licenseHeaders["ascendonToken"] = ascendontoken
                licenseHeaders["entitlementToken"] = entitlementtoken
                builder.setDrmConfiguration(
                    MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                        .setLicenseUri(licenseUri)
                        .setForceDefaultLicenseUri(true)
                        .setMultiSession(true)
                        .setLicenseRequestHeaders(licenseHeaders)
                        .build()
                )
            } else if (isDash) {
                Log.e(TAG, "No valid license URI — DRM will fail for $uri")
            }
        } else {
            Log.w(TAG, "No entitlement token — DRM not configured for $uri")
        }

        return builder.build()
    }

}
