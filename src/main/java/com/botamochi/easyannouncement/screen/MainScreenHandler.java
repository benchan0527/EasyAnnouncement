package com.botamochi.easyannouncement.screen;

import com.botamochi.easyannouncement.tile.AnnounceTile;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.ScreenHandlerType;

public class MainScreenHandler extends ScreenHandler {
    private final AnnounceTile blockEntity;

    public MainScreenHandler(int syncId, PlayerInventory playerInventory, AnnounceTile blockEntity) {
        super(EAScreenHandlers.MAIN_SCREEN_HANDLER, syncId);
        this.blockEntity = blockEntity;
    }

    public AnnounceTile getBlockEntity() {
        return blockEntity;
    }

    @Override
    public boolean canUse(PlayerEntity player) {
        if (blockEntity == null || blockEntity.isRemoved()) {
            return false;
        }
        if (player == null) {
            return true;
        }
        if (blockEntity.getWorld() != null && blockEntity.getWorld().getBlockEntity(blockEntity.getPos()) != blockEntity) {
            return false;
        }
        return AnnounceTile.isUsableAt(blockEntity, player.getX(), player.getY(), player.getZ());
    }

    @Override
    public ItemStack quickMove(PlayerEntity player, int index) {
        return ItemStack.EMPTY;
    }
}
