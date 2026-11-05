# EarGuard · 耳机防误触（v2 · Shizuku 版）

给**耳夹式 / 入耳式蓝牙耳机**用的小工具：屏蔽耳机触控误触导致的**播放、暂停、切歌**，音乐照常播放。

跑步、出汗、反复调整佩戴时蹭到触控区，音乐突然暂停——这个场景它能处理。尤其适合**没有配套 App、手势写死在固件里**的公模 / 华强北方案。

## v1 为什么没用

v1 的做法是注册一个「声明自己在播放」的 MediaSession，指望系统把媒体键投给它。这条路在 Android 9 之后就不成立了：系统挑选按键接收方时，候选池来自**真实存在正在播放音频流的应用**。v1 从头到尾没播过一个采样点，所以永远不在候选池里，`onMediaButtonEvent()` 一次都不会被调用——界面上那个「已挡住 N 次」因此恒为 0。`FLAG_HANDLES_MEDIA_BUTTONS` 自 API 26 起也已废弃，不参与路由。

打包没问题，签名没问题，权限也没问题——错在原理。

## v2 怎么做的

用 Shizuku（shell 身份，不需要 root）调用系统的 `ISessionManager.setSessionPolicies(token, 3)`，给**每一个**媒体会话打上「不接收媒体按键」的标记：

- `1` = 不允许再设置媒体键 receiver
- `2` = 不作为媒体按键的投递目标
- `3` = 两个都打（本应用打的就是 3）

全部打上之后，系统「当前按键接收方」恒为空，耳机发来的 AVRCP 媒体键被系统直接丢弃。

- 不播放任何音频、不申请音频焦点、不做轮询、不读通知内容
- **没有白名单**：连自己、电话、导航、SystemUI 也一起打标。白名单是功能漏洞——白名单里的应用一旦真的开始播放，就会立刻变成按键接收方
- 关闭时精确还原；策略本身是内存态，系统重启后自动清零

## 前提

1. Android 8.0+（minSdk 26），建议 11+
2. 装好并激活 [Shizuku](https://shizuku.rikka.app/download/)（ADB 或 root 均可）
3. 授予本应用 Shizuku 权限
4. 授予「通知使用权」——**只用来枚举媒体会话，不读任何通知内容**（`onNotificationPosted` 是空实现）

## 用法

1. 打开应用，点「① 授权 Shizuku」
2. 点「② 用 Shizuku 自动授予通知使用权」。部分 ROM 改写了该命令会失败，此时改点「手动打开通知使用权设置」
3. 点中间的大圆开启
4. 下方会显示「已标记 x / y 个媒体会话」作为自检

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

需要 JDK 17、Android SDK build-tools 34、platforms/android-34。Shizuku 的两个 `classes.jar` 已提交在 `libs/`（来自 Maven Central 的 `dev.rikka.shizuku:api:13.1.5` 与 `:provider:13.1.5`，即各自 AAR 里的 `classes.jar`）。

> 本分支的代码**尚未经过完整编译与真机验证**：生成它的机器上没有 Java 也没有 Android SDK。首次构建若报错，先看 `build/javac.log`。

## 自检（真机）

```bash
# 1. 看按键接收方是否为空
adb shell dumpsys media_session | grep -i -A 3 "media button session"

# 2. 手动发一个播放键：音乐不该停
adb shell cmd media_session dispatch play
adb shell input keyevent 85    # KEYCODE_MEDIA_PLAY_PAUSE
```

期望：第 1 条里接收方为空；第 2 条音乐不暂停。

若音乐仍然暂停，说明系统用「上一个媒体键 receiver」兜底投递（`mLastMediaButtonReceiverHolder`），需要启用加固模式，说明见 `CHANGELOG-v2.md`。

## 隐私

- 不联网、不收集任何数据
- 通知使用权仅用于调用 `MediaSessionManager.getActiveSessions()` 枚举 token
- `onNotificationPosted` / `onNotificationRemoved` 是空实现，不读取通知内容

## 目录

```
AndroidManifest.xml            清单（含 ShizukuProvider 条目，写法待核对）
build.sh                       手工构建脚本
libs/                          Shizuku 的 classes.jar
src/com/earguard/
  MainActivity.java            界面与授权入口
  GuardState.java              进程内状态
  GuardEngine.java             Shizuku 绑定与打标调度
  EarNoticeListener.java       通知使用权：枚举 token + 会话变化
src/com/earguard/shizuku/
  IUserService.java            手写的 AIDL 桩（不需要 aidl 工具）
  PolicyBridge.java            shell 侧调 ISessionManager
  PolicyUserService.java       shell 侧用户服务
  Reconciler.java              全量打标算法
CHANGELOG-v2.md                本次改造说明、与设计文档的差异、未验证项
```

## 已知风险

- 部分 ROM 改写了 `MediaSessionService`，接口可能不存在或行为不同。应用会在界面上显示「没生效 / 降级」，不会静默失效
- `mLastMediaButtonReceiverHolder` 兜底可能让少数机型仍能暂停，见 `CHANGELOG-v2.md` 的加固说明
- `AndroidManifest.xml` 里 `ShizukuProvider` 的 `authorities` 与 `permission` 必须对照 Shizuku 官方 demo 核对一遍（本项目没有 Gradle 的 manifest merge，AAR 里的条目不会自动合并）
