package org.enderlink.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Local test child: no privileges, account, public server or system adapter. */
public final class FakeNetworkHelper {
    public static void main(String[] args) throws Exception {
        Path control = Path.of(args[0]);
        String mode = args[1];
        if (mode.equals("invalid")) {
            Files.writeString(control.resolve("event.json"), "x".repeat(9000));
        } else if (!mode.equals("slow")) {
            emit(control, "{\"version\":1,\"event\":\"ready\",\"ipv4\":\"100.120.0.10\",\"peer_count\":1}");
        }
        if (mode.startsWith("routes:") || mode.equals("invalid-routes") || mode.equals("invalid-identity")) {
            Thread.sleep(350);
            String route = mode.equals("invalid-routes") ? "UNSUPPORTED" : "DIRECT";
            String id = mode.startsWith("routes:") ? mode.substring("routes:".length()) : "invalid";
            emit(control, "{\"version\":1,\"event\":\"status\",\"ipv4\":\"100.120.0.10\",\"peer_count\":1,\"routes\":[{\"ipv4\":\"100.120.0.2\",\"route\":\"" + route + "\"}],\"peer_identities\":[{\"id\":\"" + id + "\",\"ipv4\":\"100.120.0.2\",\"online\":true}]}");
        }
        if (mode.equals("crash")) {
            Thread.sleep(600);
            System.exit(17);
        }
        if (mode.equals("hang-stop")) {
            while (!Files.exists(control.resolve("release"))) Thread.sleep(25);
        } else {
            while (!Files.exists(control.resolve("stop")) &&
                   System.currentTimeMillis() - Files.getLastModifiedTime(control.resolve("lease")).toMillis() < 20000) {
                Thread.sleep(25);
            }
        }
        Files.writeString(control.resolve("cleanup-complete"), "yes");
        emit(control, "{\"version\":1,\"event\":\"stopped\"}");
    }

    private static void emit(Path directory, String value) throws Exception {
        Path temporary = Files.createTempFile(directory, "event-", ".tmp");
        Files.writeString(temporary, value);
        Files.move(temporary, directory.resolve("event.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
