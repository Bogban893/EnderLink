package org.enderlink.coordinator

import java.nio.file.Path

/** Run behind an HTTPS reverse proxy; the service itself listens on loopback only. */
fun main() {
    val port = System.getenv("ENDERLINK_COORDINATOR_PORT")?.toIntOrNull() ?: 28770
    require(port in 1..65535) { "Некорректный ENDERLINK_COORDINATOR_PORT" }
    val groupsPath = System.getenv("ENDERLINK_COORDINATOR_GROUPS_FILE")?.let(Path::of)
        ?: Path.of(System.getProperty("user.home"), ".enderlink", "coordinator", "groups.dat")
    CoordinatorService.open(port = port, groupsPath = groupsPath).use { service ->
        service.start()
        println("EnderLink coordinator listening on 127.0.0.1:${service.port}")
        Thread.currentThread().join()
    }
}
