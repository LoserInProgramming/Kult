package ru.kult

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.*
import androidx.work.*
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Streaming
import retrofit2.http.Url

@Entity
data class Snapshot(
    @PrimaryKey val key: Int = 1,
    val body: String,
    val digest: String,
    val synced: Long,
)

@Entity
data class Saved(
    @PrimaryKey val id: String,
    val body: String,
    val favorite: Long? = null,
    val visited: Long? = null,
    val rating: Int? = null,
    val note: String = "",
) {
    fun item() = Item(JSONObject(body))

    fun json() =
        JSONObject()
            .put("id", id)
            .put("body", JSONObject(body))
            .put("favorite", favorite)
            .put("visited", visited)
            .put("rating", rating)
            .put("note", note)

    companion object {
        fun read(o: JSONObject): Saved {
            val item = Item(o.getJSONObject("body"))
            val rating =
                if (o.isNull("rating")) null else o.getInt("rating").also { require(it in 1..5) }
            val note = o.optString("note", "").also { require(it.length <= 2000) }
            val fav = o.optLong("favorite").takeIf { it > 0 }
            val visit = o.optLong("visited").takeIf { it > 0 }
            require(fav != null || visit != null)
            return Saved(item.id, item.data.toString(), fav, visit, rating, note)
        }
    }
}

@Dao
interface Shelf {
    @Query("SELECT * FROM Snapshot WHERE `key` = 1") fun snapshot(): Flow<Snapshot?>

    @Query("SELECT * FROM Saved") fun saved(): Flow<List<Saved>>

    @Query("SELECT * FROM Saved WHERE id=:id") suspend fun find(id: String): Saved?

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(snapshot: Snapshot)

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun save(record: Saved)

    @Query("DELETE FROM Saved WHERE id=:id") suspend fun remove(id: String)

    @Query("DELETE FROM Saved") suspend fun clear()
}

@Database(entities = [Snapshot::class, Saved::class], version = 1, exportSchema = true)
abstract class Library : RoomDatabase() {
    abstract fun shelf(): Shelf
}

private val Context.settings by preferencesDataStore("kult")
private val settingsKey = stringPreferencesKey("preferences")

data class Options(
    val filter: Filter = Filter(),
    val interests: Interests = Interests(),
    val welcome: Boolean = true,
) {
    fun json() =
        JSONObject()
            .put("category", filter.category)
            .put("dates", filter.dates)
            .put("price", filter.price)
            .put("all", filter.all)
            .put("low", filter.low)
            .put("high", filter.high)
            .put("weights", JSONObject(interests.weights))
            .put("social", interests.social)
            .put("welcome", welcome)

    companion object {
        fun read(obj: JSONObject): Options {
            val w = obj.optJSONObject("weights") ?: JSONObject()
            val weights = w.keys().asSequence().associateWith { w.getInt(it).coerceIn(0, 4) }
            fun amount(key: String) = obj.optString(key, "").filter(Char::isDigit).take(8)
            val filter =
                Filter(
                    category = obj.optString("category", ""),
                    dates = obj.optInt("dates").coerceIn(0, 3),
                    price = obj.optInt("price").coerceIn(0, 4),
                    low = amount("low"),
                    high = amount("high"),
                    all = obj.optBoolean("all"),
                )
            return Options(
                filter,
                Interests(weights, obj.optBoolean("social")),
                obj.optBoolean("welcome", true),
            )
        }
    }
}

interface FilesApi {
    @Streaming @GET suspend fun file(@Url path: String): ResponseBody
}

fun InputStream.bounded(max: Int = 1_600_000): ByteArray = use {
    val result = ByteArrayOutputStream()
    val buf = ByteArray(16384)
    while (true) {
        val n = read(buf)
        if (n < 0) break
        require(result.size() + n <= max)
        result.write(buf, 0, n)
    }
    result.toByteArray()
}

fun sha(data: ByteArray) =
    MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

class Repository(
    private val context: Context,
    private val db: Library,
    private val api: FilesApi =
        Retrofit.Builder()
            .baseUrl("https://loserinprogramming.github.io/")
            .client(
                OkHttpClient.Builder()
                    .callTimeout(35, TimeUnit.SECONDS)
                    .followRedirects(false)
                    .build()
            )
            .build()
            .create(FilesApi::class.java),
) {
    val dao = db.shelf()
    val options = context.settings.data.map { Options.read(JSONObject(it[settingsKey] ?: "{}")) }

    suspend fun configure(value: Options) {
        context.settings.edit { it[settingsKey] = value.json().toString() }
    }

    private val lock = Mutex()
    val failed = MutableStateFlow(false)

    private suspend fun applyBytes(bytes: ByteArray, manifest: JSONObject? = null) {
        require(bytes.size <= 1_600_000)
        val digest = sha(bytes)
        val body = bytes.toString(Charsets.UTF_8)
        val catalog = Catalog(body)
        if (manifest != null) {
            require(
                manifest.getInt("schema_version") == 1 && manifest.getString("city_id") == "omsk"
            )
            require(digest == manifest.getString("sha256"))
            require(
                catalog.items.size == manifest.getInt("occurrences") &&
                    catalog.count == manifest.getInt("events")
            )
            require(catalog.generated == Instant.parse(manifest.getString("generated_at")))
        }
        db.withTransaction {
            catalog.aliases.keys().forEach { old ->
                val target = catalog.aliases.getString(old)
                val entry = dao.find(old)
                if (
                    entry != null &&
                        target != old &&
                        catalog.items.any { it.id == target } &&
                        dao.find(target) == null
                ) {
                    val updated = catalog.items.first { it.id == target }
                    dao.save(entry.copy(id = target, body = updated.data.toString()))
                    dao.remove(old)
                }
            }
            dao.put(Snapshot(body = body, digest = digest, synced = System.currentTimeMillis()))
        }
        failed.value = false
    }

    suspend fun importCatalog(bytes: ByteArray) = lock.withLock { applyBytes(bytes) }

    suspend fun seed() =
        lock.withLock {
            if (
                BuildConfig.DEBUG &&
                    dao.snapshot().first() == null &&
                    context.assets.list("")?.contains("manifest.json") == true
            ) {
                val m =
                    JSONObject(
                        context.assets.open("manifest.json").bounded().toString(Charsets.UTF_8)
                    )
                applyBytes(context.assets.open(m.getString("url")).bounded(), m)
            }
        }

    suspend fun refresh(): Boolean =
        lock.withLock {
            try {
                val url = secure(BuildConfig.CATALOG)
                val m =
                    JSONObject(api.file(url).byteStream().bounded(32768).toString(Charsets.UTF_8))
                require(m.getInt("schema_version") == 1 && m.getString("city_id") == "omsk")
                val path = m.getString("url")
                require(
                    path == "catalog-" + m.getString("sha256") + ".json" &&
                        path.matches(Regex("catalog-[0-9a-f]{64}\\.json"))
                )
                val old = dao.snapshot().first()
                if (old?.digest == m.getString("sha256")) {
                    dao.put(old.copy(synced = System.currentTimeMillis()))
                } else {
                    val bytes =
                        api.file(url.substringBeforeLast('/') + "/" + path).byteStream().bounded()
                    applyBytes(bytes, m)
                }
                failed.value = false
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed.value = true
                false
            }
        }

    suspend fun change(item: Item, transform: (Saved) -> Saved) =
        db.withTransaction {
            val previous = dao.find(item.id) ?: Saved(item.id, item.data.toString())
            val next = transform(previous)
            if (next.favorite == null && next.visited == null) dao.remove(item.id)
            else dao.save(next)
        }

    suspend fun backup(): ByteArray {
        val entries = JSONArray()
        dao.saved().first().forEach { entries.put(it.json()) }
        return JSONObject()
            .put("version", 1)
            .put("saved", entries)
            .put("settings", options.first().json())
            .toString()
            .toByteArray()
    }

    suspend fun restore(bytes: ByteArray) {
        val obj = JSONObject(bytes.toString(Charsets.UTF_8))
        require(obj.getInt("version") == 1)
        val saved = obj.getJSONArray("saved").objects().map(Saved::read)
        val settings = Options.read(obj.getJSONObject("settings"))
        db.withTransaction { saved.forEach { dao.save(it) } }
        configure(settings)
    }
}

open class Kult : Application(), Configuration.Provider {
    override val workManagerConfiguration
        get() = Configuration.Builder().build()

    open val repo by lazy {
        Repository(this, Room.databaseBuilder(this, Library::class.java, "kult.db").build())
    }

    override fun onCreate() {
        super.onCreate()
        val work =
            PeriodicWorkRequestBuilder<SyncWorker>(24, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .setInitialDelay(24, TimeUnit.HOURS)
                .build()
        WorkManager.getInstance(this)
            .enqueueUniquePeriodicWork("catalog", ExistingPeriodicWorkPolicy.KEEP, work)
    }
}

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork() =
        withContext(Dispatchers.IO) {
            if ((applicationContext as Kult).repo.refresh()) Result.success()
            else if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
}
