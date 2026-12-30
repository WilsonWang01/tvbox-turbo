# tvbox-turbo

面向多款 Android 电视盒子的播放器性能优化与榜单排序工具集，支持通过声明式 **Device Profile** 自动适配老款低配盒子（如 **小米盒子 2 增强版 / Android 4.4.2**）、主流改机盒子（如 **斐讯 N1 / S905D / Android 7.1.2 与 Android 9.0**）及现代大内存盒子（4GB+ / Android 10+）。

> **合规声明**：本项目仅提供通用播放器性能优化算法、设备适配配置、HLS 广告块结构识别工具、公开榜单权重排序脚本与 ADB 诊断工具，**不包含、不分发任何影视内容、第三方采集站域名、播放地址缓存或闭源宿主 APK/JAR**。
>
> **机型适配提示（重要）**：仓库中部分默认阈值与底层策略是针对参考实测机型 **小米盒子 2 增强版（`MiBOX2` / Android 4.4.2 / Cortex-A9 / Mali-450 / `aml_thermal` / 2GB RAM）** 标定实现的——例如 `ThermalFramePolicy` 的 `70..77°C` 温控阶梯与 Mali-450 `cur_pp/max_pp` 微脉冲、`mibox2-api19` 的 `preferHttpDowngrade` 与内存阈值、`bench_sf.py` 的 KitKat `SurfaceFlinger`/`AudioFlinger` 兼容解析，以及单层 `540×960` / `4` 线程实验数据。迁移到其他电视盒子时，请**借鉴算法思路与防护机制，先核对目标设备的实际参数差异并重新标定，不要直接照搬本机数值**。

---

## 核心特性

1. **多盒型声明式适配（`DeviceProfile` + `profiles/*.json`）**
   - 启动时根据 `Build.MODEL`、`Build.DEVICE`、`Build.HARDWARE`、`SDK_INT` 与实际物理内存自动选择配置；
   - 支持将自定义覆盖文件推送至 `/sdcard/tvbox_turbo_profile.json` 实现零重编热调整；
   - 内建 4 份典型配置：`mibox2-api19`、`phicomm-n1-api25`、`phicomm-n1-api28`、`generic-tvbox-modern`。

2. **纯指标自适应解码状态机（`TurboEngineTune` + `CodecHealthCache`）**
   - 不写死横竖屏或域名规则，仅依据 `vdps`、`vfps`、`avdiff`、`drop_frame_rate`、`vcd/acd` 实测指标驱动状态机；
   - 高倍速（`>=1.75x / 2.0x`）下当硬件解码吞吐与音画同步正常时，不再仅因 `drop_frame_rate` 误报触发切软解黑屏；
   - 临时切软解后执行 `SOFT_VERIFYING` 实测对比，仅在确实更流畅时写入 `CodecHealthCache`（LRU + TTL），否则回退硬解；
   - 针对小探测窗口导致 1080p HLS 丢音轨的问题，自动触发 `deepProbe`（2MB / 3s）重开修复无声播放；
   - 播放期按实际 `usedMB` 阈值主动回调清理图片缓存（如 `Glide.clearMemory()`）。

3. **有界内存池与动态预取策略（`ChunkPool` + `AdaptivePrefetchPolicy`）**
   - 通过可复用字节块池降低低内存盒子高倍速播放时的 `GC_FOR_ALLOC` 停顿；
   - 结合实时码率 EWMA、播放倍速、单连接吞吐与真实堆压动态计算并发数（`2..12`）与 RAM 缓存上限；
   - 保留首帧保护（`seekProtectBytes`）与低速尾延迟对冲参数。

4. **通用 HLS 广告块剥离与热榜权重加载（`HlsAdStripper` + `HotBoardsLoader`）**
   - 兼容含无害 `#EXT-X-KEY:METHOD=NONE` 的播放列表，真实 AES-128 加密流自动跳过；
   - 识别 `#EXT-X-DISCONTINUITY` 中间短广告块（`<=12` 分片且 `<=40s`，或含 `/adjump/` 标记）；
   - `HotBoardsLoader` 按 `mtime + length` 热加载公开榜单权重文件，无需硬编码过期日期。

5. **全品类双梯队榜单排序引擎（`ranking/`）**
   - 仅依赖 Python 标准库，抓取豆瓣、猫眼、芒果、百度、B 站公开榜单并按地区/类型精细分桶，防止跨区串榜；
   - **第一梯队**（实时热榜/周榜/院线在映/分地区近期热门）严格置顶；**Tier 1.5**（周更时间表与连载年番）居中；**第二梯队**（混有老片老番的累计/3 日榜）严格封顶；
   - 内置**重名老片年份防护**（防止 1958/2012 同名老片误命中 2026 热榜）及头部 `±1` 年同标题去重。

6. **ADB 自动探测与零盲区采样工具（`tools/`）**
   - `detect_box.py` 自动读取盒子型号、SoC、API、内存、ABI、有线网卡与解码器 XML，输出匹配 Profile 与自定义 JSON；
   - `deploy_profile.py` 推送 Profile 与热榜权重至盒端并校验字节数；
   - `box_health_check.sh` 采集内存、存储与播放器遥测日志；
   - `bench_sf.py` 锚定设备 `CLOCK_MONOTONIC` 统计全窗口真实帧率、尾冻结、滑动窗口最差 1s/4s/5s 帧率、图层签名（屏蔽 KitKat 三缓冲非零 `GraphicBuffer` 轮转指针）及 `AudioFlinger` 欠载增量（对 KitKat `tracks`/`active tracks` 同轨整行重复去重）。

7. **回退恢复、平滑温控与分片完整性组件（`android/src/main/java/io/tvboxturbo/`）**
   - `RecoveryPolicy`：区分永久阻塞与可恢复故障，提供 `15s/35s/75s` 递增冷却、4 次短命失败防抖锁定、`120s` 健康播放重置，以及同采样锚定、防停顿/防漏采/防 `<0.5x` 爬行的 `HostStabilityTracker` 与线程安全 `HealthyRunClock`（注：该三组件当前直接接收构造函数/方法参数，未自动读取 `profiles/*.json`）；
   - `ThermalFramePolicy`：平滑温控阶梯限额（升温 `<=72°C: 1000`、`73°C: 600/1000`、`74°C: 600`、`75°C: 400`、`76°C: 200`、`>=77°C: 0`，降温带滞回如 `77°C -> 74°C` 维持 `400`、`<=72°C` 恢复 `1000`）替代 `74°C` 断崖策略，内置离屏 GPU 微脉冲门控（默认上限 `75°C`、回落 `71°C` 重 arm、未知 `maxPp<=0` 或 `4K2K` 拒绝触发）与 `onSeek()` 重置；
   - `SegmentIntegrity`：严格校验 HTTP `206 Content-Range`（拒绝 `multipart/`、`/*` 未知总长、未覆盖 `startOff` 的旧前缀或区间缺口及长度冲突），并提供滚动 30s 对冲请求预算（硬限最多 `3` 次常规 + `1` 次紧急）与读前原子预留/读后归还的 `HedgeBudget`。

---

## 小米盒子 2 与斐讯 N1 关键差异

| 维度 | 小米盒子 2 增强版 (`mibox2-api19`) | 斐讯 N1 Android 7.1 (`phicomm-n1-api25`) | 斐讯 N1 Android 9 (`phicomm-n1-api28`) | 通用现代盒子 (`generic-tvbox-modern`) |
| :--- | :--- | :--- | :--- | :--- |
| CPU / ABI | Cortex-A9 (`armeabi-v7a`) | S905D A53 (`armeabi-v7a` 用户态) | S905D A53 (`armeabi-v7a` 用户态) | ARMv8 (`arm64-v8a`) |
| 运存 / 网络 | 2GB / Wi-Fi | 2GB / 千兆有线或双频 Wi-Fi | 2GB / 千兆有线或双频 Wi-Fi | 4GB+ / 千兆或 Wi-Fi 6 |
| TLS 1.2 & 协议 | 不可靠（按需探测降级 HTTP） | 原生可靠（保持 HTTPS） | 原生可靠（保持 HTTPS） | 原生可靠（保持 HTTPS） |
| 硬解能力 | H.264 1080p 较稳，HEVC 较弱 | HEVC 10-bit/VP9 4K@60（部分 ROM 需兜底） | HEVC/VP9 4K@60（无 AV1） | 多数支持 HEVC/VP9/AV1 4K@60 |
| RAM 预取上限 | `8..24 MB`（堆压 `60MB` 回落 `8MB`） | `16..48 MB`（堆压 `96MB` 回落 `16MB`） | `16..56 MB`（堆压 `110MB` 回落 `16MB`） | `24..80 MB`（堆压 `180MB` 回落 `24MB`） |
| 渲染目标帧率 | `30.0 fps` | `60.0 fps` | `60.0 fps` | `60.0 fps` |
| 并发数范围 | `2..12` | `2..8`（有线防限流） | `2..8`（有线防限流） | `2..6` |
| 10-bit 渲染建议 | 默认 `SurfaceView` | 可按 ROM 切换 `TextureView` | 默认 `SurfaceView` | 默认 `SurfaceView` |

更多斐讯 N1 专项调优细节见 [docs/phicomm-n1-guide.md](docs/phicomm-n1-guide.md)，架构设计见 [docs/architecture.md](docs/architecture.md)。

---

## 快速上手

### 1. 自动识别你的电视盒子并生成配置

```bash
# 连接无线 ADB（替换为你的盒子 IP）
adb connect <BOX_IP>:5555

# 探测并生成适配 Profile
python3 tools/detect_box.py --out box_profile.local.json

# 离线测试模拟设备（无需连接真实盒子）
python3 tools/detect_box.py --dry-run-json sample.json
```

### 2. 抓取并生成双梯队热榜权重 JSON

```bash
python3 ranking/fetch_hot_boards.py --out-raw hot_boards_raw.json --out-box hot_boards_box.json
python3 -m unittest ranking/test_rank_engine.py
```

### 3. 推送配置与热榜至盒端

```bash
python3 tools/deploy_profile.py --profile box_profile.local.json --boards hot_boards_box.json
```

### 4. 编译与测试通用 Android 核心模块

```bash
JAVA_HOME=/path/to/jdk17 ANDROID_JAR=/path/to/android.jar bash android/build_core.sh
bash android/run_tests.sh
python3 -B tools/bench_sf.py --selftest
```

宿主播放器（如 FongMi TVBox 衍生壳或自研 IjkMediaPlayer 客户端）实现 `io.tvboxturbo.TurboPlayerAdapter` 接口后，即可直接接入 `DeviceProfile`、`CodecHealthCache`、`TurboEngineTune`、`ChunkPool`、`AdaptivePrefetchPolicy`、`RecoveryPolicy`、`ThermalFramePolicy`、`SegmentIntegrity`、`HlsAdStripper` 与 `HotBoardsLoader`。

### 5. 采集健康状态与遥测

```bash
bash tools/box_health_check.sh
```

---

## 配套 Agent Skill（`skills/tvbox-turbo`）

仓库内置了一份标准化配套 Skill（含参数调优决策表与宿主接入清单），供支持 `SKILL.md` 的 AI 编码助手（如 Antigravity、Claude Code、Codex）直接加载执行「探测 → 选型/调优 → 生成榜单 → 推送校验 → 故障定位」全流程：

- Skill 入口：[skills/tvbox-turbo/SKILL.md](skills/tvbox-turbo/SKILL.md)
- 参数调优表：[skills/tvbox-turbo/references/box-profiles.md](skills/tvbox-turbo/references/box-profiles.md)
- 宿主接入清单：[skills/tvbox-turbo/references/integration-guide.md](skills/tvbox-turbo/references/integration-guide.md)

安装到本地全局 Skills 目录示例：

```bash
mkdir -p ~/.agents/skills
cp -r skills/tvbox-turbo ~/.agents/skills/
```

---

## 在小米盒子 2 上的实测参考

以下为本项目核心算法在小米盒子 2 增强版（`MiBOX2` / Android 4.4.2 / 2GB RAM）上的真实对比记录（不同网络环境与片源会有差异）：

- **3.0x 倍速播放优化**：引入有界 `32KB` `ChunkPool` 与高倍速吞吐健康快路径后，测试片源 60s 内解码误报告警与黑屏切换降为 `0`，稳态 `GC_FOR_ALLOC` 间隔由约 `7.9s` 拉长至 `19.6s`，最大帧停顿由 `360ms` 降至 `150ms`。
- **3.0x 原生管线平滑温控与稳定性实测参考**：在单层全屏 `540×960`（原生管线 4 线程——注意与 `profiles/mibox2-api19.json` 中 IjkMediaPlayer 软解 6 线程分属不同解码路径；平滑温控 `74..77°C` 阶梯滞回限额、离屏微脉冲上限 `75°C`）与严格分片/对冲校验下，30 秒实机采样得到 `winFps=45.71 fps`（`p50/p95=16.7/33.3 ms`，`maxG=100.0 ms`，最差 1s/4s=`34.0/37.5 fps`，`>250ms` 停顿 `0` 次，`pp=3/6`，`58–64°C`，正式采样窗口 `AudioTrack` 欠载增量 `0`；注：预热期仍记录到 5 条重启告警，更长时长的多片源浸泡与 2× 场景需独立验证）。
- **高码率竖屏流自动验证记忆**：对 `1080x1920`（2474kbps）流，硬解掉帧实测 `vfps=6.90 / dfr=0.64` 时，状态机按纯指标切至软解验证通过（`avgVfps=23.78, diff=0.03, dfr=0.00`）并自动写入健康缓存。
- **双梯队排序与重名防护**：分离港/台/韩/美/日剧及国/日/欧美漫子榜后，移除旧接口回退误差，各主分类前排均为近期在播/热播作品。

---

## 目录结构

```text
tvbox-turbo/
├── android/            # 通用 Android 核心源码（包名 io.tvboxturbo）、JDK 单元测试与构建脚本
├── profiles/           # MiBOX2、斐讯 N1（API 25/28）、现代通用盒子配置
├── ranking/            # 双梯队热榜抓取、打分、重名年份防护、去重引擎与单元测试
├── tools/              # ADB 盒子探测、配置推送、健康检查与零盲区 SurfaceFlinger 采样脚本
├── skills/tvbox-turbo/ # 配套 Agent Skill 与参考手册
├── config/             # 脱敏示例配置模板
└── docs/               # 斐讯 N1 适配指南与架构说明
```

## License

[MIT](LICENSE)
