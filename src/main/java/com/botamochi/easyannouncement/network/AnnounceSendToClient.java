package com.botamochi.easyannouncement.network;

import com.botamochi.easyannouncement.Easyannouncement;
import com.botamochi.easyannouncement.data.AnnouncementEntry;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

public class AnnounceSendToClient {
    private static final Logger LOGGER = LoggerFactory.getLogger("EasyAnnouncement");
    public static final Identifier ID = new Identifier(Easyannouncement.MOD_ID, "announce_update");
    public static final Identifier ANNOUNCE_START_ID = new Identifier(Easyannouncement.MOD_ID, "announce_start");
    public static final Identifier ANNOUNCE_STOP_ID = new Identifier(Easyannouncement.MOD_ID, "announce_stop");
    public static final Identifier ANNOUNCE_REMOVE_ID = new Identifier(Easyannouncement.MOD_ID, "announce_remove");
    public static final Identifier ANNOUNCEMENT_FINISHED_ID = new Identifier(Easyannouncement.MOD_ID, "announcement_finished");

    private static final double MAX_EDIT_DISTANCE_SQ = 256.0 * 256.0;

    // ========================================================================
    // CONFIG SYNC PACKET (Server -> Client & Client -> Server shared format)
    // ========================================================================
    public static void writeConfigPayload(PacketByteBuf buf, BlockPos pos, int seconds, List<Long> selectedPlatforms,
                                          List<AnnouncementEntry> announcementEntries, List<AnnouncementEntry> repeatEntries,
                                          float volume, int range, String attenuationType, boolean boundingBoxEnabled,
                                          int startX, int startY, int startZ, int endX, int endY, int endZ,
                                          String triggerMode, boolean excludePlayersAbove, int repeatIntervalSeconds) {
        buf.writeBlockPos(pos);
        buf.writeInt(seconds);
        buf.writeLongArray(selectedPlatforms.stream().mapToLong(Long::longValue).toArray());

        buf.writeInt(announcementEntries.size());
        for (AnnouncementEntry entry : announcementEntries) {
            buf.writeString(entry.getJsonName());
            buf.writeInt(entry.getDelaySeconds());
        }

        buf.writeInt(repeatEntries.size());
        for (AnnouncementEntry entry : repeatEntries) {
            buf.writeString(entry.getJsonName());
            buf.writeInt(entry.getDelaySeconds());
        }

        buf.writeFloat(volume);
        buf.writeInt(range);
        buf.writeString(attenuationType != null ? attenuationType : "LINEAR");

        buf.writeBoolean(boundingBoxEnabled);
        buf.writeInt(startX);
        buf.writeInt(startY);
        buf.writeInt(startZ);
        buf.writeInt(endX);
        buf.writeInt(endY);
        buf.writeInt(endZ);

        buf.writeString(triggerMode != null ? triggerMode : "EXACT");
        buf.writeBoolean(excludePlayersAbove);
        buf.writeInt(repeatIntervalSeconds);
    }

    public static void writeConfigPayload(PacketByteBuf buf, AnnounceTile tile) {
        writeConfigPayload(buf, tile.getPos(), tile.getSeconds(), tile.getSelectedPlatformIds(),
            tile.getAnnouncementEntries(), tile.getRepeatEntries(),
            tile.getSoundVolume(), tile.getSoundRange(), tile.getAttenuationType(),
            tile.isBoundingBoxEnabled(),
            tile.getStartX(), tile.getStartY(), tile.getStartZ(),
            tile.getEndX(), tile.getEndY(), tile.getEndZ(),
            tile.getTriggerMode(), tile.isExcludePlayersAbove(), tile.getRepeatIntervalSeconds());
    }

    public static void sendToClient(ServerPlayerEntity player, BlockPos pos, int seconds, List<Long> selectedPlatforms,
                                    List<AnnouncementEntry> announcementEntries, List<AnnouncementEntry> repeatEntries,
                                    float volume, int range, String attenuationType, boolean boundingBoxEnabled,
                                    int startX, int startY, int startZ, int endX, int endY, int endZ,
                                    String triggerMode, boolean excludePlayersAbove, int repeatIntervalSeconds) {
        PacketByteBuf buf = PacketByteBufs.create();
        writeConfigPayload(buf, pos, seconds, selectedPlatforms, announcementEntries, repeatEntries,
            volume, range, attenuationType, boundingBoxEnabled,
            startX, startY, startZ, endX, endY, endZ,
            triggerMode, excludePlayersAbove, repeatIntervalSeconds);
        ServerPlayNetworking.send(player, ID, buf);
    }

    public static void sendToClient(ServerPlayerEntity player, BlockPos pos, int seconds, List<Long> selectedPlatforms, List<AnnouncementEntry> announcementEntries) {
        sendToClient(player, pos, seconds, selectedPlatforms, announcementEntries, new ArrayList<>(),
            2.0F, 64, "LINEAR", false, -100, -64, -100, 100, 320, 100, "EXACT", false, 60);
    }

    public static void sendToClient(ServerPlayerEntity player, BlockPos pos, int seconds, List<Long> selectedPlatforms, List<AnnouncementEntry> announcementEntries, List<AnnouncementEntry> repeatEntries) {
        sendToClient(player, pos, seconds, selectedPlatforms, announcementEntries, repeatEntries,
            2.0F, 64, "LINEAR", false, -100, -64, -100, 100, 320, 100, "EXACT", false, 60);
    }

    // ========================================================================
    // ANNOUNCE START PACKET (Format v2: adds playbackId)
    // ========================================================================
    public static void writeAnnounceStartPayload(PacketByteBuf buf, List<Long> selectedPlatforms, BlockPos pos,
                                                 List<AnnouncementEntry> announcementEntries, String destination,
                                                 String routeType, String hh, String mm,
                                                 long chosenPlatformId, long chosenRouteId, int chosenCurrentStationIndex,
                                                 boolean isRepeat, long playbackId) {
        buf.writeBlockPos(pos);
        buf.writeLongArray(selectedPlatforms.stream().mapToLong(Long::longValue).toArray());
        buf.writeByte(2); // format version 2: includes isRepeat and playbackId
        buf.writeBoolean(isRepeat);

        buf.writeInt(announcementEntries.size());
        for (AnnouncementEntry entry : announcementEntries) {
            buf.writeString(entry.getJsonName());
            buf.writeInt(entry.getDelaySeconds());
        }

        buf.writeString(destination != null ? destination : "");
        buf.writeString(routeType != null ? routeType : "");
        buf.writeString(hh != null ? hh : "00");
        buf.writeString(mm != null ? mm : "00");

        buf.writeLong(chosenPlatformId);
        buf.writeLong(chosenRouteId);
        buf.writeInt(chosenCurrentStationIndex);
        buf.writeLong(playbackId);
    }

    public static void sendAnnounceStartPacket(ServerPlayerEntity player, List<Long> selectedPlatforms, BlockPos pos,
                                               List<AnnouncementEntry> announcementEntries, String destination,
                                               String routeType, String hh, String mm,
                                               long chosenPlatformId, long chosenRouteId, int chosenCurrentStationIndex,
                                               boolean isRepeat, long playbackId) {
        PacketByteBuf buf = PacketByteBufs.create();
        writeAnnounceStartPayload(buf, selectedPlatforms, pos, announcementEntries, destination, routeType, hh, mm,
            chosenPlatformId, chosenRouteId, chosenCurrentStationIndex, isRepeat, playbackId);
        ServerPlayNetworking.send(player, ANNOUNCE_START_ID, buf);
    }

    public static void sendAnnounceStartPacket(ServerPlayerEntity player, List<Long> selectedPlatforms, BlockPos pos,
                                               List<AnnouncementEntry> announcementEntries, String destination,
                                               String routeType, String hh, String mm,
                                               long chosenPlatformId, long chosenRouteId, int chosenCurrentStationIndex,
                                               boolean isRepeat) {
        sendAnnounceStartPacket(player, selectedPlatforms, pos, announcementEntries, destination, routeType, hh, mm,
            chosenPlatformId, chosenRouteId, chosenCurrentStationIndex, isRepeat, 0L);
    }

    public static void sendStopPacket(ServerPlayerEntity player, BlockPos pos) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(pos);
        ServerPlayNetworking.send(player, ANNOUNCE_STOP_ID, buf);
    }

    public static void broadcastRemoveBlock(ServerWorld world, BlockPos pos) {
        for (ServerPlayerEntity player : world.getPlayers()) {
            PacketByteBuf buf = PacketByteBufs.create();
            buf.writeBlockPos(pos);
            ServerPlayNetworking.send(player, ANNOUNCE_REMOVE_ID, buf);
        }
    }

    // ========================================================================
    // SERVER-SIDE RECEIVERS
    // ========================================================================
    private static boolean isWithinEditRange(ServerPlayerEntity player, BlockPos pos) {
        return player.squaredDistanceTo(Vec3d.ofCenter(pos)) <= MAX_EDIT_DISTANCE_SQ;
    }

    public static void registerAnnouncementFinishedHandler() {
        ServerPlayNetworking.registerGlobalReceiver(ANNOUNCEMENT_FINISHED_ID, (server, player, handler, buf, sender) -> {
            BlockPos pos = buf.readBlockPos();
            long playbackId = buf.readableBytes() >= 8 ? buf.readLong() : 0L;

            server.execute(() -> {
                if (!player.getWorld().isChunkLoaded(pos)) return;
                BlockEntity blockEntity = player.getWorld().getBlockEntity(pos);
                if (blockEntity instanceof AnnounceTile announceTile) {
                    announceTile.onAnnouncementFinished(playbackId);
                }
            });
        });
    }

    public static void register() {
        ServerPlayNetworking.registerGlobalReceiver(ID, (server, player, handler, buf, sender) -> {
            BlockPos pos = buf.readBlockPos();
            int seconds = buf.readInt();
            long[] platformIds = buf.readLongArray();
            List<Long> selectedPlatforms = new ArrayList<>(platformIds.length);
            for (long platformId : platformIds) {
                selectedPlatforms.add(platformId);
            }

            List<AnnouncementEntry> announcementEntries = new ArrayList<>();
            List<AnnouncementEntry> repeatEntries = new ArrayList<>();
            float volume = 2.0F;
            int range = 64;
            String attenuationType = "LINEAR";
            boolean boundingBoxEnabled = false;
            int startX = -100, startY = -64, startZ = -100, endX = 100, endY = 320, endZ = 100;
            String triggerMode = "EXACT";
            boolean excludePlayersAbove = false;
            int repeatIntervalSeconds = 60;

            try {
                if (buf.readableBytes() >= 4) {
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
                }
                if (buf.readableBytes() >= 4) {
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
                }
                if (buf.readableBytes() >= 4) volume = buf.readFloat();
                if (buf.readableBytes() >= 4) range = buf.readInt();
                if (buf.readableBytes() >= 1) attenuationType = buf.readString();
                if (buf.readableBytes() >= 1) boundingBoxEnabled = buf.readBoolean();
                if (buf.readableBytes() >= 24) {
                    startX = buf.readInt();
                    startY = buf.readInt();
                    startZ = buf.readInt();
                    endX = buf.readInt();
                    endY = buf.readInt();
                    endZ = buf.readInt();
                }
                if (buf.readableBytes() >= 1) triggerMode = buf.readString();
                if (buf.readableBytes() >= 1) excludePlayersAbove = buf.readBoolean();
                if (buf.readableBytes() >= 4) repeatIntervalSeconds = buf.readInt();
            } catch (Exception e) {
                LOGGER.warn("[EasyAnnouncement] Error reading config packet from {}: {}", player.getName().getString(), e.getMessage());
            }

            final float volumeFinal = volume;
            final int rangeFinal = range;
            final String attenuationTypeFinal = attenuationType;
            final boolean boundingBoxEnabledFinal = boundingBoxEnabled;
            final int[] xyz = {startX, startY, startZ, endX, endY, endZ};
            final String triggerModeFinal = triggerMode;
            final boolean excludePlayersAboveFinal = excludePlayersAbove;
            final int repeatIntervalSecondsFinal = Math.max(1, repeatIntervalSeconds);

            server.execute(() -> {
                if (!isWithinEditRange(player, pos) || !player.getWorld().isChunkLoaded(pos)) return;
                if (player.getWorld().getBlockEntity(pos) instanceof AnnounceTile announceTile) {
                    announceTile.updateConfig(
                        seconds, selectedPlatforms, announcementEntries, repeatEntries,
                        volumeFinal, rangeFinal, attenuationTypeFinal, boundingBoxEnabledFinal,
                        xyz[0], xyz[1], xyz[2], xyz[3], xyz[4], xyz[5],
                        triggerModeFinal, excludePlayersAboveFinal, repeatIntervalSecondsFinal
                    );
                }
            });
        });
    }
}
