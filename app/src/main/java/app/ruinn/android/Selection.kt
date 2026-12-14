package app.ruinn.android

import android.content.pm.PackageManager
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.graphics.drawable.toBitmap
import java.io.File
import java.util.Locale
import kotlinx.coroutines.*

fun mb(n: Long): String {
    val unit =
        when {
            n >= 1_000_000_000 -> "ГБ" to 1e9
            n >= 1_000_000 -> "МБ" to 1e6
            n >= 1000 -> "КБ" to 1e3
            else -> return "$n Б"
        }
    return "%.2f".format(Locale.ROOT, n / unit.second).trimEnd('0').trimEnd('.').replace('.', ',') +
        " " +
        unit.first
}

data class Category(val name: String, val icon: Int, val open: () -> Unit)

@Composable
fun Categories(categories: List<Category>) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns =
            (maxWidth.value / (132 * LocalDensity.current.fontScale.coerceAtLeast(1f)))
                .toInt()
                .coerceIn(1, 2)
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            categories.chunked(columns).forEach { row ->
                Row(
                    Modifier.height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    row.forEach { category ->
                        Surface(
                            onClick = category.open,
                            shape = shape,
                            color = card,
                            border = BorderStroke(1.dp, line),
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        ) {
                            Column(
                                Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(painterResource(category.icon), null, tint = blue)
                                Text(
                                    category.name,
                                    color = white,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

data class SelectionGroup(val files: List<Item>) {
    val title = files.first().displayName
    val bytes = files.sumOf { it.size }
    val date = files.first().date
}

fun selectionGroups(items: List<Item>): List<SelectionGroup> {
    val split = items.filter { it.packageId != null }.groupBy { it.packageId }
    return items.mapNotNull { item ->
        val parts = split[item.packageId]
        when {
            parts == null -> SelectionGroup(listOf(item))
            parts.first() === item -> SelectionGroup(parts)
            else -> null
        }
    }
}

@Composable
fun Review(m: Model) {
    var search by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableIntStateOf(0) }
    var clear by remember { mutableStateOf(false) }
    val all = m.items.toList()
    val groups = remember(all) { selectionGroups(all) }
    val visible =
        remember(groups, search, sort) {
            groups
                .filter { it.title.contains(search.trim(), true) }
                .sortedWith(
                    when (sort) {
                        1 -> compareByDescending { it.bytes }
                        2 -> compareByDescending { it.date }
                        else -> compareBy { it.title.lowercase() }
                    }
                )
        }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (groups.isEmpty()) {
            item {
                Icon(
                    painterResource(R.drawable.package_open),
                    null,
                    tint = blue,
                    modifier = Modifier.size(36.dp),
                )
                Header("Список пуст")
                Hint("Вернитесь к выбору, чтобы добавить файлы.")
            }
        } else {
            item {
                OutlinedTextField(
                    search,
                    { search = it },
                    singleLine = true,
                    shape = shape,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Поиск по имени") },
                    leadingIcon = { Icon(painterResource(R.drawable.search), null) },
                    trailingIcon = {
                        if (search.isNotEmpty())
                            IconButton({ search = "" }) {
                                Icon(painterResource(R.drawable.x), "Сбросить поиск")
                            }
                    },
                )
            }
            item {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf("Имя", "Размер", "Дата").forEachIndexed { i, name ->
                        FilterChip(sort == i, { sort = i }, label = { Text(name) })
                    }
                }
            }
            if (visible.isEmpty()) item { Hint("Совпадений нет. Измените запрос.") }
            items(visible) { group ->
                val entry = group.files.first()
                Surface(shape = shape, color = card, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (entry.packageId == null) key(entry) { PreviewImage(entry) }
                            else AppIcon(entry.packageId, group.title)
                            Text(group.title, color = white)
                            Hint(
                                mb(group.bytes) +
                                    if (entry.packageId == null) ""
                                    else " · APK × " + group.files.size
                            )
                        }
                        IconButton(
                            onClick = { m.removeSelection(group.files) },
                            enabled = !m.locked && m.busy == 0,
                        ) {
                            Icon(
                                painterResource(R.drawable.x),
                                "Убрать " + group.title,
                                tint = gray,
                            )
                        }
                    }
                }
            }
            item {
                TextButton({ clear = true }, enabled = !m.locked && m.busy == 0) {
                    Text("Очистить список", color = red)
                }
            }
        }
        item { Action("Добавить ещё", R.drawable.files) { m.page = "Выбор" } }
    }
    if (clear)
        AlertDialog(
            onDismissRequest = { clear = false },
            title = { Text("Очистить весь список?") },
            text = { Text("Исходные файлы останутся на устройстве.") },
            confirmButton = {
                Button({
                    clear = false
                    m.removeSelection(all)
                }) {
                    Text("Очистить")
                }
            },
            dismissButton = { TextButton({ clear = false }) { Text("Назад") } },
        )
}

@Composable
private fun AppIcon(id: String, label: String) {
    val pm = androidx.compose.ui.platform.LocalContext.current.packageManager
    val px = with(LocalDensity.current) { 44.dp.roundToPx() }
    val bitmap by
        produceState<ImageBitmap?>(null, id, px) {
            value =
                withContext(Dispatchers.IO) {
                    runCatching { pm.getApplicationIcon(id).toBitmap(px, px).asImageBitmap() }
                        .getOrNull()
                }
        }
    val icon = bitmap
    if (icon != null) Image(icon, "Значок $label", Modifier.size(44.dp))
    else Icon(painterResource(R.drawable.blocks), null, Modifier.size(44.dp), tint = gray)
}

internal fun appMatches(label: String, id: String, query: String): Boolean {
    val q = query.trim()
    return label.contains(q, true) || id.contains(q, true)
}

private data class Installed(
    val label: String,
    val id: String,
    val version: Long,
    val paths: List<String>,
    val count: Int,
)

@Composable
fun Apps(m: Model, pm: PackageManager) {
    var query by rememberSaveable { mutableStateOf("") }
    val apps by
        produceState<List<Installed>?>(null) {
            value =
                withContext(Dispatchers.IO) {
                    val intent =
                        android.content
                            .Intent(android.content.Intent.ACTION_MAIN)
                            .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                    val visible =
                        pm.queryIntentActivities(intent, 0).mapTo(HashSet()) {
                            it.activityInfo.packageName
                        }
                    pm.getInstalledPackages(0)
                        .mapNotNull { pkg ->
                            val info = pkg.applicationInfo ?: return@mapNotNull null
                            if (pkg.packageName !in visible || info.sourceDir == null)
                                return@mapNotNull null
                            Installed(
                                info.loadLabel(pm).toString(),
                                pkg.packageName,
                                pkg.longVersionCode,
                                listOf(info.sourceDir) + info.splitSourceDirs.orEmpty(),
                                1 + pkg.splitNames.orEmpty().size,
                            )
                        }
                        .sortedBy { it.label.lowercase() }
                }
        }
    val matches =
        remember(apps, query) { apps.orEmpty().filter { appMatches(it.label, it.id, query) } }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            query,
            { query = it },
            Modifier.fillMaxWidth(),
            label = { Text("Поиск приложений") },
            placeholder = { Text("Название или пакет") },
            leadingIcon = { Icon(painterResource(R.drawable.search), null) },
            trailingIcon = {
                if (query.isNotEmpty())
                    IconButton({ query = "" }) {
                        Icon(painterResource(R.drawable.x), "Сбросить поиск")
                    }
            },
            singleLine = true,
            shape = shape,
        )
        if (apps == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (matches.isEmpty()) Hint("Приложения не найдены")
        val list = rememberLazyListState()
        LaunchedEffect(query) { list.scrollToItem(0) }
        LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(matches, key = { it.id }) { app ->
                val selected = m.items.any { it.packageId == app.id }
                Surface(
                    checked = selected,
                    onCheckedChange = {
                        if (selected) m.removeSelection(m.items.filter { it.packageId == app.id })
                        else {
                            m.discardUndo()
                            m.work {
                                val parts = app.paths.map(::File)
                                if (
                                    parts.size != app.count ||
                                        parts.any {
                                            !it.isFile || !it.canRead() || !validSize(it.length())
                                        }
                                )
                                    m.status = "Не удалось прочитать комплект APK"
                                else
                                    m.items.addAll(
                                        parts.map {
                                            Item(
                                                app.id + "-" + app.version + "/" + it.name,
                                                it,
                                                packageId = app.id,
                                                displayName = app.label,
                                            )
                                        }
                                    )
                            }
                        }
                    },
                    enabled = !m.locked && m.busy == 0,
                    shape = shape,
                    color = card,
                    border = BorderStroke(1.dp, if (selected) blue else line),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppIcon(app.id, app.label)
                        Column(Modifier.weight(1f)) {
                            Text(
                                app.label,
                                color = white,
                                fontWeight = FontWeight.Medium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                app.id,
                                color = gray,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Checkbox(selected, null)
                    }
                }
            }
        }
    }
}
