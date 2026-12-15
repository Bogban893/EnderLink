package org.enderlink.network.iroh

import computer.iroh.EndpointId
import java.io.IOException

/** Validates the existing permanent EnderLink ID without opening an iroh endpoint or profile. */
fun canonicalEnderLinkId(raw: String): String = try {
    EndpointId.fromString(raw).use { it.toString() }.also {
        if (it != raw) throw IOException("Неканонический ID EnderLink")
    }
} catch (e: Exception) { throw IOException("Некорректный ID EnderLink", e) }
