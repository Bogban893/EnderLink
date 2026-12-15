package org.enderlink.desktop.ui.screens

import org.enderlink.agent.network.*
import org.enderlink.network.groups.GroupResult
import org.enderlink.network.groups.GroupView
import org.enderlink.desktop.i18n.messages
import org.enderlink.desktop.ui.components.scroll
import java.awt.Component
import java.awt.Container
import java.awt.Point
import javax.swing.*
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
import kotlin.test.*

class NetworkScreenTest {
    private val settings = NetworkSettings(selectedServer = "https://server.example", hostname = "pc",
        coordinatorUrl = "https://navigator.example")
    private val groupId = "00000000-0000-0000-0000-000000000001"
    private val groups = NetworkGroupsSnapshot(settings.coordinatorUrl, "own-id",
        GroupResult(listOf(GroupView(groupId, "Friends", "own-id", true,
            setOf("own-id", "friend-id"), emptySet())), setOf("friend-id")))

    @Test
    fun `main page has one connection field and separates advanced settings and diagnostics`() = SwingUtilities.invokeAndWait {
        val screen = screen()
        screen.showSettings(settings)
        screen.render(network())
        screen.setBusy(false)
        assertEquals(listOf(screen.navigator), screen.panel.descendants().filterIsInstance<JTextField>().toList())
        assertTrue(screen.advancedPanel.descendants().contains(screen.helper))
        assertTrue(screen.diagnosticsPanel.descendants().contains(screen.probePeer))
        assertFalse(screen.panel.descendants().contains(screen.routeResults))
        assertFalse(screen.worldPanel.isVisible)
        assertTrue(screen.connectButton.isVisible)
        assertFalse(screen.disconnectButton.isVisible)
    }

    @Test
    fun `background updates keep the page position selection expansion and navigator draft`() = SwingUtilities.invokeAndWait {
        val screen = screen()
        screen.showSettings(settings)
        val network = network(ready = true).copy(peerIdentities = listOf(NetworkPeerIdentity("friend-id", "100.120.0.2", true)))
        screen.render(network); screen.showGroups(groups); screen.setBusy(false)
        val page = scroll(screen.panel)
        page.setSize(800, 360); page.doLayout()
        page.viewport.viewPosition = Point(0, 250)
        val before = page.viewport.viewPosition.y
        assertTrue(before > 0)
        val node = (screen.networks.model.root as DefaultMutableTreeNode).getChildAt(0) as DefaultMutableTreeNode
        screen.networks.collapsePath(TreePath(node.path))
        val selection = screen.networks.selectionPath
        screen.routeResults.select(0, 5)
        screen.navigator.text = "draft.example"
        screen.render(network.copy(sequence = 2))
        screen.showGroups(groups)
        screen.showWorldOperation(WorldOperationSnapshot(3, "", "IDLE", "", "", 0, 0))
        assertEquals(before, page.viewport.viewPosition.y)
        assertEquals("draft.example", screen.navigator.text)
        assertEquals(selection, screen.networks.selectionPath)
        assertFalse(screen.networks.isExpanded(TreePath(node.path)))
        assertEquals(5, screen.routeResults.selectionEnd)
    }

    @Test
    fun `shared world operation remains reviewable with the compact screen`() = SwingUtilities.invokeAndWait {
        val actions = mutableListOf<String>()
        val screen = NetworkScreen({}, {}, {}, {}, {}, {}, {}, {}, onWorldAction = { action, id -> actions += "$action:$id" })
        val pending = WorldOperationSnapshot(5, "operation-1", "WAITING_APPROVAL", "RECEIVE", "READINESS", 0, 100,
            incoming = IncomingWorld("world-1", "sha256:version", 2, 100), peerId = "sender-id")
        screen.showWorldOperation(pending)
        assertTrue(screen.worldPanel.isVisible)
        screen.panel.click("vpn.worldApprove"); screen.panel.click("vpn.worldReject"); screen.panel.click("vpn.worldCancel")
        assertEquals(listOf("approve:operation-1", "reject:operation-1", "cancel:operation-1"), actions)
        screen.showWorldOperation(pending.copy(state = "RUNNING", phase = "ACTIVATION"))
        assertFalse(screen.panel.descendants().filterIsInstance<JButton>().single { it.text == messages.text("vpn.worldCancel") }.isEnabled)
    }

    @Test
    fun `selected network and member drive copy and owner actions while connected`() = SwingUtilities.invokeAndWait {
        val actions = mutableListOf<String>()
        val copied = mutableListOf<String>()
        val screen = NetworkScreen({}, {}, {}, {}, {}, {}, {}, {}, { actions += it }, copyText = { copied += it })
        screen.showSettings(settings); screen.render(network(ready = true)); screen.showGroups(groups); screen.setBusy(false)
        assertEquals(groupId, screen.selectedGroup()?.id)
        screen.panel.click("vpn.copyNetworkId")
        assertEquals(listOf(groupId), copied)
        screen.panel.click("vpn.groupsCreate"); screen.panel.click("vpn.groupsJoin"); screen.panel.click("vpn.groupsRefresh")
        val group = (screen.networks.model.root as DefaultMutableTreeNode).getChildAt(0) as DefaultMutableTreeNode
        screen.networks.selectionPath = TreePath((group.getChildAt(0) as DefaultMutableTreeNode).path)
        assertEquals("friend-id", screen.selectedMemberId())
        screen.groupActions().click("vpn.groupsRevoke")
        screen.groupActions().click("vpn.groupsInvite")
        assertEquals(listOf("create", "join", "list", "revoke", "invite"), actions)
        assertFalse(screen.navigator.isEnabled)
        screen.setBusy(true)
        screen.panel.click("vpn.groupsRefresh")
        assertEquals(5, actions.size)
        screen.clearGroups()
        assertNull(screen.selectedGroup())
    }

    @Test
    fun `invitations offer acceptance and members cannot delete other owners networks`() = SwingUtilities.invokeAndWait {
        val actions = mutableListOf<String>()
        val screen = NetworkScreen({}, {}, {}, {}, {}, {}, {}, {}, { actions += it })
        screen.showSettings(settings); screen.render(network()); screen.setBusy(false)
        val invitation = groups.result.groups.single().copy(ownerId = "friend-id", accepted = false, members = emptySet())
        screen.showGroups(groups.copy(result = GroupResult(listOf(invitation), emptySet())))
        screen.groupActions().click("vpn.groupsAccept")
        assertEquals(listOf("accept"), actions)
        screen.showGroups(groups.copy(result = GroupResult(listOf(invitation.copy(accepted = true,
            members = setOf("friend-id", "own-id"))), setOf("friend-id"))))
        val menu = screen.groupActions().components.filterIsInstance<JMenuItem>()
        assertEquals(listOf(messages.text("vpn.groupsLeave")), menu.map { it.text })
    }

    @Test
    fun `multiple devices keep their addresses and a peer IP can be copied`() = SwingUtilities.invokeAndWait {
        val copied = mutableListOf<String>()
        val screen = NetworkScreen({}, {}, {}, {}, {}, {}, {}, {}, copyText = { copied += it })
        screen.showSettings(settings)
        val connected = network(ready = true).copy(peerIdentities = listOf(
            NetworkPeerIdentity("friend-id", "100.120.0.2", true), NetworkPeerIdentity("friend-id", "100.120.0.3", false)))
        screen.render(connected); screen.showGroups(groups); screen.setBusy(false)
        val node = (screen.networks.model.root as DefaultMutableTreeNode).getChildAt(0) as DefaultMutableTreeNode
        assertEquals(3, node.childCount)
        val device = node.getChildAt(1) as DefaultMutableTreeNode
        screen.networks.selectionPath = TreePath(device.path)
        screen.groupActions().click("vpn.copyPeerIp")
        assertEquals(listOf("100.120.0.3"), copied)
        screen.render(connected.copy(sequence = 2, peerIdentities = connected.peerIdentities.map { it.copy(online = true) }))
        screen.groupActions().click("vpn.copyPeerIp")
        assertEquals(listOf("100.120.0.3", "100.120.0.3"), copied)
        screen.render(network())
        assertFalse(screen.groupActions().components.filterIsInstance<JMenuItem>().any { it.text == messages.text("vpn.copyPeerIp") })
    }

    @Test
    fun `connection actions and legacy settings follow the shared lifecycle`() = SwingUtilities.invokeAndWait {
        val calls = mutableListOf<String>()
        val screen = NetworkScreen({ calls += "server" }, { calls += "reset" }, { calls += "save" },
            { calls += "connect" }, { calls += "disconnect" }, { calls += "probe" }, { calls += "import" }, {})
        assertFalse(screen.connectButton.isEnabled)
        screen.render(network().copy(settings = NetworkSettings()))
        screen.setBusy(false)
        screen.navigator.text = "navigator.example"
        assertTrue(screen.connectButton.isEnabled)
        screen.showSettings(settings); screen.render(network())
        screen.useDefault.doClick(0)
        assertTrue(screen.address.isEnabled)
        screen.advancedPanel.click("vpn.applyServer"); screen.advancedPanel.click("vpn.resetServer")
        screen.advancedPanel.click("vpn.save"); screen.advancedPanel.click("vpn.importConfig")
        screen.connectButton.doClick(0)
        screen.render(network().copy(state = "CONNECTING", active = true))
        assertFalse(screen.connectButton.isVisible)
        assertTrue(screen.disconnectButton.isVisible)
        assertFalse(screen.helper.isEnabled)
        screen.disconnectButton.doClick(0)
        screen.render(network(ready = true).copy(lastProbe = NetworkProbeSnapshot("100.120.0.2:25571", "REACHABLE"),
            routes = listOf(NetworkPeerRoute("100.120.0.2", "DERP"))))
        assertEquals(messages.text("vpn.state.ready"), screen.stateLabel.text)
        assertContains(screen.details.text, "100.120.0.10")
        assertTrue(screen.probeButton.isEnabled)
        screen.probeButton.doClick(0)
        assertContains(screen.probeResult.text, "TCP")
        assertContains(screen.routeResults.text, "100.120.0.2")
        assertEquals(listOf("server", "reset", "save", "import", "connect", "disconnect", "probe"), calls)
    }

    private fun screen() = NetworkScreen({}, {}, {}, {}, {}, {}, {}, {})
    private fun network(ready: Boolean = false) = NetworkSnapshot(1, if (ready) "READY" else "DISCONNECTED",
        if (ready) "100.120.0.10" else "", 0, "", settings, ready, "instance")
    private fun Container.click(key: String) = descendants().filterIsInstance<AbstractButton>().single { it.text == messages.text(key) }.doClick(0)
    private fun Container.descendants(): Sequence<Component> = components.asSequence().flatMap {
        sequenceOf(it) + if (it is Container) it.descendants() else emptySequence()
    }
}
