package com.arilson.tvremote;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.provider.Settings;

import org.json.JSONObject;

/**
 * Google Play Protect pelo painel (desligar para o TechSolutions/apps do cliente não serem barrados,
 * sem precisar desativar a Play Store).
 *  1) Grava as chaves globais do Android (WRITE_SECURE_SETTINGS ou Modo avançado):
 *     package_verifier_user_consent (-1 = desligado), package_verifier_enable, verifier_verify_adb_installs.
 *  2) Se o controle está ligado, abre a tela do Play Protect e desliga/liga a chave
 *     "Verificar apps com o Play Protect" pela acessibilidade (é o que o Google Play usa de verdade).
 */
final class PlayProtect {
    private PlayProtect() {}

    static final String CONSENT = "package_verifier_user_consent", ENABLE = "package_verifier_enable", ADB = "verifier_verify_adb_installs";

    interface Done { void done(boolean ok, String msg); }

    static boolean hasGms(Context c) {
        try { c.getPackageManager().getPackageInfo("com.google.android.gms", 0); return true; } catch (Exception e) { return false; }
    }
    static boolean storeEnabled(Context c) {
        try {
            int st = c.getPackageManager().getApplicationEnabledSetting("com.android.vending");
            if (st == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) return c.getPackageManager().getApplicationInfo("com.android.vending", 0).enabled;
            return st == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        } catch (Exception e) { return false; }
    }
    static boolean storeInstalled(Context c) {
        try { c.getPackageManager().getApplicationInfo("com.android.vending", PackageManager.MATCH_DISABLED_COMPONENTS); return true; } catch (Exception e) { return false; }
    }
    private static int g(Context c, String k) {
        try { return Settings.Global.getInt(c.getContentResolver(), k); } catch (Exception e) { return Integer.MIN_VALUE; }
    }

    static void putInfo(Context c, JSONObject info) {
        try {
            info.put("ppGms", hasGms(c)).put("ppStore", storeInstalled(c) ? (storeEnabled(c) ? "on" : "off") : "none");
            int consent = g(c, CONSENT), en = g(c, ENABLE);
            // -1/0 em consent ou 0 em enable = desligado; 1 = ligado; sem valor = padrão (ligado)
            String st = (consent == -1 || en == 0) ? "off" : "on";
            info.put("pp", st).put("ppAt", Prefs.sp(c).getLong("pp_at", 0)).put("ppLast", Prefs.sp(c).getString("pp_last", ""));
        } catch (Exception ignored) {}
    }

    /** Abre a tela de configurações do Play Protect (Google Play Services / Play Store). */
    static boolean openScreen(Context c) {
        Intent[] tries = {
                new Intent().setComponent(new ComponentName("com.google.android.gms", "com.google.android.gms.security.settings.VerifyAppsSettingsActivity")),
                new Intent("com.google.android.gms.settings.VERIFY_APPS_SETTINGS").setPackage("com.google.android.gms"),
                new Intent("com.google.android.gms.security.settings.VERIFY_APPS_SETTINGS").setPackage("com.google.android.gms"),
                new Intent("com.google.android.finsky.VIEW_PLAY_PROTECT").setPackage("com.android.vending"),
        };
        PackageManager pm = c.getPackageManager();
        for (Intent i : tries) {
            try {
                if (pm.resolveActivity(i, 0) == null) continue;
                RemoteAccessibility.startActivityAny(c, i);
                return true;
            } catch (Exception ignored) {}
        }
        // sem Activity exportada: com o Modo avançado o shell abre mesmo assim
        if (AdbShell.isReady()) {
            AdbShell.get(c).run("am start -n com.google.android.gms/.security.settings.VerifyAppsSettingsActivity");
            return true;
        }
        return false;
    }

    /** on=false desliga o Play Protect; on=true religa. */
    static void apply(final Context c, final boolean on, final Done cb) {
        final StringBuilder msg = new StringBuilder();
        boolean wrote = false;
        if (AccGuard.canWriteSecure(c)) {
            try {
                Settings.Global.putInt(c.getContentResolver(), CONSENT, on ? 1 : -1);
                Settings.Global.putInt(c.getContentResolver(), ENABLE, on ? 1 : 0);
                Settings.Global.putInt(c.getContentResolver(), ADB, on ? 1 : 0);
                wrote = true;
            } catch (Exception e) { Diag.event("play protect: putInt falhou " + e); }
        }
        if (!wrote && AdbShell.isReady()) {
            String v = on ? "1" : "-1", b = on ? "1" : "0";
            AdbShell.get(c).run("settings put global " + CONSENT + " " + v + "; settings put global " + ENABLE + " " + b + "; settings put global " + ADB + " " + b);
            wrote = true;
        }
        if (wrote) msg.append("chave do sistema ").append(on ? "ligada" : "desligada");
        final boolean fWrote = wrote;
        if (!RemoteAccessibility.enabled() || !hasGms(c)) {
            if (!fWrote) { cb.done(false, "precisa do controle ligado ou do Modo avançado nesta TV"); return; }
            save(c, on);
            cb.done(true, msg + (hasGms(c) ? " (sem o controle ligado não deu para mexer na tela do Play Protect; confira na TV)" : ""));
            return;
        }
        RemoteAccessibility.playProtectSwitch(c, on, new RemoteAccessibility.Result() { public void done(boolean ok, String m) {
            if (ok || fWrote) save(c, on);
            String full = (msg.length() > 0 ? msg + "; " : "") + "tela do Play Protect: " + m;
            cb.done(ok || fWrote, full);
        }});
    }

    private static void save(Context c, boolean on) {
        Prefs.sp(c).edit().putLong("pp_at", System.currentTimeMillis()).putString("pp_last", on ? "on" : "off").apply();
    }
}
