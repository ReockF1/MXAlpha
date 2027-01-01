# MX Alpha

MX Alpha（包名 `com.mx.alpha`）是一个基于 **KernelSU Manager 的 Miuix UI**、后端适配 **Magisk Alpha** 的管理器实验/预览项目。

## 功能

- Miuix 风格管理器界面（主页、超级用户、模块、设置、关于）
- Magisk Alpha 后端：
  - 读取 Alpha `magiskd` / MagiskSU 版本与运行状态
  - 超级用户列表与 App Profile 开关写入 Magisk `policies`
  - Magisk 模块列表、启用/禁用、卸载、安装
- 首次启动自动释放 Alpha 原生组件到 `/data/adb/magisk`
- 内置 boot 镜像修补：
  - 在未 root 的 App 进程内运行 Alpha `boot_patch.sh`
  - 产物输出到公共 `Download/magisk_patched.img`
- 还原原厂镜像（不自动重启）
- 完全卸载 Magisk 数据（不自动重启）
- 统一的重启按钮（通过 Magisk root 执行 `svc power reboot`）
- 已重新编译 Alpha 原生库，使 `magiskd` 按包名 `com.mx.alpha` 自动信任管理器

## 当前状态

已实测设备：

- Redmi K40 (alioth)
- LineageOS 24.0 / Android 17 / SDK 37
- 内核 4.19.325-cip137-st21-perf-ge581642becc4
- A/B 槽位 `_b`

已验证流程：

1. 用管理器内置修补原版 `boot.img`，生成可启动镜像；
2. 刷入后重编 Alpha daemon 正常启动（`0972f67d-miuix-debug:MAGISK:D`）；
3. 清空 `policies` 后启动管理器仍能自动获得 root 并完成自举；
4. 授权 MT 管理器、Shizuku 等第三方应用获取 root；
5. 还原镜像、完全卸载不自动重启；
6. 内置直接安装写入当前槽位并做 SHA256 校验。

## 目录说明

- `app/`：Android 管理器源码
- `app/src/main/assets/magisk/`：修补/自举使用的 Alpha 原生组件与脚本
- `app/src/main/jniLibs/arm64-v8a/`：内置修补运行时使用的 Alpha 原生库
- `patches/alpha-manager-identity.patch`：对 Magisk Alpha 源码的管理器识别修改（包名改为 `com.mx.alpha`，简化 `check_apk`）
- `LICENSE`：GPLv3

## 构建

需要 JDK 25、Android SDK（platform android-37.x / build-tools 37.0.0）以及可用的 Gradle 环境：

```powershell
.\gradlew.bat :app:assembleDebug --console=plain
```

产物位于 `app/build/outputs/apk/debug/`。

## 上游更新

仓库包含上游同步工具 `tools/sync_upstream.py`，基线提交记录在 `tools/upstream_state.json`：

```powershell
python tools/sync_upstream.py                 # 只 fetch 并检查是否有更新
python tools/sync_upstream.py --apply         # 应用管理器上游补丁 + Alpha 安全快进
python tools/sync_upstream.py --apply --build # 同步后编译 debug APK
```

默认布局要求同级目录存在 `KernelSU` 和 `Magisk-Alpha` 两个上游 clone，可用 `--kernelsu`、`--alpha` 覆盖路径。脚本只在工作区干净时修改文件；补丁或 stash 冲突会中止且不会覆盖状态。同步后请先检查 `git diff` 并完成真机验证，再提交和发布。

## 上游与许可证

- UI 上游：[KernelSU](https://github.com/tiann/KernelSU)（GPLv3）
- Root 上游：[Magisk Alpha](https://github.com/vvb2060/Magisk)（GPLv3）
- 本项目为社区实验性预览，与 KernelSU / Magisk 原作者无官方关联。

本项目遵循 GNU General Public License v3.0，详见 `LICENSE`。对 Alpha 原生组件的修改见 `patches/alpha-manager-identity.patch`。
