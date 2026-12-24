package com.arbdevai.dolbyhook;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.database.MatrixCursor;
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
 * Dolby Hook v0.3.0 — v0.2.0 + re-assert enable + ht_dev_supported.
 *
 * Audit dex Bagian 21/22 (2026-12-25): Enabled berubah karena toggle QS
 * user sendiri, bukan tidak konsisten; sebab suara tidak berubah adalah
 * gen-check brand di libswdap (urusan modul, bukan hook ini). Tiga lubang
 * enable di dex tetap nyata sebagai risiko laten sesudah gen-check lolos:
 *   1. Guard same-value Helper.setDolbyEnabled membaca parameter native
 *      getDsOn, bukan Enabled framework — permintaan yang sama dengan
 *      parameter dibuang tanpa setEnabled, jadi divergensi param/Enabled
 *      tidak pernah diperbaiki toggle UI.
 *   2. restartDolbyInstance melepas instance lama + membuat baru tanpa
 *      re-apply dsOn; urutan init enable dulu, baru restart.
 *   3. dispatchAudioRoutesChanged tidak pernah enable ulang.
 * Hook ini me-re-assert setDsOn (idempotent) di tiga titik itu, menjawab
 * query /8/ht_dev_supported dengan supported=0 (perilaku false yang sama
 * seperti sekarang, tanpa exception/log Unsupported berulang; 1 akan
 * membuka jalur head-tracking + profil SpatialAudio), dan log diagnostik
 * setEnabled/konstruktor supaya pemicu divergensi terbukti dari log.
 * Semua signature diverifikasi dari dex donor v0.14 (dexdump).
 *
 * v0.2.0 — lengkap, bukan tambal satu-satu.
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
            hookEnable(lpparam);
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

    // ---- daxService: re-assert enable tiga titik + ht + diagnostik ----
    // setDsOn = setParameter dsOn lalu AudioEffect.setEnabled; idempotent.
    // Semua kegagalan ditangkap + dilog, tidak pernah melempar ke pemanggil:
    // perilaku asli tetap jalan persis seperti tanpa hook.
    private static boolean htLogged;

    private void hookEnable(XC_LoadPackage.LoadPackageParam lp) {
        final Class<?> effectCls;
        try {
            effectCls = XposedHelpers.findClass(
                    "com.dolby.daxservice.DolbyAudioEffect", lp.classLoader);
        } catch (Throwable t) {
            XposedBridge.log(P + "hook enable GAGAL findClass DolbyAudioEffect: " + t);
            return;
        }

        // Titik 1: lewati guard same-value. Bila getDsOn sudah sama dengan
        // yang diminta, original akan return true tanpa setEnabled; re-assert
        // setDsOn(z) dulu supaya Enabled framework disamakan dengan parameter.
        // Simetris on/off: divergensi param=0 tapi Enabled y juga diperbaiki.
        // Bila beda, original jalan normal (termasuk waitForDolbyControl).
        hook(lp, "com.dolby.daxservice.dolbyprovider.DolbyAudioEffectHelper",
                "setDolbyEnabled", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Object effect = param.args[0];
                        boolean z = (Boolean) param.args[1];
                        if (effect == null) return;
                        try {
                            boolean dsOn = (Boolean) XposedHelpers.callMethod(effect, "getDsOn");
                            if (dsOn == z) {
                                XposedHelpers.callMethod(effect, "setDsOn", z);
                                XposedBridge.log(P + "enable titik1 re-assert setDsOn(" + z
                                        + ") lewati guard same-value");
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(P + "enable titik1 GAGAL: " + t);
                        }
                    }
                }, effectCls, boolean.class);

        // Titik 2: sesudah restart instance, re-apply dsOn ke instance baru.
        hook(lp, "com.dolby.daxservice.dolbyprovider.DolbyProvider",
                "restartDolbyInstance", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        reassertIfOn(safeField(param.thisObject, "mDolbyAudio"), "titik2 restart");
                    }
                });

        // Titik 3: route berubah (speaker<->BT/headset), re-apply dsOn.
        // AudioRoutesInfo hidden API; findClass terpisah supaya gagalnya
        // tidak menggagalkan titik lain.
        try {
            Class<?> routesCls = XposedHelpers.findClass(
                    "android.media.AudioRoutesInfo", lp.classLoader);
            hook(lp, "com.dolby.daxservice.DaxService$8",
                    "dispatchAudioRoutesChanged", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object svc = safeField(param.thisObject, "this$0");
                            reassertIfOn(safeField(svc, "mDolbyAudio"), "titik3 route");
                        }
                    }, routesCls);
        } catch (Throwable t) {
            XposedBridge.log(P + "hook enable titik3 GAGAL findClass AudioRoutesInfo: " + t);
        }

        // ht_dev_supported: UI v8 meminta /8/ht_dev_supported, provider tidak
        // mendaftarkannya (match -1 -> exception -> null -> UI anggap false).
        // Jawab supported=0: perilaku false yang sama, bersih tanpa log
        // Unsupported berulang. Bukan 1 (membuka head-tracking + profil
        // SpatialAudio). Path lain diteruskan ke original utuh.
        hook(lp, "com.dolby.daxservice.dolbyprovider.DolbyProvider",
                "query", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Uri uri = (Uri) param.args[0];
                        if (uri != null && "/8/ht_dev_supported".equals(uri.getPath())) {
                            MatrixCursor cursor = new MatrixCursor(new String[]{"supported"});
                            cursor.addRow(new Object[]{"0"});
                            param.setResult(cursor);
                            if (!htLogged) {
                                htLogged = true;
                                XposedBridge.log(P + "ht_dev_supported dijawab supported=0");
                            }
                        }
                    }
                }, Uri.class, String[].class, String.class, String[].class, String.class);

        // Diagnostik log-only: return setEnabled dibuang dex asli, jadi log
        // ini satu-satunya bukti setEnabled dipanggil/ditolak/berhasil.
        hook(lp, "android.media.audiofx.AudioEffect", "setEnabled", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!"com.dolby.daxservice.DolbyAudioEffect"
                        .equals(param.thisObject.getClass().getName())) return;
                XposedBridge.log(P + "diag setEnabled(" + param.args[0] + ") return="
                        + param.getResult()
                        + " getEnabled=" + safeCall(param.thisObject, "getEnabled")
                        + " hasControl=" + safeCall(param.thisObject, "hasControl"));
            }
        }, boolean.class);

        try {
            XposedHelpers.findAndHookConstructor(effectCls, int.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            XposedBridge.log(P + "diag DolbyAudioEffect.<init> priority="
                                    + param.args[0] + " session=" + param.args[1]
                                    + " hasControl=" + safeCall(param.thisObject, "hasControl")
                                    + " getEnabled=" + safeCall(param.thisObject, "getEnabled")
                                    + " getDsOn=" + safeCall(param.thisObject, "getDsOn"));
                        }
                    });
            XposedBridge.log(P + "hook terpasang DolbyAudioEffect.<init>(II) diag");
        } catch (Throwable t) {
            XposedBridge.log(P + "hook GAGAL DolbyAudioEffect.<init>(II) diag: " + t);
        }
    }

    private void reassertIfOn(Object effect, String source) {
        if (effect == null) return;
        try {
            boolean dsOn = (Boolean) XposedHelpers.callMethod(effect, "getDsOn");
            if (dsOn) {
                // Cek ulang tepat sebelum set: perkecil race dengan toggle off.
                if ((Boolean) XposedHelpers.callMethod(effect, "getDsOn")) {
                    XposedHelpers.callMethod(effect, "setDsOn", true);
                    XposedBridge.log(P + "enable " + source + " re-assert setDsOn(true)");
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(P + "enable " + source + " GAGAL: " + t);
        }
    }

    private Object safeField(Object obj, String name) {
        if (obj == null) return null;
        try {
            return XposedHelpers.getObjectField(obj, name);
        } catch (Throwable t) {
            XposedBridge.log(P + "field " + name + " GAGAL: " + t);
            return null;
        }
    }

    private Object safeCall(Object obj, String method) {
        try {
            return XposedHelpers.callMethod(obj, method);
        } catch (Throwable t) {
            return "ERR(" + t.getClass().getSimpleName() + ")";
        }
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
