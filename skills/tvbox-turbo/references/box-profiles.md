# 盒型 Profile 参数调优参考

所有参数均可通过 `/sdcard/tvbox_turbo_profile.json` 覆盖，零重编生效。

## 1. 四份内置基线对照

| 参数 | `mibox2-api19` | `phicomm-n1-api25` | `phicomm-n1-api28` | `generic-tvbox-modern` | 说明 |
| :--- | :---: | :---: | :---: | :---: | :--- |
| `network.preferHttpDowngrade` | `true` | `false` | `false` | `false` | 仅在 API 19/20 等老旧 TLS 环境开启 HTTP 探测降级 |
| `network.tls12Reliable` | `false` | `true` | `true` | `true` | 标记系统原生 TLS 1.2 可靠性 |
| `network.maxConnections` | `18` | `24` | `24` | `24` | OkHttp 连接池容量 |
| `network.hedgeWaitMs` | `2500` | `2000` | `1800` | `1800` | 尾延迟对冲等待时间（ms） |
| `prefetch.minCapMB` / `maxCapMB` | `8` / `24` | `16` / `48` | `16` / `56` | `24` / `80` | RAM 预取动态上下限（MB） |
| `prefetch.heapPressureUsedMB` | `60` | `96` | `110` | `180` | 按实际 `usedMB` 触发降压，规避 `largeHeap=true` 失效 |
| `prefetch.heapPressureCapMB` | `8` | `16` | `16` | `24` | 触发堆压后回落的缓存上限（MB） |
| `prefetch.maxConc` | `12` | `8` | `8` | `6` | 有线/高带宽环境建议适度收敛，避免触发源站限流 |
| `prefetch.chunkSizeBytes` | `32768` | `32768` | `32768` | `65536` | `ChunkPool` 单块大小 |
| `prefetch.maxPoolChunks` | `320` | `512` | `640` | `512` | 缓冲池最大可复用块数 |
| `decoder.maxRenderTargetFps` | `30.0` | `60.0` | `60.0` | `60.0` | 渲染目标帧率上限 |
| `decoder.highSpeedThreshold` | `1.75` | `2.0` | `2.0` | `2.0` | 启用高倍速快路径的倍速阈值 |
| `decoder.stallConfirmNormal` | `4` | `5` | `5` | `5` | 常速连续告警确认次数 |
| `decoder.stallConfirmHighSpeed` | `6` | `7` | `7` | `8` | 高倍速连续告警确认次数 |
| `decoder.glideTrimThresholdMB` | `40` | `64` | `72` | `120` | 播放期回调清理图片内存的堆阈值（MB） |
| `decoder.preferTextureViewFor10Bit` | `false` | `true` | `false` | `false` | N1 API 25 上 10-bit HEVC 绿屏时开启 |

## 2. 按场景微调建议

- **后台常驻应用较多的 2GB 盒子**（如同时跑 Samba / Home Assistant / 代理）：将 `prefetch.maxCapMB` 收敛至 `24..32`，`heapPressureUsedMB` 设为 `64..72`。
- **1GB~1.5GB 极低配老盒子**：`minCapMB: 6`、`maxCapMB: 12..16`、`heapPressureUsedMB: 40..48`、`glideTrimThresholdMB: 32`、`maxPoolChunks: 192`。
- **弱 Wi-Fi / 跨国高延迟源**：可适度放宽 `connectTimeoutMs` 至 `8000`、`readTimeoutMs` 至 `15000`，将 `targetBufferMaxSec` 调至 `45..60`。
- **斐讯 N1 遇到 AV1 流**：S905D 无 AV1 硬件解码，无需修改 Profile，确保宿主 FFmpeg 含 AV1 软解或由源端选择 H.264/HEVC。
