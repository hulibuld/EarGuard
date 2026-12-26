# EarGuard · 耳机防误触（v2.5 · Shizuku + 通知双重保障）

给**耳夹式 / 入耳式蓝牙耳机**用的小工具：屏蔽耳机触控误触导致的**播放、暂停、切歌**，音乐照常播放。

跑步、出汗、反复调整佩戴时蹭到触控区，音乐突然暂停——这个场景它能处理。尤其适合**没有配套 App、手势写死在固件里**的公模 / 华强北方案。

## 它怎么拦住媒体键

三条通道按可用性自动切换，不用手动选：

1. **Shizuku 系统级引擎（首选）**：以 shell 身份调用 `MediaSessionManager.setOnMediaKeyListener`，在系统把媒体键派发给任何音乐 App 之前直接吞掉；同时对活跃会话打 `ISessionManager.setSessionPolicies(token, 3)` 加固。零播控卡片污染，不播放音频、不申请音频焦点、不读通知内容。
2. **通知使用权热备**：Shizuku 没启动或断开时，由 `FallbackMediaGuard` 接管，配合 `OnActiveSessionsChangedListener` + `AudioPlaybackCallback` 事件驱动重夺队首；Shizuku 恢复后立即释放自己的会话。
3. **零权限兜底**：两者都未授权时，靠 `AudioPlaybackCallback` 尽力拦截。

策略位 `3` = `1`（不允许再设置媒体键 receiver）+ `2`（不作为媒体按键投递目标）。关闭防护或一键还原时会精确撤销本应用施加的状态；策略是内存态，系统重启后自动清零。

**没有白名单**：白名单里的应用一旦真的开始播放，就会立刻变成按键接收方，所以连自己、电话、导航、SystemUI 也一起处理。

## 前提

1. Android 8.0+（minSdk 26），建议 11+
2. 推荐装好并激活 [Shizuku](https://shizuku.rikka.app/download/)（ADB 或 root 均可），授予本应用 Shizuku 权限
3. 可选授予「通知使用权」作为热备——**只用来枚举媒体会话，不读任何通知内容**（`onNotificationPosted` 是空实现）

## 用法

1. 打开应用，点「① Shizuku 系统级引擎」右侧「去授权」
2. 点「② 通知使用权热备」右侧「一键授权」；部分 ROM 改写了该命令会失败，此时改点「手动设置」
3. 点中间的大圆开启防护
4. 展开「运行诊断」看当前通道、已标记会话数、耳机连接状态
5. 可把「耳机防误触」磁贴加到下拉状态栏，运动前一键开关；「耳机断开时自动关闭防护」默认可按场景开关

## 能力边界（必须知道）

| 耳机动作 | 能不能拦 |
| --- | --- |
| 单击 / 双击 / 三击（播放、暂停、切歌） | 能 |
| 接挂电话（HOOK 作为通话键） | 不拦也不需要拦，走 Telecom |
| 滑动调音量（AVRCP Absolute Volume） | 拦不住 |
| 长按唤语音助手 | 拦不住 |
| 降噪 / 通透切换 | 拦不住（耳机本地或私有协议） |

后三类不走手机的媒体键通道：滑动走音量通道，语音助手走 `KEYCODE_VOICE_ASSIST` 或厂商私有协议，降噪切换在耳机本地完成。手机侧的应用碰不到它们。

接电话、导航播报的实际播放不受影响；通话中、导航中耳机媒体键同样不生效，这是预期行为。

## 构建

没有 Gradle，纯手工脚本：

```
./build.sh
```

需要 JDK 17、Android SDK build-tools 34、platforms/android-34。Shizuku 的 `classes.jar` 已提交在 `libs/`（来自 Maven Central 的 `dev.rikka.shizuku:api:13.1.5` 与 `:provider:13.1.5`，即各自 AAR 里的 `classes.jar`）。

首次构建若报错，先看 `build/javac.log`。仓库根目录的 `EarGuard.apk` 是已构建的签名包；`earguard.keystore` 只留在本地，不进仓库。

## 自检（真机）

```bash
# 1. 看按键接收方是否为空
adb shell dumpsys media_session | grep -i -A 3 "media button session"

# 2. 手动发一个播放键：音乐不该停
adb shell cmd media_session dispatch play
adb shell input keyevent 85    # KEYCODE_MEDIA_PLAY_PAUSE
```

期望：第 1 条里接收方为空；第 2 条音乐不暂停。若 Shizuku 引擎生效，系统会直接吞掉按键；若走通知热备，界面状态会显示「通知通道热备防护中」。

## 隐私

- 不联网、不收集任何数据
- 通知使用权仅用于枚举媒体会话与监听会话变化，不读取通知内容
- `onNotificationPosted` / `onNotificationRemoved` 是空实现

## 目录

```
AndroidManifest.xml            清单（含 ShizukuProvider 条目）
build.sh                       手工构建脚本
libs/                          Shizuku 的 classes.jar
src/com/earguard/
  MainActivity.java            界面与授权入口
  GuardState.java              进程内状态
  GuardEngine.java             三级热备调度、Shizuku 绑定与蓝牙耳机感知
  FallbackMediaGuard.java      通知使用权热备引擎
  GuardTileService.java        下拉状态栏磁贴
  EarNoticeListener.java       通知使用权：枚举 token + 会话变化
src/com/earguard/shizuku/
  IUserService.java            手写的 AIDL 桩（不需要 aidl 工具）
  PolicyBridge.java            shell 侧调 ISessionManager
  PolicyUserService.java       shell 侧用户服务：OnMediaKeyListener + 策略打标
  Reconciler.java              全量打标算法
CHANGELOG-v2.md                改造说明与设计文档差异
```

## 已知风险

- 部分 ROM 改写了 `MediaSessionService`，`setOnMediaKeyListener` 或策略接口可能不存在或行为不同。界面会显示当前通道和诊断信息，不会静默失效
- 少数机型在 Shizuku 不可用时，通知热备仍可能被「上一个媒体键 receiver」兜底漏键，此时请启用 Shizuku
- `AndroidManifest.xml` 里 `ShizukuProvider` 的 `authorities` 与 `permission` 需要按目标 Shizuku 版本核对（本项目没有 Gradle 的 manifest merge，AAR 里的条目不会自动合并）
