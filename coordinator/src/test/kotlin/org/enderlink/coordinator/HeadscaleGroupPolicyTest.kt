package org.enderlink.coordinator

import org.enderlink.network.iroh.IrohProfile
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HeadscaleGroupPolicyTest {
    @TempDir lateinit var root: Path

    private fun id(name: String): String = IrohProfile.open(root.resolve(name)).use { it.id }

    @Test
    fun `only accepted overlapping groups create additive ACLs and revocation removes the last route`() {
        val a = id("A"); val b = id("B"); val c = id("C")
        GroupDirectory(root.resolve("groups.dat")).use { groups ->
            val first = groups.create(a, "One")
            groups.invite(a, first.id, b)
            assertTrue(HeadscaleGroupPolicy.render(groups.snapshot()).contains("el-policy-deny-sentinel@"))
            groups.accept(b, first.id)
            val second = groups.create(b, "Two")
            groups.invite(b, second.id, a)
            groups.invite(b, second.id, c)
            groups.accept(a, second.id)
            groups.accept(c, second.id)
            val policy = HeadscaleGroupPolicy.render(groups.snapshot())
            val userA = HeadscaleGroupPolicy.username(a)
            val userB = HeadscaleGroupPolicy.username(b)
            val userC = HeadscaleGroupPolicy.username(c)
            assertTrue(policy.contains("\"$userA@\""))
            assertTrue(policy.contains("\"$userB@:*\""))
            assertTrue(policy.contains("\"$userC@:*\""))
            assertEquals(3, "\\\"action\\\"".toRegex().findAll(policy).count())

            groups.revoke(a, first.id, b)
            assertEquals(2, "\\\"action\\\"".toRegex().findAll(HeadscaleGroupPolicy.render(groups.snapshot())).count())
            groups.revoke(b, second.id, a)
            val revoked = HeadscaleGroupPolicy.render(groups.snapshot())
            assertFalse(revoked.contains(userA))
            assertTrue(revoked.contains(userB))
            assertTrue(revoked.contains(userC))

            val file = root.resolve("policy.hujson")
            HeadscaleGroupPolicy.write(file, groups.snapshot())
            assertEquals(revoked, Files.readString(file))
        }
    }
}
