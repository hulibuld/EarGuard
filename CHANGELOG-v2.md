# v2 改造说明

按 `HANDOFF.md` 第 5.3 / 6 / 7 / 8 节把 v1 改成 v2（Shizuku 全量打标）。下面记实现时**偏离文档**的三处（都有理由，不是漏做），以及必须在真机上确认的项。

## 与设计文档不同的三处

### 1. token 改为直接传 `MediaSession.Token`，不再拍平成 `byte[]`

文档 6.3 节建议把 token `writeToParcel` 后 `marshall()` 成字节数组跨进程传。这条路不成立：

- `MediaSession.Token` 内部装的是一个 Binder 引用（`ISessionController`）。Binder 引用必须由内核在**真实的 Binder 事务**里逐次翻译；拍平成 `byte[]` 再还原，拿到的是失效引用。
- `Parcel.marshall()` 对含 Binder 对象的 Parcel 在多数版本上直接抛异常。

所以 `IUserService` 的方法签名直接用 `MediaSession.Token`，让它走真正的 Binder 事务。`Reconciler` 仍然用 `byte[]` 做身份摘要（它是纯 Java、不引用 `android.*`，保持原样），由 `GuardEngine` 在两者之间做映射。

### 2. 不用 aidl 工具生成接口

`build.sh` 是纯手工构建，没有 Gradle 也没有 aidl 插件。`IUserService.java` 照 aidl 的生成规则手写（DESCRIPTOR + `onTransact` 的 switch + Parcel 代理），编译结果等价，少一个构建工具依赖。

`destroy()` 的交易码按 Shizuku 官方文档：AIDL 里写 `16777114`，服务端实际发 `16777115`。

### 3. 删除 `GuardService.java`

v1 的整套逻辑（伪造 `PlaybackState`、5 分钟 watchdog、`OnModeChangedListener` 自愈、吞键计数）在 v2.0 里全是死代码，留着只会让后来的人以为「声明正在播放」还是有效手段。v2.0 不需要前台服务——`NotificationListenerService` 由系统绑定、本身常驻。

## 必须核对的清单条目

`AndroidManifest.xml` 里这条：

```xml
<provider
    android:name="rikka.shizuku.ShizukuProvider"
    android:authorities="com.earguard.shizuku"
    android:enabled="true"
    android:exported="true"
    android:multiprocess="false"
    android:permission="android.permission.INTERACT_ACROSS_USERS_FULL" />
```

为什么必须手工声明：13.1.5 的 `api` 与 `provider` 两个 AAR 的清单里都没有 `<provider>` 条目（api 是空清单，provider 只有一条权限和一条 `moe.shizuku.client.V3_SUPPORT` 元数据），而官方 README 明确要求「Add `ShizukuProvider` to `AndroidManifest.xml`」。

为什么 `authorities` 和 `permission` 待核对：官方 README 网页上的那段示例代码块是空的，AAR 里也读不到。这里按 `${applicationId}.shizuku` 的形式写死成 `com.earguard.shizuku`。

`moe.shizuku.client.V3_SUPPORT` 这条元数据已从 provider AAR 的清单手工抄进 `<application>`。

验法：装上后看能不能连上 Shizuku（界面诊断区会显示 `Shizuku：已连接，uid=2000`）。连不上就先拿这条与官方 demo 逐字比对。

## 未验证项

| 项 | 状态 |
| --- | --- |
| 完整 Android 编译 | **未做**。生成代码的机器没有 Java 也没有 Android SDK，`build.sh` 与全部 Java 一次编译都没跑过 |
| 真机功能验证 | **未做**。需要 `./build.sh` 出包 → 装机 → 跑验证矩阵 |
| ROM 改写 `MediaSessionService` | 待验证。应用会显示「降级 / 没生效」，不会静默失败 |
| `mLastMediaButtonReceiverHolder` 兜底漏键 | 待验证。漏键则按文档 5.3 节启用 v2.1 加固（把 `Reconciler.OWN_SESSION_MODE` 改为 `true`，并补自己的 MediaSession、`setMediaButtonReceiver` 和极短静音脉冲） |
| `cmd notification allow_listener` 可用性 | 待验证。失败时界面提供手动授权入口 |
| hidden API 限制 | 依据 Shizuku 官方文档「There are no restrictions on non-SDK APIs in the user service process」，用户服务进程里反射拿 `ISessionManager` 不需要额外绕过。真机若报 `ClassNotFoundException` 再处理 |

## 验证步骤

1. `./build.sh` 出包，装 `EarGuard.apk`
2. 授权 Shizuku + 通知使用权，开大圆，界面应显示「已标记 x / y 个媒体会话」
3. `adb shell dumpsys media_session | grep -i -A 3 "media button session"` → 应为空
4. `adb shell cmd media_session dispatch play` → 音乐不该暂停；`adb shell input keyevent 85` 同理
5. 反复切歌、换播放器、开关蓝牙、锁屏解锁，每次回看第 3 步
6. 关闭防护 → 所有会话策略回 0，音乐 App 行为完全恢复

第 4 步失败（音乐仍暂停）说明走到了 holder 兜底，需要 v2.1 加固。
