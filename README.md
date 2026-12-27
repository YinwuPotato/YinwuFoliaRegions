# YinwuFoliaRegions · BlueMap 区域负载图

[下载 1.0.14 版](https://github.com/YinwuPotato/YinwuFoliaRegions/releases/latest) · Canvas 26.4.1 · 需要 BlueMap

在 BlueMap 上按世界显示当前存在的 tick 区域，沿实际区块边界绘制轮廓，并用颜色标示每 tick 耗时（MSPT）。悬停可查看 TPS、MSPT、峰值、利用率、区块数和区域中心。

## 1.0.14 更新

- 每轮刷新按世界和区块整理在线玩家与假人的数量，同一世界的多张 BlueMap 地图复用统计结果。
- 同一区域每轮只记录一次 MSPT。峰值按 `peak-window-samples` 指定的刷新轮数滚动，长期消失的区域会从记录中移除。

## 安装与检查

1. 服务器需要 Canvas 的 `RegionTickData` 接口，普通 Folia 缺少这一接口。先安装与服务端兼容的 BlueMap。
2. 停服并移出旧版 YinwuFoliaRegions 和原有的 BlueMap-Folia-Regions 插件，避免两个插件同时向 `folia-regions` 写入标记。
3. 将 `yinwu-folia-regions-1.0.14.jar` 放入后端 `plugins/` 并重启。
4. 在 BlueMap 网页的图层菜单中选择对应维度的区域图层。没有加载区域的维度会显示空白。

> 公开地图默认显示在线玩家位置。需要隐藏位置时请在配置中关闭 `show-players`，并检查是否需要关闭加载范围及仿真范围图层。

## 如何读图

| MSPT | 颜色 |
|---|---|
| 低于 5 ms | 绿色 |
| 5 至不足 10 ms | 黄色 |
| 10 至不足 20 ms | 橙色 |
| 20 ms 及以上 | 红色 |

当前值取 Canvas 最近 15 秒的统计。短时波动可能被平滑掉，可把 `color-metric` 改为 `peak` 查看滚动窗口峰值。默认每 20 tick 采样一次（间隔下限为 20 tick），900 次采样在 20 TPS 下约为 15 分钟。

## 配置

编辑 [默认配置](src/main/resources/config.yml) 对应的 `plugins/YinwuFoliaRegions/config.yml` 后重启。仅运行 `/bluemap reload` 不会重新读取本插件的采样参数。

| 配置项 | 默认值 | 作用 |
|---|---|---|
| `interval-ticks` / `shape-y` | `20` / `80` | 刷新间隔与轮廓绘制高度 |
| `outline` / `default-hidden` | `true` / `false` | 沿区块边缘描绘轮廓，支持凹形和孔洞。关闭后使用外接矩形 |
| `thresholds` | `[5.0, 10.0, 20.0]` | 四档颜色的三个分界值 |
| `color-metric` / `peak-window-samples` | `current` / `900` | 当前值或峰值着色、峰值窗口 |
| `show-load-ranges` / `include-real-players` | `true` / `true` | 真人与假人的加载范围 |
| `bot-ticket-radius` | `3` | 假人区块票半径，建议与 YinwuCommandPlayer 的 `chunk-loading.radius` 一致 |
| `show-sim-ranges` | `true` | 仿真范围图层，默认隐藏 |
| `show-load-sources` | `true` | 强制加载、地狱门和末影珍珠的加载来源 |
| `show-entities` | `true` | 怪物、动物、掉落物和经验球分布，默认隐藏 |
| `show-players` | `true` | 在线玩家位置，使用 BlueMap 的头像资源 |

## 维度与边界

- `1.0.1` 起可解析 `world#minecraft:the_nether` 这类 BlueMap 世界标识，各维度只显示自己的区域。
- `1.0.2` 起默认描出真实轮廓，遇到空轮廓或片段超过 32 个时回退为外接矩形。
- 可参考 [MsptMap](https://github.com/Drizzle379/MsptMap)。此插件按 Folia 的调度区域聚合，区域随区块加载和卸载而变化。

## 从源码构建

使用 JDK 25，在项目根目录打开 Windows 命令提示符。示例中 `%USERPROFILE%\Minecraft\Van` 是已启动过的 Canvas 服务端目录，需包含 `libraries` 和 `versions`。请将路径替换为自己的目录。

```bat
set "YINWU_SERVER_ROOT=%USERPROFILE%\Minecraft"
build-javac.bat
```

构建脚本读取 Canvas API、服务端 JAR 和依赖库，使用 `javac --release 21` 编译，生成 `yinwu-folia-regions-1.0.14.jar`。请使用与目标服务端匹配的依赖版本。

构建时还需把 BlueMap 的 `bluemap-*-paper.jar` 放在同一服务端的 `plugins/` 目录，或设置 `YINWU_BLUEMAP_JAR` 指向完整路径。
