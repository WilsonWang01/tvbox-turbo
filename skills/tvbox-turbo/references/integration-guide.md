# 宿主播放器接入指南

`io.tvboxturbo` 不绑定任何闭源宿主或第三方影视框架。

> **移植提示**：本指南列出的 `IjkMediaPlayer` 属性 ID、Turbo Soft Decode 数值、`ThermalFramePolicy` 温控点（`70..77°C`）与 `Mali-450` 微脉冲策略来自参考机 **小米盒子 2 增强版（Android 4.4.2）** 实测。集成到其他盒子或播放器版本时，请借鉴「纯指标切换 + 严格 `206` 校验 + 原子对冲预算 + 分级恢复 + 零盲区采样」思路，先逐项核实本机 CPU/GPU/温控节点/内存/解码器与 `libplayer.so` 行为，再针对本机重新标定参数。

宿主应用按以下步骤即可集成：

## 1. 初始化顺序

```java
DeviceProfile profile = DeviceProfile.detect(context);
CodecHealthCache healthCache = new CodecHealthCache(context, profile);
ChunkPool chunkPool = new ChunkPool(profile);
AdaptivePrefetchPolicy prefetchPolicy = new AdaptivePrefetchPolicy(profile);
HotBoardsLoader boards = new HotBoardsLoader(new File("/sdcard/tvbox_hot_boards.json"));
TurboEngineTune tune = new TurboEngineTune(profile, healthCache, myPlayerAdapter);
```

## 2. 实现 `TurboPlayerAdapter`

在播放页面的定时器（建议间隔 `500~700ms`）中采集原生播放器指标并调用 `tune.onTick(metrics, System.currentTimeMillis())`。

以 `IjkMediaPlayer` 为例，常见原生属性 ID（不同定制版 `libplayer.so` 请先实机核实）：

| `Metrics` 字段 | 常见 IjkMediaPlayer 属性 ID | 类型 | 说明 |
| :--- | :---: | :---: | :--- |
| `decodeFps` | `10001` | float | 解码吞吐 fps（`vdps`） |
| `outputFps` | `10002` | float | 实际渲染 fps（`vfps`） |
| `avDiffSec` | `10005` | float | 音画时间差（秒） |
| `dropFrameRate` | `10007` | float | 丢帧率 |
| `audioSelected` | `20002` | long | 选中音轨索引（`-1` 表示未选中） |
| `nativeVdecId` | `20003` | long | 解码器类型（通常 `2` = MediaCodec） |
| `videoCacheMs` | `20005` | long | 视频队列缓存时长（ms） |
| `audioCacheMs` | `20006` | long | 音频队列缓存时长（ms） |
| `audioSampleRate` | `getMediaMeta()` | int | 音频采样率（Hz，未知传 `-1`，明确解析出 `0` 传 `0`）。**注意**：部分 `IjkMediaPlayer` 版本 `Bundle` 中 `sample_rate`/`fps_num`/`fps_den` 存为 `String`，须同时兼容 `Number` 与 `String` 解析，直接调用 `getInt()` 会误得 `0` |

## 3. 回调职责

1. `switchDecode(int targetDecode, long positionMs)`：临时切换当前会话的软/硬解（`0`=软解，`1`=硬解）并 seek 回实时 `positionMs`；**不要覆盖用户的全局默认解码偏好**。切解码后必须重新检查音轨、同步 UI 状态，并在**软解切回硬解时重建 `IjkMediaPlayer` 与 `RenderView`/`SurfaceView`**（避免 `ANativeWindow` 已被 CPU 占用导致 `native_window_api_connect(-22)` 静默回退软解）。
2. `reopenWithDeepProbe(long probeSizeBytes, long analyzeDurationUs, long positionMs, float speed)`：以更大 `probesize` 与 `analyzeduration` 重开当前流（一级推荐 `1MB/1.5s`，二级兜底 `2MB/3s`），并在恢复播放后复原倍速；**即使用户处于 `USER_LOCKED` 也必须继续执行该音轨兜底检查**，同时建议拦截宿主手动切解码按钮以保留实时进度与缓存窗口。
3. `reopenWithOptions(int targetDecode, long probeSizeBytes, long analyzeDurationUs, long positionMs, float speed, int softSkipFrame)`：在同一次 `reset -> setOption -> bindToMediaPlayer -> setDataSource -> prepareAsync` 中同时完成解码器切换、深探测与软解加速参数配置，避免多次黑屏重开。
   - **Turbo Soft Decode（`targetDecode == 0` 推荐参数）**：
     - `codec`: `skip_loop_filter=48`、`fast=1`、`flags2="fast"`、`threads=<profile.turboSoftThreads>`（推荐 `6`）、`skip_frame=<softSkipFrame>`、`skip_idct=<softSkipFrame>`；
     - `player`: `overlay-format=0x30323449`（`FCC_I420`，直连 FFmpeg `YUV420P` 免 U/V 平面交换，实测颜色准确且显著省带宽；部分老版 `libijksdl.so` 不支持 `FCC__ES2` 会静默回退 `YV12`，须看 `SDL_VoutFFmpeg_CreateOverlay` 日志确认）、`video-pictq-size=<profile.turboSoftPictqSize>`（`2GB` 盒子推荐 `16`，默认 `3` 易受 GOP 毛刺冲击）、`max-fps=<profile.turboSoftMaxFps>`（推荐 `60`；限死 `30` 会放大 `>40ms` 卡顿帧比例）、`max-buffer-size=8MB`、`framedrop=5`；**切勿设置 `min-frames=4`**（部分定制 `libplayer.so` 会把 `vcd` 锁死在 `200ms`）；
     - **免 Root 线程提权**：`TurboEngineTune.boostNativePlaybackThreads()` 会扫描 `/proc/self/task/*/comm` 将 `ff_aout_android / ff_audio_dec` 提至 `-12`、`ff_vout` 至 `-10`、`ff_read / ff_video_dec` 至 `-8`，下载线程建议保持 `nice=0`（避免 `NORM_PRIORITY - 1` 落入 `nice=+10` 后台组）；
     - **零碎片预取与防误杀**：仅对当前消费分片启用小块低延迟刷新，预取分片统一攒满 `32KB` 缓冲池块以消除 `Dalvik` `GC_FOR_ALLOC`；`SOFT_VERIFY` 在 `verifySamples == 0`（纯网络饥饿）时严禁误删 `CodecHealthCache` 或退回硬解；
     - **全帧优先策略**：`<=2.0x` 优先传 `softSkipFrame=0` 避免丢 B 帧产生肉眼抽帧感；当 `speed >= profile.turboSoftSkipNonRefSpeedThreshold`（默认 `2.5f`）或实测 `sf=0` 追不上时再自动升至 `8`（`AVDISCARD_NONREF`）。
   - **代理层重开保窗避坑**：在 `idx <= 1` 探测期保留 `[targetIdx-4..targetIdx+12]`，且当 `seekTo(pos)` 实际落地进 `[targetIdx-4..targetIdx+12]`（`isReopenLanding`）时**禁止走普通 `isSeek` 的 `idx+2` 截断分支**，以免误删已缓存分片导致黑屏与 `AudioTrack underrun`。
   - **高倍速预取并发建议**：`speed >= 1.75f` 且 `bufSec < 12s` 时跳过 `3s` 调整冷却期立即升并发，并在 `bufSec <= 30s` 时维持最低并发下限（`>=2.5x` 推荐 `4`，`>=1.75x` 推荐 `3`）。
4. `setSpeed(float speed)`：在解码器重建后恢复原倍速。
5. `onTrimImageMemory()`：在主线程安全调用图片库清理（如 `Glide.get(app).clearMemory()`）。

## 4. `HlsAdStripper` 与 `ChunkPool` 使用提醒

- 先判断 `HlsAdStripper.Result.encrypted`：若为 `true`（存在非 `METHOD=NONE` 的 `#EXT-X-KEY`），原样保留播放列表。
- `ChunkPool.acquire()` 获得的 `byte[]` 在消费完成或取消分片时务必通过 `release()` 归还；若遇到 `OutOfMemoryError` 或页面退出，调用 `clear()` 释放池内存。
- 独立编译校验命令：
  ```bash
  JAVA_HOME=/path/to/jdk17 ANDROID_JAR=/path/to/android.jar bash android/build_core.sh
  ```
