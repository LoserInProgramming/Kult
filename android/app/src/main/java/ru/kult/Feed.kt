package ru.kult

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.compose.*
import java.time.*
import java.time.format.DateTimeFormatter

private val night = Color(0xFF101012)
val panel = Color(0xFF1C1C1E)
val accent = Color(0xFFC9E993)
val muted = Color(0xFFB4B4BD)
val palette =
    darkColorScheme(
        background = night,
        surface = night,
        onBackground = Color(0xFFF5F5F7),
        primary = accent,
        onPrimary = night,
        secondaryContainer = Color(0xFF35452B),
        onSecondaryContainer = accent,
        surfaceContainer = panel,
        surfaceContainerHigh = Color(0xFF27272A),
        onSurfaceVariant = muted,
    )
val round = RoundedCornerShape(18.dp)
val dateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM, EEE", ru)
val clock: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", ru)

fun stamp(t: Instant): String =
    DateTimeFormatter.ofPattern("d MMM yyyy · HH:mm", ru).format(t.atZone(omsk))

@Composable
fun vocabulary(): Map<String, String> =
    (stringArrayResource(R.array.categories_ids)
            .zip(stringArrayResource(R.array.categories_labels)) +
            stringArrayResource(R.array.tags_ids).zip(stringArrayResource(R.array.tags_labels)))
        .toMap()

@Composable
fun KultApp(vm: KultModel) {
    MaterialTheme(colorScheme = palette) {
        val data by vm.screen.collectAsState()
        val message by vm.message.collectAsState()
        val snack = remember { SnackbarHostState() }
        val context = LocalContext.current
        LaunchedEffect(message) {
            message?.let {
                snack.showSnackbar(context.getString(it))
                vm.message.value = null
            }
        }
        val state = data
        if (state == null) {
            Surface(Modifier.fillMaxSize()) {
                Box(contentAlignment = Alignment.Center) { Text(tr(R.string.loading)) }
            }
            return@MaterialTheme
        }
        val nav = rememberNavController()
        val entry by nav.currentBackStackEntryAsState()
        val tabs = listOf("feed", "favorites", "visits", "settings")
        val titles = listOf(R.string.feed, R.string.favorites, R.string.visits, R.string.settings)
        val icons =
            listOf(
                Icons.Default.DateRange,
                Icons.Default.Favorite,
                Icons.Default.Star,
                Icons.Default.Settings,
            )
        val route = entry?.destination?.route
        val now by vm.now.collectAsState()
        val opening = state.options.welcome
        if (opening) {
            Surface(Modifier.fillMaxSize()) {
                InterestsScreen(state.options, Modifier.safeDrawingPadding()) {
                    vm.config(it.copy(welcome = false))
                }
            }
            return@MaterialTheme
        }
        Scaffold(
            snackbarHost = { SnackbarHost(snack) },
            bottomBar = {
                if (route in tabs)
                    NavigationBar(containerColor = panel) {
                        tabs.forEachIndexed { index, tab ->
                            NavigationBarItem(
                                selected = tab == route,
                                onClick = {
                                    if (tab != route)
                                        nav.navigate(tab) {
                                            popUpTo("feed") { saveState = true }
                                            launchSingleTop = true
                                            restoreState = true
                                        }
                                },
                                icon = { Icon(icons[index], null) },
                                label = { Text(tr(titles[index]), fontSize = 11.sp, maxLines = 1) },
                            )
                        }
                    }
            },
        ) { padding ->
            val open: (Item) -> Unit = { nav.navigate("item/" + it.id) { launchSingleTop = true } }
            NavHost(nav, "feed", Modifier.padding(padding).fillMaxSize()) {
                composable("feed") { Feed(vm, state, now, open) }
                composable("favorites") { Personal(vm, state, now, false, open) }
                composable("visits") { Personal(vm, state, now, true, open) }
                composable("settings") { Settings(vm, state) { nav.navigate("interests") } }
                composable("interests") {
                    InterestsScreen(state.options, Modifier) {
                        vm.config(it)
                        nav.popBackStack()
                    }
                }
                composable("item/{id}") { back ->
                    val id = back.arguments?.getString("id") ?: ""
                    val item = state.catalog?.items?.find { it.id == id } ?: state.saved[id]?.item()
                    if (item != null) Details(vm, state, item, now, open) { nav.popBackStack() }
                    else LaunchedEffect(id) { nav.popBackStack() }
                }
            }
        }
    }
}

@Composable
fun Header(text: String, action: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            Modifier.weight(1f),
            fontSize = 32.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-1).sp,
        )
        action()
    }
}

@Composable
fun Hint(text: String) {
    Text(
        text,
        Modifier.padding(vertical = 8.dp),
        color = muted,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    )
}

@Composable
fun Section(text: String) {
    Text(
        text,
        Modifier.padding(top = 16.dp, bottom = 6.dp),
        color = accent,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
    )
}

@Composable
fun Strip(names: List<String>, selected: Int, choose: (Int) -> Unit) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        names.forEachIndexed { i, name ->
            FilterChip(
                selected == i,
                { choose(i) },
                { Text(name) },
                shape = RoundedCornerShape(24.dp),
            )
        }
    }
}

@Composable
fun SyncButton(vm: KultModel) {
    val busy by vm.working.collectAsState()
    IconButton(onClick = { vm.sync() }, enabled = !busy) {
        if (busy) CircularProgressIndicator(Modifier.size(21.dp), strokeWidth = 2.dp)
        else Icon(Icons.Default.Refresh, tr(R.string.refresh))
    }
}

val insets = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp)

@Composable
fun Feed(vm: KultModel, state: ScreenData, now: ZonedDateTime, open: (Item) -> Unit) {
    val opts = state.options
    var query by rememberSaveable { mutableStateOf("") }
    val filter = opts.filter.copy(query = query)
    val labels = vocabulary()
    var show by rememberSaveable { mutableStateOf(false) }
    val failed by vm.failed.collectAsState()
    val busy by vm.working.collectAsState()
    val catalog = state.catalog
    val current = catalog?.items.orEmpty().filter { it.active(now) }
    val rows =
        opts.interests.order(
            current.filter {
                filter.matches(it, now.toLocalDate(), labels) &&
                    (filter.all || it.status != "cancelled")
            },
            now,
            filter.all,
        )
    val list = rememberLazyListState()
    LaunchedEffect(filter) { list.scrollToItem(0) }
    fun set(f: Filter) {
        vm.config(opts.copy(filter = f.copy(query = "")))
    }
    LazyColumn(state = list, contentPadding = insets, modifier = Modifier.fillMaxSize()) {
        item {
            Header(tr(R.string.feed)) {
                Text(tr(R.string.city), fontSize = 16.sp, color = accent)
                SyncButton(vm)
            }
            Row(
                Modifier.fillMaxWidth()
                    .padding(bottom = 12.dp)
                    .background(panel, round)
                    .padding(4.dp)
            ) {
                listOf(R.string.for_you, R.string.all).forEachIndexed { index, res ->
                    val active = filter.all == (index == 1)
                    Surface(
                        onClick = { set(filter.copy(all = index == 1)) },
                        modifier = Modifier.weight(1f),
                        shape = round,
                        color = if (active) accent else Color.Transparent,
                        contentColor = if (active) night else muted,
                    ) {
                        Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                            Text(tr(res), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    query,
                    { query = it },
                    Modifier.weight(1f),
                    singleLine = true,
                    shape = round,
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    placeholder = { Text(tr(R.string.search), maxLines = 1, fontSize = 14.sp) },
                )
                val count = listOf(filter.category != "", filter.price != 0).count { it }
                TextButton(onClick = { show = true }) {
                    Text(tr(R.string.filters) + if (count > 0) " · $count" else "")
                }
            }
            Strip(stringArrayResource(R.array.dates).toList(), filter.dates) {
                set(filter.copy(dates = it))
            }
            if (failed && catalog != null) Hint(tr(R.string.offline, stamp(catalog.generated)))
            if (catalog != null && catalog.generated.isBefore(now.toInstant().minusSeconds(172800)))
                Hint(tr(R.string.outdated))
            if (catalog == null) {
                Hint(tr(if (busy) R.string.loading else R.string.nodata))
                ImportCatalog(vm)
            } else if (rows.isEmpty()) {
                Hint(tr(if (current.isEmpty()) R.string.nothing else R.string.empty))
                TextButton(
                    onClick = {
                        query = ""
                        set(Filter(all = true))
                    }
                ) {
                    Text(tr(R.string.clear))
                }
            }
        }
        itemsIndexed(rows, key = { _, i -> i.id }) { n, i ->
            if (filter.all && (n == 0 || rows[n - 1].day != i.day))
                Section(i.day.format(dateFormat))
            Listing(vm, i, state.saved[i.id], labels, open)
        }
    }
    if (show)
        FilterDialog(filter, labels, { show = false }) {
            set(it)
            show = false
        }
}

@Composable
fun FilterDialog(
    initial: Filter,
    labels: Map<String, String>,
    close: () -> Unit,
    submit: (Filter) -> Unit,
) {
    var f by remember { mutableStateOf(initial) }
    val ids = listOf("") + stringArrayResource(R.array.categories_ids).toList()
    var expanded by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(tr(R.string.filters)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Section(tr(R.string.category))
                Box {
                    OutlinedButton(onClick = { expanded = true }) {
                        Text(labels[f.category] ?: tr(R.string.all_categories))
                        Icon(Icons.Default.ArrowDropDown, null)
                    }
                    DropdownMenu(expanded, { expanded = false }) {
                        ids.forEach { id ->
                            DropdownMenuItem(
                                text = { Text(labels[id] ?: tr(R.string.all_categories)) },
                                onClick = {
                                    f = f.copy(category = id)
                                    expanded = false
                                },
                            )
                        }
                    }
                }
                Section(tr(R.string.price))
                stringArrayResource(R.array.prices).forEachIndexed { n, name ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { f = f.copy(price = n) }
                            .heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(f.price == n, null)
                        Spacer(Modifier.width(10.dp))
                        Text(name)
                    }
                }
                if (f.price in 2..3) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (f.price == 3)
                            OutlinedTextField(
                                f.low,
                                { f = f.copy(low = it.filter(Char::isDigit).take(8)) },
                                Modifier.weight(1f),
                                label = { Text(tr(R.string.min_rub)) },
                                keyboardOptions =
                                    KeyboardOptions(keyboardType = KeyboardType.Number),
                            )
                        OutlinedTextField(
                            f.high,
                            { f = f.copy(high = it.filter(Char::isDigit).take(8)) },
                            Modifier.weight(1f),
                            label = { Text(tr(R.string.max_rub)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                    }
                    Hint(tr(R.string.price_explain))
                }
            }
        },
        confirmButton = { TextButton(onClick = { submit(f) }) { Text(tr(R.string.apply)) } },
        dismissButton = {
            TextButton(onClick = { submit(Filter(all = f.all)) }) { Text(tr(R.string.clear)) }
        },
    )
}

@Composable
fun money(item: Item): String {
    fun rub(v: Long?) =
        java.math.BigDecimal.valueOf(v ?: 0L, 2)
            .stripTrailingZeros()
            .toPlainString()
            .replace('.', ',')
    return when (item.priceType) {
        "free" -> tr(R.string.free)
        "from" -> tr(R.string.from_price, rub(item.min))
        "range" -> rub(item.min) + "–" + rub(item.max) + " ₽"
        "fixed" -> rub(item.min) + " ₽"
        else -> tr(R.string.price_unknown)
    }
}

@Composable
fun schedule(item: Item): String {
    val date = item.day.format(DateTimeFormatter.ofPattern("d MMM", ru))
    return if (item.last > item.day)
        date + " – " + item.last.format(DateTimeFormatter.ofPattern("d MMM yyyy", ru))
    else date + " · " + (item.start?.format(clock) ?: tr(R.string.time_unknown))
}

@Composable
fun Badge(item: Item) {
    val flags =
        listOfNotNull(
            when (item.status) {
                "cancelled" -> tr(R.string.cancelled)
                "postponed" -> tr(R.string.moved)
                else -> null
            },
            if (item.sold) tr(R.string.sold) else null,
            if (item.stale) tr(R.string.unverified) else null,
        )
    if (flags.isNotEmpty())
        Text(
            flags.joinToString(" · "),
            color = if (item.status == "cancelled") MaterialTheme.colorScheme.error else accent,
            fontSize = 13.sp,
        )
}

@Composable
fun Heart(vm: KultModel, item: Item, saved: Saved?) {
    val marked = saved?.favorite != null
    IconButton(onClick = { vm.favorite(item) }) {
        Icon(
            if (marked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
            tr(if (marked) R.string.fav_del else R.string.fav_add),
            tint = if (marked) accent else muted,
        )
    }
}

@Composable
fun Listing(
    vm: KultModel,
    item: Item,
    saved: Saved?,
    labels: Map<String, String>,
    open: (Item) -> Unit,
    extra: String? = null,
) {
    Surface(
        onClick = { open(item) },
        color = panel,
        shape = round,
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 12.dp)) {
            Column(
                Modifier.weight(1f).padding(top = 7.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    schedule(item),
                    color = accent,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    item.title,
                    fontSize = 18.sp,
                    lineHeight = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    item.venue,
                    color = muted,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    listOfNotNull(labels[item.categories.first()], money(item))
                        .joinToString("  ·  "),
                    fontSize = 13.sp,
                    color = muted,
                )
                Badge(item)
                if (!extra.isNullOrBlank())
                    Text(
                        extra,
                        fontSize = 14.sp,
                        color = accent,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
            }
            Heart(vm, item, saved)
        }
    }
}
