package org.enderlink.desktop.ui.dialogs

import javax.swing.SwingUtilities
import kotlin.test.*

class NetworkDialogsTest {
    @Test
    fun `creation requires matching passwords and preserves intentional spaces`() = SwingUtilities.invokeAndWait {
        val form = NetworkGroupForm(joining = false)
        form.nameOrId.text = " Friends "
        form.password.text = " secret "
        form.confirmation.text = "secret"
        assertFailsWith<IllegalArgumentException> { form.credentials() }
        form.confirmation.text = " secret "
        val result = form.credentials()
        assertEquals("Friends", result.name)
        assertEquals(" secret ", result.password)
        assertFalse(result.toString().contains(result.password))
        form.clearPassword()
        assertTrue(form.password.password.isEmpty())
        assertTrue(form.confirmation.password.isEmpty())
    }

    @Test
    fun `joining validates ID and password without requiring confirmation`() = SwingUtilities.invokeAndWait {
        val form = NetworkGroupForm(joining = true)
        form.nameOrId.text = "not-a-network-id"
        form.password.text = "secret"
        assertFailsWith<IllegalArgumentException> { form.credentials() }
        form.nameOrId.text = "00000000-0000-0000-0000-000000000001"
        assertEquals(form.nameOrId.text, form.credentials().groupId)
        form.password.text = ""
        assertFailsWith<IllegalArgumentException> { form.credentials() }
        form.password.text = "x".repeat(129)
        assertFailsWith<IllegalArgumentException> { form.credentials() }
    }
}
