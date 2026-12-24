package com.cinemaalert.app.monitoring

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

data class ParsedShow(
    val movieName: String,
    val theatreName: String,
    val date: String, // YYYY-MM-DD
    val time: String, // display
    val time24: String, // HH:mm
    val language: String,
    val format: String,
    val platform: String,
    val bookingUrl: String,
    val availability: String, // Available|FillingFast|AlmostFull|SoldOut|Unknown
    val availableSeatsCount: Int = 0,
    val totalSeatsCount: Int = 0,
    val seats: List<ParsedSeat> = emptyList()
) {
    fun showKey(): String {
        fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]"), "")
        return listOf(
            norm(movieName), norm(theatreName), date, time24, norm(language), norm(platform)
        ).joinToString("|")
    }
}

data class ParsedSeat(
    val seatId: String,
    val status: String, // Available|Booked|Unavailable|TemporarilyBlocked
    val priceTier: String? = null,
    val price: Int? = null
)

data class PageSignal(
    val url: String,
    val platform: String,
    val signalHash: String,
    val showtimeTokens: List<String>,
    /** bookable | sold_out | unknown */
    val availabilitySignal: String,
    val mentionsMovie: Boolean
)

data class FetchResult(
    val url: String,
    val platform: String,
    val shows: List<ParsedShow>,
    val signal: PageSignal
)

class ProviderException(message: String, val retryable: Boolean = false) : Exception(message)

/**
 * Fetches and parses public BookMyShow / District pages.
 *
 * There is no official public API for either platform, so this reads the same
 * public HTML a browser receives and extracts structured data when present
 * (JSON-LD events, __NEXT_DATA__, __INITIAL_STATE__). When structured shows
 * cannot be parsed it returns a page *signal* (showtime tokens + availability
 * wording) for change detection. It never invents shows or seats: HTTP
 * errors, bot-check pages and unparseable pages surface as [ProviderException].
 */
object ProviderClient {

    private val ALLOWED_HOST_SUFFIXES = listOf("bookmyshow.com", "district.in")

    fun platformForUrl(url: String): String? {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return null
        return when {
            host == "bookmyshow.com" || host.endsWith(".bookmyshow.com") -> "BookMyShow"
            host == "district.in" || host.endsWith(".district.in") -> "District"
            else -> null
        }
    }

    fun slug(value: String): String = value.lowercase()
        .replace(Regex("[^a-z0-9]+"), "-").trim('-')

    /** URLs to check for one platform, best first. Direct URL wins. */
    fun urlsFor(platform: String, movieName: String, city: String, directUrl: String?): List<String> {
        if (!directUrl.isNullOrBlank() && platformForUrl(directUrl) == platform) {
            return listOf(directUrl)
        }
        val citySlug = slug(city)
        val movieSlug = slug(movieName)
        return when (platform) {
            "District" -> listOf(
                "https://www.district.in/movies/$movieSlug-movie-tickets-in-$citySlug",
                "https://www.district.in/movies?city=$citySlug&q=" +
                    URLEncoder.encode(movieName, "UTF-8")
            )
            else -> listOf(
                "https://in.bookmyshow.com/explore/movies-$citySlug?q=" +
                    URLEncoder.encode(movieName, "UTF-8"),
                "https://in.bookmyshow.com/$citySlug/movies/$movieSlug"
            )
        }
    }

    fun fetchAndParse(url: String, platform: String, movieName: String): FetchResult {
        val hostPlatform = platformForUrl(url)
            ?: throw ProviderException("Refusing to fetch non-BookMyShow/District URL: $url")
        if (hostPlatform != platform) {
            throw ProviderException("URL host does not match platform $platform: $url")
        }
        val html = fetchHtml(url)
        val shows = PageParser.parseShows(html, url, platform, movieName)
        val signal = PageParser.pageSignal(html, url, platform, movieName)
        return FetchResult(url, platform, shows, signal)
    }

    private fun fetchHtml(url: String): String {
        var current = url
        repeat(4) {
            val connection = (URI(current).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 20_000
                instanceFollowRedirects = false
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36 CinemaAlert/1.0"
                )
                setRequestProperty("Accept", "text/html,application/xhtml+xml")
                setRequestProperty("Accept-Language", "en-IN,en;q=0.9")
                setRequestProperty("Accept-Encoding", "gzip")
            }
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw ProviderException("Redirect without Location from $current")
                    current = URI(current).resolve(location).toString()
                    if (platformForUrl(current) == null) {
                        throw ProviderException("Redirected off-platform to $current")
                    }
                    return@repeat
                }
                if (code == 403 || code == 429) {
                    throw ProviderException(
                        "Provider returned HTTP $code (bot check / rate limit) for $current. " +
                            "Try again later or paste a direct booking URL.",
                        retryable = code == 429
                    )
                }
                if (code !in 200..299) {
                    throw ProviderException("Provider returned HTTP $code for $current", retryable = code >= 500)
                }
                val stream = if (connection.contentEncoding?.contains("gzip") == true) {
                    GZIPInputStream(connection.inputStream)
                } else {
                    connection.inputStream
                }
                val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    val sb = StringBuilder()
                    val buffer = CharArray(8192)
                    var total = 0
                    while (true) {
                        val read = reader.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > 4_000_000) break // cap page size
                        sb.append(buffer, 0, read)
                    }
                    sb.toString()
                }
                val lower = body.lowercase()
                if (lower.contains("captcha") && lower.contains("verify you are human")) {
                    throw ProviderException("Provider served a bot-check page for $current; not bypassing it.")
                }
                return body
            } catch (e: ProviderException) {
                throw e
            } catch (e: Exception) {
                throw ProviderException("Network error fetching $current: ${e.message}", retryable = true)
            } finally {
                connection.disconnect()
            }
        }
        throw ProviderException("Too many redirects for $url")
    }
}

object PageParser {

    private val TIME_REGEX = Regex("""\b(0?[1-9]|1[0-2]):([0-5]\d)\s*([AaPp][Mm])\b""")
    private val DATE_IN_URL = Regex("""(20\d{2})-?(0[1-9]|1[0-2])-?(0[1-9]|[12]\d|3[01])""")

    fun parseShows(html: String, pageUrl: String, platform: String, movieName: String): List<ParsedShow> {
        val found = LinkedHashMap<String, ParsedShow>()
        for (json in extractJsonBlobs(html)) {
            walkJson(json, Context(movieName = movieName), pageUrl, platform, found, depth = 0)
        }
        return found.values.toList()
    }

    fun pageSignal(html: String, pageUrl: String, platform: String, movieName: String): PageSignal {
        val text = htmlToText(html)
        val lower = text.lowercase()
        val tokens = TIME_REGEX.findAll(text)
            .map { normalizeTime(it.value).first }
            .distinct().sorted().toList()
        val soldOut = lower.contains("sold out") || lower.contains("housefull") ||
            lower.contains("house full")
        val bookable = tokens.isNotEmpty() && (
            lower.contains("book tickets") || lower.contains("available") ||
                lower.contains("filling fast") || lower.contains("almost full") ||
                lower.contains("select seats") || lower.contains("book now")
            )
        val signal = when {
            bookable && !soldOut -> "bookable"
            soldOut && tokens.isEmpty() -> "sold_out"
            bookable -> "bookable"
            else -> "unknown"
        }
        val movieTokens = movieName.lowercase().split(Regex("[^a-z0-9]+"))
            .filter { it.length > 2 }
        val mentions = movieTokens.isNotEmpty() && movieTokens.any { lower.contains(it) }
        val hashInput = tokens.joinToString(",") + "|" + signal + "|" + mentions
        return PageSignal(pageUrl, platform, sha256(hashInput), tokens, signal, mentions)
    }

    private data class Context(
        val movieName: String? = null,
        val theatreName: String? = null,
        val language: String? = null,
        val format: String? = null,
        val date: String? = null
    )

    private fun walkJson(
        node: Any?,
        ctx: Context,
        pageUrl: String,
        platform: String,
        out: MutableMap<String, ParsedShow>,
        depth: Int
    ) {
        if (depth > 14 || out.size > 300) return
        when (node) {
            is JSONArray -> for (i in 0 until node.length()) {
                walkJson(node.opt(i), ctx, pageUrl, platform, out, depth + 1)
            }
            is JSONObject -> {
                val next = ctx.copy(
                    movieName = firstString(node, "EventTitle", "movieName", "movieTitle", "title", "name")
                        ?.takeIf { it.length in 2..120 } ?: ctx.movieName,
                    theatreName = firstString(
                        node, "VenueName", "venueName", "theatreName", "cinemaName", "venue", "theatre"
                    ) ?: locationName(node) ?: ctx.theatreName,
                    language = firstString(node, "EventLanguage", "language") ?: ctx.language,
                    format = firstString(node, "EventDimension", "format", "dimension") ?: ctx.format,
                    date = parseDate(
                        firstString(node, "ShowDateTime", "startDate", "date", "showDate", "DateCode")
                    ) ?: ctx.date
                )
                tryExtractShow(node, next, pageUrl, platform)?.let { out[it.showKey()] = it }
                val keys = node.keys()
                while (keys.hasNext()) {
                    walkJson(node.opt(keys.next()), next, pageUrl, platform, out, depth + 1)
                }
            }
        }
    }

    private fun tryExtractShow(
        node: JSONObject,
        ctx: Context,
        pageUrl: String,
        platform: String
    ): ParsedShow? {
        val rawTime = firstString(
            node, "ShowTime", "showTime", "time", "startTime", "ShowDateTime", "startDate"
        ) ?: return null
        val (display, time24) = parseTime(rawTime) ?: return null
        val date = parseDate(rawTime) ?: ctx.date ?: dateFromUrl(pageUrl) ?: return null
        val movie = ctx.movieName?.takeIf { it.isNotBlank() } ?: return null
        // Require some evidence this object is a show, not a random time field.
        val looksLikeShow = node.has("AvailStatus") || node.has("SessionId") ||
            node.has("ShowTimeCode") || node.has("Categories") || node.has("availability") ||
            node.has("offers") || node.has("venueName") || node.has("VenueName") ||
            node.has("theatreName") || node.has("location") || node.has("price") ||
            node.has("MinPrice")
        if (!looksLikeShow) return null
        return ParsedShow(
            movieName = movie,
            theatreName = ctx.theatreName ?: "See booking page",
            date = date,
            time = display,
            time24 = time24,
            language = ctx.language ?: "Original",
            format = ctx.format ?: "Standard",
            platform = platform,
            bookingUrl = firstString(node, "bookingUrl", "url", "EventUrl")
                ?.takeIf { ProviderClient.platformForUrl(it) != null } ?: pageUrl,
            availability = availabilityOf(node),
            availableSeatsCount = firstInt(node, "availableSeats", "availableSeatsCount", "seatsAvailable") ?: 0,
            totalSeatsCount = firstInt(node, "totalSeats", "totalSeatsCount", "capacity") ?: 0,
            seats = extractSeats(node)
        )
    }

    private fun extractSeats(node: JSONObject): List<ParsedSeat> {
        val seats = mutableListOf<ParsedSeat>()
        fun visit(value: Any?, depth: Int) {
            if (depth > 6 || seats.size > 1000) return
            when (value) {
                is JSONArray -> for (i in 0 until value.length()) visit(value.opt(i), depth + 1)
                is JSONObject -> {
                    val seatId = firstString(node = value, "seatId", "SeatId", "seatNumber", "SeatNumber", "label")
                    if (seatId != null && Regex("^[A-Za-z]{1,3}\\d{1,3}$").matches(seatId)) {
                        val statusRaw = firstString(value, "status", "Status", "availability")
                        val available = value.optBoolean("available", false) ||
                            value.optBoolean("isAvailable", false)
                        val status = when {
                            available || statusRaw.equals("Available", true) -> "Available"
                            statusRaw.equals("Booked", true) || statusRaw.equals("Sold", true) -> "Booked"
                            statusRaw?.contains("block", true) == true -> "TemporarilyBlocked"
                            else -> "Unavailable"
                        }
                        seats.add(
                            ParsedSeat(
                                seatId.uppercase(), status,
                                firstString(value, "priceTier", "category", "Category"),
                                firstInt(value, "price", "Price")
                            )
                        )
                    }
                    val keys = value.keys()
                    while (keys.hasNext()) visit(value.opt(keys.next()), depth + 1)
                }
            }
        }
        visit(node.optJSONArray("seats") ?: node.optJSONArray("Seats") ?: node.opt("seatLayout"), 0)
        return seats
    }

    private fun availabilityOf(node: JSONObject): String {
        val availStatus = node.opt("AvailStatus")
        if (availStatus is Number) {
            return when (availStatus.toInt()) {
                0 -> "SoldOut"
                1, 2 -> "FillingFast"
                else -> "Available"
            }
        }
        val text = listOfNotNull(
            firstString(node, "availability", "Availability", "status"),
            node.optJSONObject("offers")?.optString("availability")
        ).joinToString(" ").lowercase()
        return when {
            text.contains("soldout") || text.contains("sold out") -> "SoldOut"
            text.contains("almost") -> "AlmostFull"
            text.contains("filling") || text.contains("fast") -> "FillingFast"
            text.contains("instock") || text.contains("available") -> "Available"
            else -> "Unknown"
        }
    }

    private fun locationName(node: JSONObject): String? {
        val location = node.opt("location") ?: return null
        return when (location) {
            is JSONObject -> location.optString("name").takeIf { it.isNotBlank() }
            is String -> location.takeIf { it.isNotBlank() }
            else -> null
        }
    }

    private fun firstString(node: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            val value = node.opt(key)
            if (value is String && value.isNotBlank()) return value.trim()
        }
        return null
    }

    private fun firstInt(node: JSONObject, vararg keys: String): Int? {
        for (key in keys) {
            val value = node.opt(key)
            if (value is Number) return value.toInt()
            if (value is String) value.toIntOrNull()?.let { return it }
        }
        return null
    }

    /** Returns display time to HH:mm, or null. */
    fun parseTime(raw: String): Pair<String, String>? {
        TIME_REGEX.find(raw)?.let { return normalizeTime(it.value) }
        // ISO / ShowDateTime forms: 2026-12-25T19:30, 202612251930
        Regex("""(?:T| )([01]\d|2[0-3]):([0-5]\d)""").find(raw)?.let {
            return displayTime(it.groupValues[1].toInt(), it.groupValues[2].toInt())
        }
        Regex("""^20\d{10}$""").matchEntire(raw.trim())?.let {
            return displayTime(raw.substring(8, 10).toInt(), raw.substring(10, 12).toInt())
        }
        Regex("""^([01]\d|2[0-3]):([0-5]\d)$""").matchEntire(raw.trim())?.let {
            return displayTime(it.groupValues[1].toInt(), it.groupValues[2].toInt())
        }
        return null
    }

    private fun normalizeTime(raw: String): Pair<String, String> {
        val match = TIME_REGEX.find(raw)!!
        var hour = match.groupValues[1].toInt()
        val minute = match.groupValues[2].toInt()
        val ampm = match.groupValues[3].uppercase()
        if (ampm == "PM" && hour < 12) hour += 12
        if (ampm == "AM" && hour == 12) hour = 0
        return displayTime(hour, minute)
    }

    private fun displayTime(hour24: Int, minute: Int): Pair<String, String> {
        val ampm = if (hour24 >= 12) "PM" else "AM"
        val hour12 = when {
            hour24 == 0 -> 12
            hour24 > 12 -> hour24 - 12
            else -> hour24
        }
        return "%02d:%02d %s".format(hour12, minute, ampm) to "%02d:%02d".format(hour24, minute)
    }

    fun parseDate(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        DATE_IN_URL.find(raw)?.let {
            return "${it.groupValues[1]}-${it.groupValues[2]}-${it.groupValues[3]}"
        }
        return null
    }

    private fun dateFromUrl(url: String): String? = parseDate(url)

    private fun extractJsonBlobs(html: String): List<Any> {
        val blobs = mutableListOf<Any>()
        val scriptRegex = Regex(
            """<script[^>]*(?:type=["']application/ld\+json["']|id=["']__NEXT_DATA__["'])[^>]*>(.*?)</script>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        for (match in scriptRegex.findAll(html)) {
            parseJson(match.groupValues[1].trim())?.let { blobs.add(it) }
        }
        // window.__INITIAL_STATE__ = {...}
        val marker = "__INITIAL_STATE__"
        var index = html.indexOf(marker)
        while (index >= 0) {
            val start = html.indexOf('{', index)
            if (start < 0) break
            extractBalancedJson(html, start)?.let { parseJson(it)?.let { blob -> blobs.add(blob) } }
            index = html.indexOf(marker, index + marker.length)
        }
        return blobs
    }

    private fun parseJson(text: String): Any? = try {
        when {
            text.startsWith("{") -> JSONObject(text)
            text.startsWith("[") -> JSONArray(text)
            else -> null
        }
    } catch (e: Exception) {
        null
    }

    private fun extractBalancedJson(text: String, start: Int): String? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until minOf(text.length, start + 2_000_000)) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else when (c) {
                '"' -> inString = true
                '{', '[' -> depth++
                '}', ']' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
        }
        return null
    }

    private fun htmlToText(html: String): String = html
        .replace(Regex("""(?is)<script.*?</script>"""), " ")
        .replace(Regex("""(?is)<style.*?</style>"""), " ")
        .replace(Regex("""(?s)<[^>]+>"""), " ")
        .replace("&nbsp;", " ")
        .replace(Regex("""\s+"""), " ")

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }
}
