package io.yinwu.foliaregions;

import com.flowpowered.math.vector.Vector2d;
import com.flowpowered.math.vector.Vector3d;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.BlueMapWorld;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import de.bluecolored.bluemap.api.markers.ShapeMarker;
import de.bluecolored.bluemap.api.math.Color;
import de.bluecolored.bluemap.api.math.Shape;
import java.nio.file.Files;
import java.nio.file.Path;
import io.canvasmc.canvas.region.RegionTickData;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegions;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Monster;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 把 Folia 的 tick 区域（region）按**维度**画到 BlueMap 上，并按该区域的 MSPT 着色。
 *
 * <p>与 BlueMap-Folia-Regions 的关键区别：那个插件把所有世界当前存在的区域汇总成一份，
 * 原样写进每一张地图的标记集，于是下界/末地图上出现的是主世界坐标的框（离玩家几千格，看不见）。
 * 这里每张地图只用它自己那个维度的区域。</p>
 *
 * <p>维度识别：Paper 的“维度放在 world 目录里”布局下，BlueMap 的世界 id 形如
 * {@code world#minecraft:the_nether}；这里把 {@code #} 后缀解析成 Bukkit 的 {@link World.Environment}，
 * 再挑出对应的 Bukkit 世界（world / world_nether / world_the_end）。</p>
 *
 * <p>MSPT/TPS 来自 Canvas 的 {@code RegionTickData}（每个 tick 区域独立统计），
 * 因此本插件依赖 Canvas 系服务端；纯 Folia 没有这个接口。</p>
 */
public final class YinwuFoliaRegions extends JavaPlugin {

    private static final String MARKER_SET_ID = "folia-regions";
    private static final String MARKER_SET_LABEL = "Folia 区域";
    private static final String LOAD_SET_ID = "load-ranges";
    private static final String LOAD_SET_LABEL = "加载范围";
    private static final Color BOT_TICKET_FILL = new Color(34, 211, 238, 0.12f);
    private static final Color BOT_TICKET_LINE = new Color(34, 211, 238);
    private static final Color PLAYER_TICKET_FILL = new Color(96, 165, 250, 0.10f);
    private static final Color PLAYER_TICKET_LINE = new Color(96, 165, 250);
    private static final String SIM_SET_ID = "sim-ranges";
    private static final String SIM_SET_LABEL = "仿真范围";
    private static final String FORCED_SET_ID = "forced-chunks";
    private static final String FORCED_SET_LABEL = "加载源";
    private static final String ENTITY_SET_ID = "entities";
    private static final String ENTITY_SET_LABEL = "实体分布";
    private static final String PLAYER_SET_ID = "players";
    private static final String PLAYER_SET_LABEL = "在线玩家";
    private static final Color SIM_FILL = new Color(251, 191, 36, 0.10f);
    private static final Color SIM_LINE = new Color(251, 191, 36);
    private static final Color FORCED_FILL = new Color(244, 63, 94, 0.18f);
    private static final Color FORCED_LINE = new Color(244, 63, 94);
    private static final Color PORTAL_FILL = new Color(249, 115, 22, 0.16f);
    private static final Color PORTAL_LINE = new Color(249, 115, 22);
    private static final Color PEARL_FILL = new Color(236, 72, 153, 0.18f);
    private static final Color PEARL_LINE = new Color(236, 72, 153);

    /** MSPT 分档配色：绿 → 黄 → 橙 → 红。 */
    private static final Color[] FILL_COLORS = {
            new Color(52, 211, 153, 0.30f),
            new Color(250, 204, 21, 0.30f),
            new Color(249, 115, 22, 0.30f),
            new Color(239, 68, 68, 0.38f),
    };
    /** 只有假人 / 没人（区块加载器、出生点）的区域用另外的配色，便于一眼区分。 */
    private static final Color BOT_FILL = new Color(167, 139, 250, 0.32f);
    private static final Color BOT_LINE = new Color(167, 139, 250);
    private static final Color IDLE_FILL = new Color(148, 163, 184, 0.25f);
    private static final Color IDLE_LINE = new Color(148, 163, 184);

    private static final Color[] LINE_COLORS = {
            new Color(52, 211, 153),
            new Color(250, 204, 21),
            new Color(249, 115, 22),
            new Color(239, 68, 68),
    };

    private final Consumer<BlueMapAPI> onBlueMapEnable = this::attach;
    private final Consumer<BlueMapAPI> onBlueMapDisable = this::detach;
    /** 每张地图的世界映射只记一次日志，方便排查。 */
    private final Set<String> loggedMappings = ConcurrentHashMap.newKeySet();

    private BlueMapAPI blueMap;
    private ScheduledTask refreshTask;
    private volatile boolean shuttingDown;
    private long lastErrorLoggedAt;
    private double[] thresholds = {5.0D, 10.0D, 20.0D};
    /** 每个区域最近 N 次采样的 MSPT，用来算峰值（键 = 世界#区域id）。 */
    private final Map<String, ArrayDeque<Double>> msptHistory = new ConcurrentHashMap<>();
    /** 地狱门加载点扫描缓存（扫区块的票有开销，5 秒一次）。 */
    private final Map<String, PortalScan> portalScans = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        cacheSettings();
        BlueMapAPI.onDisable(onBlueMapDisable);
        Optional<BlueMapAPI> present = BlueMapAPI.getInstance();
        if (present.isPresent()) {
            attach(present.get());
        } else {
            BlueMapAPI.onEnable(onBlueMapEnable);
            getLogger().info("BlueMap 尚未启用，等待它启用后再开始绘制区域边框");
        }
    }

    @Override
    public void onDisable() {
        shuttingDown = true;
        stopRefreshTask();
        BlueMapAPI.unregisterListener(onBlueMapEnable);
        BlueMapAPI.unregisterListener(onBlueMapDisable);
        BlueMapAPI current = blueMap;
        blueMap = null;
        if (current != null) {
            try {
                clearAll(current);
            } catch (Throwable error) {
                getLogger().warning("清理 BlueMap 标记时出错（服务端正在关闭，可忽略）：" + error);
            }
        }
    }

    // ------------------------------------------------------------------
    // BlueMap 生命周期
    // ------------------------------------------------------------------

    private void attach(BlueMapAPI api) {
        this.blueMap = api;
        if (shuttingDown) {
            return;
        }
        startRefreshTask();
        getLogger().info("已挂到 BlueMap " + api.getBlueMapVersion()
                + "，每 " + refreshInterval() + " tick 刷新一次区域（共 " + api.getMaps().size() + " 张地图）");
    }

    private void detach(BlueMapAPI api) {
        stopRefreshTask();
        this.blueMap = null;
    }

    private void startRefreshTask() {
        stopRefreshTask();
        refreshTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(this, task -> tick(), 20L, refreshInterval());
    }

    private void stopRefreshTask() {
        if (refreshTask != null) {
            refreshTask.cancel();
            refreshTask = null;
        }
    }

    private long refreshInterval() {
        return Math.max(20L, getConfig().getLong("interval-ticks", 20L));
    }

    private void cacheSettings() {
        List<Double> parsed = getConfig().getDoubleList("thresholds");
        if (parsed.size() >= 3) {
            thresholds = new double[]{parsed.get(0), parsed.get(1), parsed.get(2)};
        }
    }

    // ------------------------------------------------------------------
    // 刷新
    // ------------------------------------------------------------------

    private void tick() {
        BlueMapAPI api = blueMap;
        if (api == null || shuttingDown) {
            return;
        }
        try {
            for (BlueMapMap map : api.getMaps()) {
                try {
                    updateMap(map);
                } catch (Throwable error) {
                    logError("地图 " + map.getId() + " 更新失败", error);
                }
            }
        } catch (Throwable error) {
            // 定时任务里抛异常会被调度器直接取消，所以必须全兜住
            logError("刷新区域标记失败", error);
        }
    }

    private void updateMap(BlueMapMap map) {
        BlueMapWorld blueMapWorld = map.getWorld();
        World world = resolveBukkitWorld(map, blueMapWorld);
        if (!(world instanceof CraftWorld craftWorld)) {
            map.getMarkerSets().remove(MARKER_SET_ID);
            map.getMarkerSets().remove(LOAD_SET_ID);
            map.getMarkerSets().remove(SIM_SET_ID);
            map.getMarkerSets().remove(FORCED_SET_ID);
            map.getMarkerSets().remove(ENTITY_SET_ID);
            map.getMarkerSets().remove(PLAYER_SET_ID);
            return;
        }
        announceMapping(map, world);
        ServerLevel level = craftWorld.getHandle();
        String worldName = world.getName();
        List<ShapeMarker> markers = new ArrayList<>();
        level.regioniser.computeForAllRegions(region -> {
            try {
                markers.addAll(buildMarkers(worldName, region, level));
            } catch (Throwable error) {
                // 单个区域构造失败不该拖垮其它区域，但要知道原因（限流 60 秒一条）
                logError("区域 " + region.getId() + " 构造标记失败", error);
            }
        });
        boolean defaultHidden = getConfig().getBoolean("default-hidden", false);
        MarkerSet set = new MarkerSet(MARKER_SET_LABEL + " · " + worldName, true, defaultHidden);
        set.setSorting(1000);
        for (ShapeMarker marker : markers) {
            set.put(marker.getLabel(), marker);
        }
        map.getMarkerSets().put(MARKER_SET_ID, set);
        updateLoadRanges(map, worldName, level);
        updateSimRanges(map, worldName, level);
        updateLoadSources(map, worldName, level);
        updateEntities(map, worldName, level);
        updatePlayers(map, worldName, level);
    }

    /**
     * 把一张 BlueMap 地图映射到它自己那个维度的 Bukkit 世界。
     * 世界 id 可能是 {@code world}，也可能是带维度的 {@code world#minecraft:the_nether}。
     */
    private World resolveBukkitWorld(BlueMapMap map, BlueMapWorld blueMapWorld) {
        String worldId = blueMapWorld.getId();
        String worldName = worldId;
        String dimension = null;
        int hash = worldId.indexOf('#');
        if (hash >= 0) {
            worldName = worldId.substring(0, hash);
            dimension = worldId.substring(hash + 1);
        }
        if (dimension == null) {
            // 没有维度信息时按地图 id/名称猜（默认配置里带 overworld/nether/end 字样）
            String hint = (map.getId() + " " + map.getName()).toLowerCase(Locale.ROOT);
            if (hint.contains("nether") || hint.contains("下界")) {
                dimension = "minecraft:the_nether";
            } else if (hint.contains("end") || hint.contains("末地")) {
                dimension = "minecraft:the_end";
            } else {
                dimension = "minecraft:overworld";
            }
        }
        World.Environment environment = environmentOf(dimension);
        World byName = Bukkit.getWorld(worldName);
        if (byName != null && byName.getEnvironment() == environment) {
            return byName;
        }
        for (World candidate : Bukkit.getWorlds()) {
            if (candidate.getEnvironment() == environment) {
                return candidate;
            }
        }
        return byName;
    }

    private static World.Environment environmentOf(String dimension) {
        String normalized = dimension.toLowerCase(Locale.ROOT);
        if (normalized.endsWith("the_nether") || normalized.endsWith("nether")) {
            return World.Environment.NETHER;
        }
        if (normalized.endsWith("the_end") || normalized.endsWith("end")) {
            return World.Environment.THE_END;
        }
        return World.Environment.NORMAL;
    }

    private void announceMapping(BlueMapMap map, World world) {
        if (loggedMappings.add(map.getId())) {
            getLogger().info("地图 " + map.getId() + " → Bukkit 世界 " + world.getName() + "（" + world.getEnvironment() + "）");
        }
    }

    private List<ShapeMarker> buildMarkers(String worldName,
                                           ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region,
                                           ServerLevel level) {
        long[] packedChunks = region.getOwnedPackedChunkPositions();
        if (packedChunks == null || packedChunks.length == 0) {
            return List.of();
        }
        RegionTickData data = region.getData();
        // ⚠️ 区域可能还没有 15 秒 tick 报告（例如刚创建/从未 tick 的区域 0），
        //    Canvas 的 getMSPT/getTPS/getUtilization 内部会对 null 报告直接 NPE —— 必须自己兜住。
        double mspt = safeMetric(data, RegionTickData.Frame._15_SECONDS, RegionTickData::getMSPT);
        double tps = safeMetric(data, RegionTickData.Frame._15_SECONDS, RegionTickData::getTPS);
        double utilization = safeMetric(data, RegionTickData.Frame._15_SECONDS, RegionTickData::getUtilization) * 100.0D;
        double peak = recordMspt(worldName + "#" + region.getId(), mspt);
        double metric = "peak".equalsIgnoreCase(getConfig().getString("color-metric", "current")) ? peak : mspt;

        // 这个区域里有没有真人 / 假人：决定配色与标题标记
        int[] occupants = countOccupants(level, packedChunks);
        int realPlayers = occupants[0];
        int bots = occupants[1];
        Color fill;
        Color line;
        String tag;
        if (realPlayers > 0) {
            int tier = tierOf(metric);
            fill = FILL_COLORS[tier];
            line = LINE_COLORS[tier];
            tag = "（玩家" + realPlayers + (bots > 0 ? "+假人" + bots : "") + "）";
        } else if (bots > 0) {
            fill = BOT_FILL;
            line = BOT_LINE;
            tag = "（假人" + bots + "）";
        } else {
            fill = IDLE_FILL;
            line = IDLE_LINE;
            tag = "（待机）";
        }

        float shapeY = (float) getConfig().getDouble("shape-y", 80.0D);
        String baseLabel = "区域 " + worldName + " #" + region.getId() + tag;
        long centerSumX = 0;
        long centerSumZ = 0;
        for (long packed : packedChunks) {
            centerSumX += (int) packed;
            centerSumZ += (int) (packed >>> 32);
        }
        int centerBlockX = (int) (centerSumX / packedChunks.length) * 16 + 8;
        int centerBlockZ = (int) (centerSumZ / packedChunks.length) * 16 + 8;
        String detail = "TPS：" + format(tps)
                + "\nMSPT：" + format(mspt) + " 毫秒"
                + "\n峰值：" + format(peak) + " 毫秒（最近 " + getConfig().getInt("peak-window-samples", 900) + " 次采样）"
                + "\n利用率：" + format(utilization) + " %"
                + "\n区块数：" + packedChunks.length
                + "\n玩家：" + realPlayers
                + "\n假人：" + bots
                + "\n中心：x " + centerBlockX + " / z " + centerBlockZ;

        // 优先画真实轮廓（沿区块边界的多边形，可带洞）
        if (getConfig().getBoolean("outline", true)) {
            List<RegionOutline.Outline> outlines = RegionOutline.trace(packedChunks, 16.0D);
            if (!outlines.isEmpty() && outlines.size() <= 32) {   // 碎片太多就退回矩形，避免一屏几百个方块
                List<ShapeMarker> result = new ArrayList<>(outlines.size());
                for (int index = 0; index < outlines.size(); index++) {
                    RegionOutline.Outline outline = outlines.get(index);
                    String label = outlines.size() == 1 ? baseLabel : baseLabel + " #" + (index + 1);
                    result.add(createMarker(label, outline.outer(), outline.holes(), shapeY, fill, line, detail));
                }
                return result;
            }
            // 描边失败（极端情况）时退回包围盒
        }

        int minChunkX = Integer.MAX_VALUE;
        int maxChunkX = Integer.MIN_VALUE;
        int minChunkZ = Integer.MAX_VALUE;
        int maxChunkZ = Integer.MIN_VALUE;
        for (long packed : packedChunks) {
            int chunkX = (int) packed;
            int chunkZ = (int) (packed >>> 32);
            if (chunkX < minChunkX) minChunkX = chunkX;
            if (chunkX > maxChunkX) maxChunkX = chunkX;
            if (chunkZ < minChunkZ) minChunkZ = chunkZ;
            if (chunkZ > maxChunkZ) maxChunkZ = chunkZ;
        }
        if (minChunkX > maxChunkX || minChunkZ > maxChunkZ) {
            return List.of();
        }
        double[] box = {
                minChunkX * 16.0D, minChunkZ * 16.0D,
                (maxChunkX + 1) * 16.0D, minChunkZ * 16.0D,
                (maxChunkX + 1) * 16.0D, (maxChunkZ + 1) * 16.0D,
                minChunkX * 16.0D, (maxChunkZ + 1) * 16.0D,
        };
        return List.of(createMarker(baseLabel, box, List.of(), shapeY, fill, line, detail));
    }

    /** @return {真实玩家数, 假人数}：按"玩家所在区块是否属于这个区域"统计。 */
    private int[] countOccupants(ServerLevel level, long[] packedChunks) {
        Set<Long> cells = new HashSet<>();
        for (long packed : packedChunks) {
            cells.add(packed);
        }
        int realPlayers = 0;
        int bots = 0;
        for (ServerPlayer online : level.players()) {
            int chunkX = online.getBlockX() >> 4;
            int chunkZ = online.getBlockZ() >> 4;
            // 与 getOwnedPackedChunkPositions() 相同的打包：低 32 位 x、高 32 位 z
            long cellKey = ((long) chunkX & 0xFFFFFFFFL) | (((long) chunkZ & 0xFFFFFFFFL) << 32);
            if (!cells.contains(cellKey)) {
                continue;
            }
            if (isFakePlayer(online)) {
                bots++;
            } else {
                realPlayers++;
            }
        }
        return new int[]{realPlayers, bots};
    }

    /** 真玩家就是原生 {@code ServerPlayer}；假人是它的子类（Carpet / YinwuCommandPlayer 都是这么做的）。 */
    private static boolean isFakePlayer(ServerPlayer player) {
        return player.getClass() != ServerPlayer.class;
    }

    /** 加载范围层：真人用服务端 view-distance、假人用配置半径，各画一个"半径 R 区块"的方块。 */
    private void updateLoadRanges(BlueMapMap map, String worldName, ServerLevel level) {
        if (!getConfig().getBoolean("show-load-ranges", true)) {
            map.getMarkerSets().remove(LOAD_SET_ID);
            return;
        }
        boolean includeRealPlayers = getConfig().getBoolean("include-real-players", true);
        int botRadius = Math.max(0, getConfig().getInt("bot-ticket-radius", 3));
        int viewRadius = Math.max(0, Bukkit.getViewDistance());
        int simulationRadius = Math.max(0, Bukkit.getSimulationDistance());
        float shapeY = (float) getConfig().getDouble("shape-y", 80.0D) + 1.0f;
        MarkerSet set = new MarkerSet(LOAD_SET_LABEL + " · " + worldName, true,
                getConfig().getBoolean("load-ranges-default-hidden", false));
        set.setSorting(900);
        for (ServerPlayer online : level.players()) {
            boolean fake = isFakePlayer(online);
            if (!fake && !includeRealPlayers) {
                continue;
            }
            int radius = fake ? botRadius : viewRadius;
            int centerX = online.getBlockX();
            int centerY = online.getBlockY();
            int centerZ = online.getBlockZ();
            int chunkX = centerX >> 4;
            int chunkZ = centerZ >> 4;
            double x1 = (chunkX - radius) * 16.0D;
            double z1 = (chunkZ - radius) * 16.0D;
            double x2 = (chunkX + radius + 1) * 16.0D;
            double z2 = (chunkZ + radius + 1) * 16.0D;
            String label = (fake ? "假人加载 " : "真人加载 ") + online.getName() + "（半径" + radius + "）";
            List<Vector2d> points = List.of(
                    new Vector2d(x1, z1), new Vector2d(x2, z1), new Vector2d(x2, z2), new Vector2d(x1, z2));
            String detail = "类型：" + (fake ? "假人" : "真人")
                    + "\n位置：" + centerX + " / " + centerY + " / " + centerZ
                    + "\n加载半径：" + radius + " 区块（" + (radius * 2 + 1) + "x" + (radius * 2 + 1) + "）"
                    + (fake ? "" : "\n仿真半径：" + simulationRadius + " 区块");
            ShapeMarker marker = ShapeMarker.builder()
                    .label(label)
                    .shape(new Shape(points), shapeY)
                    .depthTestEnabled(false)
                    .lineWidth(2)
                    .lineColor(fake ? BOT_TICKET_LINE : PLAYER_TICKET_LINE)
                    .fillColor(fake ? BOT_TICKET_FILL : PLAYER_TICKET_FILL)
                    .detail(detail)
                    .build();
            set.put(label, marker);
        }
        map.getMarkerSets().put(LOAD_SET_ID, set);
    }
    /** 仿真范围层：真人取 simulation-distance，假人的 PLUGIN 票本身加载+仿真都在。 */
    private void updateSimRanges(BlueMapMap map, String worldName, ServerLevel level) {
        if (!getConfig().getBoolean("show-sim-ranges", true)) {
            map.getMarkerSets().remove(SIM_SET_ID);
            return;
        }
        int simulationRadius = Math.max(0, Bukkit.getSimulationDistance());
        int botRadius = Math.max(0, getConfig().getInt("bot-ticket-radius", 3));
        float shapeY = (float) getConfig().getDouble("shape-y", 80.0D) + 2.0f;
        MarkerSet set = new MarkerSet(SIM_SET_LABEL + " · " + worldName, true,
                getConfig().getBoolean("sim-ranges-default-hidden", true));
        set.setSorting(800);
        for (ServerPlayer online : level.players()) {
            boolean fake = isFakePlayer(online);
            int radius = fake ? botRadius : simulationRadius;
            int chunkX = online.getBlockX() >> 4;
            int chunkZ = online.getBlockZ() >> 4;
            double x1 = (chunkX - radius) * 16.0D;
            double z1 = (chunkZ - radius) * 16.0D;
            double x2 = (chunkX + radius + 1) * 16.0D;
            double z2 = (chunkZ + radius + 1) * 16.0D;
            String label = "仿真范围 " + online.getName() + "（半径" + radius + "）";
            List<Vector2d> points = List.of(
                    new Vector2d(x1, z1), new Vector2d(x2, z1), new Vector2d(x2, z2), new Vector2d(x1, z2));
            set.put(label, ShapeMarker.builder()
                    .label(label)
                    .shape(new Shape(points), shapeY)
                    .depthTestEnabled(false)
                    .lineWidth(1)
                    .lineColor(SIM_LINE)
                    .fillColor(SIM_FILL)
                    .detail("类型：" + (fake ? "假人（加载票含仿真）" : "真人（simulation-distance）")
                            + "\n仿真半径：" + radius + " 区块（" + (radius * 2 + 1) + "x" + (radius * 2 + 1) + "）")
                    .build());
        }
        map.getMarkerSets().put(SIM_SET_ID, set);
    }

    /** 一次扫描结果：最近扫描时间 + 地狱门加载点（区块打包坐标）。 */
    private record PortalScan(long nextScanAt, List<Long> chunks) {
    }

    /**
     * 加载源层：非玩家自身的区块加载来源。
     *
     * <ul>
     *   <li><b>强制加载</b>（红）：{@code /forceload}、插件强制保活（FORCED 票）</li>
     *   <li><b>地狱门</b>（橙）：该区块挂着 {@code PORTAL} 票（实体卡在传送门里导致的常驻加载）</li>
     *   <li><b>末影珍珠</b>（粉）：玩家在飞的末影珍珠（{@code ENDER_PEARL} 票的持有者）</li>
     * </ul>
     *
     * <p>票表在 {@code TicketStorage} 里是私有字段、没有按类型枚举的接口，所以地狱门只能扫
     * "区域内已加载区块"逐块查票；结果缓存 5 秒，避免每秒几千次查询。
     */
    private void updateLoadSources(BlueMapMap map, String worldName, ServerLevel level) {
        if (!getConfig().getBoolean("show-load-sources", true)) {
            map.getMarkerSets().remove(FORCED_SET_ID);
            return;
        }
        MarkerSet set = new MarkerSet(FORCED_SET_LABEL + " · " + worldName, true,
                getConfig().getBoolean("load-sources-default-hidden", false));
        set.setSorting(700);
        float shapeY = (float) getConfig().getDouble("shape-y", 80.0D) + 3.0f;

        // 1) 强制加载区块
        it.unimi.dsi.fastutil.longs.LongIterator forced =
                level.getChunkSource().ticketStorage.getForceLoadedChunks().longIterator();
        while (forced.hasNext()) {
            long packed = forced.nextLong();
            int chunkX = (int) packed;
            int chunkZ = (int) (packed >>> 32);
            String label = "强制 " + chunkX + "," + chunkZ;
            set.put(label, chunkCell(label, chunkX, chunkZ, shapeY, FORCED_FILL, FORCED_LINE,
                    "来源：/forceload 或插件强制保活（FORCED 票）"));
        }

        // 2) 地狱门加载点（5 秒扫一次，结果缓存）
        long now = System.currentTimeMillis();
        PortalScan scan = portalScans.get(worldName);
        if (scan == null || now >= scan.nextScanAt()) {
            List<Long> found = new ArrayList<>();
            java.util.Set<Long> scanned = new HashSet<>();
            level.regioniser.computeForAllRegions(region -> {
                long[] owned = region.getOwnedPackedChunkPositions();
                if (owned != null) {
                    for (long packed : owned) {
                        scanned.add(packed);
                    }
                }
            });
            for (long packed : scanned) {
                try {
                    for (net.minecraft.server.level.Ticket ticket
                            : level.getChunkSource().ticketStorage.getTickets(packed)) {
                        if (ticket.getType() == net.minecraft.server.level.TicketType.PORTAL) {
                            found.add(packed);
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                    // 并发改动时跳过这一块
                }
            }
            scan = new PortalScan(now + 5000L, found);
            portalScans.put(worldName, scan);
        }
        for (long packed : scan.chunks()) {
            int chunkX = (int) packed;
            int chunkZ = (int) (packed >>> 32);
            String label = "地狱门 " + chunkX + "," + chunkZ;
            set.put(label, chunkCell(label, chunkX, chunkZ, shapeY, PORTAL_FILL, PORTAL_LINE,
                    "来源：该区块挂着 PORTAL 票（实体卡在传送门里 → 常驻加载）"));
        }

        // 3) 末影珍珠加载点
        for (ServerPlayer online : level.players()) {
            for (net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl pearl
                    : online.getEnderPearls()) {
                if (pearl.level() != level || pearl.isRemoved()) {
                    continue;
                }
                int chunkX = pearl.getBlockX() >> 4;
                int chunkZ = pearl.getBlockZ() >> 4;
                String label = "末影珍珠 " + online.getName() + " @ " + pearl.getBlockX() + "," + pearl.getBlockZ();
                set.put(label, chunkCell(label, chunkX, chunkZ, shapeY, PEARL_FILL, PEARL_LINE,
                        "来源：玩家 " + online.getName() + " 的末影珍珠在飞（ENDER_PEARL 票）\n位置：x "
                                + pearl.getBlockX() + " / y " + pearl.getBlockY() + " / z " + pearl.getBlockZ()));
            }
        }

        map.getMarkerSets().put(FORCED_SET_ID, set);
    }

    /** 一个 16×16 区块方块。 */
    private static ShapeMarker chunkCell(String label, int chunkX, int chunkZ, float shapeY,
                                         Color fill, Color line, String detail) {
        double x1 = chunkX * 16.0D;
        double z1 = chunkZ * 16.0D;
        List<Vector2d> points = List.of(
                new Vector2d(x1, z1), new Vector2d(x1 + 16.0D, z1),
                new Vector2d(x1 + 16.0D, z1 + 16.0D), new Vector2d(x1, z1 + 16.0D));
        return ShapeMarker.builder()
                .label(label)
                .shape(new Shape(points), shapeY)
                .depthTestEnabled(false)
                .lineWidth(2)
                .lineColor(line)
                .fillColor(fill)
                .detail(detail)
                .build();
    }
    /** 实体分布层：每个区域一个 POI 标记，列出怪物/动物/掉落物/经验球数量。 */
    private void updateEntities(BlueMapMap map, String worldName, ServerLevel level) {
        if (!getConfig().getBoolean("show-entities", true)) {
            map.getMarkerSets().remove(ENTITY_SET_ID);
            map.getMarkerSets().remove(PLAYER_SET_ID);
            return;
        }
        Map<Long, String> chunkToRegion = new LinkedHashMap<>();
        Map<String, int[]> counts = new LinkedHashMap<>();
        Map<String, int[]> centers = new LinkedHashMap<>();
        level.regioniser.computeForAllRegions(region -> {
            String key = worldName + "#" + region.getId();
            long[] chunks = region.getOwnedPackedChunkPositions();
            if (chunks == null || chunks.length == 0) {
                return;
            }
            for (long packed : chunks) {
                chunkToRegion.putIfAbsent(packed, key);
            }
            counts.put(key, new int[5]);
            long sumX = 0;
            long sumZ = 0;
            for (long packed : chunks) {
                sumX += (int) packed;
                sumZ += (int) (packed >>> 32);
            }
            centers.put(key, new int[]{(int) (sumX / chunks.length), (int) (sumZ / chunks.length)});
        });
        for (Entity entity : level.getEntities(EntityTypeTest.forClass(Entity.class), candidate -> true)) {
            long packed = ((long) (entity.getBlockX() >> 4) & 0xFFFFFFFFL)
                    | (((long) (entity.getBlockZ() >> 4) & 0xFFFFFFFFL) << 32);
            String key = chunkToRegion.get(packed);
            if (key == null) {
                continue;
            }
            int[] counter = counts.get(key);
            if (entity instanceof Monster) {
                counter[0]++;
            } else if (entity instanceof Animal) {
                counter[1]++;
            } else if (entity instanceof ItemEntity) {
                counter[2]++;
            } else if (entity instanceof ExperienceOrb) {
                counter[3]++;
            } else {
                counter[4]++;
            }
        }
        boolean showEmpty = getConfig().getBoolean("entities-show-empty", false);
        MarkerSet set = new MarkerSet(ENTITY_SET_LABEL + " · " + worldName, true,
                getConfig().getBoolean("entities-default-hidden", true));
        set.setSorting(600);
        float shapeY = (float) getConfig().getDouble("shape-y", 80.0D);
        for (Map.Entry<String, int[]> entry : counts.entrySet()) {
            int[] counter = entry.getValue();
            int total = counter[0] + counter[1] + counter[2] + counter[3] + counter[4];
            if (total == 0 && !showEmpty) {
                continue;
            }
            int[] center = centers.get(entry.getKey());
            if (center == null) {
                continue;
            }
            String label = "实体 " + entry.getKey().substring(worldName.length() + 1)
                    + " 怪" + counter[0] + " 动物" + counter[1] + " 掉落" + counter[2] + " 经验" + counter[3];
            POIMarker marker = new POIMarker(label,
                    new Vector3d(center[0] * 16.0D + 8.0D, shapeY, center[1] * 16.0D + 8.0D));
            marker.setDetail("怪物：" + counter[0]
                    + "\n动物：" + counter[1]
                    + "\n掉落物：" + counter[2]
                    + "\n经验球：" + counter[3]
                    + "\n其他：" + counter[4]
                    + "\n总计：" + total);
            set.put(label, marker);
        }
        map.getMarkerSets().put(ENTITY_SET_ID, set);
    }

    /**
     * 在线玩家标记层：用 POI 标记画玩家位置，图标指向 BlueMap 自己下载的头像文件。
     *
     * <p>为什么不用 BlueMap 自带的 player markers：它的位置推送走旧的 {@code Bukkit.getScheduler()}
     * 周期任务，在 Folia/Canvas 上不执行（live/players.json 永远是空的）→ 网页上没有玩家标记，
     * 头像自然也不显示。这里由插件自己的全局任务刷新，图标用相对路径直接引用
     * {@code maps/<地图>/assets/playerheads/<uuid>.png}。
     */
    /**
     * 确保头像在 webroot 的 assets 下可访问。
     *
     * <p>BlueMap 的 webserver 只暴露 webroot 根部的 {@code assets/}，不暴露
     * {@code maps/<地图>/assets/}（实测 404）。所以把 BlueMap 下载到
     * {@code maps/<地图>/assets/playerheads/<uuid>.png} 的头像复制一份到
     * {@code assets/playerheads/<uuid>.png}，标记图标就能写成 {@code assets/playerheads/<uuid>.png}。
     *
     * @return 成功（或已存在）返回 true
     */
    private boolean ensureWebHead(String mapId, String uuid) {
        try {
            BlueMapAPI api = blueMap;
            if (api == null) {
                return false;
            }
            Path webRoot = api.getWebApp().getWebRoot();
            Path target = webRoot.resolve("assets").resolve("playerheads").resolve(uuid + ".png");
            if (Files.isReadable(target)) {
                return true;
            }
            Path source = webRoot.resolve("maps").resolve(mapId)
                    .resolve("assets").resolve("playerheads").resolve(uuid + ".png");
            if (!Files.isReadable(source)) {
                return false;
            }
            Files.createDirectories(target.getParent());
            Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
    private void updatePlayers(BlueMapMap map, String worldName, ServerLevel level) {
        if (!getConfig().getBoolean("show-players", true)) {
            map.getMarkerSets().remove(PLAYER_SET_ID);
            return;
        }
        MarkerSet set = new MarkerSet(PLAYER_SET_LABEL + " · " + worldName, true,
                getConfig().getBoolean("players-default-hidden", false));
        set.setSorting(500);
        String mapId = map.getId();
        for (ServerPlayer online : level.players()) {
            String uuid = online.getUUID().toString();
            // 头像文件由 BlueMap 在玩家登录时下载；没有（假人/新玩家）就用默认头像
            String icon = ensureWebHead(mapId, uuid) ? "assets/playerheads/" + uuid + ".png" : null;
            String name = online.getName().getString();
            String label = name + (isFakePlayer(online) ? "（假人）" : "");
            POIMarker marker = new POIMarker(label,
                    new Vector3d(online.getX(), online.getY() + 2.0D, online.getZ()));
            if (icon != null) {
                marker.setIcon(icon, 32, 32);
            }
            marker.setDetail("玩家：" + name
                    + "\n维度：" + worldName
                    + "\n坐标：x " + online.getBlockX() + " / y " + online.getBlockY() + " / z " + online.getBlockZ()
                    + "\n血量：" + String.format(Locale.ROOT, "%.1f", online.getHealth()) + " / " + String.format(Locale.ROOT, "%.0f", online.getMaxHealth()));
            set.put(name, marker);
        }
        map.getMarkerSets().put(PLAYER_SET_ID, set);
    }
    /** 记录本次采样的 MSPT，返回滚动窗口内的峰值（窗口大小 = peak-window-samples 次采样）。 */
    private double recordMspt(String key, double mspt) {
        int window = Math.max(1, getConfig().getInt("peak-window-samples", 900));
        ArrayDeque<Double> history = msptHistory.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        history.addLast(mspt);
        while (history.size() > window) {
            history.removeFirst();
        }
        double peak = 0.0D;
        for (double value : history) {
            if (value > peak) {
                peak = value;
            }
        }
        return peak;
    }
    private ShapeMarker createMarker(String label, double[] outer, List<double[]> holes,
                                     float shapeY, Color fill, Color line, String detail) {
        List<Vector2d> points = new ArrayList<>(outer.length / 2);
        for (int index = 0; index < outer.length; index += 2) {
            points.add(new Vector2d(outer[index], outer[index + 1]));
        }
        ShapeMarker.Builder builder = ShapeMarker.builder()
                .label(label)
                .shape(new Shape(points), shapeY)
                .depthTestEnabled(false)   // 地形挡住也能看到边框
                .lineWidth(2)
                .lineColor(line)
                .fillColor(fill)
                .detail(detail);
        if (!holes.isEmpty()) {
            List<Shape> holeShapes = new ArrayList<>(holes.size());
            for (double[] hole : holes) {
                List<Vector2d> holePoints = new ArrayList<>(hole.length / 2);
                for (int index = 0; index < hole.length; index += 2) {
                    holePoints.add(new Vector2d(hole[index], hole[index + 1]));
                }
                holeShapes.add(new Shape(holePoints));
            }
            builder.holes(holeShapes.toArray(new Shape[0]));
        }
        return builder.build();
    }
    /** 指标调用兜底：没有 tick 报告 / 区域正在销毁时 Canvas 会抛 NPE，统一当 0 处理。 */
    private static double safeMetric(RegionTickData data, RegionTickData.Frame frame,
                                     java.util.function.ToDoubleBiFunction<RegionTickData, RegionTickData.Frame> metric) {
        if (data == null) {
            return 0.0D;
        }
        try {
            return finite(metric.applyAsDouble(data, frame));
        } catch (Throwable ignored) {
            return 0.0D;
        }
    }
    private int tierOf(double mspt) {
        if (mspt < thresholds[0]) return 0;
        if (mspt < thresholds[1]) return 1;
        if (mspt < thresholds[2]) return 2;
        return 3;
    }

    private static double finite(double value) {
        return Double.isFinite(value) ? value : 0.0D;
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    // ------------------------------------------------------------------
    // 清理 / 日志
    // ------------------------------------------------------------------

    private void clearAll(BlueMapAPI api) {
        for (BlueMapMap map : api.getMaps()) {
            try {
                map.getMarkerSets().remove(MARKER_SET_ID);
            } catch (Throwable ignored) {
                // 关闭阶段能删就删，删不掉留给下次启动覆盖
            }
        }
    }

    /** 定时任务里不能刷屏，同一类错误每 60 秒最多记一次。 */
    private void logError(String what, Throwable error) {
        long now = System.currentTimeMillis();
        if (now - lastErrorLoggedAt < 60_000L) {
            return;
        }
        lastErrorLoggedAt = now;
        getLogger().warning(what + "：" + error);
    }
}
