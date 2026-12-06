package com.opluswatch.audiobridge;

public final class BridgeConstants {

    public static final String TAG = "OplusWatchAudioBridge";

    public static final String PKG_OPPO_HEALTH = "com.heytap.health";
    public static final String PKG_XIAOMI_INCALLUI = "com.android.incallui";

    public static final String ACTION_CALL_AUDIO_STATE =
            "com.opluswatch.audiobridge.ACTION_CALL_AUDIO_STATE";
    public static final String ACTION_MODIFY_CALL_AUDIO =
            "com.opluswatch.audiobridge.ACTION_MODIFY_CALL_AUDIO";
    public static final String ACTION_REQUEST_AUDIO_STATE =
            "com.opluswatch.audiobridge.ACTION_REQUEST_AUDIO_STATE";

    public static final String EXTRA_CALL_AUDIO_STATE = "call_audio_state";
    public static final String EXTRA_SILENT_STATE = "silent_state";
    public static final String EXTRA_AUDIO_ROUTE = "audio_route";
    public static final String EXTRA_MAC_ADDRESS = "mac_address";

    public static final int EVENT_ID_MODIFY_CALL_AUDIO = 106;
    public static final int CMD_ID_WATCH_CALL_CHANGE = 2;
    public static final int CMD_ID_LISTEN_PHONE_STATE = 6;
    public static final int WATCH_CALL_STATUS_SHOW = 4;

    public static final int WATCH_AUDIO_TYPE_EARPIECE = 1;
    public static final int WATCH_AUDIO_TYPE_SPEAKER = 2;
    public static final int WATCH_AUDIO_TYPE_BLUETOOTH = 4;
    public static final int WATCH_AUDIO_TYPE_WIRED_HEADSET = 5;

    public static final String VIRTUAL_MAC_EARPIECE = "00:00:00:00:00:01";
    public static final String VIRTUAL_MAC_SPEAKER = "00:00:00:00:00:02";
    public static final String VIRTUAL_MAC_WIRED_HEADSET = "00:00:00:00:00:05";

    public static final String VIRTUAL_NAME_EARPIECE = "手机听筒";
    public static final String VIRTUAL_NAME_SPEAKER = "手机扬声器";
    public static final String VIRTUAL_NAME_WIRED_HEADSET = "有线耳机";

    private BridgeConstants() {
    }
}
