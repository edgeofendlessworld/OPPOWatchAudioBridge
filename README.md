# OPPO Watch Audio Bridge

一个基于 **Xposed API 102 (`io.github.libxposed:api:102.0.0`)** 的模块，用于在 **非 ColorOS 手机（目前适配小米通话 `com.android.incallui`）+ OPPO 健康（`com.heytap.health`）** 环境下，完整打通 **OPPO 手表控制手机通话音频输出源** 的原生能力。

---

## 功能特性

* **手表远程切换手机通话音频输出源**：通话时可在 OPPO 手表通话界面选择并切换手机的听筒、扬声器、有线耳机、手表自身以及其他已连接蓝牙耳机。
* **手机音频状态实时同步到手表**：小米通话音频路由变化（`CallAudioState`）实时同步回 OPPO 手表并刷新当前激活设备。
* **定点握手与权限放行（防崩溃）**：不全局伪装 ColorOS 系统属性（避免触发 `com.heytap.health:transport` 加载 `com.oplus.os.OplusBuild$VERSION` 导致崩溃），仅在握手包和电信能力门控处进行精准放行。
* **拦截手表胶囊自动拉回声音**：OPPO 手表原生逻辑在切到手机听筒/扬声器后会自动收起通话界面，再次点击表盘胶囊时会自动发送 `ModifyCallAudio(手表)` + `WatchCallChange(status=4)` 将声音拉回手表。模块通过 200ms 关联窗口过滤该自动拉回行为，仅保留音频列表中的手动切换操作。
* **基于 DexKit 自适应软件更新**：集成 `org.luckypray:dexkit:2.0.3`，对 OPPO 健康中的混淆类/方法通过语义字符串与签名动态定位，并按目标 APK 时间戳与大小做本地缓存（首次扫描后毫秒级命中，无需每次启动重复扫描）。

---

## 工作原理

在原生 ColorOS 环境中，该功能由四端协同完成：

```text
手表电话 (com.heytap.wearable.dialer)
   ▲  │  Wear LinkService (Protobuf: AudioSwitch / CallAudio / ModifyCallAudio)
   │  ▼
OPPO 健康 (com.heytap.health: TelecomOnceApiProvider / PhoneTelecomBridge)
   ▲  │  跨进程 Messenger (ColorOS 专属)
   │  ▼
ColorOS Telecom (com.android.server.telecom) ──▶ ColorOS InCallUI
```

在小米手机上缺失 ColorOS `com.android.server.telecom` 与系统元数据，本模块在两端进程中建立直接桥接：

```text
手表电话 ◀──(LinkService Protobuf)──▶ OPPO 健康 (Hook) ◀──(定向广播)──▶ 小米通话 (Hook)
```

1. **握手放行与伪装（`OppoHealthHooks` + `OppoHealthDexResolver`）**：
   * 改写 `DMProto$DeviceInfoRequesterData$Builder` 中的 `linkagePhone = 1`、`colorOsVersion = 36`。
   * 放行 `watch_audio_support` 元数据检查、`supportHFPExtend` 与手表能力标志位（`x1()`）。
   * 必要时主动触发 `sendWatchAudioSupport` 向手表下发 `AudioSwitch(supportAudioSwitch = true)`。
2. **上行同步（小米通话 → OPPO 健康 → 手表）**：
   * Hook 小米通话 `InCallServiceImpl.onCallAudioStateChanged(CallAudioState)`，将 `CallAudioState`（`silent_state = -1`）通过显式广播发给 OPPO 健康主进程。
   * OPPO 健康主进程收到后经 `ITelecomSyncOnce.sendCallAudioState()` 打包 `TelecomProto$CallAudio` 推送给手表。
3. **下行控制（手表 → OPPO 健康 → 小米通话）**：
   * Hook OPPO 健康 `PhoneTelecomBridge`（拦截 `event_id = 106`），阻断绑定不存在的 ColorOS Telecom 服务，改为向 `com.android.incallui` 发送定向广播。
   * 对伴随 `WatchCallChange(status = 4)` 的 200ms 内蓝牙切换请求进行拦截，避免点击手表顶部通话胶囊时声音被自动拉回。
   * 小米通话收到切换指令后，通过 `TelecomAdapter.setAudioRoute(...)` / `InCallService.requestBluetoothAudio(...)` 完成听筒、扬声器、有线耳机或指定 MAC 蓝牙设备的切换。

---

## 环境要求

* 已 Root 的小米手机（已安装支持 **Xposed API 102** 的框架，如新版 LSPosed）。
* 已安装 **OPPO 健康**（测试基线：`6.11.10`，其他版本通过 DexKit 自动适配）与 **小米通话**（`com.android.incallui`，测试基线：`31.01.02`）。
* 手机与 OPPO 手表已通过 OPPO 健康与蓝牙 HFP 正常配对连接。

---

## 使用方法

1. 编译或下载模块 APK 并安装到手机。
2. 在 LSPosed 管理器中启用 **OPPO Watch Audio Bridge**，确认作用域勾选：
   * `com.heytap.health`（OPPO 健康）
   * `com.android.incallui`（小米通话 / 电话）
3. 强行停止 **OPPO 健康** 与 **小米通话**（或重启手机）。
4. **首次启用**时，建议在 OPPO 健康或系统蓝牙中断开并重新连接一次手表，使握手伪装和 `AudioSwitch` 下发到手表生效。
5. 拨打或接听通话，即可在 OPPO 手表通话界面切换音频输出设备。

---

## 编译构建

### 环境依赖
* JDK 17
* Android SDK（`compileSdk 35`，`minSdk 31`）
* Gradle 9.8.1 / AGP 9.5.1

### 构建命令
在项目根目录配置 `local.properties`（指定 `sdk.dir`）后执行：

```bash
gradle assembleDebug
```

输出产物位于：
`app/build/outputs/apk/debug/app-debug.apk`

---

## 目录结构

```text
app/src/main/
├── AndroidManifest.xml
├── java/com/opluswatch/audiobridge/
│   ├── AudioBridgeModule.java        # Xposed API 102 入口 (onPackageReady)
│   ├── BridgeConstants.java          # 跨进程广播与协议常量
│   ├── OppoHealthDexResolver.java    # 基于 DexKit 2.0.3 的混淆目标动态解析与缓存
│   ├── OppoHealthHooks.java          # OPPO 健康侧握手伪装、门控放行、双向桥接与胶囊过滤
│   └── XiaomiInCallHooks.java        # 小米通话侧 CallAudioState 监听与路由切换
└── resources/META-INF/xposed/
    ├── java_init.list                # API 102 入口类声明
    ├── module.prop                   # minApiVersion=102 / targetApiVersion=102
    └── scope.list                    # 默认作用域声明
```

---

## 排查建议

* 若升级 OPPO 健康后某项功能失效，可在 LSPosed 日志中搜索 `OplusWatchAudioBridge`，查看 `DexKit resolved in ...ms` 输出是否成功命中全部目标；如旧缓存异常，清除 OPPO 健康缓存后重启即可重新触发扫描。
* 若在手表端点击胶囊仍自动切回，检查日志中是否打印 `Blocked auto switch-to-watch from watch capsule click`。
