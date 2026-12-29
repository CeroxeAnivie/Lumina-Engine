<img src="src/main/resources/assets/luminaengine/icon.png" alt="" align="right" width="104">

# Lumina Engine

> 面向 Minecraft Java 版的 Fabric 客户端模组，提供硬件光追光照、阴影、反射、玻璃和水的透射，以及游戏内摄影设置。

![Platform](https://img.shields.io/badge/Platform-Windows%20x64-555?style=flat-square) ![GPU](https://img.shields.io/badge/GPU-NVIDIA%20RTX-76B900?style=flat-square&logo=nvidia&logoColor=white) ![Graphics](https://img.shields.io/badge/Graphics-D3D12%20%2F%20DXR-555?style=flat-square) ![Loader](https://img.shields.io/badge/Loader-Fabric-555?style=flat-square)

[安装](#安装与使用) · [构建](#从源码构建) · [验证](#验证改动) · [渲染设置](docs/render-settings.md) · [材质扩展](docs/optical-resource-pack-profiles.md) · [RTRendererAPI](https://github.com/CeroxeAnivie/RTRendererAPI)

## 安装与使用

此分支的模组版本为 **0.1.0**，适用于 **Minecraft 26.2**。需要 Windows x64、NVIDIA RTX 显卡、Java 25 或更高版本，以及 Fabric Loader 0.18.4 或更高版本、适用于 26.2 的 Fabric API 0.152.1+26.2 或更高版本。

1. 将玩家包放入 Fabric 实例的 `mods` 目录。升级时替换旧版 JAR，不要同时安装 Iris 或 Indium。
2. 使用 Minecraft 的 OpenGL 后端进入世界。按 **H** 显示或隐藏状态 HUD；看到「接管成功」表示原生世界帧已交付。帧生成是否实际生效也以 HUD 为准。
3. 从「选项 → 视频设置」调整画面，或在世界内输入 `/luminaengine`（简写 `/le`）查看设置。例如，输入 `/le shadowScale 2` 把阴影采样倍率设为 2。

## 一帧如何交付

Lumina Engine 不替换 Minecraft 的窗口。Minecraft 负责世界状态和宿主呈现；光追接管时，模组通过 [RTRendererAPI](https://github.com/CeroxeAnivie/RTRendererAPI) 的 RTXPT 适配层在 D3D12 / DXR 上渲染世界，并把当帧的颜色和深度交给 OpenGL。游戏和光追后端必须运行在同一块 NVIDIA RTX 显卡上，以便直接共享 GPU 资源。

| 阶段 | 这一步做什么 | 从这里读起 |
| --- | --- | --- |
| 准备场景 | 从游戏取得当帧的区块与实体几何、相机、材质和光源，准备原生世界帧。 | [TerrainBridge](src/main/java/top/ceroxe/luminaengine/bridge/TerrainBridge.java)、[TerrainRenderer](src/main/java/top/ceroxe/luminaengine/renderer/TerrainRenderer.java) |
| 渲染世界 | 原生会话提交世界帧，在 D3D12 上处理可见性、光照与世界材质，输出颜色和深度。 | [NativeLightingDriver](src/main/java/top/ceroxe/luminaengine/renderer/NativeLightingDriver.java) |
| 交接与呈现 | OpenGL 通过共享纹理和 GPU fence 接收已完成的颜色和深度，与 Minecraft 的天空背景合成，随后继续宿主后处理和界面绘制。原生帧未就绪或不兼容时，保留原版世界绘制。 | [WorldFrameHandoff](src/main/java/top/ceroxe/luminaengine/bridge/WorldFrameHandoff.java) |
| 帧生成 | 可选。交付桥把合成结果交给 Streamline 插帧；不可用时退回 Minecraft 自己的呈现。 | [FrameDeliveryProbe.cpp](tools/FrameDeliveryProbe.cpp) |

## 从源码构建

构建在 Windows x64 上进行，使用仓库自带的 Gradle Wrapper。需要 JDK 25、Python，以及 Visual Studio 的 C++ x64 生成工具和 Windows SDK。

1. **准备渲染模块。** 依赖 `top.ceroxe.rt` 下的 `renderer-api` 和 `renderer-rtxpt-adapter`，版本写在 [build.gradle](build.gradle) 的 `rendererVersion` 里。Gradle 先查 Maven Local，再查 Maven Central。需要本地联调，或者中央仓库还没有同版本制品时，按 [RTRendererAPI 的本地构建说明](https://github.com/CeroxeAnivie/RTRendererAPI#local-build) 先把两个模块发布到 Maven Local。
2. **准备 Streamline SDK。** 把环境变量 `STREAMLINE_SDK_ROOT` 指向 SDK 根目录，目录下要有 `include/sl_version.h` 和 `license.txt`。SDK 的版本必须和渲染器附带的 Streamline 运行库一致，编译桥接时会核对，对不上直接报错。只构建一次时，可以用 `-PframeGenerationSdkRoot=<目录>` 代替环境变量。
3. **构建玩家包。**

   ```console
   .\gradlew.bat --no-daemon build
   ```

   玩家包为 `build/libs/lumina-engine-fabric-26.2-v0.1.0.jar`。包内嵌入了两个渲染模块、预编译着色器、帧生成桥和 Streamline 运行库，玩家不需要另外安装 SDK 或渲染器 JAR。

## 验证改动

| 目标 | 命令或入口 | 说明 |
| --- | --- | --- |
| Java 单测 | `.\gradlew.bat --no-daemon test` | 只跑 CPU 上的逻辑，不涉及 GPU。 |
| 检查玩家包 | `.\gradlew.bat --no-daemon verifyPlayerArchive` | 核对图标、嵌入模块和 Fabric 登记，并确认包里没有开发文件。`build` 已包含这一步。 |
| 本机联调 | `.\gradlew.bat --no-daemon runClient` | 默认以 OpenGL 和基础帧启动，加 `-PframeGeneration=true` 才请求帧生成。进入世界后按 **H** 查看接管状态。 |
| GPU 验收与采样 | [验收套件](docs/acceptance-suites.md) | 脚本会准备并启动一个独立客户端，覆盖画面检查和性能采样。 |

**成品复核。** 按上面的[安装步骤](#安装与使用)在独立的 Fabric 实例中检查玩家包，不用开发客户端代替成品验证。

## 开发参考

- [游戏内渲染设置与摄影](docs/render-settings.md)：视频设置里的选项、`/luminaengine`、`/le` 命令和拍照参数。
- [LabPBR 资源包](docs/lab-pbr.md)：法线、高度、材质参数、发光与动画的贴图约定。
- [透光材质资源包](docs/optical-resource-pack-profiles.md)：资源包如何声明玻璃、冰和水的折射与吸收。
- [逐项关闭效果与阶段计时](docs/developer-debugging.md)：启动参数、采样倍率和各阶段的 CPU 耗时。
- [单 JAR 渲染验收范围](docs/renderer-parity.md)：只装这一个 JAR 时要对照的功能清单。

## 许可

本项目自有的客户端代码、着色器、资源和构建脚本适用[仓库中的客户端许可证](LICENSE)：可以正常游玩，可以在本地修改自用，整合包可以引用官方发布渠道，但不得自行分发，也不得用来开发同类替代品。RTRendererAPI、原生组件和第三方文件各自遵循它们的许可。
