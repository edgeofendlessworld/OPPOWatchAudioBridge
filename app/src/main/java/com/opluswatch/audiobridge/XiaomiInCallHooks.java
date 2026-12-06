package com.opluswatch.audiobridge;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.telecom.CallAudioState;
import android.telecom.InCallService;
import android.text.TextUtils;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

final class XiaomiInCallHooks {

    private static volatile InCallService sInCallService;
    private static volatile CallAudioState sLastAudioState;
    private static volatile boolean sReceiverRegistered;
    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());

    private XiaomiInCallHooks() {
    }

    static void install(XposedModule module, PackageReadyParam param) {
        ClassLoader cl = param.getClassLoader();
        try {
            Class<?> inCallServiceCls = Class.forName("com.android.incallui.InCallServiceImpl", false, cl);

            try {
                Method onCreate = inCallServiceCls.getMethod("onCreate");
                module.hook(onCreate).intercept(chain -> {
                    Object res = chain.proceed();
                    InCallService service = (InCallService) chain.getThisObject();
                    if (service != null) {
                        sInCallService = service;
                        ensureReceiverRegistered(module, service.getApplicationContext(), cl);
                    }
                    return res;
                });
            } catch (Throwable t) {
                module.log(Log.DEBUG, BridgeConstants.TAG, "InCallServiceImpl.onCreate hook skipped", t);
            }

            Method onAudioChanged = inCallServiceCls.getDeclaredMethod(
                    "onCallAudioStateChanged", CallAudioState.class);
            module.hook(onAudioChanged).intercept(chain -> {
                InCallService service = (InCallService) chain.getThisObject();
                CallAudioState audioState = (CallAudioState) chain.getArg(0);
                if (service != null) {
                    sInCallService = service;
                    ensureReceiverRegistered(module, service.getApplicationContext(), cl);
                }
                if (audioState != null) {
                    sLastAudioState = audioState;
                    if (service != null) {
                        sendAudioStateToHealth(module, service.getApplicationContext(), audioState);
                    }
                }
                return chain.proceed();
            });

            module.log(Log.INFO, BridgeConstants.TAG, "Hooked Xiaomi InCallServiceImpl");
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "Failed to hook Xiaomi InCallServiceImpl", t);
        }
    }

    private static void ensureReceiverRegistered(XposedModule module, Context context, ClassLoader cl) {
        if (sReceiverRegistered || context == null) {
            return;
        }
        synchronized (XiaomiInCallHooks.class) {
            if (sReceiverRegistered) {
                return;
            }
            IntentFilter filter = new IntentFilter();
            filter.addAction(BridgeConstants.ACTION_MODIFY_CALL_AUDIO);
            filter.addAction(BridgeConstants.ACTION_REQUEST_AUDIO_STATE);

            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null) {
                        return;
                    }
                    String action = intent.getAction();
                    if (BridgeConstants.ACTION_REQUEST_AUDIO_STATE.equals(action)) {
                        InCallService service = sInCallService;
                        CallAudioState state = service != null ? service.getCallAudioState() : sLastAudioState;
                        if (state == null) {
                            state = sLastAudioState;
                        }
                        if (state != null) {
                            sendAudioStateToHealth(module, ctx.getApplicationContext(), state);
                        }
                    } else if (BridgeConstants.ACTION_MODIFY_CALL_AUDIO.equals(action)) {
                        int route = intent.getIntExtra(
                                BridgeConstants.EXTRA_AUDIO_ROUTE, CallAudioState.ROUTE_EARPIECE);
                        String mac = intent.getStringExtra(BridgeConstants.EXTRA_MAC_ADDRESS);
                        int silentState = intent.getIntExtra(BridgeConstants.EXTRA_SILENT_STATE, 0);
                        sMainHandler.post(() -> applyAudioRoute(module, cl, route, mac, silentState));
                    }
                }
            };

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter);
            }
            sReceiverRegistered = true;
            module.log(Log.INFO, BridgeConstants.TAG, "Registered Xiaomi InCallUI audio control receiver");
        }
    }

    private static void sendAudioStateToHealth(
            XposedModule module, Context context, CallAudioState audioState) {
        if (context == null || audioState == null) {
            return;
        }
        Intent intent = new Intent(BridgeConstants.ACTION_CALL_AUDIO_STATE);
        intent.setPackage(BridgeConstants.PKG_OPPO_HEALTH);
        intent.putExtra(BridgeConstants.EXTRA_CALL_AUDIO_STATE, audioState);
        intent.putExtra(BridgeConstants.EXTRA_SILENT_STATE, -1);
        context.sendBroadcast(intent);
        module.log(Log.DEBUG, BridgeConstants.TAG, "Sent CallAudioState to OPPO Health: " + audioState);
    }

    private static void applyAudioRoute(
            XposedModule module, ClassLoader cl, int audioRoute, String macAddress, int silentState) {
        InCallService service = sInCallService;
        if (service == null) {
            module.log(Log.WARN, BridgeConstants.TAG, "InCallService is null, cannot switch audio route");
            return;
        }
        try {
            if (silentState == 1) {
                service.setMuted(true);
                module.log(Log.INFO, BridgeConstants.TAG, "Muted call from watch silent_state");
                return;
            }

            if (audioRoute == CallAudioState.ROUTE_BLUETOOTH && !TextUtils.isEmpty(macAddress)) {
                BluetoothDevice targetDevice = findBluetoothDevice(service, macAddress);
                if (targetDevice != null) {
                    if (!invokeTelecomAdapterBluetooth(cl, targetDevice)) {
                        service.requestBluetoothAudio(targetDevice);
                    }
                    module.log(Log.INFO, BridgeConstants.TAG,
                            "Switched audio route to BluetoothDevice: " + macAddress);
                    return;
                }
            }

            if (!invokeTelecomAdapterRoute(cl, audioRoute)) {
                service.setAudioRoute(audioRoute);
            }
            module.log(Log.INFO, BridgeConstants.TAG, "Switched audio route to: " + audioRoute);
        } catch (Throwable t) {
            module.log(Log.WARN, BridgeConstants.TAG, "Failed to switch Xiaomi audio route", t);
        }
    }

    private static BluetoothDevice findBluetoothDevice(InCallService service, String macAddress) {
        CallAudioState state = service.getCallAudioState();
        if (state == null) {
            state = sLastAudioState;
        }
        if (state != null) {
            Collection<BluetoothDevice> devices = state.getSupportedBluetoothDevices();
            if (devices != null) {
                for (BluetoothDevice device : devices) {
                    if (device != null && macAddress.equalsIgnoreCase(device.getAddress())) {
                        return device;
                    }
                }
            }
        }
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter != null && BluetoothAdapter.checkBluetoothAddress(macAddress)) {
            return adapter.getRemoteDevice(macAddress);
        }
        return null;
    }

    private static boolean invokeTelecomAdapterRoute(ClassLoader cl, int route) {
        try {
            Object adapter = getTelecomAdapterInstance(cl);
            if (adapter == null) {
                return false;
            }
            Method setRoute = adapter.getClass().getDeclaredMethod("setAudioRoute", int.class);
            setRoute.invoke(adapter, route);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean invokeTelecomAdapterBluetooth(ClassLoader cl, BluetoothDevice device) {
        try {
            Object adapter = getTelecomAdapterInstance(cl);
            if (adapter == null) {
                return false;
            }
            Method setRoute = adapter.getClass().getDeclaredMethod("setAudioRoute", BluetoothDevice.class);
            setRoute.invoke(adapter, device);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object getTelecomAdapterInstance(ClassLoader cl) throws Exception {
        Class<?> adapterCls = Class.forName("com.android.incallui.TelecomAdapter", false, cl);
        Field sInstance = adapterCls.getDeclaredField("sInstance");
        sInstance.setAccessible(true);
        return sInstance.get(null);
    }
}
