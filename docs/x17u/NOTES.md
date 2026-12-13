# X17U 技术笔记：第三方 App 怎样用上小米 17 Ultra 的相机

机型 2512BPNDAC（nezha，SM8850），HyperOS OS4.0.7.0，Android 17，2026 年 12 月实测。所有结论来自 `dumpsys media.camera`、逐帧请求记录和实拍 RAW，换系统版本可能变化。

## 相机编号

| 编号 | 是什么 | 第三方能否打开 | 要点 |
|---|---|---|---|
| 0 | 后置组合相机（物理 3 / 2 / 4），第三方默认 | 能 | 长焦光学变焦锁在 3.40x |
| 1 | 前置（3.1 mm，f/2.2），5000 万像素四合一 | 能 | RAW 4096×3072（10 bit）；全尺寸 8192×6144 同样能拿（做法同主摄，`current_mode` 0、remosaic 1）；没有 14 bit 模式 |
| 2 | 主摄 23 mm（8.71 mm，f/1.67），5000 万像素四合一 | 能 | 单独打开可拿 8192×6144 全尺寸 RAW（见下） |
| 3 | 超广 14 mm（2.13 mm，f/2.2） | 能 | — |
| 4 | 长焦 75–100 mm（2 亿像素，RAW 4080×3072） | 能 | 单独打开时光学变焦默认锁在 3.40x，用小米的调试键可以推到 4.30x（见下） |
| **5** | 隐藏后置组合相机（物理 3 / 2 / 4），小米相机拍照模式用的就是它 | 能 | 普通会话下长焦**真光学变焦 3.40–4.30x**，RAW 全幅真实 |
| 6 | 隐藏后置组合相机 | 能 | 未测 |
| 7 / 8 | 高像素与后处理相机（SYSTEM_CAMERA） | 不能 | 需要系统权限 |

注意：长焦的 `LENS_FOCAL_LENGTH` 始终报 19.9 mm、f/2.39，不随镜组移动。判断实际倍率要看厂商结果键 `com.xiaomi.optical.zoom.opticalZoomCurrentRatio`，或者直接比对图像。X17U 写 DNG 时按 `focal = 19.9 × r / 3.40` 改写焦距，光圈从 f/2.39 线性插到 f/2.96。

## 会话模式

`SessionConfiguration` 的 sessionType 会原样传给 HAL 作为工作模式。小米相机用厂商模式（0x8001 拍照、0x9004 高像素、0x9007 手动高像素、0x9008 专业），第三方默认 0。厂商模式能驱动光学变焦，但标准 RAW 流出来是空图，所以 X17U 全部用模式 0，靠打开 5 号相机拿光学变焦。

## 5000 万像素 RAW（主摄 35 / 46 mm）

直接打开相机 2，并且：

- RAW 读取器：`RAW_SENSOR` 8192×6144，usage `0x100003`（带上 RENDERSCRIPT 位可以绕过 cameraserver 的尺寸检查），流用途 `0x80103`；
- 会话里同时放一个 640×480 的 YUV 流；
- 只在拍照请求上设置 `org.codeaurora.qcamera3.sensor_meta_data.current_mode = 0` 和 `xiaomi.remosaic.enabled = 1`。

在 5 号组合相机的会话里这样配置会报错 4，只能单开 2 号。做法来自 [utalpt/rawr](https://github.com/utalpt/rawr) 的 17 Ultra 分支。全尺寸模式（传感器模式 0、9）硬件只有 10 bit，小米原相机的 5000 万像素 RAW 也是 10 bit。

## 200 mm：长焦的 5000 万像素 RAW

直接打开相机 4，普通会话（模式 0）：

- 每个请求都带 `xiaomi.zoomRatio.debug.zoomRatioDebugEnable = 1`（int32）和 `xiaomi.zoomRatio.debug.setZoomRatioCode = 4.3`（float），镜组就停在 4.30x（`opticalZoomCurrentRatio` 读回 4.30）。不带这两个键会停在 3.40x；
- 全尺寸输出 `RAW_SENSOR` 8160×6144，usage `0x100003`，流用途 `0x80103`，会话里有 640×480 YUV；
- 只在拍照请求上设 `current_mode = 1`，不需要 remosaic 键，交回来的就是 Bayer。

取中间 1/4（4080×3072）就是 8.6 倍，约 200 mm，一个 RAW 像素对应传感器上一个像素。相机 4 的 `CONTROL_ZOOM_RATIO` 以 3.2x 为 1，取景时要除以 3.2。做法来自 rawr 的 17 Ultra 分支；那边还有 16320×12288 的 2 亿像素输出（会话模式 0x9004），相当于再裁一倍，X17U 没有做。

全尺寸模式的 ISO 到顶比四合一早：主摄 3188、长焦 1280、前置 398。测光要的 ISO 超过它的两倍时，X17U 改拍四合一 RAW 再裁，暗处噪声更小。

## 14 bit

传感器模式表一共 43 项，`current_mode` 就是这张表的下标。主摄四合一的模式 4、5 是 14 bit 双增益（DCG），X17U 在 23 mm 拍照那一帧设 `current_mode = 4`、`remosaic = 0`。长焦在亮处会交出 MIPI 打包的 RAW14（行宽 7168），放在 RAW16 缓冲区里。X17U 按行宽识别 10 / 12 / 14 bit，自己解包，再改写 DNG 的 BlackLevel 和 WhiteLevel。

## DNG

HyperOS 的 `DngCreator` 只接受像素阵列尺寸，写出来的是分块（tile）压缩格式。裁切后的 RAW 尺寸对不上，X17U 的处理是：先让 DngCreator 写一份同尺寸的全零图，取出它的标签，再把真实数据不压缩地追加在后面，重建一个单条带的 IFD0，并改写尺寸相关的标签。

**暗角补偿表要跟着裁切。** DngCreator 写进去的 GainMap 是整块传感器的，主摄四角有 5 倍增益；35、46 mm 取的是中间，原样带上就会把裁切后的四角提亮好几倍（0.3.2 及以前的版本有这个问题，蓝天四角会发白）。0.3.3 起按裁切范围对这张表重新取样。请求里把 `STATISTICS_LENS_SHADING_MAP_MODE` 设成 OFF 没有用，HAL 照样给。

## 变焦环

机身变焦环对应的输入设备 `focus_ring_bridge`（rotary encoder）对第三方 App 几乎不发事件。真正的数据源是光学位移传感器（Maxic mt350x，类型字符串 `xiaomi.sensor.optical_tracking`），普通 App 用 `SensorManager` 就能注册，不需要权限。

- `values[0]` 是单次转动的计数，停手后会归零。按它算，每次停顿都会被当成往回转，焦段跳回起点。
- `values[2]` 是连续位置，停顿后不归零，约 16 计数 / 度。X17U 用它的差值。
- `values[4]` 是 0–360° 的角度。

切换焦段和曝光补偿把转动累计成格，默认 15° 一格，反向转时清掉剩余的累计。焦段跨到另一个相机编号时，0.7 秒内多转的格数丢弃，等新相机打开。

## 摄影手柄（按系统代码写的，还没有用实物验证）

以下来自 HyperOS OS4.0.7.0 的系统文件，读代码得到：

- 手柄在系统里是普通输入设备，`/system_ext/usr/keylayout/` 下有厂商号 2717、产品号 5083 / 50b2 / 50b7 / 50f1 的键表：扫描码 212 → `CAMERA`（快门），528 → `FOCUS`（半按），418 / 419 → `ZOOM_IN` / `ZOOM_OUT`（变焦杆），232 → `MACRO_1`（录像键）。5074 是另一种键表。
- 键事件照常发给前台 App，只有 `MACRO_1` 例外：`PhoneWindowManagerStubImpl.skipInterceptMacroEvent` 只对 `com.android.camera` 放行，别的 App 收不到。
- 拨轮是滚动事件：小米相机在 `onGenericMotionEvent` 里读 `ACTION_SCROLL` 的 `AXIS_SCROLL`。
- 长按快门会被 `CameraKeyRule` 拿去启动小米相机（系统设置 `long_press_camera_key`），前台是小米相机时除外。
- 专业版手柄插 Type-C，手机当 USB 主机；轻薄版走蓝牙。

X17U 的处理在 `camera/Grip.kt`：快门拍照，半按在画面中央对焦并锁住、松开恢复，变焦杆短拨换焦段、按住连续变焦，拨轮默认调曝光（可改成换焦段、换预设）。收到的每个外接设备事件都记在 `Android/data/<包名>/files/grip-log.txt`，插着手柄没法用线调试时，事后读它。

## 调试广播

仅 debug 构建有效：`adb shell am broadcast -a org.photoall.film.x17u.DEBUG`，常用参数：

- `--ei lens <mm>`：按焦段按钮；
- `--es setk <key> --ef setv <v>`：改设置；
- `--ef ring <factor>`：模拟控制环转动一步；
- `--ei key <键值> --ei act <0 按下 / 1 松开 / 2 短按>`、`--ef dial <±1>`：模拟手柄的按键和拨轮；
- `--ef fd <屈光度>`（负数恢复自动）、`--ei hiso <ISO> --el hns <纳秒>`（ISO 0 恢复自动）：固定对焦和曝光；
- `--ez flip true`：切换前后镜头；
- `--ez keepdng true`：把每张 DNG 原样存到 `Android/data/org.photoall.film.x17u/files/`；
- `--ez lensmatch true`：打开实验性的长焦 / 超广白点对齐。

日志标签是 `X17U`。
