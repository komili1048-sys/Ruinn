@file:Suppress("DEPRECATION")

package app.ruinn.android

import android.annotation.SuppressLint
import android.content.*
import android.net.wifi.WifiManager
import android.net.wifi.p2p.*
import android.net.wifi.p2p.nsd.*
import android.os.*
import java.net.*
import kotlinx.coroutines.*

@SuppressLint("MissingPermission")
class Radio(private val m: Model) : BroadcastReceiver() {
    private val wifi = m.app.getSystemService(WifiP2pManager::class.java)
    private val ch =
        wifi?.initialize(m.app, Looper.getMainLooper()) { m.status = "Связь прервалась" }
    private var registered = false
    private var job: Job? = null
    private val queue = ArrayDeque<Peer>()
    private var request: WifiP2pDnsSdServiceRequest? = null

    private fun listener(
        fail: (Int) -> Unit = { m.status = "Wi-Fi Direct недоступен · $it" },
        ok: () -> Unit = {},
    ) =
        object : WifiP2pManager.ActionListener {
            override fun onSuccess() = ok()

            override fun onFailure(reason: Int) = fail(reason)
        }

    fun find() {
        if (wifi == null || ch == null) {
            m.status = "Нет поддержки Wi-Fi Direct"
            return
        }
        if (!m.app.getSystemService(WifiManager::class.java).isWifiEnabled) {
            m.status = "Включите Wi-Fi"
            return
        }
        if (
            !m.app.getSystemService(android.location.LocationManager::class.java).isLocationEnabled
        ) {
            m.status = "Включите геолокацию для поиска"
            return
        }
        if (!registered) {
            val f = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            if (Build.VERSION.SDK_INT >= 33)
                m.app.registerReceiver(this, f, Context.RECEIVER_EXPORTED)
            else m.app.registerReceiver(this, f)
            registered = true
        }
        m.status = "Поиск устройств…"
        wifi.setDnsSdResponseListeners(
            ch,
            { instance, _, device ->
                if (instance.startsWith("Ruinn2-")) {
                    val id = instance.removePrefix("Ruinn2-")
                    val peer =
                        Peer(id, device.deviceName.ifBlank { "Android" }, device.deviceAddress)
                    if (m.status == "Поиск устройств…") m.status = ""
                    m.discovered(peer)
                }
            },
            { _, _, _ -> },
        )
        if (m.listening) {
            wifi.clearLocalServices(
                ch,
                listener {
                    val svc =
                        WifiP2pDnsSdServiceInfo.newInstance(
                            "Ruinn2-" + m.qr.split("|")[1],
                            "_ruinn._udp",
                            mapOf("v" to "2"),
                        )
                    wifi.addLocalService(
                        ch,
                        svc,
                        listener {
                            m.status = "Телефон виден"
                            wifi.discoverPeers(ch, null)
                            inspect()
                        },
                    )
                },
            )
        } else {
            val req = WifiP2pDnsSdServiceRequest.newInstance("_ruinn._udp")
            request = req
            wifi.clearServiceRequests(
                ch,
                listener {
                    wifi.addServiceRequest(
                        ch,
                        req,
                        listener { wifi.discoverServices(ch, listener()) },
                    )
                },
            )
        }
    }

    fun start() {
        if (wifi == null || ch == null) {
            m.status = "Нет поддержки Wi-Fi Direct"
            m.listening = false
            m.page = "Ruinn"
            return
        }
        if (m.links.any { !it.ended }) {
            m.page = "Передача"
            return
        }
        m.service(true)
        m.links.removeAll { it.ended }
        if (m.listening) find()
        else {
            m.sending = true
            queue.clear()
            queue.addAll(m.chosen)
            wifi?.requestGroupInfo(ch) {
                if (it != null) {
                    inspect()
                    invite()
                } else {
                    fun create(band: Int) {
                        val config =
                            WifiP2pConfig.Builder()
                                .setNetworkName("DIRECT-RU-Ruinn")
                                .setPassphrase(java.util.UUID.randomUUID().toString())
                                .setGroupOperatingBand(band)
                                .build()
                        wifi.createGroup(
                            ch,
                            config,
                            listener({
                                if (band != 0) create(0)
                                else {
                                    m.status = "Группа недоступна"
                                    stop()
                                }
                            }) {
                                inspect()
                                invite()
                            },
                        )
                    }
                    create(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                }
            }
        }
    }

    private fun invite() {
        val next = queue.removeFirstOrNull() ?: return
        val config =
            WifiP2pConfig().apply {
                deviceAddress = next.mac
                groupOwnerIntent = 15
            }
        wifi?.connect(
            ch,
            config,
            listener({
                m.status = "Подключение недоступно · " + next.name
                invite()
            }) {
                m.status = "Приглашение · " + next.name
            },
        )
    }

    override fun onReceive(c: Context, i: Intent) {
        inspect()
    }

    private fun inspect() {
        if (!m.sending && !m.listening) return
        wifi?.requestConnectionInfo(ch) { info ->
            if (!info.groupFormed) return@requestConnectionInfo
            wifi.requestGroupInfo(ch) { group ->
                if (group == null) return@requestGroupInfo
                if (group.clientList.isNotEmpty() && queue.isNotEmpty()) invite()
                if (job?.isActive == true || m.links.isNotEmpty() || (!m.sending && !m.listening))
                    return@requestGroupInfo
                job =
                    m.io.launch {
                        try {
                            val iface = NetworkInterface.getByName(group.getInterface())
                            val local =
                                iface.interfaceAddresses.first { it.address is Inet4Address }
                            val owner = info.groupOwnerAddress
                            require(iface.isUp)
                            rendezvous(local, owner)
                        } catch (e: Exception) {
                            if (e is TimeoutCancellationException || isActive) {
                                m.status =
                                    if (m.links.isNotEmpty() && m.chosen.size == 2)
                                        "Второе подключение недоступно"
                                    else "Связь прервалась · повторите подключение"
                                if (m.links.none { !it.ended })
                                    withContext(Dispatchers.Main) { stop() }
                            }
                        }
                    }
            }
        }
    }

    private suspend fun rendezvous(local: InterfaceAddress, owner: InetAddress) = coroutineScope {
        val address = local.address
        val host = address.hostAddress!!
        val receiving = m.listening
        val deviceName = clean(m.me).replace("|", "")
        val certificate = if (receiving) Link(m, "").identity() else ""
        fun card(): String {
            if (!receiving) return (if (m.bench) "B2|" else "S2|") + deviceName
            val id = m.qr.split("|")[1]
            return "R2|$id|$certificate|$deviceName"
        }
        val seen = mutableSetOf<String>()
        DatagramSocket(49170, address).use { socket ->
            socket.soTimeout = 800
            fun tell(addr: InetAddress) {
                val b = card().toByteArray()
                socket.send(DatagramPacket(b, b.size, addr, 49170))
            }
            val mask = -1 shl (32 - local.networkPrefixLength)
            fun network(a: InetAddress) = java.nio.ByteBuffer.wrap(a.address).int and mask
            withTimeout(120000) {
                while (isActive) {
                    if (address != owner) tell(owner)
                    val pkt = DatagramPacket(ByteArray(4096), 4096)
                    try {
                        socket.receive(pkt)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    if (
                        pkt.address == address ||
                            network(pkt.address) != network(address) ||
                            pkt.port != 49170
                    )
                        continue
                    val fields = String(pkt.data, 0, pkt.length).split("|")
                    if (receiving && fields.size == 2 && fields[0] in listOf("S2", "B2")) {
                        tell(pkt.address)
                        launchLink(
                            Link(m, fields[1]).apply {
                                ticket = m.qr
                                testing = fields[0] == "B2"
                            },
                            "$host:49171\n\n\n1\n",
                        )
                        return@withTimeout
                    }
                    if (!receiving && fields.size == 4 && fields[0] == "R2") {
                        val peer = m.chosen.firstOrNull { it.id == fields[1] } ?: continue
                        val scan = m.scanned.split("|")
                        val pinned = scan.getOrNull(1) == peer.id
                        if (
                            pinned &&
                                (scan[2] != digest(fields[2].toByteArray()) ||
                                    scan[4].toLong() < System.currentTimeMillis())
                        ) {
                            m.status = "Код устарел"
                            continue
                        }
                        tell(pkt.address)
                        if (!seen.add(peer.id)) continue
                        val link = Link(m, peer.name)
                        if (pinned) link.proof = scan[3]
                        link.testing = m.bench
                        link.batch =
                            if (link.testing) {
                                val file =
                                    java.io.File.createTempFile("bench", null, m.app.cacheDir)
                                link.sample = file
                                val buf = ByteArray(262144)
                                val random = java.util.Random(7843)
                                file.outputStream().use { out ->
                                    repeat(64) {
                                        random.nextBytes(buf)
                                        out.write(buf)
                                    }
                                }
                                listOf(Item("Ruinn.bench", file))
                            } else m.items.toList()
                        val args =
                            "$host:0\n${pkt.address.hostAddress}:49171\n${fields[2]}\n1\n" +
                                link.batch.joinToString("\n") { it.row() }
                        launchLink(link, args)
                        if (seen.size == m.chosen.size) return@withTimeout
                    }
                }
            }
        }
    }

    private fun launchLink(link: Link, args: String) {
        m.links.add(link)
        m.page = "Передача"
        m.status = ""
        m.io.launch {
            try {
                if (link.batch.isNotEmpty()) delay(450)
                val success =
                    if (link.testing) {
                        val base = args.split("\n", limit = 5).toMutableList()
                        base[3] = "0"
                        val passed = link.run(base.joinToString("\n")) == 1
                        if (passed && !link.rejected && !link.cancelled) {
                            link.index = 0
                            link.proof = ""
                            link.phase = "Turbo"
                            if (link.batch.isNotEmpty()) delay(750)
                            link.run(args) == 1
                        } else false
                    } else {
                        val passed = link.run(args) == 1
                        if (!passed && link.prepareReconnect()) {
                            if (link.batch.isNotEmpty()) delay(1500)
                            !link.cancelled && link.run(args) == 1
                        } else passed
                    }
                link.state =
                    when {
                        link.cancelled -> "Отменено"
                        success -> if (link.rejected) "Есть пропущенные файлы" else "Готово"
                        link.state.startsWith("Ошибка") || link.state == "Код устарел" -> link.state
                        else -> "Связь прервалась"
                    }
            } finally {
                for (direction in listOfNotNull(link, link.reverse)) {
                    if (!direction.testing && direction.completed.isNotEmpty()) {
                        runCatching {
                                m.record(
                                    direction.peer,
                                    direction.completed.joinToString(", "),
                                    direction.batch.isNotEmpty(),
                                )
                            }
                            .onFailure { m.status = "Не удалось записать историю" }
                    }
                }
                link.sample?.delete()
                if (link.cancelled || link.testing || link.reverse?.cancelled == true) {
                    link.cleanup()
                    link.reverse?.cleanup()
                }
                link.reverse?.let {
                    if (!it.ended) {
                        it.cancelled = true
                        it.ended = true
                        it.state = "Остановлено"
                    }
                }
                link.ended = true
                if (
                    m.links.all { it.ended } &&
                        (job?.isActive != true ||
                            m.listening ||
                            m.links.count { it.batch.isNotEmpty() } >= m.chosen.size)
                )
                    withContext(Dispatchers.Main) { stop() }
            }
        }
    }

    fun stop() {
        m.listening = false
        m.sending = false
        m.scanned = ""
        queue.clear()
        job?.cancel()
        m.service(false)
        wifi?.clearLocalServices(ch, null)
    }

    fun close() {
        job?.cancel()
        if (registered) m.app.unregisterReceiver(this)
        ch?.close()
    }
}
