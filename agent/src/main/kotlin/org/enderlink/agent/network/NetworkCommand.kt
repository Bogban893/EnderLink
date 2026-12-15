package org.enderlink.agent.network

import java.io.IOException
import java.nio.file.Path

/** Shared console entry for agent and CLI; both address the same background process. */
object NetworkCommand {
    private const val HELP = """EnderLink network — общий сетевой агент
  network status | connect | disconnect | watch | shutdown
  network probe --peer <виртуальный IPv4:порт> — проверить TCP и UDP до участника
  network server --address <IP/домен[:порт] или https://адрес>
  network navigator --address <IP/домен[:порт]> [--ca-file <PEM/DER>] — получить настройки автоматически
  network default
  network import --config <config.json> — сохранить существующую регистрацию
  network configure [--helper <файл>] [--hostname <имя>] [--key-file <файл>]
                    [--coordinator <HTTPS-адрес>] — регистрация при первом подключении
                    [--ca-file <PEM/DER>] [--prefix <100.x.x.x/24>] [--auto-connect <true|false>]
  network groups --action <list|create|join|invite|accept|leave|revoke|delete>
                 [--group <ID сети>] [--id <ID EnderLink>] [--name <название>]
                 [--password-file <файл>] — пароль для create/join, без записи в историю команд
  network chat --action <status|watch|send> [--group <ID группы>] [--text <сообщение>]
  network world --action <status|watch|approve|reject|cancel> [--operation <ID операции>]
  Для другого каталога агента: --state <каталог> в конце любой команды.
Сервер выбирается до регистрации; сначала отключите текущую сеть.
shutdown останавливает общий агент и сеть для всех локальных клиентов.
"""

    fun execute(args: Array<String>) {
        if (args.isEmpty() || args.contentEquals(arrayOf("--help"))) { println(HELP); return }
        require(args.size % 2 == 1) { "Параметры задаются парами\n$HELP" }
        val options = linkedMapOf<String, String>()
        for (index in 1 until args.size step 2) {
            require(options.put(args[index], args[index + 1]) == null) { "Параметр повторён" }
        }
        val allowed = when (args[0]) {
            "server" -> setOf("--address")
            "navigator" -> setOf("--address", "--ca-file")
            "import" -> setOf("--config")
            "probe" -> setOf("--peer")
            "configure" -> setOf("--helper", "--hostname", "--key-file", "--coordinator", "--ca-file", "--prefix", "--auto-connect")
            "groups" -> setOf("--action", "--group", "--id", "--name", "--password-file")
            "chat" -> setOf("--action", "--group", "--text")
            "world" -> setOf("--action", "--operation")
            "status", "connect", "disconnect", "watch", "shutdown", "default" -> emptySet()
            else -> throw IllegalArgumentException(HELP)
        } + "--state"
        require(options.keys.all { it in allowed }) { "Неизвестный параметр\n$HELP" }
        val directory = options["--state"]?.let(Path::of)?.toAbsolutePath()?.normalize() ?: NetworkDefaults.directory()
        NetworkAgentClient(directory).use { client ->
            if (args[0] == "shutdown") {
                client.shutdown()
                println("""{"stopped":true}""")
                return
            }
            val initial = client.ensureRunning()
            if (args[0] == "groups") {
                val action = requireNotNull(options["--action"]) { "Укажите --action" }.lowercase()
                require(action in setOf("list", "create", "join", "invite", "accept", "leave", "revoke", "delete")) { "Неизвестная операция групп" }
                val password = options["--password-file"]?.let { file ->
                    require(action in setOf("create", "join")) { "Пароль нужен только для create/join" }
                    val bytes = java.nio.file.Files.newInputStream(Path.of(file)).use { it.readNBytes(1025) }
                    if (bytes.size > 1024) throw IOException("Файл пароля слишком большой")
                    bytes.toString(Charsets.UTF_8).removeSuffix("\n").removeSuffix("\r").also {
                        if (it.isEmpty()) throw IOException("Файл пароля пуст")
                    }
                }.orEmpty()
                println(networkJson.toJson(client.groups(action, options["--group"] ?: "",
                    options["--id"] ?: "", options["--name"] ?: "", password)))
                return
            }
            if (args[0] == "chat") {
                when (requireNotNull(options["--action"]) { "Укажите --action" }.lowercase()) {
                    "status" -> println(networkJson.toJson(client.chatStatus()))
                    "send" -> println(networkJson.toJson(client.chatSend(
                        requireNotNull(options["--group"]) { "Укажите --group" },
                        requireNotNull(options["--text"]) { "Укажите --text" })))
                    "watch" -> {
                        var state = client.chatStatus()
                        val seen = HashSet<String>()
                        state.messages.forEach { if (seen.add(it.id)) println(networkJson.toJson(it)) }
                        if (state.error.isNotBlank()) System.err.println(state.error)
                        while (!Thread.currentThread().isInterrupted) {
                            val next = client.chatWatch(state.sequence)
                            if (next.server != state.server) seen.clear()
                            next.messages.forEach { if (seen.add(it.id)) println(networkJson.toJson(it)) }
                            if (next.error.isNotBlank() && next.error != state.error) System.err.println(next.error)
                            state = next
                        }
                    }
                    else -> throw IOException("Неизвестная операция чата")
                }
                return
            }
            if (args[0] == "world") {
                val action = requireNotNull(options["--action"]) { "Укажите --action" }.lowercase()
                val operation = options["--operation"]
                when (action) {
                    "status" -> println(networkJson.toJson(client.worldStatus()))
                    "approve", "reject" -> println(networkJson.toJson(client.worldApprove(
                        requireNotNull(operation) { "Укажите --operation" }, action == "approve")))
                    "cancel" -> println(networkJson.toJson(client.worldCancel(requireNotNull(operation) { "Укажите --operation" })))
                    "watch" -> {
                        var state = client.worldStatus()
                        while (true) {
                            println(networkJson.toJson(state))
                            if (state.state in setOf("IDLE", "SUCCEEDED", "FAILED", "CANCELLED")) break
                            state = client.worldWatch(state.sequence)
                        }
                    }
                    else -> throw IOException("Неизвестная операция мира")
                }
                return
            }
            val snapshot = when (args[0]) {
                "status" -> initial
                "server" -> client.selectServer(false, requireNotNull(options["--address"]) { "Укажите --address" })
                "navigator" -> client.selectNavigator(requireNotNull(options["--address"]) { "Укажите --address" }, options["--ca-file"].orEmpty())
                "default" -> client.selectServer(true)
                "import" -> client.importConfig(Path.of(requireNotNull(options["--config"]) { "Укажите --config" }))
                "connect" -> client.connect()
                "disconnect" -> client.disconnect()
                "probe" -> client.probe(requireNotNull(options["--peer"]) { "Укажите --peer" })
                "configure" -> {
                    val settings = initial.settings
                    val auto = options["--auto-connect"]?.let { it.toBooleanStrictOrNull() ?: throw IOException("--auto-connect: true или false") }
                    client.configure(settings.copy(helperExecutable = options["--helper"] ?: settings.helperExecutable,
                        hostname = options["--hostname"] ?: settings.hostname, authKeyFile = options["--key-file"] ?: settings.authKeyFile,
                        coordinatorUrl = options["--coordinator"] ?: settings.coordinatorUrl,
                        tlsCaFile = options["--ca-file"] ?: settings.tlsCaFile, ipv4Prefix = options["--prefix"] ?: settings.ipv4Prefix,
                        autoConnect = auto ?: settings.autoConnect))
                }
                else -> {
                    var state = initial
                    while (!Thread.currentThread().isInterrupted) {
                        println(networkJson.toJson(state))
                        state = client.watch(state.sequence)
                    }
                    return
                }
            }
            println(networkJson.toJson(snapshot))
        }
    }
}
