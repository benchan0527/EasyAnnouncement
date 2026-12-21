package com.botamochi.easyannouncement.screen;

import com.botamochi.easyannouncement.tile.AnnounceTile;
import net.fabricmc.fabric.api.screenhandler.v1.ScreenHandlerRegistry;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.registry.Registries;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.util.Identifier;

public class EAScreenHandlers {
    public static ScreenHandlerType<MainScreenHandler> MAIN_SCREEN_HANDLER;

    public static void register() {
        MAIN_SCREEN_HANDLER = ScreenHandlerRegistry.registerExtended(
                new Identifier("easyannouncement", "main_screen_handler"),
                (syncId, inventory, buf) -> {
                    net.minecraft.util.math.BlockPos pos = buf.readBlockPos();
                    boolean needsLegacy = buf.readableBytes() >= 1 && buf.readBoolean();
                    BlockEntity be = inventory.player.getWorld().getBlockEntity(pos);
                    if (be instanceof AnnounceTile tile) {
                        return new MainScreenHandler(syncId, inventory, tile);
                    }
                    AnnounceTile fallback = new AnnounceTile(pos, inventory.player.getWorld().getBlockState(pos));
                    return new MainScreenHandler(syncId, inventory, fallback);
                }
        );
    }
}
