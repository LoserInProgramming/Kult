package ru.kult

import java.io.File
import java.time.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

fun fixture() = requireNotNull(DomainTest::class.java.getResource("/synthetic.json")).readText()

class DomainTest {
    private val catalog = Catalog(fixture())
    private val item = catalog.items.first { it.status == "scheduled" }
    private val now = ZonedDateTime.of(2030, 1, 1, 17, 0, 0, 0, omsk)

    @Test
    fun timesAndSessions() {
        assertEquals(2, catalog.items.size)
        assertEquals(1, catalog.count)
        assertEquals(18, item.start!!.hour)
        assertEquals(12, item.start.withZoneSameInstant(ZoneOffset.UTC).hour)
        assertTrue(item.active(now))
        assertFalse(item.active(now.plusDays(2)))
        assertTrue(Filter(dates = 2).matches(item, now.toLocalDate(), emptyMap()))
    }

    @Test
    fun sundayAndSaturday() {
        val sunday = LocalDate.of(2030, 1, 6)
        val data = JSONObject(item.data.toString())
        data
            .getJSONObject("session")
            .put("local_date", sunday.toString())
            .put("starts_at", "2030-01-06T14:00:00+06:00")
        val event = Item(data)
        assertEquals(DayOfWeek.SUNDAY, sunday.dayOfWeek)
        listOf(sunday, sunday.minusDays(1), sunday.minusDays(4)).forEach {
            assertTrue(Filter(dates = 3).matches(event, it, emptyMap()))
        }
        assertFalse(Filter(dates = 3).matches(event, sunday.plusDays(1), emptyMap()))
    }

    @Test
    fun unknownCosts() {
        assertFalse(Filter(price = 1).matches(item, item.day, emptyMap()))
        assertTrue(Filter(price = 4).matches(item, item.day, emptyMap()))
        assertFalse(Filter(price = 2, high = "900").matches(item, item.day, emptyMap()))
        assertTrue(Filter(query = "ТеСТ").matches(item, item.day, emptyMap()))
    }

    @Test
    fun minimumPrice() {
        val data = JSONObject(item.data.toString())
        data.getJSONObject("session").put("price_min_minor", 35000).put("price_type", "from")
        assertTrue(
            Filter(price = 3, low = "100", high = "350").matches(Item(data), item.day, emptyMap())
        )
        assertFalse(Filter(price = 2, high = "349").matches(Item(data), item.day, emptyMap()))
    }

    @Test
    fun ranking() {
        assertTrue(Interests(mapOf("theatre" to 4)).score(item, now) > Interests().score(item, now))
        assertEquals(item.id, Interests().order(catalog.items.reversed(), now, false).first().id)
        assertEquals(
            -1.0,
            Interests().score(catalog.items.first { it.status == "cancelled" }, now),
            0.0,
        )
    }

    @Test
    fun validation() {
        assertThrows(IllegalArgumentException::class.java) {
            Catalog(JSONObject(fixture()).put("schema_version", 2).toString())
        }
        listOf("https://127.0.0.1/", "http://example.org", "https://u@abc.ru", "file:///data")
            .forEach { url -> assertThrows(IllegalArgumentException::class.java) { secure(url) } }
    }

    @Test
    fun contract() {
        val root = System.getProperty("kult.catalog")?.let(::File)
        if (root == null) {
            assertEquals(2, Catalog(fixture()).items.size)
            assertEquals("omsk", JSONObject(fixture()).getString("city_id"))
            return
        }
        val manifest = JSONObject(File(root, "manifest.json").readText())
        val content = File(root, manifest.getString("url")).readBytes()
        assertEquals(manifest.getString("sha256"), sha(content))
        val real = Catalog(content.toString(Charsets.UTF_8))
        assertEquals(manifest.getInt("occurrences"), real.items.size)
        assertEquals(manifest.getInt("events"), real.count)
    }
}
