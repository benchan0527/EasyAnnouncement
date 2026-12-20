// Easyannouncement.java
package com.botamochi.easyannouncement;

import com.botamochi.easyannouncement.block.AnnounceBlock;
import com.botamochi.easyannouncement.event.PlatformSelectionEvent;
import com.botamochi.easyannouncement.item.EATab;
import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.registry.EASounds;
import com.botamochi.easyannouncement.registry.EATile;
import com.botamochi.easyannouncement.screen.EAScreenHandlers;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import com.botamochi.easyannouncement.world.AnnounceTilePositionsSavedData;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerWorldEvents;
import net.fabricmc.fabric.api.object.builder.v1.block.FabricBlockSettings;
import net.minecraft.block.Block;
import net.minecraft.block.MapColor;
import net.minecraft.block.Material;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.registry.Registry;
import net.minecraft.world.World;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class Easyannouncement implements ModInitializer {

    public static final String MOD_ID = "easyannouncement";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    // Tile positions stored per-world in SavedData, keyed by world
    private static final Map<World, AnnounceTilePositionsSavedData> savedDataCache = new ConcurrentHashMap<>();

    public static Block EA_BLOCK = new AnnounceBlock(FabricBlockSettings.of(Material.GLASS).strength(6.0f, 6.0f).mapColor(MapColor.WHITE_GRAY).nonOpaque());
    public static BlockItem EA_BLOCKITEM = new BlockItem(EA_BLOCK, new Item.Settings().group(EATab.EA));
    private MinecraftServer server;

    /**
     * Register a tile position. Always uses savedDataCache with proper null handling.
     * If savedData hasn't been created yet for this world (e.g. world loaded before
     * ServerWorldEvents.LOAD fired), creates it on-demand to avoid race conditions.
     */
    public static void registerAnnounceTilePosition(AnnounceTile tile) {
        World world = tile.getWorld();
        if (world == null || world.isClient) return;
        if (!(world instanceof ServerWorld)) return;
        ServerWorld sw = (ServerWorld) world;
        AnnounceTilePositionsSavedData data = savedDataCache.computeIfAbsent(world,
            w -> AnnounceTilePositionsSavedData.createAndLoad((ServerWorld) w));
        data.addPosition(tile.getPos());
        LOGGER.info("[EasyAnnouncement] Registered AnnounceTile at {} in world {}", tile.getPos(), world.getRegistryKey().getValue());
    }

    @Override
    public void onInitialize() {
        // ブロックとブロックアイテムの登録
        Registry.register(Registry.BLOCK, id("announce_block"), EA_BLOCK);
        Registry.register(Registry.ITEM, id("announce_block"), EA_BLOCKITEM);

        // ブロックエンティティの登録
        EATile.init();

        //スクリーンハンドラーの登録
        EAScreenHandlers.register();

        // Register default sound events (previously never called!)
        EASounds.register();

        // イベントリスナーの登録
        PlatformSelectionEvent.EVENT.register(new AnnouncePlatformSelectionListener());

        // サーバー側でパケットを受信する
        AnnounceSendToClient.register();
        AnnounceSendToClient.registerAnnouncementFinishedHandler();

        ServerWorldEvents.LOAD.register((server, world) -> {
            if (!world.isClient()) {
                savedDataCache.computeIfAbsent(world,
                    w -> AnnounceTilePositionsSavedData.createAndLoad((ServerWorld) w));
            }
        });
        ServerWorldEvents.UNLOAD.register((server, world) -> savedDataCache.remove(world));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> savedDataCache.clear());
    }

    public static Identifier id(String path) {
        return new Identifier(MOD_ID, path);
    }

    private static class AnnouncePlatformSelectionListener implements PlatformSelectionEvent.Listener { // PlatformSelectionEvent.Listener を実装
        @Override
        public void onPlatformSelected(net.minecraft.util.math.BlockPos pos, java.util.List<mtr.data.Platform> selectedPlatforms, int delaySeconds) { // メソッド名を修正
            LOGGER.info("Selected platforms: " + selectedPlatforms + ", Delay: " + delaySeconds + " seconds, BlockPos: " + pos);
        }
    }

    // Legacy: register without world context (only for downward compatibility, prefer AnnounceTile-based registration)
    public static void registerAnnounceTilePosition(BlockPos pos) {
        // No longer functional - use registerAnnounceTilePosition(AnnounceTile) instead
    }

    public static void unregisterAnnounceTilePosition(World world, BlockPos pos) {
        if (world == null || world.isClient) return;
        AnnounceTilePositionsSavedData data = savedDataCache.get(world);
        if (data != null) {
            data.removePosition(pos);
            LOGGER.info("[EasyAnnouncement] Unregistered AnnounceTile at {}", pos);
        }
    }
}