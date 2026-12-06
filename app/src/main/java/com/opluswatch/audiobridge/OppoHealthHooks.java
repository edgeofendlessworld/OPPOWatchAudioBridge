package com.opluswatch.audiobridge;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.telecom.CallAudioState;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

final class OppoHealthHooks {

    private static final int SPOOF_OPLUS_OS_16_0 = 36;
    private static final long CAPSULE_AUTO_SWITCH_WINDOW_MS = 200L;

    private static volatile Context sAppContext;
    private static volatile Object sTelecomSyncOnceBinder;
    private static volatile boolean sReceiverRegistered;
    private static volatile boolean sAudioSwitchSent;
    private static volatile long sLastWatchCallShowMs;
    private static volatile ScheduledFuture<?> sPendingBtSwitch;
    private static final ScheduledExecutorService sExecutor = Executors.newSingleThreadScheduledExecutor();
    private static final Object sPendingLock = new Object();

    private OppoHealthHooks() {
    }

    static void install(XposedModule module, PackageReadyParam param) {
        ClassLoader cl = param.getClassLoader();
        OppoHealthDexResolver.Targets targets = OppoHealthDexResolver.resolve(module, param);

        hookDeviceInfoHandshake(module, cl);
        hookKeepWatchCallUiOpen(module, cl);
        hookTelecomSupportGates(module, cl, targets);
        hookDownlinkBridge(module, cl, targets);
        hookUplinkReceiverAndBinder(module, cl, targets);
    }

    private static void hookKeepWatchCallUiOpen(XposedModule module, ClassLoader cl) {
        try {
            Class<?> callAudioBuilderCls = Class.forName(
                    "com.heytap.health.telecom.proto.TelecomProto$CallAudio$Builder", false, cl);
            Class<?> itemBuilderCls = Class.forName(
                    "com.heytap.health.telecom.proto.TelecomProto$CallAudioItem$Builder", false, cl);
            Method addData = callAudioBuilderCls.getDeclaredMethod("addData", itemBuilderCls);
            Method getType = itemBuilderCls.getDeclaredMethod("getType");
            Method setType = itemBuilderCls.getDeclaredMethod("setType", int.class);
            Method setName = itemBuilderCls.getDeclaredMethod("setName", String.class);
            Method setMac = itemBuilderCls.getDeclaredMethod("setMac", String.class);

            module.hook(addData).intercept(chain -> {
                Object itemBuilder = chain.getArg(0);
                if (itemBuilder != null) {
                    try {
                        int type = (int) getType.invoke(itemBuilder);
                        if (type == BridgeConstants.WATCH_AUDIO_TYPE_EARPIECE) {
                            setType.invoke(itemBuilder, BridgeConstants.WATCH_AUDIO_TYPE_BLUETOOTH);
                            setName.invoke(itemBuilder, BridgeConstants.VIRTUAL_NAME_EARPIECE);
                            setMac.invoke(itemBuilder, BridgeConstants.VIRTUAL_MAC_EARPIECE);
                        } else if (type == BridgeConstants.WATCH_AUDIO_TYPE_SPEAKER) {
                            setType.invoke(itemBuilder, BridgeConstants.WATCH_AUDIO_TYPE_BLUETOOTH);
                            setName.invoke(itemBuilder, BridgeConstants.VIRTUAL_NAME_SPEAKER);
                            setMac.invoke(itemBuilder, BridgeConstants.VIRTUAL_MAC_SPEAKER);
                        } else if (type == BridgeConstants.WATCH_AUDIO_TYPE_WIRED_HEADSET) {
                            setType.invoke(itemBuilder, BridgeConstants.WATCH_AUDIO_TYPE_BLUETOOTH);
                            setName.invoke(itemBuilder, BridgeConstants.VIRTUAL_NAME_WIRED_HEADSET);
                            setMac.invoke(itemBuilder, BridgeConstants.VIRTUAL_MAC_WIRED_HEADSET);
                        }
                    } catch (Throwable t) {
                        module.log(Log.WARN, BridgeConstants.TAG, "Failed to rewrite CallAudioItem", t);
                    }
                }
                return chain.proceed();
            });
            module.log(Log.INFO, BridgeConstants.TAG, "Hooked CallAudio$Builder.addData to keep watch UI open");
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "Failed to hook CallAudio$Builder.addData", t);
        }
    }

    private static void hookDeviceInfoHandshake(XposedModule module, ClassLoader cl) {
        try {
            Class<?> builderCls = Class.forName(
                    "com.heytap.health.protocol.dm.DMProto$DeviceInfoRequesterData$Builder",
                    false, cl);

            Method setLinkagePhone = builderCls.getDeclaredMethod("setLinkagePhone", int.class);
            module.hook(setLinkagePhone).intercept(chain -> {
                Object orig = chain.getArg(0);
                module.log(Log.INFO, BridgeConstants.TAG,
                        "Spoofed DeviceInfoRequesterData.linkagePhone=1 (orig=" + orig + ")");
                return chain.proceed(new Object[]{1});
            });

            Method setColorOsVersion = builderCls.getDeclaredMethod("setColorOsVersion", int.class);
            module.hook(setColorOsVersion).intercept(chain -> {
                Object orig = chain.getArg(0);
                module.log(Log.INFO, BridgeConstants.TAG,
                        "Spoofed DeviceInfoRequesterData.colorOsVersion=" + SPOOF_OPLUS_OS_16_0
                                + " (orig=" + orig + ")");
                return chain.proceed(new Object[]{SPOOF_OPLUS_OS_16_0});
            });

            module.log(Log.INFO, BridgeConstants.TAG, "Hooked DMProto$DeviceInfoRequesterData$Builder");
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "Failed to hook DeviceInfoRequesterData$Builder", t);
        }
    }

    private static void hookTelecomSupportGates(
            XposedModule module, ClassLoader cl, OppoHealthDexResolver.Targets targets) {
        try {
            Class<?> supportCls = Class.forName(targets.supportClass, false, cl);

            Method checkMeta = supportCls.getDeclaredMethod(
                    targets.supportMetaMethod, ContextWrapper.class, String.class, String.class);
            module.hook(checkMeta).intercept(chain -> {
                Object metaKey = chain.getArg(2);
                if ("watch_audio_support".equals(metaKey)) {
                    return true;
                }
                return chain.proceed();
            });

            Method supportHfpExtend = supportCls.getDeclaredMethod(targets.supportHfpMethod);
            module.hook(supportHfpExtend).intercept(chain -> true);

            module.log(Log.INFO, BridgeConstants.TAG,
                    "Hooked PhoneTelecomSupport gates: " + targets.supportClass);
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "Failed to hook PhoneTelecomSupport", t);
        }

        try {
            Class<?> abilityIface = Class.forName(targets.abilityClass, false, cl);
            Method x1Method = abilityIface.getDeclaredMethod(targets.abilityAudioSwitchMethod);
            module.hook(x1Method).intercept(chain -> {
                Object orig = chain.proceed();
                module.log(Log.INFO, BridgeConstants.TAG,
                        "Watch audio switch capability orig=" + orig + ", forcing true");
                return true;
            });
            module.log(Log.INFO, BridgeConstants.TAG,
                    "Hooked capability check: " + targets.abilityClass + "." + targets.abilityAudioSwitchMethod);
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "Failed to hook watch audio ability", t);
        }

        try {
            Class<?> utilsCls = Class.forName(targets.telecomUtilsClass, false, cl);
            Method sendAudioSwitch = findOneArgContextMethod(utilsCls, targets.sendAudioSwitchMethod);
            if (sendAudioSwitch != null) {
                module.hook(sendAudioSwitch).intercept(chain -> {
                    sAudioSwitchSent = true;
                    module.log(Log.INFO, BridgeConstants.TAG,
                            "Sending AudioSwitch(supportAudioSwitch) to watch via "
                                    + targets.telecomUtilsClass + "." + targets.sendAudioSwitchMethod);
                    return chain.proceed();
                });
                module.log(Log.INFO, BridgeConstants.TAG,
                        "Hooked AudioSwitch sender: " + targets.telecomUtilsClass + "." + targets.sendAudioSwitchMethod);
            } else {
                module.log(Log.WARN, BridgeConstants.TAG,
                        targets.telecomUtilsClass + "." + targets.sendAudioSwitchMethod + "(Context) not found");
            }
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "Failed to hook AudioSwitch sender", t);
        }
    }

    private static void hookDownlinkBridge(
            XposedModule module, ClassLoader cl, OppoHealthDexResolver.Targets targets) {
        try {
            Class<?> bridgeCls = Class.forName(targets.bridgeClass, false, cl);
            Method targetMethod = findTwoArgBundleMethod(bridgeCls, targets.bridgeSendMethod);
            if (targetMethod != null) {
                module.hook(targetMethod).intercept(chain -> {
                    Context ctx = (Context) chain.getArg(0);
                    Bundle bundle = (Bundle) chain.getArg(1);
                    if (bundle != null
                            && bundle.getInt("event_id", -1) == BridgeConstants.EVENT_ID_MODIFY_CALL_AUDIO) {
                        forwardModifyAudioToXiaomi(module, ctx, bundle);
                        return null;
                    }
                    return chain.proceed();
                });
                module.log(Log.INFO, BridgeConstants.TAG,
                        "Hooked PhoneTelecomBridge: " + targets.bridgeClass + "." + targets.bridgeSendMethod);
            } else {
                module.log(Log.WARN, BridgeConstants.TAG,
                        targets.bridgeClass + "." + targets.bridgeSendMethod + "(Context, Bundle) not found");
            }
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "Failed to hook PhoneTelecomBridge", t);
        }

        try {
            Class<?> stubImplCls = Class.forName(targets.telecomOnceStubClass, false, cl);
            Class<?> msgEventCls = Class.forName(
                    "com.oplus.wearable.linkservice.sdk.common.MessageEvent", false, cl);
            Method onMsg = stubImplCls.getDeclaredMethod("onPhoneTelecomMessageReceived", msgEventCls);
            Method getCommandId = msgEventCls.getMethod("getCommandId");
            Method getData = msgEventCls.getMethod("getData");
            Class<?> watchCallChangeCls = Class.forName(
                    "com.heytap.health.telecom.proto.TelecomProto$WatchCallChange", false, cl);
            Method parseWatchCallChange = watchCallChangeCls.getDeclaredMethod("parseFrom", byte[].class);
            Method getChangeStatus = watchCallChangeCls.getDeclaredMethod("getChangeStatus");

            module.hook(onMsg).intercept(chain -> {
                sTelecomSyncOnceBinder = chain.getThisObject();
                Object msgEvent = chain.getArg(0);
                try {
                    if (msgEvent != null) {
                        int cmdId = (int) getCommandId.invoke(msgEvent);
                        if (cmdId == BridgeConstants.CMD_ID_LISTEN_PHONE_STATE && sAppContext != null) {
                            Intent req = new Intent(BridgeConstants.ACTION_REQUEST_AUDIO_STATE);
                            req.setPackage(BridgeConstants.PKG_XIAOMI_INCALLUI);
                            sAppContext.sendBroadcast(req);
                        } else if (cmdId == BridgeConstants.CMD_ID_WATCH_CALL_CHANGE) {
                            byte[] data = (byte[]) getData.invoke(msgEvent);
                            if (data != null) {
                                Object watchCallChange = parseWatchCallChange.invoke(null, (Object) data);
                                int status = (int) getChangeStatus.invoke(watchCallChange);
                                if (status == BridgeConstants.WATCH_CALL_STATUS_SHOW) {
                                    onWatchCallShowEvent(module);
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    module.log(Log.WARN, BridgeConstants.TAG, "Error handling Watch MessageEvent", t);
                }
                return chain.proceed();
            });

            Method sendCallAudioState = stubImplCls.getDeclaredMethod(
                    "sendCallAudioState", CallAudioState.class, int.class);
            module.hook(sendCallAudioState).intercept(chain -> {
                Object silentArg = chain.getArg(1);
                module.log(Log.INFO, BridgeConstants.TAG,
                        "TelecomOnceApiProvider.sendCallAudioState executing in process="
                                + Application.getProcessName() + ", silentState=" + silentArg);
                if (!sAudioSwitchSent) {
                    ensureAudioSwitchSent(module, cl, targets);
                }
                return chain.proceed();
            });

            module.log(Log.INFO, BridgeConstants.TAG, "Hooked " + targets.telecomOnceStubClass);
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "Failed to hook TelecomOnceApiProvider stub", t);
        }
    }

    private static void ensureAudioSwitchSent(
            XposedModule module, ClassLoader cl, OppoHealthDexResolver.Targets targets) {
        try {
            Context baseApp = sAppContext;
            if (baseApp == null) {
                try {
                    Class<?> holderCls = Class.forName("com.badlogic.gdx.scenes.scene2d.ui.s", false, cl);
                    Field appField = holderCls.getDeclaredField("a");
                    appField.setAccessible(true);
                    baseApp = (Context) appField.get(null);
                } catch (Throwable ignored) {
                }
            }
            if (baseApp == null) {
                module.log(Log.WARN, BridgeConstants.TAG, "ensureAudioSwitchSent: BaseApplication is null");
                return;
            }
            Class<?> utilsCls = Class.forName(targets.telecomUtilsClass, false, cl);
            Method sendAudioSwitch = findOneArgContextMethod(utilsCls, targets.sendAudioSwitchMethod);
            if (sendAudioSwitch != null) {
                sendAudioSwitch.setAccessible(true);
                sendAudioSwitch.invoke(null, baseApp);
                sAudioSwitchSent = true;
            }
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "ensureAudioSwitchSent failed", t);
        }
    }

    private static void hookUplinkReceiverAndBinder(
            XposedModule module, ClassLoader cl, OppoHealthDexResolver.Targets targets) {
        try {
            Class<?> providerCls = Class.forName("com.heytap.health.telecom.TelecomOnceApiProvider", false, cl);
            Method getService = providerCls.getDeclaredMethod("getService");
            module.hook(getService).intercept(chain -> {
                Object result = chain.proceed();
                if (result != null) {
                    sTelecomSyncOnceBinder = result;
                }
                return result;
            });
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "Failed to hook TelecomOnceApiProvider.getService", t);
        }

        try {
            Method appOnCreate = Application.class.getDeclaredMethod("onCreate");
            module.hook(appOnCreate).intercept(chain -> {
                Object result = chain.proceed();
                Application app = (Application) chain.getThisObject();
                if (app != null) {
                    sAppContext = app.getApplicationContext();
                    String procName = Application.getProcessName();
                    if (BridgeConstants.PKG_OPPO_HEALTH.equals(procName)) {
                        registerUplinkReceiver(module, sAppContext, cl, targets);
                    }
                }
                return result;
            });
            module.log(Log.INFO, BridgeConstants.TAG, "Hooked Application.onCreate in OPPO Health");
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "Failed to hook Application.onCreate", t);
        }
    }

    private static void registerUplinkReceiver(
            XposedModule module, Context context, ClassLoader cl, OppoHealthDexResolver.Targets targets) {
        if (sReceiverRegistered || context == null) {
            return;
        }
        synchronized (OppoHealthHooks.class) {
            if (sReceiverRegistered) {
                return;
            }
            IntentFilter filter = new IntentFilter(BridgeConstants.ACTION_CALL_AUDIO_STATE);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null || !BridgeConstants.ACTION_CALL_AUDIO_STATE.equals(intent.getAction())) {
                        return;
                    }
                    CallAudioState audioState = intent.getParcelableExtra(
                            BridgeConstants.EXTRA_CALL_AUDIO_STATE, CallAudioState.class);
                    if (audioState == null) {
                        return;
                    }
                    int silentState = intent.getIntExtra(BridgeConstants.EXTRA_SILENT_STATE, -1);
                    sExecutor.execute(() -> dispatchAudioStateToWatch(module, cl, targets, audioState, silentState));
                }
            };
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter);
            }
            sReceiverRegistered = true;
            module.log(Log.INFO, BridgeConstants.TAG, "Registered OPPO Health uplink CallAudioState receiver");
        }
    }

    private static void dispatchAudioStateToWatch(
            XposedModule module, ClassLoader cl, OppoHealthDexResolver.Targets targets,
            CallAudioState audioState, int silentState) {
        try {
            Object binder = sTelecomSyncOnceBinder;
            if (binder == null) {
                binder = resolveTelecomSyncOnce(cl, targets);
                if (binder != null) {
                    sTelecomSyncOnceBinder = binder;
                }
            }
            if (binder == null) {
                module.log(Log.WARN, BridgeConstants.TAG, "ITelecomSyncOnce is null, cannot send CallAudioState");
                return;
            }
            Method sendMethod = binder.getClass().getMethod(
                    "sendCallAudioState", CallAudioState.class, int.class);
            sendMethod.invoke(binder, audioState, silentState);
            module.log(Log.DEBUG, BridgeConstants.TAG, "Forwarded CallAudioState to watch: " + audioState);
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "Failed to dispatch CallAudioState to watch", t);
        }
    }

    private static Object resolveTelecomSyncOnce(
            ClassLoader cl, OppoHealthDexResolver.Targets targets) throws Exception {
        Class<?> providerCls = Class.forName("com.heytap.health.telecom.TelecomOnceApiProvider", false, cl);
        Field companionField = providerCls.getDeclaredField("Companion");
        companionField.setAccessible(true);
        Object companion = companionField.get(null);
        Class<?> companionCls = Class.forName(targets.companionClass, false, cl);
        Method getApi = companionCls.getDeclaredMethod(targets.companionGetApiMethod, companionCls);
        getApi.setAccessible(true);
        return getApi.invoke(null, companion);
    }

    private static void onWatchCallShowEvent(XposedModule module) {
        sLastWatchCallShowMs = SystemClock.elapsedRealtime();
        synchronized (sPendingLock) {
            ScheduledFuture<?> pending = sPendingBtSwitch;
            if (pending != null && !pending.isDone()) {
                boolean canceled = pending.cancel(false);
                sPendingBtSwitch = null;
                if (canceled) {
                    module.log(Log.INFO, BridgeConstants.TAG,
                            "Blocked auto switch-to-watch from watch capsule click (WatchCallChange status=4)");
                }
            }
        }
    }

    private static void forwardModifyAudioToXiaomi(XposedModule module, Context ctx, Bundle bundle) {
        Context context = ctx != null ? ctx.getApplicationContext() : sAppContext;
        if (context == null) {
            module.log(Log.WARN, BridgeConstants.TAG, "Context is null, cannot forward ModifyCallAudio");
            return;
        }
        int audioRoute = bundle.getInt(BridgeConstants.EXTRA_AUDIO_ROUTE, CallAudioState.ROUTE_EARPIECE);
        String macAddress = bundle.getString(BridgeConstants.EXTRA_MAC_ADDRESS);
        int silentState = bundle.getInt(BridgeConstants.EXTRA_SILENT_STATE, 0);

        if (BridgeConstants.VIRTUAL_MAC_EARPIECE.equalsIgnoreCase(macAddress)) {
            audioRoute = CallAudioState.ROUTE_EARPIECE;
            macAddress = "";
            module.log(Log.INFO, BridgeConstants.TAG, "Restored virtual MAC to ROUTE_EARPIECE");
        } else if (BridgeConstants.VIRTUAL_MAC_SPEAKER.equalsIgnoreCase(macAddress)) {
            audioRoute = CallAudioState.ROUTE_SPEAKER;
            macAddress = "";
            module.log(Log.INFO, BridgeConstants.TAG, "Restored virtual MAC to ROUTE_SPEAKER");
        } else if (BridgeConstants.VIRTUAL_MAC_WIRED_HEADSET.equalsIgnoreCase(macAddress)) {
            audioRoute = CallAudioState.ROUTE_WIRED_HEADSET;
            macAddress = "";
            module.log(Log.INFO, BridgeConstants.TAG, "Restored virtual MAC to ROUTE_WIRED_HEADSET");
        }

        final int targetRoute = audioRoute;
        final String targetMac = macAddress;

        if (targetRoute == CallAudioState.ROUTE_BLUETOOTH && silentState == 0) {
            long elapsedSinceShow = SystemClock.elapsedRealtime() - sLastWatchCallShowMs;
            if (elapsedSinceShow >= 0 && elapsedSinceShow <= CAPSULE_AUTO_SWITCH_WINDOW_MS) {
                module.log(Log.INFO, BridgeConstants.TAG,
                        "Blocked auto switch-to-watch within capsule click window (" + elapsedSinceShow + "ms)");
                return;
            }
            synchronized (sPendingLock) {
                if (sPendingBtSwitch != null && !sPendingBtSwitch.isDone()) {
                    sPendingBtSwitch.cancel(false);
                }
                sPendingBtSwitch = sExecutor.schedule(() -> {
                    long elapsed = SystemClock.elapsedRealtime() - sLastWatchCallShowMs;
                    if (elapsed >= 0 && elapsed <= CAPSULE_AUTO_SWITCH_WINDOW_MS) {
                        module.log(Log.INFO, BridgeConstants.TAG,
                                "Blocked auto switch-to-watch from watch capsule click (delayed check)");
                        return;
                    }
                    sendModifyAudioBroadcast(module, context, targetRoute, targetMac, silentState);
                }, CAPSULE_AUTO_SWITCH_WINDOW_MS, TimeUnit.MILLISECONDS);
            }
            return;
        }

        synchronized (sPendingLock) {
            if (sPendingBtSwitch != null && !sPendingBtSwitch.isDone()) {
                sPendingBtSwitch.cancel(false);
                sPendingBtSwitch = null;
            }
        }
        sendModifyAudioBroadcast(module, context, targetRoute, targetMac, silentState);
    }

    private static void sendModifyAudioBroadcast(
            XposedModule module, Context context, int audioRoute, String macAddress, int silentState) {
        Intent intent = new Intent(BridgeConstants.ACTION_MODIFY_CALL_AUDIO);
        intent.setPackage(BridgeConstants.PKG_XIAOMI_INCALLUI);
        intent.putExtra(BridgeConstants.EXTRA_AUDIO_ROUTE, audioRoute);
        intent.putExtra(BridgeConstants.EXTRA_MAC_ADDRESS, macAddress);
        intent.putExtra(BridgeConstants.EXTRA_SILENT_STATE, silentState);
        context.sendBroadcast(intent);

        module.log(Log.INFO, BridgeConstants.TAG,
                "Forwarded watch audio route change -> route=" + audioRoute
                        + ", mac=" + macAddress + ", silent=" + silentState);
    }

    private static Method findTwoArgBundleMethod(Class<?> cls, String name) {
        for (Method m : cls.getDeclaredMethods()) {
            if (!name.equals(m.getName())) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 2
                    && Context.class.isAssignableFrom(params[0])
                    && Bundle.class.equals(params[1])) {
                return m;
            }
        }
        return null;
    }

    private static Method findOneArgContextMethod(Class<?> cls, String name) {
        for (Method m : cls.getDeclaredMethods()) {
            if (!name.equals(m.getName())) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 1 && Context.class.isAssignableFrom(params[0])) {
                return m;
            }
        }
        return null;
    }
}
