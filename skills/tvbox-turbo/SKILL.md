---
name: tvbox-turbo
description: 通过无线 ADB 探测、配置与调优 Android 电视盒子（如小米盒子 2、斐讯 N1 Android 7.1/9.0、通用 Android TV Box）的播放器性能、自适应解码、有界 RAM 预取、HLS 广告块剥离及双梯队公开榜单排序；适用于部署 `tvbox_turbo_profile.json`、`tvbox_hot_boards.json`、接入 `io.tvboxturbo` 核心库或排查高倍速卡顿/黑屏/无声/老片霸屏问题。不用于查找或分发版权影视源、播放链接缓存，也不用于绕过 DRM、加密或反爬风控。
---

# tvbox-turbo 使用与配置 Skill

面向 Android 电视盒子（包括小米盒子 2 增强版、斐讯 N1 S905D 等）的标准化探测、配置、部署、诊断与宿主接入工作流。

> **重要合规与安全护栏**
> - **借鉴思路，严禁照搬本机参数**：仓库中部分默认优化与数值是针对参考机 **小米盒子 2 增强版（`MiBOX2` / Android 4.4.2 / Cortex-A9 / Mali-450 / `aml_thermal` / 2GB RAM）** 实现和标定的（例如 `ThermalFramePolicy` 的 `70..77°C` 温控点与 Mali-450 `pp` 微脉冲、`mibox2-api19` 的 `preferHttpDowngrade` 与内存阈值、`bench_sf.py` 的 KitKat `SurfaceFlinger`/`AudioFlinger` 列解析、软解 `threads`/`overlay-format`/`540×960` 等）。在任何目标设备上部署或复用时，AI **必须先探测目标机实际参数并与参考机逐项对比**，只借鉴通用机制（有界缓冲池、严格 `206` 校验、原子对冲预算、递增冷却防抖、纯指标状态机、单调时钟全窗口采样），针对目标机重新调优并实测验证，不得直接套用参考机常量。
> - **仅限性能优化与公开榜单元数据**：不要添加、抓取或分发受版权保护的影视资源、第三方采集站域名或播放地址缓存。
> - **不绕过访问控制**：遇到真加密（如带 URI 的 AES-128 `EXT-X-KEY`）、DRM、滑块或 CAPTCHA，直接跳过或报告阻断，严禁尝试绕过。
> - **零破坏原则**：推送前先确认盒端已有文件与备份路径；不随意删除用户已有备份，不直接篡改宿主 `shared_prefs`。
> - **纯指标原则**：解码方式（硬解/软解）不得按视频横竖屏或域名写死，只能通过 `TurboEngineTune` 基于实测指标切换与记忆。

## 前置检查

1. 确认目标项目根目录包含 `profiles/`、`tools/`、`ranking/`、`android/`；若用户尚未克隆仓库，提示执行：
   ```bash
   git clone https://github.com/WilsonWang01/tvbox-turbo.git
   ```
2. 确认工具可用：`adb`、`python3`；如需编译 Android 核心库，另需 `JDK 17` 与 `android.jar`。
3. 确认盒子已开启无线 ADB 并连接（将 `<BOX_IP>` 替换为实际局域网地址）：
   ```bash
   adb connect <BOX_IP>:5555 && adb devices -l
   ```

## 标准 5 步工作流

### 1. 探测盒型并生成适配 Profile

先执行只读探测（不修改盒端任何文件），确认型号、SoC、Android API、ABI、实际内存与有线网卡状态：

```bash
python3 tools/detect_box.py --out box_profile.local.json
```

若当前未连接真实盒子，可用离线 JSON 预演匹配结果：

```bash
python3 tools/detect_box.py --dry-run-json sample.json --out box_profile.local.json
```

### 2. 审阅并按需微调 Profile 参数

阅读 [references/box-profiles.md](references/box-profiles.md) 对照调整 `box_profile.local.json`：

> **部署前参数核对清单（AI 必查，勿照搬参考机默认值）**
> 1. **SoC / CPU 核数与 ABI**：核对 `cpuinfo`、`online` 核数、`armeabi-v7a` / `arm64-v8a`，再决定 `turboSoftThreads` 与缩放分辨率；不要把 MiBOX2 的 4 核 `540×960` / `4..6` 线程数值直接用于 8 核或现代 4K 盒子。
> 2. **Android API 与 TLS 能力**：仅 API `<=20` 等老旧 TLS 环境才评估 `preferHttpDowngrade: true`；API `>=23` 保持 `false`。
> 3. **温控节点与降频阈值**：读取目标机 `/sys/class/thermal/thermal_zone*/type`、`temp` 与 `trip_point_*_temp`（若有），按实际降频点重设 `ThermalFramePolicy` 阶梯，不得盲用 MiBOX2 的 `70..77°C`。
> 4. **GPU 类型与 sysfs**：Mali-450 `cur_pp/max_pp` 微脉冲及 `/sys/class/mpgpu/*` 仅适用于特定 Amlogic/Mali-450 平台；其他 GPU（如 Mali-G、Adreno、PowerVR）应关闭该微脉冲或另行验证。
> 5. **物理内存、堆上限与网络带宽**：结合 `MemTotal`、`dalvik.vm.heapsize`、后台常驻应用与有线/Wi-Fi 实测吞吐调整 `minCapMB`/`maxCapMB`、`heapPressureUsedMB`、`maxConc` 与对冲预算。
> 6. **采样脚本输出格式**：运行 `tools/bench_sf.py` 前先检查目标机 `dumpsys SurfaceFlinger`（`GLES |` vs `HWC`）、`dumpsys media.audio_flinger` 列结构及 `/proc/timer_list` 是否可用，必要时先适配解析逻辑再采信指标。
> 7. **播放器原生属性与色彩格式**：核实目标版本 `IjkMediaPlayer` 属性 ID、`overlay-format`（`I420` / `YV12` / `ES2`）及 `min-frames` 行为，避免照搬导致偏色或卡顿。

- **小米盒子 2（`mibox2-api19`）**：保持 `preferHttpDowngrade: true`（规避 API 19 老旧 TLS 握手问题）、`capMB: 8..24`、`heapPressureUsedMB: 60`、`maxRenderTargetFps: 30.0`。
- **斐讯 N1 Android 7.1.2（`phicomm-n1-api25`）**：保持 `preferHttpDowngrade: false`、`tls12Reliable: true`、`maxConc: 8`（有线防源站限流）；若遇 10-bit HEVC 绿屏/色阶异常，保留 `preferTextureViewFor10Bit: true`。
- **斐讯 N1 Android 9.0（`phicomm-n1-api28`）**：`capMB: 16..56`、`heapPressureUsedMB: 110`、`preferTextureViewFor10Bit: false`；若 ROM 后台常驻应用多，建议将 `maxCapMB` 降至 `28..32`。
- **通用 4GB+ 现代盒子（`generic-tvbox-modern`）**：`chunkSizeBytes: 65536`、`capMB: 24..80`、`maxConc: 6`。
- **1GB~1.5GB 极限老盒子**：`detect_box.py` 会自动收敛 `maxCapMB <= 16`、`heapPressureUsedMB <= 48`。

### 3. 生成并校验双梯队公开榜单权重

（可选，当需要“近期热门/在播严格置顶、老片老番封顶衰减”时执行）：

```bash
python3 -m unittest discover -s ranking -p "test_*.py" -v
python3 ranking/fetch_hot_boards.py --out-raw hot_boards_raw.json --out-box hot_boards_box.json
```

注意：`hot_boards_box.json` 和 `hot_boards_raw.json` 属于本地生成数据，已被 `.gitignore` 忽略，**不要提交进 Git 仓库**。

### 4. 部署至盒端并校验字节数

```bash
# 仅推送 Profile
python3 tools/deploy_profile.py --profile box_profile.local.json

# 同时推送 Profile 与热榜权重 JSON
python3 tools/deploy_profile.py --profile box_profile.local.json --boards hot_boards_box.json
```

多设备同时连接时追加 `--serial <HOST:PORT>`。推送脚本会在盒端执行 `ls -l` 核对文件字节数；之后重启目标播放器即可热加载新配置。

### 5. 采集遥测并定位常见故障

```bash
bash tools/box_health_check.sh
```

按以下排查矩阵处理：

| 现象 / 日志特征 | 优先检查项 | 建议动作 |
| :--- | :--- | :--- |
| 高倍速（`2x`/`3x`）误报切软解或卡成 PPT | `TvBoxTurboTune` 吞吐快路径与硬解吞吐墙 | 确认启用 `hardThroughputWall` 快切（`baseSrcFps * speed > vdps * 1.15 && absAvDiff >= 0.6` 仅 3 次确认）；软解开启 **Turbo Soft Decode**（`skip_loop_filter=48 + fast=1 + flags2=fast + threads=6 + video-pictq-size=12 + overlay-format=I420 (0x30323449) + max-fps=60`），`<=2.0x` 优先全帧 `sf=0` 避免抽帧感，`>=2.5x` 或实测 `sf=0` 追不上时再升 `skip_frame=skip_idct=8 (AVDISCARD_NONREF)`（注意：用 `SurfaceFlinger --latency` 看真实 `p90/p95/>40ms`，而非只看平均 `vfps`；若源片 `B` 帧高达 `67%~70%`，`sf=8` 在 `3.0x` 的物理帧数上限约为 `I+P fps × 3`，属老盒子算力与编码结构双重上限） |
| 连点倍速中途触发重开或倍速回弹 | `speedSwitchDebounceMs` 与 `pendingRestoreSpeed` | 启用 `1500ms` 倍速连点去抖；重建还原倍速仅在播放器重置为 `1.0x` 时执行，避免覆盖用户连点后的新倍速 |
| 切解码/升档重开后缓存骤降、黑屏 2s 或 `3.0x` 周期性断粮 | 代理层 `reopen landing` 保窗与高倍速并发下限 | 当 `seekTo(pos)` 落在 `[targetIdx-4..targetIdx+12]` 保护窗内时禁止 `isSeek` 把保留窗口截成 `idx+2`，并在 `markReopenPreserve` 预拉 `targetIdx-2..targetIdx`；高倍速 `bufSec < 12s` 解除 3s 冷却急拉并发并设置最低并发下限（如 `>=2.5x` 下限 `4`、`>=1.75x` 下限 `3`） |
| 高码率流持续卡顿、掉帧严重 | `vfps`、`dfr` 与 `SOFT_VERIFY` 日志 | 等待状态机自动验证软解（首帧出画后才计 `SOFT_WARMUP_MS`）；若验证通过会写入 `CodecHealthCache`，后续直入软解 |
| 播放卡顿且伴随频繁 `GC_FOR_ALLOC` | 进程实际 `usedMB` 与 `ChunkPool` 上限 | 降低 `maxCapMB` 与 `heapPressureUsedMB`，下调 `glideTrimThresholdMB`（如 `40MB`） |
| 有画面无声音，或手动/自动切解码恢复后无声音 | `audioIdx`、`sel`、`sample_rate` 与 `AudioFlinger` | 确认 `USER_LOCKED` 态仍执行音轨深探测修复，且拦截宿主解码按钮以保留真实进度并携带 `1MB/1.5s`（二级 `2MB/3s`）重开；解析 `getMediaMeta()` 时兼容 `String`/`Number` 避免 `getInt()` 误读 `0` |
| 软解切回硬解后 UI 显示硬解但 `vdec` 仍是软解（`1`） | `MediaCodec` `native_window_api_connect(-22)` 日志 | 软解占用过的 `SurfaceView` 不能直接复绑给 `MediaCodec`；切回硬解须新建 `IjkMediaPlayer` **并重建 `RenderView`**，等待新 `Surface` 就绪再 `prepareAsync()` |
| 切解码或深探测重开时黑屏数秒 / 进度归零 | 重开探测期缓存驱逐与宿主 `position` 字段 | 代理层在 `idx <= 1` 探测期保留 `[targetIdx-4..targetIdx+12]` 并禁用 `scheduleWindow`；手动切解码须取实时 `getPosition()` |
| 老盒子 HTTPS 握手失败 / 极慢 | `tls12Reliable` 与 `preferHttpDowngrade` | API `<=20` 设 `preferHttpDowngrade: true`；API `>=23`（含斐讯 N1）保持 `false` |
| N1（API 25）10-bit HEVC 绿屏/偏色 | `preferTextureViewFor10Bit` | 将其设为 `true`，由宿主播放器切换 `TextureView`；同时保留 FFmpeg `hevc`/`vp9` 软解兜底 |
| 近期热门前排被老片/老番或重名旧作霸屏 | `ranking/` 分桶与年份防护 | 重新运行 `fetch_hot_boards.py` 并确认宿主使用 `rank_engine.py` 的 Tier-1/Tier-2 分层及 `±1` 年去重 |
| 播放器出现插播短广告 | `HlsAdStripper` 是否被 `METHOD=NONE` 拦截 | 仅对含非 `METHOD=NONE` 的 `#EXT-X-KEY` 跳过剥离；真实 AES-128 加密流必须原样保留 |

## 宿主播放器源码接入

当用户希望把 `tvbox-turbo` 集成进 FongMi TVBox 衍生壳或自研 IjkMediaPlayer 客户端时，按 [references/integration-guide.md](references/integration-guide.md) 实现 `TurboPlayerAdapter` 并使用 `android/build_core.sh` 验证编译。

## 完成前核对

1. 若修改了 `android/` 代码，执行 `bash android/build_core.sh` 确认零编译错误。
2. 若修改了 `ranking/` 逻辑，执行 `python3 -m unittest discover -s ranking -p "test_*.py" -v` 确认全部通过。
3. 若向仓库提交变更，确认未误提交 `*.local.json`、`hot_boards_*.json`、`*.log`、`*.idx`、`*.jar` 或任何真实内网 IP、个人路径。
