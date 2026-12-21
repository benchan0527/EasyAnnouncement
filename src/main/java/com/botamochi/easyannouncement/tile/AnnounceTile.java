package com.botamochi.easyannouncement.tile;

import com.botamochi.easyannouncement.Easyannouncement;
import com.botamochi.easyannouncement.data.AnnouncementEntry;
import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.registry.EATile;
import com.botamochi.easyannouncement.screen.MainScreenHandler;
import net.fabricmc.fabric.api.screenhandler.v1.ExtendedScreenHandlerFactory;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtList;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.listener.ClientPlayPacketListener;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.BlockEntityUpdateS2CPacket;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.mtr.core.operation.ArrivalResponse;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongAVLTreeSet;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mod.data.ArrivalsCacheServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class AnnounceTile extends BlockEntity implements ExtendedScreenHandlerFactory {
    private static final Logger LOGGER = LoggerFactory.getLogger("EasyAnnouncement");

    public static final long TRIGGER_CATCHUP_WINDOW_MS = 4000L;
    public static final long TRAIN_DEDUP_EXPIRY_MS = 45_000L;
    public static final long SAME_TRAIN_ARRIVAL_TOLERANCE_MS = 25_000L;
    public static final long COPY_CROSS_STATION_THRESHOLD_SQ = 32L * 32L;
    public static final int COPY_MAX_VERTICAL_DELTA = 6;
    private static final long MIN_TRIGGER_INTERVAL_MS = 1000L;
    private static final long REPEAT_POST_TRIGGER_DELAY_MS = 5000L;
    private static final long AUTO_DETECT_INTERVAL_MS = 3000L;
    private static final long AUTO_DETECT_BACKOFF_MS = 10_000L;
    private static final int MIN_REPEAT_INTERVAL_SECONDS = 1;
    private static final long BASE_PLAYBACK_TIMEOUT_MS = 120_000L;

    private int seconds = 0;
    private List<Long> selectedPlatformIds = new ArrayList<>();
    private List<Long> selectedRouteIds = new ArrayList<>();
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
    private boolean needsLegacyMigration = false;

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
    private long lastAutoDetectRequestTime = 0;
    private long autoDetectCooldownMs = AUTO_DETECT_INTERVAL_MS;

    // Stable per-train deduplication: key = platformId:routeId:departureIndex -> TriggeredTrainRecord
    private static final class TriggeredTrainRecord {
        final long triggeredAtMs;
        final long arrivalMs;

        TriggeredTrainRecord(long triggeredAtMs, long arrivalMs) {
            this.triggeredAtMs = triggeredAtMs;
            this.arrivalMs = arrivalMs;
        }
    }

    private final Map<String, TriggeredTrainRecord> triggeredTrains = new HashMap<>();
    private final Set<UUID> configSentPlayers = new HashSet<>();
    private final Set<UUID> activePlaybackListeners = new HashSet<>();

    // Kept for backward compatibility with older packet signatures
    public static class ClientArrivalData {
        public long arrivalTime;
        public long platformId;
        public long routeId;
        public int currentStationIndex;
        public String destination;
        public String routeName;
        public String platformName;

        public ClientArrivalData(long arrivalTime, long platformId, long routeId, int currentStationIndex,
                                 String destination, String routeName, String platformName) {
            this.arrivalTime = arrivalTime;
            this.platformId = platformId;
            this.routeId = routeId;
            this.currentStationIndex = currentStationIndex;
            this.destination = destination;
            this.routeName = routeName;
            this.platformName = platformName;
        }
    }

    public AnnounceTile(BlockPos pos, BlockState state) {
        super(EATile.EA_BLOCK_TILE, pos, state);
    }

    // Factory for unit testing NBT/copy-block logic without full Minecraft Bootstrap
    public static AnnounceTile createForTest(BlockPos pos) {
        return new AnnounceTile((net.minecraft.block.entity.BlockEntityType<?>) null, pos, null);
    }

    private AnnounceTile(net.minecraft.block.entity.BlockEntityType<?> type, BlockPos pos, BlockState state) {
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
        lastAutoDetectRequestTime = 0;
        autoDetectCooldownMs = AUTO_DETECT_INTERVAL_MS;
        configSentPlayers.clear();
        activePlaybackListeners.clear();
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
    // PURE LOGIC HELPERS (public static for unit testing & client/server parity)
    // ========================================================================

    public static String buildTrainKey(long platformId, long routeId, long departureIndex) {
        return platformId + ":" + routeId + ":" + departureIndex;
    }

    /**
     * Multi-siding dedup guard: different sidings on the same route can share departureIndex (0, 1, ...),
     * so treat two records with the same key as the same train only when their arrival times are within 25s.
     */
    public static boolean isSameTrainArrival(Long previousArrivalMs, long currentArrivalMs) {
        return previousArrivalMs != null && Math.abs(currentArrivalMs - previousArrivalMs) < SAME_TRAIN_ARRIVAL_TOLERANCE_MS;
    }

    public static final class ArrivalCandidate {
        public final long routeId;
        public final boolean terminating;
        public final long departureMs;

        public ArrivalCandidate(long routeId, boolean terminating, long departureMs) {
            this.routeId = routeId;
            this.terminating = terminating;
            this.departureMs = departureMs;
        }
    }

    /**
     * Pure route & terminating filter (unit-testable without MTR Simulator runtime).
     */
    public static List<ArrivalCandidate> filterArrivalCandidates(List<ArrivalCandidate> arrivals,
                                                                 List<Long> selectedRouteIds,
                                                                 long nowMs, boolean forRepeat) {
        if (arrivals == null || arrivals.isEmpty()) return List.of();
        List<ArrivalCandidate> routeFiltered = new ArrayList<>();
        boolean filterRoutes = selectedRouteIds != null && !selectedRouteIds.isEmpty();
        for (ArrivalCandidate c : arrivals) {
            if (!filterRoutes || selectedRouteIds.contains(c.routeId)) {
                routeFiltered.add(c);
            }
        }
        if (routeFiltered.isEmpty()) return List.of();
        if (forRepeat) {
            List<ArrivalCandidate> result = new ArrayList<>();
            for (ArrivalCandidate c : routeFiltered) {
                if (!c.terminating && c.departureMs >= nowMs) {
                    result.add(c);
                }
            }
            return result;
        }
        boolean hasNonTerminating = false;
        for (ArrivalCandidate c : routeFiltered) {
            if (!c.terminating) {
                hasNonTerminating = true;
                break;
            }
        }
        if (!hasNonTerminating) return routeFiltered;
        List<ArrivalCandidate> nonTerminating = new ArrayList<>();
        for (ArrivalCandidate c : routeFiltered) {
            if (!c.terminating) {
                nonTerminating.add(c);
            }
        }
        return nonTerminating;
    }

    private static List<ArrivalResponse> filterCandidateArrivals(List<ArrivalResponse> arrivals,
                                                                 List<Long> selectedRouteIds,
                                                                 long millisOffset, long nowMs, boolean forRepeat) {
        if (arrivals == null || arrivals.isEmpty()) return List.of();
        List<ArrivalResponse> routeFiltered = new ArrayList<>();
        boolean filterRoutes = selectedRouteIds != null && !selectedRouteIds.isEmpty();
        for (ArrivalResponse r : arrivals) {
            if (!filterRoutes || selectedRouteIds.contains(r.getRouteId())) {
                routeFiltered.add(r);
            }
        }
        if (routeFiltered.isEmpty()) return List.of();
        if (forRepeat) {
            List<ArrivalResponse> result = new ArrayList<>();
            for (ArrivalResponse r : routeFiltered) {
                if (!r.getIsTerminating() && (r.getDeparture() - millisOffset) >= nowMs) {
                    result.add(r);
                }
            }
            return result;
        }
        boolean hasNonTerminating = false;
        for (ArrivalResponse r : routeFiltered) {
            if (!r.getIsTerminating()) {
                hasNonTerminating = true;
                break;
            }
        }
        if (!hasNonTerminating) return routeFiltered;
        List<ArrivalResponse> nonTerminating = new ArrayList<>();
        for (ArrivalResponse r : routeFiltered) {
            if (!r.getIsTerminating()) {
                nonTerminating.add(r);
            }
        }
        return nonTerminating;
    }

    /**
     * Decide whether an approaching/arrived train should trigger an announcement right now.
     * Uses a 4-second catch-up window so server TPS lag or 1s ArrivalsCacheServer refresh
     * never skips the exact second.
     */
    public static boolean shouldTriggerTrain(long timeUntilArrivalMs, long departureMs, long nowMs, int thresholdSeconds) {
        if (thresholdSeconds > 0) {
            long thresholdMs = thresholdSeconds * 1000L;
            return timeUntilArrivalMs <= thresholdMs
                && timeUntilArrivalMs >= thresholdMs - TRIGGER_CATCHUP_WINDOW_MS
                && departureMs > nowMs;
        } else if (thresholdSeconds == 0) {
            return timeUntilArrivalMs <= 500L
                && (timeUntilArrivalMs >= -TRIGGER_CATCHUP_WINDOW_MS || departureMs > nowMs);
        } else {
            long thresholdMs = thresholdSeconds * 1000L;
            return timeUntilArrivalMs <= thresholdMs
                && timeUntilArrivalMs >= thresholdMs - TRIGGER_CATCHUP_WINDOW_MS;
        }
    }

    /**
     * Format epoch milliseconds into local HH and MM strings using the given timezone.
     */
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

    /**
     * Unified range / bounding-box / excludePlayersAbove check used by BOTH server and client.
     * Bounding box coordinates are world coordinates (matching /ea1 and /ea2), with inclusive max block face (+1.0).
     */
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
        long maxDelayMs = 0;
        for (AnnouncementEntry e : entries) {
            maxDelayMs = Math.max(maxDelayMs, Math.max(0, e.getDelaySeconds()) * 1000L);
        }
        return BASE_PLAYBACK_TIMEOUT_MS + maxDelayMs;
    }

    // ========================================================================
    // SERVER-SIDE TICK (SINGLE AUTHORITY)
    // ========================================================================

    public void tick(World world, BlockPos pos, BlockState state) {
        if (world == null || world.isClient || world.getServer() == null || world.getServer().isStopping()) {
            return;
        }
        if (!(world instanceof ServerWorld serverWorld)) {
            return;
        }

        long currentTime = System.currentTimeMillis();

        // Recover if a client disconnected before sending ANNOUNCEMENT_FINISHED_ID
        if ((isTriggerPlaying || isRepeatPlaying) && playbackStartTime > 0
            && (currentTime - playbackStartTime > currentPlaybackTimeoutMs)) {
            finishActivePlayback(currentTime);
        }

        // Collect eligible players in this world & range
        List<ServerPlayerEntity> eligiblePlayers = getEligiblePlayers(serverWorld, pos);

        // Prune active listeners who left range or disconnected; release lock immediately if nobody is listening
        if ((isTriggerPlaying || isRepeatPlaying) && !activePlaybackListeners.isEmpty()) {
            Set<UUID> eligibleUuids = new HashSet<>();
            for (ServerPlayerEntity p : eligiblePlayers) {
                eligibleUuids.add(p.getUuid());
            }
            activePlaybackListeners.retainAll(eligibleUuids);
            if (activePlaybackListeners.isEmpty()) {
                finishActivePlayback(currentTime);
            }
        }

        // Sync config packet to players entering range (for client volume/range/boundingBox)
        for (ServerPlayerEntity player : eligiblePlayers) {
            if (configSentPlayers.add(player.getUuid())) {
                sendConfigPacket(player);
            }
        }
        configSentPlayers.removeIf(uuid -> {
            ServerPlayerEntity p = serverWorld.getServer().getPlayerManager().getPlayer(uuid);
            return p == null || !isPlayerEligible(p, serverWorld, pos);
        });

        // Auto-detect nearby platforms if none are selected and a player is nearby
        if (selectedPlatformIds.isEmpty()) {
            if (!eligiblePlayers.isEmpty() && currentTime - lastAutoDetectRequestTime >= autoDetectCooldownMs) {
                AnnounceSendToClient.sendAutoDetectRequest(eligiblePlayers.get(0), pos);
                lastAutoDetectRequestTime = currentTime;
            }
            // Still allow repeat announcements even if no platforms are selected!
            handleRepeatTick(serverWorld, pos, eligiblePlayers, null, 0L, currentTime);
            return;
        }

        if (eligiblePlayers.isEmpty()) {
            return;
        }

        // Query real MTR 4 arrivals directly on the server!
        ObjectArrayList<ArrivalResponse> arrivals = null;
        long millisOffset = 0L;
        try {
            ArrivalsCacheServer cache = ArrivalsCacheServer.getInstance(
                new org.mtr.mapping.holder.ServerWorld(serverWorld)
            );
            LongAVLTreeSet platformSet = new LongAVLTreeSet();
            for (Long pid : selectedPlatformIds) {
                if (pid != null) platformSet.add(pid.longValue());
            }
            arrivals = cache.requestArrivals(platformSet);
            millisOffset = cache.getMillisOffset();
        } catch (Throwable t) {
            LOGGER.debug("[EasyAnnouncement] MTR 4 ArrivalsCacheServer query failed at {}: {}", pos, t.getMessage());
        }

        // Prune expired train dedup entries
        triggeredTrains.entrySet().removeIf(e -> currentTime - e.getValue().triggeredAtMs > TRAIN_DEDUP_EXPIRY_MS);

        boolean hasTriggerEntries = !announcementEntries.isEmpty();
        boolean triggeredThisTick = false;

        // 1. Handle train trigger announcements (highest priority)
        List<ArrivalResponse> triggerArrivals = filterCandidateArrivals(arrivals, selectedRouteIds, millisOffset, currentTime, false);
        if (hasTriggerEntries && !triggerArrivals.isEmpty()) {
            for (ArrivalResponse resp : triggerArrivals) {
                long arrivalMs = resp.getArrival() - millisOffset;
                long departureMs = resp.getDeparture() - millisOffset;
                long timeUntilArrivalMs = arrivalMs - currentTime;
                String trainKey = buildTrainKey(resp.getPlatformId(), resp.getRouteId(), resp.getDepartureIndex());
                TriggeredTrainRecord prevRecord = triggeredTrains.get(trainKey);
                boolean alreadyTriggered = prevRecord != null && isSameTrainArrival(prevRecord.arrivalMs, arrivalMs);

                if (!alreadyTriggered
                    && shouldTriggerTrain(timeUntilArrivalMs, departureMs, currentTime, seconds)
                    && currentTime - lastAnnounceTriggerTime >= MIN_TRIGGER_INTERVAL_MS) {

                    triggeredTrains.put(trainKey, new TriggeredTrainRecord(currentTime, arrivalMs));
                    lastAnnounceTriggerTime = currentTime;
                    triggeredThisTick = true;

                    // Interrupt any currently playing repeat announcement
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
                    activePlaybackListeners.clear();

                    long timeForDisplay = departureMs > arrivalMs ? departureMs : arrivalMs;
                    String[] hhmm = formatLocalHhMm(timeForDisplay, ZoneId.systemDefault());
                    String dest = resp.getDestination() != null ? resp.getDestination() : "";
                    String routeName = resp.getRouteName() != null ? resp.getRouteName() : "";
                    String routeNumber = resp.getRouteNumber() != null ? resp.getRouteNumber() : "";
                    String platformName = resp.getPlatformName() != null ? resp.getPlatformName() : "";
                    int stationIdxHint = resp.getIsTerminating() ? -2 : -1;

                    for (ServerPlayerEntity player : eligiblePlayers) {
                        activePlaybackListeners.add(player.getUuid());
                        AnnounceSendToClient.sendAnnounceStartPacket(
                            player, selectedPlatformIds, pos, announcementEntries,
                            dest, routeNumber, hhmm[0], hhmm[1],
                            resp.getPlatformId(), resp.getRouteId(), stationIdxHint,
                            false, platformName, routeName, routeNumber, playbackId
                        );
                    }
                    break; // One trigger per tick
                }
            }
        }

        // 2. Handle repeat announcements (only when no trigger is active)
        if (!triggeredThisTick) {
            List<ArrivalResponse> repeatArrivals = filterCandidateArrivals(arrivals, selectedRouteIds, millisOffset, currentTime, true);
            ArrivalResponse soonest = !repeatArrivals.isEmpty() ? repeatArrivals.get(0) : null;
            handleRepeatTick(serverWorld, pos, eligiblePlayers, soonest, millisOffset, currentTime);
        }
    }

    private void handleRepeatTick(ServerWorld serverWorld, BlockPos pos, List<ServerPlayerEntity> eligiblePlayers,
                                  ArrivalResponse soonest, long millisOffset, long currentTime) {
        if (repeatEntries.isEmpty() || eligiblePlayers.isEmpty()) {
            return;
        }
        if (isTriggerPlaying || isRepeatPlaying) {
            return;
        }
        if (lastTriggerEndTime > 0 && currentTime - lastTriggerEndTime < REPEAT_POST_TRIGGER_DELAY_MS) {
            return;
        }

        int effectiveInterval = Math.max(repeatIntervalSeconds, MIN_REPEAT_INTERVAL_SECONDS);
        if (currentTime < nextRepeatTime || currentTime - lastRepeatTriggerTime < MIN_TRIGGER_INTERVAL_MS) {
            return;
        }

        long playbackId = ++activePlaybackId;
        isRepeatPlaying = true;
        playbackStartTime = currentTime;
        currentPlaybackTimeoutMs = computePlaybackTimeoutMs(repeatEntries);
        lastRepeatTriggerTime = currentTime;
        nextRepeatTime = currentTime + (effectiveInterval * 1000L);
        activePlaybackListeners.clear();

        String dest = "";
        String routeName = "";
        String routeNumber = "";
        String platformName = "";
        long platformId = -1L;
        long routeId = -1L;
        String[] hhmm = {"00", "00"};

        if (soonest != null) {
            long arrivalMs = soonest.getArrival() - millisOffset;
            long departureMs = soonest.getDeparture() - millisOffset;
            hhmm = formatLocalHhMm(departureMs > arrivalMs ? departureMs : arrivalMs, ZoneId.systemDefault());
            dest = soonest.getDestination() != null ? soonest.getDestination() : "";
            routeName = soonest.getRouteName() != null ? soonest.getRouteName() : "";
            routeNumber = soonest.getRouteNumber() != null ? soonest.getRouteNumber() : "";
            platformName = soonest.getPlatformName() != null ? soonest.getPlatformName() : "";
            platformId = soonest.getPlatformId();
            routeId = soonest.getRouteId();
        }

        for (ServerPlayerEntity player : eligiblePlayers) {
            activePlaybackListeners.add(player.getUuid());
            AnnounceSendToClient.sendAnnounceStartPacket(
                player, selectedPlatformIds, pos, repeatEntries,
                dest, routeNumber, hhmm[0], hhmm[1],
                platformId, routeId, -1,
                true, platformName, routeName, routeNumber, playbackId
            );
        }
    }

    private List<ServerPlayerEntity> getEligiblePlayers(ServerWorld serverWorld, BlockPos pos) {
        List<ServerPlayerEntity> result = new ArrayList<>();
        for (ServerPlayerEntity player : serverWorld.getPlayers()) {
            if (isPlayerEligible(player, serverWorld, pos)) {
                result.add(player);
            }
        }
        return result;
    }

    private boolean isPlayerEligible(ServerPlayerEntity player, ServerWorld serverWorld, BlockPos pos) {
        if (player.getWorld() != serverWorld) {
            return false;
        }
        return isPointInConfiguredRange(
            player.getX(), player.getY(), player.getZ(), player.getBlockY(),
            pos, soundRange, excludePlayersAbove, boundingBoxEnabled,
            startX, startY, startZ, endX, endY, endZ
        );
    }

    private void finishActivePlayback(long now) {
        isTriggerPlaying = false;
        isRepeatPlaying = false;
        playbackStartTime = 0;
        activePlaybackListeners.clear();
        lastTriggerEndTime = now;
        int effectiveInterval = Math.max(repeatIntervalSeconds, MIN_REPEAT_INTERVAL_SECONDS);
        nextRepeatTime = now + (effectiveInterval * 1000L);
    }

    public void onAnnouncementFinished(UUID playerUuid, long playbackId) {
        // Ignore stale finish notifications from earlier playbacks
        if (playbackId > 0 && playbackId != activePlaybackId) {
            return;
        }
        if (!isTriggerPlaying && !isRepeatPlaying) {
            return;
        }
        if (playerUuid != null && !activePlaybackListeners.isEmpty()) {
            activePlaybackListeners.remove(playerUuid);
            if (!activePlaybackListeners.isEmpty()) {
                // Other players in range are still listening to this announcement
                return;
            }
        }
        finishActivePlayback(System.currentTimeMillis());
    }

    public void onAnnouncementFinished(long playbackId) {
        onAnnouncementFinished(null, playbackId);
    }

    public void onAnnouncementFinished() {
        onAnnouncementFinished(null, activePlaybackId);
    }

    public long startSimulatedTriggerForTest(List<UUID> listenerUuids, long nowMs) {
        long playbackId = ++activePlaybackId;
        isTriggerPlaying = true;
        isRepeatPlaying = false;
        playbackStartTime = nowMs;
        activePlaybackListeners.clear();
        if (listenerUuids != null) {
            activePlaybackListeners.addAll(listenerUuids);
        }
        return playbackId;
    }

    public boolean isTriggerPlaying() { return isTriggerPlaying; }
    public boolean isRepeatPlaying() { return isRepeatPlaying; }
    public long getActivePlaybackId() { return activePlaybackId; }

    public static boolean isUsableAt(AnnounceTile tile, double px, double py, double pz) {
        if (tile == null || tile.isRemoved()) {
            return false;
        }
        double dx = px - (tile.getPos().getX() + 0.5);
        double dy = py - (tile.getPos().getY() + 0.5);
        double dz = pz - (tile.getPos().getZ() + 0.5);
        return (dx * dx + dy * dy + dz * dz) <= 64.0;
    }

    public void onAutoDetectEmpty() {
        this.autoDetectCooldownMs = AUTO_DETECT_BACKOFF_MS;
        this.lastAutoDetectRequestTime = System.currentTimeMillis();
    }

    // ========================================================================
    // NBT SERIALIZATION & COPY-BLOCK HANDLING
    // ========================================================================

    @Override
    public void writeNbt(NbtCompound nbt) {
        super.writeNbt(nbt);
        nbt.putLongArray("PlatformId", selectedPlatformIds.stream().mapToLong(Long::longValue).toArray());
        nbt.putLongArray("SelectedRouteIds", selectedRouteIds.stream().mapToLong(Long::longValue).toArray());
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
        nbt.putString("TriggerMode", triggerMode);
        nbt.putBoolean("ExcludePlayersAbove", excludePlayersAbove);
        nbt.putInt("RepeatIntervalSeconds", repeatIntervalSeconds);
        nbt.putBoolean("NeedsLegacyMigration", needsLegacyMigration);

        NbtList repeatEntriesList = new NbtList();
        for (AnnouncementEntry entry : repeatEntries) {
            NbtCompound entryNbt = new NbtCompound();
            entry.writeNbt(entryNbt);
            repeatEntriesList.add(entryNbt);
        }
        nbt.put("RepeatEntries", repeatEntriesList);

        // Record origin position so we can detect Ctrl+Middle-Click / /clone / Structure copies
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
        selectedRouteIds.clear();
        for (long id : nbt.getLongArray("SelectedRouteIds")) {
            selectedRouteIds.add(id);
        }
        seconds = nbt.getInt("TimeBeforeAnnounce");

        boolean legacyNeedsMigration = false;
        if (nbt.contains("SelectedRouteColors") && selectedPlatformIds.isEmpty()) {
            legacyNeedsMigration = true;
        }
        if (nbt.contains("SelectedStationIds") && selectedPlatformIds.isEmpty()) {
            legacyNeedsMigration = true;
        }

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

        float loadedVol = nbt.contains("SoundVolume") ? nbt.getFloat("SoundVolume") : 2.0F;
        soundVolume = (!Float.isFinite(loadedVol) || loadedVol <= 0.0F) ? 2.0F : Math.max(0.1F, Math.min(3.0F, loadedVol));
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
        String loadedTrigger = nbt.contains("TriggerMode") ? nbt.getString("TriggerMode") : "EXACT";
        triggerMode = (loadedTrigger == null || loadedTrigger.trim().isEmpty()) ? "EXACT" : loadedTrigger;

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
        int loadedRepeatInt = nbt.contains("RepeatIntervalSeconds") ? nbt.getInt("RepeatIntervalSeconds") : 60;
        repeatIntervalSeconds = loadedRepeatInt < 1 ? 60 : loadedRepeatInt;
        needsLegacyMigration = legacyNeedsMigration || (nbt.contains("NeedsLegacyMigration") && nbt.getBoolean("NeedsLegacyMigration"));

        // Detect copied / moved block (Ctrl+Middle-Click NBT pick-block, /clone, WorldEdit, Structure Block)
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
                if (Math.abs(dy) > COPY_MAX_VERTICAL_DELTA || horizDistSq > COPY_CROSS_STATION_THRESHOLD_SQ) {
                    // Copied to another level/platform/station -> clear old bindings so auto-detect binds to the new location
                    selectedPlatformIds.clear();
                    selectedRouteIds.clear();
                }
            }
        }

        registered = false;
        resetRuntimeState();
    }

    @Override
    public void writeScreenOpeningData(ServerPlayerEntity serverPlayerEntity, PacketByteBuf packetByteBuf) {
        packetByteBuf.writeBlockPos(this.pos);
        packetByteBuf.writeBoolean(needsLegacyMigration);
    }

    private void sendConfigPacket(ServerPlayerEntity player) {
        AnnounceSendToClient.sendToClient(
            player, pos, seconds, selectedPlatformIds, announcementEntries,
            repeatEntries, soundVolume, soundRange, attenuationType, boundingBoxEnabled,
            startX, startY, startZ, endX, endY, endZ, triggerMode, excludePlayersAbove,
            repeatIntervalSeconds, needsLegacyMigration, selectedRouteIds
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
            configSentPlayers.clear();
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

    // ========================================================================
    // GETTERS, SETTERS & CONFIG UPDATES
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
    public List<Long> getSelectedRouteIds() { return new ArrayList<>(selectedRouteIds); }
    public void setSelectedRouteIds(List<Long> selectedRouteIds) {
        List<Long> safe = selectedRouteIds != null ? selectedRouteIds : List.of();
        if (!this.selectedRouteIds.equals(safe)) {
            this.selectedRouteIds = new ArrayList<>(safe);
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
    public boolean needsLegacyMigration() { return needsLegacyMigration; }
    public void clearLegacyMigration() {
        if (needsLegacyMigration) {
            needsLegacyMigration = false;
            markDirty();
        }
    }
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
    public void sync() {
        syncConfigToPlayers();
    }
    public World getWorld() { return world; }

    // Client-side: receive config update from server
    public void receiveConfigUpdate(int seconds, List<Long> selectedPlatforms, List<AnnouncementEntry> entries,
                                    List<AnnouncementEntry> repeatEntries,
                                    float volume, int range, String attenuationType,
                                    boolean boundingBoxEnabled,
                                    int startX, int startY, int startZ,
                                    int endX, int endY, int endZ,
                                    String triggerMode, boolean excludePlayersAbove,
                                    int repeatIntervalSeconds, boolean needsLegacyMigration) {
        receiveConfigUpdate(seconds, selectedPlatforms, entries, repeatEntries, volume, range, attenuationType,
            boundingBoxEnabled, startX, startY, startZ, endX, endY, endZ, triggerMode, excludePlayersAbove,
            repeatIntervalSeconds, needsLegacyMigration, this.selectedRouteIds);
    }

    public void receiveConfigUpdate(int seconds, List<Long> selectedPlatforms, List<AnnouncementEntry> entries,
                                    List<AnnouncementEntry> repeatEntries,
                                    float volume, int range, String attenuationType,
                                    boolean boundingBoxEnabled,
                                    int startX, int startY, int startZ,
                                    int endX, int endY, int endZ,
                                    String triggerMode, boolean excludePlayersAbove,
                                    int repeatIntervalSeconds, boolean needsLegacyMigration,
                                    List<Long> selectedRoutes) {
        this.seconds = seconds;
        this.selectedPlatformIds = new ArrayList<>(selectedPlatforms);
        this.selectedRouteIds = selectedRoutes != null ? new ArrayList<>(selectedRoutes) : new ArrayList<>();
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
        this.needsLegacyMigration = needsLegacyMigration;
    }

    // Server-side: update full config from client GUI save packet (NOW INCLUDES seconds & selectedRoutes!)
    public void updateConfig(int seconds, List<Long> selectedPlatforms, List<AnnouncementEntry> entries,
                             List<AnnouncementEntry> repeatEntries,
                             float volume, int range, String attenuationType,
                             boolean boundingBoxEnabled,
                             int startX, int startY, int startZ,
                             int endX, int endY, int endZ,
                             String triggerMode, boolean excludePlayersAbove,
                             int repeatIntervalSeconds) {
        updateConfig(seconds, selectedPlatforms, entries, repeatEntries, volume, range, attenuationType,
            boundingBoxEnabled, startX, startY, startZ, endX, endY, endZ, triggerMode, excludePlayersAbove,
            repeatIntervalSeconds, this.selectedRouteIds);
    }

    public void updateConfig(int seconds, List<Long> selectedPlatforms, List<AnnouncementEntry> entries,
                             List<AnnouncementEntry> repeatEntries,
                             float volume, int range, String attenuationType,
                             boolean boundingBoxEnabled,
                             int startX, int startY, int startZ,
                             int endX, int endY, int endZ,
                             String triggerMode, boolean excludePlayersAbove,
                             int repeatIntervalSeconds, List<Long> selectedRoutes) {
        this.seconds = seconds;
        this.selectedPlatformIds = new ArrayList<>(selectedPlatforms);
        this.selectedRouteIds = selectedRoutes != null ? new ArrayList<>(selectedRoutes) : new ArrayList<>();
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

    // Server-side: update selected platforms
    public void updateSelectedPlatforms(List<Long> platforms) {
        updateSelectedPlatformsAndRoutes(platforms, platforms.isEmpty() ? List.of() : this.selectedRouteIds);
    }

    public void updateSelectedPlatformsAndRoutes(List<Long> platforms, List<Long> routes) {
        this.selectedPlatformIds = new ArrayList<>(platforms);
        this.selectedRouteIds = routes != null ? new ArrayList<>(routes) : new ArrayList<>();
        this.autoDetectCooldownMs = AUTO_DETECT_INTERVAL_MS;
        this.triggeredTrains.clear();
        if (needsLegacyMigration) {
            needsLegacyMigration = false;
        }
        this.syncConfigToPlayers();
    }
}
