package org.enderlink.desktop.ui.screens

import org.enderlink.agent.network.NetworkPeerIdentity
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals

class SendScreenTest {
    @Test
    fun `choosing a visible peer fills the transfer host and disappearing peer keeps the address`() = SwingUtilities.invokeAndWait {
        val screen = SendScreen({}, {}, {})
        assertEquals(1, screen.peerSelector.itemCount)
        val first = NetworkPeerIdentity("first-id", "100.120.0.2")
        val second = NetworkPeerIdentity("second-id", "100.120.0.3")
        screen.showPeers(listOf(first, second))
        screen.peerSelector.selectedIndex = 2
        assertEquals(second.ipv4, screen.sendHost.text)
        assertEquals(second.id, screen.selectedPeerId())
        screen.showPeers(emptyList())
        assertEquals(second.ipv4, screen.sendHost.text)
        screen.sendHost.text = "192.168.1.10"
        assertEquals(null, screen.selectedPeerId())
        screen.showPeers(listOf(first))
        assertEquals("192.168.1.10", screen.sendHost.text)
        assertEquals(0, screen.peerSelector.selectedIndex)
    }
}
