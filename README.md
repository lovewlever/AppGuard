# AppGuard — Android 应用后台管控助手

通过自带极简 C 原生守护进程 **`appguardd`**（adb 以 shell 身份启动，无需 root、不依赖第三方 Shizuku）监听已接管应用的运行状态：**从最近任务划走立即停用**、**后台停留超时自动停用**、**新装应用自动停用**、**后台非法唤醒提醒**，并提供应用网格启动器（点击已禁用应用自动先启用再打开）。

目标环境：**原生 Android 14（API 34）**。最低支持 Android 8（API 26）。

---

## 一、核心功能

| 功能 | 行为 |
|---|---|
| 划走即禁 | 已接管 app 从最近任务划掉 → 立即执行 `pm disable-user --user 0`，图标从桌面消失 |
| 后台超时兜底 | 已接管 app 退到后台超过设定时长 → 自动停用（全局默认 5 分钟，可逐个 app 覆盖） |
| 新装自动停用 | 安装任意新 app → 自动选中并停用，发通知；通知上「取消并忽略」= 启用、移出名单且不再自动添加 |
| 首页网格启动器 | Tab 切换「已接管应用 / 所有应用」；点击卡片自动启用（如已禁用）并启动；长按可查看应用信息或隐藏 |
| 独立搜索页 | 搜索全部带桌面入口的应用（含已禁用、已隐藏、未接管），点击即启用并打开 |
| 全部应用列表 | 按「用户应用 / 系统应用 / 框架应用」筛选；可手动启用/停用或开关接管 |
| 后台非法唤醒提醒 | 未在名单里的 app **自启后**连续处于后台（非缓存）超过设定时长 → 仅发通知提醒，不自动停用 |
| 正在运行列表 | 展示每个应用的「前台 / 后台 / 缓存」状态、已运行时长、后台时长、非法唤醒后台时长 |
| 守护进程断连提醒 | `appguardd` 未连接/意外退出/鉴权失败 → 自动弹出常驻通知提示重新执行 adb 启动命令 |

> **分组规则**：平台核心包（`android` / `com.android.*` / `android.*` / `java.*`，且位于系统分区、系统 UID 或带系统标志）归为「框架应用」；系统分区预装但非核心的归为「系统应用」；`/data/app` 安装的第三方归为「用户应用」。

> **重要**：被停用的 app 只能回到 AppGuard 内点击启用。如果 `appguardd` 尚未启动，启用会失败——请记住文末的 adb 急救命令。

---

## 二、编译

用 Android Studio 打开 `AppGuard` 目录，等待 Gradle 同步完成，然后：

- 调试版：`./gradlew assembleDebug`
- 单元测试：`./gradlew testDebugUnitTest`
- 产物：`build-app/outputs/apk/debug/app-debug.apk`

**构建环境要求**：
- JDK：21（`sourceCompatibility` / `targetCompatibility = JavaVersion.VERSION_21`）
- NDK：固定 **`25.1.8937393`**（r26+ libc 默认开启 ARMv8.5 BTI，可能在 Cortex-A55 等 SoC 上触发 `SIGILL`）
- CMake：`3.22.1`
- ABI：`arm64-v8a`、`armeabi-v7a`

---

## 三、启动守护进程（`appguardd`）

AppGuard 不依赖 Shizuku，使用自带 C 守护进程 `appguardd`（源码位于 `app/src/main/cpp/appguardd.c`）：

1. 安装并打开一次 AppGuard，授予通知权限，并建议将电池设为「不受限制」。
2. 在 AppGuard 管理页右上角「设置」中点击 **「显示 adb 启动命令」**，复制生成的完整命令（已包含随机 256-bit 鉴权 token 与 `--token-file` 启动参数）。
3. 通过无线调试或电脑执行该命令：
   ```bash
   # 示例（请以 App 内复制的命令为准，含本机专属随机 token）：
   adb shell "cp '<nativeLibraryDir>/libappguardd.so' /data/local/tmp/appguardd \
     && chmod 755 /data/local/tmp/appguardd \
     && printf '%s\n' '<TOKEN>' > /data/local/tmp/appguardd.token \
     && chmod 600 /data/local/tmp/appguardd.token \
     && /data/local/tmp/appguardd --token-file /data/local/tmp/appguardd.token"
   ```
4. 回到 AppGuard，顶部状态条变为 **「● 守护进程已连接，监控运行中」** 即就绪。

> 若重启手机后需要重新激活，再次执行 App 内复制的同一条命令即可（token 会持久化在 App 的私有 SharedPreferences 中）。

### 调试日志

```bash
adb logcat -s AppGuard-Daemon:V AppGuard-Monitor:V
```

也可在管理页「设置 → 查看连接诊断」中直接查看最近连接日志。

---

## 四、技术实现要点

- **原生守护进程 `appguardd`**：
  - 使用 CMake `add_executable` 编译为动态链接 PIE 可执行文件（`RUNTIME_OUTPUT_NAME = libappguardd.so`），由 AGP 自动打包进 APK。
  - 仅依赖 bionic libc，后台化时重定向 stdin/stdout/stderr 到 `/dev/null`（避免 `adb shell` 阻塞）。
  - 监听回环 TCP `127.0.0.1:39345`（Android 14 SELinux 禁止 shell 在 `/data/local/tmp` 下 bind Unix socket）。
  - **安全鉴权**：强制校验共享随机 token（恒定时间比较 `ct_equal`），拒绝未授权请求；客户端协议为 `AUTH <token> CMD <base64(cmd)>\n`。
  - **健壮性**：忽略 `SIGPIPE`、完整 `read_line_dyn`/`write_all` 循环、动态输出缓冲（上限 4 MiB，避免大 `dumpsys` 输出在 64 KB 处被截断）、`fork + pipe + execv("/system/bin/sh", ...)` 同时捕获 stdout 与 stderr。
- **包名校验**：`ExecutorClient` 在拼接 `pm disable-user` / `pm enable` / `appops` 命令前校验包名格式。
- **并发与断连感知**：`ExecutorClient.bind()` 使用 `Mutex` 串行化，监听器使用 `CopyOnWriteArrayList`；区分传输层故障与命令非零退出码，守护进程意外退出后自动置 `ready = false` 并触发断连通知。
- **划走与前台识别**：轮询 `dumpsys activity recents` / `dumpsys activity activities` / `dumpsys window`，带解析为空安全护栏，防止误禁。
- **数据层**：Room 存储接管名单 `managed_apps`；SharedPreferences 存储全局设置、隐藏列表、排除列表与鉴权 token。
- **界面**：Jetpack Compose + Material 3 + Navigation 3，启用 edge-to-edge。

---

## 五、adb 急救命令（重要）

如果守护进程不可用、又有应用被停用，可在电脑上执行：

```bash
# 查看所有被停用的包
adb shell pm list packages -d

# 恢复指定应用
adb shell pm enable --user 0 <包名>

# 一次性恢复全部被停用的第三方应用
for p in $(adb shell pm list packages -d -3 | sed 's/package://'); do adb shell pm enable --user 0 $p; done
```

---

## 六、待做任务

- [ ] **唤醒检测**：按小时低频采样 `dumpsys batterystats --checkin`，结合 `dumpsys alarm` / `dumpsys jobscheduler` 定位唤醒来源。
- [ ] **多用户 / 分身兼容**：将硬编码的 `--user 0` 改为动态获取当前用户 ID。
- [ ] **ROM 兼容排查**：`dumpsys` 解析失败时在诊断面板展示原始输出片段。
