package org.enderlink.desktop.presentation

import org.enderlink.agent.network.NetworkAgentClient
import org.enderlink.agent.network.NetworkSnapshot
import org.enderlink.agent.network.normalizeNetworkServer
import org.enderlink.agent.network.normalizeCoordinatorUrl
import org.enderlink.desktop.i18n.messages
import org.enderlink.desktop.ui.screens.NetworkScreen
import org.enderlink.desktop.ui.dialogs.NetworkDialogs
import org.enderlink.desktop.ui.dialogs.NetworkGroupCredentials
import java.awt.Component
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Executors
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.JTextField
import javax.swing.SwingUtilities

internal class NetworkController(private val view: NetworkScreen, private val parent: Component,
                                 private val onSnapshot: (NetworkSnapshot) -> Unit = {},
                                 private val client: NetworkAgentClient = NetworkAgentClient(),
                                 private val promptGroup: (String) -> NetworkGroupCredentials? = NetworkDialogs(parent)::group) : Closeable {
    private val commands = Executors.newSingleThreadExecutor { task -> Thread(task, "enderlink-network-action").apply { isDaemon = true } }
    @Volatile private var closed = false
    private var latest: NetworkSnapshot? = null // EDT only
    private var requestedGroupsServer = "" // EDT only
    private var automaticGroupsPending = "" // EDT only
    private var groupsEpoch = 0L // EDT only
    private var nextGroupsRefreshAt = 0L // EDT only
    private var watchThread: Thread? = null
    private var worldThread: Thread? = null

    fun start() {
        watchThread = Thread({
            var sequence = -1L
            var instanceId = ""
            while (!closed) {
                try {
                    val agent = client.ensureRunning()
                    if (agent.instanceId != instanceId) {
                        instanceId = agent.instanceId
                        sequence = -1
                        SwingUtilities.invokeLater { if (!closed) { accept(agent); view.setBusy(false) } }
                    }
                    val snapshot = client.watch(sequence)
                    sequence = snapshot.sequence
                    SwingUtilities.invokeLater { if (!closed) accept(snapshot) }
                } catch (e: IOException) {
                    if (!closed) {
                        SwingUtilities.invokeLater { if (!closed) { view.setBusy(false); view.showError(agentFailureMessage(e)) } }
                        try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
                    }
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "enderlink-network-observer").apply { isDaemon = true; start() }
        worldThread = Thread({
            var sequence = -1L
            var instanceId = ""
            while (!closed) {
                try {
                    val agent = client.ensureRunning()
                    if (agent.instanceId != instanceId) { sequence = -1; instanceId = agent.instanceId }
                    val snapshot = client.worldWatch(sequence)
                    sequence = snapshot.sequence
                    SwingUtilities.invokeLater { if (!closed) view.showWorldOperation(snapshot) }
                } catch (_: IOException) {
                    if (!closed) {
                        try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
                    }
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "enderlink-world-observer").apply { isDaemon = true; start() }
    }

    fun selectServer() {
        val default = view.useDefault.isSelected
        val address = view.address.text
        submit { client.selectServer(default, address) }
    }

    fun resetServer() = submit { client.selectServer(true) }

    fun save() {
        val current = latest ?: run { view.showError(messages.text("vpn.agentUnavailable")); return }
        val settings = view.editedSettings(current.settings)
        val useDefault = view.useDefault.isSelected
        val address = view.address.text
        submit {
            val selected = if (useDefault) settings.defaultServer else normalizeNetworkServer(address)
            if (selected != settings.selectedServer || useDefault != settings.useDefaultServer) throw IOException(messages.text("vpn.applyServerFirst"))
            client.configure(settings)
            client.status()
        }
    }

    fun connect() {
        val navigator = view.navigator.text.trim()
        val caFile = view.caFile.text.trim()
        submit {
            val network = prepareNavigator(navigator, caFile)
            if (network.settings.coordinatorUrl.isNotBlank() && client.groups("list").result.groups.none { it.accepted })
                throw IOException(messages.text("vpn.joinFirst"))
            client.connect()
        }
    }

    /** Runs only on the command executor; legacy imports keep their manual configuration. */
    private fun prepareNavigator(address: String, caFile: String): NetworkSnapshot {
        val current = client.status()
        if (address.isBlank() || normalizeCoordinatorUrl(address) == current.settings.coordinatorUrl) return current
        return client.selectNavigator(address, caFile)
    }

    fun disconnect() = submit { client.disconnect() }

    fun probe() {
        val peer = view.probePeer.text.trim()
        submit { client.probe(peer) }
    }

    fun groups(action: String) {
        val selected = view.selectedGroup()
        val selectedMember = view.selectedMemberId()
        val selectedServer = latest?.settings?.coordinatorUrl
        val credentials = if (action in setOf("create", "join")) promptGroup(action) ?: return else null
        if (action in setOf("delete", "leave", "revoke") && JOptionPane.showConfirmDialog(parent,
                messages.text(if (action == "delete") "vpn.deleteGroupConfirm" else "vpn.leaveOrRevokeConfirm"),
                messages.text("vpn.networkActions"), JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return
        val group = credentials?.groupId ?: selected?.id.orEmpty()
        val member = if (action == "invite") JOptionPane.showInputDialog(parent, messages.text("vpn.memberId"))?.trim() ?: return
            else selectedMember
        val navigator = view.navigator.text.trim()
        val caFile = view.caFile.text.trim()
        val previousGroups = view.groupIds()
        view.setBusy(true)
        commands.execute {
            val result = runCatching {
                client.ensureRunning()
                val network = if (action in setOf("create", "join", "list")) prepareNavigator(navigator, caFile)
                    else client.status().also {
                        if (it.settings.coordinatorUrl != selectedServer) throw IOException(messages.text("vpn.networkChanged"))
                    }
                if (network.settings.coordinatorUrl.isBlank()) throw IOException(messages.text("vpn.navigatorRequired"))
                val groups = client.groups(action, group, if (action in setOf("invite", "revoke")) member else "",
                    credentials?.name.orEmpty(), credentials?.password.orEmpty())
                client.status() to groups
            }
            SwingUtilities.invokeLater {
                if (!closed) {
                    view.setBusy(false)
                    result.onSuccess { (network, groups) ->
                        accept(network)
                        val preferred = when (action) {
                            "create" -> groups.result.groups.firstOrNull { it.id !in previousGroups }?.id
                            "join" -> group
                            else -> null
                        }
                        if (latest?.settings?.coordinatorUrl == groups.server) view.showGroups(groups, preferred)
                    }
                        .onFailure { view.showError(it.message ?: messages.text("vpn.agentUnavailable")) }
                }
            }
        }
    }

    fun worldAction(action: String, operationId: String) {
        commands.execute {
            val result = runCatching {
                when (action) {
                    "approve" -> client.worldApprove(operationId, true)
                    "reject" -> client.worldApprove(operationId, false)
                    "cancel" -> client.worldCancel(operationId)
                    else -> throw IOException("Неизвестная операция мира")
                }
            }
            SwingUtilities.invokeLater {
                if (!closed) result.onSuccess(view::showWorldOperation)
                    .onFailure { view.showError(it.message ?: messages.text("vpn.agentUnavailable")) }
            }
        }
    }

    fun importConfig() {
        val chooser = JFileChooser().apply { dialogTitle = messages.text("vpn.importConfig"); fileSelectionMode = JFileChooser.FILES_ONLY }
        if (chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) {
            val path = chooser.selectedFile.toPath().toAbsolutePath().normalize()
            submit { client.importConfig(path) }
        }
    }

    fun chooseFile(field: JTextField) {
        val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.FILES_ONLY }
        if (chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) field.text = chooser.selectedFile.absolutePath
    }

    private fun submit(action: () -> NetworkSnapshot) {
        view.setBusy(true)
        commands.execute {
            val result = runCatching { client.ensureRunning(); action() }
            SwingUtilities.invokeLater {
                if (!closed) {
                    view.setBusy(false)
                    result.onSuccess { accept(it, reload = true) }
                        .onFailure { view.showError(it.message ?: messages.text("vpn.agentUnavailable")) }
                }
            }
        }
    }

    private fun accept(snapshot: NetworkSnapshot, reload: Boolean = false) {
        val previous = latest
        if (previous != null && previous.instanceId == snapshot.instanceId && snapshot.sequence < previous.sequence) return
        if (reload || previous?.settings != snapshot.settings) view.showSettings(snapshot.settings)
        latest = snapshot
        view.render(snapshot)
        onSnapshot(snapshot)
        val coordinator = snapshot.settings.coordinatorUrl
        val sourceChanged = previous?.instanceId != snapshot.instanceId ||
            previous.settings.coordinatorUrl != coordinator || previous.settings.tlsCaFile != snapshot.settings.tlsCaFile
        if (sourceChanged) {
            view.clearGroups()
            requestedGroupsServer = ""
            automaticGroupsPending = ""
            groupsEpoch++
            nextGroupsRefreshAt = 0L
        }
        if (coordinator.isNotBlank() && automaticGroupsPending != coordinator &&
            (nextGroupsRefreshAt == 0L || System.nanoTime() - nextGroupsRefreshAt >= 0L)) {
            val first = requestedGroupsServer != coordinator
            val epoch = groupsEpoch
            requestedGroupsServer = coordinator
            automaticGroupsPending = coordinator
            commands.execute {
                val result = runCatching { client.groups("list") }
                SwingUtilities.invokeLater {
                    if (groupsEpoch != epoch) return@invokeLater
                    if (automaticGroupsPending == coordinator) automaticGroupsPending = ""
                    nextGroupsRefreshAt = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15)
                    if (!closed && latest?.settings?.coordinatorUrl == coordinator) {
                        result.onSuccess { if (it.server == coordinator) view.showGroups(it) }
                            .onFailure { if (first) view.showError(it.message ?: messages.text("vpn.agentUnavailable")) }
                    }
                }
            }
        }
    }

    override fun close() {
        closed = true; client.close(); watchThread?.interrupt(); worldThread?.interrupt(); commands.shutdownNow()
    }
}

/** Preserve the actual startup/API error; a healthy connection and a failed agent need different recovery. */
internal fun agentFailureMessage(error: IOException): String {
    val detail = (error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName).take(500)
    val archiveFailure = detail.contains("ZipFile", ignoreCase = true) || detail.contains("zip END header", ignoreCase = true)
    return messages.text(if (archiveFailure) "vpn.agentFilesChanged" else "vpn.agentUnavailableDetail", detail)
}
