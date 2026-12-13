package org.enderlink.desktop.presentation

import org.enderlink.agent.network.NetworkAgentClient
import org.enderlink.agent.network.NetworkSnapshot
import org.enderlink.agent.network.normalizeNetworkServer
import org.enderlink.desktop.i18n.messages
import org.enderlink.desktop.ui.screens.NetworkScreen
import java.awt.Component
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Executors
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.JTextField
import javax.swing.SwingUtilities

internal class NetworkController(private val view: NetworkScreen, private val parent: Component,
                                 private val onSnapshot: (NetworkSnapshot) -> Unit = {}) : Closeable {
    private val client = NetworkAgentClient()
    private val commands = Executors.newSingleThreadExecutor { task -> Thread(task, "enderlink-network-action").apply { isDaemon = true } }
    @Volatile private var closed = false
    private var latest: NetworkSnapshot? = null // EDT only
    private var requestedGroupsServer = "" // EDT only
    private var automaticGroupsPending = "" // EDT only
    private var groupsEpoch = 0L // EDT only
    private var nextGroupsRefreshAt = 0L // EDT only
    @Volatile private var chatEpoch = 0L
    private var watchThread: Thread? = null
    private var chatThread: Thread? = null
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
                        SwingUtilities.invokeLater { if (!closed) { view.setBusy(false); view.showError(messages.text("vpn.agentUnavailable")) } }
                        try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
                    }
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "enderlink-network-observer").apply { isDaemon = true; start() }
        chatThread = Thread({
            var sequence = -1L
            var observedEpoch = -1L
            var instanceId = ""
            while (!closed) {
                try {
                    val agent = client.ensureRunning()
                    if (agent.instanceId != instanceId) { sequence = -1; instanceId = agent.instanceId }
                    val epoch = chatEpoch
                    if (observedEpoch != epoch) { sequence = -1L; observedEpoch = epoch }
                    val snapshot = client.chatWatch(sequence)
                    if (chatEpoch != epoch) continue
                    sequence = snapshot.sequence
                    SwingUtilities.invokeLater {
                        if (!closed && latest?.settings?.coordinatorUrl == snapshot.server) view.showChat(snapshot)
                    }
                } catch (error: IOException) {
                    if (!closed) {
                        SwingUtilities.invokeLater { if (!closed) view.chatFailed(error.message ?: messages.text("vpn.agentUnavailable")) }
                        try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
                    }
                }
            }
        }, "enderlink-chat-observer").apply { isDaemon = true; start() }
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

    fun save(connect: Boolean = false) {
        val current = latest ?: run { view.showError(messages.text("vpn.agentUnavailable")); return }
        val settings = view.editedSettings(current.settings)
        val useDefault = view.useDefault.isSelected
        val address = view.address.text
        submit {
            val selected = if (useDefault) settings.defaultServer else normalizeNetworkServer(address)
            if (selected != settings.selectedServer || useDefault != settings.useDefaultServer) throw IOException(messages.text("vpn.applyServerFirst"))
            client.configure(settings)
            if (connect) client.connect() else client.status()
        }
    }

    fun disconnect() = submit { client.disconnect() }

    fun probe() = submit { client.probe(view.probePeer.text.trim()) }

    fun groups(action: String) {
        if (action == "delete" && JOptionPane.showConfirmDialog(parent, messages.text("vpn.deleteGroupConfirm"),
                messages.text("vpn.groupsDelete"), JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return
        val group = view.groupId.text.trim()
        val member = view.memberId.text.trim()
        val name = view.groupName.text.trim()
        view.setBusy(true)
        commands.execute {
            val result = runCatching { client.ensureRunning(); client.groups(action, group, member, name) }
            SwingUtilities.invokeLater {
                if (!closed) {
                    view.setBusy(false)
                    result.onSuccess { if (latest?.settings?.coordinatorUrl == it.server) view.showGroups(it) }
                        .onFailure { view.showError(it.message ?: messages.text("vpn.agentUnavailable")) }
                }
            }
        }
    }

    fun chatSend() {
        val group = view.groupId.text.trim()
        val message = view.chatInput.text
        view.setBusy(true)
        commands.execute {
            val result = runCatching {
                client.ensureRunning()
                val receipt = client.chatSend(group, message)
                receipt to client.chatStatus()
            }
            SwingUtilities.invokeLater {
                if (!closed) {
                    view.setBusy(false)
                    result.onSuccess { (sent, snapshot) ->
                        if (latest?.settings?.coordinatorUrl == snapshot.server) {
                            view.showChat(snapshot)
                            view.chatSent(sent.receipt.delivered, sent.receipt.online)
                        }
                    }.onFailure { view.chatFailed(it.message ?: messages.text("vpn.agentUnavailable")) }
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
            chatEpoch++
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
        closed = true; client.close(); watchThread?.interrupt(); chatThread?.interrupt(); worldThread?.interrupt(); commands.shutdownNow()
    }
}
