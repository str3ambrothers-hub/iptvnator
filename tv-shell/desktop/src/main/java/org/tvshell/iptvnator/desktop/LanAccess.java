package org.tvshell.iptvnator.desktop;

import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The "other devices on my network" switch. Off unless {@code lan.txt} in the data folder says
 * {@code on}. When on, the server listens on every address, so this class decides who may talk to
 * it: the PC itself, and devices whose address is on a home network (192.168.x.x, 10.x.x.x,
 * 172.16-31.x.x, link-local). Anything else (a public address reaching a forwarded port) is refused.
 */
final class LanAccess {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private LanAccess() {
    }

    private static File file(File dataDir) {
        return new File(dataDir, "lan.txt");
    }

    static boolean enabled(File dataDir) {
        try {
            File f = file(dataDir);
            return f.isFile() && "on".equals(new String(Files.readAllBytes(f.toPath()), UTF8).trim());
        } catch (IOException e) {
            return false;
        }
    }

    static boolean set(File dataDir, boolean on) {
        try {
            Files.write(file(dataDir).toPath(), (on ? "on" : "off").getBytes(UTF8));
            return true;
        } catch (IOException e) {
            DesktopMain.log("could not save the network switch: " + e);
            return false;
        }
    }

    static boolean isThisPc(String remote) {
        InetAddress a = parse(remote);
        return a != null && a.isLoopbackAddress();
    }

    static boolean isHomeNetwork(String remote) {
        InetAddress a = parse(remote);
        return a != null && (a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress());
    }

    private static InetAddress parse(String remote) {
        if (remote == null) return null;
        String text = remote.trim();
        int pct = text.indexOf('%');
        if (pct >= 0) text = text.substring(0, pct);
        if (text.startsWith("/")) text = text.substring(1);
        // Only literal addresses: never resolve a name.
        if (!text.matches("[0-9a-fA-F:.]+")) return null;
        try {
            return InetAddress.getByName(text);
        } catch (IOException e) {
            return null;
        }
    }

    /** The PC's own home-network addresses, the ones a TV would type. */
    static List<String> homeAddresses() {
        List<String> out = new ArrayList<String>();
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) continue;
                for (InetAddress a : Collections.list(nic.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) out.add(a.getHostAddress());
                }
            }
        } catch (IOException e) {
            // none to show
        }
        return out;
    }
}
