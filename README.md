# DiPlay SS-11

这是吉利 GKUI SS-11 车机的 DiPlay 适配补丁，对应 SS11-r15，版本号 95。

## 上游项目与依赖

| 项目 | 用途 |
| --- | --- |
| [DiPlay-Geely-Android43 C7A-R2](https://github.com/xikai6282/DiPlay-Geely-Android43/releases/tag/gkui12-c7a-r2-20261028) | 本仓库的直接构建基线。SS-11 补丁在其基线 APK 和配套源码之上修改车机接口、连接流程和热点处理。 |
| [xcertplay（shilapi）](https://github.com/shilapi/xcertplay) | DiPlay 的上游 CarPlay 接收端，提供投屏会话的基础。 |
| [DiAuto](https://github.com/shihabal3amri/DiAuto) | 上游 DiPlay 首页和设置界面的来源之一。 |
| [BTstack](https://github.com/bluekitchen/btstack/tree/9edb5d82ea6ec4466a393415d65030929330acdf) | SS-11 原生蓝牙桥的依赖，负责经典蓝牙配对和 RFCOMM。 |

上游也向 [LIVI](https://github.com/f-io/LIVI) 和 [Showcase](https://github.com/amineross/showcase) 的协议研究致谢。其他组件的出处及许可见 [上游声明](UPSTREAM-NOTICES.md)。

## 适配范围

目前只确认支持吉利 GKUI 1.2 的 **SS-11 车机**，设备代号 `g0009h`，平台 `mt6735`，Android 5.1。请以车机设备代号和固件为准。同一车型的不同年款或配置可能搭载不同车机。

在一台 SS-11 上验证过有线 CarPlay，以及使用原厂热点的无线 CarPlay，其中包括蓝牙 RFCOMM 握手、切换至 Wi-Fi、投屏和媒体音频。其他车机、固件和第三方热点尚未验证。

## 源码

- `ss11-adaptation/` 车机适配 Java 源码、smali 修改脚本、热点启动源码和 APK 构建脚本。
- `ss11-adaptation/native/` MediaTek STP 蓝牙桥的源码、构建脚本和车机侧启动脚本。桥接进程以 root 运行，连接时接管蓝牙控制器并在退出后恢复原厂服务。

## 构建 APK

准备上游 C7A-R2 发布页的基线 APK 和 `DiPlay-GKUI12-C7A-R2-source.zip`，以及 PowerShell 7、Python 3.9+、JDK 8、Android SDK API 22、Build Tools 30.0.3 和 smali/baksmali 3.0.9。设置 `JAVA_HOME` 和 `ANDROID_HOME` 后执行：

```powershell
./ss11-adaptation/build.ps1 -BaseApk <APK路径> -SourceArchive <源码ZIP路径> -SmaliJar <smali路径> -BaksmaliJar <baksmali路径>
```

输出是 `ss11-adaptation/build/DiPlay-SS11-r15-unsigned.apk`。构建会移除基线 APK 中的 `assets/offline-mfi/` 认证资产。安装需要用自己的密钥签名。完整 CarPlay 连接还需要有权使用的认证材料，公开仓库不提供认证资产、车机配对记录或任何签名密钥。

## 构建 SS-11 蓝牙桥

使用 Zig 0.15.2 和 [BTstack](https://github.com/bluekitchen/btstack) 的 `9edb5d82ea6ec4466a393415d65030929330acdf` 提交：

```powershell
./ss11-adaptation/native/build-native.ps1 -BtstackRoot <BTstack目录> -Zig <zig.exe路径>
```

## 安装与首次无线配对

1. **核对车机并准备维护权限。** 使用车机的 ADB 维护入口，检查 `adb devices` 是否显示 `device`，再读取 `ro.product.device`、`ro.hardware` 和 `ro.build.version.release`。部署蓝牙桥需要车机管理员提供 root 权限和 BusyBox。普通 APK 安装只能部署应用部分。
2. **构建、签名并安装 APK。** 先备份已有版本及配置，由车机管理员按固件支持的方式安装。实测固件曾拒绝 `pm install`，遇到这种情况应先核对该固件的安装方式和回滚路径。可先用 USB 验证出画和声音。
3. **部署无线蓝牙桥。** 管理员在 `/data/local/ss11-iap2/` 放置 `iap2-relay`、`start-iap2.sh`，并将 `lease-iap2.sh` 部署为 `lease.sh`。按本车机和本手机配置 `local-address` 与 `phone-address`。桥接使用本地管理的单播地址，配对模式与日常启动必须使用同一个地址。桥接使用控制器期间，原车蓝牙服务可能短暂中断。
4. **完成首次配对。** 停车操作，拔下 USB 数据线。车机管理员临时启动桥的配对模式，让 `DiPlay Wireless` 可被发现。在 iPhone 的「设置 → 蓝牙」中点选它，核对手机和桥接日志里的六位码，一致时由手机用户点「配对」。换手机或清除配对记录后需要重新配对。
5. **验证无线链路。** 结束临时配对模式后启动日常桥接，打开车机原厂热点，在 DiPlay 中选择无线连接。如 iPhone 询问是否允许 CarPlay，由手机用户处理。保持 USB 拔出，实际检查投屏、触控和媒体音频。完成部署后，日常连接由蓝牙桥处理，电脑和 ADB 只用于部署与排障。

### 用 AI Agent 协助配对

建议让能在本机运行 ADB 的 Agent 检查车机型号和管理员权限，协助备份及部署，启动短时配对广播并读取车机端六位码。配对完成后，让它分段检查蓝牙握手、Wi-Fi 接续、投屏和音频。配对密钥、手机蓝牙地址和原始日志留在本机或车机上。

可交给 Agent 的任务描述：

> 用本机 ADB 检查这台车机是否为 GKUI 1.2 SS-11（g0009h / mt6735 / Android 5.1）。核对现有安装并备份配置，用已准备好的签名 APK 和本仓库蓝牙桥协助部署。部署后临时广播 DiPlay Wireless，读取并把车机端的六位配对码发给我，由我在 iPhone 上核对确认。最后检查蓝牙握手、原厂热点上的 Wi-Fi 连接、出画和音频分别是否通过，并在测试结束后确认原车蓝牙服务已恢复。

## 许可

DiPlay 派生部分沿用 [GPL-3.0](LICENSE)，上游组件的许可和版权见 [上游声明](UPSTREAM-NOTICES.md)。蓝牙桥构建时使用的 BTstack 适用其 [独立许可](ss11-adaptation/native/BTstack-LICENSE.txt)，其中包含个人、非商业用途限制。
