package com.arilson.tvremote;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.VpnService;
import android.os.Bundle;

import com.wireguard.android.backend.GoBackend;
import com.wireguard.android.backend.Statistics;
import com.wireguard.android.backend.Tunnel;
import com.wireguard.config.Config;
import com.wireguard.crypto.Key;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * VPN por app (WireGuard): só os apps escolhidos no painel saem pelo servidor TechSolutions;
 * o resto da TV (e o próprio controle remoto) continua na internet normal.
 *
 * Segurança: se o servidor não responder (sem handshake), a VPN desliga sozinha para o app não ficar
 * sem internet, avisa o painel e tenta de novo a cada 5 min.
 */
final class Vpn {
    private Vpn() {}

    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    private static GoBackend backend;
    private static volatile boolean up = false;
    private static volatile long upAt = 0, retryAt = 0;
    private static volatile String err = "";
    private static Thread guard;

    static final Tunnel TUN = new Tunnel() {
        public String getName() { return "techsolutions"; }
        public void onStateChange(Tunnel.State s) { up = s == Tunnel.State.UP; }
    };

    interface Done { void done(boolean ok, String msg); }

    static SharedPreferences sp(Context c) { return Prefs.sp(c); }
    static boolean wanted(Context c) { return !sp(c).getString("vpn_conf", "").isEmpty(); }

    private static synchronized GoBackend be(Context c) {
        if (backend == null) backend = new GoBackend(c.getApplicationContext());
        return backend;
    }

    static void putInfo(Context c, JSONObject info) {
        try {
            SharedPreferences p = sp(c);
            info.put("vpnHash", p.getString("vpn_hash", "")).put("vpnUp", up).put("vpnErr", err);
            // apps escolhidos: se o servidor perder os dados, ele recupera daqui
            for (String line : p.getString("vpn_conf", "").split("\n"))
                if (line.startsWith("IncludedApplications")) info.put("vpnKeep", line.substring(line.indexOf('=') + 1).trim());
            if (up) {
                long hs = 0, rx = 0, tx = 0;
                try {
                    Statistics s = be(c).getStatistics(TUN);
                    for (Key k : s.peers()) { Statistics.PeerStats ps = s.peer(k); if (ps != null) { hs = Math.max(hs, ps.latestHandshakeEpochMillis()); rx += ps.rxBytes(); tx += ps.txBytes(); } }
                } catch (Throwable ignored) {}
                info.put("vpnHs", hs).put("vpnRx", rx).put("vpnTx", tx);
            }
            if (retryAt > 0 && !up && wanted(c)) info.put("vpnRetryAt", retryAt);
        } catch (Exception ignored) {}
    }

    /** Comando do painel: conf vazia = desligar. */
    static void apply(final Context c, final String conf, final String hash, final Done d) {
        sp(c).edit().putString("vpn_conf", conf == null ? "" : conf).putString("vpn_hash", conf == null || conf.isEmpty() ? "" : hash).apply();
        err = ""; retryAt = 0;
        io.execute(new Runnable() { public void run() {
            if (conf == null || conf.isEmpty()) { down(c); d.done(true, "VPN desligada nesta TV."); return; }
            String r = bringUp(c, conf);
            if (r == null) d.done(true, "VPN ligada e testada: os apps escolhidos já saem pelo servidor.");
            else d.done(false, r);
            startGuard(c);
        }});
    }

    private static void down(Context c) {
        try { be(c).setState(TUN, Tunnel.State.DOWN, null); } catch (Throwable ignored) {}
        up = false;
    }

    /** Liga e espera o 1º handshake. Devolve null se deu certo, ou o motivo. */
    private static String bringUp(Context c, String conf) {
        // só apps instalados nesta TV (o Android recusa a VPN inteira se algum não existir)
        StringBuilder sb = new StringBuilder(); int nApps = 0;
        for (String line : conf.split("\n")) {
            String t = line.trim();
            if (t.toLowerCase(java.util.Locale.ROOT).startsWith("includedapplications")) {
                StringBuilder ok = new StringBuilder();
                for (String pk : t.substring(t.indexOf('=') + 1).split(",")) {
                    pk = pk.trim(); if (pk.isEmpty()) continue;
                    try { c.getPackageManager().getPackageInfo(pk, 0); ok.append(ok.length() > 0 ? ", " : "").append(pk); nApps++; } catch (Throwable ignored) {}
                }
                line = "IncludedApplications = " + ok;
            }
            sb.append(line).append('\n');
        }
        if (nApps == 0) { err = "app não instalado"; return "nenhum dos apps escolhidos está instalado nesta TV."; }
        Config cfg;
        try { cfg = Config.parse(new ByteArrayInputStream(sb.toString().getBytes("UTF-8"))); }
        catch (Throwable e) { err = "config inválida"; return "config inválida recebida do servidor (" + e.getMessage() + ")"; }
        if (!consent(c)) { err = "sem permissão de VPN"; return "a TV não deu permissão de VPN. Ligue o Modo avançado ou o controle (acessibilidade) e tente de novo."; }
        try {
            down(c);
            be(c).setState(TUN, Tunnel.State.UP, cfg);
            up = true; upAt = System.currentTimeMillis();
        } catch (Throwable e) {
            up = false; err = "falhou ao ligar"; retryAt = System.currentTimeMillis() + 300000;
            return "não consegui ligar a VPN (" + e.getMessage() + ")";
        }
        // até 20 s para o servidor responder
        for (int i = 0; i < 20; i++) {
            try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
            if (handshake(c) > upAt - 1000) { err = ""; return null; }
        }
        down(c);
        err = "servidor não respondeu"; retryAt = System.currentTimeMillis() + 300000;
        return "o servidor VPN não respondeu (porta UDP 51820 aberta no roteador?). Deixei a VPN desligada para os apps continuarem funcionando; tento de novo em 5 min.";
    }

    private static long handshake(Context c) {
        try {
            Statistics s = be(c).getStatistics(TUN);
            long hs = 0;
            for (Key k : s.peers()) { Statistics.PeerStats ps = s.peer(k); if (ps != null) hs = Math.max(hs, ps.latestHandshakeEpochMillis()); }
            return hs;
        } catch (Throwable e) { return 0; }
    }

    /** Permissão de VPN: pelo Modo avançado (appops) sem tela, ou pela janela do Android com a acessibilidade tocando em OK. */
    private static boolean consent(Context c) {
        if (VpnService.prepare(c) == null) return true;
        if (AdbShell.isReady()) {
            final CountDownLatch l = new CountDownLatch(1);
            String cmd = "appops set " + c.getPackageName() + " ACTIVATE_VPN allow";
            boolean started = AdbShell.get(c).exec(cmd, new AdbShell.Result() { public void done(String out) { l.countDown(); } });
            if (!started) AdbShell.get(c).run(cmd);
            try { l.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            if (VpnService.prepare(c) == null) return true;
        }
        try {
            Intent i = new Intent(c, VpnPermActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            RemoteAccessibility.autoAcceptPerm(15000);
            c.startActivity(i);
        } catch (Throwable ignored) {}
        for (int k = 0; k < 20; k++) {
            try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
            try { if (VpnService.prepare(c) == null) return true; } catch (Throwable ignored) {}
        }
        return false;
    }

    /** Ao ligar a TV / abrir o serviço: recoloca a VPN que estava ligada. */
    static void start(final Context c) {
        if (!wanted(c)) return;
        io.execute(new Runnable() { public void run() {
            String r = bringUp(c, sp(c).getString("vpn_conf", ""));
            if (r != null) AgentService.status("error", "VPN: " + r);
            AgentService.sendInfoIfConnected();
        }});
        startGuard(c);
    }

    /** Vigia a cada 30 s: túnel sem resposta por ~3 min → desliga (apps voltam à internet normal); religa a cada 5 min. */
    static synchronized void startGuard(final Context c) {
        if (guard != null && guard.isAlive()) return;
        guard = new Thread(new Runnable() { public void run() {
            while (true) {
                try { Thread.sleep(30000); } catch (InterruptedException e) { return; }
                try {
                    if (!wanted(c)) { if (up) down(c); continue; }
                    long now = System.currentTimeMillis();
                    if (up) {
                        long hs = handshake(c);
                        if (now - upAt > 60000 && now - Math.max(hs, upAt) > 190000) {
                            down(c);
                            if (Dns.internetOk()) {
                                err = "servidor parou de responder"; retryAt = now + 300000;
                                AgentService.status("error", "VPN: o servidor parou de responder. Desliguei para os apps continuarem funcionando; tento de novo em 5 min.");
                            } else { err = "sem internet"; retryAt = now + 60000; }
                            AgentService.sendInfoIfConnected();
                        }
                    } else if (retryAt > 0 && now >= retryAt) {
                        retryAt = 0;
                        if (!Dns.internetOk()) { retryAt = now + 60000; continue; }
                        String r = bringUp(c, sp(c).getString("vpn_conf", ""));
                        if (r == null) AgentService.status("ok", "VPN religada: o servidor voltou a responder.");
                        AgentService.sendInfoIfConnected();
                    }
                } catch (Throwable ignored) {}
            }
        }}, "vpn-guard");
        guard.setDaemon(true);
        guard.start();
    }

    /** Janela invisível que mostra o "Permitir conexão VPN?" do Android (a acessibilidade toca em OK). */
    public static class VpnPermActivity extends Activity {
        @Override protected void onCreate(Bundle b) {
            super.onCreate(b);
            Intent i = null;
            try { i = VpnService.prepare(this); } catch (Throwable ignored) {}
            if (i == null) { finish(); return; }
            try { startActivityForResult(i, 7); } catch (Throwable e) { finish(); }
        }
        @Override protected void onActivityResult(int req, int res, Intent data) { finish(); }
    }
}
