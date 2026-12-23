package com.haoling.lastdeath;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.BlueMapWorld;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * プレイヤーごとに「最後に死んだ地点」を BlueMap のマーカーとして表示する、サーバー専用 mod。
 * 記録はワールドフォルダの lastdeath.json に保存し、再起動後も保持する。
 */
@Mod(value = LastDeathMod.MOD_ID, dist = Dist.DEDICATED_SERVER)
public class LastDeathMod {
    public static final String MOD_ID = "lastdeath";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static final String SET_ID = "lastdeath";
    private static final String SET_LABEL = "最後の死亡地点";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type DATA_TYPE = new TypeToken<LinkedHashMap<String, DeathRecord>>() {}.getType();
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final ZoneId ZONE = ZoneId.of("Asia/Tokyo");

    /** 1 人分の記録。Gson でそのまま読み書きする。 */
    static final class DeathRecord {
        String name;
        String dimension;
        double x;
        double y;
        double z;
        long time;
    }

    private final Map<String, DeathRecord> records = new LinkedHashMap<>();
    private volatile MinecraftServer server;
    private volatile BlueMapAPI api;

    public LastDeathMod() {
        new AnchorMarkers();
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, this::onServerStarted);
        NeoForge.EVENT_BUS.addListener(ServerStoppingEvent.class, e -> server = null);
        NeoForge.EVENT_BUS.addListener(LivingDeathEvent.class, this::onDeath);
        // BlueMap の起動・再読み込みのたびにマーカーを作り直す
        BlueMapAPI.onEnable(a -> {
            api = a;
            refreshAll();
        });
        BlueMapAPI.onDisable(a -> api = null);
    }

    private Path dataFile(MinecraftServer s) {
        return s.getWorldPath(LevelResource.ROOT).resolve("lastdeath.json");
    }

    private void onServerStarted(ServerStartedEvent e) {
        MinecraftServer s = e.getServer();
        synchronized (records) {
            records.clear();
            Path file = dataFile(s);
            if (Files.exists(file)) {
                try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    Map<String, DeathRecord> loaded = GSON.fromJson(r, DATA_TYPE);
                    if (loaded != null) records.putAll(loaded);
                } catch (IOException | RuntimeException ex) {
                    LOGGER.error("lastdeath.json を読めませんでした", ex);
                }
            }
        }
        server = s;
        refreshAll();
    }

    private void onDeath(LivingDeathEvent e) {
        if (!(e.getEntity() instanceof ServerPlayer player)) return;
        MinecraftServer s = server;
        if (s == null) return;
        DeathRecord rec = new DeathRecord();
        rec.name = player.getGameProfile().getName();
        rec.dimension = player.level().dimension().location().toString();
        rec.x = player.getX();
        rec.y = player.getY();
        rec.z = player.getZ();
        rec.time = System.currentTimeMillis();
        synchronized (records) {
            records.put(player.getUUID().toString(), rec);
            save(s);
        }
        refreshAll();
    }

    private void save(MinecraftServer s) {
        try (Writer w = Files.newBufferedWriter(dataFile(s), StandardCharsets.UTF_8)) {
            GSON.toJson(records, DATA_TYPE, w);
        } catch (IOException ex) {
            LOGGER.error("lastdeath.json を保存できませんでした", ex);
        }
    }

    private void refreshAll() {
        BlueMapAPI a = api;
        MinecraftServer s = server;
        if (a == null || s == null) return;
        try {
            synchronized (records) {
                for (BlueMapMap map : a.getMaps()) {
                    MarkerSet set = map.getMarkerSets().computeIfAbsent(SET_ID,
                            k -> MarkerSet.builder().label(SET_LABEL).toggleable(true).defaultHidden(false).build());
                    for (Map.Entry<String, DeathRecord> en : records.entrySet()) {
                        applyMarker(a, s, map, set, en.getKey(), en.getValue());
                    }
                }
            }
        } catch (RuntimeException ex) {
            LOGGER.error("BlueMap マーカーの更新に失敗しました", ex);
        }
    }

    private void applyMarker(BlueMapAPI a, MinecraftServer s, BlueMapMap map, MarkerSet set, String uuid, DeathRecord r) {
        ResourceLocation dimId = ResourceLocation.tryParse(r.dimension);
        ServerLevel level = dimId == null ? null : s.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
        BlueMapWorld world = level == null ? null : a.getWorld(level).orElse(null);
        if (world == null || !world.equals(map.getWorld())) {
            set.remove(uuid); // 別のディメンションのマップには出さない
            return;
        }
        String when = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(r.time), ZONE).format(TIME_FORMAT);
        String detail = "<b>" + escape(r.name) + "</b> の最後の死亡地点<br>"
                + String.format("X %.0f / Y %.0f / Z %.0f", r.x, r.y, r.z) + "<br>" + when + " (JST)";
        POIMarker marker = POIMarker.builder()
                .label(r.name + " の死亡地点")
                .detail(detail)
                .position(r.x, r.y, r.z)
                .build();
        set.put(uuid, marker);
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
