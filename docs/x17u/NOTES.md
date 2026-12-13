# X17U 技术笔记：第三方 App 怎样用上小米 17 Ultra 的相机

机型 2512BPNDAC（nezha，SM8850），HyperOS OS4.0.7.0，Android 17，2026 年 12 月实测。所有结论来自 `dumpsys media.camera`、逐帧请求记录和实拍 RAW，换系统版本可能变化。

## 相机编号

| 编号 | 是什么 | 第三方能否打开 | 要点 |
|---|---|---|---|
| 0 | 后置组合相机（物理 3 / 2 / 4），第三方默认 | 能 | 长焦光学变焦锁在 3.40x |
| 1 | 前置 | 能 | — |
| 2 | 主摄 23 mm（8.71 mm，f/1.67），5000 万像素四合一 | 能 | 单独打开可拿 8192×6144 全尺寸 RAW（见下） |
| 3 | 超广 14 mm（2.13 mm，f/2.2） | 能 | — |
| 4 | 长焦 75–100 mm（2 亿像素，RAW 4080×3072） | 能 | 单独打开时光学变焦同样被锁 |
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

## 14 bit

传感器模式表一共 43 项，`current_mode` 就是这张表的下标。主摄四合一的模式 4、5 是 14 bit 双增益（DCG），X17U 在 23 mm 拍照那一帧设 `current_mode = 4`、`remosaic = 0`。长焦在亮处会交出 MIPI 打包的 RAW14（行宽 7168），放在 RAW16 缓冲区里。X17U 按行宽识别 10 / 12 / 14 bit，自己解包，再改写 DNG 的 BlackLevel 和 WhiteLevel。

## DNG

HyperOS 的 `DngCreator` 只接受像素阵列尺寸，写出来的是分块（tile）压缩格式。裁切后的 RAW 尺寸对不上，X17U 的处理是：先让 DngCreator 写一份同尺寸的全零图，取出它的标签，再把真实数据不压缩地追加在后面，重建一个单条带的 IFD0，并改写尺寸相关的标签。

## 变焦环

机身变焦环对应的输入设备 `focus_ring_bridge`（rotary encoder）对第三方 App 几乎不发事件。真正的数据源是光学位移传感器（Maxic mt350x，类型字符串 `xiaomi.sensor.optical_tracking`），普通 App 用 `SensorManager` 就能注册，不需要权限。

- `values[0]` 是单次转动的计数，停手后会归零。按它算，每次停顿都会被当成往回转，焦段跳回起点。
- `values[2]` 是连续位置，停顿后不归零，约 16 计数 / 度。X17U 用它的差值。
- `values[4]` 是 0–360° 的角度。

切换焦段和曝光补偿把转动累计成格，默认 15° 一格，反向转时清掉剩余的累计。焦段跨到另一个相机编号时，0.7 秒内多转的格数丢弃，等新相机打开。

## 调试广播

仅 debug 构建有效：`adb shell am broadcast -a org.photoall.film.x17u.DEBUG`，常用参数：

- `--ei lens <mm>`：按焦段按钮；
- `--es setk <key> --ef setv <v>`：改设置；
- `--ef ring <factor>`：模拟控制环转动一步；
- `--ez keepdng true`：把每张 DNG 原样存到 `Android/data/org.photoall.film.x17u/files/`；
- `--ez lensmatch true`：打开实验性的长焦 / 超广白点对齐。

日志标签是 `X17U`。
