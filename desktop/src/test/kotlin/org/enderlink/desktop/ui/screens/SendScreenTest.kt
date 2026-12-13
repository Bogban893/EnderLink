package org.enderlink.desktop.ui.screens

import org.enderlink.agent.network.NetworkPeerIdentity
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SendScreenTest {
    @Test
    fun `network mode fills the peer address and never falls back when the peer disappears`() = SwingUtilities.invokeAndWait {
        val screen = SendScreen({}, {}, {})
        screen.showNetworkReady(true)
        assertTrue(screen.virtualNetwork.isSelected)
        assertFalse(screen.sendHost.isEnabled)
        assertEquals(1, screen.peerSelector.itemCount)
        val first = NetworkPeerIdentity("first-id", "100.120.0.2")
        val second = NetworkPeerIdentity("second-id", "100.120.0.3")
        screen.showPeers(listOf(first, second))
        screen.peerSelector.selectedIndex = 2
        assertEquals(second.ipv4, screen.sendHost.text)
        assertEquals(second.id, screen.selectedPeerId())
        screen.showPeers(emptyList())
        assertEquals(second.ipv4, screen.sendHost.text)
        assertEquals(null, screen.selectedPeerId())
        assertTrue(screen.virtualNetwork.isSelected)
        screen.showNetworkReady(false)
        assertTrue(screen.virtualNetwork.isSelected)
        assertFalse(screen.isNetworkReady())
        screen.sendHost.text = "192.168.1.10"
        assertEquals(null, screen.selectedPeerId())
        screen.showPeers(listOf(first))
        assertEquals("192.168.1.10", screen.sendHost.text)
        assertEquals(0, screen.peerSelector.selectedIndex)
        screen.directTcp.doClick()
        assertTrue(screen.sendHost.isEnabled)
        assertEquals("127.0.0.1", screen.sendHost.text)
        assertEquals(null, screen.selectedPeerId())
    }
}
