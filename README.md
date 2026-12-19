# Akashic Android Shell — 支持锁屏后台虚拟屏的 AI 手机端侧执行器（v0.8.3）

**多端生态仓库**：[Core (`akashic`)](https://github.com/namei32/akashic) · [Plugins (`akashic-plugins`)](https://github.com/namei32/akashic-plugins) · **Android (`akashic-android-shell`)** · [Watch (`akashic-wrist`)](https://github.com/namei32/akashic-wrist)

**Akashic Android Shell**（`com.akashic.shell`，Android `minSdk 30` / `targetSdk 36`）是 [Akashic 个人 AI 系统](https://github.com/namei32/akashic) 的原生 Android 客户端。它解决了一个移动 Agent 最核心的痛点：**以前让 AI 操作手机，必须亮屏解锁、霸占你的屏幕，人一碰就乱套；现在 Akashic Shell 可以在手机息屏锁屏时唤醒一块独立的后台虚拟屏幕静默干活，全程不亮物理主屏、不抢前台焦点，需要人工确认时再平滑移交给你。**

---

## 一、装在手机上，实际能带来哪三种体验？

1. **手机锁着黑屏放兜里，AI 在后台替你办完事**
   - 无论你在工作、开车，还是在手表上点了一下确认，AI 都能在独立后台虚拟屏（`VirtualDisplay`）里打开美团、快递或音乐 App 查进度、比价加购物车或执行常规操作；你的物理主屏全程保持黑屏锁定。遇到支付、人脸或指纹确认时，自动停下并通知你接管。
2. **刷手机时随时呼出「看屏助理」，看完即走**
   - 看到一段复杂文章、商品页或聊天记录想让 AI 帮忙查证或记录，长按底部横条/系统默认助理即可唤出半屏浮层，自动压缩截屏发给你的私人 Akashic 并流式输出回答，不跳出当前 App。
3. **低功耗静默感知端侧状态，让 AI 真正“了解你的当下”**
   - 在完全受控的声明式规则下，低功耗上报关键事件（重要通知、前台应用停留、正在听什么歌、粗粒度位置变化以及手机亮屏/锁屏状态），既帮 `watch` 自主学习作息，也让手腕端准确做到“你正在玩手机就不震手表”。

---

## 二、工作原理一览

```mermaid
flowchart TB
    SRV["Akashic 服务端 (phone-use / phone-assist 插件)\n经长连接下发操作指令与订阅规则"]

    subgraph Phone["Android 手机端 · Akashic Shell (v0.8.3)"]
        ASSIST["原生看屏浮层助理\n随时唤起 · 截屏理解 · 通知直达热切"]
        ROUTER["双模调度器 (PhoneBridgeController)\n按权限与场景自动切换 后台虚拟屏 ↔ 亮屏前台"]
        BG["模式 A：UID 2000 后台独立虚拟屏\n锁屏静默运行不亮主屏 · Shell / 文件隧道"]
        FG["模式 B：无障碍亮屏前台降级\n不依赖无线调试 · 顶部常驻一键「停止」急停条"]
        SENSE["6 类低功耗事件感知引擎\n通知 · 前台会话 · AppOps · 媒体 · 定位 · 亮灭屏"]
    end

    SRV <-->|"SSE 长连接 + Bearer 鉴权"| ROUTER
    SRV <-->|"实时 / 批量事件上报"| SENSE
    SRV <--> ASSIST
    ROUTER -->|"已配对无线调试 (默认零打扰)"| BG
    ROUTER -->|"仅开无障碍或显式指定前台"| FG
```

---

## 三、四个核心工程难题与设计方案

### 1. 怎么做到“手机锁屏也能后台操作 App”，而且不点亮主屏、不抢用户正在用的应用？
- **解法**：通过系统无线调试拉起 **UID 2000** 本地助手，创建带 `FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED | FLAG_OWN_FOCUS | FLAG_STEAL_TOP_FOCUS_DISABLED` 与独立输入法策略（`DISPLAY_IME_POLICY_LOCAL`）的后台 `VirtualDisplay`。
  - 手机息屏锁屏时只唤醒虚拟屏自身的电源组，物理主屏保持黑屏；
  - 若目标 App 刚好停留在用户正在看的物理主屏上，后台直接拒绝抢占并返回 `PHONE_APP_IN_USE`，避免突然把用户正在刷的界面拽走；
  - 需要指纹/密码验证时支持 `hand_to_user` 将应用平滑移交主屏，完成后 `resume_from_user` 收回后台继续执行。

### 2. 手机重启后无线调试还没重连，AI 操控手机是不是就彻底瘫痪了？
- **解法**：设计**后台虚拟屏 + 亮屏前台双模自动降级**。即使无线调试离线，只要开启了系统无障碍服务且手机处于亮屏解锁状态，依然可无缝降级为前台操控（绝不偷偷点亮或绕过锁屏）。同时通过两道护栏防误操作：
  - **跨屏防串台**：前后台的 UI 控件 `@编号` 严格按 `displayId` 隔离，跨屏误传直接报错 `PHONE_NODE_WRONG_DISPLAY`；
  - **可见急停条**：前台操控时主屏顶部出现极窄的无障碍悬浮胶囊「`Akashic 前台 · ... [停止]`」，点击立即中断整组操作（`PHONE_USER_INTERRUPTED`）。

### 3. 长期驻留后台怎么控制耗电、防失控进程，且不弄脏用户剪贴板？
- **解法**：
  - 无障碍服务改为**按需监听事件**，空闲期几乎零唤醒；定位监听采用低功耗 `LocationAdapter`（最小位移与精度过滤）；
  - 文本输入直接覆写控件全文并回读确认，完全不碰系统剪贴板；
  - UID 2000 `execShell` 采用独立进程组（PGID）隔离并内置孤儿/温控 Watchdog，防止子进程泄漏拖慢手机；同时提供分块 `readFile` / `writeFile` 文件收发原语。

### 4. 如何降低配置门槛并保证日常更新方便？
- **解法**：首次无线调试配对成功后，助手自动将 `adbd` 切到本机 `127.0.0.1:5555`，之后离开 Wi-Fi 切 5G 流量依然保活自拉起；App 内集成 5 项权限进度引导页与 GitHub Releases 应用内检测更新；CI 通过 GitHub Actions 注入固定 PKCS12 密钥自动签名发布 Release APK。

---

## 四、双模操控规则速查表

| 当前手机权限状态 | 默认行为（`display="auto"` 或省略） | 显式传 `display="foreground"` | 显式传 `display="background"` |
| --- | --- | --- | --- |
| **已配对无线调试（UID 2000 助手在线）+ 无障碍** | **默认走后台独立虚拟屏**（不打扰主屏、不抢焦点） | **操控亮屏主屏前台**（`observe` 需亮屏、锁屏标 `[已锁屏]`；`action` 需亮屏且解锁） | 走后台独立虚拟屏 |
| **仅开启无障碍（未配对/未启用后台虚拟屏）** | **自动走前台主屏**（`observe` 需亮屏；`action` 需亮屏且解锁） | 操控亮屏主屏前台 | 直接报错（绝不静默降级） |
| **无障碍与无线调试都未开启** | 报错并提示在设置页开启权限 | 报错（`PHONE_A11Y_OFFLINE`） | 报错 |

> **前台硬约束**：主屏熄屏返回 `PHONE_SCREEN_OFF`，锁屏未解锁返回 `PHONE_SCREEN_LOCKED`；纯前台操作在 Turn 结束时只收起顶部提示条，绝不关闭或挪动用户主屏上的任何应用。

---

## 五、全权限开启指南与构建说明

安装 APK 并连上 Akashic 服务器后，首次引导页（及「设置 → 端侧手机控制」）会实时显示 **5 项权限与解锁能力**：

| 权限项 | 解锁的能力 | 开启方式 |
| --- | --- | --- |
| **1. 通知权限** | 定时任务提醒、主动消息推送、后台移交接管通知 | 引导页/设置页点「允许」 |
| **2. 后台无限制运行（忽略电池优化）** | 保活 SSE 长连接，减少锁屏与 Doze 断连 | 引导页/设置页点「允许」 |
| **3. 无障碍服务（必开）** | **立即解锁亮屏前台操控**、读取 UI 控件树、文本输入、截图与手势 | 引导页/设置页点「去开启」→ 系统无障碍列表中启用 Akashic |
| **4. 无线调试配对（强烈推荐）** | **解锁后台独立虚拟屏**、`phone_shell`（UID 2000）、`phone_file` 文件收发，并**自动授予第 3、5 项权限** | 见下方 4 步配对说明 |
| **5. 通知使用权 & 使用情况访问** | 低功耗事件流（通知、订单、媒体、前台时长、定位） | 完成第 4 步自动授予；未配对无线调试也可在设置页一键手动开启 |

> **一步到位路径**：直接完成 **1 → 2 → 4（无线调试配对）**，UID 2000 助手启动时会自动帮你授予第 3 项与第 5 项权限。

<details>
<summary>无线调试 4 步配对步骤</summary>

1. 在手机「系统设置 → 关于手机」连续点击版本号 7 次开启**开发者选项**。
2. 手机连接 Wi-Fi 后，在 Akashic Shell 引导页或设置页点「**无线调试**」，打开「开发者选项 → 无线调试」总开关。
3. 点击「**使用配对码配对设备**」，系统会弹出 6 位配对码窗口。
4. **不要切回 Akashic App**（切走会导致系统关掉配对窗口），直接**下拉通知栏**，在 Akashic 配对通知里填入 6 位配对码即可完成激活。

</details>

### 本地构建 Release APK

```bash
ANDROID_HOME=/path/to/android-sdk ./gradlew :app:assembleRelease
```

- 配套服务端：`phone-use@release`（兼容 `supports_foreground`、低功耗 `LocationAdapter` 与旧版协议）；
- 签名说明：CI 自动注入固定 PKCS12 发布密钥签名；本地未配置签名变量时，Release 构建回退到 debug 签名，包名仍为正式包名。只有 Debug 构建使用 `com.akashic.shell.debug`，可与正式版共存。
