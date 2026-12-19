# AppGuard — Android 应用后台管控助手

通过 Shizuku（adb 授权，无需 root）监听已选应用的运行状态：**从最近任务划走立即停用**、**忘划走则后台停留超时自动停用**、**新装应用自动停用**，全部应用列表可一键启用。

目标环境：**原生 Android 14（API 34）**。最低支持 Android 8（API 26）。

---

## 一、它能做什么

| 功能 | 行为 |
|---|---|
| 划走即禁 | 已选 app 被从最近任务划掉 → 立即 `pm disable-user`，图标从桌面消失 |
| 后台超时兜底 | 已选 app 退到后台后停留超过设定时长 → 自动停用（全局默认 5 分钟，可逐个 app 覆盖） |
| 新装自动停用 | 安装任意新 app → 自动选中并停用，发通知；通知上「取消」= 启用并移出已选名单 |
| 首页网格 | 启动后网格展示所有已接管（已选）应用；点击卡片：已禁用则先启用再打开该 app，已启用则直接打开；右上角设置进入完整管理页 |
| 全部应用列表 | 显示全部 app 及已启用/已禁用状态，并按「系统应用 / 用户应用 / 框架应用」分组筛选；点图标 = 启用该 app（仍留在已选名单继续管控） |
| 已选名单 | 只有选中的 app 才受以上规则约束，其余一律不碰；在「已选名单」页点击应用：已禁用则启用后打开，已启用则直接打开；每行提供「立即禁用」按钮可手动停用该 app |
| 后台非法唤醒运行时长 | 未在名单里的 app **自启后**连续处于后台（非缓存）超过设定时长（默认 5 分钟）→ 发通知提醒加入管理名单，**不自动添加、不自动停用**；用户自己打开过（进程启动后有 ACTIVITY_RESUMED 记录）的不计入、不提醒 |
| 正在运行列表 | 管理页第三个标签页，展示每个正在运行的应用处于「前台 / 后台 / 缓存」哪种状态、进程已运行时长、后台运行时长、非法唤醒后台运行时长；可下拉刷新，可一键「加入名单」 |
| Shizuku 失效提示 | 检测不到 Shizuku → 常驻通知提示重新授权，避免"已停用 app 打不开又不知为何" |

> **分组规则**：平台核心包（`android` / `com.android.*` / `android.*` / `java.*`，且位于系统分区、系统 UID 或带系统标志）归为「框架应用」；系统分区预装但非核心的归为「系统应用」；`/data/app` 安装的第三方归为「用户应用」。

> **重要**：被停用的 app 只能回到本 App 列表里点图标启用。如果 Shizuku 未授权，启用会失败——所以请务必保持 Shizuku 可用，或记住文末的 adb 急救命令。

---

## 二、编译

用 Android Studio（Koala 或更新版本）打开 `AppGuard` 目录，等待 Gradle 同步完成，然后：

- 调试版：菜单 `Run > Run 'app'`，或命令行 `./gradlew assembleDebug`
- 产物：`build-app/outputs/apk/debug/app-debug.apk`（交付副本：`dist/app-debug.apk`）

**本机构建环境（已配置）**：
- JDK：Temurin 21，位于 `D:\SDK\jdk-21.0.13.1+2`（`JAVA_HOME` 指向它）
- Android SDK：`E:\SDK\Android`（见 `local.properties`），platform 34 / build-tools 34.0.0
- Gradle wrapper：8.7，首次同步需联网下载依赖

> 源码编译目标已设为 Java 21（`sourceCompatibility` / `jvmTarget = 21`）。若换机器编译失败，优先检查 JDK 是否为 17+。

---

## 三、安装与授权（按顺序做）

### 1. 安装 Shizuku

从 https://github.com/RikkaApps/Shizuku/releases 下载最新版 Shizuku 并安装。

### 2. 用无线调试激活 Shizuku（你选的方式）

原生 Android 14：

1. 设置 → 关于手机 → 连点「版本号」7 次开启开发者选项
2. 开发者选项 → 打开「无线调试」
3. 进入「无线调试」→ 使用配对码配对设备 / 或直接启用
4. 打开 Shizuku App，它会自动检测到无线调试并启动，显示「运行中」
   - 若 Shizuku 提示需要授权，按它给出的命令在电脑 adb 执行：
     ```
     adb shell sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh
     ```

> 你已说明会开机后手动开无线调试激活。每次 Shizuku 断开后，AppGuard 会弹常驻通知提醒你重新授权。

### 3. 安装 AppGuard

`adb install app-debug.apk`，或 Android Studio 直接运行。

### 4. 在 AppGuard 里连接 Shizuku

打开 AppGuard → 顶部状态条若显示「Shizuku 未连接」→ 点击它 → 在弹窗里允许 Shizuku 权限。
状态变为「Shizuku 已连接，监控运行中」即成功。

> App 启动时会自动检测 Shizuku 服务，一旦就绪就自动连接——即使你先进了 Shizuku 授权、后打开 AppGuard 也没问题。

**如果提示「Shizuku 连接失败」**，App 会直接显示具体原因（不再是笼统的失败）。也可以打开右上角齿轮 → **查看连接诊断**，里面记录了每一步（binder 状态、权限检查、命令探测、异常原因）。还可以用电脑抓完整日志：

```bash
adb logcat -s AppGuard-Shizuku:V
```

常见原因：
- `Shizuku binder 未就绪` → Shizuku 服务没在运行，去 Shizuku App 确认显示「运行中」
- `Shizuku 权限未授予` → 在 Shizuku App 的「授权应用」列表里给 AppGuard 授权
- `命令执行通道不可用` → 探测命令失败，把诊断日志发我

### 5. 授予通知权限

首次启动会弹通知权限请求，点「允许」——否则前台服务和停用通知都看不到。

### 6. 忽略电池优化（防止服务被杀）

设置 → 应用 → AppGuard → 电池 → 设为「不受限制 / 不优化」。
（原生 Android 里也可以在 App 内通过系统弹窗授权，本版本请手动设置。）

### 7. 开始选择

在「全部应用」页，打开你想管控的 app 右侧开关。系统核心 app、Shizuku、AppGuard 自身不可选（已内置保护）。

---

## 四、可调设置

右上角齿轮进入：

- **全局后台超时**：默认 5 分钟，所有未单独设置的已选 app 都用它，范围 1–1440 分钟
- **单个 app 超时**：在列表里点该 app 的「超时」按钮，留空表示跟随全局
- **新装 app 自动停用**：总开关，可关掉
- **后台非法唤醒运行时长**：总开关 + 运行时长（分钟，默认 5）；只提醒，不会自动加入名单或停用。「非法唤醒」指进程启动后没有出现过用户可见启动（自启 / 被推送拉起）；使用记录权限由 App 通过 shell 自动授予，拿不到时暂停提醒
- **Shizuku 连接**：断开时可重新授权

---

## 五、adb 急救命令（重要）

如果 Shizuku 长时间不可用、又有 app 被停用导致手机不好用，用电脑执行：

```bash
# 查看所有被停用的包
adb shell pm list packages -d

# 恢复某个 app（把 <包名> 换成实际的）
adb shell pm enable --user 0 <包名>

# 一次性恢复全部被停用的第三方 app
for p in $(adb shell pm list packages -d -3 | sed 's/package://'); do adb shell pm enable --user 0 $p; done
```

---

## 六、真机验证清单（原生 Android 14）

按下面顺序验证，每一步都过了再进行下一步：

1. **Shizuku 连接**：AppGuard 状态条显示「已连接」
2. **列全应用**：「全部应用」页能看到系统 app 和第三方 app 齐全（验证 QUERY_ALL_PACKAGES 生效）
3. **选中一个 app**：选一个不重要的第三方 app 打开开关
4. **划走即禁**：打开该 app → 从最近任务划掉 → 等 5 秒 → 回列表看它是否变成停用、桌面图标是否消失
5. **点图标启用**：在列表点该 app 图标 → 应能重新打开，且仍在名单里
6. **后台超时**：打开该 app → 按 Home 退到后台（不要划走）→ 把全局超时临时设成 1 分钟 → 等 1 分多钟 → 应自动停用
7. **新装自动停用**：装一个新 app → 应收到通知且该 app 被停用；点通知「取消」→ 应启用并移出名单
8. **Shizuku 失效提示**：在 Shizuku 里停止服务 → AppGuard 应弹「Shizuku 未授权」常驻通知
9. **重启恢复**：手机重启 → 手动激活 Shizuku + 无线调试 → 打开 AppGuard → 应自动恢复监控

> 如果第 4 步（划走检测）不生效，多半是 `dumpsys activity recents` 的输出格式解析没匹配上。工程里对这种情况做了保护：解析失败时不会误禁 app，只有后台超时规则生效。可以 `adb shell dumpsys activity recents` 看实际输出，把格式发我调整 `ShellParsers.parseRecents()` 的正则。

---

## 七、技术实现要点

- **高权限**：Shizuku 服务端的 `newProcess` 能力（在 shell 进程 UID 2000 下执行命令），执行 `pm disable-user` / `pm enable` / `dumpsys`。**刻意不使用 UserService**——部分 MediaTek 机型 ROM 在 `LoadedApk.makeApplicationInner` 里调用了 `Application.getProcessName().equals(...)`，而 Shizuku 的 UserService 辅助进程里该方法返回 null，导致 UserService 启动即 NPE 退出（Shizuku 官方 issue #1198 / #2648）。`newProcess` 直接在服务端 `Runtime.exec`，不加载本 APK 的类，可稳定绕开。
- **划走检测**：轮询 `dumpsys activity recents`，对比上一轮与当前轮最近任务列表，消失即判定划走。带"解析为空则跳过"的安全护栏，避免误禁。兼容 `A=<uid>:<包名>`（Android 14 原生格式）和 `A=<包名>` 两种任务头写法。
- **后台计时**：app 离开前台时记时间戳，超过阈值（子上限优先，否则全局）即停用。
- **前台识别**：`dumpsys activity activities` 的 topResumedActivity / ResumedActivity，兜底用 `dumpsys window` 的 mCurrentFocus。**不需要 PACKAGE_USAGE_STATS 权限**。
- **运行状态识别**：`dumpsys activity processes` 解析每条 `ProcessRecord` 的 `curProcState`，按 AOSP 常量归类为 前台（0–3）/ 后台（4–15）/ 缓存（16–19）；进程已运行时长取自 `ps -A -o PID,ETIME,NAME`（不支持时退回 `ELAPSED`，都失败则显示"未知"）。解析不到状态时按"不判定"处理，不会误报。
- **包可见性**：声明 `QUERY_ALL_PACKAGES`，保证列全应用并收到 `PACKAGE_ADDED` 广播。
- **数据**：Room 存已选名单和每个 app 的配置；SharedPreferences 存全局设置。
- **保活**：`BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` 自启 + 前台常驻服务 + `START_STICKY`。
- **界面**：Jetpack Compose + Material3；页面跳转使用 Navigation3（`NavDisplay` + `rememberNavBackStack`），全应用启用 edge-to-edge，系统栏透明。

---

## 八、已知限制

- 每次手机重启后需手动开无线调试激活 Shizuku（你的既定用法），期间被停用的 app 打不开，App 会提示。
- 「一键清理」会清空最近任务，按规则等同"全部划走"，名单内 app 会被批量停用。
- 系统核心 app（uid < 10000）被保护，不可选，防止变砖。
- 划走检测依赖 `dumpsys activity recents` 的文本格式，不同 ROM 可能不同；原生 Android 14 已验证格式。

---

## 九、待做任务

### 1. 唤醒检测（尚未实现）

目标：识别"应用被反复唤醒"（闹钟、Job、推送、同步等），而不只是"一直待在后台"。

- [ ] **数据源接入**：`dumpsys batterystats --checkin`（结构化 CSV，比普通 dumpsys 文本稳定），读取每个 UID 的 Wakeups（alarm / job / sync）计数；两次快照求差得到"每小时唤醒次数"。
- [ ] **调度来源定位**：`dumpsys alarm`、`dumpsys jobscheduler` 用来回答"是谁在唤醒、调度了什么"，只作为原因定位，不作为次数统计。
- [ ] **冷启动补充**：EventLog 的 `am_proc_start` 按包统计每小时次数，能发现"进程被杀后又被拉起"；注意它看不到进程存活期间的热唤醒。
- [ ] **阈值与提醒**：可配置"每小时唤醒超过 N 次"触发通知提醒，默认只提醒、不自动停用；系统组件、Doze 白名单应用需要排除。
- [ ] **采样频率**：BatteryStats 输出大、耗 CPU，按小时级低频采样，不放进 5 秒轮询。
- [ ] **通用性**：先做能力探测（命令是否可用、输出格式是否匹配），解析失败按"不判定"处理，避免在非原生 ROM 上误报。

### 2. 其他通用化项

- [ ] `pm disable-user --user 0` 的用户号改为动态获取当前用户，兼容分身 / 工作资料。
- [ ] `dumpsys` 文本解析失败时在设置页显示原始输出片段，方便其他机型排查。
