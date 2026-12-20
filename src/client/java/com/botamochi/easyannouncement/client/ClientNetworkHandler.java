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
			BlockPos pos = buf.readBlockPos();
			int seconds = buf.readInt();
			long[] platformIds = buf.readLongArray();
			List<Long> selectedPlatforms = new ArrayList<>();
			for (long platformId : platformIds) {
				selectedPlatforms.add(platformId);
			}
			
		// Read announcement entries (trigger)
		List<AnnouncementEntry> announcementEntries = new ArrayList<>();
		List<AnnouncementEntry> repeatEntries = new ArrayList<>();
		float volume = 2.0F;
		int range = 64;
		String attenuationType = "LINEAR";
		boolean boundingBoxEnabled = false;
		int startX = -100, startY = -64, startZ = -100, endX = 100, endY = 320, endZ = 100;
		String triggerMode = "EXACT";
		boolean excludePlayersAbove = false;
		int repeatIntervalSeconds = 0;

		// Read trigger entries (announcementEntries)
		if (buf.readableBytes() >= 4) {
			try {
				int entryCount = buf.readInt();
				if (entryCount >= 0 && entryCount <= 100) {
					for (int i = 0; i < entryCount; i++) {
						if (buf.readableBytes() < 1) break;
						String jsonName = buf.readString();
						if (buf.readableBytes() < 4) break;
						int delaySeconds = buf.readInt();
						announcementEntries.add(new AnnouncementEntry(jsonName, delaySeconds));
					}
				}
			} catch (Exception ignored) {}
		}

		// Read repeat entries (new field)
		if (buf.readableBytes() >= 4) {
			try {
				int repeatCount = buf.readInt();
				if (repeatCount >= 0 && repeatCount <= 100) {
					for (int i = 0; i < repeatCount; i++) {
						if (buf.readableBytes() < 1) break;
						String jsonName = buf.readString();
						if (buf.readableBytes() < 4) break;
						int delaySeconds = buf.readInt();
						repeatEntries.add(new AnnouncementEntry(jsonName, delaySeconds));
					}
				}
			} catch (Exception ignored) {}
		}

		// Sound configuration and other optional fields
		try {
			if (buf.readableBytes() >= 4) volume = buf.readFloat();
			if (buf.readableBytes() >= 4) range = buf.readInt();
			if (buf.readableBytes() >= 1) attenuationType = buf.readString();
			
			// Bounding box enabled (optional)
			if (buf.readableBytes() >= 1) boundingBoxEnabled = buf.readBoolean();
			
			// XYZ coordinates (optional)
			if (buf.readableBytes() >= 24) {
				startX = buf.readInt();
				startY = buf.readInt();
				startZ = buf.readInt();
				endX = buf.readInt();
				endY = buf.readInt();
				endZ = buf.readInt();
			}

			// Trigger mode (optional)
			if (buf.readableBytes() >= 1) triggerMode = buf.readString();
			
			// Exclude players above (optional)
			if (buf.readableBytes() >= 1) excludePlayersAbove = buf.readBoolean();

			// Repeat interval seconds (optional)
			if (buf.readableBytes() >= 4) repeatIntervalSeconds = buf.readInt();
		} catch (Exception ignored) {}

		final float volumeFinal = volume;
		final int rangeFinal = range;
		final String attenuationTypeFinal = attenuationType;
		final boolean boundingBoxEnabledFinal = boundingBoxEnabled;
		final int startXFinal = startX;
		final int startYFinal = startY;
		final int startZFinal = startZ;
		final int endXFinal = endX;
		final int endYFinal = endY;
		final int endZFinal = endZ;
		final String triggerModeFinal = triggerMode;
		final boolean excludePlayersAboveFinal = excludePlayersAbove;
		final int repeatIntervalSecondsFinal = repeatIntervalSeconds;

		client.execute(() -> {
			ClientPlayerEntity player = client.player;
			if (player != null && player.world.getBlockEntity(pos) instanceof AnnounceTile announceTile) {
				announceTile.setSeconds(seconds);
				announceTile.setSelectedPlatformIds(selectedPlatforms);
				announceTile.setAnnouncementEntries(announcementEntries);
				announceTile.setRepeatEntries(repeatEntries);
				announceTile.setSoundVolume(volumeFinal);
				announceTile.setSoundRange(rangeFinal);
				announceTile.setAttenuationType(attenuationTypeFinal);
				announceTile.setBoundingBoxEnabled(boundingBoxEnabledFinal);
				announceTile.setStartX(startXFinal);
				announceTile.setStartY(startYFinal);
				announceTile.setStartZ(startZFinal);
				announceTile.setEndX(endXFinal);
				announceTile.setEndY(endYFinal);
				announceTile.setEndZ(endZFinal);
				announceTile.setTriggerMode(triggerModeFinal);
				announceTile.setExcludePlayersAbove(excludePlayersAboveFinal);
				announceTile.setRepeatIntervalSeconds(repeatIntervalSecondsFinal);
			}

			// Always update GUI if screen is open
			if (client.currentScreen instanceof MainScreen mainScreen) {
				mainScreen.updateData(seconds, selectedPlatforms, announcementEntries, repeatEntries);
			}
		});
		});
	}
}