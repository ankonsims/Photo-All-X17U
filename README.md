# Photo All X17U · 小米 17 Ultra 全焦段 RAW 胶片相机

![小米 17 Ultra 用 X17U 在 46 mm 拍的楼群](docs/x17u/banner.jpg)

<sub>17 Ultra + X17U，46 mm，Kodak Vision3 500T 印放到 Kodak 2383，App 直出的 JPEG 横向裁切。</sub>

[Photo All](https://github.com/YZH2006517/Photo-All-Android) 是一款开源胶片相机：按下快门后，RAW 交给手机 GPU 上的光谱胶片引擎冲洗，先曝光到胶片，再印放到相纸。X17U 是它针对小米 17 Ultra 的改造分支，目标只有一个：让第三方 App 也能用上这台手机每一颗镜头的最高规格 RAW。

原版在小米上只有主摄 1x 能拍 RAW，其余焦段退回 JPEG；长焦的光学变焦被锁在 3.4x，主摄 2x 只能把 1250 万像素的图裁一半再放大。X17U 把 14 到 100 mm 六个焦段都接到了 RAW，每张成片统一 1250 万像素；机身上的变焦环也接进来了，转一格换一个焦段。

> 只适配小米 17 Ultra（徕卡版 2512BPNDAC / nezha，HyperOS 4.0，Android 17 实测）。与原版 Photo All 包名不同，可以同时安装。

![46 mm：普通方式（左）与 X17U（右），下排是黄框处放大](docs/x17u/46mm-compare.jpg)

<sub>46 mm，同一位置先后拍的两张（X17U 先拍，相隔几秒，手持），都用 Vision3 500T + 2383 冲洗。左：第三方 App 常规做法，1250 万像素 RAW 裁中间再放大；右：X17U，5000 万像素全尺寸 RAW 裁中间。下排放大处，左边塔尖的竖线糊成彩色纹，右边竖线是分开的。两张构图有轻微错位、色调略有不同，来自先后两次手持拍摄，不是两种方式本身的差别。</sub>

## 每个焦段拿到的是什么

| 焦段 | 镜头与相机编号 | RAW | 第三方 App 通常只能拿到 |
|---|---|---|---|
| 14 mm | 超广（物理 3，经隐藏相机 5） | 12.5 MP RAW | 超广 RAW 或 JPEG |
| 23 mm | 主摄（直开相机 2） | 12.5 MP，**14 bit 双增益**（传感器模式 4） | 10 bit |
| 35 mm | 主摄 | 5000 万像素全尺寸 RAW 裁切，冲洗后缩到 12.5 MP | 12.5 MP 裁切放大 |
| 46 mm | 主摄 | 5000 万像素 RAW 中间 1/4，原生 12.5 MP | 12.5 MP 裁一半放大 |
| 75–100 mm | 长焦（物理 4，经**隐藏相机 5**） | **真光学变焦** 3.40–4.30x，亮处 14 bit | 光学停在 3.40x，再往上是数码裁切 |
| 200 mm | 长焦（直开相机 4，镜组停在 4.30x） | 5000 万像素 RAW 中间 1/4，原生 12.5 MP | 12.5 MP 裁一半放大 |
| 前置 | 相机 1 | 12.5 MP RAW；放大 1.3 倍以上改用 5000 万像素 RAW 裁切 | 视 App 而定 |

几个关键发现（详见 [技术笔记](docs/x17u/NOTES.md)）：

- **隐藏的 5 号相机**：小米自家相机拍照用的是它，而不是第三方默认打开的 0 号。在普通模式下打开 5 号，长焦镜组会真的移动到 4.3x，RAW 是全幅的真实光学画面。
- **5000 万像素 RAW**：直开主摄 2 号，RAW 读取器带上特定 usage 和流用途，再在拍照请求里打开 remosaic，就能拿到 8192×6144 的全尺寸 RAW。做法来自 [utalpt/rawr](https://github.com/utalpt/rawr) 的 17 Ultra 分支（上游 [adityawarmanfw/rawr](https://github.com/adityawarmanfw/rawr)），在国行系统上可用。
- **14 bit**：主摄四合一有两档 14 bit 双增益传感器模式，快门那一帧切过去；长焦在亮处会交出打包的 RAW14，App 自己解包。5000 万像素全尺寸硬件上限是 10 bit，小米原相机的 RAW 也一样。
- HyperOS 的 DngCreator 只接受像素阵列尺寸、写的是分块格式，X17U 自己重建 DNG 的 IFD，并按镜组实际位置改写焦距和光圈。

## 变焦环

徕卡版机身上的变焦环在 X17U 里可以直接用，在「参数 → 相机 → 控制环」里选一种功能：

| 功能 | 转一格的效果 |
|---|---|
| 切换焦段（默认） | 14 → 23 → 35 → 46 → 75 → 100 → 200 mm，跨镜头自动换相机 |
| 曝光补偿 | 1/3 档 |
| 连续变焦 | 不分格，跟着转动变焦，经过整焦段时振动提示 |
| 切换预设、手动对焦、快门速度、ISO、白平衡 | 每格一步 |

前两种每格默认转 15°，可调 6–40°。系统几乎不把这个环的转动事件发给第三方 App，X17U 直接读环下面的光学位移传感器（`xiaomi.sensor.optical_tracking`，不需要权限），细节见 [技术笔记](docs/x17u/NOTES.md#变焦环)。

![同一地点相隔 15 秒：上 23 mm，下 100 mm](docs/x17u/ring-23-100.jpg)

<sub>同一地点，相隔 15 秒：上 23 mm，下 100 mm，白框是 100 mm 的大致取景。两张都裁成了横幅。</sub>

## 摄影手柄

插上 17 Ultra 带拨轮的手柄，允许一次 USB 权限即可：半按对焦，全按拍照；拨轮默认调曝光，变焦杆默认切焦段（按住连续变焦），录像键默认切换拨轮的功能。每个控件做什么都能在「参数 → 相机 → 摄影手柄」里改。X17U 在前台时直接读手柄，切到别的 App 就还给系统。

## 拍摄上的改动

- **焦段**：14 / 23 / 35 / 46 / 75 / 100 / 200 mm 一排按钮，跨镜头自动切换相机。
- **横竖屏**：跟随手机方向自动切换，可在设置里关掉。
- **预设**：22 套胶卷各配好推荐相纸（Vision3 配 2383，Ektar 配 Endura Premier，黑白配 2302……）；取景框左右滑动切换预设，可拖动排序、隐藏、编辑。选胶卷时自动带上它的推荐相纸，双击胶卷恢复默认。

## 下载

| 版本 | 下载 |
|---|---|
| 0.3.2-x17u | [下载 APK](https://github.com/ankonsims/Photo-All-X17U/releases/download/v0.3.2-x17u/PhotoAll-X17U-0.3.2-x17u-debug.apk)（历史版本见 [Releases](../../releases)） |

debug 签名，和原版 Photo All 包名不同，两个可以同时装。需要允许安装未知来源应用。

## 已知局限

- 三颗镜头之间的颜色还没统一：室内暖光下长焦比主摄偏冷、红色饱和度低。做过一版按两种光源插值的白点修正，换场景验证没有站住，默认关闭；要等用色卡重新标定。
- 200 mm 目前只用一张 RAW 冲洗，暗处噪点较多；多帧合成还没做。
- 摄影手柄只在带拨轮的 P1G 上试过，蓝牙轻薄版没有试过。
- 传感器内 2x（小米相机 2x 那条路径）第三方取不出 RAW，改用 5000 万像素裁切，像素数等价。
- HDR 连拍仍是普通 10 bit 模式；超广没有 14 bit；长焦只用到 5000 万像素，2 亿像素 RAW 未做。

## 从源码构建

和原版相同，见 [原版 README](docs/README-upstream.md#从源码构建)。需要 Android SDK 36、NDK 28.2.13676358、CMake 3.31.6、JDK 17：

```bash
cd android
./gradlew assembleDebug
```

## 与原项目的关系

本仓库 fork 自 [YZH2006517/Photo-All-Android](https://github.com/YZH2006517/Photo-All-Android)，在 `x17u-camera` 分支上改动拍摄部分（`camera/X17u.kt` 及相关文件），胶片引擎、相册、暗房与原版一致。原版的完整说明见 [docs/README-upstream.md](docs/README-upstream.md)。

胶片模拟来自 [spektrafilm](https://github.com/andreavolpato/spektrafilm)，经 [vkdt](https://github.com/hanatos/vkdt) 的 filmsim 模块移植到手机。

## 许可证

**Photo All by [YZH2006517](https://github.com/YZH2006517)**，CC BY-NC 4.0。X17U 的改动沿用同一许可：可自由使用、修改和分享，须署名，不得商用。第三方组件各自的许可证见 [LICENSE](LICENSE)。
