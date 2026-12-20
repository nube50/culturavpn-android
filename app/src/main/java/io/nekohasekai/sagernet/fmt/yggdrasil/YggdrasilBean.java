package io.nekohasekai.sagernet.fmt.yggdrasil;

import androidx.annotation.NonNull;

import com.esotericsoftware.kryo.io.ByteBufferInput;
import com.esotericsoftware.kryo.io.ByteBufferOutput;

import org.jetbrains.annotations.NotNull;

import io.nekohasekai.sagernet.fmt.AbstractBean;
import io.nekohasekai.sagernet.fmt.KryoConverters;

public class YggdrasilBean extends AbstractBean {

    public String privateKey;
    public String peers;
    public String dns;
    public String serverAddress2;
    public Integer serverPort2;
    public String runetRules;
    public Boolean enableMulticast;
    public String subscriptionUrl;
    public Integer subscriptionVersion;
    public String forwardedPorts;
    public String configFeedUrl;
    public String serverUsername;
    public String serverPassword;
    public String serverUsername2;
    public String serverPassword2;
    // Ordered failover lists for the two exit roles. One "host:port" (or
    // "[ipv6]:port") per line, line 0 = primary. The legacy single fields
    // (serverAddress/serverPort and serverAddress2/serverPort2) are kept in
    // sync with line 0 of mainNodes/ruNodes respectively, so UI address
    // display, profile dedup and export keep working unchanged. SOCKS auth is
    // uniform per role (serverUsername/Password for main, *2 for RU).
    public String mainNodes;
    public String ruNodes;
    public Boolean vkturnEnabled;
    public String vkturnPeer;
    public String vkturnHashes;
    public String vkturnPassword;
    public Integer vkturnWorkers;
    public String vkturnHashGroup;
    public String vkturnHashToken;
    // olcrtc Plan-B exit (WebRTC carrier rooms). olcrtcRooms is a JSON array of
    // {service,roomId,key,transport,expiresAt}; olcrtcFeedKey decrypts the OLC1
    // wall feed (subscription-delivered + cached, like vkturnPassword).
    public Boolean olcrtcEnabled;
    public String olcrtcRooms;
    public String olcrtcFeedKey;
    // Cellular backup uplink: hold the cellular network while the profile runs
    // and keep deprioritized standby twin links to the WAN peers over it, so a
    // wifi/ISP-side outage fails over in seconds. Costs battery (keeps the
    // modem's data session active) and may use mobile data — off by default.
    public Boolean cellularBackup;
    // Reactive MSS clamp (MTU black-hole recovery): on by default. The knob is
    // an escape hatch for a network/carrier where the detector misfires — it
    // disables the detector AND lifts an active clamp.
    public Boolean mssClamp;

    @Override
    public void initializeDefaultValues() {
        super.initializeDefaultValues();
        if (privateKey == null) privateKey = "";
        if (peers == null) peers = "";
        if (dns == null) dns = "";
        if (dns.startsWith("[") && dns.endsWith("]")) dns = dns.substring(1, dns.length() - 1);
        if (serverAddress2 == null) serverAddress2 = "";
        if (serverPort2 == null) serverPort2 = 1080;
        if (runetRules == null) runetRules = "geoip:ru\ngeosite:category-ru";
        if (enableMulticast == null) enableMulticast = false;
        if (subscriptionUrl == null) subscriptionUrl = "";
        if (subscriptionVersion == null) subscriptionVersion = 0;
        if (forwardedPorts == null) forwardedPorts = "";
        if (configFeedUrl == null) configFeedUrl = "";
        if (serverUsername == null) serverUsername = "";
        if (serverPassword == null) serverPassword = "";
        if (serverUsername2 == null) serverUsername2 = "";
        if (serverPassword2 == null) serverPassword2 = "";
        if (vkturnEnabled == null) vkturnEnabled = false;
        if (vkturnPeer == null) vkturnPeer = "";
        if (vkturnHashes == null) vkturnHashes = "";
        if (vkturnPassword == null) vkturnPassword = "";
        if (vkturnWorkers == null) vkturnWorkers = 9;
        if (vkturnHashGroup == null) vkturnHashGroup = "";
        if (vkturnHashToken == null) vkturnHashToken = "";
        if (olcrtcEnabled == null) olcrtcEnabled = false;
        if (olcrtcRooms == null) olcrtcRooms = "";
        if (olcrtcFeedKey == null) olcrtcFeedKey = "";
        if (cellularBackup == null) cellularBackup = false;
        if (mssClamp == null) mssClamp = true;
        if (mainNodes == null) mainNodes = "";
        if (ruNodes == null) ruNodes = "";

        // First upgrade from a pre-list profile: seed the lists from the legacy
        // single fields. Skip the "127.0.0.1" placeholder that super installs
        // for an address-less profile — that's not a real exit node.
        if (mainNodes.trim().isEmpty() && serverAddress != null
                && !serverAddress.isEmpty() && !serverAddress.equals("127.0.0.1")) {
            mainNodes = formatEndpoint(serverAddress, serverPort);
        }
        if (ruNodes.trim().isEmpty() && serverAddress2 != null && !serverAddress2.isEmpty()) {
            ruNodes = formatEndpoint(serverAddress2, serverPort2);
        }

        // Keep the legacy mirrors aligned with line 0 of each list.
        syncMirrors();
    }

    /**
     * Align the legacy single fields (serverAddress/serverPort and the RU *2
     * mirrors) with line 0 of mainNodes/ruNodes — the list is the source of
     * truth once populated. Call after mutating the lists (e.g. from a
     * subscription update) so config building, UI and dedup stay consistent.
     */
    public void syncMirrors() {
        String[] m = firstEndpoint(mainNodes);
        if (m != null) {
            serverAddress = m[0];
            serverPort = Integer.parseInt(m[1]);
        }
        String[] r = firstEndpoint(ruNodes);
        if (r != null) {
            serverAddress2 = r[0];
            serverPort2 = Integer.parseInt(r[1]);
        }
    }

    /** Format an endpoint line, bracketing IPv6 hosts ("[ipv6]:port"). */
    private static String formatEndpoint(String host, Integer port) {
        int p = port == null ? 1080 : port;
        if (host.contains(":") && !host.startsWith("[")) {
            return "[" + host + "]:" + p;
        }
        return host + ":" + p;
    }

    /**
     * Parse one "host:port" / "[ipv6]:port" / bare "host" line. Returns
     * {host, portString} or null for a blank/comment/invalid line. A bracketed
     * IPv6 host is unwrapped; for the bare form the LAST colon separates the
     * port (so embedded IPv6 colons are preserved) when its suffix is numeric.
     */
    static String[] parseEndpoint(String line, int defaultPort) {
        if (line == null) return null;
        String s = line.trim();
        if (s.isEmpty() || s.startsWith("#")) return null;
        String host;
        int port = defaultPort;
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close < 1) return null;
            host = s.substring(1, close);
            String rest = s.substring(close + 1);
            if (rest.startsWith(":")) {
                try {
                    port = Integer.parseInt(rest.substring(1).trim());
                } catch (NumberFormatException ignored) {
                }
            }
        } else {
            int i = s.lastIndexOf(':');
            boolean numericSuffix = i > 0 && i < s.length() - 1;
            if (numericSuffix) {
                for (int k = i + 1; k < s.length(); k++) {
                    if (!Character.isDigit(s.charAt(k))) {
                        numericSuffix = false;
                        break;
                    }
                }
            }
            if (numericSuffix) {
                host = s.substring(0, i);
                port = Integer.parseInt(s.substring(i + 1));
            } else {
                host = s;
            }
        }
        if (host.isEmpty()) return null;
        return new String[]{host, String.valueOf(port)};
    }

    /** First valid endpoint of a newline list, or null. */
    private static String[] firstEndpoint(String list) {
        if (list == null) return null;
        for (String line : list.split("\n")) {
            String[] ep = parseEndpoint(line, 1080);
            if (ep != null) return ep;
        }
        return null;
    }

    @Override
    public void serialize(ByteBufferOutput output) {
        output.writeInt(13);
        super.serialize(output);
        output.writeString(privateKey);
        output.writeString(peers);
        output.writeString(dns);
        output.writeString(serverAddress2);
        output.writeInt(serverPort2);
        output.writeString(runetRules);
        output.writeBoolean(enableMulticast);
        output.writeString(subscriptionUrl);
        output.writeInt(subscriptionVersion);
        output.writeString(forwardedPorts);
        output.writeString(configFeedUrl);
        output.writeString(serverUsername);
        output.writeString(serverPassword);
        output.writeString(serverUsername2);
        output.writeString(serverPassword2);
        output.writeBoolean(vkturnEnabled);
        output.writeString(vkturnPeer);
        output.writeString(vkturnHashes);
        output.writeString(vkturnPassword);
        output.writeInt(vkturnWorkers);
        output.writeString(vkturnHashGroup);
        output.writeString(vkturnHashToken);
        output.writeBoolean(olcrtcEnabled);
        output.writeString(olcrtcRooms);
        output.writeString(olcrtcFeedKey);
        output.writeString(mainNodes);
        output.writeString(ruNodes);
        output.writeBoolean(cellularBackup);
        output.writeBoolean(mssClamp);
    }

    @Override
    public void deserialize(ByteBufferInput input) {
        int version = input.readInt();
        super.deserialize(input);
        privateKey = input.readString();
        peers = input.readString();
        if (version >= 1) {
            dns = input.readString();
        }
        if (version >= 2) {
            serverAddress2 = input.readString();
            serverPort2 = input.readInt();
            runetRules = input.readString();
        }
        if (version >= 3) {
            enableMulticast = input.readBoolean();
        }
        if (version >= 4) {
            subscriptionUrl = input.readString();
            subscriptionVersion = input.readInt();
        }
        if (version >= 5) {
            forwardedPorts = input.readString();
        }
        if (version >= 6) {
            configFeedUrl = input.readString();
        }
        if (version >= 7) {
            serverUsername = input.readString();
            serverPassword = input.readString();
            serverUsername2 = input.readString();
            serverPassword2 = input.readString();
        }
        if (version >= 8) {
            vkturnEnabled = input.readBoolean();
            vkturnPeer = input.readString();
            vkturnHashes = input.readString();
            vkturnPassword = input.readString();
            vkturnWorkers = input.readInt();
        }
        if (version >= 9) {
            vkturnHashGroup = input.readString();
            vkturnHashToken = input.readString();
        }
        if (version >= 10) {
            olcrtcEnabled = input.readBoolean();
            olcrtcRooms = input.readString();
            olcrtcFeedKey = input.readString();
        }
        if (version >= 11) {
            mainNodes = input.readString();
            ruNodes = input.readString();
        }
        if (version >= 12) {
            cellularBackup = input.readBoolean();
        }
        if (version >= 13) {
            mssClamp = input.readBoolean();
        }
    }

    @Override
    public boolean canTCPing() {
        return false;
    }

    @Override
    public boolean canICMPing() {
        return false;
    }

    @Override
    public boolean canMapping() {
        return false;
    }

    @NotNull
    @Override
    public YggdrasilBean clone() {
        return KryoConverters.deserialize(new YggdrasilBean(), KryoConverters.serialize(this));
    }

    public static final Creator<YggdrasilBean> CREATOR = new CREATOR<YggdrasilBean>() {
        @NonNull
        @Override
        public YggdrasilBean newInstance() {
            return new YggdrasilBean();
        }

        @Override
        public YggdrasilBean[] newArray(int size) {
            return new YggdrasilBean[size];
        }
    };
}
