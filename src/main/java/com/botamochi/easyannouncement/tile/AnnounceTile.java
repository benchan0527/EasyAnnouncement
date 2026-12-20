package com.botamochi.easyannouncement.tile;

import com.botamochi.easyannouncement.Easyannouncement;
import com.botamochi.easyannouncement.data.AnnouncementEntry;
import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.registry.EATile;
import com.botamochi.easyannouncement.screen.MainScreenHandler;
import mtr.data.*;
import net.fabricmc.fabric.api.screenhandler.v1.ExtendedScreenHandlerFactory;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtList;
import net.minecraft.network.Packet;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.listener.ClientPlayPacketListener;
import net.minecraft.network.packet.s2c.play.BlockEntityUpdateS2CPacket;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class AnnounceTile extends BlockEntity implements ExtendedScreenHandlerFactory {
    public static final Identifier ANNOUNCE_START_ID = new Identifier(Easyannouncement.MOD_ID, "announce_start");

    public static final long TRIGGER_CATCHUP_WINDOW_MS = 4000L;
    public static final long TRAIN_STOP_COOLDOWN_MS = 45_000L;
    public static final long COPY_CROSS_STATION_THRESHOLD_SQ = 64L * 64L;
    private static final long MIN_TRIGGER_INTERVAL_MS = 1000L;
    private static final long REPEAT_POST_TRIGGER_DELAY_MS = 5000L;
    private static final int MIN_REPEAT_INTERVAL_SECONDS = 1;
    private static final long BASE_PLAYBACK_TIMEOUT_MS = 120_000L;

    private int seconds = 0;
    private List<Long> selectedPlatformIds = new ArrayList<>();
    private List<AnnouncementEntry> announcementEntries = new ArrayList<>();
    private List<AnnouncementEntry> repeatEntries = new ArrayList<>();

    // Sound configuration
    private float soundVolume = 2.0F;
    private int soundRange = 64;
    private String attenuationType = "LINEAR";

    // World-coordinate bounding box
    private boolean boundingBoxEnabled = false;
    private int startX = -100, startY = -64, startZ = -100;
    private int endX = 100, endY = 320, endZ = 100;

    // Trigger / Repeat config
    private String triggerMode = "EXACT";
    private boolean excludePlayersAbove = false;
    private int repeatIntervalSeconds = 60;

    // Runtime state (not persisted)
    private boolean registered = false;
    private long lastAnnounceTriggerTime = 0;
    private long lastRepeatTriggerTime = 0;
    private long nextRepeatTime = 0;
    private boolean isRepeatPlaying = false;
    private boolean isTriggerPlaying = false;
    private long activePlaybackId = 0;
    private long playbackStartTime = 0;
    private long currentPlaybackTimeoutMs = BASE_PLAYBACK_TIMEOUT_MS;
    private long lastTriggerEndTime = 0;

    // Stable per-train-stop cooldown map: platformId:routeId:stationIndex -> triggeredAtMs
    private final Map<String, Long> triggeredTrains = new HashMap<>();

    public AnnounceTile(BlockPos pos, BlockState state) {
        super(EATile.EA_BLOCK_TILE, pos, state);
    }

    // Factory for Bootstrap-free JUnit 5 testing
    public static AnnounceTile createForTest(BlockPos pos) {
        return new AnnounceTile((BlockEntityType<?>) null, pos, null);
    }

    private AnnounceTile(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @Override
    public void setWorld(World world) {
        super.setWorld(world);
        if (world != null && !world.isClient && !registered) {
            registered = true;
            Easyannouncement.registerAnnounceTilePosition(this);
        }
    }

    public void onBlockPlaced() {
        if (world != null && !world.isClient) {
            resetRuntimeState();
            syncConfigToPlayers();
        }
    }

    private void resetRuntimeState() {
        triggeredTrains.clear();
        isTriggerPlaying = false;
        isRepeatPlaying = false;
        playbackStartTime = 0;
        nextRepeatTime = 0;
        lastAnnounceTriggerTime = 0;
        lastRepeatTriggerTime = 0;
        lastTriggerEndTime = 0;
    }

    public static RailwayData getRailwayData(World world) {
        return RailwayData.getInstance(world);
    }

    @Override
    public ScreenHandler createMenu(int syncId, PlayerInventory inv, PlayerEntity player) {
        if (player instanceof ServerPlayerEntity serverPlayer) {
            sendConfigPacket(serverPlayer);
        }
        return new MainScreenHandler(syncId, inv, this);
    }

    @Override
    public Packet<ClientPlayPacketListener> toUpdatePacket() {
        return BlockEntityUpdateS2CPacket.create(this);
    }

    @Override
    public NbtCompound toInitialChunkDataNbt() {
        return createNbt();
    }

    // ========================================================================
    // PURE LOGIC HELPERS (unit-testable & shared with client)
    // ========================================================================

    public static String buildTrainStopKey(long platformId, long routeId, int currentStationIndex) {
        return platformId + ":" + routeId + ":" + currentStationIndex;
    }

    public static boolean shouldTriggerTrain(long timeUntilArrivalMs, int thresholdSeconds) {
        if (thresholdSeconds > 0) {
            long thresholdMs = thresholdSeconds * 1000L;
            return timeUntilArrivalMs <= thresholdMs && timeUntilArrivalMs >= thresholdMs - TRIGGER_CATCHUP_WINDOW_MS;
        } else if (thresholdSeconds == 0) {
            return timeUntilArrivalMs <= 500L && timeUntilArrivalMs >= -TRIGGER_CATCHUP_WINDOW_MS;
        } else {
            long thresholdMs = thresholdSeconds * 1000L;
            return timeUntilArrivalMs <= thresholdMs && timeUntilArrivalMs >= thresholdMs - TRIGGER_CATCHUP_WINDOW_MS;
        }
    }

    public static String[] formatLocalHhMm(long epochMillis, ZoneId zone) {
        if (epochMillis <= 0) {
            return new String[]{"00", "00"};
        }
        ZonedDateTime zdt = Instant.ofEpochMilli(epochMillis).atZone(zone != null ? zone : ZoneId.systemDefault());
        return new String[]{
            String.format("%02d", zdt.getHour()),
            String.format("%02d", zdt.getMinute())
        };
    }

    public static boolean isPointInConfiguredRange(double px, double py, double pz, int playerBlockY,
                                                   BlockPos blockPos, int soundRange,
                                                   boolean excludePlayersAbove, boolean boundingBoxEnabled,
                                                   int startX, int startY, int startZ,
                                                   int endX, int endY, int endZ) {
        double dx = px - (blockPos.getX() + 0.5);
        double dy = py - (blockPos.getY() + 0.5);
        double dz = pz - (blockPos.getZ() + 0.5);
        if (dx * dx + dy * dy + dz * dz > (double) soundRange * soundRange) {
            return false;
        }
        if (excludePlayersAbove && playerBlockY > blockPos.getY()) {
            return false;
        }
        if (boundingBoxEnabled) {
            double minX = Math.min(startX, endX);
            double minY = Math.min(startY, endY);
            double minZ = Math.min(startZ, endZ);
            double maxX = Math.max(startX, endX) + 1.0;
            double maxY = Math.max(startY, endY) + 1.0;
            double maxZ = Math.max(startZ, endZ) + 1.0;
            if (px < minX || px > maxX || py < minY || py > maxY || pz < minZ || pz > maxZ) {
                return false;
            }
        }
        return true;
    }

    private long computePlaybackTimeoutMs(List<AnnouncementEntry> entries) {
        long extraDelay = 0;
        for (AnnouncementEntry e : entries) {
            extraDelay += Math.max(0, e.getDelaySeconds()) * 1000L;
        }
        return BASE_PLAYBACK_TIMEOUT_MS + extraDelay;
    }

    // ========================================================================
    // SERVER TICK
    // ========================================================================

    public void tick(World world, BlockPos pos, BlockState state) {
        if (world == null || world.isClient || world.getServer() == null || world.getServer().isStopping()) {
            return;
        }
        if (!(world instanceof ServerWorld serverWorld)) {
            return;
        }

        long currentTime = System.currentTimeMillis();

        // Safety recovery if a client disconnects before sending ANNOUNCEMENT_FINISHED_ID
        if ((isTriggerPlaying || isRepeatPlaying) && playbackStartTime > 0
            && (currentTime - playbackStartTime > currentPlaybackTimeoutMs)) {
            isTriggerPlaying = false;
            isRepeatPlaying = false;
            playbackStartTime = 0;
            lastTriggerEndTime = currentTime;
            int effectiveInterval = Math.max(repeatIntervalSeconds, MIN_REPEAT_INTERVAL_SECONDS);
            nextRepeatTime = currentTime + (effectiveInterval * 1000L);
        }

        List<ServerPlayerEntity> eligiblePlayers = getEligiblePlayers(serverWorld, pos);
        if (eligiblePlayers.isEmpty()) {
            return;
        }

        // Prune expired train stop dedup entries
        triggeredTrains.entrySet().removeIf(e -> currentTime - e.getValue() > TRAIN_STOP_COOLDOWN_MS);

        boolean hasTriggerEntries = !announcementEntries.isEmpty();
        boolean triggeredThisTick = false;

        // 1. Handle train trigger announcements (highest priority)
        if (hasTriggerEntries && !selectedPlatformIds.isEmpty()) {
            RailwayData railwayData = RailwayData.getInstance(world);
            ChosenSchedule chosen = getNextScheduleEntryWithPlatform(railwayData, selectedPlatformIds);
            if (chosen != null && chosen.entry != null) {
                long timeUntilArrivalMs = chosen.entry.arrivalMillis - currentTime;
                String trainKey = buildTrainStopKey(chosen.platformId, chosen.entry.routeId, chosen.entry.currentStationIndex);

                if (!triggeredTrains.containsKey(trainKey)
                    && shouldTriggerTrain(timeUntilArrivalMs, seconds)
                    && currentTime - lastAnnounceTriggerTime >= MIN_TRIGGER_INTERVAL_MS) {

                    triggeredTrains.put(trainKey, currentTime);
                    lastAnnounceTriggerTime = currentTime;
                    triggeredThisTick = true;

                    if (isRepeatPlaying) {
                        for (ServerPlayerEntity player : eligiblePlayers) {
                            AnnounceSendToClient.sendStopPacket(player, pos);
                        }
                        isRepeatPlaying = false;
                    }

                    long playbackId = ++activePlaybackId;
                    isTriggerPlaying = true;
                    playbackStartTime = currentTime;
                    currentPlaybackTimeoutMs = computePlaybackTimeoutMs(announcementEntries);
                    nextRepeatTime = Long.MAX_VALUE;

                    ResolvedScheduleInfo info = resolveScheduleInfo(railwayData, chosen);
                    for (ServerPlayerEntity player : eligiblePlayers) {
                        AnnounceSendToClient.sendAnnounceStartPacket(
                            player, selectedPlatformIds, pos, announcementEntries,
                            info.destination, info.routeType, info.hh, info.mm,
                            info.platformId, info.routeId, info.currentStationIndex,
                            false, playbackId
                        );
                    }
                }
            }
        }

        // 2. Handle repeat announcements (only when no trigger is active)
        if (!triggeredThisTick && !repeatEntries.isEmpty() && !isTriggerPlaying && !isRepeatPlaying) {
            if (lastTriggerEndTime == 0 || currentTime - lastTriggerEndTime >= REPEAT_POST_TRIGGER_DELAY_MS) {
                int effectiveInterval = Math.max(repeatIntervalSeconds, MIN_REPEAT_INTERVAL_SECONDS);
                if (currentTime >= nextRepeatTime && currentTime - lastRepeatTriggerTime >= MIN_TRIGGER_INTERVAL_MS) {
                    long playbackId = ++activePlaybackId;
                    isRepeatPlaying = true;
                    playbackStartTime = currentTime;
                    currentPlaybackTimeoutMs = computePlaybackTimeoutMs(repeatEntries);
                    lastRepeatTriggerTime = currentTime;
                    nextRepeatTime = currentTime + (effectiveInterval * 1000L);

                    RailwayData railwayData = RailwayData.getInstance(world);
                    ChosenSchedule chosen = getNextScheduleEntryWithPlatform(railwayData, selectedPlatformIds);
                    ResolvedScheduleInfo info = resolveScheduleInfo(railwayData, chosen);

                    for (ServerPlayerEntity player : eligiblePlayers) {
                        AnnounceSendToClient.sendAnnounceStartPacket(
                            player, selectedPlatformIds, pos, repeatEntries,
                            info.destination, info.routeType, info.hh, info.mm,
                            info.platformId, info.routeId, info.currentStationIndex,
                            true, playbackId
                        );
                    }
                }
            }
        }
    }

    private List<ServerPlayerEntity> getEligiblePlayers(ServerWorld serverWorld, BlockPos pos) {
        List<ServerPlayerEntity> result = new ArrayList<>();
        for (ServerPlayerEntity player : serverWorld.getPlayers()) {
            if (player.getWorld() == serverWorld && isPointInConfiguredRange(
                player.getX(), player.getY(), player.getZ(), player.getBlockY(),
                pos, soundRange, excludePlayersAbove, boundingBoxEnabled,
                startX, startY, startZ, endX, endY, endZ
            )) {
                result.add(player);
            }
        }
        return result;
    }

    public void onAnnouncementFinished(long playbackId) {
        if (playbackId > 0 && playbackId != activePlaybackId) {
            return;
        }
        if (!isTriggerPlaying && !isRepeatPlaying) {
            return;
        }
        long now = System.currentTimeMillis();
        isTriggerPlaying = false;
        isRepeatPlaying = false;
        playbackStartTime = 0;
        lastTriggerEndTime = now;
        int effectiveInterval = Math.max(repeatIntervalSeconds, MIN_REPEAT_INTERVAL_SECONDS);
        nextRepeatTime = now + (effectiveInterval * 1000L);
    }

    public void onAnnouncementFinished() {
        onAnnouncementFinished(activePlaybackId);
    }

    // ========================================================================
    // MTR 3 SCHEDULE RESOLUTION (uses exact chosen platform for dwellTime!)
    // ========================================================================
    private static final class ChosenSchedule {
        final long platformId;
        final ScheduleEntry entry;
        ChosenSchedule(long platformId, ScheduleEntry entry) {
            this.platformId = platformId;
            this.entry = entry;
        }
    }

    private static final class ResolvedScheduleInfo {
        String destination = "destination_unknown";
        String routeType = "";
        String hh = "00";
        String mm = "00";
        long platformId = -1L;
        long routeId = -1L;
        int currentStationIndex = -1;
    }

    private ResolvedScheduleInfo resolveScheduleInfo(RailwayData railwayData, ChosenSchedule chosen) {
        ResolvedScheduleInfo info = new ResolvedScheduleInfo();
        if (chosen == null || chosen.entry == null || railwayData == null) {
            return info;
        }
        info.platformId = chosen.platformId;
        info.routeId = chosen.entry.routeId;
        info.currentStationIndex = chosen.entry.currentStationIndex;

        final Route route = railwayData.dataCache.routeIdMap.get(chosen.entry.routeId);
        if (route != null) {
            String customDest = route.getDestination(Math.min(chosen.entry.currentStationIndex, Math.max(0, route.platformIds.size() - 1)));
            if (customDest != null && !customDest.isEmpty()) {
                info.destination = extractAfterLastPipe(customDest);
            } else {
                long lastPlatformId = route.getLastPlatformId();
                Station lastStation = railwayData.dataCache.platformIdToStation.get(lastPlatformId);
                if (lastStation != null && lastStation.name != null) {
                    info.destination = extractAfterLastPipe(lastStation.name);
                }
            }

            if (route.routeType != null) {
                switch (route.routeType) {
                    case LIGHT_RAIL:
                        info.routeType = (route.lightRailRouteNumber != null && !route.lightRailRouteNumber.isEmpty())
                            ? extractAfterLastPipe(route.lightRailRouteNumber)
                            : "light_rail";
                        break;
                    case HIGH_SPEED:
                        info.routeType = "high_speed";
                        break;
                    case NORMAL:
                    default:
                        info.routeType = "";
                        break;
                }
            } else if (route.lightRailRouteNumber != null && !route.lightRailRouteNumber.isEmpty()) {
                info.routeType = extractAfterLastPipe(route.lightRailRouteNumber);
            }
        }

        // Compute departure time using the ACTUAL chosen platform's dwellTime
        long departureMillis = chosen.entry.arrivalMillis;
        Platform platform = railwayData.dataCache.platformIdMap.get(chosen.platformId);
        if (platform != null) {
            departureMillis = chosen.entry.arrivalMillis + (platform.getDwellTime() * 1000L);
        }
        String[] hhmm = formatLocalHhMm(departureMillis, ZoneId.systemDefault());
        info.hh = hhmm[0];
        info.mm = hhmm[1];
        return info;
    }

    public static String extractAfterLastPipe(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int doublePipe = raw.indexOf("||");
        String base = doublePipe >= 0 ? raw.substring(0, doublePipe) : raw;
        while (base.endsWith("|")) {
            base = base.substring(0, base.length() - 1);
        }
        int lastPipe = base.lastIndexOf('|');
        String sub = (lastPipe != -1 && lastPipe < base.length() - 1) ? base.substring(lastPipe + 1) : base;
        return sub.toLowerCase(java.util.Locale.ENGLISH).trim();
    }

    private ChosenSchedule getNextScheduleEntryWithPlatform(RailwayData railwayData, List<Long> platformIds) {
        if (railwayData == null || platformIds == null || platformIds.isEmpty()) return null;
        final List<ChosenSchedule> all = new ArrayList<>();
        final long now = System.currentTimeMillis();
        // Allow slightly past arrivalMillis (up to 4s) for 0 / negative seconds trigger catch-up
        final long minMillis = now - TRIGGER_CATCHUP_WINDOW_MS - (Math.max(0, -seconds) * 1000L);
        for (long pid : platformIds) {
            final List<ScheduleEntry> schedules = railwayData.getSchedulesAtPlatform(pid);
            if (schedules != null) {
                for (ScheduleEntry se : schedules) {
                    if (se.arrivalMillis >= minMillis) {
                        all.add(new ChosenSchedule(pid, se));
                    }
                }
            }
        }
        if (all.isEmpty()) return null;
        all.sort((a, b) -> Long.compare(a.entry.arrivalMillis, b.entry.arrivalMillis));

        ChosenSchedule best = null;
        ChosenSchedule bestTerminating = null;
        for (final ChosenSchedule cs : all) {
            final Route r = railwayData.dataCache.routeIdMap.get(cs.entry.routeId);
            if (r == null) continue;
            final boolean isTerminating = cs.entry.currentStationIndex >= r.platformIds.size() - 1;
            if (!isTerminating) {
                best = cs;
                break;
            } else if (bestTerminating == null) {
                bestTerminating = cs;
            }
        }
        return best != null ? best : bestTerminating;
    }

    // ========================================================================
    // NBT SERIALIZATION & COPY-BLOCK HANDLING
    // ========================================================================

    @Override
    public void writeNbt(NbtCompound nbt) {
        super.writeNbt(nbt);
        nbt.putLongArray("PlatformId", selectedPlatformIds.stream().mapToLong(Long::longValue).toArray());
        nbt.putInt("TimeBeforeAnnounce", seconds);

        NbtList entriesList = new NbtList();
        for (AnnouncementEntry entry : announcementEntries) {
            NbtCompound entryNbt = new NbtCompound();
            entry.writeNbt(entryNbt);
            entriesList.add(entryNbt);
        }
        nbt.put("AnnouncementEntries", entriesList);

        if (!announcementEntries.isEmpty()) {
            nbt.putString("SelectedJson", announcementEntries.get(0).getJsonName());
        }

        nbt.putFloat("SoundVolume", soundVolume);
        nbt.putInt("SoundRange", soundRange);
        nbt.putString("AttenuationType", attenuationType);
        nbt.putBoolean("BoundingBoxEnabled", boundingBoxEnabled);
        nbt.putInt("StartX", startX);
        nbt.putInt("StartY", startY);
        nbt.putInt("StartZ", startZ);
        nbt.putInt("EndX", endX);
        nbt.putInt("EndY", endY);
        nbt.putInt("EndZ", endZ);

        NbtList repeatEntriesList = new NbtList();
        for (AnnouncementEntry entry : repeatEntries) {
            NbtCompound entryNbt = new NbtCompound();
            entry.writeNbt(entryNbt);
            repeatEntriesList.add(entryNbt);
        }
        nbt.put("RepeatEntries", repeatEntriesList);

        nbt.putString("TriggerMode", triggerMode);
        nbt.putBoolean("ExcludePlayersAbove", excludePlayersAbove);
        nbt.putInt("RepeatIntervalSeconds", repeatIntervalSeconds);

        // Save origin position for Ctrl+Middle-Click / /clone / Structure copy detection
        nbt.putInt("SavedPosX", pos.getX());
        nbt.putInt("SavedPosY", pos.getY());
        nbt.putInt("SavedPosZ", pos.getZ());
    }

    @Override
    public void readNbt(NbtCompound nbt) {
        super.readNbt(nbt);
        selectedPlatformIds.clear();
        for (long id : nbt.getLongArray("PlatformId")) {
            selectedPlatformIds.add(id);
        }
        seconds = nbt.getInt("TimeBeforeAnnounce");

        announcementEntries.clear();
        if (nbt.contains("AnnouncementEntries")) {
            NbtList entriesList = nbt.getList("AnnouncementEntries", 10);
            for (int i = 0; i < entriesList.size(); i++) {
                NbtCompound entryNbt = entriesList.getCompound(i);
                AnnouncementEntry entry = new AnnouncementEntry();
                entry.readNbt(entryNbt);
                announcementEntries.add(entry);
            }
        } else if (nbt.contains("SelectedJson")) {
            String legacyJson = nbt.getString("SelectedJson");
            if (!legacyJson.isEmpty()) {
                announcementEntries.add(new AnnouncementEntry(legacyJson, 0));
            }
        } else if (!selectedPlatformIds.isEmpty()) {
            // Only inject default for very old legacy blocks with neither AnnouncementEntries nor SelectedJson
            announcementEntries.add(new AnnouncementEntry("station_bell", 0));
        }

        float loadedVolume = nbt.contains("SoundVolume") ? nbt.getFloat("SoundVolume") : 2.0F;
        soundVolume = (!Float.isFinite(loadedVolume) || loadedVolume <= 0.0F)
            ? 2.0F
            : Math.max(0.1F, Math.min(3.0F, loadedVolume));
        int loadedRange = nbt.contains("SoundRange") ? nbt.getInt("SoundRange") : 64;
        soundRange = loadedRange <= 0 ? 64 : Math.max(16, Math.min(128, loadedRange));
        String loadedAtten = nbt.contains("AttenuationType") ? nbt.getString("AttenuationType") : "LINEAR";
        attenuationType = ("LINEAR".equals(loadedAtten) || "NONE".equals(loadedAtten)) ? loadedAtten : "LINEAR";
        boundingBoxEnabled = nbt.contains("BoundingBoxEnabled") && nbt.getBoolean("BoundingBoxEnabled");
        startX = nbt.contains("StartX") ? nbt.getInt("StartX") : -100;
        startY = nbt.contains("StartY") ? nbt.getInt("StartY") : -64;
        startZ = nbt.contains("StartZ") ? nbt.getInt("StartZ") : -100;
        endX = nbt.contains("EndX") ? nbt.getInt("EndX") : 100;
        endY = nbt.contains("EndY") ? nbt.getInt("EndY") : 320;
        endZ = nbt.contains("EndZ") ? nbt.getInt("EndZ") : 100;
        String loadedTriggerMode = nbt.contains("TriggerMode") ? nbt.getString("TriggerMode") : "EXACT";
        triggerMode = (loadedTriggerMode == null || loadedTriggerMode.trim().isEmpty()) ? "EXACT" : loadedTriggerMode;

        repeatEntries.clear();
        if (nbt.contains("RepeatEntries")) {
            NbtList repeatEntriesList = nbt.getList("RepeatEntries", 10);
            for (int i = 0; i < repeatEntriesList.size(); i++) {
                NbtCompound entryNbt = repeatEntriesList.getCompound(i);
                AnnouncementEntry entry = new AnnouncementEntry();
                entry.readNbt(entryNbt);
                repeatEntries.add(entry);
            }
        }

        excludePlayersAbove = nbt.contains("ExcludePlayersAbove") && nbt.getBoolean("ExcludePlayersAbove");
        int loadedRepeatInterval = nbt.contains("RepeatIntervalSeconds") ? nbt.getInt("RepeatIntervalSeconds") : 60;
        repeatIntervalSeconds = loadedRepeatInterval < 1 ? 60 : loadedRepeatInterval;

        // Detect copied / cloned block
        if (nbt.contains("SavedPosX") && nbt.contains("SavedPosY") && nbt.contains("SavedPosZ")) {
            int savedX = nbt.getInt("SavedPosX");
            int savedY = nbt.getInt("SavedPosY");
            int savedZ = nbt.getInt("SavedPosZ");
            if (savedX != pos.getX() || savedY != pos.getY() || savedZ != pos.getZ()) {
                int dx = pos.getX() - savedX;
                int dy = pos.getY() - savedY;
                int dz = pos.getZ() - savedZ;
                if (boundingBoxEnabled) {
                    startX += dx;
                    startY += dy;
                    startZ += dz;
                    endX += dx;
                    endY += dy;
                    endZ += dz;
                }
                long horizDistSq = (long) dx * dx + (long) dz * dz;
                if (horizDistSq > COPY_CROSS_STATION_THRESHOLD_SQ) {
                    selectedPlatformIds.clear();
                }
            }
        }

        registered = false;
        resetRuntimeState();
    }

    @Override
    public void writeScreenOpeningData(ServerPlayerEntity serverPlayerEntity, PacketByteBuf packetByteBuf) {
        packetByteBuf.writeBlockPos(this.pos);
    }

    private void sendConfigPacket(ServerPlayerEntity player) {
        AnnounceSendToClient.sendToClient(
            player, pos, seconds, selectedPlatformIds, announcementEntries,
            repeatEntries, soundVolume, soundRange, attenuationType, boundingBoxEnabled,
            startX, startY, startZ, endX, endY, endZ, triggerMode, excludePlayersAbove, repeatIntervalSeconds
        );
    }

    public void syncConfigToPlayers() {
        super.markDirty();
        if (world != null && !world.isClient) {
            BlockState st = world.getBlockState(pos);
            world.updateListeners(pos, st, st, Block.NOTIFY_ALL);
            if (world instanceof ServerWorld serverWorld) {
                for (ServerPlayerEntity player : serverWorld.getPlayers()) {
                    sendConfigPacket(player);
                }
            }
        }
    }

    @Override
    public void markDirty() {
        super.markDirty();
        if (world != null && !world.isClient) {
            BlockState st = world.getBlockState(pos);
            world.updateListeners(pos, st, st, Block.NOTIFY_ALL);
        }
    }

    public void updateConfig(int seconds, List<Long> selectedPlatforms, List<AnnouncementEntry> entries,
                             List<AnnouncementEntry> repeatEntries,
                             float volume, int range, String attenuationType,
                             boolean boundingBoxEnabled,
                             int startX, int startY, int startZ,
                             int endX, int endY, int endZ,
                             String triggerMode, boolean excludePlayersAbove,
                             int repeatIntervalSeconds) {
        this.seconds = seconds;
        this.selectedPlatformIds = new ArrayList<>(selectedPlatforms);
        this.announcementEntries = new ArrayList<>(entries);
        this.repeatEntries = new ArrayList<>(repeatEntries);
        this.soundVolume = Math.max(0.1F, Math.min(3.0F, volume));
        this.soundRange = Math.max(16, Math.min(128, range));
        this.attenuationType = attenuationType != null ? attenuationType : "LINEAR";
        this.boundingBoxEnabled = boundingBoxEnabled;
        this.startX = startX;
        this.startY = startY;
        this.startZ = startZ;
        this.endX = endX;
        this.endY = endY;
        this.endZ = endZ;
        this.triggerMode = triggerMode != null ? triggerMode : "EXACT";
        this.excludePlayersAbove = excludePlayersAbove;
        this.repeatIntervalSeconds = Math.max(1, repeatIntervalSeconds);
        this.triggeredTrains.clear();
        this.syncConfigToPlayers();
    }

    // ========================================================================
    // GETTERS & SETTERS
    // ========================================================================

    @Override
    public Text getDisplayName() {
        return Text.translatable(getCachedState().getBlock().getTranslationKey());
    }

    public List<Long> getSelectedPlatformIds() { return new ArrayList<>(selectedPlatformIds); }
    public void setSelectedPlatformIds(List<Long> selectedPlatformIds) {
        if (!this.selectedPlatformIds.equals(selectedPlatformIds)) {
            this.selectedPlatformIds = new ArrayList<>(selectedPlatformIds);
            triggeredTrains.clear();
            markDirty();
        }
    }
    public int getSeconds() { return seconds; }
    public void setSeconds(int seconds) {
        if (this.seconds != seconds) { this.seconds = seconds; markDirty(); }
    }
    public float getSoundVolume() { return soundVolume; }
    public void setSoundVolume(float soundVolume) {
        this.soundVolume = Math.max(0.1F, Math.min(3.0F, soundVolume));
        markDirty();
    }
    public int getSoundRange() { return soundRange; }
    public void setSoundRange(int soundRange) {
        this.soundRange = Math.max(16, Math.min(128, soundRange));
        markDirty();
    }
    public String getAttenuationType() { return attenuationType; }
    public void setAttenuationType(String attenuationType) {
        if (attenuationType != null && !this.attenuationType.equals(attenuationType)) {
            this.attenuationType = attenuationType;
            markDirty();
        }
    }
    public int getStartX() { return startX; }
    public void setStartX(int v) { if (startX != v) { startX = v; markDirty(); } }
    public int getStartY() { return startY; }
    public void setStartY(int v) { if (startY != v) { startY = v; markDirty(); } }
    public int getStartZ() { return startZ; }
    public void setStartZ(int v) { if (startZ != v) { startZ = v; markDirty(); } }
    public int getEndX() { return endX; }
    public void setEndX(int v) { if (endX != v) { endX = v; markDirty(); } }
    public int getEndY() { return endY; }
    public void setEndY(int v) { if (endY != v) { endY = v; markDirty(); } }
    public int getEndZ() { return endZ; }
    public void setEndZ(int v) { if (endZ != v) { endZ = v; markDirty(); } }
    public boolean isBoundingBoxEnabled() { return boundingBoxEnabled; }
    public void setBoundingBoxEnabled(boolean v) { if (boundingBoxEnabled != v) { boundingBoxEnabled = v; markDirty(); } }
    public String getTriggerMode() { return triggerMode; }
    public void setTriggerMode(String v) { if (v != null && !v.equals(triggerMode)) { triggerMode = v; markDirty(); } }
    public boolean hasRepeatEntries() { return !repeatEntries.isEmpty(); }
    public List<AnnouncementEntry> getRepeatEntries() { return new ArrayList<>(repeatEntries); }
    public void setRepeatEntries(List<AnnouncementEntry> entries) {
        if (!repeatEntries.equals(entries)) { repeatEntries = new ArrayList<>(entries); markDirty(); }
    }
    public boolean isExcludePlayersAbove() { return excludePlayersAbove; }
    public void setExcludePlayersAbove(boolean v) { if (excludePlayersAbove != v) { excludePlayersAbove = v; markDirty(); } }
    public int getRepeatIntervalSeconds() { return repeatIntervalSeconds; }
    public void setRepeatIntervalSeconds(int v) { if (repeatIntervalSeconds != v) { repeatIntervalSeconds = Math.max(1, v); markDirty(); } }
    public List<AnnouncementEntry> getAnnouncementEntries() { return new ArrayList<>(announcementEntries); }
    public void setAnnouncementEntries(List<AnnouncementEntry> entries) {
        if (!announcementEntries.equals(entries)) { announcementEntries = new ArrayList<>(entries); markDirty(); }
    }
    public String getSelectedJson() {
        return announcementEntries.isEmpty() ? "" : announcementEntries.get(0).getJsonName();
    }
    public void setSelectedJson(String json) {
        announcementEntries.clear();
        if (json != null && !json.trim().isEmpty()) {
            announcementEntries.add(new AnnouncementEntry(json, 0));
        }
        markDirty();
    }
    public boolean isTriggerPlaying() { return isTriggerPlaying; }
    public boolean isRepeatPlaying() { return isRepeatPlaying; }
    public long getActivePlaybackId() { return activePlaybackId; }
    public long getNextRepeatTime() { return nextRepeatTime; }

    public long startSimulatedTriggerForTest(List<AnnouncementEntry> entries, long nowMs) {
        long playbackId = ++activePlaybackId;
        isTriggerPlaying = true;
        isRepeatPlaying = false;
        playbackStartTime = nowMs;
        currentPlaybackTimeoutMs = computePlaybackTimeoutMs(entries != null ? entries : List.of());
        nextRepeatTime = Long.MAX_VALUE;
        return playbackId;
    }

    public long startSimulatedRepeatForTest(List<AnnouncementEntry> entries, long nowMs) {
        long playbackId = ++activePlaybackId;
        isRepeatPlaying = true;
        playbackStartTime = nowMs;
        currentPlaybackTimeoutMs = computePlaybackTimeoutMs(entries != null ? entries : List.of());
        return playbackId;
    }

    public void sync() { syncConfigToPlayers(); }
    public World getWorld() { return world; }
}
