# Muse 记录器 (MuseRecorder)

**[English](README.en.md)** | 中文

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Release](https://img.shields.io/badge/release-v1.10.0-blue)](https://github.com/Shisi141414/MuseRecorder/releases)

> 独立社区作品，与 InterAxon Inc.（Muse 品牌方）无隶属关系；"Muse" 是 InterAxon Inc. 的商标。
> 作者：韩浩琦 (Han Haoqi)

Android 原生应用：连接 **Muse S (Gen 2 / Athena)** 及 Muse 2016 / Muse 2 / Muse S 一代头环，
实时查看脑电、电极接触质量与电量，以 **Mind Monitor 兼容 CSV** 记录数据并插入事件标注。
为长时间稳定采集设计：前台服务 + 唤醒锁 + 断线自动重连。

<p align="left">
  <img src="docs/images/zh-1.jpg" width="23%" alt="总览-光谱图">
  <img src="docs/images/zh-2.jpg" width="23%" alt="总览-原始波">
  <img src="docs/images/zh-3.jpg" width="23%" alt="总览-频谱">
  <img src="docs/images/zh-4.jpg" width="23%" alt="连接页">
</p>

## 功能

| 功能 | 说明 |
|---|---|
| 总览页 | 连接状态 + 信号(RSSI) + 电池图标 + 电极质量、连接/断开与「记录/停止」、三视图脑电、1–4 快捷标注，一屏无滚动 |
| 脑电三视图 | 原始波（四通道独立分框，共用同一量程）· 频谱（1–60 Hz dB）· 光谱图（瀑布热图，频率横轴 5 Hz 分度） |
| 电极质量 | 每通道 好/中/差 三级 + 佩戴检测（本地统计估计；固件不通过开放 GATT 提供 HSI） |
| 电量/遥测 | 电量百分比（图标分色 60–100 绿 / 20–59 琥珀 / 0–19 红）；旧款另有电压与温度 |
| 数据记录 | CSV：EEG(µV, 256 Hz)、加速度计/陀螺仪(52 Hz)、PPG/光学(64 Hz)、电量、HSI 列 |
| 事件标注 | 总览 4 键 + 记录页 9 键（可改名）+ 自定义文本；断线/恢复自动标记 |
| 当前事件 | 从事件列表里选一个作为当前事件：开始记录时自动计时，停止记录时随之结束（可写备注）；结束后保持选中，下次一键继续 |
| 稳定性 | 前台服务、唤醒锁、数据看门狗；断线后先确认头环是否还在线，5 分钟内快速重连，之后静候头环重新出现；可加入电池优化白名单，已加入时明确显示 |
| 文件管理 | 最近 15 条 + 全量浏览（搜索 + 今天/近7天/近30天筛选），分享/删除；「存储位置」一键打开手机文件管理器里的存放文件夹 |
| 连接日志 | 最新在前 20 条，四色分类（成功/状态/失败/信息）；自动保存到 `Download/MuseRecorder/connection-log.txt`，重启后保留 |
| 多语言 | 简体中文 / English，界面与日志同步切换 |

## 下载安装

从 [Releases](https://github.com/Shisi141414/MuseRecorder/releases) 下载最新 APK（`MuseRecorder-v1.10.0.apk`），
传到手机安装（允许未知来源）。系统要求 Android 8.0+。

## 断线与重连

- 头环与手机断开后，大约只会再等 5 分钟；等不到重连就会自己关机省电（社区经验值，非官方规格）。
- App 在断线后的 5 分钟内会快速重试（先确认头环是否还在线），之后改为静候：头环一开机就自动连回，直到你主动断开。
- 手机关闭蓝牙、App 在后台被系统结束，都不会丢掉重连：蓝牙恢复后自动继续；10 分钟内重新打开 App 会自动恢复连接。
- 连着但 5 秒没有数据时先试着唤醒头环一次，12 秒内仍没有数据就按断线处理、自动重连。
- 数据恢复后（重连成功，或唤醒后继续出数据），脑电的时间戳从恢复的时刻重新起算，CSV 里留下一段真实的空档；重连的情况会带 `BLE_Disconnected` / `BLE_Reconnected` 两个标记，方便对照。
- 每次断线都会记进「连接日志」：是谁断的、保持了多久、中断了多久、断开前的信号与电量，以及头环断开后是否还在线。
  日志保存在 `Download/MuseRecorder/connection-log.txt`，遇到问题可以把它发给开发者。
- 想让长时间的后台记录更稳，可以在设置页把 App 加入电池优化白名单；已加入时设置页会明确显示，也可以从这里退出。

## 当前事件

- 在总览页「当前事件」里选一个活动（事件可以改名、增删）。开始记录脑电时它自动开始计时；点「停止」结束记录时它一起结束，结束前可以写一句备注。
- 事件结束后仍然保持选中：下一次直接点「开始」，或者直接开始记录，不用回列表里重选。
- 记录过程中换事件，上一个自动结束，新的立刻开始。
- 每段事件的名称、开始/结束时间、时长和备注，记在同一次记录的事件表里（`MuseRecord_…_events.csv`，列为 `Event,Start,End,Duration,Note`）；脑电数据文件本身不受影响。
- 从通知栏点「停止记录」、或手动断开连接（会同时停止记录）时，事件直接结束，不弹备注框。

## CSV 格式（Mind Monitor 兼容）

```
TimeStamp,RAW_TP9,RAW_AF7,RAW_AF8,RAW_TP10,[RAW_AUX,][Accelerometer_X/Y/Z,][Gyro_X/Y/Z,]
[PPG1,PPG2,PPG3,][Optics_0..15,]Battery,HSI_TP9,HSI_AF7,HSI_AF8,HSI_TP10,Elements
```

- `TimeStamp`：`yyyy-MM-dd HH:mm:ss.SSS`（本地时区，RLS 在线去抖）
- `Elements` 列：手动标注、`RecordingStart/Stop`、`BLE_Disconnected/Reconnected`
- 差异：无设备端频段功率列；`HSI_*` 为本地估计（1=好 2=中 4=差）
- 存放位置：手机上的 `Download/MuseRecorder/`（Android 9 及更早版本在 `Android/data/<应用包名>/files/MuseRecorder/`）。记录页点「存储位置」可以直接打开这个文件夹；手机自带的文件管理器打不开时，会退而打开下载目录，或者显示完整路径供复制。

## 从源码构建

需要 JDK 17 与 Android SDK（platforms;android-35 + build-tools;35.0.0）：

```bash
./gradlew assembleRelease
```

签名：自行生成 keystore 并创建 `keystore.properties`（见 `app/build.gradle.kts`）；密钥不入库。

## 协议实现

双协议自动探测：Athena（Muse S Gen 2，`273e0013/14` 多路复用流，14-bit LSB-first EEG）与
Legacy（Muse 2016/2/S 一代，每通道特征，大端 12-bit）。详见 [docs/PROTOCOL.md](docs/PROTOCOL.md)。
逐位对齐 [muse-lsl](https://github.com/alexandrebarachant/muse-lsl)（MIT）与
[BrainFlow PR #779](https://github.com/brainflow-dev/brainflow/pull/779)（MIT）。

## 许可

代码以 [MIT](LICENSE) 发布，作者 韩浩琦 (Han Haoqi)。第三方致谢见 [NOTICE.md](NOTICE.md)。
