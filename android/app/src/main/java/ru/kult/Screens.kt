package ru.kult

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.navigation.compose.*
import java.time.*

@Composable
fun Personal(
    vm: KultModel,
    state: ScreenData,
    now: ZonedDateTime,
    visits: Boolean,
    open: (Item) -> Unit,
) {
    val labels = vocabulary()
    val current = state.catalog?.items.orEmpty().associateBy { it.id }
    val records = state.saved.values.filter { (if (visits) it.visited else it.favorite) != null }
    val rows = records.map { saved -> current[saved.id] ?: saved.item() }
    val ordered =
        if (visits) rows.sortedByDescending { state.saved[it.id]?.visited }
        else
            rows.filter { it.active(now) }.sortedBy { it.sortAt } +
                rows.filterNot { it.active(now) }.sortedByDescending { it.sortAt }
    LazyColumn(contentPadding = insets) {
        item {
            Header(tr(if (visits) R.string.visits else R.string.favorites))
            if (rows.isEmpty()) Hint(tr(if (visits) R.string.no_visits else R.string.no_fav))
        }
        itemsIndexed(ordered, key = { _, i -> i.id }) { n, i ->
            if (!visits && (n == 0 || i.active(now) != ordered[n - 1].active(now)))
                Section(tr(if (i.active(now)) R.string.future else R.string.history))
            val saved = state.saved.getValue(i.id)
            val extra =
                when {
                    visits ->
                        listOfNotNull(
                                saved.rating?.let { "★".repeat(it) },
                                saved.note.takeIf { it.isNotBlank() },
                            )
                            .joinToString("  ")
                    i.id !in current -> tr(R.string.missing)
                    saved.item().sortAt != i.sortAt -> tr(R.string.changed)
                    else -> null
                }
            Listing(vm, i, saved, labels, open, extra)
        }
    }
}

@Composable
fun External(label: String, url: String, primary: Boolean = false) {
    val context = LocalContext.current
    val launch: () -> Unit = {
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, secure(url).toUri())
                    .addCategory(Intent.CATEGORY_BROWSABLE)
            )
        } catch (_: Exception) {
            Toast.makeText(context, R.string.external_error, Toast.LENGTH_SHORT).show()
        }
    }
    if (primary)
        Button(onClick = launch, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(label)
        }
    else TextButton(onClick = launch) { Text(label + " ↗") }
}

@Composable
fun Details(
    vm: KultModel,
    state: ScreenData,
    item: Item,
    now: ZonedDateTime,
    open: (Item) -> Unit,
    back: () -> Unit,
) {
    val saved = state.saved[item.id]
    val labels = vocabulary()
    val interests = state.options.interests
    var edit by rememberSaveable { mutableStateOf(false) }
    if (edit) {
        androidx.activity.compose.BackHandler { edit = false }
        VisitEditor(vm, item, saved) { edit = false }
        return
    }
    val sessions =
        state.catalog
            ?.items
            .orEmpty()
            .filter { it.eventId == item.eventId && it.id != item.id }
            .sortedBy { it.sortAt }
    LazyColumn(contentPadding = insets) {
        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = back) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, tr(R.string.back))
                }
                Heart(vm, item, saved)
            }
            Text(
                ((item.categories + item.tags).mapNotNull { labels[it] } +
                        listOfNotNull(item.event.text("age_rating")))
                    .joinToString(" · "),
                color = accent,
            )
            Text(
                item.title,
                Modifier.padding(vertical = 12.dp),
                fontSize = 28.sp,
                lineHeight = 33.sp,
                fontWeight = FontWeight.Bold,
            )
            Badge(item)
            Text(schedule(item), fontSize = 20.sp, fontWeight = FontWeight.Medium)
            Hint(listOfNotNull(item.venue, item.place.text("address")).joinToString("\n"))
            Text(money(item), Modifier.padding(bottom = 12.dp))
            item.event.text("short_description")?.takeIf { it.isNotBlank() }?.let { Hint(it) }
            if (item.status != "cancelled" && !item.sold && item.active(now)) {
                item.ticket?.let { External(tr(R.string.ticket), it, true) }
                item.registration?.let { External(tr(R.string.registration), it, true) }
            }
            OutlinedButton(
                onClick = { edit = true },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(tr(if (saved?.visited != null) R.string.edit else R.string.visit))
            }
            if (saved?.visited != null)
                Hint(
                    listOfNotNull(saved.rating?.let { "★".repeat(it) }, saved.note)
                        .joinToString(" ")
                )
            if (item.status != "cancelled") {
                Section(tr(R.string.why))
                val reasons =
                    listOfNotNull(
                        if (interests.affinity(item) > .5) tr(R.string.interest) else null,
                        if (item.active(now) && item.day <= now.toLocalDate().plusDays(7))
                            tr(R.string.soon)
                        else null,
                        if (interests.social && item.social) tr(R.string.talk) else null,
                    )
                Hint(if (reasons.isEmpty()) tr(R.string.quality) else reasons.joinToString(" · "))
            }
            Section(tr(R.string.sources))
            Hint(tr(R.string.verified, stamp(item.verified)))
            item.sources.forEach { (id, url) ->
                val name =
                    state.catalog
                        ?.reports
                        ?.find { it.optString("source_id") == id }
                        ?.optString("name") ?: id
                External(tr(R.string.source, name), url)
            }
            if (sessions.isNotEmpty()) Section(tr(R.string.sessions))
        }
        items(sessions, key = { it.id }) { other ->
            Listing(vm, other, state.saved[other.id], labels, open)
        }
    }
}

@Composable
fun VisitEditor(vm: KultModel, item: Item, saved: Saved?, close: () -> Unit) {
    var rating by rememberSaveable { mutableIntStateOf(saved?.rating ?: 0) }
    var note by rememberSaveable { mutableStateOf(saved?.note ?: "") }
    Column(Modifier.padding(insets).verticalScroll(rememberScrollState()).imePadding()) {
        Header(tr(R.string.visits))

        Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Hint(schedule(item))
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            for (n in 1..5) IconButton(onClick = { rating = if (n == rating) 0 else n }) {
                Icon(
                    Icons.Default.Star,
                    tr(R.string.rating, n),
                    tint = if (n <= rating) accent else muted.copy(alpha = .45f),
                )
            }
        }
        OutlinedTextField(
            note,
            { note = it.take(2000) },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(tr(R.string.note)) },
            minLines = 3,
            maxLines = 5,
        )
        if (saved?.visited != null)
            TextButton(
                onClick = {
                    vm.visit(item, null, "", true)
                    close()
                }
            ) {
                Text(tr(R.string.delete_visit), color = MaterialTheme.colorScheme.error)
            }
        Row(
            Modifier.fillMaxWidth().padding(top = 20.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = close) { Text(tr(R.string.cancel)) }
            Button(
                onClick = {
                    vm.visit(item, rating.takeIf { it > 0 }, note)
                    close()
                }
            ) {
                Text(tr(R.string.save))
            }
        }
    }
}

@Composable
fun InterestsScreen(options: Options, modifier: Modifier, save: (Options) -> Unit) {
    var pick by remember { mutableStateOf(options.interests) }
    val labels = vocabulary()
    Column(modifier.padding(horizontal = 18.dp)) {
        LazyColumn(Modifier.weight(1f)) {
            item {
                Header(tr(if (options.welcome) R.string.intro else R.string.interests))
                Hint(tr(R.string.intro_text))
                OutlinedButton(
                    onClick = {
                        pick =
                            Interests(
                                listOf(
                                        "arthouse",
                                        "filmclub",
                                        "literature",
                                        "lecture",
                                        "theatre",
                                        "exhibition",
                                        "classical",
                                        "discussion",
                                        "open",
                                    )
                                    .associateWith { 4 },
                                true,
                            )
                    }
                ) {
                    Text(tr(R.string.preset))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.social), Modifier.weight(1f))
                    Switch(pick.social, { pick = pick.copy(social = it) })
                }
                Section(tr(R.string.category))
            }
            items(labels.keys.toList(), key = { it }) { id ->
                if (id == "discussion") Section(tr(R.string.formats))
                val level = pick.weights[id] ?: 2
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(labels.getValue(id), Modifier.weight(1f), fontSize = 15.sp)
                    Slider(
                        level.toFloat(),
                        { pick = pick.copy(weights = pick.weights + (id to it.toInt())) },
                        modifier = Modifier.weight(.85f).heightIn(min = 54.dp),
                        steps = 3,
                        valueRange = 0f..4f,
                    )
                    Text(level.toString(), Modifier.padding(start = 10.dp))
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = { save(options) }) {
                Text(tr(if (options.welcome) R.string.skip else R.string.cancel))
            }
            Button(onClick = { save(options.copy(interests = pick)) }) { Text(tr(R.string.save)) }
        }
    }
}

@Composable
fun ImportCatalog(vm: KultModel) {
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
            it?.let { vm.document(it, 0) }
        }
    TextButton(
        onClick = {
            picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
        }
    ) {
        Text(tr(R.string.import_json))
    }
}

@Composable
fun Settings(vm: KultModel, s: ScreenData, interests: () -> Unit) {
    var clear by remember { mutableStateOf(false) }
    val failed by vm.failed.collectAsState()
    val export =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) {
            it?.let { vm.document(it, 2) }
        }
    val restore =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
            it?.let { vm.document(it, 1) }
        }
    LazyColumn(contentPadding = insets) {
        item {
            Header(tr(R.string.settings))
            Text(tr(R.string.city), fontSize = 19.sp)
            OutlinedButton(onClick = interests) { Text(tr(R.string.interests)) }
            Section(tr(R.string.sync))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    s.synced?.let { Text(tr(R.string.synced, stamp(Instant.ofEpochMilli(it)))) }
                    s.catalog?.let { Hint(tr(R.string.generated, stamp(it.generated))) }
                    if (failed)
                        Hint(
                            if (s.catalog == null) tr(R.string.nodata)
                            else tr(R.string.offline, stamp(s.catalog.generated))
                        )
                }
                SyncButton(vm)
            }
            ImportCatalog(vm)
            Section(tr(R.string.sources))
        }
        items(s.catalog?.reports.orEmpty()) { report ->
            val code =
                when (report.getString("status")) {
                    "ok" -> R.string.ok
                    "partial",
                    "limit" -> R.string.partial
                    else -> R.string.unverified
                }
            Text(report.getString("name"), fontWeight = FontWeight.SemiBold)
            Hint(
                listOfNotNull(
                        tr(R.string.coverage, report.getInt("count"), tr(code)),
                        report.text("last_success")?.let {
                            runCatching { stamp(Instant.parse(it)) }.getOrNull()
                        },
                        report.text("limitations"),
                    )
                    .joinToString("\n")
            )
        }
        item {
            Section(tr(R.string.data))
            Hint(tr(R.string.privacy))
            TextButton(onClick = { export.launch("kult-user.json") }) { Text(tr(R.string.export)) }
            Hint(tr(R.string.restore_warning))
            TextButton(onClick = { restore.launch(arrayOf("application/json", "text/plain")) }) {
                Text(tr(R.string.restore))
            }
            TextButton(onClick = { clear = true }) {
                Text(tr(R.string.erase), color = MaterialTheme.colorScheme.error)
            }
            Hint(tr(R.string.licenses, BuildConfig.VERSION_NAME))
        }
    }
    if (clear)
        AlertDialog(
            onDismissRequest = { clear = false },
            text = { Text(tr(R.string.confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.clear()
                        clear = false
                    }
                ) {
                    Text(tr(R.string.remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { clear = false }) { Text(tr(R.string.cancel)) }
            },
        )
}
