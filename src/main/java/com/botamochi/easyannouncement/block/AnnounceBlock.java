package com.botamochi.easyannouncement.block;

import com.botamochi.easyannouncement.Easyannouncement;
import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import net.minecraft.block.BlockRenderType;
import net.minecraft.block.BlockState;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.NamedScreenHandlerFactory;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.world.World;
import net.minecraft.block.BlockWithEntity;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityTicker;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.util.math.BlockPos;
import net.minecraft.entity.player.PlayerEntity;

import com.botamochi.easyannouncement.tile.AnnounceTile;
import com.botamochi.easyannouncement.registry.EATile;

public class AnnounceBlock extends BlockWithEntity {
    public AnnounceBlock(Settings settings) {
        super(settings);
    }

    @Override
    public BlockRenderType getRenderType(BlockState state) {
        return BlockRenderType.MODEL;
    }

    @Override
    public ActionResult onUse(BlockState state, World world, BlockPos pos, PlayerEntity player, Hand hand, BlockHitResult hit) {
        if (!world.isClient) {
            NamedScreenHandlerFactory screenHandlerFactory = state.createScreenHandlerFactory(world, pos);
            if (screenHandlerFactory != null) {
                player.openHandledScreen(screenHandlerFactory);
            }
        }
        return ActionResult.SUCCESS;
    }

    @Override
    public BlockEntity createBlockEntity(BlockPos pos, BlockState state) {
        // Tile registration is handled in AnnounceTile.setWorld() after super() sets the world reference.
        // No need to register here.
        return new AnnounceTile(pos, state);
    }

    // BlockEntity が削除されるときに呼ばれる
    @Override
    public void onBreak(World world, BlockPos pos, BlockState state, PlayerEntity player) {
        BlockEntity blockEntity = world.getBlockEntity(pos);
        if (blockEntity instanceof AnnounceTile) {
            Easyannouncement.unregisterAnnounceTilePosition(world, pos);
        }
        super.onBreak(world, pos, state, player);
    }

    @Override
    public void onStateReplaced(BlockState state, World world, BlockPos pos, BlockState newState, boolean moved) {
        if (!state.isOf(newState.getBlock())) {
            if (!world.isClient() && world instanceof ServerWorld serverWorld) {
                Easyannouncement.unregisterAnnounceTilePosition(world, pos);
                AnnounceSendToClient.broadcastRemoveBlock(serverWorld, pos);
            }
            super.onStateReplaced(state, world, pos, newState, moved);
        }
    }

    @Override
    public void onPlaced(World world, BlockPos pos, BlockState state, LivingEntity placer, ItemStack itemStack) {
        super.onPlaced(world, pos, state, placer, itemStack);
        if (!world.isClient() && world.getBlockEntity(pos) instanceof AnnounceTile tile) {
            tile.onBlockPlaced();
        }
    }

    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(World world, BlockState state, BlockEntityType<T> type) {
        return world.isClient ? null : checkType(type, EATile.EA_BLOCK_TILE, (world1, pos, state1, be) -> be.tick(world1, pos, state1));
    }
}
