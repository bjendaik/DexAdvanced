package dev.dexweb;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Locale;

record NetworkChoice(Inet4Address address, int prefix, String device, boolean tailnet) {
    static final int PORT = 8080;
    static final Comparator<NetworkChoice> DEFAULT_ORDER = Comparator.comparing(NetworkChoice::tailnet)
            .thenComparing(choice -> !choice.isWlan())
            .thenComparing(choice -> choice.address().getHostAddress());

    static ArrayList<NetworkChoice> available() throws SocketException {
        ArrayList<NetworkChoice> result = new ArrayList<>();
        var interfaces = NetworkInterface.getNetworkInterfaces();
        while (interfaces.hasMoreElements()) {
            NetworkInterface network = interfaces.nextElement();
            if (!network.isUp() || network.isLoopback()) continue;
            String name = network.getName().toLowerCase(Locale.ROOT);
            for (var item : network.getInterfaceAddresses()) {
                if (!(item.getAddress() instanceof Inet4Address ipv4)) continue;
                boolean tailnet = sharedRange(ipv4) && (name.startsWith("tun") || name.contains("tailscale"));
                if (tailnet || (ipv4.isSiteLocalAddress() && item.getNetworkPrefixLength() >= 8)) {
                    result.add(new NetworkChoice(ipv4, item.getNetworkPrefixLength(), network.getName(), tailnet));
                }
            }
        }
        result.sort(DEFAULT_ORDER);
        return result;
    }

    String authority() { return address.getHostAddress() + ":" + PORT; }
    String url() { return "http://" + authority() + "/"; }

    private boolean isWlan() { return device.toLowerCase(Locale.ROOT).startsWith("wlan"); }

    boolean accepts(InetAddress peer) {
        if (!(peer instanceof Inet4Address ipv4)) return false;
        if (tailnet) return sharedRange(ipv4);
        if (!peer.isSiteLocalAddress()) return false;
        int mask = -1 << (32 - prefix);
        return (integer(address) & mask) == (integer(ipv4) & mask);
    }

    private static boolean sharedRange(Inet4Address address) {
        return (integer(address) & 0xffc00000) == 0x64400000;
    }

    private static int integer(Inet4Address address) {
        return java.nio.ByteBuffer.wrap(address.getAddress()).getInt();
    }

    @Override public String toString() { return url() + " · " + (tailnet ? "VPN 100.64/10" : device); }
}
