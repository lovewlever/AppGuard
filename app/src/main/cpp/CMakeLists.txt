cmake_minimum_required(VERSION 3.22.1)
project(appguardd C)

# appguardd：极简 shell 身份守护进程。
#
# 关键：编译成「动态链接的 PIE 可执行文件」，但把输出名改成 libappguardd.so。
# 原因：
#   1. 必须是 add_executable（生成带 PT_INTERP 的动态 PIE），内核 execve 时才有
#      动态加载器 /system/bin/linker64 来启动它。add_library(SHARED) 产出的是共享库，
#      没有 PT_INTERP，不能直接 exec 当可执行文件跑。
#   2. AGP 的 externalNativeBuild 只自动打包 .so 后缀的产物进 APK 的 lib/<abi>/，
#      add_executable 默认输出名 appguardd（无后缀）不会被打包。所以把 OUTPUT_NAME
#      设成 libappguardd.so，让 AGP 当作 native 库打进 APK。
#   3. 运行时 ExecutorClient 从 nativeLibraryDir 取出 libappguardd.so（实为可执行文件），
#      复制到 /data/local/tmp/appguardd 并 chmod +x 后直接 exec。
#
# 不能静态链接：Android 14 的 bionic 要求 ARM64 静态可执行文件 TLS 段 64 字节对齐，
# 而 NDK r25 静态链接产物 TLS 对齐只有 8，会启动即崩溃（SIGILL/SIGSEGV/abort）。
# 动态链接（依赖系统 linker64）则完全正常。
add_executable(appguardd appguardd.c)
target_link_libraries(appguardd c)
# 兼容 Android 15/16/17 模拟器与新设备的 16 KB 页大小（在 4 KB 设备上同样完全兼容）
target_link_options(appguardd PRIVATE -Wl,-z,max-page-size=16384)

# 输出名改为 libappguardd.so，让 AGP 把它当 .so 打进 APK 的 lib/<abi>/ 目录。
# 注意：add_executable 的可执行产物用 RUNTIME_OUTPUT_NAME 指定文件名最可靠。
set_target_properties(appguardd PROPERTIES
    RUNTIME_OUTPUT_NAME "libappguardd.so"
)

# 显式压低目标架构到 armv8-a（Cortex-A55 完全支持的基线），
# 避免 NDK 默认的较高版本指令在低端 SoC 上触发 SIGILL。
if(ANDROID_ABI STREQUAL "arm64-v8a")
    target_compile_options(appguardd PRIVATE -march=armv8-a)
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    target_compile_options(appguardd PRIVATE -march=armv7-a)
endif()
