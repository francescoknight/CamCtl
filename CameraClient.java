package com.example.camctl;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Protocollo LAN "Tlib" della camera (TCP 5552) e ricerca in rete (UDP 8628/8629). */
final class CameraClient {
    static final int PORT = 5552;
    static final Charset RAW = Charset.forName("ISO-8859-1");
    static final Charset UTF8 = Charset.forName("UTF-8");

    private static final int DISCOVERY_PORT = 8628, DISCOVERY_REPLY_PORT = 8629, DISCOVERY_SIZE = 0x440;
    private static final int MAX_BODY = 4 * 1024 * 1024;

    private CameraClient() {}

    static final class Frame {
        String cmd;
        final Map<String, byte[]> fields = new LinkedHashMap<>();
        String get(String name) {
            byte[] v = fields.get(name);
            return v == null ? null : new String(v, UTF8);
        }
        boolean ok() { return "1".equals(get("Ret")); }
        @Override public String toString() {
            StringBuilder sb = new StringBuilder();
            for (String k : fields.keySet()) sb.append(k).append('=').append(get(k)).append(' ');
            return sb.toString().trim();
        }
    }

    static final class Found {
        String ip, uid, wifiIp = "", ssid = "";
        /** Credenziali del video, comunicate dalla camera nella ricerca; null se non le ha inviate. */
        String user, password;
        /** null = tipo di collegamento sconosciuto (trovata con la scansione TCP). */
        Boolean viaWifi;
    }

    static final class WifiNet {
        final String ssid; final int signal;
        WifiNet(String ssid, int signal) { this.ssid = ssid; this.signal = signal; }
    }

    static String[] f(String name, String value) { return new String[]{name, value}; }

    /** Dopo il corpo NON va aggiunta la lunghezza: byte in piu' sfasano il comando successivo e la camera chiude con RST. */
    static byte[] pack(String cmd, String[]... fields) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (String[] x : fields) field(body, x[0], x[1].getBytes(UTF8));
        return packet(cmd, body);
    }

    static byte[] packAudio(byte[] data) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        field(body, "Command_Param", "3000".getBytes(RAW));
        field(body, "audiodata", data);
        field(body, "Wait", "1".getBytes(RAW));
        return packet("0010", body);
    }

    private static void field(ByteArrayOutputStream body, String name, byte[] v) {
        byte[] n = name.getBytes(UTF8);
        put(body, String.format("%02X%06X", n.length, v.length).getBytes(RAW));
        put(body, n);
        put(body, v);
    }

    private static byte[] packet(String cmd, ByteArrayOutputStream body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        put(out, ("0100" + cmd + String.format("%06X", body.size())).getBytes(RAW));
        put(out, body.toByteArray());
        return out.toByteArray();
    }

    private static void put(ByteArrayOutputStream o, byte[] b) { o.write(b, 0, b.length); }

    static Frame read(DataInputStream in) throws IOException {
        byte[] head = new byte[14];
        in.readFully(head);
        String h = new String(head, RAW);
        Frame fr = new Frame();
        fr.cmd = h.substring(4, 8);
        try {
            int len = Integer.parseInt(h.substring(8), 16);
            if (len < 0 || len > MAX_BODY) throw new IOException("lunghezza non valida: " + len);
            byte[] body = new byte[len];
            in.readFully(body);
            int i = 0;
            while (i + 8 <= len) {
                int nl = Integer.parseInt(new String(body, i, 2, RAW), 16);
                int vl = Integer.parseInt(new String(body, i + 2, 6, RAW), 16);
                i += 8;
                if (i + nl + vl > len) throw new IOException("campo troncato");
                String name = new String(body, i, nl, RAW);
                byte[] v = new byte[vl];
                System.arraycopy(body, i + nl, v, 0, vl);
                fr.fields.put(name, v);
                i += nl + vl;
            }
        } catch (NumberFormatException e) {
            throw new IOException("pacchetto non valido");
        }
        return fr;
    }

    /** Invia un comando di controllo. Restituisce null se la camera lo accetta ma non risponde entro il tempo. */
    static Frame command(String ip, int timeoutMs, String code, String[]... extra) throws IOException {
        String[][] all = new String[extra.length + 2][];
        all[0] = f("Command_Param", code);
        System.arraycopy(extra, 0, all, 1, extra.length);
        all[all.length - 1] = f("Wait", "1");
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, PORT), 3000);
            s.setSoTimeout(timeoutMs);
            s.getOutputStream().write(pack("0010", all));
            DataInputStream in = new DataInputStream(s.getInputStream());
            try {
                return read(in);
            } catch (SocketTimeoutException | java.io.EOFException e) {
                return null;
            }
        }
    }

    static List<WifiNet> wifiList(String ip) throws IOException {
        Frame r = command(ip, 15000, "5008");
        List<WifiNet> out = new ArrayList<>();
        String s = r == null ? null : r.get("WifiListInfo");
        if (s == null) return out;
        // formato: numero@ssid@segnale@ssid@segnale@... con "@" nel nome scritto "@@"
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '@') { cur.append(c); continue; }
            if (i + 1 < s.length() && s.charAt(i + 1) == '@') { cur.append('@'); i++; continue; }
            parts.add(cur.toString());
            cur.setLength(0);
        }
        parts.add(cur.toString());
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 1; i + 1 < parts.size(); i += 2) {
            String ssid = parts.get(i);
            if (ssid.isEmpty() || !seen.add(ssid)) continue;
            int sig = 0;
            try { sig = Integer.parseInt(parts.get(i + 1).trim()); } catch (NumberFormatException e) { }
            out.add(new WifiNet(ssid, sig));
        }
        Collections.sort(out, (a, b) -> b.signal - a.signal);
        return out;
    }

    /** Come cmdSetWifiNew della libreria originale: senza WifiType=WIFI la camera ignora il comando. */
    static Frame setWifi(String ip, String ssid, String password) throws IOException {
        return command(ip, 12000, "5069", f("WifiType", "WIFI"), f("WifiSSID", ssid), f("WifiPWD", password));
    }

    static Frame setWifiOld(String ip, String ssid, String password) throws IOException {
        String info = ssid.replace("@", "@@") + "@" + password.replace("@", "@@") + "@";
        return command(ip, 12000, "5010", f("WifiListInfo", info), f("WifiSsid", ssid), f("WifiPwd", password));
    }

    // ---------------- Ricerca ----------------

    /** Cerca la camera con l'UID indicato, o la prima che risponde se uid e' null. */
    static Found discover(String uid, int totalMs) {
        List<Found> l = discover(uid, null, totalMs, false);
        return l.isEmpty() ? null : l.get(0);
    }

    static List<Found> discoverAll(int totalMs) { return discover(null, null, totalMs, true); }

    /** target null = broadcast. Con all=false si ferma appena trova la camera. */
    private static List<Found> discover(String uid, String target, int totalMs, boolean all) {
        byte[] req = new byte[DISCOVERY_SIZE];
        req[0] = 0x66;
        System.arraycopy("GosGet".getBytes(RAW), 0, req, 4, 6);
        Map<String, Found> found = new LinkedHashMap<>();
        try (DatagramSocket s = new DatagramSocket(null)) {
            s.setReuseAddress(true);
            s.setBroadcast(true);
            s.bind(new InetSocketAddress(DISCOVERY_REPLY_PORT));
            s.setSoTimeout(300);
            Set<InetAddress> to = target == null ? broadcastAddresses() : Collections.singleton(InetAddress.getByName(target));
            long end = System.currentTimeMillis() + totalMs, nextSend = 0;
            byte[] buf = new byte[4096];
            while (System.currentTimeMillis() < end) {
                if (System.currentTimeMillis() >= nextSend) {
                    for (InetAddress a : to) {
                        try { s.send(new DatagramPacket(req, req.length, a, DISCOVERY_PORT)); } catch (IOException e) { }
                    }
                    nextSend = System.currentTimeMillis() + 1000;
                }
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try { s.receive(p); } catch (SocketTimeoutException e) {
                    if (!all && !found.isEmpty()) break;
                    continue;
                }
                if (p.getLength() < DISCOVERY_SIZE || buf[0] != 0x67) continue;
                Found r = new Found();
                r.uid = cstr(buf, 0x120, 64);
                if (r.uid.isEmpty() || (uid != null && !uid.equals(r.uid))) continue;
                r.ip = p.getAddress().getHostAddress();
                r.user = cstr(buf, 0xd8, 16);
                r.password = cstr(buf, 0xe8, 16);
                r.wifiIp = cstr(buf, 0x16c, 16);
                r.ssid = cstr(buf, 0x180, 128);
                r.viaWifi = r.ip.equals(r.wifiIp);
                Found prev = found.get(r.uid);
                if (prev == null || r.viaWifi) found.put(r.uid, r);
                if (!all && r.viaWifi) break;
            }
        } catch (IOException e) { }
        return new ArrayList<>(found.values());
    }

    private static String cstr(byte[] b, int off, int max) {
        int n = 0;
        while (n < max && b[off + n] != 0) n++;
        return new String(b, off, n, UTF8);
    }

    private static List<InterfaceAddress> lanAddresses() {
        List<InterfaceAddress> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint()) continue;
                for (InterfaceAddress a : ni.getInterfaceAddresses())
                    if (a.getAddress() instanceof Inet4Address && a.getBroadcast() != null) out.add(a);
            }
        } catch (IOException e) { }
        return out;
    }

    private static Set<InetAddress> broadcastAddresses() throws IOException {
        Set<InetAddress> out = new LinkedHashSet<>();
        for (InterfaceAddress a : lanAddresses()) out.add(a.getBroadcast());
        out.add(InetAddress.getByName("255.255.255.255"));
        return out;
    }

    /** UID della camera a questo indirizzo, o null se non e' una camera compatibile. */
    static String uidAt(String ip, int connectMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, PORT), connectMs);
            s.setSoTimeout(2000);
            s.getOutputStream().write(pack("0010", f("Command_Param", "4016"), f("Wait", "1")));
            return read(new DataInputStream(s.getInputStream())).get("DeviceUid");
        } catch (IOException e) {
            return null;
        }
    }

    /** Sottoreti provate in piu' quando la camera non e' su quella del telefono (es. rete ospiti Freebox 192.168.27.x). */
    private static final String[] EXTRA_PREFIXES = { "192.168.27." };

    /** Broadcast; se il router lo blocca, prova l'ultimo IP e poi la scansione delle reti /24. uid null = qualsiasi camera. */
    static Found find(String uid, String lastIp) {
        Found r = discover(uid, 2500);
        if (r != null) return r;
        if (lastIp != null && !lastIp.isEmpty() && (r = byIp(lastIp, uid, 1000)) != null) return r;
        Set<String> prefixes = new LinkedHashSet<>();
        for (InterfaceAddress a : lanAddresses()) {
            String own = a.getAddress().getHostAddress();
            prefixes.add(own.substring(0, own.lastIndexOf('.') + 1));
        }
        Collections.addAll(prefixes, EXTRA_PREFIXES);
        for (String prefix : prefixes) {
            r = scanSubnet(prefix, uid);
            if (r != null) return r;
        }
        return null;
    }

    /** Cerca una camera su tutti gli indirizzi .1-.254 di una /24 (porta 5552, comando 4016). */
    private static Found scanSubnet(final String prefix, final String uid) {
        ExecutorService ex = Executors.newFixedThreadPool(48);
        try {
            List<Future<String>> fs = new ArrayList<>();
            for (int i = 1; i < 255; i++) {
                final String ip = prefix + i;
                fs.add(ex.submit(() -> uidAt(ip, 500)));
            }
            for (int i = 0; i < fs.size(); i++) {
                String u = fs.get(i).get();
                if (u != null && (uid == null || uid.equals(u))) {
                    Found r = byIp(prefix + (i + 1), uid, 2000);
                    if (r != null) return r;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException e) {
        } finally { ex.shutdownNow(); }
        return null;
    }

    /** Interroga un indirizzo preciso. uid null = accetta qualsiasi camera. */
    static Found byIp(String ip, String uid, int connectMs) {
        String u = uidAt(ip, connectMs);
        if (u == null || (uid != null && !uid.equals(u))) return null;
        List<Found> l = discover(u, ip, 1500, false);
        if (!l.isEmpty()) return l.get(0);
        Found r = new Found();
        r.ip = ip;
        r.uid = u;
        return r;
    }
}
