package ru.kult

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.time.ZonedDateTime
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class MainActivity : ComponentActivity() {
    private val vm: KultModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { KultApp(vm) }
    }
}

data class ScreenData(
    val catalog: Catalog?,
    val synced: Long?,
    val saved: Map<String, Saved>,
    val options: Options,
)

class KultModel(app: android.app.Application) : AndroidViewModel(app) {
    private val repo = (app as Kult).repo
    private val snapshot =
        repo.dao.snapshot().map { it?.let { row -> Catalog(row.body) to row.synced } }
    val screen =
        combine(snapshot, repo.dao.saved(), repo.options) { pair, marks, options ->
                ScreenData(pair?.first, pair?.second, marks.associateBy { it.id }, options)
            }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val failed = repo.failed
    val working = MutableStateFlow(false)
    val message = MutableStateFlow<Int?>(null)
    val now =
        flow {
                while (true) {
                    emit(ZonedDateTime.now(omsk))
                    delay(60000)
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ZonedDateTime.now(omsk))

    init {
        sync(true)
    }

    private fun runTask(action: suspend () -> Unit) =
        viewModelScope.launch(Dispatchers.IO) {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message.value = R.string.action_failed
            }
        }

    fun sync(initial: Boolean = false) {
        if (!working.compareAndSet(false, true)) return
        runTask {
            try {
                if (initial) repo.seed()
                if (repo.refresh() && !initial) message.value = R.string.updated
            } finally {
                working.value = false
            }
        }
    }

    fun favorite(item: Item) = runTask {
        repo.change(item) {
            it.copy(favorite = if (it.favorite == null) System.currentTimeMillis() else null)
        }
    }

    fun visit(item: Item, rating: Int?, note: String, remove: Boolean = false) = runTask {
        repo.change(item) {
            if (remove) it.copy(visited = null, rating = null, note = "")
            else
                it.copy(
                    visited = it.visited ?: System.currentTimeMillis(),
                    rating = rating,
                    note = note,
                )
        }
        message.value = if (remove) R.string.removed else R.string.saved
    }

    fun config(options: Options) = runTask { repo.configure(options) }

    fun clear() = runTask {
        repo.dao.clear()
        repo.configure(Options(welcome = false))
        message.value = R.string.removed
    }

    fun document(uri: Uri, kind: Int) = runTask {
        val resolver = getApplication<Kult>().contentResolver
        when (kind) {
            0 -> repo.importCatalog(requireNotNull(resolver.openInputStream(uri)).bounded())
            1 -> repo.restore(requireNotNull(resolver.openInputStream(uri)).bounded(12_000_000))
            2 -> {
                val bytes = repo.backup()
                requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
            }
        }
        message.value = R.string.done
    }
}
