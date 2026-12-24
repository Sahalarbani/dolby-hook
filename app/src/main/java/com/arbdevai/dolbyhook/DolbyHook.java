package com.arbdevai.dolbyhook;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Handler;
import android.os.Process;
import android.os.UserHandle;

import java.util.Iterator;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Dolby Hook v0.2.0 — lengkap, bukan tambal satu-satu.
 *
 * Audit dex donor cancunf (2026-12-24): class framework Motorola
 * eksternal yang dirujuk UI com.motorola.dolby.dolbyui hanya empat:
 *   1. com.motorola.android.provider.MotorolaSettings$Secure
 *   2. com.motorola.android.provider.MotorolaSettings$Global
 *   3. com.motorola.android.checkin.provider.CheckinEventWrapper
 *   4. com.motorola.android.media.MotoAudioEffectWrapper
 * com.motorola.extensions.* berasal dari jar addon yang sudah dibawa
 * modul Magisk; SstProviderContract terdefinisi di dex UI sendiri.
 * daxService tidak merujuk class Motorola sama sekali.
 *
 * Semua titik panggil keempat class itu di-hook di wrapper UI-nya
 * sendiri, dengan nilai balik aman, supaya class asing tidak pernah
 * perlu dimuat. Scope hanya dua proses Dolby.
 */
public class DolbyHook implements IXposedHookLoadPackage {
    private static final String SVC = "com.dolby.daxservice";
    private static final String UI = "com.motorola.dolby.dolbyui";
    private static final String P = "[DolbyHook] ";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (SVC.equals(lpparam.packageName)) {
            XposedBridge.log(P + "aktif di " + SVC);
            hookRegisterReceiver(lpparam);
        } else if (UI.equals(lpparam.packageName)) {
            XposedBridge.log(P + "aktif di " + UI);
            hookMotorolaSettings(lpparam);
            hookWavesBlocked(lpparam);
            hookCheckin(lpparam);
            hookSst(lpparam);
        }
    }

    // ---- daxService: registerReceiver user ALL -> user sekarang ----
    // Bukti: SecurityException INTERACT_ACROSS_USERS_FULL (signature-only).
    private void hookRegisterReceiver(XC_LoadPackage.LoadPackageParam lp) {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                for (int i = 0; i < param.args.length; i++) {
                    if (param.args[i] instanceof UserHandle) {
                        int id = (Integer) XposedHelpers.callMethod(param.args[i], "getIdentifier");
                        if (id == -1) { // UserHandle.USER_ALL, hidden API
                            param.args[i] = Process.myUserHandle();
                            XposedBridge.log(P + "registerReceiverAsUser ALL -> current user");
                        }
                    }
                }
            }
        };
        hook(lp, "android.app.ContextImpl", "registerReceiverAsUser", hook,
                BroadcastReceiver.class, UserHandle.class, IntentFilter.class,
                String.class, Handler.class);
        hook(lp, "android.content.ContextWrapper", "registerReceiverAsUser", hook,
                BroadcastReceiver.class, UserHandle.class, IntentFilter.class,
                String.class, Handler.class);
    }

    // ---- UI: MotorolaSettings Secure/Global wrapper ----
    // getInt/getString mengembalikan nilai default pemanggil (waves_blocked
    // default 0 = tidak terblokir, terbukti dari disassembly donor).
    // getUriFor mengembalikan URI dummy yang tidak pernah berubah, supaya
    // ContentObserver terdaftar tanpa error dan tidak pernah terpicu.
    // putInt no-op sukses.
    private void hookMotorolaSettings(XC_LoadPackage.LoadPackageParam lp) {
        String secure = "com.motorola.dolby.dolbyui.core.framework.motorolasettings.MotorolaSettingsSecure";
        String global = "com.motorola.dolby.dolbyui.core.framework.motorolasettings.MotorolaSettingsGlobal";
        hook(lp, secure, "getInt", retArg(2), Context.class, String.class, int.class);
        hook(lp, secure, "putInt", ret(Boolean.TRUE), Context.class, String.class, int.class);
        hook(lp, secure, "getUriFor", dummyUri(), String.class);
        hook(lp, secure, "getSecureMotorolaSettingsUri", dummyUri(), String.class);
        hook(lp, global, "getInt", retArg(2), Context.class, String.class, int.class);
        hook(lp, global, "getString", retArg(2), Context.class, String.class, String.class);
    }

    // ---- UI: WavesBlockedMonitor ----
    // Lapisan kedua di atas MotorolaSettings: state selalu tidak terblokir.
    private void hookWavesBlocked(XC_LoadPackage.LoadPackageParam lp) {
        String waves = "com.motorola.dolby.dolbyui.common.WavesBlockedMonitor";
        hook(lp, waves, "getWavesBlockedState", ret(Boolean.FALSE));
        hook(lp, waves, "getValueFromPlatform", ret(0), String.class);
        hook(lp, waves, "startMotorolaSettingsMonitor", ret(null));
        hook(lp, waves, "removeMotorolaSettingsMonitor", ret(null));
    }

    // ---- UI: Checkin telemetri Motorola ----
    // writeCheckInAfterAndroidR memakai CheckinEventWrapper asing;
    // seluruh jalur checkin dimatikan (telemetri, bukan fungsi audio).
    private void hookCheckin(XC_LoadPackage.LoadPackageParam lp) {
        String checkin = "com.motorola.dolby.dolbyui.checkin.CheckinProcessor";
        hook(lp, checkin, "writeCheckIn", ret(Boolean.TRUE),
                Context.class, String.class, String.class, Iterator.class);
        hook(lp, checkin, "writeCheckInAfterAndroidR", ret(Boolean.TRUE),
                Context.class, String.class, String.class, Iterator.class);
        hook(lp, checkin, "writeCheckInBeforeAndroidR", ret(Boolean.TRUE),
                Context.class, String.class, String.class, Iterator.class);
        hook(lp, checkin, "handleDailyCheckinData", ret(null), Context.class);
        hook(lp, checkin, "scheduleJob", ret(null), Context.class);
    }

    // ---- UI: SST (MotoAudioEffectWrapper + provider sstservice) ----
    // SST adalah efek Motorola terpisah dari Dolby; di ROM ini class dan
    // provider-nya tidak ada. Dilaporkan selalu nonaktif, setEnable gagal
    // halus (false), release no-op. Fungsi Dolby tidak disentuh.
    private void hookSst(XC_LoadPackage.LoadPackageParam lp) {
        String sst = "com.motorola.dolby.dolbyui.sst.SSTAudioEffect";
        String sstProvider = "com.motorola.dolby.dolbyui.sst.SSTAudioEffectViaProvider";
        hook(lp, sst, "isEnabled", ret(Boolean.FALSE));
        hook(lp, sst, "setEnable", ret(Boolean.FALSE), boolean.class);
        hook(lp, sst, "release", ret(null));
        hook(lp, sst, "createSSTAudioEffect", ret(null));
        hook(lp, sstProvider, "isEnabled", ret(Boolean.FALSE));
        hook(lp, sstProvider, "setEnable", ret(Boolean.FALSE), boolean.class);
        hook(lp, sstProvider, "release", ret(null));
    }

    // ---- helper ----
    private XC_MethodHook ret(final Object value) {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                param.setResult(value);
            }
        };
    }

    private XC_MethodHook retArg(final int index) {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                param.setResult(param.args[index]);
            }
        };
    }

    private XC_MethodHook dummyUri() {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                param.setResult(Uri.parse(
                        "content://com.arbdevai.dolbyhook.dummy/" + param.args[0]));
            }
        };
    }

    private void hook(XC_LoadPackage.LoadPackageParam lp, String cls, String method,
                      XC_MethodHook hook, Object... params) {
        try {
            Object[] all = new Object[params.length + 1];
            System.arraycopy(params, 0, all, 0, params.length);
            all[params.length] = hook;
            XposedHelpers.findAndHookMethod(cls, lp.classLoader, method, all);
            XposedBridge.log(P + "hook terpasang " + cls + "." + method);
        } catch (Throwable t) {
            XposedBridge.log(P + "hook GAGAL " + cls + "." + method + ": " + t);
        }
    }
}
