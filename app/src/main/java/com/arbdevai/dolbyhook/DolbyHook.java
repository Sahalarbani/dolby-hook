package com.arbdevai.dolbyhook;

import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Process;
import android.os.UserHandle;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Hook sempit untuk com.dolby.daxservice saja.
 * Bukti log v0.7: DaxService.onCreate registerReceiver user -1
 * (UserHandle.ALL) melempar SecurityException
 * INTERACT_ACROSS_USERS_FULL (signature-only, allowlist tidak bisa
 * memberi). Hook ini mengganti UserHandle.ALL menjadi user proses
 * sekarang pada registerReceiverAsUser, sehingga izin itu tidak
 * dibutuhkan. Proses lain tidak disentuh.
 */
public class DolbyHook implements IXposedHookLoadPackage {
    private static final String TARGET = "com.dolby.daxservice";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET.equals(lpparam.packageName)) return;
        XposedBridge.log("[DolbyHook] aktif di " + lpparam.packageName);

        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                for (int i = 0; i < param.args.length; i++) {
                    if (param.args[i] instanceof UserHandle) {
                        UserHandle uh = (UserHandle) param.args[i];
                        int id = (Integer) XposedHelpers.callMethod(uh, "getIdentifier");
                        if (id == -1) { // UserHandle.USER_ALL, hidden API
                            param.args[i] = Process.myUserHandle();
                            XposedBridge.log("[DolbyHook] registerReceiverAsUser ALL -> current user");
                        }
                    }
                }
            }
        };

        // ContextImpl.registerReceiverAsUser(receiver, user, filter, permission, scheduler)
        try {
            XposedHelpers.findAndHookMethod("android.app.ContextImpl", lpparam.classLoader,
                    "registerReceiverAsUser",
                    BroadcastReceiver.class, UserHandle.class, IntentFilter.class,
                    String.class, Handler.class, hook);
            XposedBridge.log("[DolbyHook] hook ContextImpl.registerReceiverAsUser terpasang");
        } catch (Throwable t) {
            XposedBridge.log("[DolbyHook] hook ContextImpl gagal: " + t);
        }
        // ContextWrapper varian bila ada
        try {
            XposedHelpers.findAndHookMethod("android.content.ContextWrapper", lpparam.classLoader,
                    "registerReceiverAsUser",
                    BroadcastReceiver.class, UserHandle.class, IntentFilter.class,
                    String.class, Handler.class, hook);
            XposedBridge.log("[DolbyHook] hook ContextWrapper.registerReceiverAsUser terpasang");
        } catch (Throwable t) {
            XposedBridge.log("[DolbyHook] hook ContextWrapper tidak ada: " + t);
        }
    }
}
