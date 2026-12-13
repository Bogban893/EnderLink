package org.enderlink.agent.network

import org.enderlink.network.groups.EnrollmentClient
import org.enderlink.network.groups.GroupRequest
import org.enderlink.network.groups.GroupChatSigner
import org.enderlink.network.groups.CoordinatorTls
import org.enderlink.network.groups.NavigatorClient
import org.enderlink.network.iroh.IrohProfile
import org.enderlink.network.iroh.canonicalEnderLinkId
import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class NetworkSnapshot(
    val sequence: Long,
    val state: String,
    val ipv4: String,
    val peerCount: Int,
    val error: String,
    val settings: NetworkSettings,
    val active: Boolean,
    val instanceId: String,
    val lastProbe: NetworkProbeSnapshot? = null,
    val routes: List<NetworkPeerRoute> = emptyList(),
    val peerIdentities: List<NetworkPeerIdentity> = emptyList(),
    val lanDiscoveryError: String = "",
)

data class NetworkPeerRoute(val ipv4: String, val route: String)
data class NetworkPeerIdentity(val id: String, val ipv4: String, val online: Boolean? = null)

/** Owns exactly one helper. Observers do not own its lifetime. All I/O is blocking. */
class NetworkService private constructor(
    private val directory: Path,
    defaultServer: String,
    private val launcher: (NetworkLaunch) -> Process,
    private val stopConfirmationMillis: Long,
    private val probeLauncher: (Path, String) -> Process,
    private val recoveryDelaysMillis: LongArray,
    private val enroll: (String, String) -> String,
    private val groups: NetworkGroups = NetworkGroups(),
) : Closeable {
    constructor(directory: Path, defaultServer: String = NetworkDefaults.server(),
                launcher: (NetworkLaunch) -> Process = NetworkHelperLauncher()::start)
        : this(directory, defaultServer, launcher, 20_000, NetworkProbe::start, longArrayOf(5_000, 15_000, 45_000), ::requestEnrollment)

    internal constructor(directory: Path, defaultServer: String, stopConfirmationMillis: Long,
                         launcher: (NetworkLaunch) -> Process)
        : this(directory, defaultServer, launcher, stopConfirmationMillis, NetworkProbe::start, longArrayOf(5_000, 15_000, 45_000), ::requestEnrollment)

    internal constructor(directory: Path, defaultServer: String, launcher: (NetworkLaunch) -> Process,
                         probeLauncher: (Path, String) -> Process)
        : this(directory, defaultServer, launcher, 20_000, probeLauncher, longArrayOf(5_000, 15_000, 45_000), ::requestEnrollment)

    internal constructor(directory: Path, defaultServer: String, launcher: (NetworkLaunch) -> Process,
                         recoveryDelaysMillis: LongArray)
        : this(directory, defaultServer, launcher, 20_000, NetworkProbe::start, recoveryDelaysMillis, ::requestEnrollment)

    internal constructor(directory: Path, defaultServer: String, launcher: (NetworkLaunch) -> Process,
                         enroll: (String) -> String)
        : this(directory, defaultServer, launcher, 20_000, NetworkProbe::start, longArrayOf(5_000, 15_000, 45_000),
            { url, _ -> enroll(url) })

    internal constructor(directory: Path, defaultServer: String, launcher: (NetworkLaunch) -> Process,
                         groups: NetworkGroups)
        : this(directory, defaultServer, launcher, 20_000, NetworkProbe::start, longArrayOf(5_000, 15_000, 45_000), ::requestEnrollment, groups)

    private val mutex = Object()
    private val chat = NetworkChatService(GroupChatSigner { nonce, operation, groupId, text, acknowledged ->
        groups.signChat(nonce, operation, groupId, text, acknowledged)
    }, { groups.ownId() })
    private val store: NetworkSettingsStore
    private val monitor = Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "enderlink-network-owner").apply { isDaemon = true } }
    private var sequence = 0L
    private var state = "DISCONNECTED"
    private var ip = ""
    private var peers = 0
    private var error = ""
    private var closed = false
    private var running: Running? = null
    private var probeProcess: Process? = null
    private var lastProbe: NetworkProbeSnapshot? = null
    private var routes: List<NetworkPeerRoute> = emptyList()
    private var peerIdentities: List<NetworkPeerIdentity> = emptyList()
    private var lanBridge: LanWorldBridge? = null
    private var lanDiscoveryError = ""
    private var recoveryAttempts = 0
    private var retryAtNanos = 0L
    private val instanceId = java.util.UUID.randomUUID().toString()

    private class Running(val directory: Path, val process: Process, val autoKey: Path? = null,
                          val enrollmentMarker: Path? = null, val started: Long = System.nanoTime()) {
        var lastEvent = ""
        var stopping = false
        var stoppingAt = 0L
        var stopRequestFailed = false
        var readySince = 0L
        var intentionalStop = false
        var enrollmentHandled = false
    }

    init {
        privateDirectory(directory)
        store = NetworkSettingsStore(directory, defaultServer)
        chat.selectServer(store.current().coordinatorUrl, store.current().tlsCaFile)
        monitor.scheduleWithFixedDelay({
            try { synchronized(mutex) { poll() } }
            catch (_: Exception) { synchronized(mutex) { fail("Не удалось прочитать состояние помощника") } }
        }, 0, 250, TimeUnit.MILLISECONDS)
    }

    fun snapshot(): NetworkSnapshot = synchronized(mutex) { snapshotLocked() }

    fun chatSnapshot(): NetworkChatSnapshot = chat.snapshot()
    fun chatWatch(after: Long): NetworkChatSnapshot = chat.watch(after)
    fun chatSend(groupId: String, text: String): NetworkChatSendResult = chat.send(groupId, text)

    internal fun worldOwnId(): String = groups.ownId()
    internal fun worldSign(payload: ByteArray): ByteArray = groups.signWorld(payload)
    internal fun worldAllows(peerId: String): Boolean {
        val settings = synchronized(mutex) { store.current() }
        if (settings.coordinatorUrl.isBlank()) return false
        return groups.execute(settings.coordinatorUrl, settings.tlsCaFile, GroupRequest.Operation.LIST, "", "", "")
            .result.allowedPeers.contains(peerId)
    }

    fun groups(operation: GroupRequest.Operation, groupId: String = "", targetId: String = "",
               name: String = "", password: String = ""): NetworkGroupsSnapshot {
        val settings = synchronized(mutex) {
            if (closed) throw IOException("Агент остановлен")
            store.current()
        }
        return groups.execute(settings.coordinatorUrl, settings.tlsCaFile, operation, groupId, targetId, name, password)
    }
    private fun snapshotLocked() = NetworkSnapshot(sequence, state, ip, peers, error, store.current(), running != null, instanceId, lastProbe, routes, peerIdentities, lanDiscoveryError)
    private fun changed() { sequence++; mutex.notifyAll() }

    fun watch(after: Long, timeoutMillis: Long = 8000): NetworkSnapshot = synchronized(mutex) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceIn(0, 8000))
        while (sequence <= after && !closed) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) break
            mutex.wait(remaining.coerceAtLeast(1))
        }
        snapshotLocked()
    }

    fun selectServer(useDefault: Boolean, address: String): NetworkSnapshot = synchronized(mutex) {
        requireIdle()
        retryAtNanos = 0L; recoveryAttempts = 0
        store.select(useDefault, address)
        chat.selectServer(store.current().coordinatorUrl, store.current().tlsCaFile)
        state = "DISCONNECTED"; error = ""; changed()
        snapshotLocked()
    }

    fun selectNavigator(address: String, caFile: String = ""): NetworkSnapshot {
        val selected = normalizeCoordinatorUrl(address.ifBlank { NetworkDefaults.coordinator() })
        val before = synchronized(mutex) { requireIdle(); store.current() }
        val config = CoordinatorTls.client(caFile).use { NavigatorClient(URI(selected), it).configuration() }
        return synchronized(mutex) {
            requireIdle()
            if (store.current() != before) throw IOException("Настройки сети изменились; повторите выбор навигатора")
            store.selectNavigator(selected, config, caFile)
            retryAtNanos = 0L; recoveryAttempts = 0
            chat.selectServer(store.current().coordinatorUrl, store.current().tlsCaFile)
            state = "DISCONNECTED"; error = ""; changed()
            snapshotLocked()
        }
    }

    fun configure(settings: NetworkSettings): NetworkSnapshot = synchronized(mutex) {
        requireIdle()
        retryAtNanos = 0L; recoveryAttempts = 0
        store.configure(settings)
        chat.selectServer(store.current().coordinatorUrl, store.current().tlsCaFile)
        changed()
        snapshotLocked()
    }

    fun importConfig(path: Path): NetworkSnapshot = synchronized(mutex) {
        requireIdle()
        retryAtNanos = 0L; recoveryAttempts = 0
        store.importConfig(path.toAbsolutePath().normalize())
        chat.selectServer(store.current().coordinatorUrl, store.current().tlsCaFile)
        state = "DISCONNECTED"; error = ""; changed()
        snapshotLocked()
    }

    private fun requireIdle() {
        if (closed) throw IOException("Агент остановлен")
        if (running != null) throw IOException("Сначала отключитесь от текущей сети")
    }

    private fun enrollmentMarker(server: String): Path {
        val hash = MessageDigest.getInstance("SHA-256").digest(server.toByteArray()).joinToString("") { "%02x".format(it) }
        return privateDirectory(directory.resolve("enrollments")).resolve("$hash.json")
    }

    fun connect(): NetworkSnapshot = synchronized(mutex) {
        if (running == null) { retryAtNanos = 0L; recoveryAttempts = 0 }
        connectLocked()
    }

    private fun connectLocked(): NetworkSnapshot {
        if (closed) throw IOException("Агент остановлен")
        if (running != null) return snapshotLocked()
        val settings = store.current()
        if (settings.selectedServer.isBlank()) throw IOException("Сервер EnderLink ещё не задан в этой сборке. Выберите свой сервер")
        val executable = findHelper(settings.helperExecutable)
        val stateDir = Path.of(settings.stateDirectory)
        if (!Files.exists(stateDir)) privateDirectory(stateDir)
        if (!Files.isDirectory(stateDir, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.exists(stateDir.resolve("level.dat")) ||
            Files.exists(stateDir.resolve("world/level.dat"))) throw IOException("Каталог регистрации VPN должен быть отдельным от мира")
        val runs = privateDirectory(directory.resolve("runs"))
        ensureNoPreviousHelper(runs)
        val marker = enrollmentMarker(settings.selectedServer)
        val needsEnrollment = settings.coordinatorUrl.isNotBlank() && settings.authKeyFile.isBlank() &&
            (!Files.isRegularFile(marker, NOFOLLOW_LINKS) ||
                !Files.isRegularFile(stateDir.resolve("tailscaled.state"), NOFOLLOW_LINKS))
        val key = if (needsEnrollment) groups.withProfileLock { enroll(settings.coordinatorUrl, settings.tlsCaFile) } else null
        val runDir = privateDirectory(Files.createTempDirectory(runs, "session-"))
        val config = runDir.resolve("config.json")
        var autoKey: Path? = null
        try {
            autoKey = key?.let { writePrivateText(runDir.resolve("enroll.key"), it) }
            writePrivateJson(config, mapOf("control_url" to settings.selectedServer, "hostname" to settings.hostname,
                "adapter" to "EnderLink", "ipv4_prefix" to settings.ipv4Prefix, "state_directory" to settings.stateDirectory,
                "auth_key_file" to (autoKey?.toString() ?: settings.authKeyFile),
                "tls_ca_file" to settings.tlsCaFile, "connect_timeout_seconds" to 60))
            Files.writeString(runDir.resolve("lease"), "1")
            error = ""; ip = ""; peers = 0; routes = emptyList(); peerIdentities = emptyList(); state = "CONNECTING"; changed()
            val process = launcher(NetworkLaunch(executable, config, runDir))
            running = Running(runDir, process, autoKey, if (needsEnrollment) marker else null)
            try {
                writePrivateJson(runDir.resolve("owner.json"), mapOf("pid" to process.pid(),
                    "started" to (process.info().startInstant().orElse(null)?.toEpochMilli() ?: 0L)))
            } catch (_: Exception) { fail("Не удалось записать состояние сетевого помощника") }
        } catch (_: Exception) {
            var cleanupFailed = false
            if (running == null) {
                autoKey?.let { try { Files.deleteIfExists(it) } catch (_: IOException) { cleanupFailed = true } }
                try { Files.deleteIfExists(runDir.resolve("lease")) } catch (_: IOException) { cleanupFailed = true }
            }
            state = "ERROR"
            error = if (cleanupFailed) "Не удалось очистить временный ключ или lease в $runDir"
                else "Не удалось подготовить или запустить помощник. Проверьте путь и повышение прав (UAC/polkit)"
            changed()
        }
        return snapshotLocked()
    }

    fun disconnect(): NetworkSnapshot = synchronized(mutex) {
        retryAtNanos = 0L; recoveryAttempts = 0
        probeProcess?.destroyForcibly()
        lastProbe = null
        routes = emptyList()
        peerIdentities = emptyList()
        running?.let { it.intentionalStop = true; requestStop(it) } ?: run { state = "DISCONNECTED"; error = ""; changed() }
        snapshotLocked()
    }

    fun probe(peer: String): NetworkSnapshot {
        val owner: Running
        val process: Process
        synchronized(mutex) {
            owner = running ?: throw IOException("Сначала подключитесь к сети")
            if (closed || state != "READY" || !owner.process.isAlive)
                throw IOException("Сеть ещё не готова к проверке участника")
            if (probeProcess != null) throw IOException("Проверка участника уже выполняется")
            NetworkProbe.validate(peer, store.current().ipv4Prefix)
            if (peer.substringBefore(':') == ip) throw IOException("Укажите адрес другого участника")
            process = probeLauncher(findHelper(store.current().helperExecutable), peer)
            probeProcess = process
            lastProbe = NetworkProbeSnapshot(peer, "CHECKING")
            changed()
        }
        val result = try { NetworkProbe.await(process, peer) }
            catch (e: IOException) { NetworkProbeSnapshot(peer, "ERROR", e.message ?: "Ошибка проверки участника") }
        return synchronized(mutex) {
            if (probeProcess === process) probeProcess = null
            lastProbe = if (running === owner && owner.process.isAlive && state == "READY" && !closed) result else null
            changed()
            snapshotLocked()
        }
    }

    private fun ensureNoPreviousHelper(runs: Path) {
        Files.newDirectoryStream(runs, "session-*").use { sessions ->
            for (session in sessions) {
                if (!Files.isDirectory(session, NOFOLLOW_LINKS)) continue
                val owner = session.resolve("owner.json")
                if (Files.isRegularFile(owner, NOFOLLOW_LINKS)) {
                    val previous = runCatching { readPrivateJson(owner, 2048) }.getOrNull()
                    val pid = runCatching { previous?.number("pid") ?: 0L }.getOrDefault(0L)
                    val started = runCatching { previous?.number("started") ?: 0L }.getOrDefault(0L)
                    if (pid > 0 && started > 0) {
                        val handle = ProcessHandle.of(pid).orElse(null)
                        if (handle?.isAlive == true && handle.info().startInstant().orElse(null)?.toEpochMilli() == started)
                            throw IOException("Предыдущий сетевой помощник ещё работает; дождитесь его остановки")
                    }
                }
                val lease = session.resolve("lease")
                if (Files.isRegularFile(lease, NOFOLLOW_LINKS) &&
                    System.currentTimeMillis() - Files.getLastModifiedTime(lease, NOFOLLOW_LINKS).toMillis() <= 22_000)
                    throw IOException("Ожидается истечение lease предыдущего сетевого помощника")
                // A crashed agent cannot remove a key from its old run directory.
                Files.deleteIfExists(session.resolve("enroll.key"))
            }
        }
    }

    private fun requestStop(run: Running) {
        if (run.stopping) return
        stopLanBridge()
        Files.writeString(run.directory.resolve("stop"), "1")
        run.stopping = true; run.stoppingAt = System.nanoTime()
        state = "DISCONNECTING"; changed()
    }

    private fun fail(message: String) {
        val run = running
        var reason = message
        routes = emptyList()
        peerIdentities = emptyList()
        stopLanBridge()
        if (run?.stopRequestFailed == true)
            reason += ". Не удалось запросить остановку; ожидается истечение lease"
        if (run != null && !run.stopping) {
            try { requestStop(run) }
            catch (_: Exception) {
                // A failed stop request must also stop lease renewal. The helper
                // will cancel itself after the lease expires; keep polling its exit.
                run.stopping = true
                run.stoppingAt = System.nanoTime()
                run.stopRequestFailed = true
                reason += ". Не удалось запросить остановку; ожидается истечение lease"
            }
        }
        if (state != "ERROR" || error != reason) { state = "ERROR"; error = reason; changed() }
    }

    private fun poll() {
        val run = running ?: run {
            if (retryAtNanos != 0L && System.nanoTime() >= retryAtNanos && !closed) {
                retryAtNanos = 0L
                recoveryAttempts++
                try { connectLocked() }
                catch (e: Exception) { state = "ERROR"; error = e.message ?: "Повторное подключение не удалось"; changed() }
                if (running == null) scheduleRecovery()
            }
            return
        }
        // Continue renewing the lease during graceful shutdown. Once the service
        // exits, a surviving elevated helper automatically loses it within 20 s.
        if (!run.stopRequestFailed)
            Files.setLastModifiedTime(run.directory.resolve("lease"), FileTime.fromMillis(System.currentTimeMillis()))
        val eventFile = run.directory.resolve("event.json")
        if (Files.exists(eventFile)) {
            try {
                val event = readPrivateJson(eventFile, 8192)
                val text = event.toString()
                if (text != run.lastEvent) {
                    run.lastEvent = text
                    if (event.number("version") != 1L) throw IOException("Unsupported helper protocol")
                    when (event.string("event")) {
                        "connecting" -> Unit
                        "ready", "status" -> if (!run.stopping) {
                            val address = event.string("ipv4")
                            if (!validVirtualIP(address)) throw IOException("Invalid helper IP")
                            ip = address
                            peers = event.number("peer_count").takeIf { it in 0..100000 }?.toInt() ?: throw IOException("Invalid peer count")
                            routes = readRoutes(event, store.current().ipv4Prefix)
                            peerIdentities = readPeerIdentities(event, store.current().ipv4Prefix)
                            var bridgeInspectionFailed = false
                            val bridgeNeedsRestart = try { lanBridge?.needsRestart() == true }
                                catch (e: Exception) {
                                    bridgeInspectionFailed = true
                                    lanDiscoveryError = e.message?.take(300) ?: "Не удалось проверить LAN-интерфейсы"
                                    false
                                }
                            if (bridgeNeedsRestart) stopLanBridge()
                            if (lanBridge == null) {
                                try {
                                    lanBridge = LanWorldBridge(java.net.InetAddress.getByName(address))
                                    lanDiscoveryError = ""
                                } catch (e: Exception) {
                                    lanDiscoveryError = e.message?.take(300) ?: "Не удалось запустить LAN-обнаружение"
                                }
                            }
                            lanBridge?.updatePeers(peerIdentities)
                            if (lanBridge != null && !bridgeInspectionFailed) lanDiscoveryError = lanBridge?.lastError.orEmpty()
                            if (run.readySince == 0L) run.readySince = System.nanoTime()
                            state = "READY"; changed()
                            if (!run.enrollmentHandled && run.autoKey != null) {
                                run.enrollmentHandled = true
                                try {
                                    writePrivateJson(run.enrollmentMarker!!, mapOf("server" to store.current().selectedServer))
                                    Files.deleteIfExists(run.autoKey)
                                } catch (_: IOException) {
                                    error = "Сеть подключена, но не удалось очистить временный ключ регистрации"
                                    changed()
                                }
                            }
                        }
                        "error" -> fail(event.string("message").take(1000).ifBlank { "Ошибка сетевого помощника" })
                        "stopped" -> if (!run.stopping) fail("Помощник остановился без команды отключения")
                        else -> throw IOException("Unknown helper event")
                    }
                }
            } catch (_: Exception) { fail("Не удалось прочитать состояние помощника") }
        }
        if (run.readySince != 0L && System.nanoTime() - run.readySince > TimeUnit.MINUTES.toNanos(1))
            recoveryAttempts = 0
        if (!run.process.isAlive) {
            val exit = run.process.exitValue()
            val recover = !run.intentionalStop && store.current().autoConnect &&
                (run.readySince != 0L || recoveryAttempts > 0)
            probeProcess?.destroyForcibly(); lastProbe = null
            stopLanBridge()
            running = null; ip = ""; peers = 0; routes = emptyList(); peerIdentities = emptyList()
            // A confirmed process exit permits immediate reconnection. After an
            // agent crash, the persisted lease and owner protect the next agent.
            try { Files.deleteIfExists(run.directory.resolve("lease")) }
            catch (_: IOException) { error = "Не удалось очистить lease завершённого помощника" }
            run.autoKey?.let { key ->
                try { Files.deleteIfExists(key) }
                catch (_: IOException) { error = "Не удалось удалить временный ключ регистрации" }
            }
            if (run.stopping && exit == 0 && error.isBlank()) state = "DISCONNECTED"
            else { state = "ERROR"; if (error.isBlank()) error = "Помощник завершился (код $exit). Проверьте версию EXE, права, сервер и ключ регистрации" }
            if (recover) scheduleRecovery()
            changed()
        } else if (!run.stopping && state != "READY" && System.nanoTime() - run.started > TimeUnit.SECONDS.toNanos(150)) {
            fail("Истекло время запуска сети. Подтвердите UAC/polkit и проверьте доступность сервера")
        } else if (run.stopping && System.nanoTime() - run.stoppingAt > TimeUnit.MILLISECONDS.toNanos(stopConfirmationMillis)) {
            fail("Помощник ещё не подтвердил остановку; повторное подключение заблокировано")
        }
    }

    private fun scheduleRecovery() {
        if (closed || !store.current().autoConnect || recoveryAttempts >= recoveryDelaysMillis.size) return
        val delay = recoveryDelaysMillis[recoveryAttempts]
        retryAtNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delay)
        error = error.trimEnd('.', ' ') + ". Повторная попытка через ${TimeUnit.MILLISECONDS.toSeconds(delay)} с"
        changed()
    }

    private fun stopLanBridge() {
        val old = lanBridge
        lanBridge = null
        lanDiscoveryError = ""
        runCatching { old?.close() }
    }

    override fun close() {
        synchronized(mutex) { if (closed) return }
        var failure: Exception? = null
        try {
            disconnect()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
            synchronized(mutex) {
                while (running != null && System.nanoTime() < deadline) mutex.wait(250)
            }
        } catch (e: Exception) {
            failure = e
            if (e is InterruptedException) Thread.currentThread().interrupt()
        } finally {
            synchronized(mutex) { closed = true; changed() }
            // Stopping the lease is essential if the stop request could not be written.
            monitor.shutdownNow()
            try { chat.close() } catch (e: Exception) {
                val previous = failure
                if (previous == null) failure = e else previous.addSuppressed(e)
            }
        }
        try {
            if (!monitor.awaitTermination(2, TimeUnit.SECONDS)) {
                val issue = IOException("Монитор сети не остановился")
                failure?.let(issue::addSuppressed)
                throw issue
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            val issue = IOException("Ожидание остановки монитора прервано", e)
            failure?.let(issue::addSuppressed)
            throw issue
        }
        if (synchronized(mutex) { running != null })
            throw IOException("Помощник не подтвердил остановку; lease больше не продлевается", failure)
        failure?.let { throw if (it is IOException) it else IOException("Остановка сети прервана", it) }
    }

    companion object {
        private fun requestEnrollment(url: String, caFile: String): String = try {
            CoordinatorTls.client(caFile).use { http ->
                IrohProfile.open().use { profile -> EnrollmentClient(URI(url), http).requestKey(profile) }
            }
        } catch (error: IllegalArgumentException) {
            throw IOException(error.message ?: "Некорректный профиль EnderLink", error)
        }

        private fun readRoutes(event: com.google.gson.JsonObject, prefix: String): List<NetworkPeerRoute> {
            val value = event.get("routes") ?: return emptyList() // Older helper versions omit routes.
            if (!value.isJsonArray || value.asJsonArray.size() > 32) throw IOException("Invalid helper routes")
            val routes = value.asJsonArray.map { item ->
                if (!item.isJsonObject) throw IOException("Invalid helper route")
                val route = item.asJsonObject
                val ipv4 = route.string("ipv4")
                NetworkProbe.validate("$ipv4:1", prefix)
                val kind = route.string("route")
                if (kind !in setOf("DIRECT", "DERP", "PEER_RELAY")) throw IOException("Invalid helper route")
                NetworkPeerRoute(ipv4, kind)
            }
            if (routes.map(NetworkPeerRoute::ipv4).toSet().size != routes.size) throw IOException("Duplicate helper route")
            return routes
        }

        private fun readPeerIdentities(event: com.google.gson.JsonObject, prefix: String): List<NetworkPeerIdentity> {
            val value = event.get("peer_identities") ?: return emptyList() // Older helper versions omit identities.
            if (!value.isJsonArray || value.asJsonArray.size() > 32) throw IOException("Invalid helper peer identities")
            val identities = value.asJsonArray.map { item ->
                if (!item.isJsonObject) throw IOException("Invalid helper peer identity")
                val peer = item.asJsonObject
                val id = canonicalEnderLinkId(peer.string("id"))
                val ipv4 = peer.string("ipv4")
                NetworkProbe.validate("$ipv4:1", prefix)
                val online = peer.get("online")?.let {
                    if (!it.isJsonPrimitive || !it.asJsonPrimitive.isBoolean) throw IOException("Invalid helper peer presence")
                    it.asBoolean
                }
                NetworkPeerIdentity(id, ipv4, online)
            }
            if (identities.map(NetworkPeerIdentity::ipv4).toSet().size != identities.size)
                throw IOException("Duplicate helper peer identity")
            return identities
        }

        private fun validVirtualIP(ip: String): Boolean {
            val octets = ip.split('.').map { it.toIntOrNull() ?: return false }
            return octets.size == 4 && octets[0] == 100 && octets[1] in 64..127 && octets.all { it in 0..255 }
        }
        internal fun installationDirectory(): Path? = System.getProperty("enderlink.network.installation")?.let(Path::of)
            ?: runCatching { Path.of(NetworkService::class.java.protectionDomain.codeSource.location.toURI()).parent.parent }.getOrNull()

        private fun findHelper(configured: String): Path {
            val windows = System.getProperty("os.name").lowercase().contains("windows")
            val name = if (windows) "enderlink-network.exe" else "enderlink-network"
            val platform = if (windows) "windows-amd64" else "linux-amd64"
            val installed = installationDirectory()?.resolve("network-helper")?.resolve(platform)?.resolve(name)
            val candidates = if (configured.isNotBlank()) listOf(Path.of(configured)) else listOfNotNull(
                System.getProperty("enderlink.network.helper")?.let(Path::of),
                System.getenv("ENDERLINK_NETWORK_HELPER")?.let(Path::of),
                installed,
                Path.of("network-helper", name), Path.of("network-helper", "build", platform, name),
                Path.of(System.getProperty("user.home"), ".enderlink", "network-helper", name))
            return candidates.map { it.toAbsolutePath().normalize() }.firstOrNull { Files.isRegularFile(it) }
                ?: throw IOException("Не найден сетевой помощник. Выберите $name из нового пакета EnderLink")
        }
    }
}
