package com.opluswatch.audiobridge;

import android.util.Log;

import io.github.libxposed.api.XposedModule;

public class AudioBridgeModule extends XposedModule {

    public AudioBridgeModule() {
        // Do not initialize target-dependent logic in constructor per libxposed API 102.
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        super.onPackageReady(param);
        String packageName = param.getPackageName();
        if (BridgeConstants.PKG_OPPO_HEALTH.equals(packageName)) {
            log(Log.INFO, BridgeConstants.TAG, "Attaching OPPO Health hooks");
            OppoHealthHooks.install(this, param);
        } else if (BridgeConstants.PKG_XIAOMI_INCALLUI.equals(packageName)) {
            log(Log.INFO, BridgeConstants.TAG, "Attaching Xiaomi InCallUI hooks");
            XiaomiInCallHooks.install(this, param);
        }
    }
}
