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

    public static final class ConfigPayload {
        public final BlockPos pos;
        public final int seconds;
        public final List<Long> selectedPlatforms;
        public final List<AnnouncementEntry> announcementEntries;
        public final List<AnnouncementEntry> repeatEntries;
        public final float volume;
        public final int range;
        public final String attenuationType;
        public final boolean boundingBoxEnabled;
        public final int startX, startY, startZ, endX, endY, endZ;
        public final String triggerMode;
        public final boolean excludePlayersAbove;
        public final int repeatIntervalSeconds;

        public ConfigPayload(BlockPos pos, int seconds, List<Long> selectedPlatforms,
                             List<AnnouncementEntry> announcementEntries, List<AnnouncementEntry> repeatEntries,
                             float volume, int range, String attenuationType, boolean boundingBoxEnabled,
                             int startX, int startY, int startZ, int endX, int endY, int endZ,
                             String triggerMode, boolean excludePlayersAbove, int repeatIntervalSeconds) {
            this.pos = pos;
            this.seconds = seconds;
            this.selectedPlatforms = selectedPlatforms;
            this.announcementEntries = announcementEntries;
            this.repeatEntries = repeatEntries;
            this.volume = volume;
            this.range = range;
            this.attenuationType = attenuationType;
            this.boundingBoxEnabled = boundingBoxEnabled;
            this.startX = startX;
            this.startY = startY;
            this.startZ = startZ;
            this.endX = endX;
            this.endY = endY;
            this.endZ = endZ;
            this.triggerMode = triggerMode;
            this.excludePlayersAbove = excludePlayersAbove;
            this.repeatIntervalSeconds = repeatIntervalSeconds;
        }
    }

    public static final class AnnounceStartPayload {
        public final BlockPos pos;
        public final List<Long> selectedPlatforms;
        public final List<AnnouncementEntry> announcementEntries;
        public final String destination;
        public final String routeType;
        public final String hh;
        public final String mm;
        public final long chosenPlatformId;
        public final long chosenRouteId;
        public final int chosenCurrentStationIndex;
        public final boolean isRepeat;
        public final long playbackId;

        public AnnounceStartPayload(BlockPos pos, List<Long> selectedPlatforms, List<AnnouncementEntry> announcementEntries,
                                    String destination, String routeType, String hh, String mm,
                                    long chosenPlatformId, long chosenRouteId, int chosenCurrentStationIndex,
                                    boolean isRepeat, long playbackId) {
            this.pos = pos;
            this.selectedPlatforms = selectedPlatforms;
            this.announcementEntries = announcementEntries;
            this.destination = destination;
            this.routeType = routeType;
            this.hh = hh;
            this.mm = mm;
            this.chosenPlatformId = chosenPlatformId;
            this.chosenRouteId = chosenRouteId;
            this.chosenCurrentStationIndex = chosenCurrentStationIndex;
            this.isRepeat = isRepeat;
            this.playbackId = playbackId;
        }
    }

    public static ConfigPayload readConfigPayload(PacketByteBuf buf) {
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
                if (entryCount < 0 || entryCount > 100) {
                    throw new IllegalArgumentException("Invalid announcement entryCount: " + entryCount);
                }
                for (int i = 0; i < entryCount; i++) {
                    if (buf.readableBytes() < 1) throw new IllegalStateException("Truncated announcement entry");
                    String jsonName = buf.readString();
                    if (buf.readableBytes() < 4) throw new IllegalStateException("Truncated announcement delay");
                    int delaySeconds = buf.readInt();
                    announcementEntries.add(new AnnouncementEntry(jsonName, delaySeconds));
                }
            }
            if (buf.readableBytes() >= 4) {
                int repeatCount = buf.readInt();
                if (repeatCount < 0 || repeatCount > 100) {
                    throw new IllegalArgumentException("Invalid repeatCount: " + repeatCount);
                }
                for (int i = 0; i < repeatCount; i++) {
                    if (buf.readableBytes() < 1) throw new IllegalStateException("Truncated repeat entry");
                    String jsonName = buf.readString();
                    if (buf.readableBytes() < 4) throw new IllegalStateException("Truncated repeat delay");
                    int delaySeconds = buf.readInt();
                    repeatEntries.add(new AnnouncementEntry(jsonName, delaySeconds));
                }
            }
            if (buf.readableBytes() >= 4) {
                float rawVolume = buf.readFloat();
                volume = (!Float.isFinite(rawVolume) || rawVolume <= 0.0F)
                    ? 2.0F
                    : Math.max(0.1F, Math.min(3.0F, rawVolume));
            }
            if (buf.readableBytes() >= 4) {
                int rawRange = buf.readInt();
                range = rawRange <= 0 ? 64 : Math.max(16, Math.min(128, rawRange));
            }
            if (buf.readableBytes() >= 1) {
                String rawAtten = buf.readString();
                attenuationType = ("LINEAR".equals(rawAtten) || "NONE".equals(rawAtten)) ? rawAtten : "LINEAR";
            }
            if (buf.readableBytes() >= 1) boundingBoxEnabled = buf.readBoolean();
            if (buf.readableBytes() >= 24) {
                startX = buf.readInt();
                startY = buf.readInt();
                startZ = buf.readInt();
                endX = buf.readInt();
                endY = buf.readInt();
                endZ = buf.readInt();
            }
            if (buf.readableBytes() >= 1) {
                String rawTrigger = buf.readString();
                if (rawTrigger != null && !rawTrigger.trim().isEmpty()) {
                    triggerMode = rawTrigger;
                }
            }
            if (buf.readableBytes() >= 1) excludePlayersAbove = buf.readBoolean();
            if (buf.readableBytes() >= 4) {
                int rawRepeat = buf.readInt();
                repeatIntervalSeconds = rawRepeat < 1 ? 60 : rawRepeat;
            }
        } catch (Exception e) {
            LOGGER.warn("[EasyAnnouncement] Error decoding config payload at {}: {}", pos, e.getMessage());
        }

        return new ConfigPayload(
            pos, seconds, selectedPlatforms, announcementEntries, repeatEntries,
            volume, range, attenuationType, boundingBoxEnabled,
            startX, startY, startZ, endX, endY, endZ,
            triggerMode, excludePlayersAbove, repeatIntervalSeconds
        );
    }

    public static AnnounceStartPayload readAnnounceStartPayload(PacketByteBuf buf) {
        BlockPos pos = buf.readBlockPos();
        long[] platformIds = buf.readLongArray();
        List<Long> selectedPlatforms = new ArrayList<>(platformIds.length);
        for (long platformId : platformIds) {
            selectedPlatforms.add(platformId);
        }

        List<AnnouncementEntry> announcementEntries = new ArrayList<>();
        String destination = "unknown";
        String routeType = "";
        String hh = "00";
        String mm = "00";
        long chosenPlatformId = -1L;
        long chosenRouteId = -1L;
        int chosenCurrentStationIndex = -1;
        boolean isRepeat = false;
        long playbackId = 0L;

        try {
            if (buf.readableBytes() > 0) {
                int formatVersion = buf.readByte() & 0xFF;
                if (formatVersion >= 1) {
                    isRepeat = buf.readBoolean();
                    int entryCount = buf.readInt();
                    if (entryCount < 0 || entryCount > 100) {
                        throw new IllegalArgumentException("Invalid announce_start entryCount: " + entryCount);
                    }
                    for (int i = 0; i < entryCount; i++) {
                        if (buf.readableBytes() < 1) throw new IllegalStateException("Truncated announce_start entry");
                        String jsonName = buf.readString();
                        if (buf.readableBytes() < 4) throw new IllegalStateException("Truncated announce_start delay");
                        int delaySeconds = buf.readInt();
                        announcementEntries.add(new AnnouncementEntry(jsonName, delaySeconds));
                    }
                    if (buf.readableBytes() > 0) destination = buf.readString();
                    if (buf.readableBytes() > 0) routeType = buf.readString();
                    if (buf.readableBytes() > 0) hh = buf.readString();
                    if (buf.readableBytes() > 0) mm = buf.readString();
                    if (buf.readableBytes() >= Long.BYTES) chosenPlatformId = buf.readLong();
                    if (buf.readableBytes() >= Long.BYTES) chosenRouteId = buf.readLong();
                    if (buf.readableBytes() >= Integer.BYTES) chosenCurrentStationIndex = buf.readInt();
                    if (formatVersion >= 2 && buf.readableBytes() >= Long.BYTES) playbackId = buf.readLong();
                }
            }
        } catch (Exception e) {
            LOGGER.warn("[EasyAnnouncement] Error decoding announce_start payload at {}: {}", pos, e.getMessage());
        }

        return new AnnounceStartPayload(
            pos, selectedPlatforms, announcementEntries,
            destination, routeType, hh, mm,
            chosenPlatformId, chosenRouteId, chosenCurrentStationIndex,
            isRepeat, playbackId
        );
    }

    public static void register() {
        ServerPlayNetworking.registerGlobalReceiver(ID, (server, player, handler, buf, sender) -> {
            final ConfigPayload payload = readConfigPayload(buf);

            server.execute(() -> {
                if (!isWithinEditRange(player, payload.pos) || !player.getWorld().isChunkLoaded(payload.pos)) return;
                if (player.getWorld().getBlockEntity(payload.pos) instanceof AnnounceTile announceTile) {
                    announceTile.updateConfig(
                        payload.seconds, payload.selectedPlatforms, payload.announcementEntries, payload.repeatEntries,
                        payload.volume, payload.range, payload.attenuationType, payload.boundingBoxEnabled,
                        payload.startX, payload.startY, payload.startZ, payload.endX, payload.endY, payload.endZ,
                        payload.triggerMode, payload.excludePlayersAbove, payload.repeatIntervalSeconds
                    );
                }
            });
        });
    }
}
