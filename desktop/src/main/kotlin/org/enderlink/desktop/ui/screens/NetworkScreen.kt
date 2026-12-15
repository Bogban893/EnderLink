package org.enderlink.desktop.ui.screens

import org.enderlink.agent.network.NetworkSettings
import org.enderlink.agent.network.NetworkSnapshot
import org.enderlink.agent.network.NetworkGroupsSnapshot
import org.enderlink.agent.network.WorldOperationSnapshot
import org.enderlink.network.groups.GroupView
import org.enderlink.desktop.i18n.messages
import org.enderlink.desktop.ui.components.*
import java.awt.Component
import java.awt.Dimension
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.DefaultCaret
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeCellRenderer
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

internal class NetworkScreen(
    onSelectServer: () -> Unit,
    onResetServer: () -> Unit,
    onSave: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onProbe: () -> Unit,
    onImport: () -> Unit,
    onChooseFile: (JTextField) -> Unit,
    private val onGroups: (String) -> Unit = {},
    onWorldAction: (String, String) -> Unit = { _, _ -> },
    private val copyText: (String) -> Unit = { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(it), null) },
) {
    val navigator = field().apply { toolTipText = messages.text("vpn.navigatorHint") }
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
    val routeResults = textArea(0)
    val errorLabel = textArea(0).apply { foreground = C.red; isVisible = false }
    val probePeer = field()
    val probeButton = BlockButton(messages.text("vpn.probe")).apply { addActionListener { onProbe() } }
    val probeResult = textArea(0)
    val connectButton = BlockButton(messages.text("vpn.connect"), true).apply { addActionListener { onConnect() } }
    val disconnectButton = BlockButton(messages.text("vpn.disconnect")).apply { addActionListener { onDisconnect() } }
    private val settingButtons = mutableListOf<JButton>()
    private val groupButtons = mutableListOf<JButton>()
    private val groupRoot = DefaultMutableTreeNode()
    private val groupModel = DefaultTreeModel(groupRoot)
    val networks = JTree(groupModel).apply {
        isRootVisible = false; showsRootHandles = true; visibleRowCount = 4; rowHeight = UiScale.px(30)
        background = C.input; foreground = C.text; font = font(13); scrollsOnExpand = false
        selectionModel.selectionMode = javax.swing.tree.TreeSelectionModel.SINGLE_TREE_SELECTION
        cellRenderer = object : DefaultTreeCellRenderer() {
            override fun getTreeCellRendererComponent(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean,
                                                       leaf: Boolean, row: Int, focused: Boolean): Component {
                super.getTreeCellRendererComponent(tree, value, selected, expanded, leaf, row, focused)
                backgroundSelectionColor = C.greenDark; backgroundNonSelectionColor = C.input
                textSelectionColor = C.text; textNonSelectionColor = C.text
                foreground = C.text; background = if (selected) C.greenDark else C.input
                putClientProperty("html.disable", true)
                icon = null
                text = when (val item = (value as? DefaultMutableTreeNode)?.userObject) {
                    is GroupView -> item.name + if (item.accepted) " (${item.members.size})" else " · " + messages.text("vpn.groupInvited")
                    is Member -> (if (item.id == lastGroups?.ownId) messages.text("vpn.thisComputer") else item.id.take(12) + "…") +
                        " · " + item.ip.ifBlank { messages.text("vpn.peerNoAddress") } + " · " +
                        messages.text(when (item.online) { true -> "vpn.peerOnline"; false -> "vpn.peerOffline"; null -> "vpn.peerUnknown" })
                    else -> ""
                }
                return this
            }
        }
    }
    private val emptyNetworks = label(messages.text("vpn.groupsEmpty"), 13, C.muted)
    private val selectedId = label(" ", 12, C.muted)
    private val copyId = BlockButton(messages.text("vpn.copyNetworkId")).apply {
        addActionListener { selectedGroup()?.let { copyText(it.id) } }
    }
    private val actionsButton = BlockButton(messages.text("vpn.networkActions")).apply {
        addActionListener { groupActions().show(this, 0, height) }
    }
    private var lastGroups: NetworkGroupsSnapshot? = null
    private data class Member(val id: String, val ip: String, val online: Boolean?)
    private var treeState = emptyList<Pair<GroupView, List<Member>>>()
    private var latest: NetworkSnapshot? = null
    private var busy = true
    private var latestWorld: WorldOperationSnapshot? = null
    private val worldStatus = textArea(4)
    private val worldApprove = BlockButton(messages.text("vpn.worldApprove"), true).apply {
        addActionListener { latestWorld?.operationId?.let { onWorldAction("approve", it) } }
    }
    private val worldReject = BlockButton(messages.text("vpn.worldReject")).apply {
        addActionListener { latestWorld?.operationId?.let { onWorldAction("reject", it) } }
    }
    private val worldCancel = BlockButton(messages.text("vpn.worldCancel")).apply {
        addActionListener { latestWorld?.operationId?.let { onWorldAction("cancel", it) } }
    }
    val worldPanel = Surface().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        add(label(messages.text("vpn.worldSection"), 11, C.green, true)); add(gap(8))
        add(JScrollPane(worldStatus).apply { alignmentX = 0f })
        add(gap(8)); add(horizontal(worldApprove, worldReject, worldCancel))
        isVisible = false
    }
    val advancedPanel = stack().apply {
        add(label(messages.text("vpn.setupHint"), 12, C.muted)); add(gap(12))
        add(button("vpn.importConfig", onImport)); add(gap(12))
        add(autoConnect); add(gap(12))
        for ((key, input) in listOf("vpn.hostname" to hostname, "vpn.helper" to helper,
            "vpn.caFile" to caFile, "vpn.coordinator" to coordinator, "vpn.keyFile" to keyFile, "vpn.prefix" to prefix)) {
            add(label(messages.text(key), 13, C.text, true)); add(gap(6))
            if (input in listOf(helper, keyFile, caFile)) add(horizontal(input, button("action.select") { onChooseFile(input) }))
            else add(input)
            add(gap(12))
        }
        add(button("vpn.save", onSave)); add(gap(20))
        add(label(messages.text("vpn.legacyServer"), 13, C.text, true)); add(gap(8))
        add(useDefault); add(gap(8)); add(address); add(gap(8))
        add(horizontal(button("vpn.applyServer", onSelectServer), button("vpn.resetServer", onResetServer)))
    }
    val diagnosticsPanel = stack().apply {
        add(label(messages.text("vpn.backgroundHint"), 12, C.muted)); add(gap(12))
        add(routeResults); add(gap(16))
        add(label(messages.text("vpn.probePeer"), 13, C.text, true)); add(gap(6))
        add(horizontal(probePeer, probeButton)); add(gap(8)); add(probeResult)
    }
    private val worldSection = stack().apply { add(worldPanel); add(gap(14)); isVisible = false }
    private val settingsMenuButton = BlockButton("⚙").apply {
        preferredSize = Dimension(44, 43); maximumSize = preferredSize
        border = javax.swing.border.EmptyBorder(10, 8, 12, 8)
        toolTipText = messages.text("vpn.advanced")
        accessibleContext.accessibleName = messages.text("vpn.advanced")
        addActionListener {
            JPopupMenu().apply {
                for ((content, title) in listOf(advancedPanel to "vpn.advanced", diagnosticsPanel to "vpn.diagnostics"))
                    add(JMenuItem(messages.text(title)).apply { addActionListener { showDialog(content, title) } })
            }.show(this, 0, height)
        }
    }
    val panel: JPanel = page(messages.text("vpn.title"), messages.text("vpn.description")).apply {
        add(Surface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(horizontal(stateLabel, details, connectButton, disconnectButton, settingsMenuButton))
            add(gap(12)); add(label(messages.text("vpn.navigator"), 13, C.text, true)); add(gap(6)); add(navigator)
            add(gap(6)); add(label(messages.text("vpn.navigatorHint"), 12, C.muted)); add(gap(8)); add(errorLabel)
        }); add(gap(14))
        add(worldSection)
        add(Surface().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(horizontal(groupButton("vpn.groupsCreate", "create"), groupButton("vpn.groupsJoin", "join"),
                groupButton("vpn.groupsRefresh", "list")))
            add(gap(12)); add(emptyNetworks)
            add(JScrollPane(networks).apply { alignmentX = 0f; preferredSize = Dimension(540, UiScale.px(135)) })
            add(gap(8)); add(selectedId); add(gap(8)); add(horizontal(copyId, actionsButton))
        })
        useDefault.addActionListener { refreshEnabled() }
        navigator.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(event: DocumentEvent) = refreshEnabled()
            override fun removeUpdate(event: DocumentEvent) = refreshEnabled()
            override fun changedUpdate(event: DocumentEvent) = refreshEnabled()
        })
        networks.addTreeSelectionListener { refreshEnabled() }
    }

    init { refreshEnabled() }

    private fun textArea(rows: Int) = JTextArea(rows, 45).apply {
        isEditable = false; lineWrap = true; wrapStyleWord = true; font = font(13)
        background = C.panel; foreground = C.muted; alignmentX = 0f
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
    }

    private fun showDialog(content: JPanel, titleKey: String) {
        JOptionPane.showMessageDialog(panel, scroll(content).apply { preferredSize = Dimension(640, 430) },
            messages.text(titleKey), JOptionPane.PLAIN_MESSAGE)
    }

    private fun button(key: String, action: () -> Unit) = BlockButton(messages.text(key)).apply {
        settingButtons += this; addActionListener { action() }
    }

    private fun groupButton(key: String, action: String) = BlockButton(messages.text(key)).apply {
        groupButtons += this; addActionListener { onGroups(action) }
    }

    fun selectedGroup(): GroupView? {
        val node = networks.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return null
        return node.userObject as? GroupView ?: (node.parent as? DefaultMutableTreeNode)?.userObject as? GroupView
    }

    private fun selectedMember(): Member? = (networks.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? Member
    fun selectedMemberId(): String = selectedMember()?.id.orEmpty()

    fun groupIds(): Set<String> = lastGroups?.result?.groups.orEmpty().map { it.id }.toSet()

    fun groupActions(): JPopupMenu = JPopupMenu().apply {
        val group = selectedGroup() ?: return@apply
        val selectedMember = selectedMemberId()
        selectedMember()?.let { member ->
            if (member.ip.isNotBlank()) add(JMenuItem(messages.text("vpn.copyPeerIp")).apply {
                addActionListener { copyText(member.ip) }
            })
            add(JMenuItem(messages.text("vpn.copyMemberId")).apply { addActionListener { copyText(member.id) } })
            addSeparator()
        }
        val owner = group.ownerId == lastGroups?.ownId
        val actions = when {
            !group.accepted -> listOf("accept" to "vpn.groupsAccept", "leave" to "vpn.declineInvitation")
            owner -> buildList {
                add("invite" to "vpn.groupsInvite")
                if (selectedMemberId().isNotBlank() && selectedMemberId() != lastGroups?.ownId) add("revoke" to "vpn.groupsRevoke")
                add("delete" to "vpn.groupsDelete")
            }
            else -> listOf("leave" to "vpn.groupsLeave")
        }
        for ((action, key) in actions) add(JMenuItem(messages.text(key)).apply {
            isEnabled = !busy
            addActionListener {
                if (selectedGroup()?.id == group.id && selectedMemberId() == selectedMember) onGroups(action)
            }
        })
    }

    fun showGroups(snapshot: NetworkGroupsSnapshot, preferredGroup: String? = null) {
        lastGroups = snapshot
        rebuildNetworks(preferredGroup)
        refreshEnabled()
    }

    fun clearGroups() {
        lastGroups = null
        rebuildNetworks()
        refreshEnabled()
    }

    private fun rebuildNetworks(preferredGroup: String? = null) {
        val ownId = lastGroups?.ownId
        val newState = lastGroups?.result?.groups.orEmpty().map { group ->
            group to group.members.sorted().flatMap { id ->
                val peers = latest?.peerIdentities.orEmpty().filter { it.id == id }
                when {
                    id == ownId -> listOf(Member(id, latest?.ipv4.orEmpty(), latest?.state == "READY"))
                    latest?.state != "READY" || peers.isEmpty() -> listOf(Member(id, "", null))
                    else -> peers.map { peer -> Member(id, peer.ipv4, peer.online) }
                }
            }
        }
        if (newState == treeState && preferredGroup == null) return
        val selected = preferredGroup ?: selectedGroup()?.id
        val member = if (preferredGroup == null) selectedMember() else null
        val expanded = (0 until groupRoot.childCount).mapNotNull { index ->
            val node = groupRoot.getChildAt(index) as DefaultMutableTreeNode
            if (networks.isExpanded(TreePath(node.path))) (node.userObject as GroupView).id else null
        }.toSet()
        val previousIds = treeState.map { it.first.id }.toSet()
        treeState = newState
        groupRoot.removeAllChildren()
        var selection: DefaultMutableTreeNode? = null
        for ((group, members) in newState) {
            val node = DefaultMutableTreeNode(group)
            groupRoot.add(node)
            if (group.id == selected) selection = node
            for (peer in members) {
                val child = DefaultMutableTreeNode(peer)
                node.add(child)
                if (group.id == selected && peer.id == member?.id && peer.ip == member.ip) selection = child
            }
        }
        groupModel.reload()
        for (index in 0 until groupRoot.childCount) {
            val node = groupRoot.getChildAt(index) as DefaultMutableTreeNode
            val id = (node.userObject as GroupView).id
            if (id in expanded || id !in previousIds) networks.expandPath(TreePath(node.path))
        }
        val target = selection ?: groupRoot.children().asSequence().firstOrNull() as? DefaultMutableTreeNode
        networks.selectionPath = target?.let { TreePath(it.path) }
        emptyNetworks.isVisible = newState.isEmpty()
        selectedId.text = selectedGroup()?.let { messages.text("vpn.selectedNetworkId", it.id) } ?: " "
    }

    private fun JTextArea.updateText(value: String) { if (text != value) text = value }

    fun showSettings(settings: NetworkSettings) {
        navigator.text = settings.coordinatorUrl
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
        ipv4Prefix = prefix.text.trim(), autoConnect = autoConnect.isSelected, coordinatorUrl = coordinator.text.trim())

    fun showWorldOperation(snapshot: WorldOperationSnapshot) {
        latestWorld = snapshot
        worldPanel.isVisible = snapshot.state != "IDLE"
        worldSection.isVisible = worldPanel.isVisible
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

    fun render(snapshot: NetworkSnapshot) {
        latest = snapshot
        stateLabel.text = messages.text("vpn.state.${snapshot.state.lowercase()}")
        stateLabel.foreground = if (snapshot.state == "READY") C.green else C.muted
        details.text = when {
            snapshot.ipv4.isNotBlank() -> messages.text("vpn.virtualIp", snapshot.ipv4)
            snapshot.settings.selectedServer.isNotBlank() -> messages.text("vpn.chooseNetworkHint")
            else -> messages.text("vpn.defaultUnavailable")
        }
        details.isVisible = snapshot.ipv4.isNotBlank()
        showError(listOf(snapshot.error, snapshot.lanDiscoveryError.takeIf(String::isNotBlank)?.let {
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
        rebuildNetworks()
        refreshEnabled()
    }

    fun showError(message: String) {
        errorLabel.updateText(message)
        errorLabel.isVisible = message.isNotBlank()
    }

    fun setBusy(value: Boolean) { busy = value; refreshEnabled() }

    private fun refreshEnabled() {
        val idle = !busy && latest?.active != true
        settingButtons.forEach { it.isEnabled = idle }
        listOf(helper, hostname, keyFile, coordinator, caFile, prefix).forEach { it.isEnabled = idle }
        useDefault.isEnabled = idle; autoConnect.isEnabled = idle
        address.isEnabled = idle && !useDefault.isSelected
        navigator.isEnabled = idle
        connectButton.isVisible = latest?.active != true
        disconnectButton.isVisible = latest?.active == true
        connectButton.isEnabled = idle && (navigator.text.isNotBlank() || latest?.settings?.selectedServer?.isNotBlank() == true)
        disconnectButton.isEnabled = !busy && latest?.active == true && latest?.state != "DISCONNECTING"
        probePeer.isEnabled = !busy && latest?.state == "READY"
        probeButton.isEnabled = probePeer.isEnabled
        val groupsAvailable = !busy && (navigator.text.isNotBlank() || latest?.settings?.coordinatorUrl?.isNotBlank() == true)
        groupButtons.forEach { it.isEnabled = groupsAvailable }
        networks.isEnabled = !busy
        copyId.isEnabled = selectedGroup() != null
        actionsButton.isEnabled = groupsAvailable && selectedGroup() != null
        selectedId.text = selectedGroup()?.let { messages.text("vpn.selectedNetworkId", it.id) } ?: " "
    }
}
