package ru.kult

import android.app.Application
import androidx.room.Room
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StorageTest {
    @Test
    fun survivesSyncAndBadPayloads() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, Library::class.java).build()
        var online = false
        var valid = true
        val bytes = fixture().toByteArray()
        val digest = sha(bytes)
        val api =
            object : FilesApi {
                override suspend fun file(path: String): ResponseBody {
                    if (!online) throw IOException()
                    return if (path.endsWith("manifest.json"))
                        JSONObject()
                            .put("schema_version", 1)
                            .put("city_id", "omsk")
                            .put("url", "catalog-$digest.json")
                            .put("sha256", digest)
                            .put("events", 1)
                            .put("occurrences", 2)
                            .put("generated_at", Catalog(fixture()).generated.toString())
                            .toString()
                            .toResponseBody()
                    else if (valid) bytes.toResponseBody() else "{}".toResponseBody()
                }
            }
        val repo = Repository(app, db, api)
        val item = Catalog(fixture()).items.first()
        repo.importCatalog(fixture().replace("Тестовый", "Другой").toByteArray())
        repo.change(item) { it.copy(favorite = 1L, visited = 2L, rating = 4, note = "Тест") }
        val old = db.shelf().snapshot().first()
        assertFalse(repo.refresh())
        online = true
        valid = false
        assertFalse(repo.refresh())
        assertTrue(runCatching { repo.importCatalog("{}".toByteArray()) }.isFailure)
        assertEquals(old, db.shelf().snapshot().first())
        valid = true
        assertTrue(repo.refresh())
        assertEquals(digest, db.shelf().snapshot().first()?.digest)
        assertEquals(4, db.shelf().find(item.id)?.rating)
        val backup = repo.backup()
        db.shelf().clear()
        repo.restore(backup)
        assertEquals(1L, db.shelf().find(item.id)?.favorite)
        assertEquals("Тест", db.shelf().find(item.id)?.note)
        db.close()
    }
}
