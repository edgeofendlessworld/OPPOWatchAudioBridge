# OPPO Watch Audio Bridge

一个基于 **Xposed API 102 (`io.github.libxposed:api:102.0.0`)** 的模块，用于在 **非 ColorOS 手机（目前适配小米通话 `com.android.incallui`）+ OPPO 健康（`com.heytap.health`）** 环境下，完整打通 **OPPO 手表控制手机通话音频输出源** 的原生能力，并针对日常痛点做了增强优化。

---

## 目录

- [一、功能特性](#一功能特性)
- [二、原生 ColorOS 机制与开启条件](#二原生-coloros-机制与开启条件)
- [三、本模块桥接架构](#三本模块桥接架构)
- [四、完整 Hook 点清单与作用详解](#四完整-hook-点清单与作用详解)
  - [4.1 OPPO 健康端 (`com.heytap.health`)](#41-oppo-健康端-comheytaphealth)
  - [4.2 小米通话端 (`com.android.incallui`)](#42-小米通话端-comandroidincallui)
- [五、核心专题原理说明](#五核心专题原理说明)
  - [5.1 专题一：切换听筒/扬声器/有线耳机后手表通话界面常驻不退出（已实现）](#51-专题一切换听筒扬声器有线耳机后手表通话界面常驻不退出已实现)
  - [5.2 专题二：拦截手表点击顶部胶囊自动拉回声音（已实现）](#52-专题二拦截手表点击顶部胶囊自动拉回声音已实现)
  - [5.3 专题三：手表接听遵循手机默认音频设备（设计方案：蓝牙耳机优先，否则听筒）](#53-专题三手表接听遵循手机默认音频设备设计方案蓝牙耳机优先否则听筒)
- [六、DexKit 自适应与本地缓存](#六dexkit-自适应与本地缓存)
- [七、安装、使用与编译](#七安装使用与编译)
- [八、目录结构与日志排查](#八目录结构与日志排查)

---

## 一、功能特性

1. **手表远程切换手机通话音频输出源**：通话时可在 OPPO 手表通话界面实时查看并切换手机听筒、手机扬声器、有线耳机、手表自身以及其他已连接的蓝牙耳机。
2. **手机音频状态实时同步**：小米通话切换音频路由或连接/断开蓝牙设备后，`CallAudioState` 实时同步到手表。
3. **定点握手与门控放行（防崩溃）**：不全局伪装 ColorOS 系统属性（防止 `com.heytap.health:transport` 误加载 ColorOS 专属类 `com.oplus.os.OplusBuild$VERSION` 导致进程崩溃），仅对握手 Protobuf 与电信开关做精准放行。
4. **切到手机设备后手表通话界面常驻不退出**：通过双向虚拟蓝牙路由映射，避免手表在切换到听筒/扬声器/有线耳机后自动收起通话界面，方便随时再次切回其他设备。
5. **拦截点击手表通话胶囊自动拉回声音**：过滤手表点开顶部胶囊触发的 `ModifyCallAudio` + `WatchCallChange(status=4)` 组合指令，避免误把声音拉回手表。
6. **DexKit 2.0.3 动态解析**：适配 OPPO 健康版本更新后的混淆类名/方法名变化，并按 APK 文件时间戳与大小做本地缓存。

---

## 二、原生 ColorOS 机制与开启条件

通过对 OPPO 手表电话（`com.heytap.wearable.dialer`）、OPPO 健康（`com.heytap.health`）、ColorOS 电话管理（`com.android.server.telecom`）与 ColorOS 电话（`com.android.incallui`）四端逆向分析，原生架构如下：

```text
手表电话 (com.heytap.wearable.dialer)
   ▲  │  Wear LinkService (serviceId=6, Protobuf: AudioSwitch / CallAudio / ModifyCallAudio)
   │  ▼
OPPO 健康 (com.heytap.health: PhoneTelecomService / TelecomOnceApiProvider)
   ▲  │  跨进程 Messenger (event_id: 7 / 106 / 107 / 108)
   │  ▼
ColorOS Telecom (com.android.server.telecom: WearableDeviceManager)
   │     Call.Details extra: oplusos.telecom.extra.WATCH_AUDIO_SUPPORT
   ▼
ColorOS InCallUI (com.android.incallui)
```

原生开启该功能必须同时满足四层条件：
1. **系统层**：`com.android.server.telecom` 与 `com.android.incallui` 两个系统包 `AndroidManifest.xml` 中均需声明 `<meta-data android:name="watch_audio_support" android:value="true" />`；手机处于主用户（`UserManager.isSystemUser() == true`）；OPPO 健康拥有 `READ_PHONE_STATE`、`CALL_PHONE`、`READ_CALL_LOG` 权限且处于支持互联的 ColorOS ROM。
2. **连接层**：手表与手机在 OPPO 健康处于当前终端且已连接状态（非家庭空间模式），同时蓝牙 HFP 音频通道处于已连接状态。
3. **手表能力层**：手表满足 OPPO 健康设备能力校验（`x1()`），且手表 `Settings.Secure["phone_linkage_capacity"] == 1`、`Settings.System["primary_support_audio_switch"] == 1`。
4. **通话场景层**：当前通话为通过蓝牙 HFP 从手机同步到手表的前台通话（非手表独立 eSIM 通话）。

在非 ColorOS 手机（如小米澎湃 OS / MIUI）上，系统缺少 ColorOS 版 `com.android.server.telecom` 与 `OplusBuild`，导致上述链条在 OPPO 健康处即被阻断。

---

## 三、本模块桥接架构

本模块仅需作用于 **OPPO 健康（`com.heytap.health`）** 与 **小米通话（`com.android.incallui`）** 两个应用，利用 OPPO 健康自带的 LinkService 通道和 Protobuf 编解码，绕过缺失的 ColorOS Telecom 服务：

```text
手表电话 ◀──(LinkService Protobuf)──▶ OPPO 健康 (OppoHealthHooks) ◀──(定向广播)──▶ 小米通话 (XiaomiInCallHooks)
```

* **上行（手机 → 手表）**：`XiaomiInCallHooks` 监听 `InCallServiceImpl.onCallAudioStateChanged(CallAudioState)` → 显式广播 `ACTION_CALL_AUDIO_STATE` 到 `com.heytap.health` → `OppoHealthHooks` 在主进程接收并调用 `ITelecomSyncOnce.sendCallAudioState(callAudioState, -1)` → OPPO 健康打包 `TelecomProto$CallAudio` 发给手表（发送前在 `CallAudio$Builder.addData` 处完成虚拟路线转换以保持手表界面常驻）。
* **下行（手表 → 手机）**：手表发送 `Hfp$ModifyCallAudio` (`cid=9`) → OPPO 健康 `TelecomOnceApiProvider$binder$2$1` 转为 `Bundle(event_id=106)` 交给 `PhoneTelecomBridge` → `OppoHealthHooks` 拦截 `event_id=106`，还原虚拟 MAC、过滤胶囊自动拉回后，通过显式广播 `ACTION_MODIFY_CALL_AUDIO` 发给 `com.android.incallui` → `XiaomiInCallHooks` 通过 `TelecomAdapter.setAudioRoute` / `InCallService` 执行真实路由切换。

---

## 四、完整 Hook 点清单与作用详解

### 4.1 OPPO 健康端 (`com.heytap.health`)

> 涉及混淆类名/方法名的目标均由 `OppoHealthDexResolver` 在首次启动时通过 DexKit 动态定位；其余 Protobuf / Android 框架类签名稳定，直接反射定位。

| 目标类 | 目标方法 | 定位方式 | 原始行为 | Hook 行为与意义 |
| :--- | :--- | :--- | :--- | :--- |
| `com.heytap.health.protocol.dm.DMProto$DeviceInfoRequesterData$Builder` | `setLinkagePhone(int)` | 固定类+方法名 | 非 ColorOS 手机上调用 `v.o()` 为 `false`，传入 `0`，手表将 `phone_linkage_capacity` 置为 `0` 从而隐藏音频切换 UI | 拦截并强制将参数改写为 `1`，让手表识别为互联手机，从而开启手表端音频切换入口 |
| `com.heytap.health.protocol.dm.DMProto$DeviceInfoRequesterData$Builder` | `setColorOsVersion(int)` | 固定类+方法名 | 非 ColorOS 手机上传入 `-1` 或 `0` | 拦截并强制将参数改写为 `36`（对应 `OplusOS_16_0`），配合 `linkagePhone=1` 完成握手伪装，同时不触发全局 `OplusBuild$VERSION` 加载崩溃 |
| `com.heytap.health.telecom.m`（`PhoneTelecomSupport`） | `b(ContextWrapper, String, String)` | DexKit 同类签名解析（3 参 `boolean`） | 检查目标系统包 `AndroidManifest.xml` 中的 `<meta-data>` 是否存在指定 key；小米通话和系统 Telecom 均无 `watch_audio_support` | 当第 3 个参数为 `"watch_audio_support"` 时直接返回 `true`，放行音频切换能力下发 |
| `com.heytap.health.telecom.m`（`PhoneTelecomSupport`） | `c()`（`supportHFPExtend`） | DexKit 锚点字符串：`supportHFPExtend: is not LinkageColorOsRom` | 校验是否为 ColorOS 互联 ROM 以及通话/电话权限，非 ColorOS 返回 `false` | 强制返回 `true`，让 OPPO 健康允许接收和下发 HFP 扩展控制消息 |
| `com.heytap.health.telecom.n`（设备能力接口） | `x1()` | DexKit 锚点字符串：` not is `（`boolean()`） | 判断手表型号及固件版本是否支持通话音频输出切换 | 强制返回 `true` 并记录原值日志，避免老固件或特定手表被本地配置拦截 |
| `com.heytap.health.telecom.j`（`PhoneTelecomUtils`） | `i(BaseApplication)`（`sendWatchAudioSupport`） | DexKit 锚点字符串：`sendWatchAudioSupport-> isSupportWatchAudioSwitch: ` | 手表连接时向手表发送 `TelecomProto$AudioSwitch(supportAudioSwitch, primary, supportAiCall)` | 记录发送事件并置位 `sAudioSwitchSent`，供通话时按需补发 |
| `com.heytap.health.telecom.d`（`PhoneTelecomBridge`） | `b(BaseApplication, Bundle)` | DexKit 锚点字符串：`bindServiceIfNeeded failed` | 通过 `Messenger` 绑定 ColorOS `PhoneTelecomService` 并投递来自手表的 `Bundle`；在小米上绑定必然失败 | 拦截 `event_id == 106`（音频路由切换指令），还原虚拟 MAC 并做胶囊自动拉回过滤后定向广播给 `com.android.incallui`，并阻止继续绑定不存在的系统服务 |
| `com.heytap.health.telecom.TelecomOnceApiProvider$binder$2$1` | `onPhoneTelecomMessageReceived(MessageEvent)` | DexKit 锚点方法名 `sendCallAudioState` + 字符串定位所在类 | 处理来自手表的 `MessageEvent`（如 `cid=6` 请求同步状态、`cid=2` 上报 `WatchCallChange`、`cid=9` 上报 `ModifyCallAudio`） | 1. 捕获 `ITelecomSyncOnce` 实例；<br>2. 收到 `cid=6` 时向小米通话广播 `ACTION_REQUEST_AUDIO_STATE` 主动拉取一次音频状态；<br>3. 收到 `cid=2` 且 `WatchCallChange.changeStatus == 4` 时通知胶囊过滤逻辑取消自动拉回 |
| `com.heytap.health.telecom.TelecomOnceApiProvider$binder$2$1` | `sendCallAudioState(CallAudioState, int)` | 同上 | 将 `CallAudioState` 打包为 `TelecomProto$CallAudio` 经 LinkService 发往手表 | 记录执行进程与 `silentState`；若尚未下发过 `AudioSwitch`（如手表先连接后启用模块），自动补调一次 `j.i()` |
| `com.heytap.health.telecom.TelecomOnceApiProvider` | `getService()` | 固定类+方法名 | 返回 `ITelecomSyncOnce$Stub` 实例 | 捕获并缓存 `sTelecomSyncOnceBinder` |
| `com.heytap.health.telecom.q`（`Companion`） | `a(q)`（`getApi`） | DexKit 锚点字符串：`api_provider_telecom_once` | 通过 `ClientManager` 跨进程获取 `ITelecomSyncOnce` 代理 | 在主进程收到小米通话广播后，通过反射调用此方法跨进程投递 `CallAudioState` |
| `com.heytap.health.telecom.proto.TelecomProto$CallAudio$Builder` | `addData(TelecomProto$CallAudioItem$Builder)` | 固定 Protobuf Builder 类 | 将听筒(`type=1`)、扬声器(`type=2`)、有线耳机(`type=5`)等节点加入发送给手表的 `CallAudio` 列表 | 将 `type=1/2/5` 改写为 `type=4` 并赋予对应中文名称与占位 MAC，使手表端不自动关闭通话界面 |
| `android.app.Application` | `onCreate()` | Android 框架标准类 | 应用各进程启动初始化 | 保存 `sAppContext`；在 `com.heytap.health` 主进程注册 `ACTION_CALL_AUDIO_STATE` 动态广播接收器（`RECEIVER_EXPORTED`） |

### 4.2 小米通话端 (`com.android.incallui`)

| 目标类 | 目标方法 | 原始行为 | Hook 行为与意义 |
| :--- | :--- | :--- | :--- |
| `com.android.incallui.InCallServiceImpl` | `onCreate()` | 系统绑定小米 `InCallService` | 保存 `sInCallService` 实例并注册 `ACTION_MODIFY_CALL_AUDIO` / `ACTION_REQUEST_AUDIO_STATE` 控制广播接收器 |
| `com.android.incallui.InCallServiceImpl` | `onCallAudioStateChanged(CallAudioState)` | 系统 Telecom 通知通话音频状态变更 | 捕获最新 `CallAudioState`，通过显式广播 `ACTION_CALL_AUDIO_STATE`（`silent_state = -1`）同步给 `com.heytap.health` |
| `com.android.incallui.TelecomAdapter`（主动调用，非 Hook） | `setAudioRoute(int)` / `setAudioRoute(BluetoothDevice)` | 小米通话内部封装的路由切换入口 | 收到手表切流指令后在主线程调用；若切蓝牙则先从 `CallAudioState.getSupportedBluetoothDevices()` 匹配 MAC 再切，失败时兜底调用 `InCallService.requestBluetoothAudio()` / `InCallService.setAudioRoute()` |

---

## 五、核心专题原理说明

### 5.1 专题一：切换听筒/扬声器/有线耳机后手表通话界面常驻不退出（已实现）

#### 原因分析
在手表电话 `Lu2/g;.k(Hfp$CallAudio, boolean)` 中，手表收到手机端发来的当前激活音频节点后，会执行如下判断：
* 当当前激活节点是 **蓝牙耳机/车载（`type == 4` 且 MAC 非内置固定值）** 时：打印 `Audio focus is on Bluetooth headset or car device, keep indicator state`，**直接返回，不调用 `Lu2/f;.c()` 关闭通话界面**。
* 当当前激活节点是 **手机听筒（`type == 1`）、手机扬声器（`type == 2`）或有线耳机（`type == 5`）** 时：打印 `Audio focus is on VDC device or PhoneDevice, collapsing to status indicator`，**遍历监听器调用 `Lu2/f;.c()`，主动关闭手表通话界面并折叠为顶部胶囊**。

#### 解决机制（双向虚拟蓝牙路由映射）
在不修改手表端 APK 的前提下，本模块在 OPPO 健康中做了一层透明的“虚拟蓝牙设备”映射：

1. **上行映射（手机 → 手表）**：在 `TelecomProto$CallAudio$Builder.addData(CallAudioItem$Builder)` 中拦截：

| 原始设备 | 原始 `type` | 改写后 `type` | 改写后 `name` | 改写后占位 `mac` |
| :--- | :---: | :---: | :--- | :--- |
| 手机听筒 | `1` | `4`（蓝牙设备） | `手机听筒` | `00:00:00:00:00:01` |
| 手机扬声器 | `2` | `4`（蓝牙设备） | `手机扬声器` | `00:00:00:00:00:02` |
| 有线耳机 | `5` | `4`（蓝牙设备） | `有线耳机` | `00:00:00:00:00:05` |

2. **下行还原（手表 → 手机）**：用户在手表上选择“手机听筒 / 手机扬声器 / 有线耳机”时，手表会下发 `ModifyCallAudio(type=4, mac=对应占位MAC)`，OPPO 健康将其转为 `audio_route=2 (ROUTE_BLUETOOTH)`。`OppoHealthHooks.forwardModifyAudioToXiaomi()` 在转发前识别到这 3 个占位 MAC，将其还原为真实的：
   * `00:00:00:00:00:01` → `CallAudioState.ROUTE_EARPIECE`（`1`）
   * `00:00:00:00:00:02` → `CallAudioState.ROUTE_SPEAKER`（`8`）
   * `00:00:00:00:00:05` → `CallAudioState.ROUTE_WIRED_HEADSET`（`4`）
3. **已知权衡**：由于手表端根据 `type == 4` 渲染图标，音频列表里这三项的左侧小图标会显示为蓝牙图标（文字名称正常显示为“手机听筒”/“手机扬声器”/“有线耳机”），但手表通话界面会始终保持常驻显示，可随时继续切回其他设备。

---

### 5.2 专题二：拦截手表点击顶部胶囊自动拉回声音（已实现）

#### 原因分析
在手表电话 `InCallActivity.y()`（`handleIndicatorClickIntent`）中，如果当前音频不在手表上，点开胶囊回到通话界面时，手表会自动发出一条 `Hfp$ModifyCallAudio(type=3, 手表MAC)`（`cid=9`）并紧跟一条 `WatchCallChange(changeStatus=4)`（`cid=2`）。

#### 解决机制
* 实测两条消息间隔通常在数十毫秒以内，而用户在音频列表里手动点击切换设备不会伴随 `WatchCallChange(status=4)`。
* `OppoHealthHooks` 对 `ROUTE_BLUETOOTH`（且非虚拟占位 MAC、`silentState == 0`）的下行切换请求延迟 **200ms** 调度；若在 200ms 窗口内观察到 `WatchCallChange(status=4)`，则立即取消该次路由切换并记录 `Blocked auto switch-to-watch from watch capsule click`。

---

### 5.3 专题三：手表接听遵循手机默认音频设备（设计方案：蓝牙耳机优先，否则听筒）

> 注：本节为**规划设计文档**，当前代码分支仅包含专题一与专题二实现，尚未内置此自动路由策略。

#### 问题背景
当用户戴着蓝牙耳机（或未戴耳机只想用手机听筒）时，若从手表上点击“接听”按钮，手表会向手机发送蓝牙 HFP 的 `ATA` 接听指令，导致 Android 系统默认将该通电话的初始音频路由直接切到**手表自身**（`activeBluetoothDevice = 手表MAC`）。

#### 期望策略
从手表接听电话时，**遵循手机侧默认输出优先级**：
1. 若手机当前已连接**其他非手表蓝牙耳机**（如 TWS 耳机、头戴式耳机）→ 自动将音频切换到该蓝牙耳机；
2. 若手机当前**未连接其他蓝牙耳机**（仅连着手表）→ 自动将音频切回**手机听筒**（`ROUTE_EARPIECE`）。
3. 整通电话中仅在刚接听时自动修正一次，后续若用户主动在手机或手表上手动切换回手表，不再干扰。

#### 建议实现方案（`XiaomiInCallHooks`）
无需新增任何 Xposed 作用域，在 `com.android.incallui` 进程内即可实现：

1. **Hook 通话生命周期（确定“新通话”边界）**：
   * Hook `InCallServiceImpl.onCallAdded(android.telecom.Call)` 与 `onCallRemoved(android.telecom.Call)`：
   * 维护一个 `Set<String> sAutoRoutedCallIds`（或布尔标志 + 当前活跃 Call ID）及最近一次来电/去电接入时间戳 `sCallAddedAtMs`。
   * `onCallAdded` 时记录该通电话进入等待初始音频路由判断状态（例如允许接听后 2 秒内做一次纠偏）。
2. **识别“手表蓝牙设备”**：
   * **方案 A（系统属性识别）**：通过 `BluetoothDevice`（SDK 35+ 或反射 `BluetoothDevice.getMetadata(BluetoothDevice.METADATA_DEVICE_TYPE)` 判断是否为 `"Watch"`，以及 `BluetoothClass.getMajorDeviceClass() == BluetoothClass.Device.Major.WEARABLE`）。
   * **方案 B（OPPO 健康精准联动）**：由 `OppoHealthHooks` 在广播 `ACTION_CALL_AUDIO_STATE` 或握手时把当前绑定手表的 `bleMac` / `mac` 一并同步给 `XiaomiInCallHooks`，精确匹配手表 MAC（避免部分手表蓝牙类别被识别为通用耳机导致误判）。
3. **自动纠偏逻辑（在 `InCallServiceImpl.onCallAudioStateChanged(CallAudioState)` 中触发）**：
   * 仅当同时满足以下条件时执行一次：
     1. 当前有活跃通话（`Call.getState() == Call.STATE_ACTIVE`）且该通话尚未执行过自动纠偏；
     2. 距离刚接通不久（或在等待首次激活窗口内）；
     3. 当前系统路由 `audioState.getRoute() == CallAudioState.ROUTE_BLUETOOTH`，且 `audioState.getActiveBluetoothDevice()` 被识别为**手表**；
     4. 并未同时连接有线耳机（`supportedRouteMask` 不含 `ROUTE_WIRED_HEADSET`，若已插有线耳机则优先保留有线耳机或切向有线耳机）。
   * **目标选择**：
     * 遍历 `audioState.getSupportedBluetoothDevices()`，寻找第一个**非手表**的 `BluetoothDevice`（如 `iKF-W1 S`）：
       * **找到** → 在主线程调用 `TelecomAdapter.setAudioRoute(headsetDevice)`（优先蓝牙耳机）。
       * **未找到** → 在主线程调用 `TelecomAdapter.setAudioRoute(CallAudioState.ROUTE_EARPIECE)`（回落手机听筒）。
   * 标记该 `Call` 已处理，确保通话中用户后续在手表上手动选择“手表”时不会再次被自动切走。
4. **已知体验边界**：
   * 由于蓝牙 HFP 协议层面是由手表先发起 `ATA` 接听，手机底层 `Telecom` 会先建立短暂的手表 SCO 链路，`InCallServiceImpl` 在收到状态回调后再发起切换，因此接通瞬间会有约 **0.3 ~ 0.5 秒**的音频过渡延迟。
   * 需额外注意：若用户希望**直接在手表上接听并用手表通话**，开启此规则后会一并被切走；因此建议后续如实装该功能时，可在模块内提供一个偏好开关（例如 SharedPreferences / `XposedInterface.getRemotePreferences`）控制是否开启“手表接听自动回落默认设备”。

---

## 六、DexKit 自适应与本地缓存

为防止 OPPO 健康版本升级后混淆类名或方法名变动导致 Hook 失效，[OppoHealthDexResolver.java](app/src/main/java/com/opluswatch/audiobridge/OppoHealthDexResolver.java) 采用如下策略：

1. **包范围剪枝**：仅扫描 `com.heytap.health.telecom` 包，配合唯一字符串常量与参数/返回值类型约束，扫描耗时极低。
2. **版本戳缓存**：以 `appInfo.sourceDir`（`base.apk`）的 `lastModified + ":" + length` 作为唯一版本戳，将解析结果原子写入目标应用缓存目录 `cache/oplus_watch_audio_bridge_dexkit.properties`。
3. **快速命中与兜底**：同一版本 APK 下次启动时直接读取缓存（不加载 `libdexkit.so`）；若 DexKit 因异常未命中某个方法，自动回退到已验证的 OPPO 健康 `6.11.10` 默认符号名。

---

## 七、安装、使用与编译

### 运行环境要求
* 已 Root 的小米手机（澎湃 OS / MIUI），安装支持 **Xposed API 102** 的框架（如新版 LSPosed）。
* OPPO 健康（测试基线：`6.11.10`）与 小米通话 `com.android.incallui`（测试基线：`31.01.02`）。
* 手机与 OPPO 手表已在 OPPO 健康和系统蓝牙中正常配对。

### 使用步骤
1. 安装模块 APK 并在 LSPosed 管理器中启用 **OPPO Watch Audio Bridge**。
2. 确认模块作用域已勾选：
   * `com.heytap.health`（OPPO 健康）
   * `com.android.incallui`（小米通话 / 电话）
3. 强行停止 **OPPO 健康** 与 **小米通话**（或重启手机）。
4. 首次启用时在 OPPO 健康或系统蓝牙中断开并重连一次手表，完成握手伪装与能力下发。
5. 接听或拨打电话，即可在手表通话界面自由切换音频输出源且保持界面常驻。

### 编译构建
需要 JDK 17、Android SDK（`compileSdk 35`、`minSdk 31`）、Gradle 9.8.1 / AGP 9.5.1：

```bash
# 在项目根目录创建 local.properties 并配置 sdk.dir 后执行：
gradle assembleDebug
```

输出产物：`app/build/outputs/apk/debug/app-debug.apk`

---

## 八、目录结构与日志排查

```text
app/src/main/
├── AndroidManifest.xml
├── java/com/opluswatch/audiobridge/
│   ├── AudioBridgeModule.java        # Xposed API 102 入口 (onPackageReady)
│   ├── BridgeConstants.java          # 跨进程广播 Action、Extra、协议与虚拟路由常量
│   ├── OppoHealthDexResolver.java    # 基于 DexKit 2.0.3 的混淆目标动态解析与缓存
│   ├── OppoHealthHooks.java          # OPPO 健康侧握手伪装、门控放行、虚拟路由映射与双向桥接
│   └── XiaomiInCallHooks.java        # 小米通话侧 CallAudioState 同步与路由切换执行
└── resources/META-INF/xposed/
    ├── java_init.list                # API 102 入口类声明
    ├── module.prop                   # minApiVersion=102 / targetApiVersion=102
    └── scope.list                    # 默认作用域声明
```

### 排查关键日志（过滤 Tag：`OplusWatchAudioBridge`）
* `DexKit resolved in ...ms` / `DexKit: loaded cached targets`：混淆目标解析成功。
* `Spoofed DeviceInfoRequesterData.linkagePhone=1`：连接手表时握手伪装生效。
* `Hooked CallAudio$Builder.addData to keep watch UI open` & `Restored virtual MAC to ROUTE_...`：常驻手表界面虚拟路由映射生效。
* `Blocked auto switch-to-watch from watch capsule click`：成功拦截点胶囊导致的自动拉回。
* `Sent CallAudioState to OPPO Health` / `Forwarded CallAudioState to watch` / `Switched audio route to ...`：上下行音频控制链正常。
