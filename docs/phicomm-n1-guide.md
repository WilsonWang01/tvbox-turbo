# 斐讯 N1（Amlogic S905D）专项适配指南

斐讯 N1 是电视盒子折腾圈最常见的经典机型之一。与小米盒子 2（Android 4.4.2 / Cortex-A9）相比，N1 在网络、TLS、硬解能力和 Android API 差异上都有显著区别，因此不建议直接套用老盒子的保守参数。

## 1. 硬件与常见 ROM 基线

- **SoC**：Amlogic S905D（四核 Cortex-A53）
- **内存 / 存储**：2GB DDR3 / 8GB eMMC
- **网络**：千兆以太网口 + 双频 2.4G/5G Wi-Fi（建议优先插网线）
- **典型 Android TV 改机 ROM**：
  - **Android 7.1.2（API 25）**：常见 Webpad / YYF 等改机包，用户空间多为 **32 位 `armeabi-v7a`**。
  - **Android 9.0（API 28）**：第三方移植固件，`MediaCodecInfo` 映射更规范，用户空间通常仍建议兼容 `armeabi-v7a`。
- **硬解能力**：原生支持 H.264、HEVC（H.265）10-bit 4K@60fps、VP9 4K@60fps；**不支持 AV1 硬解**。

## 2. 内置 Profile 选择与关键差异

- API 23~26：自动选用 [`profiles/phicomm-n1-api25.json`](../profiles/phicomm-n1-api25.json)
- API 27~29：自动选用 [`profiles/phicomm-n1-api28.json`](../profiles/phicomm-n1-api28.json)

关键调优项说明：

1. **保持 HTTPS，关闭强制 HTTP 降级**（`preferHttpDowngrade: false`、`tls12Reliable: true`）
   - Android 4.4.2 上需要探测降级 HTTP 规避老旧 TLS 握手问题；N1（API 25/28）已具备可用 TLS 1.2，保持 HTTPS 可降低劫持和重定向异常风险。
2. **适度降低最大并发、放大单流缓冲**（`maxConc: 8`、`maxCapMB: 48/56`）
   - N1 千兆有线吞吐远高于老盒子 Wi-Fi，过度并发（如 12 路）反而容易触发 CDN 限流或连接重置；保持 `2..8` 动态并发并利用更大的 RAM 上限稳住倍速缓冲更合理。
3. **10-bit HEVC 渲染视图兼容**
   - 在部分 API 25 ROM 上，`SurfaceView` 渲染 10-bit HEVC 可能出现绿屏或色阶断层，Profile 中默认给出 `preferTextureViewFor10Bit: true` 提示，宿主播放器可据此切换 `TextureView`。
   - Android 9.0（API 28）ROM 通常无此问题，因此 `phicomm-n1-api28` 默认设为 `false`。
4. **VP9 与 AV1 兜底**
   - 部分 API 25 ROM 的 `MediaCodecList` 未正确向第三方 App 暴露 `OMX.amlogic.vp9.decoder`；S905D 也无 AV1 硬解。
   - 宿主播放器编译 `ijkplayer` / FFmpeg 时建议保留 `hevc`、`vp9`、`av1`（按需）软解器，交由 `TurboEngineTune` 在实测硬解异常时自动切软解验证并记入 `CodecHealthCache`。
5. **倍速与帧率目标**
   - N1 的 `maxRenderTargetFps` 设为 `60.0`，`highSpeedThreshold` 设为 `2.0`，同时保留高吞吐快路径与 `deepProbeOnMissingAudio` 无声修复。

## 3. 一键探测与部署流程

```bash
adb connect <N1_IP>:5555
python3 tools/detect_box.py --out n1_profile.json
python3 tools/deploy_profile.py --profile n1_profile.json --boards hot_boards_box.json
bash tools/box_health_check.sh
```

若 N1 刷的是精简 2GB ROM 且后台常驻较多应用（如 Home Assistant / 代理 / Samba 等），建议将 `n1_profile.json` 中的 `prefetch.maxCapMB` 调整为 `28..32`，`heapPressureUsedMB` 调整为 `72`。

## 4. 常见问题排查

- **硬解切换黑屏 / 花屏**：检查 ROM 的 `OMX.amlogic.*` 解码器名称与 `TextureView` 设置，并用 `box_health_check.sh` 查看 `TvBoxTurboTune` 的 `SOFT_VERIFY` 日志。
- **有画面无声音**：确认 `deepProbeOnMissingAudio: true`，部分 1080p HLS 的首个音频 PES 位于 `128KB` 之后，开启 `2MB/3s` 深探测可自动修复。
- **特定视频仍偶发卡顿**：可观察 `logcat -s TvBoxTurboHealth` 是否已记录该流的 `minBadSpeed`，下次打开将自动跳过试错直接进入已验证的软解模式。
