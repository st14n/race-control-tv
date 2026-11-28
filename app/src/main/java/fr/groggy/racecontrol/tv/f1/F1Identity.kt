package fr.groggy.racecontrol.tv.f1

import fr.groggy.racecontrol.tv.utils.DeviceInfo
import okhttp3.Request
import okhttp3.Response
import java.util.UUID

/**
 * The identity the official F1TV Android TV app (30510001) presents to the F1 API, reconstructed
 * from the decompiled app: the okhttp User-Agent (the app sets no custom one), a fresh
 * per-request correlation id, a stable per-process session id, the in-memory cookie store, and
 * the device-info header. The F1 servers use these to distinguish a real app client from an
 * imitator, so every API call must carry the same set.
 */
object F1Identity {

    const val USER_AGENT = "okhttp/4.12.0"

    private const val PLATFORM = "ANDROID"
    private const val COOKIE_SEPARATOR = "; "

    /** One random id per app process, sent as the session id with every request. */
    private val monitoringSessionId = UUID.randomUUID().toString()

    /**
     * In-memory cookie store (the official app keeps it in memory only). A response with
     * Set-Cookie values replaces the whole store; a response without Set-Cookie leaves the
     * store untouched.
     */
    @Volatile
    private var cookies: Set<String>? = null

    /**
     * The headers the official app adds to every request: User-Agent, a fresh correlation id,
     * the stable session id, the cookie header (when the store holds anything) and the
     * device-info header.
     */
    fun baseHeaders(includeDeviceInfo: Boolean = true): List<Pair<String, String>> {
        val headers = mutableListOf(
            "User-Agent" to USER_AGENT,
            "correlationid" to newCorrelationId(),
            "sessionid" to (PLATFORM + "-" + monitoringSessionId)
        )
        cookieHeader()?.let { headers += "Cookie" to it }
        if (includeDeviceInfo) headers += "x-f1-device-info" to DeviceInfo.f1DeviceInfo
        return headers
    }

    /**
     * The official app's cookie serialisation: each stored cookie is truncated at its first
     * "; " (unless it starts with one) and the results are joined with "; ".
     */
    private fun cookieHeader(): String? {
        val stored = cookies ?: return null
        if (stored.isEmpty()) return null
        return stored.joinToString(COOKIE_SEPARATOR) { cookie ->
            val separator = cookie.indexOf(COOKIE_SEPARATOR)
            if (separator > 0) cookie.substring(0, separator) else cookie
        }
    }

    /** Store the Set-Cookie values from a response (the official app replaces its whole store). */
    fun recordCookies(response: Response) {
        val setCookies = response.headers("Set-Cookie")
        if (setCookies.isNotEmpty()) {
            cookies = setCookies.toHashSet()
        }
    }

    private fun newCorrelationId(): String = PLATFORM + "-" + UUID.randomUUID().toString()
}

/** Adds the official app's identity headers (User-Agent, correlation id, session id, cookies, device info). */
fun Request.Builder.withF1Identity(includeDeviceInfo: Boolean = true): Request.Builder {
    F1Identity.baseHeaders(includeDeviceInfo).forEach { (name, value) -> addHeader(name, value) }
    return this
}
