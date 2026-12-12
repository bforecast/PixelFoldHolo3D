# FoldGram 3D Automated Lint & Regression Rules (`holoLint`)

为了防止此前在折叠屏 3D 渲染、视角正对、阴影贴合与 OLED 亮色均衡中反复踩坑的问题在后续改动中回退，项目将核心工程不变量固化为 **10 条 Gradle 静态 Lint 规则**（[app/holo-lint.gradle.kts](app/holo-lint.gradle.kts)）、**5 项行为不变量回归测试**（[HoloInvariantsLintTest.kt](app/src/test/java/com/pixelfold/holo3d/lint/HoloInvariantsLintTest.kt)）与 **Android Lint 配置**（[app/lint.xml](app/lint.xml)）。

每次运行 `testDebugUnitTest` 或 `check` 时均会自动先执行 `holoLint`。

## 一键运行全部检查

```powershell
$env:ANDROID_HOME = "E:\androidSDK"
.\gradle.bat holoLint testDebugUnitTest lintDebug --no-daemon --console=plain
```

## 规则清单（`HOLO001`–`HOLO010`）

| 规则 ID | 曾反复出现的问题 | 自动化检查内容 |
| :--- | :--- | :--- |
| **`HOLO001`** | 纯数学/滤波文件引入运行时 `android.*` 或 `Log`，导致 JVM 单测 `Method not mocked` 失败 | 扫描 `OffAxisMath.kt`、`OneEuroFilter.kt`、`PredictiveEyeFilter.kt`，禁止除 `android.view.Surface` 常量外任何 `import android.*` 与 `Log.` 调用 |
| **`HOLO002`** | “正对”仅按折叠角度小幅剪切，或过倾超过上屏后仰角引发折痕视差反转 | 要求 `HoloRenderer` 使用 `OffAxisMath.computeAutoFacePitchDeg(...)`（受 `|autoPitch| <= hingeAngleDeg - 92°` 上屏安全角限幅）与刚性 X 轴旋转，禁用 `(renderHingeAngleDeg - 90f) * 0.72f` 与 `buildFloorLockedPitchMatrix(` |
| **`HOLO003`** | 开启刚性“正对”后双脚被抬高，导致脚底阴影向后左偏移脱节、接触阴影停在原地 | 要求 `PLANAR_SHADOW_VERT` 与 `PLANAR_SHADOW_SKINNED_VERT` 均包含 `uUseEyeGrounded` 与 `footGlass` 视线脚底重投影，且接触阴影使用 `projectPointToFloorFromEye(...)` |
| **`HOLO004`** | 渲染循环逐帧 CPU 扫顶点接地导致 `Dancing Penguin`、`Phoenix` 等动画掉帧卡顿 | 禁止 `HoloRenderer` 中出现 `computeDynamicGroundOffsetY` 或 `prim.positions` 遍历，要求 `GlbLoader` 使用加载期 `selectRobustFloorY(...)` |
| **`HOLO005`** | 渲染器与 `SharedPreferences` 默认值不一致或忘记递增版本号迁移，造成上/下屏亮度反复反转 | 强制校验 `HoloRenderer` 与 `MainActivity` 中 `KEY_ANGLE_MATCH`、`KEY_UPPER_LOWER_BIAS` 默认值一致且具备 `storedVer < PREFS_CAL_VERSION` 迁移 |
| **`HOLO006`** | 折痕上下双平面阴影重叠加深或缺少模板缓冲、背墙阴影丢失 | 校验 `MsaaConfigChooser` 申请 `EGL_STENCIL_SIZE`，`HoloRenderer` 启用 `GL_STENCIL_TEST` 并调用 `drawDynamicPlanarShadow(...)` |
| **`HOLO007`** | 折叠状态下外圆环延展到上屏、Model Library / Sketchfab 对话框跨折痕显示 | 校验 `allowUpperFloorDecor = renderHingeAngleDeg >= 168f` 且 `SketchfabDialogFragment` 使用 `Gravity.TOP` 与 `ARG_FOLD_RATIO` |
| **`HOLO008`** | 导航栏 inset 造成物理尺寸误算导致跨折痕竖线弯折；默认开启 `autoSpin` 干扰运动视差 | 校验 `onSurfaceChanged` 重算 `physicalWidthM`/`physicalHeightM`，且 `autoSpin` 默认值为 `false` |
| **`HOLO009`** | GLSL 阴影着色器与 Kotlin 绑定代码 Uniform 名称拼写不一致造成静默失效 | 自动解析 `bindCommonPlanarShadowUniforms` 全部 `u...` Uniform，并校验同时声明在静/动态阴影顶点或片元着色器中 |
| **`HOLO010`** | 头部追踪静止微抖 / 深度噪声耦合到 X/Y 及 Manifest 缺少可选相机 `<uses-feature>` 报错 | 校验渲染帧调用 `PredictiveEyeFilter.predict(...)`、`EyeTracker` 先滤 `pz` 再投影 X/Y（禁止 `nx * tanX * rawZ`），且 `AndroidManifest.xml` 声明 `android.hardware.camera` (`required="false"`) |
