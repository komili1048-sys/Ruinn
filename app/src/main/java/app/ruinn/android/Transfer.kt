package app.ruinn.android

import android.app.*
import android.content.*
import android.net.Uri
import android.os.*
import android.provider.Settings
import androidx.compose.runtime.*
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import java.io.*
import java.security.MessageDigest
import java.text.DateFormat
import java.util.*
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.*

const val LIMIT = 6000000000L

fun validSize(n: Long) = n in 0..LIMIT

fun digest(bytes: ByteArray) =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

fun clean(s: String) =
    s.replace(Regex("""[\p{Cntrl}/\\]"""), "_").let {
        if (it in listOf("", ".", "..")) "Файл" else it
    }

data class Item(
    val name: String,
    val file: File?,
    val size: Long = requireNotNull(file).length(),
    val date: Long = requireNotNull(file).lastModified(),
    val packageId: String? = null,
    val displayName: String = name,
    val uri: Uri? = null,
) {
    fun row() = name + "\t" + (file?.path ?: "@$size")
}

data class Peer(val id: String, val name: String, val mac: String)

data class Question(
    val text: String,
    val action: String,
    val needsFolder: Boolean = false,
    val answer: (String) -> Unit,
)

class Model(val app: Application) : AndroidViewModel(app) {
    val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val prefs = app.getSharedPreferences("options", 0)
    val me = Settings.Global.getString(app.contentResolver, "device_name") ?: Build.MODEL
    var folder by mutableStateOf(prefs.getString("folder", null)?.let(Uri::parse))
    var page by mutableStateOf("Ruinn")
    var status by mutableStateOf("")
    var busy by mutableIntStateOf(0)
        private set

    val locked
        get() = sending || listening || links.any { !it.ended }

    var undo by mutableStateOf<List<Item>>(emptyList())
        private set

    private var expiry: Job? = null
    private var restoreAt = 0

    fun removeSelection(group: List<Item>) {
        if (locked || busy > 0 || group.isEmpty()) return
        val index = items.indexOf(group.first())
        if (index < 0) return
        discardUndo()
        restoreAt = index
        undo = group
        items.removeAll(group.toSet())
        expiry =
            io.launch {
                delay(7000)
                withContext(Dispatchers.Main) { discardUndo() }
            }
    }

    fun restore() {
        if (locked) return
        expiry?.cancel()
        items.addAll(restoreAt.coerceAtMost(items.size), undo)
        undo = emptyList()
    }

    fun discardUndo() {
        expiry?.cancel()
        val old = undo
        undo = emptyList()
        if (old.isNotEmpty())
            io.launch {
                old.forEach {
                    if (it.packageId == null && it.file?.parentFile == app.cacheDir)
                        it.file.delete()
                }
            }
    }

    val items = mutableStateListOf<Item>()
    val peers = mutableStateMapOf<String, Peer>()
    val chosen = mutableStateListOf<Peer>()
    val links = mutableStateListOf<Link>()
    val questions = mutableStateListOf<Question>()
    val history = mutableStateListOf<String>()
    var qr by mutableStateOf("")
    var scanned by mutableStateOf("")

    fun discovered(peer: Peer) {
        if (locked || peer.id.isBlank() || peer.mac.isBlank()) return
        val prior = peers.values.firstOrNull { it.mac == peer.mac && it.id != peer.id }
        if (prior != null) {
            peers.remove(prior.id)
            chosen.removeAll { it.id == prior.id }
            if (scanned.split("|").getOrNull(1) == prior.id) {
                scanned = ""
                status = "Код обновлён. Отсканируйте его снова."
            }
        }
        peers[peer.id] = peer
        val index = chosen.indexOfFirst { it.id == peer.id }
        if (index >= 0) chosen[index] = peer
        else if (scanned.split("|").getOrNull(1) == peer.id && chosen.size < 2) chosen.add(peer)
    }

    var listening by mutableStateOf(false)
    var sending by mutableStateOf(false)
    var bench by mutableStateOf(false)
    private val channel = lazy { Radio(this) }
    val radio by channel

    val log = File(app.filesDir, "history")

    init {
        io.launch {
            if (log.exists()) history.addAll(log.readLines().reversed())
            refresh()
        }
    }

    fun refresh() {
        qr =
            listOf(
                    "ruinn/2",
                    UUID.randomUUID().toString().take(12),
                    digest(Link(this, "").identity().toByteArray()),
                    UUID.randomUUID(),
                    System.currentTimeMillis() + 120000,
                )
                .joinToString("|")
    }

    @Synchronized
    fun work(block: () -> Unit) {
        busy++
        io.launch {
            try {
                block()
            } catch (e: Exception) {
                status =
                    e.message?.takeIf { it.startsWith("Ruinn ·") }
                        ?: "Нет доступа к файлу или папке"
            } finally {
                synchronized(this@Model) { busy-- }
            }
        }
    }

    fun copy(name: String, source: InputStream) {
        val file = File.createTempFile("out", null, app.cacheDir)
        try {
            source.use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(262144)
                    var count = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        count += n
                        if (count > LIMIT) {
                            status = "$name · Файл больше 6 ГБ"
                            file.delete()
                            return
                        }
                        if (file.usableSpace < n + 1048576) error("Ruinn · Недостаточно места")
                        out.write(buf, 0, n)
                    }
                }
            }
            items.add(Item(name, file))
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    fun add(uri: Uri, path: String = "", name: String? = null) {
        val doc = DocumentFile.fromSingleUri(app, uri)
        val label = path + clean(name ?: doc?.name ?: "Файл")
        if ((doc?.length() ?: 0) > LIMIT) {
            status = "$label · Файл больше 6 ГБ"
            return
        }
        val size =
            runCatching {
                    app.contentResolver.openFileDescriptor(uri, "r")?.use {
                        val length = it.statSize
                        if (
                            length > 0 &&
                                android.system.Os.lseek(
                                    it.fileDescriptor,
                                    0,
                                    android.system.OsConstants.SEEK_SET,
                                ) == 0L
                        )
                            length
                        else null
                    }
                }
                .getOrNull()
        if (size != null) {
            if (!validSize(size)) {
                status = "$label · Файл больше 6 ГБ"
                return
            }
            if (items.none { it.uri == uri && it.name == label })
                items.add(Item(label, null, size, doc?.lastModified() ?: 0L, uri = uri))
        } else copy(label, requireNotNull(app.contentResolver.openInputStream(uri)))
    }

    fun tree(doc: DocumentFile, path: String = "") {
        val label = path + clean(doc.name ?: "Папка")
        if (doc.isDirectory) doc.listFiles().forEach { tree(it, "$label/") }
        else add(doc.uri, path, doc.name)
    }

    fun share(i: Intent) {
        if (i.action !in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return
        if (locked) {
            status = "Дождитесь завершения текущего сеанса"
            return
        }
        bench = false
        page = "Выбор"
        val uris = mutableSetOf<Uri>()
        i.clipData?.let { clip ->
            repeat(clip.itemCount) { clip.getItemAt(it).uri?.let(uris::add) }
        }
        if (i.action == Intent.ACTION_SEND_MULTIPLE)
            i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let(uris::addAll)
        else i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let(uris::add)
        work {
            uris.filter { it.scheme == "content" }.forEach { add(it) }
            i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.let {
                copy("Текст.txt", it.toString().byteInputStream())
            }
        }
    }

    @Synchronized
    fun record(peer: String, name: String, out: Boolean) {
        val line =
            clean(peer) +
                " · " +
                (if (out) "Отправлено" else "Получено") +
                " · " +
                name +
                " · " +
                DateFormat.getDateTimeInstance().format(Date())
        log.appendText(line + "\n")
        history.add(0, line)
    }

    fun service(start: Boolean) {
        val i = Intent(app, Active::class.java)
        if (start) {
            Active.model = java.lang.ref.WeakReference(this)
            app.startForegroundService(i)
        } else app.stopService(i)
    }

    override fun onCleared() {
        links.forEach { it.cancelled = true }
        if (channel.isInitialized()) radio.close()
        service(false)
        io.cancel()
    }
}

class Link(val m: Model, val peer: String) {
    companion object {
        init {
            System.loadLibrary("ruinn")
        }
    }

    external fun identity(): String

    external fun run(args: String): Int

    var state by mutableStateOf("Подключение")
    var paused by mutableStateOf(false)
    var cancelled by mutableStateOf(false)
    var ended by mutableStateOf(false)
    var total by mutableLongStateOf(0)
    var done by mutableLongStateOf(0)
    var rate by mutableDoubleStateOf(0.0)
    val samples = mutableStateListOf<Float>()
    var current by mutableStateOf("")
    val completed = mutableStateListOf<String>()
    private var groupBase = 0L
    private var qrUsed = false
    private var lost = false

    fun prepareReconnect(): Boolean {
        if (
            !lost ||
                testing ||
                cancelled ||
                rejected ||
                reverse != null ||
                proof.isNotEmpty() ||
                qrUsed ||
                completed.isNotEmpty() ||
                state != "Передача"
        )
            return false
        lost = false
        pending.clear()
        directories.clear()
        children.clear()
        total = 0
        done = 0
        index = 0
        state = "Восстановление связи"
        return true
    }

    private var firstSample = true
    private var temperatureTick = -1000L
    private var throttled = false

    private data class Incoming(val name: String, val file: File, val bytes: Long)

    private val pending = ArrayDeque<Incoming>()

    fun cleanup() {
        pending.forEach { it.file.delete() }
        part?.delete()
    }

    var part: File? = null
    var selectedFolder: Uri? = null
    var tick = 0L
    var last = 0L
    var index = 0
    var batch = listOf<Item>()
    var rejected = false
    var proof = ""
    var ticket = ""
    var reverse: Link? = null
    var testing = false
    var phase = "Quinn"
    var sample: File? = null
    var result by mutableStateOf("")
    var startTime = 0L

    fun measure() {
        val seconds = (SystemClock.elapsedRealtime() - startTime).coerceAtLeast(1) / 1000.0
        result += "$phase · %.2f с · %.2f МБ/с\n".format(seconds, total / 1e6 / seconds)
    }

    fun ask(text: String, action: String): String {
        val q = LinkedBlockingQueue<String>()
        val prompt = Question(text, action, action == "Принять" && !testing) { q.offer(it) }
        m.questions.add(prompt)
        try {
            while (!cancelled) {
                q.poll(250, java.util.concurrent.TimeUnit.MILLISECONDS)?.let {
                    return it
                }
            }
            return "cancel"
        } finally {
            m.questions.remove(prompt)
        }
    }

    private val directories = mutableMapOf<Pair<Uri, String>, DocumentFile>()

    fun destination(): DocumentFile {
        val root = requireNotNull(DocumentFile.fromTreeUri(m.app, requireNotNull(selectedFolder)))
        return current.split('/').dropLast(1).fold(root) { d, n ->
            directories.getOrPut(d.uri to n) {
                requireNotNull(d.findFile(n) ?: d.createDirectory(n)).also {
                    require(it.isDirectory)
                }
            }
        }
    }

    // Read child names and IDs in one provider query per directory and page.
    private val children = mutableMapOf<Uri, MutableMap<String, Uri>>()

    private fun names(dir: DocumentFile): MutableMap<String, Uri> =
        children.getOrPut(dir.uri) {
            val uri = dir.uri
            val table = mutableMapOf<String, Uri>()
            val query =
                android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(
                    uri,
                    android.provider.DocumentsContract.getDocumentId(uri),
                )
            val projection =
                arrayOf(
                    android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                )
            requireNotNull(m.app.contentResolver.query(query, projection, null, null, null)).use {
                rows ->
                while (rows.moveToNext()) {
                    table[rows.getString(0)] =
                        android.provider.DocumentsContract.buildDocumentUriUsingTree(
                            uri,
                            rows.getString(1),
                        )
                }
            }
            table
        }

    fun hash(input: InputStream): ByteArray =
        input.use {
            val d = MessageDigest.getInstance("SHA-256")
            val b = ByteArray(262144)
            while (true) {
                check(!cancelled)
                val k = it.read(b)
                if (k < 0) break
                d.update(b, 0, k)
            }
            d.digest()
        }

    fun publish() {
        val dir = destination()
        val name = current.substringAfterLast('/')
        val cr = m.app.contentResolver
        val file = requireNotNull(part)
        val listing = names(dir)
        val existing = listing[name]?.let { DocumentFile.fromSingleUri(m.app, it) }
        if (existing != null && existing.isFile && existing.length() == file.length()) {
            val same =
                runCatching {
                        requireNotNull(cr.openInputStream(existing.uri)).use { original ->
                            file.inputStream().use { received ->
                                hash(original).contentEquals(hash(received))
                            }
                        }
                    }
                    .getOrDefault(false)
            if (same) {
                state = "Совпадает с сохранённым файлом"
                file.delete()
                completed.add(current)
                return
            }
        }
        var target = name
        var i = 1
        while (target in listing) target = "(${i++}) $name"
        val tmp =
            requireNotNull(
                dir.createFile("application/octet-stream", UUID.randomUUID().toString() + ".part")
            )
        try {
            val copied = MessageDigest.getInstance("SHA-256")
            requireNotNull(cr.openOutputStream(tmp.uri)).use { out ->
                file.inputStream().use {
                    val buf = ByteArray(262144)
                    var written = 0L
                    while (true) {
                        check(!cancelled)
                        val got = it.read(buf)
                        if (got < 0) break
                        copied.update(buf, 0, got)
                        out.write(buf, 0, got)
                        written += got
                    }
                    check(written == pending.first().bytes)
                }
            }
            check(copied.digest().contentEquals(hash(requireNotNull(cr.openInputStream(tmp.uri)))))
            check(tmp.renameTo(target))
            listing[target] = tmp.uri
            file.delete()
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        completed.add(current)
    }

    fun event(key: String, n: Long): String =
        try {
            handle(key, n)
        } catch (e: Exception) {
            state = "Ошибка сохранения · проверьте папку и место"
            "cancel"
        }

    private fun handle(key: String, n: Long): String {
        if (cancelled) return "cancel"
        when {
            key == "lost" -> lost = true
            key == "check" -> return if (reverse?.cancelled == true) "cancel" else ""
            key == "outbound" -> {
                if (
                    testing ||
                        m.items.isEmpty() ||
                        ask("Отправить выбранные файлы в ответ? · " + m.items.size, "Отправить") !=
                            "yes"
                )
                    return ""
                val other = Link(m, peer)
                other.batch = m.items.toList()
                reverse = other
                m.links.add(other)
                return other.batch.joinToString("\n") { it.row() }
            }
            key.startsWith("reverse:") -> {
                val other =
                    reverse
                        ?: Link(m, peer).also {
                            reverse = it
                            m.links.add(it)
                        }
                val command = key.removePrefix("reverse:")
                if (command == "complete") {
                    other.ended = true
                    other.state = if (other.rejected) "Пропущено" else "Готово"
                    return "yes"
                }
                return other.event(command, n)
            }
            key == "fd" -> {
                val item = batch[n.toInt()]
                return requireNotNull(
                        m.app.contentResolver.openFileDescriptor(requireNotNull(item.uri), "r")
                    )
                    .use {
                        require(it.statSize == item.size)
                        it.detachFd().toString()
                    }
            }
            key == "proof" -> return proof
            key.startsWith("proof:") -> {
                val value = key.removePrefix("proof:")
                if (value.isNotEmpty()) {
                    if (
                        ticket != m.qr ||
                            ticket.split("|")[3] != value ||
                            ticket.substringAfterLast("|").toLong() < System.currentTimeMillis()
                    ) {
                        state = "Код устарел"
                        return "cancel"
                    }
                    qrUsed = true
                    m.refresh()
                }
            }
            key == "pair" -> {
                state = "Сверка кода"
                val a =
                    ask(
                        "$peer\nКод на обоих телефонах должен совпасть\n%06d"
                            .format(Locale.ROOT, n),
                        "Совпадает",
                    )
                state = "Ждём подтверждения"
                return a
            }
            key.startsWith("page:") -> {
                if (testing) return "cancel"
                children.clear()
                val prompt = "$peer · $n байт\n" + key.removePrefix("page:")
                if (ask(prompt, "Принять") != "yes") {
                    rejected = true
                    return ""
                }
                selectedFolder = requireNotNull(m.folder)
            }
            key.startsWith("offer:") || key.startsWith("approved:") -> {
                val individual = key.startsWith("offer:")
                if (individual) children.clear()
                current = key.substringAfter(':')
                if (testing) {
                    total = n
                    done = 0
                    firstSample = true
                    rate = 0.0
                    if (
                        current != "Ruinn.bench" ||
                            n != 16777216L ||
                            ask("$peer · Тест скорости · $phase · 16 МиБ", "Принять") != "yes"
                    ) {
                        rejected = true
                        return ""
                    }
                    val tmp = File.createTempFile("test", null, m.app.cacheDir)
                    part = tmp
                    tick = SystemClock.elapsedRealtime()
                    startTime = tick
                    last = 0
                    return tmp.path
                }
                val keyName = "$peer/$current/$n"
                val same = pending.count { it.name == current && it.bytes == n }
                val unique = if (same == 0) keyName else "$keyName#$same"
                val tmp = File(m.app.filesDir, digest(unique.toByteArray()) + ".part")
                part = tmp
                if (
                    m.app.filesDir.usableSpace <
                        (n - tmp.length()).coerceAtLeast(0) +
                            pending.sumOf { (it.bytes - it.file.length()).coerceAtLeast(0) }
                ) {
                    state = "Недостаточно места"
                    m.status = state
                    rejected = true
                    return ""
                }
                val prompt =
                    "$peer\n$current · $n байт\nПапка: " +
                        (m.folder?.lastPathSegment ?: "выберите папку") +
                        (if (tmp.exists()) "\nЕсть частичная копия" else "")
                if (individual && ask(prompt, "Принять") != "yes") {
                    rejected = true
                    return ""
                }
                if (individual) selectedFolder = requireNotNull(m.folder)
                if (
                    (pending.any { it.name == current } ||
                        current.substringAfterLast('/') in names(destination())) &&
                        ask(
                            "Имя уже занято · $current. Одинаковые копии будут объединены.",
                            "Сравнить и сохранить",
                        ) != "yes"
                ) {
                    rejected = true
                    return ""
                }
                pending.addLast(Incoming(current, tmp, n))
                tick = SystemClock.elapsedRealtime()
                last = 0
                return tmp.path
            }
            key == "size" || key.startsWith("group:") -> {
                if (testing && key.startsWith("group:")) return "yes"
                groupBase = if (testing) 0L else total
                total = groupBase + n
                current =
                    when {
                        key == "size" -> batch[index].name
                        key == "group:1" && pending.isNotEmpty() -> pending.first().name
                        else -> "Файлов в группе · " + key.substringAfter(':')
                    }
                done = groupBase
                firstSample = true
                rate = 0.0
                last = 0
                tick = SystemClock.elapsedRealtime()
                startTime = tick
            }
            key == "progress" -> {
                if (firstSample || paused) {
                    firstSample = false
                    last = n
                    tick = SystemClock.elapsedRealtime()
                }
                while (paused && !cancelled) Thread.sleep(100)
                if (cancelled) return "cancel"
                state = "Передача"
                done = groupBase + n
                val now = SystemClock.elapsedRealtime()
                if (now - tick >= 1000) {
                    rate = (n - last).toDouble() / (now - tick) / 1000
                    last = n
                    tick = now
                    samples.add(rate.toFloat())
                    if (samples.size > 30) samples.removeAt(0)
                    Active.update(m.app, peer, done, total)
                }
                if (now - temperatureTick < 1000) return if (throttled) "cool" else "yes"
                temperatureTick = now
                val memory = ActivityManager.MemoryInfo()
                m.app.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
                throttled =
                    (memory.lowMemory ||
                        m.app.getSystemService(PowerManager::class.java).currentThermalStatus >=
                            PowerManager.THERMAL_STATUS_MODERATE)
                if (throttled) return "cool"
            }
            key == "save" -> {
                state = "Проверка и сохранение"
                if (testing) {
                    measure()
                    part?.delete()
                } else {
                    val entry = pending.first()
                    require(entry.bytes == n)
                    part = entry.file
                    current = entry.name
                    publish()
                    pending.removeFirst()
                }
                done = total
            }
            key == "done" -> {
                done = total
                if (testing) measure()
                else {
                    current = batch[index++].name
                    completed.add(current)
                }
                state = "Ждём подтверждения"
            }
            key == "skip" -> {
                index++
                rejected = true
            }
        }
        return "yes"
    }
}

class Active : Service() {
    private lateinit var wake: PowerManager.WakeLock

    companion object {
        var model: java.lang.ref.WeakReference<Model>? = null

        private fun command(c: Context, action: String) =
            PendingIntent.getService(
                c,
                0,
                Intent(c, Active::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE,
            )

        fun notice(c: Context, text: String, n: Long, total: Long) =
            Notification.Builder(c, "transfer")
                .setContentTitle("Ruinn · $text")
                .setSmallIcon(R.drawable.radio)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .apply {
                    val active = model?.get()?.links?.filter { !it.ended }.orEmpty()
                    if (active.isNotEmpty()) {
                        val label = if (active.all { it.paused }) "Продолжить" else "Пауза"
                        addAction(
                            Notification.Action.Builder(
                                    null as android.graphics.drawable.Icon?,
                                    label,
                                    command(c, label),
                                )
                                .build()
                        )
                        addAction(
                            Notification.Action.Builder(
                                    null as android.graphics.drawable.Icon?,
                                    "Отменить",
                                    command(c, "Отменить"),
                                )
                                .build()
                        )
                    }
                }
                .setContentIntent(
                    PendingIntent.getActivity(
                        c,
                        0,
                        Intent(c, MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE,
                    )
                )
                .setProgress(100, (100 * n / total.coerceAtLeast(1)).toInt(), total == 0L)
                .build()

        fun update(c: Context, text: String, n: Long, total: Long) {
            if (
                c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            )
                c.getSystemService(NotificationManager::class.java)
                    .notify(1, notice(c, text, n, total))
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(
                NotificationChannel("transfer", "Передача", NotificationManager.IMPORTANCE_LOW)
            )
        startForeground(1, notice(this, "Подключение", 0, 0))
        wake =
            getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ruinn:transfer")
        wake.acquire(3600000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val active = model?.get()?.links?.filter { !it.ended }.orEmpty()
        val action = intent?.action
        if (action != null) {
            active.forEach {
                if (action == "Отменить") it.cancelled = true else it.paused = action == "Пауза"
            }
            if (active.isEmpty()) stopSelf()
            else update(this, action, active.sumOf { it.done }, active.sumOf { it.total })
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?) = null

    override fun onDestroy() {
        if (wake.isHeld) wake.release()
        super.onDestroy()
    }
}
