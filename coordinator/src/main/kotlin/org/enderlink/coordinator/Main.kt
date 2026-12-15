package org.enderlink.coordinator

import java.nio.file.Path
import org.enderlink.network.groups.NavigatorConfiguration

/** Run behind an HTTPS reverse proxy; the service itself listens on loopback only. */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "policy-export") {
        require(args.size == 3) { "Использование: coordinator policy-export <groups.dat> <policy.hujson>" }
        GroupDirectory(Path.of(args[1])).use { groups ->
            HeadscaleGroupPolicy.write(Path.of(args[2]), groups.snapshot())
        }
        println("Политика групп записана в ${Path.of(args[2]).toAbsolutePath().normalize()}")
        return
    }
    require(args.isEmpty()) { "Неизвестная команда. Использование: coordinator [policy-export <groups.dat> <policy.hujson>]" }
    val port = System.getenv("ENDERLINK_COORDINATOR_PORT")?.toIntOrNull() ?: 28770
    require(port in 1..65535) { "Некорректный ENDERLINK_COORDINATOR_PORT" }
    val groupsPath = System.getenv("ENDERLINK_COORDINATOR_GROUPS_FILE")?.let(Path::of)
        ?: Path.of(System.getProperty("user.home"), ".enderlink", "coordinator", "groups.dat")
    val headscaleBinary = System.getenv("ENDERLINK_HEADSCALE_BINARY")
    val headscaleConfig = System.getenv("ENDERLINK_HEADSCALE_CONFIG")
    require((headscaleBinary == null) == (headscaleConfig == null)) {
        "Для применения ACL задайте одновременно ENDERLINK_HEADSCALE_BINARY и ENDERLINK_HEADSCALE_CONFIG"
    }
    val policyPublisher = if (headscaleBinary != null && headscaleConfig != null)
        HeadscaleCliPolicyPublisher(headscaleBinary, Path.of(headscaleConfig)) else null
    val enrollmentProvider = if (headscaleBinary != null && headscaleConfig != null)
        HeadscaleCliEnrollmentProvider(headscaleBinary, Path.of(headscaleConfig)) else null
    val configuration = System.getenv("ENDERLINK_NETWORK_CONTROL_URL")?.let { address ->
        require(policyPublisher != null) { "Навигатор требует действующую публикацию ACL и регистрацию Headscale" }
        NavigatorConfiguration(address, System.getenv("ENDERLINK_NETWORK_IPV4_PREFIX") ?: "100.120.0.0/24")
    }
    CoordinatorService.open(port = port, groupsPath = groupsPath, policyPublisher = policyPublisher,
        enrollmentProvider = enrollmentProvider, configuration = configuration).use { service ->
        service.start()
        println("EnderLink coordinator listening on 127.0.0.1:${service.port}")
        Thread.currentThread().join()
    }
}
