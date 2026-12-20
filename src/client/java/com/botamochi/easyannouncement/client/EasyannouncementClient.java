package com.botamochi.easyannouncement.client;

import com.botamochi.easyannouncement.Easyannouncement;
import com.botamochi.easyannouncement.screen.EAScreenHandlers;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.blockrenderlayer.v1.BlockRenderLayerMap;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.screenhandler.v1.ScreenRegistry;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.text.Text;
import net.minecraft.util.math.MathHelper;

public class EasyannouncementClient implements ClientModInitializer {

    private static int[] firstPosition = null;
    private static int[] secondPosition = null;

    @Override
    public void onInitializeClient() {
        BlockRenderLayerMap.INSTANCE.putBlock(Easyannouncement.EA_BLOCK, RenderLayer.getTranslucent());
        ScreenRegistry.register(EAScreenHandlers.MAIN_SCREEN_HANDLER, MainScreen::new);
        AnnounceReceiveFromServer.register();

        // Stop all active sound threads & clear state on disconnect/world leave
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            AnnounceReceiveFromServer.stopAllAnnouncements();
        });

        registerCommands();
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("ea1")
                .executes(context -> {
                    MinecraftClient client = MinecraftClient.getInstance();
                    if (client.player != null) {
                        int x = MathHelper.floor(client.player.getX());
                        int y = MathHelper.floor(client.player.getY());
                        int z = MathHelper.floor(client.player.getZ());
                        firstPosition = new int[]{x, y, z};
                        client.player.sendMessage(Text.literal("First position set: " + x + ", " + y + ", " + z), true);
                        if (secondPosition != null) {
                            copyToClipboard(client, firstPosition, secondPosition);
                        }
                    }
                    return 1;
                })
            );

            dispatcher.register(ClientCommandManager.literal("ea2")
                .executes(context -> {
                    MinecraftClient client = MinecraftClient.getInstance();
                    if (client.player != null) {
                        int x = MathHelper.floor(client.player.getX());
                        int y = MathHelper.floor(client.player.getY());
                        int z = MathHelper.floor(client.player.getZ());
                        secondPosition = new int[]{x, y, z};
                        client.player.sendMessage(Text.literal("Second position set: " + x + ", " + y + ", " + z), true);
                        if (firstPosition != null) {
                            copyToClipboard(client, firstPosition, secondPosition);
                        }
                    }
                    return 1;
                })
            );

            dispatcher.register(ClientCommandManager.literal("eaclip")
                .executes(context -> {
                    MinecraftClient client = MinecraftClient.getInstance();
                    if (firstPosition != null && secondPosition != null) {
                        copyToClipboard(client, firstPosition, secondPosition);
                    } else if (client.player != null) {
                        client.player.sendMessage(Text.literal("Set both positions first with /ea1 and /ea2"), true);
                    }
                    return 1;
                })
            );

            dispatcher.register(ClientCommandManager.literal("eaclear")
                .executes(context -> {
                    MinecraftClient client = MinecraftClient.getInstance();
                    firstPosition = null;
                    secondPosition = null;
                    if (client.player != null) {
                        client.player.sendMessage(Text.literal("Positions cleared"), true);
                    }
                    return 1;
                })
            );
        });
    }

    private void copyToClipboard(MinecraftClient client, int[] pos1, int[] pos2) {
        if (client.player == null) return;

        int startX = Math.min(pos1[0], pos2[0]);
        int startY = Math.min(pos1[1], pos2[1]);
        int startZ = Math.min(pos1[2], pos2[2]);
        int endX = Math.max(pos1[0], pos2[0]);
        int endY = Math.max(pos1[1], pos2[1]);
        int endZ = Math.max(pos1[2], pos2[2]);

        String clipboardText = startX + ", " + startY + ", " + startZ + ", " + endX + ", " + endY + ", " + endZ;

        long handle = client.getWindow().getHandle();
        org.lwjgl.glfw.GLFW.glfwSetClipboardString(handle, clipboardText);

        client.player.sendMessage(Text.literal("Copied to clipboard: " + clipboardText), true);
    }

    public static int[] getFirstPosition() { return firstPosition; }
    public static int[] getSecondPosition() { return secondPosition; }
}
