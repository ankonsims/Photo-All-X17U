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

全尺寸模式的 ISO 到顶比四合一早：主摄 3188、长焦 1280（基准 20 乘 64 倍模拟增益）、前置 398。要得更高时 HAL 照样接受，但结果里报告 ISO 1280，差额写进 `CONTROL_POST_RAW_SENSITIVITY_BOOST`，RAW 本身就暗那么多（2026-12-15 实测三组欠 0.7–2.6 档；引擎按画面定亮度，成片不变暗，只是数字放大）。X17U 超过一定 ISO 就改拍四合一 RAW 再裁：主摄 6400、前置 800、长焦 2560。按下快门时会提示「光线较暗，改用大像素拍」。

**拍完要把传感器切回取景模式。** 全尺寸照片拍完，传感器会停在全尺寸模式，取景也在这个模式下跑：长焦的自动对焦读数不准，实测把 0.22 屈光度的目标对到 0.36，还报告已对焦，从第二张起全部失焦。X17U 记下拍照前取景用的 `current_mode`，拍完在连续请求上要求它，直到结果里读回为止（约 0.3 秒）。拍全尺寸那一帧时把镜头固定在取景对好的位置。

**200 mm 的噪声参数，以及还没有的多帧合成。** 长焦的小像素面积只有四合一的 1/4，同一 ISO 下噪声方差是四倍（两张静止画面实测绿色 4.13 倍），而结果里的 NoiseProfile 仍是四合一的，X17U 把它乘 4.1，引擎的单张降噪才够力。200 mm 只拍一张：上游在 0.3.0 把 HDR+ 合成整段删了（移植自 hdr-plus-swift，GPL-3.0，和 CC BY-NC 不相容），`film_engine.cpp` 里留有注释。要合成得自己重写。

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

## 摄影手柄

17 Ultra 带拨轮的手柄（P1G，2717:50ed）实测，HyperOS OS4.0.7.0：

- 作为输入设备，它有两个节点：`Xiaomi P1G`（按键）和 `Xiaomi P1G Mouse`（拨轮）。键表 `Vendor_2717_Product_50ed.kl`：半按 528 → `FOCUS`，快门 212 → `CAMERA`，变焦杆 418 / 419 → `ZOOM_IN` / `ZOOM_OUT`，录像键 232 → `MACRO_1`。
- 普通 App 能收到半按、快门、变焦杆。录像键被 `PhoneWindowManagerStubImpl.skipInterceptMacroEvent` 挡下，只给 `com.android.camera`。
- 拨轮是 `AXIS_SCROLL`，`libmiinputflinger.so` 的 `changeMotionEventPolicyFlagsForPhotoHandleLocked` 对照前台包名，不在名单里就丢掉；名单写死为小米相机和小米相册。别的 App 每格只收到一个没有方向的未知键（扫描码 240）。
- 长按快门会被 `CameraKeyRule` 拿去启动小米相机（系统设置 `long_press_camera_key`，进入的模式取 `camera_grip_launch_camera_mode`）。它不看设备编号。
- 小米相机能拿到录像键，靠的是「手柄设备编号」：`MiInputPhotoHandleManager` 收到受保护广播 `miui.intent.action.ACTION_HANDLE_STATE_CHANGED`（插上、拔下各一次）时，按 vid/pid 找一次输入设备编号，交给 `PhoneWindowManagerStubImpl.mPhotoHandleEventDeviceIds`，`skipInterceptMacroEvent` 只放行来自这个编号、前台是小米相机的录像键。之后不再更新。

所以 X17U 用 Android 的 `UsbManager` 直接读它（`camera/UsbGrip.kt`）：它只有一个 HID 接口，不是 boot 设备，系统允许第三方申请权限后打开。插上时请求一次权限，占用接口后按报告描述符解析：

| 用途 | HID usage |
|---|---|
| 半按 / 快门 | 0x0090:0x20 / 0x0090:0x21（Camera Control 页，16 位值，非零为按下） |
| 变焦杆 | 0x000C:0x22D / 0x22E |
| 录像键 | 0x000C:0x289 |
| 拨轮 | 0x0001:0x38，相对值，每格 ±1 |

离开相机界面就释放接口，内核驱动会重新接管。**副作用**：接管时输入设备被移除，交还后重新识别会换编号（2026-12-15：83 → 84），小米相机的录像键随之失灵，半按、快门、变焦杆、拨轮正常（同日实测：X17U 交还后的设备 88 按录像键小米相机收不到，重插后的设备 89、90 都收到）；那条广播只有系统能发，App 侧补不了，重插手柄恢复。第三方直读 USB 要用户授权，`requestPermission` 的授权拔掉即失效，所以每次插上都会问；在清单里声明 `USB_DEVICE_ATTACHED` 和设备过滤后，系统框会有「默认使用」，可以只问一次（未做）。拨轮、变焦杆、镜头环可以各选一种功能：曝光补偿、切换焦段、切换预设、连续变焦、手动对焦、快门速度、ISO、白平衡；录像键可以用来切换它们的功能。所有事件记在 `Android/data/<包名>/files/grip-log.txt`。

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
