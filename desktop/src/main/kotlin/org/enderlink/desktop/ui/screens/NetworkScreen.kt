package org.enderlink.desktop.ui.screens

import org.enderlink.agent.network.NetworkSettings
import org.enderlink.agent.network.NetworkSnapshot
import org.enderlink.agent.network.NetworkGroupsSnapshot
import org.enderlink.agent.network.NetworkChatSnapshot
import org.enderlink.agent.network.WorldOperationSnapshot
import org.enderlink.desktop.i18n.messages
import org.enderlink.desktop.ui.components.*
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.JTextArea
import javax.swing.text.DefaultCaret

internal class NetworkScreen(
    onSelectServer: () -> Unit,
    onResetServer: () -> Unit,
    onSave: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onProbe: () -> Unit,
    onImport: () -> Unit,
    onChooseFile: (JTextField) -> Unit,
    onGroups: (String) -> Unit = {},
    onChatSend: () -> Unit = {},
    onWorldAction: (String, String) -> Unit = { _, _ -> },
) {
    val useDefault = JCheckBox(messages.text("vpn.defaultServer"), true).apply { isOpaque = false; foreground = C.text }
    val address = field()
    val helper = field()
    val hostname = field()
    val keyFile = field()
    val coordinator = field()
    val caFile = field()
    val prefix = field("100.120.0.0/24")
    val autoConnect = JCheckBox(messages.text("vpn.autoConnect")).apply { isOpaque = false; foreground = C.text }
    val stateLabel = label(messages.text("vpn.startingAgent"), 15, C.muted)
    val details = label(" ", 13, C.muted)
    val routeResults = javax.swing.JTextArea().apply {
        isEditable = false; isOpaque = false; foreground = C.muted; lineWrap = true; wrapStyleWord = true
        font = font(12); alignmentX = 0f
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
    }
    val errorLabel = javax.swing.JTextArea().apply {
        isEditable = false; isOpaque = false; foreground = C.red; lineWrap = true; wrapStyleWord = true
        font = font(13); alignmentX = 0f
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
    }
    private val settingButtons = mutableListOf<JButton>()
    private val groupButtons = mutableListOf<JButton>()
    val groupName = field()
    val groupId = field()
    val memberId = field()
    private val groupSelector = JComboBox<String>()
    private var shownGroupIds = emptyList<String>()
    private var acceptedGroupIds = emptySet<String>()
    private var ownId = ""
    private var latestChat: NetworkChatSnapshot? = null
    private var lastGroups: NetworkGroupsSnapshot? = null
    private var lastChatError = ""
    val chatInput = field()
    val chatHistory = javax.swing.JTextArea(8, 48).apply {
        isEditable = false; lineWrap = true; wrapStyleWord = true; font = font(12)
        background = C.background; foreground = C.text
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
    }
    private val chatStatus = label(" ", 12, C.muted)
    private var latestWorld: WorldOperationSnapshot? = null
    private val worldStatus = javax.swing.JTextArea(5, 48).apply {
        isEditable = false; lineWrap = true; wrapStyleWord = true; font = font(12)
        background = C.background; foreground = C.text
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
    }
    private val worldApprove = BlockButton(messages.text("vpn.worldApprove"), true).apply {
        addActionListener { latestWorld?.operationId?.let { onWorldAction("approve", it) } }
    }
    private val worldReject = BlockButton(messages.text("vpn.worldReject")).apply {
        addActionListener { latestWorld?.operationId?.let { onWorldAction("reject", it) } }
    }
    private val worldCancel = BlockButton(messages.text("vpn.worldCancel")).apply {
        addActionListener { latestWorld?.operationId?.let { onWorldAction("cancel", it) } }
    }
    private val chatSendButton = BlockButton(messages.text("vpn.chatSend"), true).apply {
        addActionListener { onChatSend() }
    }
    private val groupsText = javax.swing.JTextArea(7, 48).apply {
        isEditable = false; lineWrap = true; wrapStyleWord = true; font = font(12)
        background = C.background; foreground = C.text
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
    }
    val connectButton = BlockButton(messages.text("vpn.connect"), true).apply { addActionListener { onConnect() } }
    val disconnectButton = BlockButton(messages.text("vpn.disconnect")).apply { addActionListener { onDisconnect() } }
    val probePeer = field()
    val probeButton = BlockButton(messages.text("vpn.probe")).apply { addActionListener { onProbe() } }
    val probeResult = javax.swing.JTextArea().apply {
        isEditable = false; isOpaque = false; foreground = C.muted; lineWrap = true; wrapStyleWord = true
        font = font(13); alignmentX = 0f
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
    }
    private var latest: NetworkSnapshot? = null
    private var busy = true

    val panel: JPanel = page(messages.text("vpn.title"), messages.text("vpn.description")).apply {
        add(Surface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(stateLabel); add(gap(10)); add(details); add(gap(8)); add(routeResults); add(gap(10)); add(errorLabel)
            add(gap(12)); add(horizontal(connectButton, disconnectButton))
            add(gap(10)); add(label(messages.text("vpn.backgroundHint"), 12, C.muted))
            add(gap(14)); add(label(messages.text("vpn.probePeer"), 13, C.text, true))
            add(gap(6)); add(horizontal(probePeer, probeButton)); add(gap(6)); add(probeResult)
        }); add(gap(18))
        add(Surface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(label(messages.text("vpn.worldSection"), 11, C.green, true)); add(gap(8))
            add(javax.swing.JScrollPane(worldStatus).apply { alignmentX = 0f })
            add(gap(8)); add(horizontal(worldApprove, worldReject, worldCancel))
        }); add(gap(18))
        add(Surface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(label(messages.text("vpn.serverSection"), 11, C.green, true)); add(gap(10))
            add(useDefault); add(gap(8)); add(address); add(gap(10))
            add(horizontal(button("vpn.applyServer", onSelectServer), button("vpn.resetServer", onResetServer)))
            add(gap(10)); add(label(messages.text("vpn.sameServerHint"), 12, C.muted))
        }); add(gap(18))
        add(Surface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(label(messages.text("vpn.setupSection"), 11, C.green, true)); add(gap(10))
            add(button("vpn.importConfig", onImport)); add(gap(12))
            for ((key, input) in listOf("vpn.helper" to helper, "vpn.hostname" to hostname,
                "vpn.coordinator" to coordinator, "vpn.keyFile" to keyFile, "vpn.caFile" to caFile, "vpn.prefix" to prefix)) {
                add(label(messages.text(key), 13, C.text, true)); add(gap(6))
                if (input in listOf(helper, keyFile, caFile)) add(horizontal(input, button("action.select") { onChooseFile(input) }))
                else add(input)
                add(gap(12))
            }
            add(autoConnect); add(gap(10)); add(button("vpn.save", onSave))
            add(gap(10)); add(label(messages.text("vpn.setupHint"), 12, C.muted))
        }); add(gap(18))
        add(Surface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(label(messages.text("vpn.groupsSection"), 11, C.green, true)); add(gap(8))
            add(label(messages.text("vpn.groupsHint"), 12, C.muted)); add(gap(8))
            add(horizontal(groupButton("vpn.groupsRefresh", "list", onGroups),
                groupButton("vpn.groupsCreate", "create", onGroups)))
            add(gap(8)); add(label(messages.text("vpn.groupSelect"), 13, C.text, true)); add(gap(5)); add(groupSelector)
            add(gap(8)); add(label(messages.text("vpn.groupName"), 13, C.text, true)); add(gap(5)); add(groupName)
            add(gap(8)); add(label(messages.text("vpn.groupId"), 13, C.text, true)); add(gap(5)); add(groupId)
            add(gap(8)); add(label(messages.text("vpn.memberId"), 13, C.text, true)); add(gap(5)); add(memberId)
            add(gap(8)); add(horizontal(groupButton("vpn.groupsInvite", "invite", onGroups),
                groupButton("vpn.groupsAccept", "accept", onGroups), groupButton("vpn.groupsLeave", "leave", onGroups)))
            add(gap(6)); add(horizontal(groupButton("vpn.groupsRevoke", "revoke", onGroups),
                groupButton("vpn.groupsDelete", "delete", onGroups)))
            add(gap(10)); add(javax.swing.JScrollPane(groupsText).apply { alignmentX = 0f })
            add(gap(16)); add(label(messages.text("vpn.chatSection"), 11, C.green, true)); add(gap(8))
            add(javax.swing.JScrollPane(chatHistory).apply { alignmentX = 0f })
            add(gap(8)); add(horizontal(chatInput, chatSendButton)); add(gap(5)); add(chatStatus)
        })
        useDefault.addActionListener { refreshEnabled() }
        groupSelector.addActionListener {
            shownGroupIds.getOrNull(groupSelector.selectedIndex)?.let { groupId.text = it }
            renderChat()
        }
    }

    init { showWorldOperation(WorldOperationSnapshot(0, "", "IDLE", "", "", 0, 0)); refreshEnabled() }

    fun showWorldOperation(snapshot: WorldOperationSnapshot) {
        latestWorld = snapshot
        val status = if (snapshot.state == "IDLE") messages.text("vpn.worldIdle") else buildString {
            append(messages.text("vpn.worldOperation", snapshot.operationId, snapshot.kind, snapshot.state, snapshot.phase))
            if (snapshot.repository.orEmpty().isNotBlank()) append("\n").append(messages.text("vpn.worldRepository", snapshot.repository))
            if (snapshot.peerId.isNotBlank()) append("\n").append(messages.text("vpn.worldPeer", snapshot.peerId))
            snapshot.result?.let { append("\n").append(messages.text(
                if (snapshot.kind == "RECEIVE") "vpn.worldReceivedResult" else "vpn.worldSentResult", it.versionId)) }
            if (snapshot.result == null && snapshot.versionId.isNotBlank())
                append("\n").append(messages.text("vpn.worldLocalResult", snapshot.versionId))
            if (snapshot.directory.isNotBlank()) append("\n").append(messages.text("vpn.worldInstalledAt", snapshot.directory))
            if (snapshot.totalBytes > 0) append("\n").append(messages.text("vpn.worldProgress",
                snapshot.completedBytes.toString(), snapshot.totalBytes.toString()))
            snapshot.incoming?.let { append("\n").append(messages.text("vpn.worldIncoming", it.worldId, it.versionId,
                it.fileCount.toString(), it.totalBytes.toString())) }
            if (snapshot.error.isNotBlank()) append("\n").append(snapshot.error)
        }
        worldStatus.updateText(status)
        worldApprove.isEnabled = snapshot.state == "WAITING_APPROVAL"
        worldReject.isEnabled = snapshot.state == "WAITING_APPROVAL"
        worldCancel.isEnabled = snapshot.state in setOf("RUNNING", "WAITING_APPROVAL") && snapshot.phase != "ACTIVATION"
    }

    private fun button(key: String, action: () -> Unit) = BlockButton(messages.text(key)).apply {
        settingButtons += this; addActionListener { action() }
    }

    private fun groupButton(key: String, action: String, callback: (String) -> Unit) =
        BlockButton(messages.text(key)).apply { groupButtons += this; addActionListener { callback(action) } }

    fun showGroups(snapshot: NetworkGroupsSnapshot) {
        if (snapshot.server == lastGroups?.server && snapshot.ownId == lastGroups?.ownId &&
            snapshot.result.groups == lastGroups?.result?.groups) return
        lastGroups = snapshot
        val groups = snapshot.result.groups
        ownId = snapshot.ownId
        val selected = groupId.text.trim()
        shownGroupIds = groups.map { it.id }
        acceptedGroupIds = groups.filter { it.accepted }.map { it.id }.toSet()
        groupSelector.removeAllItems()
        groups.forEach { group -> groupSelector.addItem(group.name + " — " + group.id) }
        groupSelector.selectedIndex = shownGroupIds.indexOf(selected).takeIf { it >= 0 }
            ?: if (groups.isEmpty()) -1 else 0
        if (groups.isEmpty()) groupId.text = ""
        groupsText.updateText(messages.text("vpn.ownId", snapshot.ownId) + "\n" +
            if (groups.isEmpty()) messages.text("vpn.groupsEmpty") else groups.joinToString("\n\n") { group ->
                val status = messages.text(if (group.accepted) "vpn.groupAccepted" else "vpn.groupInvited")
                "${group.name} [$status]\n${group.id}\n" +
                    messages.text("vpn.groupOwner", group.ownerId) + "\n" +
                    if (group.accepted) messages.text("vpn.groupMembers", group.members.sorted().joinToString(", ")) +
                        if (group.invited.isEmpty()) "" else "\n" + messages.text("vpn.groupPending", group.invited.sorted().joinToString(", "))
                    else ""
            })
        renderChat()
        refreshEnabled()
    }

    fun clearGroups() {
        lastGroups = null
        shownGroupIds = emptyList()
        acceptedGroupIds = emptySet()
        ownId = ""
        latestChat = null
        lastChatError = ""
        chatStatus.text = " "
        groupSelector.removeAllItems()
        groupId.text = ""
        groupsText.updateText(messages.text("vpn.groupsEmpty"))
        renderChat()
        refreshEnabled()
    }

    fun showChat(snapshot: NetworkChatSnapshot) {
        latestChat = snapshot
        if (snapshot.error != lastChatError) {
            lastChatError = snapshot.error
            chatStatus.text = snapshot.error.ifBlank { " " }
        }
        renderChat()
    }

    fun chatSent(delivered: Int, online: Int) {
        chatInput.text = ""
        chatStatus.text = messages.text("vpn.chatDelivered", delivered.toString(), online.toString())
    }

    fun chatFailed(message: String) { chatStatus.text = message }

    private fun renderChat() {
        val selected = shownGroupIds.getOrNull(groupSelector.selectedIndex)
        val text = if (selected == null) messages.text("vpn.chatSelectGroup")
        else if (selected !in acceptedGroupIds) messages.text("vpn.chatAcceptFirst") else {
            val entries = latestChat?.messages.orEmpty().filter { it.groupId == selected }
            if (entries.isEmpty()) messages.text("vpn.chatEmpty") else entries.joinToString("\n") { message ->
                val sender = if (message.senderId == ownId) messages.text("vpn.chatYou") else message.senderId.take(12)
                "$sender: ${message.text}"
            }
        }
        chatHistory.updateText(text)
    }

    private fun JTextArea.updateText(value: String) {
        if (text != value) text = value
    }

    fun showSettings(settings: NetworkSettings) {
        useDefault.isSelected = settings.useDefaultServer
        address.text = settings.customServer
        helper.text = settings.helperExecutable
        hostname.text = settings.hostname
        keyFile.text = settings.authKeyFile
        coordinator.text = settings.coordinatorUrl
        caFile.text = settings.tlsCaFile
        prefix.text = settings.ipv4Prefix
        autoConnect.isSelected = settings.autoConnect
        refreshEnabled()
    }

    fun editedSettings(current: NetworkSettings): NetworkSettings = current.copy(helperExecutable = helper.text.trim(),
        hostname = hostname.text.trim(), authKeyFile = keyFile.text.trim(), tlsCaFile = caFile.text.trim(),
        ipv4Prefix = prefix.text.trim(), autoConnect = autoConnect.isSelected,
        coordinatorUrl = coordinator.text.trim())

    fun render(snapshot: NetworkSnapshot) {
        latest = snapshot
        stateLabel.text = messages.text("vpn.state.${snapshot.state.lowercase()}")
        stateLabel.foreground = if (snapshot.state == "READY") C.green else C.muted
        details.text = when {
            snapshot.ipv4.isNotBlank() -> messages.text("vpn.addressAndPeers", snapshot.ipv4, snapshot.peerCount.toString())
            snapshot.settings.selectedServer.isNotBlank() -> snapshot.settings.selectedServer
            else -> messages.text("vpn.defaultUnavailable")
        }
        errorLabel.updateText(listOf(snapshot.error, snapshot.lanDiscoveryError.takeIf(String::isNotBlank)?.let {
            messages.text("vpn.lanDiscoveryError", it)
        }.orEmpty()).filter(String::isNotBlank).joinToString("\n"))
        val routes = if (snapshot.state == "READY") {
            val identities = if (snapshot.peerIdentities.isEmpty()) "" else {
                messages.text("vpn.peerAddresses") + "\n" +
                    snapshot.peerIdentities.take(8).joinToString("\n") { peer ->
                        "${peer.id} → ${peer.ipv4}" + when (peer.online) {
                            true -> " (${messages.text("vpn.peerOnline")})"
                            false -> " (${messages.text("vpn.peerOffline")})"
                            null -> ""
                        }
                    } + "\n"
            }
            identities + if (snapshot.routes.isEmpty()) messages.text("vpn.noObservedRoutes") else {
                val shown = snapshot.routes.take(8).joinToString("\n") { route ->
                    messages.text("vpn.routeLine", route.ipv4, messages.text("vpn.route.${route.route.lowercase()}"))
                }
                val more = snapshot.routes.size - 8
                messages.text("vpn.routesTitle") + "\n" + shown +
                    if (more > 0) "\n" + messages.text("vpn.moreRoutes", more.toString()) else ""
            }
        } else " "
        routeResults.updateText(routes)
        probeResult.updateText(snapshot.lastProbe?.let { result ->
            when (result.state) {
                "CHECKING" -> messages.text("vpn.probeChecking", result.peer)
                "REACHABLE" -> messages.text("vpn.probeReachable", result.peer)
                else -> messages.text("vpn.probeFailed", result.peer, result.message)
            }
        } ?: " ")
        refreshEnabled()
    }

    fun showError(message: String) { errorLabel.updateText(message) }
    fun setBusy(value: Boolean) { busy = value; refreshEnabled() }

    private fun refreshEnabled() {
        val idle = !busy && latest?.active != true
        settingButtons.forEach { it.isEnabled = idle }
        listOf(helper, hostname, keyFile, coordinator, caFile, prefix).forEach { it.isEnabled = idle }
        useDefault.isEnabled = idle; autoConnect.isEnabled = idle
        address.isEnabled = idle && !useDefault.isSelected
        connectButton.isEnabled = idle && latest?.settings?.selectedServer?.isNotBlank() == true
        disconnectButton.isEnabled = !busy && latest?.active == true && latest?.state != "DISCONNECTING"
        probePeer.isEnabled = !busy && latest?.state == "READY"
        probeButton.isEnabled = probePeer.isEnabled
        val groupsAvailable = !busy && latest?.settings?.coordinatorUrl?.isNotBlank() == true
        groupButtons.forEach { it.isEnabled = groupsAvailable }
        listOf(groupName, groupId, memberId).forEach { it.isEnabled = groupsAvailable }
        groupSelector.isEnabled = groupsAvailable
        chatInput.isEnabled = groupsAvailable && shownGroupIds.getOrNull(groupSelector.selectedIndex) in acceptedGroupIds
        chatSendButton.isEnabled = chatInput.isEnabled
    }
}
