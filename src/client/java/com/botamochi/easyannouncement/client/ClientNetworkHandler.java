package com.botamochi.easyannouncement.client;

import com.botamochi.easyannouncement.data.AnnouncementEntry;
import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.List;

public class ClientNetworkHandler {
	public static final Identifier ID = AnnounceSendToClient.ID;

	public static void register() {
		ClientPlayNetworking.registerGlobalReceiver(ID, (client, handler, buf, responseSender) -> {
			final AnnounceSendToClient.ConfigPayload payload = AnnounceSendToClient.readConfigPayload(buf);

			client.execute(() -> {
				ClientPlayerEntity player = client.player;
				if (player != null && player.world.getBlockEntity(payload.pos) instanceof AnnounceTile announceTile) {
					announceTile.updateConfig(
						payload.seconds, payload.selectedPlatforms, payload.announcementEntries, payload.repeatEntries,
						payload.volume, payload.range, payload.attenuationType, payload.boundingBoxEnabled,
						payload.startX, payload.startY, payload.startZ, payload.endX, payload.endY, payload.endZ,
						payload.triggerMode, payload.excludePlayersAbove, payload.repeatIntervalSeconds
					);
				}

				if (client.currentScreen instanceof MainScreen mainScreen) {
					mainScreen.updateData(payload.seconds, payload.selectedPlatforms, payload.announcementEntries, payload.repeatEntries);
				}
			});
		});
	}
}