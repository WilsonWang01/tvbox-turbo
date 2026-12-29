# 架构说明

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

## 3. 双梯队榜单排序（`ranking/`）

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
