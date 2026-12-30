# 架构说明

> **通用机制 vs 本机标定边界**：以下架构中，状态机防抖、分片完整性校验、原子对冲预算、分级回退冷却及零盲区单调时钟采样属于跨机型通用思路；而具体的温控温度点、GPU 核心数/sysfs 路径、软解线程数与缩放分辨率、KitKat `dumpsys` 列格式、TLS 降级开关及堆压阈值均来自参考机 **小米盒子 2 增强版（`MiBOX2` / Android 4.4.2 / Cortex-A9 / Mali-450）**。部署到其他设备前请先探测对比并重新调优。

| 模块 / 参数 | 通用可复用部分 | 需按目标机重新核对/标定 |
| :--- | :--- | :--- |
| `ThermalFramePolicy` | 滞回保护、平滑阶梯降档、`onSeek()` 重置思路 | `70..77°C` 温控点、`aml_thermal` 档位、`Mali-450` `cur_pp/max_pp` 微脉冲与 `4K2K` 限核 |
| `RecoveryPolicy` | 永久/临时故障分层、递增冷却、同点锚定与 `<0.5x` 防爬行 | 重试缓冲门槛（`12s` 按目标倍速重算）、冷却时长与稳定观察时长 |
| `SegmentIntegrity` | `206 Content-Range` 严格校验、滚动预算、读前预留/读后归还 | `windowMs`、常规/紧急次数上限、码率百分比字节预算 |
| `TurboEngineTune` / Soft Decode | 纯指标切换、健康缓存、去抖与重开保窗 | `threads`、`pictq`、`overlay-format`、`max-fps`、`skip_frame` 阈值与原生线程名 |
| `tools/bench_sf.py` | 设备 `CLOCK_MONOTONIC` 全窗口与滑窗统计思路 | `/sys/class/mpgpu/*`、`/sys/class/thermal/*`、`GLES \|` 列格式与 `AudioFlinger` 列格式 |

## 1. 自适应解码状态机（`TurboEngineTune`）

```mermaid
stateDiagram-v2
    [*] --> HARD_MONITORING: 默认硬解起播
    HARD_MONITORING --> SWITCHING_TO_SOFT: 命中健康缓存 或 连续异常确认
    SWITCHING_TO_SOFT --> SOFT_VERIFYING: 解码器已切换至软解
    SOFT_VERIFYING --> SOFT_LOCKED: 实测帧率/同步改善 (写入 CodecHealthCache)
    SOFT_VERIFYING --> HARD_FALLBACK_LOCKED: 未改善 (失效缓存并回退硬解)
    HARD_MONITORING --> USER_LOCKED: 用户手动切换解码器
    SOFT_LOCKED --> USER_LOCKED: 用户手动切换解码器
```

关键护栏：
- **启动 / 倍速 / Seek / 缓冲恢复宽限**：缓冲刚刚恢复后额外跳过一轮告警计数，防止瞬时波动误触发切换。
- **高倍速吞吐快路径**：当 `vdps` 充足且 `|avdiff| < 0.8s` 时，忽略高倍速下的正常抽帧（`drop_frame_rate`）。
- **无声深探测修复**：仅当检测到 `audioIdx == -1` 或 `audioSelected == -1`（且未探测过）时执行一次 `2MB / 3s` 深探测重开。

## 2. 预取与内存治理（`ChunkPool` + `AdaptivePrefetchPolicy`）

- 每次读流复用固定大小的字节块（默认 `32KB`，现代 4GB+ 盒子 `64KB`），避免频繁 `new byte[len]` 触发 Dalvik `GC_FOR_ALLOC`。
- 根据 `Runtime.getRuntime()` 真实已用内存（`total - free`）而非仅靠 `maxMemory` 百分比判定堆压（规避 `largeHeap=true` 导致阈值永不触发的问题）。
- Seek 跳转初期（`< seekProtectBytes`）压制并发至 `minConc`，优先完成当前起播分片。
- **HTTP 206 完整性与对冲预算（`SegmentIntegrity`）**：严格解析 `bytes start-end/total`，拒绝 `multipart/`、`/*` 未知总长、区间缺口与长度冲突；`HedgeBudget` 在滚动 30s 窗口内分别限制常规（最多 3 次）与 TTFB 紧急（最多 1 次）对冲次数，并以读前原子预留 / 读后归还（`reserveBytes` / `settleBytes`）约束投机字节上限。

## 3. 分级恢复与平滑温控（`RecoveryPolicy` + `ThermalFramePolicy`）

- **分级回退与防抖恢复（`RecoveryPolicy`）**：区分永久阻塞（`ineligible`、`load_failed`、`user_lock`、`vn_unsupported`）与可恢复故障；可恢复故障采用 `15s / 35s / 75s` 递增冷却，第 4 次连续短失败锁定该 URL，累计健康播放满 `120s` 后重置计数。`HostStabilityTracker` 同步锚定起始时间戳与位置，拦截静止、暂停、跳转、漏采（`>2000ms`）、单步蠕动及交替 `<0.5x` 爬行。
- **平滑温控阶梯（`ThermalFramePolicy`）**：相比 `74°C` 直接归零的旧断崖策略，平滑模式升温按 `<=72°C: 1000`、`73°C: 600/1000`、`74°C: 600`、`75°C: 400`、`76°C: 200`、`>=77°C: 0` 调节非参考 B 帧保留率，降温带滞回（例如 `77°C -> 74°C` 维持 `400`、`73°C` 升至 `600`、`<=72°C` 恢复 `1000`），并为离屏 GPU 微脉冲设置 `75°C` 上限 / `71°C` 重 arm 滞回与 `4K2K`（`maxPp < 3` 或未知 `maxPp <= 0`）保护。注：`RecoveryPolicy`、`ThermalFramePolicy`、`SegmentIntegrity` 三组件当前通过构造/方法参数注入，不自动解析 `profiles/*.json`。

## 4. 零盲区帧率与音轨采样（`tools/bench_sf.py`）

- 锚定设备 `CLOCK_MONOTONIC`（`/proc/timer_list`），将窗口首尾无帧间隔计入 `window_fps`、`max_gap_ms`、`gt250/gt500/gt1000` 与精确滑窗最差 `1s/4s/5s` 帧率，避免仅统计首末帧区间而漏掉尾冻结。
- 适配 Android 4.4 / KitKat 实机输出：屏蔽 `SurfaceFlinger` `GLES |` 第 2 列非零三缓冲 `GraphicBuffer` 轮转指针（保留全零句柄及格式/裁剪/位置/名称），并对 `AudioFlinger` 在 `tracks` 与 `active tracks` 下重复打印的完全相同音轨行去重。

## 5. 双梯队榜单排序（`ranking/`）

```mermaid
flowchart LR
    A["公开榜单源 (豆瓣/猫眼/芒果/百度/B站)"] --> B["地区与类型分桶 (防跨区串榜)"]
    B --> C["Tier 1: 实时/周榜/在映 (封顶 340)"]
    B --> D["Tier 1.5: 周更时间表/连载年番 (封顶 135)"]
    B --> E["Tier 2: 累计/3日混合榜 (封顶 88)"]
    C --> F["年份差防重名误伤 + 老片衰减"]
    D --> F
    E --> F
    F --> G["头部 +/-1 年同标题去重"]
    G --> H["hot_boards_box.json (盒子端热加载)"]
```
