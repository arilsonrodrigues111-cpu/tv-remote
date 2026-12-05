package com.arilson.tvremote;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONObject;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * DNS da TV pelo painel: usa o "DNS privado" do Android 9+ (private_dns_mode / private_dns_specifier).
 * Grava direto com WRITE_SECURE_SETTINGS ou pelo Modo avançado (ADB local).
 *
 * Segurança: depois de trocar, testa se a TV ainda resolve nomes; se não, volta para o anterior.
 * Um vigia roda a cada 30 s enquanto um DNS fixo estiver ligado: se a internet ou o DNS pararem
 * (3 falhas seguidas), tira o DNS (volta para o Automático do Android) e avisa o painel.
 * Se foi por queda geral da internet, quando ela voltar o vigia tenta recolocar o DNS (com teste).
 */
final class Dns {
    private Dns() {}

    static final String MODE = "private_dns_mode", SPEC = "private_dns_specifier";
    private static final ExecutorService io = Executors.newCachedThreadPool();
    private static final Random rnd = new Random();
    private static volatile boolean busy = false;
    private static Thread guard;
    private static int fails = 0, reapplyTries = 0;

    interface Done { void done(boolean ok, String msg); }

    static boolean supported() { return Build.VERSION.SDK_INT >= 28; }
    static boolean canWrite(Context c) { return AccGuard.canWriteSecure(c) || AdbShell.isReady(); }
    static SharedPreferences sp(Context c) { return Prefs.sp(c); }

    static String curMode(Context c) {
        String m = Settings.Global.getString(c.getContentResolver(), MODE);
        return m == null || m.isEmpty() ? "opportunistic" : m;
    }
    static String curHost(Context c) {
        String h = Settings.Global.getString(c.getContentResolver(), SPEC);
        return h == null ? "" : h;
    }

    static void putInfo(Context c, JSONObject info) {
        try {
            info.put("dnsSupported", supported());
            if (!supported()) return;
            info.put("dnsMode", curMode(c)).put("dnsHost", curHost(c)).put("dnsCan", canWrite(c));
            SharedPreferences p = sp(c);
            long at = p.getLong("dns_removed_at", 0);
            if (at > 0) info.put("dnsRemovedAt", at).put("dnsRemovedHost", p.getString("dns_removed_host", ""))
                    .put("dnsRemovedWhy", p.getString("dns_removed_why", ""));
        } catch (Exception ignored) {}
    }

    /** Nome de servidor válido para DNS privado (tem que ser nome, não IP). */
    static String cleanHost(String h) {
        if (h == null) return null;
        h = h.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("tls://")) h = h.substring(6);
        if (h.startsWith("https://")) h = h.substring(8);
        int s = h.indexOf('/'); if (s >= 0) h = h.substring(0, s);
        int p = h.indexOf(':'); if (p >= 0) h = h.substring(0, p);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (h.length() < 4 || h.length() > 253 || !h.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+")) return null;
        if (h.matches("[0-9.]+")) return null; // IP não serve
        return h;
    }

    /** Grava modo/servidor no sistema (síncrono; chamar fora da main thread). */
    private static boolean write(Context c, String mode, String host) {
        if (AccGuard.canWriteSecure(c)) {
            try {
                if ("hostname".equals(mode)) Settings.Global.putString(c.getContentResolver(), SPEC, host);
                Settings.Global.putString(c.getContentResolver(), MODE, mode);
                return mode.equals(curMode(c));
            } catch (Throwable ignored) {}
        }
        if (!AdbShell.isReady()) return false;
        String cmd = ("hostname".equals(mode) ? "settings put global " + SPEC + " " + host + "; " : "")
                + "settings put global " + MODE + " " + mode;
        final CountDownLatch l = new CountDownLatch(1);
        boolean started = AdbShell.get(c).exec(cmd, new AdbShell.Result() { public void done(String out) { l.countDown(); } });
        if (!started) AdbShell.get(c).run(cmd);
        try { l.await(started ? 15 : 3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        try { Thread.sleep(300); } catch (InterruptedException ignored) {}
        return mode.equals(curMode(c));
    }

    /** "Ping" sem DNS: conecta direto em IPs conhecidos. */
    static boolean internetOk() {
        String[][] t = {{"1.1.1.1", "443"}, {"8.8.8.8", "443"}, {"208.67.222.222", "443"}};
        for (String[] x : t) {
            Socket s = new Socket();
            try { s.connect(new InetSocketAddress(x[0], Integer.parseInt(x[1])), 4000); return true; }
            catch (Exception ignored) {} finally { try { s.close(); } catch (Exception ignored) {} }
        }
        return false;
    }

    /** Resolve nomes aleatórios (sem cache): se algum responder, o DNS está funcionando. */
    static boolean dnsOk() {
        String r = Integer.toHexString(rnd.nextInt(0x7fffffff)) + Long.toHexString(System.currentTimeMillis() & 0xffffff);
        final String[] names = {"ts" + r + "-8-8-4-4.sslip.io", "ts" + r + "-1-0-0-1.nip.io"};
        for (final String n : names) {
            Future<Boolean> f = io.submit(new java.util.concurrent.Callable<Boolean>() { public Boolean call() {
                try { return InetAddress.getAllByName(n).length > 0; } catch (Exception e) { return false; }
            }});
            try { if (f.get(7, TimeUnit.SECONDS)) return true; } catch (Exception e) { f.cancel(true); }
        }
        return false;
    }

    /** Depois de trocar: dá até ~25 s para o Android validar o servidor. */
    private static boolean verify() {
        for (int i = 0; i < 7; i++) {
            try { Thread.sleep(i == 0 ? 2500 : 3000); } catch (InterruptedException ignored) {}
            if (dnsOk()) return true;
        }
        return false;
    }

    static String label(String mode, String host) {
        if ("hostname".equals(mode)) return host;
        if ("off".equals(mode)) return "Desligado (DNS da rede/roteador)";
        return "Automático (padrão do Android)";
    }

    /** Pedido do painel. mode: auto | off | hostname. */
    static void apply(final Context c, String mode, String host, final Done d) {
        if (!supported()) { d.done(false, "esta TV é Android " + Build.VERSION.RELEASE + ". Trocar o DNS pelo painel precisa de Android 9 ou mais novo."); return; }
        if (!canWrite(c)) { d.done(false, "precisa do Modo avançado ligado (ou da liberação pelo PC) para trocar o DNS."); return; }
        final String m = "hostname".equals(mode) ? "hostname" : "off".equals(mode) ? "off" : "opportunistic";
        final String h = "hostname".equals(m) ? cleanHost(host) : "";
        if ("hostname".equals(m) && h == null) { d.done(false, "endereço inválido. Use o NOME do servidor DNS privado (ex.: dns.google), não um IP."); return; }
        if (busy) { d.done(false, "já estou trocando o DNS, aguarde."); return; }
        busy = true;
        io.execute(new Runnable() { public void run() {
            try {
                String pm = curMode(c), ph = curHost(c);
                if (!write(c, m, h)) { d.done(false, "não consegui gravar o DNS nesta TV."); return; }
                if (!"hostname".equals(m)) {
                    sp(c).edit().putString("dns_want_mode", m).putString("dns_want_host", "").remove("dns_removed_at").apply();
                    d.done(true, "DNS: " + label(m, h) + ".");
                    return;
                }
                if (verify()) {
                    sp(c).edit().putString("dns_want_mode", m).putString("dns_want_host", h).remove("dns_removed_at").apply();
                    fails = 0; reapplyTries = 0;
                    d.done(true, "DNS " + h + " ligado e testado. Se a internet parar, a TV volta sozinha para o automático.");
                    startGuard(c);
                    return;
                }
                boolean net = internetOk();
                write(c, "hostname".equals(pm) && !ph.isEmpty() ? pm : ("hostname".equals(pm) ? "opportunistic" : pm), ph);
                d.done(false, net ? "o DNS " + h + " não respondeu nesta TV (a internet funciona sem ele). Voltei para o anterior: " + label(curMode(c), curHost(c)) + "."
                                  : "a TV ficou sem internet no teste. Voltei para o anterior: " + label(curMode(c), curHost(c)) + ".");
            } finally { busy = false; }
        }});
    }

    /** Testador: o que a TV está usando de verdade agora (servidores da rede, DNS privado, quem responde). */
    static void test(final Context c, final AgentService svc) {
        io.execute(new Runnable() { public void run() {
            JSONObject o = new JSONObject();
            try {
                o.put("type", "dnsTest").put("supported", supported()).put("android", Build.VERSION.RELEASE);
                if (supported()) o.put("mode", curMode(c)).put("host", curHost(c));
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
                android.net.Network n = cm.getActiveNetwork();
                if (n != null) {
                    android.net.NetworkInfo ni = cm.getNetworkInfo(n);
                    if (ni != null) o.put("net", ni.getTypeName());
                    android.net.LinkProperties lp = cm.getLinkProperties(n);
                    if (lp != null) {
                        org.json.JSONArray a = new org.json.JSONArray();
                        for (InetAddress x : lp.getDnsServers()) a.put(x.getHostAddress());
                        o.put("servers", a);
                        if (Build.VERSION.SDK_INT >= 28) {
                            o.put("privateActive", lp.isPrivateDnsActive());
                            if (lp.getPrivateDnsServerName() != null) o.put("privateName", lp.getPrivateDnsServerName());
                        }
                    }
                }
                o.put("internet", internetOk());
                long t0 = System.currentTimeMillis();
                boolean ok = dnsOk();
                o.put("resolves", ok).put("ms", System.currentTimeMillis() - t0);
                // whoami.akamai.net devolve o IP do servidor DNS que fez a consulta lá fora
                try {
                    Future<String> f = io.submit(new java.util.concurrent.Callable<String>() { public String call() throws Exception {
                        return InetAddress.getByName("whoami.akamai.net").getHostAddress();
                    }});
                    o.put("resolverIp", f.get(7, TimeUnit.SECONDS));
                } catch (Exception ignored) {}
                SharedPreferences p = sp(c);
                long at = p.getLong("dns_removed_at", 0);
                if (at > 0) o.put("removedAt", at).put("removedHost", p.getString("dns_removed_host", "")).put("removedWhy", p.getString("dns_removed_why", ""));
            } catch (Throwable e) { try { o.put("error", String.valueOf(e)); } catch (Exception ignored) {} }
            svc.sendJson(o);
        }});
    }

    /** Vigia: a cada 30 s (10 s quando falhando). */
    static synchronized void startGuard(final Context ctx) {
        if (guard != null && guard.isAlive()) return;
        final Context c = ctx.getApplicationContext();
        guard = new Thread(new Runnable() { public void run() {
            while (true) {
                long wait = 30000;
                try { wait = tick(c); } catch (Throwable ignored) {}
                try { Thread.sleep(wait); } catch (InterruptedException e) { return; }
            }
        }}, "dns-guard");
        guard.setDaemon(true);
        guard.start();
    }

    private static long tick(Context c) {
        if (!supported() || busy) return 30000;
        SharedPreferences p = sp(c);
        String mode = curMode(c);
        if ("hostname".equals(mode)) {
            if (dnsOk()) { fails = 0; return 30000; }
            fails++;
            if (fails < 3) return 10000;
            fails = 0;
            if (!canWrite(c)) return 30000;
            String host = curHost(c);
            boolean net = internetOk();
            if (!write(c, "opportunistic", "")) return 30000;
            p.edit().putLong("dns_removed_at", System.currentTimeMillis()).putString("dns_removed_host", host)
                    .putString("dns_removed_why", net ? "dns" : "internet").apply();
            reapplyTries = 0;
            AgentService.status("warn", "Segurança do DNS: " + (net ? "o DNS " + host + " parou de responder" : "a internet da TV parou")
                    + ". Tirei o DNS (voltou para o automático)" + (net ? "." : "; quando a internet voltar tento recolocar."));
            AgentService.sendInfoIfConnected();
            return 30000;
        }
        // DNS foi tirado por queda da internet: quando ela voltar, tenta recolocar (até 3 vezes)
        if (p.getLong("dns_removed_at", 0) > 0 && "internet".equals(p.getString("dns_removed_why", ""))
                && "hostname".equals(p.getString("dns_want_mode", "")) && "opportunistic".equals(mode)
                && reapplyTries < 3 && canWrite(c) && internetOk() && dnsOk()) {
            reapplyTries++;
            String want = p.getString("dns_want_host", "");
            if (!write(c, "hostname", want)) return 60000;
            if (verify()) {
                p.edit().remove("dns_removed_at").apply();
                AgentService.status("ok", "Internet voltou: DNS " + want + " recolocado e testado.");
            } else {
                write(c, "opportunistic", "");
                if (reapplyTries >= 3) p.edit().putString("dns_removed_why", "dns").apply();
            }
            AgentService.sendInfoIfConnected();
            return 60000;
        }
        return 30000;
    }
}
