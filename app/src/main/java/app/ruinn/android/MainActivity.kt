@file:Suppress("DEPRECATION")

package app.ruinn.android

import android.Manifest.permission.*
import android.content.Intent
import android.net.Uri
import android.os.*
import android.provider.ContactsContract.Contacts
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import androidx.documentfile.provider.DocumentFile
import com.google.zxing.*
import com.journeyapps.barcodescanner.*
import kotlinx.coroutines.*

val bg = Color(0xff090D14)
val sub = Color(0xff101722)
val card = Color(0xff161F2D)
val line = Color(0xff253247)
val blue = Color(0xff518CFF)
val white = Color(0xffEDF2FA)
val gray = Color(0xff8D9DB5)
val green = Color(0xff42D6A4)
val red = Color(0xffFF6174)
val shape = RoundedCornerShape(18.dp)

class MainActivity : ComponentActivity() {
    private val m by viewModels<Model>()
    private var after: () -> Unit = {}
    private val permissions =
        registerForActivityResult(RequestMultiplePermissions()) {
            if (it.all { p -> p.key == POST_NOTIFICATIONS || p.value }) after()
            else m.status = "Нет разрешения · повторите поиск или откройте настройки"
        }

    fun access(action: () -> Unit) {
        after = action
        val required =
            if (Build.VERSION.SDK_INT >= 33) arrayOf(NEARBY_WIFI_DEVICES, POST_NOTIFICATIONS)
            else arrayOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION)
        if (
            required.all {
                checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }
        )
            action()
        else permissions.launch(required)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        m.share(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        if (savedInstanceState == null) m.share(intent)
        val discovery =
            if (Build.VERSION.SDK_INT >= 33) NEARBY_WIFI_DEVICES else ACCESS_FINE_LOCATION
        if (
            checkSelfPermission(discovery) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED && !m.listening && !m.sending
        )
            m.radio.find()
        setContent {
            val inter = FontFamily(Font(R.font.inter))
            MaterialTheme(
                colorScheme =
                    darkColorScheme(
                        primary = blue,
                        onPrimary = bg,
                        background = bg,
                        surface = sub,
                        onSurface = white,
                        outline = line,
                        error = red,
                    )
            ) {
                CompositionLocalProvider(
                    LocalTextStyle provides
                        androidx.compose.ui.text.TextStyle(
                            fontFamily = inter,
                            fontSize = 16.sp,
                            color = white,
                        )
                ) {
                    Screen(m, ::access)
                }
            }
        }
    }
}

@Composable
fun Action(
    label: String,
    icon: Int = 0,
    primary: Boolean = false,
    enabled: Boolean = true,
    click: () -> Unit,
) {
    val h = LocalHapticFeedback.current
    Surface(
        onClick = {
            h.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            click()
        },
        enabled = enabled,
        shape = shape,
        color = if (primary && enabled) blue else card,
        border = BorderStroke(1.dp, if (primary && enabled) blue else line),
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
    ) {
        Row(
            Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val ink = if (!enabled) gray else if (primary) bg else white
            if (icon != 0)
                Icon(
                    painterResource(icon),
                    null,
                    tint = if (!enabled) gray else if (primary) bg else blue,
                )
            Text(label, color = ink, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
fun Header(s: String) =
    Text(
        s,
        fontSize = 19.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 14.dp),
    )

@Composable fun Hint(s: String) = Text(s, color = gray, fontSize = 14.sp)

@Composable
fun Screen(m: Model, access: (() -> Unit) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    var cancelTarget by remember { mutableStateOf<Link?>(null) }
    var cancelAll by remember { mutableStateOf(false) }
    var origin by rememberSaveable { mutableStateOf("Выбор") }
    val selection = m.items.toList()
    val volume = remember(selection) { mb(selection.sumOf { it.size }) }
    val files =
        rememberLauncherForActivityResult(OpenMultipleDocuments()) { list ->
            m.work { list.forEach { m.add(it) } }
        }
    val tree =
        rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
            uri?.let { m.work { m.tree(requireNotNull(DocumentFile.fromTreeUri(m.app, it))) } }
        }
    val target =
        rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
            uri?.let {
                m.work {
                    m.app.contentResolver.takePersistableUriPermission(
                        it,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                    m.folder = it
                    m.prefs.edit().putString("folder", it.toString()).apply()
                }
            }
        }
    val contact =
        rememberLauncherForActivityResult(PickContact()) { uri ->
            uri?.let {
                m.work {
                    m.app.contentResolver
                        .query(it, arrayOf(Contacts.LOOKUP_KEY), null, null, null)
                        ?.use { c ->
                            if (c.moveToFirst())
                                m.add(
                                    Uri.withAppendedPath(
                                        Contacts.CONTENT_VCARD_URI,
                                        c.getString(0),
                                    ),
                                    name = "Контакт.vcf",
                                )
                        }
                }
            }
        }
    val contactsPermission =
        rememberLauncherForActivityResult(RequestPermission()) { ok ->
            if (ok) contact.launch(null)
            else m.status = "Для экспорта vCard нужен доступ к контактам"
        }
    val scanner =
        rememberLauncherForActivityResult(ScanContract()) { result ->
            result.contents?.let { value ->
                val data = value.split("|")
                if (
                    data.size == 5 &&
                        data[0] == "ruinn/1" &&
                        (data.last().toLongOrNull() ?: 0) > System.currentTimeMillis()
                ) {
                    m.scanned = value
                    m.chosen.clear()
                    m.peers[data[1]]?.let { m.chosen.add(it) }
                    access { m.radio.find() }
                } else m.status = "Код устарел"
            }
        }
    fun back() {
        if (m.page == "Получить" && m.links.none { !it.ended }) m.radio.stop()
        m.page =
            when (m.page) {
                "Приложения",
                "Текст и ссылки",
                "Выбрано" -> "Выбор"
                "Кому отправить" -> if (m.bench) "Настройки" else origin
                else -> "Ruinn"
            }
    }
    BackHandler(m.page != "Ruinn") { back() }
    val home = m.page == "Ruinn"
    Column(
        Modifier.fillMaxSize()
            .background(bg)
            .safeDrawingPadding()
            .imePadding()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 12.dp),
        ) {
            if (!home)
                IconButton(onClick = { back() }) {
                    Icon(painterResource(R.drawable.arrow_left), "Назад", tint = white)
                }
            Text(
                if (m.page == "Выбор") "Что отправить?" else m.page,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            if (home)
                IconButton(onClick = { m.page = "Настройки" }) {
                    Icon(painterResource(R.drawable.settings), "Настройки", tint = gray)
                }
        }
        if (m.busy > 0) {
            Hint("Подготовка файлов…")
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (m.status.isNotBlank())
            Text(m.status, color = if (m.status.contains("Нет")) red else gray, fontSize = 14.sp)
        Crossfade(m.page, Modifier.weight(1f), animationSpec = tween(210), label = "Экран") { page
            ->
            val pm = m.app.packageManager
            if (page == "Выбрано") Review(m)
            else if (page == "Приложения") Apps(m, pm)
            else
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    when (page) {
                        "Ruinn" -> {
                            item {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(painterResource(R.drawable.smartphone), null, tint = gray)
                                    Text(m.me, Modifier.weight(1f), color = gray)
                                    Surface(
                                        color = sub,
                                        shape = shape,
                                        border = BorderStroke(1.dp, line),
                                    ) {
                                        Text(
                                            "Turbo",
                                            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                            color = blue,
                                            fontSize = 14.sp,
                                        )
                                    }
                                }
                            }
                            if (m.locked)
                                item {
                                    Action("Вернуться к передаче", R.drawable.radio, true) {
                                        m.page =
                                            if (m.listening && m.links.isEmpty()) "Получить"
                                            else "Передача"
                                    }
                                }

                            item {
                                Action("Отправить", R.drawable.send, true, enabled = !m.locked) {
                                    m.bench = false
                                    m.page = "Выбор"
                                }
                            }
                            item {
                                Action("Получить", R.drawable.download, enabled = !m.locked) {
                                    access {
                                        m.page = "Получить"
                                        m.listening = true
                                        m.refresh()
                                        m.radio.start()
                                    }
                                }
                            }
                            if (m.links.isNotEmpty() && !m.locked)
                                item {
                                    Action("Передача", R.drawable.radio) { m.page = "Передача" }
                                }
                            item { Header("Устройства рядом") }
                            if (m.peers.isEmpty())
                                item { Hint("На другом телефоне нажмите „Получить“") }
                            items(m.peers.values.toList()) { p ->
                                Action(p.name, R.drawable.radio, enabled = !m.locked) {
                                    m.chosen.clear()
                                    m.chosen.add(p)
                                    m.bench = false
                                    m.page = "Выбор"
                                }
                            }
                            item {
                                TextButton(
                                    enabled = !m.locked,
                                    onClick = { access { m.radio.find() } },
                                ) {
                                    Text("Обновить поиск")
                                }
                            }
                            item { Header("Последние передачи") }
                            items(m.history.take(3)) { Hint(it) }
                            if (m.history.isEmpty())
                                item { Hint("Здесь появятся переданные файлы") }
                            item { Action("История", R.drawable.history) { m.page = "История" } }
                        }
                        "История" -> {
                            if (m.history.isEmpty()) item { Hint("Передач пока нет") }
                            items(m.history) { Text(it) }
                        }
                        "Выбор" -> {
                            item {
                                Hint(
                                    "Добавляйте файлы из разных категорий. Перед отправкой можно проверить список."
                                )
                            }
                            item {
                                Categories(
                                    listOf(
                                        Category("Фото", R.drawable.image) {
                                            files.launch(arrayOf("image/*"))
                                        },
                                        Category("Видео", R.drawable.film) {
                                            files.launch(arrayOf("video/*"))
                                        },
                                        Category("Приложения", R.drawable.blocks) {
                                            m.page = "Приложения"
                                        },
                                        Category("Музыка", R.drawable.music) {
                                            files.launch(arrayOf("audio/*"))
                                        },
                                        Category("Документы", R.drawable.file_text) {
                                            files.launch(arrayOf("application/*", "text/*"))
                                        },
                                        Category("Архивы", R.drawable.archive) {
                                            files.launch(
                                                arrayOf(
                                                    "application/zip",
                                                    "application/x-7z-compressed",
                                                    "application/vnd.rar",
                                                    "application/gzip",
                                                    "application/x-tar",
                                                )
                                            )
                                        },
                                        Category("Папки", R.drawable.folder) { tree.launch(null) },
                                        Category("Контакты", R.drawable.contact) {
                                            contactsPermission.launch(READ_CONTACTS)
                                        },
                                        Category("Текст и ссылки", R.drawable.link) {
                                            m.page = "Текст и ссылки"
                                        },
                                        Category("Любые файлы", R.drawable.files) {
                                            files.launch(arrayOf("*/*"))
                                        },
                                    )
                                )
                            }
                        }
                        "Текст и ссылки" -> {
                            item {
                                OutlinedTextField(
                                    text,
                                    { text = it },
                                    label = { Text("Введите текст или ссылку") },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            item {
                                Action("Добавить", primary = true, enabled = text.isNotEmpty()) {
                                    val copy = text
                                    m.work { m.copy("Текст.txt", copy.byteInputStream()) }
                                    text = ""
                                    back()
                                }
                            }
                        }
                        "Кому отправить" -> {
                            item {
                                Action("Сканировать QR-код", R.drawable.scan_qr_code) {
                                    scanner.launch(
                                        ScanOptions()
                                            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                            .setPrompt("Наведите камеру на код")
                                            .setBeepEnabled(false)
                                    )
                                }
                            }
                            if (m.bench)
                                item {
                                    Hint(
                                        "На втором телефоне нажмите „Получить“. Два прогона по 16 МиБ с отдельным подтверждением."
                                    )
                                }
                            if (!m.bench) item { Hint("К отправке · ${selection.size} · $volume") }
                            item { Header("Выбрано ${m.chosen.size} из 2") }
                            if (m.peers.isEmpty())
                                item {
                                    Hint(
                                        "На другом телефоне нажмите „Получить“ и оставьте экран с QR-кодом открытым."
                                    )
                                }
                            if (m.chosen.size == 2)
                                item { Hint("Чтобы выбрать другой телефон, снимите одну отметку.") }
                            items(m.peers.values.toList()) { p ->
                                Action(
                                    (if (p in m.chosen) "✓  " else "") + p.name,
                                    R.drawable.radio,
                                ) {
                                    if (m.chosen.remove(p)) {
                                        if (m.scanned.split("|").getOrNull(1) == p.id)
                                            m.scanned = ""
                                    } else {
                                        if (m.chosen.size < 2) m.chosen.add(p)
                                        else m.status = "Можно выбрать только два телефона"
                                    }
                                }
                            }
                            item {
                                Action("Повторить поиск", R.drawable.refresh_cw) {
                                    access { m.radio.find() }
                                }
                            }
                        }
                        "Получить" -> {
                            item {
                                Action(m.folder?.lastPathSegment ?: "Выбрать папку сохранения") {
                                    target.launch(null)
                                }
                            }
                            item {
                                Hint("Покажите код отправителю. Приём потребует вашего согласия.")
                            }
                            item {
                                val image by
                                    produceState<ImageBitmap?>(null, m.qr) {
                                        value =
                                            withContext(Dispatchers.Default) {
                                                BarcodeEncoder()
                                                    .encodeBitmap(
                                                        m.qr,
                                                        BarcodeFormat.QR_CODE,
                                                        720,
                                                        720,
                                                    )
                                                    .asImageBitmap()
                                            }
                                    }
                                image?.let {
                                    Image(
                                        it,
                                        "Код сопряжения",
                                        Modifier.fillMaxWidth().aspectRatio(1f),
                                    )
                                }
                            }
                            item {
                                var remaining by remember(m.qr) { mutableLongStateOf(0) }
                                LaunchedEffect(m.qr) {
                                    val end = m.qr.substringAfterLast("|").toLongOrNull() ?: 0
                                    do {
                                        remaining =
                                            ((end - System.currentTimeMillis() + 999) / 1000)
                                                .coerceIn(0, 120)
                                        if (remaining > 0) delay(500)
                                    } while (remaining > 0)
                                }
                                Text(
                                    if (remaining > 0) "Код действует ещё $remaining с"
                                    else "Код устарел. Обновите его для сканирования.",
                                    color = if (remaining > 0) gray else red,
                                )
                            }
                            item {
                                Action("Обновить код", R.drawable.refresh_cw) {
                                    m.refresh()
                                    m.radio.find()
                                }
                            }
                        }
                        "Передача" -> {
                            if (m.links.isEmpty()) item { Hint("Подключение…") }
                            if (m.links.size > 1)
                                item {
                                    val accepted =
                                        m.links.filter {
                                            !it.cancelled && !it.rejected && it.total > 0
                                        }
                                    val size = accepted.sumOf { it.total }
                                    if (size > 0)
                                        Header(
                                            "Общий прогресс · " +
                                                (100 * accepted.sumOf { it.done } / size) +
                                                "%"
                                        )
                                    val active = m.links.filter { !it.ended }
                                    if (active.isNotEmpty()) {
                                        val resume = active.all { it.paused }
                                        Action(if (resume) "Продолжить всё" else "Пауза для всех") {
                                            active.forEach { it.paused = !resume }
                                        }
                                    }
                                }
                            items(m.links) { link -> Progress(link) { cancelTarget = link } }
                            if (m.links.isNotEmpty() && m.links.all { it.ended })
                                item { Action("На главную") { m.page = "Ruinn" } }
                            else item { Action("Отменить всё") { cancelAll = true } }
                        }
                        "Настройки" -> {
                            item { Header("Папка сохранения") }
                            item {
                                Hint(m.folder?.lastPathSegment ?: "Выберите папку перед приёмом")
                            }
                            item { Action("Выбрать папку") { target.launch(null) } }
                            item { Hint("Режим передачи · Turbo") }
                            item {
                                Action("Тест скорости", R.drawable.radio, enabled = !m.locked) {
                                    access {
                                        m.chosen.clear()
                                        m.bench = true
                                        m.page = "Кому отправить"
                                        m.radio.find()
                                    }
                                }
                            }
                        }
                    }
                }
        }
        if (m.page in listOf("Выбор", "Выбрано", "Приложения")) {
            if (m.undo.isNotEmpty())
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Убрано · ${m.undo.size}", Modifier.weight(1f), color = gray)
                    TextButton({ m.restore() }, enabled = !m.locked) { Text("Вернуть") }
                }
            if (selection.isNotEmpty() && m.page != "Выбрано") {
                Surface(onClick = { m.page = "Выбрано" }, color = sub, shape = shape) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Выбрано · ${selection.size} · $volume",
                            Modifier.weight(1f),
                            color = white,
                        )
                        Icon(
                            painterResource(R.drawable.arrow_right),
                            "Проверить список",
                            tint = blue,
                        )
                    }
                }
            }
            if (m.page != "Приложения")
                Action(
                    if (m.page == "Выбрано") "Далее · ${selection.size} · $volume" else "Далее",
                    R.drawable.send,
                    true,
                    selection.isNotEmpty() && m.busy == 0 && !m.locked,
                ) {
                    access {
                        origin = m.page
                        m.bench = false
                        m.page = "Кому отправить"
                        m.radio.find()
                    }
                }
        }
        if (m.page == "Кому отправить")
            Action(
                "Отправить",
                primary = true,
                enabled =
                    m.chosen.isNotEmpty() &&
                        !m.locked &&
                        (m.bench || selection.isNotEmpty()) &&
                        m.busy == 0,
            ) {
                access {
                    m.page = "Передача"
                    m.radio.start()
                }
            }
        Spacer(Modifier.height(2.dp))
    }
    val targetLink = cancelTarget
    if (cancelAll || targetLink != null) {
        fun dismiss() {
            cancelTarget = null
            cancelAll = false
        }
        AlertDialog(
            onDismissRequest = { dismiss() },
            title = {
                Text(
                    if (cancelAll) "Отменить все передачи?"
                    else "Отменить передачу с ${targetLink?.peer}?"
                )
            },
            text = {
                Text(
                    "Готовые файлы останутся на устройстве. Незавершённая копия у получателя может быть удалена."
                )
            },
            confirmButton = {
                TextButton({
                    if (cancelAll) {
                        m.links.forEach { it.cancelled = true }
                        m.radio.stop()
                        m.page = "Ruinn"
                    } else if (targetLink?.ended == false) targetLink.cancelled = true
                    dismiss()
                }) {
                    Text("Да, отменить", color = red)
                }
            },
            dismissButton = { TextButton({ dismiss() }) { Text("Оставить") } },
        )
    } else
        m.questions.firstOrNull()?.let { q ->
            AlertDialog(
                onDismissRequest = {},
                title = { Text(if (q.needsFolder) "Входящий файл" else "Подтверждение") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(q.text)
                        if (q.needsFolder) Hint(m.folder?.lastPathSegment ?: "Папка не выбрана")
                        if (q.needsFolder)
                            TextButton(onClick = { target.launch(null) }) { Text("Выбрать папку") }
                    }
                },
                confirmButton = {
                    Button(
                        enabled = !q.needsFolder || m.folder != null,
                        onClick = { q.answer("yes") },
                    ) {
                        Text(q.action)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { q.answer("") }) {
                        Text(if (q.action == "Сохранить оба") "Пропустить" else "Отклонить")
                    }
                },
            )
        }
}

@Composable
fun Progress(l: Link, cancel: () -> Unit) {
    val percent =
        if (l.total > 0) (100 * l.done / l.total).toInt() else if (l.state == "Готово") 100 else 0
    Surface(shape = shape, color = card, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (l.result.isNotEmpty()) Text(l.result, color = green)
            if (l.state == "Готово")
                Icon(painterResource(R.drawable.circle_check), null, tint = green)
            Text(l.peer, fontWeight = FontWeight.Bold)
            Text(
                if (l.cancelled && !l.ended) "Остановка…"
                else if (l.paused && !l.ended) "Пауза" else l.state,
                color = if (l.state == "Готово") green else blue,
            )
            if (l.total > 0 || l.state == "Готово") {
                Text(
                    "$percent%",
                    fontSize = 44.sp,
                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                )
                LinearProgressIndicator(
                    progress = { percent / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
                Hint(l.current + " · " + mb(l.done) + " / " + mb(l.total))
                Hint(
                    "%.1f МБ/с".format(l.rate) +
                        "   ·   " +
                        if (l.rate > 0 && !l.paused && !l.ended && l.state == "Передача")
                            "${((l.total-l.done)/1e6/l.rate).toLong()} с"
                        else "—"
                )
                Canvas(Modifier.fillMaxWidth().height(42.dp)) {
                    val peak = l.samples.maxOrNull()?.coerceAtLeast(1f) ?: 1f
                    l.samples.forEachIndexed { i, v ->
                        drawLine(
                            blue,
                            androidx.compose.ui.geometry.Offset(i * size.width / 30, size.height),
                            androidx.compose.ui.geometry.Offset(
                                i * size.width / 30,
                                size.height * (1 - v / peak),
                            ),
                            4f,
                        )
                    }
                }
            }
            var expanded by remember(l) { mutableStateOf(false) }
            if (l.completed.isNotEmpty()) {
                TextButton(onClick = { expanded = !expanded }) {
                    Text("Завершено · " + l.completed.size)
                }
                if (expanded) l.completed.forEach { Hint(it) }
            }
            if (!l.ended && !l.cancelled) {
                if (l.state == "Передача")
                    Action(
                        if (l.paused) "Продолжить" else "Пауза",
                        if (l.paused) R.drawable.play else R.drawable.pause,
                    ) {
                        l.paused = !l.paused
                    }
                TextButton(onClick = cancel) { Text("Отменить · " + l.peer, color = red) }
            }
        }
    }
}

@Composable
fun PreviewImage(entry: Item) {
    val ext = entry.name.substringAfterLast('.', "").lowercase()
    val type = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    if (type != null && !type.startsWith("image/")) return
    val preview by
        produceState<ImageBitmap?>(null, entry.file) {
            value =
                withContext(Dispatchers.IO) {
                    val options =
                        android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(entry.file.path, options)
                    if (options.outWidth <= 0 || options.outHeight <= 0) return@withContext null
                    options.inJustDecodeBounds = false
                    while (
                        maxOf(options.outWidth, options.outHeight) /
                            options.inSampleSize.coerceAtLeast(1) > 320
                    ) {
                        options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
                    }
                    android.graphics.BitmapFactory.decodeFile(entry.file.path, options)
                        ?.asImageBitmap()
                }
        }
    preview?.let { Image(it, entry.name, Modifier.fillMaxWidth().height(140.dp)) }
}
