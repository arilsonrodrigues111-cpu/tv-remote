package com.arilson.tvremote;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Injeta toques/gestos, navegação D-pad e confirma diálogos (instalar, captura de tela). */
public class RemoteAccessibility extends AccessibilityService {
    static volatile RemoteAccessibility instance;
    static volatile long autoAcceptUntil = 0;
    static volatile long autoAcceptNotBefore = 0;
    static volatile boolean projectionMode = false;
    static volatile boolean debugMode = false;
    static volatile boolean permMode = false;
    private final Handler h = new Handler(Looper.getMainLooper());

    // Botões do instalador de pacotes (instalar/desinstalar/concluir)
    private static final String[] INSTALL_WORDS = {
            "instalar", "install", "atualizar", "update", "reinstalar", "desinstalar", "uninstall",
            "ok", "concluído", "concluido", "done", "listo", "aceptar"
    };
    // Botão positivo do diálogo de captura de tela (nunca o seletor "tela inteira/um app")
    private static final String[] PROJECTION_WORDS = {
            "iniciar agora", "começar agora", "comecar agora", "start now", "comenzar ahora", "empezar ahora",
            "iniciar", "começar", "start", "compartilhar", "share", "permitir", "allow"
    };
    // Diálogo "Permitir depuração USB?" (ADB local)
    private static final String[] DEBUG_WORDS = { "permitir", "allow", "ok", "sim", "yes", "aceptar", "permitir sempre" };
    private static final String[] DEBUG_CHECK = { "sempre permitir", "always allow", "permitir siempre" };
    private static final String[] CHECKBOX = { "não mostrar novamente", "nao mostrar novamente", "don't show again", "no volver a mostrar" };
    // Botão de cancelar (negativo) da tela de desinstalar
    private static final String[] CANCEL_WORDS = { "cancelar", "cancel", "não", "nao", "no", "voltar", "back", "agora não", "agora nao" };
    // A tela mostrada é de DESINSTALAR (e não de instalar)?
    private static final String[] UNINSTALL_HINTS = { "desinstalar", "uninstall", "desinstalação", "desinstalacao", "desinstalación", "desinstalacion", "remover o app", "remove app" };
    private static final String[] INSTALL_HINTS = { "deseja instalar", "quer instalar", "instalar atualização", "instalar atualizacao", "do you want to install", "installing", "instalando" };

    static boolean enabled() { return instance != null; }

    /** Instalação/desinstalação: aceita os botões do instalador. */
    static void autoAccept(long ms) {
        projectionMode = false; debugMode = false; permMode = false;
        autoAcceptNotBefore = System.currentTimeMillis() + 600;
        autoAcceptUntil = System.currentTimeMillis() + ms;
        final RemoteAccessibility s = instance;
        if (s != null) s.scheduleScan(700);
    }

    /** Captura de tela: espera o diálogo estabilizar e clica só no botão positivo. */
    static void autoAcceptProjection(long ms, long delayMs) {
        projectionMode = true; debugMode = false; permMode = false;
        autoAcceptNotBefore = System.currentTimeMillis() + delayMs;
        autoAcceptUntil = System.currentTimeMillis() + ms;
        final RemoteAccessibility s = instance;
        if (s != null) s.scheduleScan(delayMs + 100);
    }

    /** Diálogo de autorização do ADB: marca "sempre permitir" e confirma. */
    static void autoAcceptDebug(long ms) {
        projectionMode = false; debugMode = true; permMode = false;
        autoAcceptNotBefore = System.currentTimeMillis() + 800;
        autoAcceptUntil = System.currentTimeMillis() + ms;
        final RemoteAccessibility s = instance;
        if (s != null) s.scheduleScan(900);
    }

    /** Telas de permissão (instalar de fontes desconhecidas, arquivos): liga a chave / toca em Permitir. */
    static void autoAcceptPerm(long ms) {
        projectionMode = false; debugMode = false; permMode = true;
        autoAcceptNotBefore = System.currentTimeMillis() + 900;
        autoAcceptUntil = System.currentTimeMillis() + ms;
        final RemoteAccessibility s = instance;
        if (s != null) s.scheduleScan(1000);
    }
    private static final String[] PERM_WORDS = { "permitir", "allow", "permitir sempre", "sempre permitir", "allow all the time", "ok" };
    private static final String[] PERM_TOGGLE = { "permitir desta fonte", "allow from this source", "permitir dessa fonte", "fontes desconhecidas", "unknown sources", "permitir", "allow" };

    static void cancelAutoAccept() { autoAcceptUntil = 0; projectionMode = false; debugMode = false; permMode = false; }

    // ---------- caminho guiado nas Configurações (ex.: Permissões → Armazenamento → Permitir) ----------
    interface WalkDone { void done(boolean ok); }
    private static String[][] walkSteps;
    private static int walkIdx, walkMiss;
    private static long walkUntil, walkNotBefore;
    private static WalkDone walkDone;
    private static final Handler wh = new Handler(Looper.getMainLooper());

    /** Toca, um por vez, no primeiro item de cada passo (textos possíveis em ordem de preferência). */
    static void walk(String[][] steps, long ms, WalkDone done) {
        walkSteps = steps; walkIdx = 0; walkMiss = 0; walkDone = done;
        long now = System.currentTimeMillis();
        walkUntil = now + ms; walkNotBefore = now + 1500;
        wh.removeCallbacks(walkTick);
        wh.postDelayed(walkTick, 1600);
    }
    private static void endWalk(boolean ok) {
        wh.removeCallbacks(walkTick);
        WalkDone d = walkDone; walkDone = null; walkSteps = null;
        if (d != null) try { d.done(ok); } catch (Throwable ignored) {}
    }
    private static final Runnable walkTick = new Runnable() { public void run() {
        if (walkSteps == null) return;
        long now = System.currentTimeMillis();
        RemoteAccessibility s = instance;
        if (s == null || now > walkUntil) { Diag.event("permissões: caminho parou no passo " + (walkIdx + 1)); endWalk(false); return; }
        if (now < walkNotBefore) { wh.postDelayed(this, walkNotBefore - now + 50); return; }
        int r;
        try { r = s.walkStep(walkSteps[walkIdx]); } catch (Throwable t) { r = 0; }
        if (r == 2 || (r == 1 && walkIdx == walkSteps.length - 1)) { endWalk(true); return; }
        if (r == 1) { walkIdx++; walkMiss = 0; walkNotBefore = System.currentTimeMillis() + 1300; wh.postDelayed(this, 1350); return; }
        walkMiss++;
        wh.postDelayed(this, 700);
    }};

    /** 0 = não achou; 1 = tocou no item (vai pro próximo passo); 2 = já estava ligado / chave ligada (acabou). */
    private int walkStep(String[] words) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        AccessibilityNodeInfo scroller = null;
        for (AccessibilityNodeInfo root : settingsRoots()) {
            collect(root, all, 0);
        }
        for (AccessibilityNodeInfo n : all) if (scroller == null && n.isScrollable()) scroller = n;
        for (int pass = 0; pass < 2; pass++) {
            for (String w : words) {
                for (AccessibilityNodeInfo n : all) {
                    if (!n.isVisibleToUser()) continue;
                    CharSequence t = n.getText();
                    if (t == null) t = n.getContentDescription();
                    if (t == null) continue;
                    String x = t.toString().trim().toLowerCase(Locale.ROOT);
                    if (pass == 0 ? !x.equals(w) : !(x.startsWith(w + " ") || x.startsWith(w + ","))) continue;
                    // a própria linha (ou um item dela) é uma chave: liga e acaba
                    AccessibilityNodeInfo row = n;
                    for (int up = 0; up < 3 && row != null && !row.isClickable(); up++) row = row.getParent();
                    AccessibilityNodeInfo sw = n.isCheckable() ? n : (row != null ? firstCheckable(row, 0) : null);
                    if (sw != null) {
                        if (sw.isChecked()) return 2;
                        AccessibilityNodeInfo tgt = row != null ? row : sw;
                        if (tgt.performAction(AccessibilityNodeInfo.ACTION_CLICK) || sw.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return 2;
                        continue;
                    }
                    if (row != null && row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return 1;
                }
            }
        }
        // não achou: a lista pode estar mais embaixo
        if (scroller != null && walkMiss % 3 == 2) scroller.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
        return 0;
    }
    private static AccessibilityNodeInfo firstCheckable(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 6) return null;
        if (n.isCheckable()) return n;
        for (int i = 0; i < n.getChildCount(); i++) { AccessibilityNodeInfo r = firstCheckable(n.getChild(i), depth + 1); if (r != null) return r; }
        return null;
    }
    private List<AccessibilityNodeInfo> settingsRoots() {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active != null && isSettingsPkg(active.getPackageName())) out.add(active);
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && isSettingsPkg(r.getPackageName()) && (active == null || !r.equals(active))) out.add(r);
            }
        } catch (Exception ignored) {}
        return out;
    }
    private static boolean isSettingsPkg(CharSequence p) {
        if (p == null) return false;
        String x = p.toString();
        return x.contains("settings") || x.contains("permissioncontroller") || x.contains("packageinstaller");
    }

    // ---------- Google TV: "Modo somente apps" (Configurações › Contas e login › conta › Modo somente apps) ----------
    interface Result { void done(boolean ok, String msg); }
    private static int aoStep, aoTries;
    private static boolean aoWant;
    private static long aoUntil;
    private static Result aoCb;
    private static final String[] AO_ACCOUNTS = { "contas e login", "accounts & sign-in", "accounts and sign-in", "accounts & sign in", "cuentas y acceso", "contas e acesso" };
    private static final String[] AO_ITEM = { "modo somente apps", "apps only mode", "apps-only mode", "modo solo aplicaciones", "modo solo apps" };
    private static final String[] AO_ON = { "ativado", "on", "activado", "ligado" };
    private static final String[] AO_OFF = { "desativado", "off", "desactivado", "desligado" };
    private static final String[] AO_CONFIRM = { "ativar", "turn on", "activar", "ligar", "continuar", "continue" };

    /** Liga/desliga o Modo somente apps do Google TV pelas telas de Configurações (sem ADB). */
    static void appsOnlyMode(Context c, boolean want, Result cb) {
        if (instance == null) { cb.done(false, "precisa do controle ligado"); return; }
        wh.removeCallbacks(aoTick);
        aoWant = want; aoCb = cb; aoStep = 1; aoTries = 0;
        aoUntil = System.currentTimeMillis() + 50000;
        startActivityAny(c, new Intent(android.provider.Settings.ACTION_SETTINGS));
        wh.postDelayed(aoTick, 2200);
    }
    private static void aoEnd(boolean ok, String msg) {
        wh.removeCallbacks(aoTick);
        Result cb = aoCb; aoCb = null; aoStep = 0;
        Diag.event("modo somente apps: " + msg);
        final RemoteAccessibility s = instance;
        if (s != null) wh.postDelayed(new Runnable() { public void run() { s.performGlobalAction(GLOBAL_ACTION_HOME); } }, 600);
        if (cb != null) try { cb.done(ok, msg); } catch (Throwable ignored) {}
    }
    private static void aoNext(int step, long delay) { aoStep = step; aoTries = 0; wh.postDelayed(aoTick, delay); }
    private static final Runnable aoTick = new Runnable() { public void run() {
        RemoteAccessibility s = instance;
        if (aoStep == 0) return;
        if (s == null) { aoEnd(false, "o controle caiu no meio"); return; }
        if (System.currentTimeMillis() > aoUntil) { aoEnd(false, aoFail()); return; }
        try { s.aoRun(); } catch (Throwable t) { aoTries++; wh.postDelayed(this, 800); }
    }};
    private static String aoFail() {
        switch (aoStep) {
            case 1: return "não achei “Contas e login” nas Configurações (esta TV não é Google TV?)";
            case 2: return "não achei a conta Google em Contas e login (TV sem conta?)";
            case 3: case 4: return "não achei “Modo somente apps” na conta (esta TV/versão não tem essa opção)";
            case 5: return "a confirmação “Ativar” não apareceu";
            default: return "não consegui confirmar se mudou; confira na TV";
        }
    }
    private void aoRun() {
        List<AccessibilityNodeInfo> all = aoNodes();
        AccessibilityNodeInfo n;
        switch (aoStep) {
            case 1:
                n = findText(all, AO_ACCOUNTS, false);
                if (n != null && clickRow(n)) { aoNext(2, 1800); return; }
                if (n != null && aoTries % 3 == 2 && okKey()) { aoNext(2, 1800); return; }
                break;
            case 2: {
                AccessibilityNodeInfo mail = null;
                for (AccessibilityNodeInfo x : all) {
                    CharSequence t = x.getText();
                    if (t != null && x.isVisibleToUser() && t.toString().matches("(?s)\\s*[^\\s@,]+@[^\\s@,]+\\.[^\\s@,]+\\s*")) { mail = x; break; }
                }
                if (mail != null && clickRow(mail)) { aoNext(3, 1800); return; }
                if (mail != null && aoTries % 3 == 2 && okKey()) { aoNext(3, 1800); return; }
                break;
            }
            case 3:
                n = findText(all, AO_ITEM, true);
                if (n != null) {
                    AccessibilityNodeInfo row = clickable(n);
                    if (row != null) { row.performAction(AccessibilityNodeInfo.ACTION_FOCUS); aoNext(4, 1000); return; }
                }
                if (aoTries % 2 == 1) scrollAny(all);
                break;
            case 4: {
                int state = aoState(all);
                if (state != 0) {
                    boolean isOn = state > 0;
                    if (isOn == aoWant) { aoEnd(true, isOn ? "já estava ligado ✓" : "já estava desligado ✓"); return; }
                    n = findText(all, AO_ITEM, true);
                    AccessibilityNodeInfo row = n == null ? null : clickable(n);
                    if (row != null && row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { aoNext(aoWant ? 5 : 6, 1800); return; }
                } else if (aoTries >= 3) { aoNext(3, 300); return; } // foco não foi pra linha: tenta de novo
                break;
            }
            case 5:
                n = findText(all, AO_CONFIRM, false);
                if (n != null && clickRow(n)) { aoNext(6, 2500); return; }
                // pode já ter voltado direto para a tela da conta (sem confirmação)
                if (aoTries >= 3 && aoState(all) > 0) { aoEnd(true, "ligado ✓"); return; }
                break;
            case 6: {
                int state = aoState(all);
                if (state != 0 && (state > 0) == aoWant) { aoEnd(true, aoWant ? "ligado ✓" : "desligado ✓"); return; }
                if (aoTries == 2 || aoTries == 5) { n = findText(all, AO_ITEM, true); AccessibilityNodeInfo row = n == null ? null : clickable(n); if (row != null) row.performAction(AccessibilityNodeInfo.ACTION_FOCUS); }
                break;
            }
        }
        aoTries++;
        wh.postDelayed(aoTick, 800);
    }
    /** 1 = ligado, -1 = desligado, 0 = não sei (o quadro da direita mostra o estado do item focado). */
    private static int aoState(List<AccessibilityNodeInfo> all) {
        int titles = 0; boolean on = false, off = false;
        for (AccessibilityNodeInfo x : all) {
            String t = txt(x);
            for (String w : AO_ITEM) if (t.equals(w)) titles++;
            for (String w : AO_ON) if (t.equals(w)) on = true;
            for (String w : AO_OFF) if (t.equals(w)) off = true;
        }
        if (titles < 2 || on == off) return 0; // título só aparece 2x quando o item está focado (linha + quadro da direita)
        return on ? 1 : -1;
    }
    private List<AccessibilityNodeInfo> aoNodes() {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        AccessibilityNodeInfo a = getRootInActiveWindow();
        if (a != null) roots.add(a);
        try { for (AccessibilityWindowInfo w : getWindows()) { AccessibilityNodeInfo r = w.getRoot(); if (r != null && (a == null || !r.equals(a))) roots.add(r); } } catch (Exception ignored) {}
        for (AccessibilityNodeInfo r : roots) {
            CharSequence p = r.getPackageName();
            String ps = p == null ? "" : p.toString();
            if (ps.equals(getPackageName()) || ps.contains("systemui")) continue;
            collect(r, all, 0);
        }
        return all;
    }
    private static String txt(AccessibilityNodeInfo x) {
        CharSequence t = x.getText();
        if (t == null) t = x.getContentDescription();
        return t == null ? "" : t.toString().trim().toLowerCase(Locale.ROOT);
    }
    /** Primeiro nó visível com o texto (exato; com prefixo=true aceita "texto, resumo"). */
    private static AccessibilityNodeInfo findText(List<AccessibilityNodeInfo> all, String[] words, boolean prefix) {
        for (String w : words) for (AccessibilityNodeInfo x : all) {
            if (!x.isVisibleToUser()) continue;
            String t = txt(x);
            if (t.equals(w) || (prefix && t.startsWith(w + ","))) return x;
        }
        return null;
    }
    private static AccessibilityNodeInfo clickable(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo t = n;
        for (int up = 0; up < 4 && t != null && !t.isClickable(); up++) t = t.getParent();
        return t != null && t.isClickable() ? t : null;
    }
    /** Telas de TV (leanback) só abrem o item que está focado: foca primeiro e clica no próximo ciclo. */
    private static boolean clickRow(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo t = clickable(n);
        if (t == null) return false;
        if (t.isFocusable() && !t.isFocused()) { t.performAction(AccessibilityNodeInfo.ACTION_FOCUS); return false; }
        return t.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }
    /** Com o Modo avançado: aperta OK de verdade no item focado (algumas telas ignoram o clique da acessibilidade). */
    private static boolean okKey() {
        if (!AdbShell.isReady() || instance == null) return false;
        AdbShell.get(instance).run("input keyevent 23");
        Diag.event("modo somente apps: clique não entrou no passo " + aoStep + ", usei OK pelo Modo avançado");
        return true;
    }
    private static void scrollAny(List<AccessibilityNodeInfo> all) {
        for (AccessibilityNodeInfo x : all) if (x.isScrollable() && x.isVisibleToUser()) { x.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD); }
    }

    // ---------- Google Play Protect: chave "Verificar apps com o Play Protect" ----------
    private static int ppStep, ppTries, ppClicks;
    private static boolean ppWant;
    private static long ppUntil;
    private static Result ppCb;
    private static final String[] PP_CONFIRM_OFF = { "desativar", "desligar", "turn off", "desactivar", "ok", "aceptar" };
    private static final String[] PP_CONFIRM_ON = { "ativar", "ligar", "turn on", "activar", "ok", "aceptar" };

    /** Abre a tela do Play Protect e liga/desliga a chave de verificação pela acessibilidade. */
    static void playProtectSwitch(Context c, boolean wantOn, Result cb) {
        if (instance == null) { cb.done(false, "precisa do controle ligado"); return; }
        wh.removeCallbacks(ppTick);
        ppWant = wantOn; ppCb = cb; ppStep = 1; ppTries = 0; ppClicks = 0;
        ppUntil = System.currentTimeMillis() + 35000;
        if (!PlayProtect.openScreen(c)) { ppEnd(false, "não achei a tela do Play Protect neste aparelho"); return; }
        wh.postDelayed(ppTick, 2500);
    }
    private static void ppEnd(boolean ok, String msg) {
        wh.removeCallbacks(ppTick);
        Result cb = ppCb; ppCb = null; ppStep = 0;
        Diag.event("play protect (tela): " + msg);
        final RemoteAccessibility s = instance;
        if (s != null) wh.postDelayed(new Runnable() { public void run() { s.performGlobalAction(GLOBAL_ACTION_HOME); } }, 700);
        if (cb != null) try { cb.done(ok, msg); } catch (Throwable ignored) {}
    }
    private static final Runnable ppTick = new Runnable() { public void run() {
        RemoteAccessibility s = instance;
        if (ppStep == 0) return;
        if (s == null) { ppEnd(false, "o controle caiu no meio"); return; }
        if (System.currentTimeMillis() > ppUntil) { ppEnd(false, ppClicks > 0 ? "toquei na chave mas não confirmou; confira na TV" : "não achei a chave de verificação na tela do Play Protect"); return; }
        long next = 800;
        try { next = s.ppRun(); } catch (Throwable t) { ppTries++; }
        if (ppStep != 0) wh.postDelayed(this, next);
    }};
    private static boolean isPpSwitchText(String t) {
        if (t.contains("melhorar") || t.contains("improve") || t.contains("mejorar")) return false;
        if (t.contains("play protect")) return t.contains("verific") || t.contains("scan") || t.contains("analis") || t.contains("analiz")
                || t.contains("examin") || t.contains("escane") || t.contains("buscar");
        return t.equals("verificar apps") || t.equals("verify apps") || t.startsWith("verificar apps,") || t.startsWith("verify apps,");
    }
    /** Retorna o atraso até o próximo passo. */
    private long ppRun() {
        List<AccessibilityNodeInfo> all = aoNodes();
        // diálogo de confirmação ("Desativar o Play Protect?")
        if (ppClicks > 0) {
            for (AccessibilityNodeInfo x : all) {
                if (!x.isVisibleToUser() || x.isCheckable()) continue;
                String t = txt(x);
                for (String w : ppWant ? PP_CONFIRM_ON : PP_CONFIRM_OFF) if (t.equals(w)) {
                    AccessibilityNodeInfo row = clickable(x);
                    if (row != null && row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return 1500;
                }
            }
        }
        AccessibilityNodeInfo label = null;
        for (AccessibilityNodeInfo x : all) if (x.isVisibleToUser() && isPpSwitchText(txt(x))) { label = x; break; }
        if (label == null) {
            ppTries++;
            // tela do Play Protect da Play Store: a engrenagem (Configurações) leva às chaves
            if (ppTries % 3 == 2) for (AccessibilityNodeInfo x : all) {
                String t = txt(x);
                if (x.isVisibleToUser() && (t.equals("configurações") || t.equals("configuracoes") || t.equals("settings") || t.equals("configuración") || t.equals("ajustes"))) {
                    AccessibilityNodeInfo row = clickable(x);
                    if (row != null && row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return 1800;
                }
            }
            if (ppTries % 4 == 3) scrollAny(all);
            return 800;
        }
        AccessibilityNodeInfo row = clickable(label);
        AccessibilityNodeInfo sw = label.isCheckable() ? label : null;
        for (AccessibilityNodeInfo p = row != null ? row : label.getParent(); sw == null && p != null; ) { sw = firstCheckable(p, 0); if (sw != null) break; p = p.getParent(); if (p == null || p.getChildCount() > 12) break; }
        if (sw != null && sw.isChecked() == ppWant) { ppEnd(true, ppClicks > 0 ? (ppWant ? "ligado ✓" : "desligado ✓") : (ppWant ? "já estava ligado ✓" : "já estava desligado ✓")); return 0; }
        if (sw == null && ppClicks > 0 && ppTries > 6) { ppEnd(true, "toquei na chave (a tela não mostra se ficou ligada); confira na TV"); return 0; }
        if (ppClicks >= 3) { ppTries++; return 1000; }
        AccessibilityNodeInfo tgt = row != null ? row : sw;
        if (tgt == null) { ppTries++; return 800; }
        if (tgt.isFocusable() && !tgt.isFocused() && ppTries % 2 == 0) { tgt.performAction(AccessibilityNodeInfo.ACTION_FOCUS); ppTries++; return 600; }
        if (tgt.performAction(AccessibilityNodeInfo.ACTION_CLICK) || (sw != null && sw.performAction(AccessibilityNodeInfo.ACTION_CLICK))) { ppClicks++; ppTries = 0; return 1500; }
        ppTries++;
        return 800;
    }

    /** Sai das Configurações que o app abriu (Voltar até sair, no máximo 4 vezes). */
    static void leaveSettings() { leaveSettings(4); }
    private static void leaveSettings(final int left) {
        final RemoteAccessibility s = instance;
        if (s == null || left <= 0) return;
        AccessibilityNodeInfo r = s.getRootInActiveWindow();
        if (r == null || !isSettingsPkg(r.getPackageName())) return;
        s.performGlobalAction(GLOBAL_ACTION_BACK);
        wh.postDelayed(new Runnable() { public void run() { leaveSettings(left - 1); } }, 700);
    }

    /** Abre uma Activity usando o contexto da acessibilidade (isento do bloqueio de background do Android 10+). */
    static void startActivityAny(Context fallback, Intent i) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            if (instance != null) instance.startActivity(i); else fallback.startActivity(i);
        } catch (Exception e) {
            try { fallback.startActivity(i); } catch (Exception e2) { AgentService.status("error", "Não consegui abrir: " + e2.getMessage()); }
        }
    }

    @Override protected void onServiceConnected() {
        instance = this;
        try { AccGuard.connected(); } catch (Throwable ignored) {}
        try { AgentService.start(this); } catch (Throwable ignored) {}
        try { AgentService.accChanged(true); } catch (Throwable ignored) {}
    }

    @Override public void onDestroy() {
        if (instance == this) { instance = null; gone("destruído"); }
        super.onDestroy();
    }
    @Override public boolean onUnbind(Intent intent) {
        if (instance == this) { instance = null; gone("desvinculado"); }
        return super.onUnbind(intent);
    }
    private void gone(String why) {
        try { AccGuard.lost(why); AgentService.accChanged(false); } catch (Throwable ignored) {}
    }
    @Override public void onInterrupt() {}

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        try {
            if (System.currentTimeMillis() < autoAcceptUntil) scheduleScan(300);
            int t = e.getEventType();
            if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) try { Launcher.onWindow(this, e); } catch (Throwable ignored) {}
            if (t == AccessibilityEvent.TYPE_VIEW_FOCUSED || t == AccessibilityEvent.TYPE_VIEW_SELECTED
                    || t == AccessibilityEvent.TYPE_VIEW_SCROLLED || t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                h.removeCallbacks(focusPush); h.postDelayed(focusPush, 140);
            }
            if (t == AccessibilityEvent.TYPE_VIEW_FOCUSED || t == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                    || t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                h.removeCallbacks(imeCheck); h.postDelayed(imeCheck, 350);
            }
            if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || t == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                h.removeCallbacks(protectCheck); h.postDelayed(protectCheck, 120);
            }
        } catch (Throwable ignored) {}
    }

    // ---------- proteção contra desinstalação ----------
    private long protectCooldown = 0;
    private final Runnable protectCheck = new Runnable() { public void run() { try { checkUninstall(); } catch (Throwable ignored) {} } };

    /** Se a tela de "Desinstalar?" de um app protegido aparecer, cancela antes de confirmar. */
    private void checkUninstall() {
        if (!Protect.on(this)) return;
        long now = System.currentTimeMillis();
        if (now < protectCooldown) return;

        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active == null) return;
        CharSequence apk = active.getPackageName();
        String ap = apk == null ? "" : apk.toString();
        // a confirmação de desinstalar vem do instalador de pacotes ou das Configurações (Google TV)
        boolean installer = ap.contains("packageinstaller");
        boolean settings = ap.contains(".settings") || ap.equals("com.android.settings") || ap.equals("com.android.tv.settings");
        if (!installer && !settings) return;

        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(active, all, 0);
        StringBuilder sb = new StringBuilder();
        for (AccessibilityNodeInfo n : all) {
            CharSequence tx = n.getText();
            if (tx == null) tx = n.getContentDescription();
            if (tx != null) sb.append(tx).append('\n');
        }
        String screen = sb.toString().toLowerCase(Locale.ROOT);

        boolean isUninstall = false;
        for (String w : UNINSTALL_HINTS) if (screen.contains(w)) { isUninstall = true; break; }
        if (!isUninstall) return;
        for (String w : INSTALL_HINTS) if (screen.contains(w)) return; // é instalação/atualização: deixa passar
        // numa tela de Configurações só age se for mesmo um diálogo de confirmação (tem botão cancelar/voltar)
        if (settings && !installer) {
            boolean dialog = false;
            for (AccessibilityNodeInfo n : all) if (matches(n, CANCEL_WORDS)) { dialog = true; break; }
            if (!dialog) return;
        }

        String target = null;
        for (String lab : Protect.labels(this)) if (!lab.isEmpty() && screen.contains(lab)) { target = lab; break; }
        if (target == null) return; // não é um app protegido

        protectCooldown = now + 2000;
        boolean clicked = false;
        // 1º: botão negativo padrão (android:id/button2); 2º: qualquer "Cancelar/Voltar"
        for (AccessibilityNodeInfo n : all) {
            String vid = n.getViewIdResourceName();
            if (vid != null && vid.endsWith("/button2") && n.isEnabled() && n.isVisibleToUser()) {
                AccessibilityNodeInfo t = clickable(n);
                if (t != null && t.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { clicked = true; break; }
            }
        }
        if (!clicked) for (AccessibilityNodeInfo n : all) {
            if (!n.isEnabled() || !n.isVisibleToUser() || !matches(n, CANCEL_WORDS)) continue;
            AccessibilityNodeInfo t = clickable(n);
            if (t != null && t.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { clicked = true; break; }
        }
        if (!clicked) performGlobalAction(GLOBAL_ACTION_BACK);
        final String ft = target;
        // garantia: se a tela de desinstalar ainda estiver na frente, volta de novo
        h.postDelayed(new Runnable() { public void run() {
            try {
                AccessibilityNodeInfo r = getRootInActiveWindow();
                String p = r == null || r.getPackageName() == null ? "" : r.getPackageName().toString();
                if (p.contains("packageinstaller")) performGlobalAction(GLOBAL_ACTION_BACK);
            } catch (Throwable ignored) {}
        }}, 450);
        Diag.event("proteção: bloqueou desinstalar (" + ft + ")");
        try { showMessage("Este aplicativo é protegido pelo suporte TechSolutions e não pode ser desinstalado."); } catch (Throwable ignored) {}
        AgentService.status("info", "Bloqueei uma tentativa de desinstalar um app protegido nesta TV.");
    }

    // ---------- teclado da TV aberto? (o painel abre a digitação pelo teclado do computador) ----------
    static volatile boolean imeOpen = false;
    static volatile String imeHint = "", imeText = "";
    private final Runnable imeCheck = new Runnable() { public void run() {
        try {
            boolean kb = false;
            try { for (AccessibilityWindowInfo w : getWindows()) if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) { kb = true; break; } } catch (Throwable ignored) {}
            AccessibilityNodeInfo f = null;
            try { f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT); } catch (Throwable ignored) {}
            boolean edit = f != null && f.isEditable();
            boolean open = kb || edit;
            String hint = "", text = "";
            if (edit) {
                CharSequence hs = android.os.Build.VERSION.SDK_INT >= 26 ? f.getHintText() : null;
                if (hs == null) hs = f.getContentDescription();
                if (hs == null) { CharSequence id = f.getViewIdResourceName(); if (id != null) hs = id.toString().replaceAll(".*/", "").replace('_', ' '); }
                hint = hs == null ? "" : hs.toString();
                if (!f.isPassword() && f.getText() != null) text = f.getText().toString();
                if (text.equals(hint)) text = "";
            }
            if (open != imeOpen || !hint.equals(imeHint)) {
                imeOpen = open; imeHint = hint; imeText = text;
                AgentService.imeChanged();
            }
        } catch (Throwable ignored) {}
    }};

    // ---------- mensagem do suporte por cima de qualquer app ----------
    private View msgView;
    private final Runnable msgHide = new Runnable() { public void run() { hideMessage(); } };
    boolean showMessage(final String text) {
        final boolean[] ok = { false };
        final Object lock = new Object();
        h.post(new Runnable() { public void run() {
            try {
                hideMessage();
                android.view.WindowManager wm = (android.view.WindowManager) getSystemService(WINDOW_SERVICE);
                View card = MessageActivity.card(RemoteAccessibility.this, text);
                int w = Math.min(getResources().getDisplayMetrics().widthPixels - Ui.dp(RemoteAccessibility.this, 40), Ui.dp(RemoteAccessibility.this, 720));
                android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(w,
                        android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                        android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        android.graphics.PixelFormat.TRANSLUCENT);
                lp.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
                lp.y = Ui.dp(RemoteAccessibility.this, 36);
                wm.addView(card, lp);
                msgView = card;
                h.removeCallbacks(msgHide);
                h.postDelayed(msgHide, MessageActivity.duration(text));
                ok[0] = true;
            } catch (Throwable e) { ok[0] = false; }
            synchronized (lock) { lock.notifyAll(); }
        }});
        if (Looper.myLooper() == Looper.getMainLooper()) return true; // não dá para esperar na própria thread
        synchronized (lock) { try { lock.wait(1500); } catch (InterruptedException ignored) {} }
        return ok[0];
    }
    private void hideMessage() {
        if (msgView == null) return;
        try { ((android.view.WindowManager) getSystemService(WINDOW_SERVICE)).removeView(msgView); } catch (Throwable ignored) {}
        msgView = null;
    }

    private final Runnable focusPush = new Runnable() { public void run() { try { AgentService.focusMoved(); } catch (Throwable ignored) {} } };

    private boolean scanPending = false;
    private void scheduleScan(long delay) {
        if (scanPending) return;
        scanPending = true;
        h.postDelayed(new Runnable() { public void run() {
            scanPending = false;
            long now = System.currentTimeMillis();
            if (now >= autoAcceptUntil) return;
            if (now < autoAcceptNotBefore) { scheduleScan(autoAcceptNotBefore - now + 50); return; }
            boolean clicked;
            try { clicked = scanAndAccept(); } catch (Throwable t) { clicked = false; }
            if (clicked && (projectionMode || debugMode)) { cancelAutoAccept(); return; }
            if (clicked && permMode) { cancelAutoAccept(); return; } // um clique só no diálogo de captura
            scheduleScan(clicked ? 1500 : 700);
        }}, delay);
    }

    private boolean scanAndAccept() {
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        try {
            for (AccessibilityWindowInfo w : getWindows()) { AccessibilityNodeInfo r = w.getRoot(); if (r != null) roots.add(r); }
        } catch (Exception ignored) {}
        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active != null) roots.add(active);
        for (AccessibilityNodeInfo r : roots) {
            CharSequence pkg = r.getPackageName();
            if (pkg == null) continue;
            String p = pkg.toString();
            if (p.equals(getPackageName())) continue;
            boolean installer = p.contains("packageinstaller") || p.contains("permissioncontroller");
            boolean system = p.contains("systemui") || p.equals("android") || p.contains("mediaprojection");
            if (permMode) {
                if (!(installer || p.contains("settings"))) continue;
                if (acceptPerm(r)) return true;
                continue;
            }
            if (debugMode) {
                if (!(system || p.contains("settings"))) continue;
                if (acceptIn(r, DEBUG_WORDS)) return true;
                continue;
            }
            if (!projectionMode && (installer || p.equals("com.android.vending") || p.equals("com.google.android.gms")) && acceptPlayProtect(r)) return true;
            if (projectionMode ? !system : !installer) continue;
            if (acceptIn(r, projectionMode ? PROJECTION_WORDS : INSTALL_WORDS)) return true;
        }
        return false;
    }

    private boolean acceptIn(AccessibilityNodeInfo root, String[] words) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all, 0);
        if (debugMode) {
            boolean isDebugDialog = false;
            for (AccessibilityNodeInfo n : all) {
                CharSequence t = n.getText();
                if (t == null) continue;
                String x = t.toString().toLowerCase(Locale.ROOT);
                if (x.contains("depura") || x.contains("debug") || x.contains("rsa")) { isDebugDialog = true; break; }
            }
            if (!isDebugDialog) return false;
            for (AccessibilityNodeInfo n : all) {
                if (!n.isCheckable() || n.isChecked()) continue;
                CharSequence t = n.getText();
                String x = t == null ? "" : t.toString().toLowerCase(Locale.ROOT);
                for (String w : DEBUG_CHECK) if (x.contains(w)) { n.performAction(AccessibilityNodeInfo.ACTION_CLICK); break; }
            }
        }
        if (projectionMode) {
            // marca "não mostrar novamente" (Android < 10 lembra o consentimento)
            for (AccessibilityNodeInfo n : all)
                if (n.isCheckable() && !n.isChecked() && matches(n, CHECKBOX)) n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
        // 1º: botão positivo padrão (android:id/button1) com texto conhecido; 2º: qualquer botão com texto conhecido
        for (int pass = 0; pass < 2; pass++) {
            for (AccessibilityNodeInfo n : all) {
                if (!n.isEnabled() || !n.isVisibleToUser() || n.isCheckable()) continue;
                String vid = n.getViewIdResourceName();
                boolean positiveId = vid != null && (vid.endsWith("/button1") || vid.endsWith("/ok_button") || vid.endsWith("/done_button"));
                if (pass == 0 && !positiveId) continue;
                if (!matches(n, words)) continue;
                String cls = n.getClassName() == null ? "" : n.getClassName().toString();
                if (cls.contains("Spinner")) continue;
                AccessibilityNodeInfo target = n;
                for (int up = 0; up < 2 && target != null && !target.isClickable(); up++) target = target.getParent();
                if (target == null || !target.isClickable()) continue;
                if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            }
        }
        return false;
    }

    // Diálogo do Play Protect na hora de instalar ("Bloqueado pelo Play Protect" / "Enviar app para verificação?")
    private static final String[] PP_INSTALL = { "instalar mesmo assim", "instalar assim mesmo", "instalar de qualquer forma", "instalar de qualquer maneira",
            "install anyway", "instalar de todos modos", "instalar igualmente", "instalar sem verificar", "install without scanning", "instalar sin analizar" };
    private static final String[] PP_NOSEND = { "não enviar", "nao enviar", "don't send", "dont send", "no enviar" };
    private static final String[] PP_MORE = { "mais detalhes", "more details", "más detalles", "mas detalles", "detalhes", "details" };
    /** Durante uma instalação pelo painel: passa pelo aviso do Play Protect (nunca toca em "OK"/"Desinstalar", que cancelam). */
    private boolean acceptPlayProtect(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all, 0);
        boolean pp = false;
        for (AccessibilityNodeInfo n : all) {
            CharSequence t = n.getText();
            if (t != null && t.toString().toLowerCase(Locale.ROOT).contains("play protect")) { pp = true; break; }
        }
        if (!pp) return false;
        String[][] passes = { PP_INSTALL, PP_NOSEND, PP_MORE };
        for (String[] words : passes) {
            for (AccessibilityNodeInfo n : all) {
                if (!n.isEnabled() || !n.isVisibleToUser() || !matches(n, words)) continue;
                AccessibilityNodeInfo t = n;
                for (int up = 0; up < 3 && t != null && !t.isClickable(); up++) t = t.getParent();
                if (t != null && t.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    Diag.event("play protect: toquei em \u201c" + n.getText() + "\u201d na instalação");
                    return true;
                }
            }
        }
        return false;
    }

    /** Liga a chave "Permitir desta fonte" (e volta), ou toca em "Permitir" no diálogo de permissão. */
    private boolean acceptPerm(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all, 0);
        for (AccessibilityNodeInfo n : all) {
            if (!n.isCheckable() || !n.isEnabled() || !n.isVisibleToUser()) continue;
            String label = labelOf(n);
            boolean match = false;
            for (String w : PERM_TOGGLE) if (label.contains(w)) { match = true; break; }
            if (!match) continue;
            if (n.isChecked()) { // já ligado: só volta
                h.postDelayed(new Runnable() { public void run() { performGlobalAction(GLOBAL_ACTION_BACK); } }, 600);
                return true;
            }
            AccessibilityNodeInfo t = n;
            for (int up = 0; up < 3 && t != null && !t.isClickable(); up++) t = t.getParent();
            if (t != null && t.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                h.postDelayed(new Runnable() { public void run() { performGlobalAction(GLOBAL_ACTION_BACK); } }, 900);
                return true;
            }
        }
        for (AccessibilityNodeInfo n : all) {
            if (!n.isEnabled() || !n.isVisibleToUser() || n.isCheckable() || !matches(n, PERM_WORDS)) continue;
            AccessibilityNodeInfo t = n;
            for (int up = 0; up < 2 && t != null && !t.isClickable(); up++) t = t.getParent();
            if (t != null && t.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        }
        return false;
    }
    /** Texto do item ou, se ele não tiver, do "pai" (linhas de configurações têm o título num irmão). */
    private static String labelOf(AccessibilityNodeInfo n) {
        StringBuilder b = new StringBuilder();
        if (n.getText() != null) b.append(n.getText());
        AccessibilityNodeInfo p = n.getParent();
        for (int up = 0; up < 2 && p != null; up++) {
            for (int i = 0; i < p.getChildCount(); i++) {
                AccessibilityNodeInfo c = p.getChild(i);
                if (c != null && c.getText() != null) b.append(' ').append(c.getText());
            }
            if (p.getText() != null) b.append(' ').append(p.getText());
            p = p.getParent();
        }
        return b.toString().toLowerCase(Locale.ROOT);
    }

    // ---------- digitação ----------
    // Em campo de senha o Android só devolve bolinhas (ou nada): guarda aqui o que o painel já digitou nele.
    private AccessibilityNodeInfo pwdNode;
    private String pwdText = "";

    private AccessibilityNodeInfo textField() {
        AccessibilityNodeInfo f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f == null || !f.isEditable()) f = firstEditable(getRootInActiveWindow(), 0);
        if (f != null) f.refresh(); // sem isso, digitando rápido, vem o texto antigo do cache
        return f;
    }
    /** O que já está escrito no campo (sem a dica). null = não dá para saber (senha digitada na própria TV). */
    private String written(AccessibilityNodeInfo f) {
        String cur = f.getText() == null ? "" : f.getText().toString();
        if (android.os.Build.VERSION.SDK_INT >= 26 && (f.isShowingHintText() || (f.getHintText() != null && cur.equals(f.getHintText().toString())))) cur = "";
        if (!f.isPassword()) return cur;
        boolean known = f.equals(pwdNode);
        if (android.os.Build.VERSION.SDK_INT < 26) return known ? pwdText : null;
        if (cur.isEmpty()) return "";
        if (known && pwdText.length() == cur.length()) return pwdText;
        return cur.matches("[\\u2022\\u00b7\\u25cf*]+") ? null : cur;
    }
    private boolean write(AccessibilityNodeInfo f, String text) {
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (!f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return false;
        if (f.isPassword()) { pwdNode = f; pwdText = text; }
        return true;
    }

    /** Escreve no campo de texto da TV, depois do que já está lá. */
    boolean setText(String text) {
        AccessibilityNodeInfo f = textField();
        if (f == null) return false;
        String cur = written(f);
        // Android 7: o campo vazio devolve a dica como se fosse texto, então colar é o jeito certo de não misturar os dois
        if (cur == null || (android.os.Build.VERSION.SDK_INT < 26 && !f.isPassword())) {
            AgentService.clip(this, text);
            if (f.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true;
            if (AdbShell.isReady()) return false; // quem chamou digita pelo Modo avançado
            return write(f, (cur == null ? "" : cur) + text);
        }
        if (write(f, cur + text)) return true;
        AgentService.clip(this, text);
        return f.performAction(AccessibilityNodeInfo.ACTION_PASTE);
    }

    /** Apaga a última letra do campo de texto focado. */
    boolean deleteChar() {
        AccessibilityNodeInfo f = textField();
        if (f == null) return false;
        String cur = written(f);
        if (cur == null) return false;
        if (cur.isEmpty()) return true;
        if (android.os.Build.VERSION.SDK_INT < 26 && !f.isPassword()) {
            // se for só a dica, a seleção falha e nada é apagado
            Bundle b = new Bundle();
            b.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cur.length() - 1);
            b.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cur.length());
            return f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, b) && f.performAction(AccessibilityNodeInfo.ACTION_CUT);
        }
        return write(f, cur.substring(0, cur.offsetByCodePoints(cur.length(), -1)));
    }
    /** "Enter"/pesquisar do teclado no campo focado (Android 11+). */
    boolean imeEnter() {
        if (android.os.Build.VERSION.SDK_INT < 30) return false;
        AccessibilityNodeInfo f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f == null || !f.isEditable()) return false;
        return f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
    }

    private static boolean matches(AccessibilityNodeInfo n, String[] words) {
        CharSequence t = n.getText();
        if (t == null) t = n.getContentDescription();
        if (t == null) return false;
        String s = t.toString().trim().toLowerCase(Locale.ROOT);
        for (String w : words) if (s.equals(w)) return true;
        return false;
    }

    private static void collect(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out, int depth) {
        if (n == null || depth > 40) return;
        out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), out, depth + 1);
    }

    // ---------------- comandos ----------------
    void tap(float x, float y, long ms) {
        Path p = new Path(); p.moveTo(x, y);
        dispatch(p, ms);
    }
    void swipe(float x1, float y1, float x2, float y2, long ms) {
        Path p = new Path(); p.moveTo(x1, y1); p.lineTo(x2, y2);
        dispatch(p, ms);
    }
    private void dispatch(Path p, long ms) {
        try {
            GestureDescription g = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(p, 0, Math.max(1, ms))).build();
            dispatchGesture(g, null, null);
        } catch (Exception e) { AgentService.status("error", "Gesto falhou: " + e.getMessage()); }
    }
    boolean global(int action) { return performGlobalAction(action); }

    private AccessibilityNodeInfo firstEditable(AccessibilityNodeInfo n, int d) {
        if (n == null || d > 40) return null;
        if (n.isEditable() && n.isVisibleToUser()) return n;
        for (int i = 0; i < n.getChildCount(); i++) { AccessibilityNodeInfo r = firstEditable(n.getChild(i), d + 1); if (r != null) return r; }
        return null;
    }

    /** OK/centro: clica no elemento focado; se não houver, toca no centro da tela. */
    void clickFocused(int sw, int sh) {
        AccessibilityNodeInfo f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f == null) f = findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
        if (f != null) {
            AccessibilityNodeInfo t = f;
            while (t != null && !t.isClickable()) t = t.getParent();
            if (t != null && t.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
            Rect r = new Rect(); f.getBoundsInScreen(r);
            if (!r.isEmpty()) { tap(r.exactCenterX(), r.exactCenterY(), 50); return; }
        }
        tap(sw / 2f, sh / 2f, 50);
    }

    /** Navegação D-pad: focusSearch nativo, com fallback geométrico. */
    void dpad(int dir) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        AccessibilityNodeInfo f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        List<AccessibilityNodeInfo> cand = new ArrayList<>();
        collectFocusable(root, cand, 0);
        if (f == null) {
            if (!cand.isEmpty()) cand.get(0).performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            return;
        }
        AccessibilityNodeInfo next = null;
        try { next = f.focusSearch(dir); } catch (Exception ignored) {}
        if (next != null && !next.equals(f) && next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return;

        Rect cur = new Rect(); f.getBoundsInScreen(cur);
        AccessibilityNodeInfo best = null; double bestScore = Double.MAX_VALUE;
        for (AccessibilityNodeInfo n : cand) {
            if (n.equals(f)) continue;
            Rect r = new Rect(); n.getBoundsInScreen(r);
            double dx = r.exactCenterX() - cur.exactCenterX(), dy = r.exactCenterY() - cur.exactCenterY();
            double main, cross;
            switch (dir) {
                case View.FOCUS_UP: main = -dy; cross = Math.abs(dx); break;
                case View.FOCUS_DOWN: main = dy; cross = Math.abs(dx); break;
                case View.FOCUS_LEFT: main = -dx; cross = Math.abs(dy); break;
                default: main = dx; cross = Math.abs(dy); break;
            }
            if (main <= 1) continue;
            double score = main + cross * 2.5;
            if (score < bestScore) { bestScore = score; best = n; }
        }
        if (best != null) {
            best.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        } else {
            // sem alvo: rola o container na direção
            AccessibilityNodeInfo t = f;
            int act = (dir == View.FOCUS_UP || dir == View.FOCUS_LEFT)
                    ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
            while (t != null && !t.isScrollable()) t = t.getParent();
            if (t != null) t.performAction(act);
        }
    }
    private void collectFocusable(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out, int d) {
        if (n == null || d > 40) return;
        if (n.isFocusable() && n.isVisibleToUser() && n.isEnabled()) out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collectFocusable(n.getChild(i), out, d + 1);
    }

    /** App em primeiro plano (pacote) visto pela acessibilidade. */
    String foregroundPkg() {
        AccessibilityNodeInfo a = getRootInActiveWindow();
        return a != null && a.getPackageName() != null ? a.getPackageName().toString() : "";
    }

    /**
     * Lê o layout de todas as janelas (funciona mesmo em apps que bloqueiam a imagem).
     * Cada item: [x, y, w, h, texto, flags, tipo, valor] com coordenadas em milésimos da tela.
     * flags: 1 focado, 2 clicável/focável, 4 editável, 8 marcado, 16 selecionado, 32 texto é dica, 64 marcável, 128 desativado, 256 rolável
     * tipo: 0 container, 1 texto, 2 botão, 3 imagem, 4 campo, 5 checkbox, 6 chave, 7 progresso, 8 lista, 9 barra deslizante, 10 rádio
     */
    org.json.JSONArray tree(int sw, int sh) {
        org.json.JSONArray out = new org.json.JSONArray();
        List<AccessibilityWindowInfo> wins = new ArrayList<>();
        try { wins.addAll(getWindows()); } catch (Exception ignored) {}
        java.util.Collections.sort(wins, new java.util.Comparator<AccessibilityWindowInfo>() {
            public int compare(AccessibilityWindowInfo a, AccessibilityWindowInfo b) { return a.getLayer() - b.getLayer(); }
        });
        boolean any = false;
        extraBudget = 120; // no máximo 120 perguntas novas ao app por atualização (o resto vem do cache)
        for (AccessibilityWindowInfo w : wins) {
            AccessibilityNodeInfo r = w.getRoot();
            if (r == null) continue;
            CharSequence pk = r.getPackageName();
            if (pk != null && pk.toString().equals(getPackageName())) continue;
            walkTree(r, out, sw, sh, 0); any = true;
        }
        if (!any) { AccessibilityNodeInfo a = getRootInActiveWindow(); if (a != null) walkTree(a, out, sw, sh, 0); }
        return out;
    }

    /**
     * Onde o seletor está de verdade: pergunta ao sistema (sem cache) o foco de entrada atual.
     * Se o foco estiver num container grande (lista), usa o filho selecionado/destacado dentro dele.
     */
    int[] realFocus(int sw, int sh) {
        AccessibilityNodeInfo f = null;
        try { f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT); } catch (Exception ignored) {}
        if (f != null) { try { f.refresh(); } catch (Exception ignored) {} }
        if (f == null || !f.isVisibleToUser()) {
            try { f = findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY); } catch (Exception ignored) {}
        }
        if (f == null) return null;
        Rect r = new Rect(); f.getBoundsInScreen(r);
        long area = (long) r.width() * r.height();
        if (f.getChildCount() > 0 && area > (long) sw * sh / 6) {
            AccessibilityNodeInfo c = findSelected(f, 0);
            if (c != null) { Rect cr = new Rect(); c.getBoundsInScreen(cr); if (!cr.isEmpty()) r = cr; }
        }
        if (!r.intersect(0, 0, sw, sh) || r.width() < 2 || r.height() < 2 || sw <= 0 || sh <= 0) return null;
        return new int[]{ Math.round(r.left * 1000f / sw), Math.round(r.top * 1000f / sh),
                Math.round(r.width() * 1000f / sw), Math.round(r.height() * 1000f / sh) };
    }
    private AccessibilityNodeInfo findSelected(AccessibilityNodeInfo n, int d) {
        if (n == null || d > 30) return null;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c == null) continue;
            try { c.refresh(); } catch (Exception ignored) {}
            if (c.isVisibleToUser() && (c.isFocused() || c.isSelected() || c.isAccessibilityFocused())) {
                AccessibilityNodeInfo deeper = c.getChildCount() > 0 ? findSelected(c, d + 1) : null;
                Rect a = new Rect(); c.getBoundsInScreen(a);
                if (deeper != null) { Rect b = new Rect(); deeper.getBoundsInScreen(b); if ((long) b.width() * b.height() * 3 >= (long) a.width() * a.height()) return deeper; }
                return c;
            }
            AccessibilityNodeInfo r = findSelected(c, d + 1);
            if (r != null) return r;
        }
        return null;
    }

    private static int typeOf(AccessibilityNodeInfo n) {
        String c = n.getClassName() == null ? "" : n.getClassName().toString();
        String sc = c.substring(c.lastIndexOf('.') + 1);
        if (n.isEditable() || sc.contains("EditText")) return 4;
        if (sc.contains("Switch") || sc.contains("Toggle")) return 6;
        if (sc.contains("RadioButton")) return 10;
        if (sc.contains("CheckBox") || sc.contains("CheckedTextView")) return 5;
        if (sc.contains("SeekBar") || sc.contains("Slider")) return 9;
        if (sc.contains("ProgressBar") || sc.contains("RatingBar")) return 7;
        if (sc.contains("Image")) return sc.contains("Button") ? 2 : 3;
        if (sc.contains("Button")) return 2;
        if (sc.contains("RecyclerView") || sc.contains("ListView") || sc.contains("GridView") || sc.contains("ScrollView") || sc.contains("Pager")) return 8;
        if (sc.contains("TextView") || sc.equals("Text")) return 1;
        return 0;
    }

    // cache das linhas de texto (posição exata de cada linha), para não perguntar de novo ao app a cada segundo
    private final java.util.HashMap<String, org.json.JSONArray> lineCache = new java.util.HashMap<>();
    private int extraBudget = 0;

    /**
     * Posição real de cada linha do texto na tela (Android 8+), e tamanho real da fonte (Android 11+).
     * Retorna [textSizePx, [[x,y,w,h,ini,fim], ...]] em pixels da tela, ou null se o app não informar.
     */
    private org.json.JSONArray textLayout(AccessibilityNodeInfo n, String text, Rect bounds) {
        if (android.os.Build.VERSION.SDK_INT < 26 || text.length() == 0) return null;
        String key = n.getViewIdResourceName() + "|" + bounds.toShortString() + "|" + text;
        if (lineCache.containsKey(key)) return lineCache.get(key);
        if (extraBudget-- <= 0) return null;
        org.json.JSONArray res = null;
        try {
            List<String> avail = n.getAvailableExtraData();
            float ts = -1;
            if (android.os.Build.VERSION.SDK_INT >= 30 && avail != null && avail.contains(AccessibilityNodeInfo.EXTRA_DATA_RENDERING_INFO_KEY)) {
                n.refreshWithExtraData(AccessibilityNodeInfo.EXTRA_DATA_RENDERING_INFO_KEY, new Bundle());
                android.view.accessibility.AccessibilityNodeInfo.ExtraRenderingInfo ri = n.getExtraRenderingInfo();
                if (ri != null) ts = ri.getTextSizeInPx();
            }
            org.json.JSONArray lines = new org.json.JSONArray();
            if (avail != null && avail.contains(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)) {
                int len = Math.min(text.length(), 400);
                Bundle args = new Bundle();
                args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, 0);
                args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, len);
                n.refreshWithExtraData(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY, args);
                android.os.Parcelable[] arr = n.getExtras().getParcelableArray(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY);
                if (arr != null) {
                    float lt = 0, ll = 0, lr = 0, lb = 0; int ls = -1, le = -1;
                    for (int i = 0; i < arr.length; i++) {
                        if (!(arr[i] instanceof android.graphics.RectF)) continue; // letra escondida (cortada com "...")
                        android.graphics.RectF c = (android.graphics.RectF) arr[i];
                        if (c.width() <= 0 && text.charAt(Math.min(i, text.length() - 1)) != ' ') continue;
                        boolean newLine = ls < 0 || Math.abs(c.top - lt) > (lb - lt) * 0.5f || c.left < ll - 2;
                        if (newLine) {
                            if (ls >= 0) lines.put(line(ll, lt, lr, lb, ls, le));
                            lt = c.top; lb = c.bottom; ll = c.left; lr = c.right; ls = i; le = i + 1;
                        } else {
                            lr = Math.max(lr, c.right); lb = Math.max(lb, c.bottom); lt = Math.min(lt, c.top); le = i + 1;
                        }
                    }
                    if (ls >= 0) lines.put(line(ll, lt, lr, lb, ls, le));
                }
            }
            if (ts > 0 || lines.length() > 0) res = new org.json.JSONArray().put(Math.round(ts * 10) / 10.0).put(lines);
        } catch (Exception ignored) {}
        if (lineCache.size() > 800) lineCache.clear();
        lineCache.put(key, res);
        return res;
    }
    private static org.json.JSONArray line(float l, float t, float r, float b, int s, int e) throws org.json.JSONException {
        return new org.json.JSONArray().put(Math.round(l)).put(Math.round(t)).put(Math.round(r - l)).put(Math.round(b - t)).put(s).put(e);
    }

    private void walkTree(AccessibilityNodeInfo n, org.json.JSONArray out, int sw, int sh, int d) {
        if (n == null || d > 60 || out.length() > 900) return;
        // filhos podem estar visíveis mesmo quando o pai diz que não (alguns apps): sempre desce na árvore
        if (n.isVisibleToUser()) emitNode(n, out, sw, sh);
        for (int i = 0; i < n.getChildCount(); i++) walkTree(n.getChild(i), out, sw, sh, d + 1);
    }

    private void emitNode(AccessibilityNodeInfo n, org.json.JSONArray out, int sw, int sh) {
        CharSequence real = n.getText();
        CharSequence t = real;
        boolean hint = false;
        if ((t == null || t.length() == 0) && android.os.Build.VERSION.SDK_INT >= 26 && n.getHintText() != null) { t = n.getHintText(); hint = true; }
        boolean desc = false;
        if (t == null || t.length() == 0) { t = n.getContentDescription(); desc = t != null && t.length() > 0; }
        String txt = t == null ? "" : t.toString();
        if (txt.length() > 400) txt = txt.substring(0, 400);
        int type = typeOf(n);
        boolean click = n.isClickable() || n.isFocusable() || n.isLongClickable();
        if (type == 0 && click && txt.trim().length() > 0 && n.getChildCount() == 0) type = 2;
        int flags = (click ? 2 : 0) | (n.isEditable() ? 4 : 0) | (n.isChecked() ? 8 : 0)
                | (n.isSelected() ? 16 : 0) | (hint ? 32 : 0) | (n.isCheckable() ? 64 : 0) | (n.isEnabled() ? 0 : 128)
                | (n.isScrollable() ? 256 : 0) | (desc ? 512 : 0);
        if (n.isCheckable() && type < 5) type = 5;
        int value = -1;
        AccessibilityNodeInfo.RangeInfo ri = n.getRangeInfo();
        if (ri != null && ri.getMax() > ri.getMin()) {
            value = Math.round((ri.getCurrent() - ri.getMin()) * 1000f / (ri.getMax() - ri.getMin()));
            if (type != 9) type = 7;
        }
        boolean keep = txt.trim().length() > 0 || click || type >= 2 || n.isSelected();
        if (!keep) return;
        Rect r = new Rect(); n.getBoundsInScreen(r);
        Rect full = new Rect(r);
        if (!r.intersect(0, 0, sw, sh)) r.setEmpty();
        if (r.width() <= 2 || r.height() <= 2 || sw <= 0 || sh <= 0) return;
        String vid = n.getViewIdResourceName();
        if (vid != null) vid = vid.substring(vid.indexOf('/') + 1); else vid = "";
        org.json.JSONArray layout = (real != null && real.length() > 0 && !hint) ? textLayout(n, txt, full) : null;
        try {
            out.put(new org.json.JSONArray()
                    .put(Math.round(r.left * 1000f / sw)).put(Math.round(r.top * 1000f / sh))
                    .put(Math.round(r.width() * 1000f / sw)).put(Math.round(r.height() * 1000f / sh))
                    .put(txt).put(flags).put(type).put(value)
                    .put(layout == null ? org.json.JSONObject.NULL : layout).put(vid));
        } catch (Exception ignored) {}
    }
}
