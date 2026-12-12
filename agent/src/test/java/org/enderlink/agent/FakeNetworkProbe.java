package org.enderlink.agent;

/** Local probe child; does not open a VPN adapter or connect to a real peer. */
public final class FakeNetworkProbe {
    public static void main(String[] args) throws Exception {
        String peer = args[0];
        if (peer.endsWith(":25573")) Thread.sleep(30000);
        if (peer.endsWith(":25574")) {
            System.out.println("invalid probe response");
            return;
        }
        if (peer.endsWith(":25571")) {
            System.out.println("{\"version\":1,\"event\":\"probe_ok\",\"peer\":\"" + peer + "\",\"tcp\":true,\"udp\":true}");
        } else {
            System.out.println("{\"version\":1,\"event\":\"error\",\"message\":\"TCP connection refused\"}");
            System.exit(1);
        }
    }
}
