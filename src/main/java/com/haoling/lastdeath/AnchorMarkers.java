package com.haoling.lastdeath;

import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.BlueMapWorld;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import mekanism.api.Upgrade;
import mekanism.common.tile.TileEntityTeleporter;
import mekanism.common.tile.base.TileEntityMekanism;
import mekanism.common.tile.machine.TileEntityDigitalMiner;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * アンカーアップグレードが入った Mekanism のデジタルマイナーとテレポーターの位置を BlueMap に表示する。
 * アンカーが入っているとチャンクがロードされ続けるので、ロード中のチャンクを定期的に走査して拾う。
 * 状態は保存せず、毎回ワールドの実際の状態から作り直す。
 */
final class AnchorMarkers {
    private static final Logger LOGGER = LoggerFactory.getLogger("lastdeath");
    private static final int SCAN_INTERVAL_TICKS = 200; // 10 秒

    private static final String MINER_SET = "anchored-miner";
    private static final String TELEPORTER_SET = "anchored-teleporter";

    /** 表示する 1 台分の情報。 */
    private record Entry(String kind, String dimension, BlockPos pos, String owner, String extra) {
        String id() {
            return kind + "|" + dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ();
        }
    }

    private final Map<ResourceKey<net.minecraft.world.level.Level>, Map<Long, LevelChunk>> chunks = new HashMap<>();
    private volatile MinecraftServer server;
    private volatile BlueMapAPI api;
    private String lastSignature = "";
    private int tick;

    AnchorMarkers() {
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, e -> server = e.getServer());
        NeoForge.EVENT_BUS.addListener(ServerStoppingEvent.class, e -> {
            server = null;
            chunks.clear();
        });
        NeoForge.EVENT_BUS.addListener(ChunkEvent.Load.class, e -> track(e.getLevel(), e.getChunk(), true));
        NeoForge.EVENT_BUS.addListener(ChunkEvent.Unload.class, e -> track(e.getLevel(), e.getChunk(), false));
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> {
            if (++tick % SCAN_INTERVAL_TICKS == 0) refresh(false);
        });
        BlueMapAPI.onEnable(a -> {
            api = a;
            refresh(true);
        });
        BlueMapAPI.onDisable(a -> api = null);
    }

    private void track(LevelAccessor level, ChunkAccess chunk, boolean loaded) {
        if (!(level instanceof ServerLevel sl) || !(chunk instanceof LevelChunk lc)) return;
        Map<Long, LevelChunk> map = chunks.computeIfAbsent(sl.dimension(), k -> new HashMap<>());
        long key = ChunkPos.asLong(lc.getPos().x, lc.getPos().z);
        if (loaded) map.put(key, lc);
        else map.remove(key);
    }

    /** ロード中チャンクの中から、アンカー入りのマイナーとテレポーターを集める。 */
    private List<Entry> scan() {
        List<Entry> found = new ArrayList<>();
        for (Map.Entry<ResourceKey<net.minecraft.world.level.Level>, Map<Long, LevelChunk>> en : chunks.entrySet()) {
            String dim = en.getKey().location().toString();
            for (LevelChunk chunk : en.getValue().values()) {
                for (BlockEntity be : chunk.getBlockEntities().values()) {
                    if (be.isRemoved()) continue;
                    String kind;
                    if (be instanceof TileEntityDigitalMiner) kind = MINER_SET;
                    else if (be instanceof TileEntityTeleporter) kind = TELEPORTER_SET;
                    else continue;
                    TileEntityMekanism tile = (TileEntityMekanism) be;
                    if (!tile.getComponent().isUpgradeInstalled(Upgrade.ANCHOR)) continue;
                    String owner = tile.getOwnerName();
                    String extra = "";
                    if (be instanceof TileEntityDigitalMiner miner) {
                        extra = (miner.getActive() ? "稼働中" : "停止中")
                                + " / 半径 " + miner.getRadius() + " / Y " + miner.getMinY() + "〜" + miner.getMaxY();
                    }
                    found.add(new Entry(kind, dim, be.getBlockPos().immutable(), owner, extra));
                }
            }
        }
        return found;
    }

    private void refresh(boolean force) {
        BlueMapAPI a = api;
        MinecraftServer s = server;
        if (a == null || s == null) return;
        try {
            List<Entry> entries = scan();
            // 順序に依存しない形で変化を判定し、変わっていなければ BlueMap を触らない
            TreeMap<String, Entry> sorted = new TreeMap<>();
            for (Entry en : entries) sorted.put(en.id(), en);
            String signature = sorted.values().toString();
            if (!force && signature.equals(lastSignature)) return;
            lastSignature = signature;
            for (BlueMapMap map : a.getMaps()) {
                MarkerSet miners = set(map, MINER_SET, "アンカー付きデジタルマイナー");
                MarkerSet teleporters = set(map, TELEPORTER_SET, "アンカー付きテレポーター");
                miners.getMarkers().clear();
                teleporters.getMarkers().clear();
                for (Entry en : sorted.values()) {
                    if (!isSameWorld(a, s, map, en.dimension())) continue;
                    boolean miner = en.kind().equals(MINER_SET);
                    String title = miner ? "アンカー付きデジタルマイナー" : "アンカー付きテレポーター";
                    String owner = en.owner() == null || en.owner().isEmpty() ? "不明" : en.owner();
                    StringBuilder detail = new StringBuilder("<b>").append(title).append("</b><br>所有者: ")
                            .append(escape(owner)).append("<br>")
                            .append(String.format("X %d / Y %d / Z %d", en.pos().getX(), en.pos().getY(), en.pos().getZ()));
                    if (!en.extra().isEmpty()) detail.append("<br>").append(escape(en.extra()));
                    POIMarker marker = POIMarker.builder()
                            .label(title + "（" + owner + "）")
                            .detail(detail.toString())
                            .position(en.pos().getX() + 0.5, en.pos().getY() + 0.5, en.pos().getZ() + 0.5)
                            .build();
                    (miner ? miners : teleporters).put(en.id(), marker);
                }
            }
        } catch (RuntimeException ex) {
            LOGGER.error("アンカー付き機械のマーカー更新に失敗しました", ex);
        }
    }

    private static MarkerSet set(BlueMapMap map, String id, String label) {
        return map.getMarkerSets().computeIfAbsent(id,
                k -> MarkerSet.builder().label(label).toggleable(true).defaultHidden(false).build());
    }

    private static boolean isSameWorld(BlueMapAPI a, MinecraftServer s, BlueMapMap map, String dimension) {
        ResourceLocation id = ResourceLocation.tryParse(dimension);
        ServerLevel level = id == null ? null : s.getLevel(ResourceKey.create(Registries.DIMENSION, id));
        BlueMapWorld world = level == null ? null : a.getWorld(level).orElse(null);
        return world != null && world.equals(map.getWorld());
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
