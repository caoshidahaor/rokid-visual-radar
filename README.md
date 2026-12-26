# Rokid Visual Radar（视觉雷达）

面向 Rokid Glasses 2 的单目视觉辅助雷达，包名 `com.zrd.radar`。应用用 EfficientDet-Lite 检测画面中的行人和车辆，结合相机高度、视场角、地平线与 IMU 俯仰估计目标距离和方位，再画到眼镜的扇形 HUD 上。

> 状态：真机实验项目。测距依赖先验参数与场景假设，不是激光雷达，不能用于安全关键或生命攸关场景。

## 界面截图

| 运行中的雷达 HUD | HUD 功能示意：融合测距与俯仰补偿 |
|---|---|
| ![真机 HUD：扇形雷达、目标点、滚动日志与运行监控](docs/screenshots/radar-runtime.jpg) | ![HUD 功能示意：扇形雷达、目标点、地平线与俯仰信息](docs/screenshots/radar-fusion-demo.png) |

左图是项目内保存的运行 HUD 帧（480×380）：显示检测/录制状态、目标点、距离刻度、滚动日志与运行监控。右图是项目内演示脚本生成的 1920×1080 功能示意，用来说明融合测距与 IMU 俯仰补偿，不代表当前版本的实际渲染效果。

## 功能

- Camera2 取景 + TensorFlow Lite EfficientDet-Lite INT8 目标检测（GPU delegate，CPU 作为回退路径）。
- 从检测框解码、NMS、目标跟踪到方位/距离估计，并在扇形 HUD 上绘制目标、距离刻度、相机小窗与滚动日志。
- 显示帧率、推理耗时、温度和内存等运行状态。
- 支持把检测状态记录为 CSV，并把相机画面异步录制为 MP4。
- 接入加速度计与陀螺仪，使用互补滤波估计俯仰，动态调整地平线位置。
- `bench/` 提供检测/标定基准应用，用于在设备上单独验证 TFLite、GPU delegate 和相机校准。

## 仓库内容

```text
.
├─ app/                               # 主应用
│  ├─ AndroidManifest.xml
│  ├─ build.ps1
│  ├─ res/
│  └─ src/com/zrd/radar/
│     ├─ RadarActivity.java / Detector.java / Imu.java
│     ├─ Cam.java / Yuv.java
│     └─ VidEnc.java / VideoRecorder.java
└─ bench/                             # 检测与标定基准
   ├─ AndroidManifest.xml
   ├─ build.ps1
   ├─ res/
   └─ src/com/zrd/radarbench/
```

仓库只包含应用源码、资源与构建脚本。以下内容**没有提交**：

- 预编译 APK 与调试签名密钥；
- 测试视频、从路口视频抽取的帧、课堂/街景截图及个人录制；
- 第三方 TFLite/Task Vision/GPU delegate 二进制库；
- 第三方模型权重。

## 外部依赖

构建前需要在仓库根目录准备以下文件（路径可在脚本中用环境变量覆盖）：

```text
models/
├─ effdet_lite0_int8.tflite
└─ effdet_lite2_int8.tflite          # 主应用当前默认使用的模型

vendor/
├─ tflite/classes.jar + jni/arm64-v8a/libtensorflowlite_jni.so
├─ gpu216/classes.jar + jni/arm64-v8a/libtensorflowlite_gpu_jni.so
├─ gpuplugin/classes.jar + jni/arm64-v8a/libgpu_delegate_plugin.so
├─ api216/classes.jar
└─ gpuapi216/classes.jar
```

`bench/build.ps1` 还需要原厂 SDK 中的 `taskvision`、`taskbase`、`supportapi`、`odml` 及其 JNI 库，具体文件名以脚本里的检查清单为准。请从你合法获得的 Android TFLite / Task Vision SDK 或设备依赖中准备这些文件，并遵守其上游许可证（通常为 Apache-2.0）。可用环境变量 `TFLITE_VENDOR`、`MODELS_DIR` 指向它们所在目录。

模型需与 `Detector.java` 的输入尺寸、输出张量布局和标签约定匹配。仓库不提供模型下载地址或权重；原项目使用的模型属于第三方资产，需自行取得并确认许可证。

## 构建

要求 Windows PowerShell、JDK 17、Android SDK（平台 + build-tools）。根目录先准备好上面的 `vendor/` 和 `models/`。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\app\build.ps1
# 输出：app\视觉雷达.apk

powershell -NoProfile -ExecutionPolicy Bypass -File .\bench\build.ps1
# 输出：bench\雷达基准.apk
```

脚本自动探测 SDK/JDK，也支持 `ANDROID_HOME`、`JAVA_HOME`。签名可用 `ANDROID_KEYSTORE`、`ANDROID_KEYSTORE_PASS`、`ANDROID_KEY_ALIAS`（及可选 `ANDROID_KEY_PASS`）；未配置时仅在 `build\debug.keystore` 生成调试密钥。

## 安装与操作

```powershell
adb install -r .\app\视觉雷达.apk
adb shell pm grant com.zrd.radar android.permission.CAMERA
adb shell pm grant com.zrd.radar android.permission.READ_EXTERNAL_STORAGE
adb shell pm grant com.zrd.radar android.permission.WRITE_EXTERNAL_STORAGE
```

触摸板操作（标准 Android 键码）：

| 手势 | 键码 | 作用 |
|---|---|---|
| 单击 | ENTER / DPAD_CENTER | 开启/关闭目标检测 |
| 后滑 | DPAD_LEFT | 开启/关闭录制（录制时自动开启检测） |
| 前滑 | DPAD_RIGHT | 显示/隐藏相机小窗叠加 |
| 返回 | BACK | 返回/退出 |

运行数据目录为 `/sdcard/RadarBench/`（`out/` 状态 CSV、`rec/` 相机录像等），首次运行前请确保存储权限已授予并可创建目录。

## 标定与限制

- 检测、测距和 HUD 代码中的相机高度、视场角、地平线、量程等常量是特定机型的经验值；换设备或换安装角度后需要重新标定。
- 原开发的测试视频是低头骑行视角，代码中仍保留与测试序列相关的兼容分支；实际使用时应按相机姿态调整/依赖 IMU。
- 行人/车辆距离是单目估计，受目标姿态、遮挡、镜头倾斜和画面清晰度影响，误差可能很大。
- 历史原型在 RG-glasses2 上取得约 7–8 fps 的检测帧率（不录制时）；这是特定软硬件版本下的记录，不是性能承诺。
- 相机录制帧率受设备编码链路限制，导出的 `cam-*.mp4` 不保证为 30fps；HUD 可视化和原始相机视频是两条链路。
- 本项目不包含把 CSV 与相机录像合成为演示视频的离线脚本、示例视频或测试帧。

## 许可与第三方

本项目自行编写的源码采用 [MIT License](LICENSE)。TensorFlow、TensorFlow Lite、EfficientDet、Rokid、Qualcomm 等名称、SDK、模型与二进制归各自权利人所有，适用其各自许可证；本仓库不重新分发这些第三方组件。
