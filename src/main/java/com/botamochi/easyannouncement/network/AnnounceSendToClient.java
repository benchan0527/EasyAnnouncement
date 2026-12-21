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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class AnnounceSendToClient {
    private static final Logger LOGGER = LoggerFactory.getLogger("EasyAnnouncement");
    public static final Identifier ID = new Identifier(Easyannouncement.MOD_ID, "announce_update");
    public static final Identifier ANNOUNCE_START_ID = new Identifier(Easyannouncement.MOD_ID, "announce_start");
    public static final Identifier ANNOUNCE_STOP_ID = new Identifier(Easyannouncement.MOD_ID, "announce_stop");
    public static final Identifier ANNOUNCE_REMOVE_ID = new Identifier(Easyannouncement.MOD_ID, "announce_remove");
    public static final Identifier PLATFORM_SELECTION_ID = new Identifier(Easyannouncement.MOD_ID, "platform_selection");
    public static final Identifier ANNOUNCEMENT_FINISHED_ID = new Identifier(Easyannouncement.MOD_ID, "announcement_finished");
    public static final Identifier CLIENT_TRIGGER_REQUEST_ID = new Identifier(Easyannouncement.MOD_ID, "client_trigger_request");
    public static final Identifier REQUEST_MTR_DATA_ID = new Identifier(Easyannouncement.MOD_ID, "request_mtr_data");
    public static final Identifier MTR_DATA_RESPONSE_ID = new Identifier(Easyannouncement.MOD_ID, "mtr_data_response");
    public static final Identifier AUTO_DETECT_REQUEST_ID = new Identifier(Easyannouncement.MOD_ID, "auto_detect_request");
    public static final Identifier AUTO_DETECT_RESPONSE_ID = new Identifier(Easyannouncement.MOD_ID, "auto_detect_response");

    private static final double MAX_EDIT_DISTANCE_SQ = 256.0 * 256.0;

    // String serialization - MUST match client exactly
    public static void writeString(PacketByteBuf buf, String str) {
        if (str == null) str = "";
        byte[] bytes = str.getBytes(StandardCharsets.UTF_8);
        buf.writeVarInt(bytes.length);
        buf.writeBytes(bytes);
    }

    public static String readString(PacketByteBuf buf) {
        try {
            if (buf.readableBytes() < 1) return "";
            int length = buf.readVarInt();
            if (length < 0 || length > 32767 || buf.readableBytes() < length) {
                return "";
            }
            byte[] bytes = new byte[length];
            buf.readBytes(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    // ========================================================================
    // CONFIG SYNC PACKET (Server -> Client)
    // ========================================================================
    public static void writeConfigPayload(PacketByteBuf buf, BlockPos pos, int seconds, List<Long> selectedPlatforms,
                                          List<AnnouncementEntry> announcementEntries, List<AnnouncementEntry> repeatEntries,
                                          float volume, int range, String attenuationType, boolean boundingBoxEnabled,
                                          int startX, int startY, int startZ, int endX, int endY, int endZ,
                                          String triggerMode, boolean excludePlayersAbove, int repeatIntervalSeconds,
                                          boolean needsLegacyMigration) {
        writeConfigPayload(buf, pos, seconds, selectedPlatforms, announcementEntries, repeatEntries,
            volume, range, attenuationType, boundingBoxEnabled,
            startX, startY, startZ, endX, endY, endZ,
            triggerMode, excludePlayersAbove, repeatIntervalSeconds, needsLegacyMigration, List.of());
    }

    public static void writeConfigPayload(PacketByteBuf buf, BlockPos pos, int seconds, List<Long> selectedPlatforms,
                                          List<AnnouncementEntry> announcementEntries, List<AnnouncementEntry> repeatEntries,
                                          float volume, int range, String attenuationType, boolean boundingBoxEnabled,
                                          int startX, int startY, int startZ, int endX, int endY, int endZ,
                                          String triggerMode, boolean excludePlayersAbove, int repeatIntervalSeconds,
                                          boolean needsLegacyMigration, List<Long> selectedRouteIds) {
        buf.writeBlockPos(pos);
        buf.writeInt(seconds);
        buf.writeLongArray(selectedPlatforms.stream().mapToLong(Long::longValue).toArray());

        buf.writeInt(announcementEntries.size());
        for (AnnouncementEntry entry : announcementEntries) {
            writeString(buf, entry.getJsonName());
            buf.writeInt(entry.getDelaySeconds());
        }

        buf.writeInt(repeatEntries.size());
        for (AnnouncementEntry entry : repeatEntries) {
            writeString(buf, entry.getJsonName());
            buf.writeInt(entry.getDelaySeconds());
        }

        buf.writeFloat(volume);
        buf.writeInt(range);
        writeString(buf, attenuationType);

        buf.writeBoolean(boundingBoxEnabled);
        buf.writeInt(startX);
        buf.writeInt(startY);
        buf.writeInt(startZ);
        buf.writeInt(endX);
        buf.writeInt(endY);
        buf.writeInt(endZ);

        writeString(buf, triggerMode);
        buf.writeBoolean(excludePlayersAbove);
        buf.writeInt(repeatIntervalSeconds);
        buf.writeBoolean(needsLegacyMigration);
        List<Long> safeRoutes = selectedRouteIds != null ? selectedRouteIds : List.of();
        buf.writeLongArray(safeRoutes.stream().mapToLong(Long::longValue).toArray());
    }

    public static void sendToClient(ServerPlayerEntity player, BlockPos pos, int seconds, List<Long> selectedPlatforms,
                                    List<AnnouncementEntry> announcementEntries, List<AnnouncementEntry> repeatEntries,
                                    float volume, int range, String attenuationType, boolean boundingBoxEnabled,
                                    int startX, int startY, int startZ, int endX, int endY, int endZ,
                                    String triggerMode, boolean excludePlayersAbove, int repeatIntervalSeconds,
                                    boolean needsLegacyMigration, List<Long> selectedRouteIds) {
        PacketByteBuf buf = PacketByteBufs.create();
        writeConfigPayload(buf, pos, seconds, selectedPlatforms, announcementEntries, repeatEntries,
            volume, range, attenuationType, boundingBoxEnabled,
            startX, startY, startZ, endX, endY, endZ,
            triggerMode, excludePlayersAbove, repeatIntervalSeconds, needsLegacyMigration, selectedRouteIds);
        ServerPlayNetworking.send(player, ID, buf);
    }

    public static void sendToClient(ServerPlayerEntity player, BlockPos pos, int seconds, List<Long> selectedPlatforms,
                                    List<AnnouncementEntry> announcementEntries, List<AnnouncementEntry> repeatEntries,
                                    float volume, int range, String attenuationType, boolean boundingBoxEnabled,
                                    int startX, int startY, int startZ, int endX, int endY, int endZ,
                                    String triggerMode, boolean excludePlayersAbove, int repeatIntervalSeconds,
                                    boolean needsLegacyMigration) {
        sendToClient(player, pos, seconds, selectedPlatforms, announcementEntries, repeatEntries,
            volume, range, attenuationType, boundingBoxEnabled,
            startX, startY, startZ, endX, endY, endZ,
            triggerMode, excludePlayersAbove, repeatIntervalSeconds, needsLegacyMigration, List.of());
    }

    public static void sendToClient(ServerPlayerEntity player, BlockPos pos, int seconds, List<Long> selectedPlatforms,
                                    List<AnnouncementEntry> announcementEntries, List<AnnouncementEntry> repeatEntries,
                                    float volume, int range, String attenuationType, boolean boundingBoxEnabled,
                                    int startX, int startY, int startZ, int endX, int endY, int endZ,
                                    String triggerMode, boolean excludePlayersAbove, int repeatIntervalSeconds) {
        sendToClient(player, pos, seconds, selectedPlatforms, announcementEntries, repeatEntries,
            volume, range, attenuationType, boundingBoxEnabled,
            startX, startY, startZ, endX, endY, endZ,
            triggerMode, excludePlayersAbove, repeatIntervalSeconds, false);
    }

    // ========================================================================
    // ANNOUNCE START PACKET (Server -> Client, Format v3: includes routeNumber & playbackId)
    // ========================================================================
    public static void writeAnnounceStartPayload(PacketByteBuf buf, List<Long> selectedPlatforms, BlockPos pos,
                                                 List<AnnouncementEntry> announcementEntries, String destination,
                                                 String routeType, String hh, String mm,
                                                 long chosenPlatformId, long chosenRouteId, int chosenCurrentStationIndex,
                                                 boolean isRepeat, String platformName, String routeName,
                                                 String routeNumber, long playbackId) {
        buf.writeBlockPos(pos);
        buf.writeLongArray(selectedPlatforms.stream().mapToLong(Long::longValue).toArray());
        buf.writeByte(3); // format version 3: adds routeNumber and playbackId
        buf.writeBoolean(isRepeat);

        buf.writeInt(announcementEntries.size());
        for (AnnouncementEntry entry : announcementEntries) {
            writeString(buf, entry.getJsonName());
            buf.writeInt(entry.getDelaySeconds());
        }

        writeString(buf, destination);
        writeString(buf, routeType);
        writeString(buf, hh);
        writeString(buf, mm);

        buf.writeLong(chosenPlatformId);
        buf.writeLong(chosenRouteId);
        buf.writeInt(chosenCurrentStationIndex);

        writeString(buf, platformName);
        writeString(buf, routeName);
        writeString(buf, routeNumber);
        buf.writeLong(playbackId);
    }

    public static void sendAnnounceStartPacket(ServerPlayerEntity player, List<Long> selectedPlatforms, BlockPos pos,
                                               List<AnnouncementEntry> announcementEntries, String destination,
                                               String routeType, String hh, String mm,
                                               long chosenPlatformId, long chosenRouteId, int chosenCurrentStationIndex,
                                               boolean isRepeat, String platformName, String routeName,
                                               String routeNumber, long playbackId) {
        PacketByteBuf buf = PacketByteBufs.create();
        writeAnnounceStartPayload(buf, selectedPlatforms, pos, announcementEntries, destination, routeType, hh, mm,
            chosenPlatformId, chosenRouteId, chosenCurrentStationIndex, isRepeat,
            platformName, routeName, routeNumber, playbackId);
        ServerPlayNetworking.send(player, ANNOUNCE_START_ID, buf);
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

    public static void sendAutoDetectRequest(ServerPlayerEntity player, BlockPos pos) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(pos);
        ServerPlayNetworking.send(player, AUTO_DETECT_REQUEST_ID, buf);
    }

    // ========================================================================
    // SERVER-SIDE RECEIVERS (All ByteBuf reads happen on Netty thread BEFORE server.execute!)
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
                    announceTile.onAnnouncementFinished(player.getUuid(), playbackId);
                }
            });
        });
    }

    // Kept registered as safe no-op for older clients
    public static void registerClientTriggerRequest() {
        ServerPlayNetworking.registerGlobalReceiver(CLIENT_TRIGGER_REQUEST_ID, (server, player, handler, buf, sender) -> {
            // Single-authority server uses ArrivalsCacheServer directly; ignore legacy client trigger packets.
        });
    }

    // Kept registered as safe no-op for older clients
    public static void registerMTRDataResponse() {
        ServerPlayNetworking.registerGlobalReceiver(MTR_DATA_RESPONSE_ID, (server, player, handler, buf, sender) -> {
            // Single-authority server uses ArrivalsCacheServer directly; do NOT trigger unconditionally.
        });
    }

    public static void register() {
        ServerPlayNetworking.registerGlobalReceiver(ID, (server, player, handler, buf, sender) -> {
            BlockPos pos = buf.readBlockPos();
            int seconds = buf.readInt();
            long[] platformIds = buf.readLongArray();
            List<Long> selectedPlatforms = new ArrayList<>(platformIds.length);
            for (long pid : platformIds) {
                selectedPlatforms.add(pid);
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

            boolean hasRouteIds = false;
            List<Long> selectedRoutes = new ArrayList<>();
            try {
                if (buf.readableBytes() >= 4) {
                    int entryCount = buf.readInt();
                    if (entryCount >= 0 && entryCount <= 100) {
                        for (int i = 0; i < entryCount; i++) {
                            if (buf.readableBytes() < 1) break;
                            String jsonName = readString(buf);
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
                            String jsonName = readString(buf);
                            if (buf.readableBytes() < 4) break;
                            int delaySeconds = buf.readInt();
                            repeatEntries.add(new AnnouncementEntry(jsonName, delaySeconds));
                        }
                    }
                }
                if (buf.readableBytes() >= 4) volume = buf.readFloat();
                if (buf.readableBytes() >= 4) range = buf.readInt();
                if (buf.readableBytes() >= 1) attenuationType = readString(buf);
                if (buf.readableBytes() >= 1) boundingBoxEnabled = buf.readBoolean();
                if (buf.readableBytes() >= 24) {
                    startX = buf.readInt();
                    startY = buf.readInt();
                    startZ = buf.readInt();
                    endX = buf.readInt();
                    endY = buf.readInt();
                    endZ = buf.readInt();
                }
                if (buf.readableBytes() >= 1) triggerMode = readString(buf);
                if (buf.readableBytes() >= 1) excludePlayersAbove = buf.readBoolean();
                if (buf.readableBytes() >= 4) repeatIntervalSeconds = buf.readInt();
                if (buf.readableBytes() >= 1) {
                    long[] routeIds = buf.readLongArray();
                    for (long rid : routeIds) {
                        selectedRoutes.add(rid);
                    }
                    hasRouteIds = true;
                }
            } catch (Exception e) {
                LOGGER.warn("[EasyAnnouncement] Malformed config packet from {}: {}", player.getName().getString(), e.getMessage());
            }

            final int secondsFinal = seconds;
            final float volumeFinal = volume;
            final int rangeFinal = range;
            final String attenuationFinal = attenuationType;
            final boolean bbFinal = boundingBoxEnabled;
            final int[] xyz = {startX, startY, startZ, endX, endY, endZ};
            final String triggerFinal = triggerMode;
            final boolean excludeFinal = excludePlayersAbove;
            final int repeatInt = Math.max(1, repeatIntervalSeconds);
            final boolean hasRoutesFinal = hasRouteIds;

            server.execute(() -> {
                if (!isWithinEditRange(player, pos) || !player.getWorld().isChunkLoaded(pos)) return;
                BlockEntity be = player.getWorld().getBlockEntity(pos);
                if (be instanceof AnnounceTile tile) {
                    List<Long> routesToApply = hasRoutesFinal ? selectedRoutes : tile.getSelectedRouteIds();
                    tile.updateConfig(
                        secondsFinal, selectedPlatforms, announcementEntries, repeatEntries,
                        volumeFinal, rangeFinal, attenuationFinal, bbFinal,
                        xyz[0], xyz[1], xyz[2], xyz[3], xyz[4], xyz[5],
                        triggerFinal, excludeFinal, repeatInt, routesToApply
                    );
                }
            });
        });
    }

    public static void registerPlatformSelection() {
        ServerPlayNetworking.registerGlobalReceiver(PLATFORM_SELECTION_ID, (server, player, handler, buf, sender) -> {
            BlockPos pos = buf.readBlockPos();
            long[] platformIds = buf.readLongArray();
            final List<Long> selectedPlatforms = new ArrayList<>(platformIds.length);
            for (long pid : platformIds) {
                selectedPlatforms.add(pid);
            }
            boolean hasRouteIds = false;
            final List<Long> selectedRoutes = new ArrayList<>();
            if (buf.readableBytes() >= 1) {
                try {
                    long[] routeIds = buf.readLongArray();
                    for (long rid : routeIds) {
                        selectedRoutes.add(rid);
                    }
                    hasRouteIds = true;
                } catch (Exception ignored) {}
            }
            final boolean hasRoutesFinal = hasRouteIds;
            server.execute(() -> {
                if (!isWithinEditRange(player, pos) || !player.getWorld().isChunkLoaded(pos)) return;
                BlockEntity be = player.getWorld().getBlockEntity(pos);
                if (be instanceof AnnounceTile tile) {
                    if (hasRoutesFinal) {
                        tile.updateSelectedPlatformsAndRoutes(selectedPlatforms, selectedRoutes);
                    } else {
                        tile.updateSelectedPlatforms(selectedPlatforms);
                    }
                }
            });
        });
    }

    public static void registerAutoDetectResponse() {
        ServerPlayNetworking.registerGlobalReceiver(AUTO_DETECT_RESPONSE_ID, (server, player, handler, buf, sender) -> {
            // Read ALL bytes on the Netty IO thread BEFORE server.execute()!
            BlockPos pos = buf.readBlockPos();
            int count = buf.readableBytes() >= 4 ? Math.min(Math.max(buf.readInt(), 0), 64) : 0;
            final List<Long> detectedPlatformIds = new ArrayList<>(count);
            for (int i = 0; i < count && buf.readableBytes() >= 8; i++) {
                detectedPlatformIds.add(buf.readLong());
            }

            server.execute(() -> {
                if (!isWithinEditRange(player, pos) || !player.getWorld().isChunkLoaded(pos)) return;
                BlockEntity be = player.getWorld().getBlockEntity(pos);
                if (be instanceof AnnounceTile tile) {
                    if (!detectedPlatformIds.isEmpty()) {
                        // Only update platforms if still empty (avoid overwriting manual user selection)
                        if (tile.getSelectedPlatformIds().isEmpty()) {
                            tile.updateSelectedPlatforms(detectedPlatformIds);
                        }
                    } else {
                        tile.onAutoDetectEmpty();
                    }
                }
            });
        });
    }
}
