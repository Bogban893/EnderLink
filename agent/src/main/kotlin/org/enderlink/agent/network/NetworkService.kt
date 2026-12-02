package org.enderlink.agent.network

import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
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
)

/** Owns exactly one helper. Observers do not own its lifetime. All I/O is blocking. */
class NetworkService(
    private val directory: Path,
    defaultServer: String = NetworkDefaults.server(),
    private val launcher: (NetworkLaunch) -> Process = NetworkHelperLauncher()::start,
) : Closeable {
    private val mutex = Object()
    private val store: NetworkSettingsStore
    private val monitor = Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "enderlink-network-owner").apply { isDaemon = true } }
    private var sequence = 0L
    private var state = "DISCONNECTED"
    private var ip = ""
    private var peers = 0
    private var error = ""
    private var closed = false
    private var running: Running? = null
    private val instanceId = java.util.UUID.randomUUID().toString()

    private class Running(val directory: Path, val process: Process, val started: Long = System.nanoTime()) {
        var lastEvent = ""
        var stopping = false
        var stoppingAt = 0L
    }

    init {
        privateDirectory(directory)
        store = NetworkSettingsStore(directory, defaultServer)
        monitor.scheduleWithFixedDelay({
            try { synchronized(mutex) { poll() } }
            catch (_: Exception) { synchronized(mutex) { fail("Не удалось прочитать состояние помощника") } }
        }, 0, 250, TimeUnit.MILLISECONDS)
    }

    fun snapshot(): NetworkSnapshot = synchronized(mutex) { snapshotLocked() }
    private fun snapshotLocked() = NetworkSnapshot(sequence, state, ip, peers, error, store.current(), running != null, instanceId)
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
        store.select(useDefault, address)
        state = "DISCONNECTED"; error = ""; changed()
        snapshotLocked()
    }

    fun configure(settings: NetworkSettings): NetworkSnapshot = synchronized(mutex) {
        requireIdle()
        store.configure(settings)
        changed()
        snapshotLocked()
    }

    fun importConfig(path: Path): NetworkSnapshot = synchronized(mutex) {
        requireIdle()
        store.importConfig(path.toAbsolutePath().normalize())
        state = "DISCONNECTED"; error = ""; changed()
        snapshotLocked()
    }

    private fun requireIdle() {
        if (closed) throw IOException("Агент остановлен")
        if (running != null) throw IOException("Сначала отключитесь от текущей сети")
    }

    fun connect(): NetworkSnapshot = synchronized(mutex) {
        if (closed) throw IOException("Агент остановлен")
        if (running != null) return@synchronized snapshotLocked()
        val settings = store.current()
        if (settings.selectedServer.isBlank()) throw IOException("Сервер EnderLink ещё не задан в этой сборке. Выберите свой сервер")
        val executable = findHelper(settings.helperExecutable)
        val stateDir = Path.of(settings.stateDirectory)
        if (!Files.exists(stateDir)) privateDirectory(stateDir)
        if (!Files.isDirectory(stateDir, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.exists(stateDir.resolve("level.dat")) ||
            Files.exists(stateDir.resolve("world/level.dat"))) throw IOException("Каталог регистрации VPN должен быть отдельным от мира")
        val runs = privateDirectory(directory.resolve("runs"))
        val runDir = privateDirectory(Files.createTempDirectory(runs, "session-"))
        Files.writeString(runDir.resolve("lease"), "1")
        val config = runDir.resolve("config.json")
        writePrivateJson(config, mapOf("control_url" to settings.selectedServer, "hostname" to settings.hostname,
            "adapter" to "EnderLink", "ipv4_prefix" to settings.ipv4Prefix, "state_directory" to settings.stateDirectory,
            "auth_key_file" to settings.authKeyFile, "tls_ca_file" to settings.tlsCaFile, "connect_timeout_seconds" to 60))
        error = ""; ip = ""; peers = 0; state = "CONNECTING"; changed()
        try {
            running = Running(runDir, launcher(NetworkLaunch(executable, config, runDir)))
        } catch (_: Exception) {
            state = "ERROR"; error = "Не удалось запустить помощник. Проверьте его путь и разрешение на повышение прав (UAC/polkit)"; changed()
        }
        snapshotLocked()
    }

    fun disconnect(): NetworkSnapshot = synchronized(mutex) {
        running?.let { requestStop(it) } ?: run { state = "DISCONNECTED"; error = ""; changed() }
        snapshotLocked()
    }

    private fun requestStop(run: Running) {
        if (run.stopping) return
        Files.writeString(run.directory.resolve("stop"), "1")
        run.stopping = true; run.stoppingAt = System.nanoTime()
        state = "DISCONNECTING"; changed()
    }

    private fun fail(message: String) {
        val run = running
        if (run != null && !run.stopping) requestStop(run)
        if (state != "ERROR" || error != message) { state = "ERROR"; error = message; changed() }
    }

    private fun poll() {
        val run = running ?: return
        // Continue renewing the lease during graceful shutdown. Once the service
        // exits, a surviving elevated helper automatically loses it within 20 s.
        Files.setLastModifiedTime(run.directory.resolve("lease"), FileTime.fromMillis(System.currentTimeMillis()))
        val eventFile = run.directory.resolve("event.json")
        if (Files.exists(eventFile)) {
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
                        state = "READY"; changed()
                    }
                    "error" -> fail(event.string("message").take(1000).ifBlank { "Ошибка сетевого помощника" })
                    "stopped" -> if (!run.stopping) fail("Помощник остановился без команды отключения")
                    else -> throw IOException("Unknown helper event")
                }
            }
        }
        if (!run.process.isAlive) {
            val exit = run.process.exitValue()
            running = null; ip = ""; peers = 0
            if (run.stopping && exit == 0 && error.isBlank()) state = "DISCONNECTED"
            else { state = "ERROR"; if (error.isBlank()) error = "Помощник завершился (код $exit). Проверьте версию EXE, права, сервер и ключ регистрации" }
            changed()
        } else if (!run.stopping && state != "READY" && System.nanoTime() - run.started > TimeUnit.SECONDS.toNanos(150)) {
            fail("Истекло время запуска сети. Подтвердите UAC/polkit и проверьте доступность сервера")
        } else if (run.stopping && System.nanoTime() - run.stoppingAt > TimeUnit.SECONDS.toNanos(20)) {
            fail("Помощник ещё не подтвердил остановку; повторное подключение заблокировано")
        }
    }

    override fun close() {
        disconnect()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        synchronized(mutex) {
            while (running != null && System.nanoTime() < deadline) mutex.wait(250)
            closed = true; changed()
        }
        monitor.shutdownNow()
        if (!monitor.awaitTermination(2, TimeUnit.SECONDS)) throw IOException("Монитор сети не остановился")
        if (synchronized(mutex) { running != null }) throw IOException("Помощник не подтвердил остановку; lease больше не продлевается")
    }

    companion object {
        private fun validVirtualIP(ip: String): Boolean {
            val octets = ip.split('.').map { it.toIntOrNull() ?: return false }
            return octets.size == 4 && octets[0] == 100 && octets[1] in 64..127 && octets.all { it in 0..255 }
        }
        private fun findHelper(configured: String): Path {
            val windows = System.getProperty("os.name").lowercase().contains("windows")
            val name = if (windows) "enderlink-network.exe" else "enderlink-network"
            val platform = if (windows) "windows-amd64" else "linux-amd64"
            val installed = runCatching { Path.of(NetworkService::class.java.protectionDomain.codeSource.location.toURI()).parent.parent }
                .getOrNull()?.resolve("network-helper")?.resolve(platform)?.resolve(name)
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
