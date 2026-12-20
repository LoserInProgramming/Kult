package ru.kult

import java.time.*
import java.time.temporal.ChronoUnit
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

val omsk: ZoneId = ZoneId.of("Asia/Omsk")
val ru = Locale.forLanguageTag("ru")

fun normalize(s: String) = s.lowercase(ru).replace('ё', 'е').trim()

fun JSONObject.text(key: String) = if (isNull(key)) null else getString(key)

fun JSONArray.objects() = List(length()) { getJSONObject(it) }

fun JSONArray.strings() = List(length()) { getString(it) }

fun secure(raw: String): String {
    val url = requireNotNull(raw.toHttpUrlOrNull())
    require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.port == 443)
    require(url.host.contains('.') && url.host.last().isLetter() && ':' !in url.host)
    require(listOf(".local", ".localhost", ".internal").none { url.host.endsWith(it) })
    return url.toString()
}

data class Item(val data: JSONObject) {
    val event = data.getJSONObject("event")
    val session = data.getJSONObject("session")
    val place = data.getJSONObject("place")
    val id = session.getString("id")
    val eventId = event.getString("id")
    val title = event.getString("title")
    val venue = place.getString("name")
    val categories = event.getJSONArray("categories").strings()
    val tags = event.getJSONArray("tags").strings()
    val social = event.getBoolean("social_opportunity")
    val day: LocalDate = LocalDate.parse(session.getString("local_date"))
    val start = session.text("starts_at")?.let { OffsetDateTime.parse(it).atZoneSameInstant(omsk) }
    val end = session.text("ends_at")?.let { OffsetDateTime.parse(it).atZoneSameInstant(omsk) }
    val last: LocalDate = end?.toLocalDate() ?: day
    val sortAt = start ?: day.atTime(23, 59).atZone(omsk)
    val status = session.getString("status")
    val sold = session.getString("availability") == "sold_out"
    val stale = session.optBoolean("stale") || session.optBoolean("unconfirmed")
    val verified = Instant.parse(session.getString("last_verified_at"))
    val priceType = session.getString("price_type")
    val min = if (session.isNull("price_min_minor")) null else session.getLong("price_min_minor")
    val max = if (session.isNull("price_max_minor")) null else session.getLong("price_max_minor")
    val ticket = session.text("ticket_url")?.let(::secure)
    val registration = session.text("registration_url")?.let(::secure)
    val sources =
        session.getJSONArray("source_refs").objects().map {
            it.getString("source_id") to secure(it.getString("canonical_url"))
        }

    init {
        require(
            id.matches(Regex("[a-zA-Z0-9_-]{1,128}")) &&
                title.isNotBlank() &&
                categories.isNotEmpty()
        )
        require(eventId.isNotBlank() && place.getString("city_id") == "omsk")
        require(
            eventId == session.getString("event_id") &&
                place.getString("id") == session.getString("venue_id")
        )
        require(event.getString("city_id") == "omsk" && session.getString("timezone") == omsk.id)
        require(start == null || end == null || !end.isBefore(start))
        require(
            sources.isNotEmpty() && last >= day && (start == null || start.toLocalDate() == day)
        )
        require(session.getString("currency") == "RUB" && (min == null || min >= 0))
        require(
            when (priceType) {
                "free" -> min == 0L
                "fixed",
                "from" -> min != null
                "range" -> min != null && max != null && max >= min
                "unknown" -> min == null && max == null
                else -> false
            }
        )
        require(status in listOf("scheduled", "cancelled", "postponed", "unknown"))
        require(
            when (session.getString("date_precision")) {
                "minute" -> start != null
                "interval" -> end != null
                "day" -> true
                else -> false
            }
        )
    }

    fun active(now: ZonedDateTime) =
        (end ?: start)?.let { !it.isBefore(now) } ?: (day >= now.toLocalDate())
}

class Catalog(json: String) {
    private val raw = JSONObject(json)
    val generated = Instant.parse(raw.getString("generated_at"))
    val reports = raw.getJSONArray("sources_status").objects()
    private val events = raw.getJSONArray("events").objects().associateBy { it.getString("id") }
    private val places = raw.getJSONArray("venues").objects().associateBy { it.getString("id") }
    val aliases = raw.optJSONObject("aliases") ?: JSONObject()
    val items =
        raw.getJSONArray("occurrences").objects().map { o ->
            Item(
                JSONObject()
                    .put("event", events.getValue(o.getString("event_id")))
                    .put("session", o)
                    .put("place", places.getValue(o.getString("venue_id")))
            )
        }
    val count = events.size

    init {
        require(raw.getInt("schema_version") == 1 && raw.getString("city_id") == "omsk")
        require(raw.getJSONObject("city").getString("timezone") == omsk.id)
        require(items.isNotEmpty() && items.distinctBy { it.id }.size == items.size)
        require(
            count == raw.getJSONArray("events").length() &&
                places.size == raw.getJSONArray("venues").length()
        )
        reports.forEach {
            it.getString("name")
            it.getInt("count")
            it.getString("status")
        }
    }
}

data class Filter(
    val query: String = "",
    val category: String = "",
    val dates: Int = 0,
    val price: Int = 0,
    val low: String = "",
    val high: String = "",
    val all: Boolean = false,
) {
    fun matches(item: Item, today: LocalDate, labels: Map<String, String>): Boolean {
        if (category.isNotEmpty() && category !in item.categories) return false
        if (
            normalize(query) !in
                normalize(
                    listOf(
                            item.title,
                            item.venue,
                            (item.tags + item.categories).joinToString(" ") { labels[it] ?: it },
                        )
                        .joinToString(" ")
                )
        )
            return false
        val from =
            when (dates) {
                2 -> today.plusDays(1)
                3 -> today.plusDays((6 - today.dayOfWeek.value).coerceAtLeast(0).toLong())
                else -> today
            }
        val until =
            if (dates == 3 && from.dayOfWeek == DayOfWeek.SATURDAY) from.plusDays(1) else from
        if (dates != 0 && (item.day > until || item.last < from)) return false
        return when (price) {
            1 -> item.priceType == "free"
            2,
            3 ->
                item.min != null &&
                    item.min >= (if (price == 3) low.toLongOrNull() ?: 0L else 0L) * 100 &&
                    item.min <= (high.toLongOrNull() ?: 999999999L) * 100
            4 -> item.priceType == "unknown"
            else -> true
        }
    }
}

data class Interests(val weights: Map<String, Int> = emptyMap(), val social: Boolean = false) {
    fun affinity(item: Item) =
        (item.categories + item.tags).maxOfOrNull { (weights[it] ?: 2) / 4.0 } ?: 0.5

    fun score(item: Item, now: ZonedDateTime): Double {
        if (item.status == "cancelled") return -1.0
        val days = ChronoUnit.DAYS.between(now.toLocalDate(), item.day).coerceAtLeast(0)
        val age = Duration.between(item.verified, now.toInstant()).toHours().coerceAtLeast(0)
        val quality = if (item.stale) 0.0 else 1.0 / (1 + age / 72.0)
        val base = .60 * affinity(item) + .15 / (1 + days / 7.0) + .10 * quality
        return if (social) base + (if (item.social) .15 else 0.0) else base / .85
    }

    fun order(items: List<Item>, now: ZonedDateTime, all: Boolean): List<Item> {
        val time = compareBy<Item> { it.sortAt }.thenBy { it.id }
        return items.sortedWith(
            if (all) time else compareByDescending<Item> { score(it, now) }.then(time)
        )
    }
}
