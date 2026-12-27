package io.yinwu.tps;

import io.canvasmc.canvas.region.RegionTickData;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityTypeTest;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.CommandSender;
import org.bukkit.command.SimpleCommandMap;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * YinwuTps —— 把 Folia/Canvas 内置的 {@code /tps} 接管为中文性能报告。
 *
 * <p>为什么需要它：Canvas 的 {@code /tps}（{@code io.papermc.paper.threadedregions.commands.CommandServerHealth}）
 * 文案全部硬编码在服务端 jar 里，没有任何配置文件可改。这里通过
 * {@link SimpleCommandMap#getKnownCommands()} 把命令表里的 {@code tps} 条目换成我们自己的实现。
 *
 * <p>数据来源：{@code ServerLevel.regioniser.computeForAllRegions(...)} + Canvas 的
 * {@link RegionTickData}（每个 tick 区域独立统计）。刚创建/从未 tick 的区域没有 15 秒报告，
 * Canvas 的取值方法会直接 NPE —— 必须自己兜住（{@link #safeMetric}）。
 *
 * <p>实体按区块只扫描一次（先建 区块 → 区域 索引），避免"每个区域扫一遍全服实体"。
 */
public final class YinwuTps extends JavaPlugin {

    private int topRegions = 7;
    private Command previousTps;
    private TpsReportCommand installed;
    private Map<String, Command> commands;
    private record Request(CommandSender sender, String mode) {}
    private final List<Request> pending = new ArrayList<>();

    @Override
    public void onDisable() {
        synchronized (pending) {
            pending.clear();
        }
        // 后续有别的插件接管时，保留它注册的命令。
        if (commands != null && installed != null) {
            if (previousTps == null) commands.remove("tps", installed);
            else commands.replace("tps", installed, previousTps);
        }
        commands = null;
        previousTps = null;
        installed = null;
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        topRegions = Math.max(1, getConfig().getInt("top-regions", 7));
        installTpsOverride();
    }

    private void installTpsOverride() {
        try {
            CommandMap commandMap = Bukkit.getServer().getCommandMap();
            if (!(commandMap instanceof SimpleCommandMap simple)) {
                getLogger().warning("命令表不是 SimpleCommandMap，无法接管 /tps");
                return;
            }
            TpsReportCommand command = new TpsReportCommand(this);
            command.setPermission("bukkit.command.tps");
            commands = simple.getKnownCommands();
            previousTps = commands.put("tps", command);
            installed = command;
            getLogger().info("已接管 /tps：输出中文性能报告（支持 /tps server|region）");
        } catch (Throwable throwable) {
            getLogger().warning("/tps 接管失败: " + throwable);
        }
    }

    boolean runReport(CommandSender sender, String[] args) {
        String mode = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "all";
        // 汇合在同一次全局调度前收到的请求，不跨批次缓存结果。
        synchronized (pending) {
            pending.add(new Request(sender, mode));
            if (pending.size() == 1) {
                try {
                    Bukkit.getGlobalRegionScheduler().run(this, task -> servePending());
                } catch (RuntimeException error) {
                    pending.clear();
                    throw error;
                }
            }
        }
        return true;
    }

    private void servePending() {
        List<Request> requests;
        synchronized (pending) {
            requests = List.copyOf(pending);
            pending.clear();
        }
        if (requests.isEmpty()) return;
        List<RegionInfo> regions;
        try {
            regions = collect(requests.stream().anyMatch(r -> !r.mode().equals("server")));
        } catch (RuntimeException error) {
            getLogger().warning("区域采样失败 " + error);
            for (Request request : requests) request.sender().sendMessage(Component.text("区域采样失败，请稍后再试。", NamedTextColor.RED));
            return;
        }
        Map<String, List<Component>> reports = new HashMap<>();
        for (Request request : requests) {
            try {
                for (Component line : reports.computeIfAbsent(request.mode(), mode -> buildReport(mode, regions))) {
                    request.sender().sendMessage(line);
                }
            } catch (RuntimeException error) {
                getLogger().warning("发送报告失败 " + error);
            }
        }
    }

    // ------------------------------------------------------------------ 采样

    private List<RegionInfo> collect(boolean details) {
        List<RegionInfo> regions = new ArrayList<>();
        for (World world : Bukkit.getWorlds()) {
            ServerLevel level = serverLevel(world);
            if (level == null) {
                continue;
            }
            String worldName = world.getName();

            // 1) 区域骨架 + 区块 → 区域 索引
            List<MutableRegion> skeletons = new ArrayList<>();
            Map<Long, Integer> chunkToRegion = new HashMap<>();
            level.regioniser.computeForAllRegions(region -> {
                long[] owned = region.getOwnedPackedChunkPositions();
                if (owned == null || owned.length == 0) {
                    return;
                }
                Set<Long> cells = new HashSet<>();
                for (long packed : owned) {
                    cells.add(packed);
                }
                MutableRegion info = new MutableRegion();
                info.world = worldName;
                info.chunks = cells.size();
                RegionTickData data = region.getData();
                info.mspt = safeMetric(data, RegionTickData.Frame._15_SECONDS, RegionTickData::getMSPT);
                info.tps = safeMetric(data, RegionTickData.Frame._15_SECONDS, RegionTickData::getTPS);
                info.util = safeMetric(data, RegionTickData.Frame._15_SECONDS, RegionTickData::getUtilization) * 100.0D;
                ChunkPos center = region.getCenterChunk();
                info.centerX = center == null ? 0 : center.getMinBlockX();
                info.centerZ = center == null ? 0 : center.getMinBlockZ();
                int index = skeletons.size();
                skeletons.add(info);
                for (long cell : cells) {
                    chunkToRegion.put(cell, index);
                }
            });
            if (skeletons.isEmpty()) {
                continue;
            }

            // 摘要不需要玩家分布、悬停详情或实体排行。
            if (details) for (ServerPlayer online : level.players()) {
                Integer index = chunkToRegion.get(packChunk(online.getBlockX() >> 4, online.getBlockZ() >> 4));
                if (index == null) {
                    continue;
                }
                MutableRegion info = skeletons.get(index);
                if (online.getClass() != ServerPlayer.class) {
                    info.bots++;
                } else {
                    info.realPlayers++;
                }
                if (info.playersY == null) {
                    info.playersY = online.getBlockY();
                }
            }

            // 3) 实体：一次遍历（同时统计类型）
            for (Entity entity : level.getEntities(EntityTypeTest.forClass(Entity.class), candidate -> true)) {
                Integer index = chunkToRegion.get(packChunk(entity.getBlockX() >> 4, entity.getBlockZ() >> 4));
                if (index == null) {
                    continue;
                }
                MutableRegion info = skeletons.get(index);
                info.entities++;
                if (details) info.entityTypes.merge(entityKey(entity), 1, Integer::sum);
            }

            for (MutableRegion skeleton : skeletons) {
                regions.add(skeleton.toInfo(details));
            }
        }
        return regions;
    }

    // ------------------------------------------------------------------ 组装

    private List<Component> buildReport(String mode, List<RegionInfo> regions) {
        List<Component> lines = new ArrayList<>();
        boolean showServer = !mode.equals("region");
        boolean showRegions = !mode.equals("server");

        if (showServer) {
            Runtime runtime = Runtime.getRuntime();
            long usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L);
            long maxMb = runtime.maxMemory() / (1024L * 1024L);
            long uptimeSeconds = ManagementFactory.getRuntimeMXBean().getUptime() / 1000L;
            long totalChunks = regions.stream().mapToLong(RegionInfo::chunks).sum();
            long totalEntities = regions.stream().mapToLong(RegionInfo::entities).sum();
            double totalUtil = regions.stream().mapToDouble(RegionInfo::util).sum();
            int threads = Runtime.getRuntime().availableProcessors();
            double minTps = regions.stream().mapToDouble(RegionInfo::tps).min().orElse(20.0D);
            double avgTps = regions.stream().mapToDouble(RegionInfo::tps).average().orElse(20.0D);
            double maxTps = regions.stream().mapToDouble(RegionInfo::tps).max().orElse(20.0D);
            double maxMspt = regions.stream().mapToDouble(RegionInfo::mspt).max().orElse(0.0D);
            double avgMspt = regions.stream().mapToDouble(RegionInfo::mspt).average().orElse(0.0D);
            double minMspt = regions.stream().mapToDouble(RegionInfo::mspt).min().orElse(0.0D);

            double memPercent = maxMb == 0 ? 0.0D : usedMb * 100.0D / maxMb;
            lines.add(Component.text("==== 服务器性能报告 ", NamedTextColor.GOLD)
                    .append(Component.text("(运行时间: " + formatUptime(uptimeSeconds) + ")", NamedTextColor.GRAY)));
            lines.add(label("在线玩家: ")
                    .append(Component.text(Bukkit.getOnlinePlayers().size(), NamedTextColor.WHITE))
                    .append(label("   内存: "))
                    .append(Component.text(usedMb + "/" + maxMb + " MB ("
                            + String.format(Locale.ROOT, "%.1f%%", memPercent) + ")", memColor(memPercent))));
            lines.add(label("线程区域: ")
                    .append(Component.text(regions.size(), NamedTextColor.WHITE))
                    .append(label("   加载区块: "))
                    .append(Component.text(totalChunks, NamedTextColor.WHITE))
                    .append(label("   实体总数: "))
                    .append(Component.text(totalEntities, NamedTextColor.WHITE)));
            lines.add(Component.text("线程利用率: ", NamedTextColor.GRAY)
                    .append(Component.text(String.format(Locale.ROOT, "%.1f%% / %.1f%%",
                            totalUtil, threads * 100.0D), utilColor(totalUtil / Math.max(1, threads)))));
            lines.add(label("TPS  最低/平均/最高: ")
                    .append(Component.text(String.format(Locale.ROOT, "%.2f", minTps), tpsColor(minTps)))
                    .append(Component.text(" / ", NamedTextColor.DARK_GRAY))
                    .append(Component.text(String.format(Locale.ROOT, "%.2f", avgTps), tpsColor(avgTps)))
                    .append(Component.text(" / ", NamedTextColor.DARK_GRAY))
                    .append(Component.text(String.format(Locale.ROOT, "%.2f", maxTps), tpsColor(maxTps))));
            lines.add(label("MSPT 最高/平均/最低: ")
                    .append(Component.text(String.format(Locale.ROOT, "%.2f", maxMspt), msptColor(maxMspt)))
                    .append(Component.text(" / ", NamedTextColor.DARK_GRAY))
                    .append(Component.text(String.format(Locale.ROOT, "%.2f", avgMspt), msptColor(avgMspt)))
                    .append(Component.text(" / ", NamedTextColor.DARK_GRAY))
                    .append(Component.text(String.format(Locale.ROOT, "%.2f", minMspt), msptColor(minMspt))));
            for (World world : Bukkit.getWorlds()) {
                List<RegionInfo> worldRegions = regions.stream()
                        .filter(info -> info.world.equals(world.getName())).toList();
                if (worldRegions.isEmpty()) {
                    continue;
                }
                lines.add(label("  " + world.getName() + ": ")
                        .append(Component.text(worldRegions.size() + " 区域 · 平均 TPS "
                                + String.format(Locale.ROOT, "%.2f", worldRegions.stream()
                                .mapToDouble(RegionInfo::tps).average().orElse(20.0D))
                                + " · 使用率 " + String.format(Locale.ROOT, "%.1f%%",
                                worldRegions.stream().mapToDouble(RegionInfo::util).sum()), NamedTextColor.GRAY)));
            }
        }

        if (showRegions) {
            lines.add(Component.text("---- 负载最高的 " + topRegions + " 个区域 ----", NamedTextColor.GOLD));
            regions.stream()
                    .sorted(Comparator.comparingDouble(RegionInfo::util).reversed())
                    .limit(topRegions)
                    .forEach(info -> lines.add(regionLine(info)));
        }
        return lines;
    }

    private Component regionLine(RegionInfo info) {
        String players = "玩家 " + info.realPlayers + (info.bots > 0 ? "（假人 " + info.bots + "）" : "");
        Component hover = Component.text("区域内实体前 10", NamedTextColor.GOLD);
        for (Map.Entry<String, Integer> entry : info.topEntities) {
            hover = hover.append(Component.text("\n - ", NamedTextColor.GRAY))
                    .append(Component.translatable(entry.getKey(), NamedTextColor.WHITE))
                    .append(Component.text(" x " + entry.getValue(), NamedTextColor.GRAY));
        }
        return Component.text("[" + info.world + " " + info.centerX + "," + info.centerZ + "] ", NamedTextColor.WHITE)
                .append(Component.text(String.format(Locale.ROOT, "%.1f%%", info.util), utilColor(info.util)))
                .append(Component.text(String.format(Locale.ROOT, " · %.2fms", info.mspt), msptColor(info.mspt)))
                .append(Component.text(String.format(Locale.ROOT, " · TPS %.2f", info.tps), tpsColor(info.tps)))
                .append(Component.text(String.format(Locale.ROOT, " · 区块 %d · %s · 实体 %d",
                        info.chunks, players, info.entities), NamedTextColor.GRAY))

                .hoverEvent(HoverEvent.showText(hover));
    }

    // ------------------------------------------------------------------ 工具

    private static Component label(String text) {
        return Component.text(text, NamedTextColor.AQUA);
    }

    /** TPS 颜色：20 绿、19 黄绿、18 黄、<18 红。 */
    private static NamedTextColor tpsColor(double tps) {
        if (tps < 18.0D) {
            return NamedTextColor.RED;
        }
        if (tps < 19.0D) {
            return NamedTextColor.GOLD;
        }
        if (tps < 19.9D) {
            return NamedTextColor.YELLOW;
        }
        return NamedTextColor.GREEN;
    }

    /** MSPT 颜色：<20 绿、<35 黄、<50 金、>=50 红。 */
    private static NamedTextColor msptColor(double mspt) {
        if (mspt >= 50.0D) {
            return NamedTextColor.RED;
        }
        if (mspt >= 35.0D) {
            return NamedTextColor.GOLD;
        }
        if (mspt >= 20.0D) {
            return NamedTextColor.YELLOW;
        }
        return NamedTextColor.GREEN;
    }

    /** 内存颜色：<70% 绿、<85% 黄、>=85% 红。 */
    private static NamedTextColor memColor(double percent) {
        if (percent >= 85.0D) {
            return NamedTextColor.RED;
        }
        if (percent >= 70.0D) {
            return NamedTextColor.YELLOW;
        }
        return NamedTextColor.GREEN;
    }
    private static String formatUptime(long seconds) {
        long hours = seconds / 3600L;
        long minutes = (seconds % 3600L) / 60L;
        long secs = seconds % 60L;
        return hours + "时 " + minutes + "分 " + secs + "秒";
    }

    private static NamedTextColor utilColor(double utilPercent) {
        if (utilPercent >= 90.0D) {
            return NamedTextColor.RED;
        }
        if (utilPercent >= 70.0D) {
            return NamedTextColor.GOLD;
        }
        if (utilPercent >= 40.0D) {
            return NamedTextColor.YELLOW;
        }
        return NamedTextColor.GREEN;
    }

    private static long packChunk(int chunkX, int chunkZ) {
        return ((long) chunkX & 0xFFFFFFFFL) | (((long) chunkZ & 0xFFFFFFFFL) << 32);
    }

    /** 实体类型的翻译键（如 {@code entity.minecraft.villager}），客户端会显示为中文。 */
    private static String entityKey(Entity entity) {
        EntityType<?> type = entity.getType();
        try {
            var key = BuiltInRegistries.ENTITY_TYPE.getKey(type);
            return "entity." + key.getNamespace() + "." + key.getPath();
        } catch (Throwable throwable) {
            return type.toString();
        }
    }

    private static ServerLevel serverLevel(World world) {
        try {
            return (ServerLevel) world.getClass().getMethod("getHandle").invoke(world);
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static double safeMetric(RegionTickData data, RegionTickData.Frame frame,
                                     java.util.function.ToDoubleBiFunction<RegionTickData, RegionTickData.Frame> metric) {
        if (data == null) {
            return 0.0D;
        }
        try {
            double value = metric.applyAsDouble(data, frame);
            return Double.isFinite(value) ? value : 0.0D;
        } catch (Throwable ignored) {
            return 0.0D;
        }
    }

    private record RegionInfo(String world, double mspt, double tps, double util,
                              int chunks, int realPlayers, int bots, int entities,
                              int centerX, int centerY, int centerZ,
                              List<Map.Entry<String, Integer>> topEntities) {
    }

    /** 采样期的可变累加器。 */
    private static final class MutableRegion {
        String world;
        double mspt;
        double tps;
        double util;
        int chunks;
        int realPlayers;
        int bots;
        int entities;
        Integer playersY;
        int centerX;
        int centerZ;
        final Map<String, Integer> entityTypes = new HashMap<>();

        RegionInfo toInfo(boolean details) {
            List<Map.Entry<String, Integer>> top = !details ? List.of() : entityTypes.entrySet().stream()
                    .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                    .limit(10)
                    .toList();
            return new RegionInfo(world, mspt, tps, util, chunks, realPlayers, bots, entities,
                    centerX, playersY == null ? 64 : playersY, centerZ, top);
        }
    }
}

/** /tps 的中文实现：替换命令表里的同名命令，权限仍用 bukkit.command.tps。 */
final class TpsReportCommand extends Command {

    private final YinwuTps plugin;

    TpsReportCommand(YinwuTps plugin) {
        super("tps", "中文服务器性能报告", "/<command> [server|region]", java.util.List.of());
        this.plugin = plugin;
    }

    @Override
    public boolean execute(CommandSender sender, String commandLabel, String[] args) {
        if (!testPermission(sender)) {
            return true;
        }
        return plugin.runReport(sender, args);
    }

    @Override
    public java.util.List<String> tabComplete(CommandSender sender, String alias, String[] args) {
        if (args.length <= 1) {
            return java.util.List.of("server", "region");
        }
        return java.util.List.of();
    }
}
