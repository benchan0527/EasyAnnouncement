package com.botamochi.easyannouncement.client;

import com.botamochi.easyannouncement.Easyannouncement;
import com.botamochi.easyannouncement.data.AnnouncementEntry;
import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.client.sound.SoundInstance;
import net.minecraft.client.sound.SoundManager;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.registry.Registries;
import net.minecraft.resource.Resource;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvent;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.random.Random;
import org.mtr.core.data.Platform;
import org.mtr.core.data.SimplifiedRoute;
import org.mtr.core.data.SimplifiedRoutePlatform;
import org.mtr.core.data.Station;
import org.mtr.mod.Init;
import org.mtr.mod.InitClient;
import org.mtr.mod.client.MinecraftClientData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class AnnounceReceiveFromServer {
    private static final Logger LOGGER = LoggerFactory.getLogger("EasyAnnouncement");
    private static final long MAX_SINGLE_SOUND_MS = 120_000L;
    private static final long SOUND_START_GRACE_MS = 120L;

    // Per-block playback controller (eliminates race conditions between stop/play/queue)
    private static final Map<BlockPos, PlaybackController> controllers = new ConcurrentHashMap<>();

    // Cached client config per block (for volume, range, boundingBox even if tile hasn't chunk-synced yet)
    private static final Map<BlockPos, ClientBlockConfig> blockConfigs = new ConcurrentHashMap<>();

    private static class ClientBlockConfig {
        float soundVolume = 2.0F;
        int soundRange = 64;
        SoundInstance.AttenuationType attenuationType = SoundInstance.AttenuationType.LINEAR;
        boolean boundingBoxEnabled = false;
        int startX = -100, startY = -64, startZ = -100;
        int endX = 100, endY = 320, endZ = 100;
        boolean excludePlayersAbove = false;
    }

    public static class QueuedAnnouncement {
        public final List<AnnouncementEntry> entries;
        public final AnnouncementContext context;
        public final boolean isRepeat;
        public final long playbackId;
        final Runnable testBody;

        public QueuedAnnouncement(List<AnnouncementEntry> entries, AnnouncementContext context, boolean isRepeat, long playbackId) {
            this(entries, context, isRepeat, playbackId, null);
        }

        QueuedAnnouncement(List<AnnouncementEntry> entries, AnnouncementContext context, boolean isRepeat, long playbackId, Runnable testBody) {
            this.entries = entries;
            this.context = context;
            this.isRepeat = isRepeat;
            this.playbackId = playbackId;
            this.testBody = testBody;
        }
    }

    private static class PlaybackController {
        final Object lock = new Object();
        final AtomicLong generation = new AtomicLong(0);
        final Deque<QueuedAnnouncement> triggerQueue = new ArrayDeque<>();
        final List<Thread> activeThreads = new ArrayList<>();
        final Set<SoundInstance> activeSounds = new HashSet<>();
        boolean playing = false;
        boolean playingRepeat = false;
    }

    // ========================================================================
    // PACKET REGISTRATION
    // ========================================================================
    public static void register() {
        // 1. Config update packet: Server -> Client
        ClientPlayNetworking.registerGlobalReceiver(AnnounceSendToClient.ID, (client, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            int seconds = buf.readInt();
            long[] platformIds = buf.readLongArray();
            List<Long> selectedPlatforms = new ArrayList<>(platformIds.length);
            for (long pid : platformIds) {
                selectedPlatforms.add(pid);
            }

            List<AnnouncementEntry> entries = new ArrayList<>();
            int entryCount = buf.readInt();
            for (int i = 0; i < entryCount; i++) {
                String jsonName = AnnounceSendToClient.readString(buf);
                int delaySeconds = buf.readInt();
                entries.add(new AnnouncementEntry(jsonName, delaySeconds));
            }

            List<AnnouncementEntry> repeatEntries = new ArrayList<>();
            int repeatCount = buf.readInt();
            for (int i = 0; i < repeatCount; i++) {
                String jsonName = AnnounceSendToClient.readString(buf);
                int delaySeconds = buf.readInt();
                repeatEntries.add(new AnnouncementEntry(jsonName, delaySeconds));
            }

            float volume = buf.readFloat();
            int range = buf.readInt();
            String attenuationType = AnnounceSendToClient.readString(buf);
            boolean boundingBoxEnabled = buf.readBoolean();
            int startX = buf.readInt(), startY = buf.readInt(), startZ = buf.readInt();
            int endX = buf.readInt(), endY = buf.readInt(), endZ = buf.readInt();
            String triggerMode = AnnounceSendToClient.readString(buf);
            boolean excludePlayersAbove = buf.readBoolean();
            int repeatIntervalSeconds = buf.readInt();
            boolean needsLegacyMigration = buf.readableBytes() >= 1 && buf.readBoolean();
            List<Long> selectedRoutes = new ArrayList<>();
            boolean hasRoutes = false;
            if (buf.readableBytes() >= 1) {
                try {
                    long[] routeIds = buf.readLongArray();
                    for (long rid : routeIds) {
                        selectedRoutes.add(rid);
                    }
                    hasRoutes = true;
                } catch (Exception ignored) {}
            }
            final boolean finalHasRoutes = hasRoutes;

            client.execute(() -> {
                AnnounceTile targetTile = null;
                if (client.world != null && client.world.getBlockEntity(pos) instanceof AnnounceTile tile) {
                    targetTile = tile;
                } else if (client.currentScreen instanceof MainScreen ms && ms.isForBlockPos(pos)) {
                    targetTile = ms.getScreenHandler().getBlockEntity();
                }
                if (targetTile != null) {
                    if (finalHasRoutes) {
                        targetTile.receiveConfigUpdate(
                            seconds, selectedPlatforms, entries, repeatEntries,
                            volume, range, attenuationType, boundingBoxEnabled,
                            startX, startY, startZ, endX, endY, endZ,
                            triggerMode, excludePlayersAbove, repeatIntervalSeconds, needsLegacyMigration,
                            selectedRoutes
                        );
                    } else {
                        targetTile.receiveConfigUpdate(
                            seconds, selectedPlatforms, entries, repeatEntries,
                            volume, range, attenuationType, boundingBoxEnabled,
                            startX, startY, startZ, endX, endY, endZ,
                            triggerMode, excludePlayersAbove, repeatIntervalSeconds, needsLegacyMigration
                        );
                    }
                }

                ClientBlockConfig cfg = new ClientBlockConfig();
                cfg.soundVolume = Math.max(0.1F, Math.min(3.0F, volume));
                cfg.soundRange = Math.max(16, Math.min(128, range));
                try {
                    cfg.attenuationType = SoundInstance.AttenuationType.valueOf(attenuationType);
                } catch (IllegalArgumentException e) {
                    cfg.attenuationType = SoundInstance.AttenuationType.LINEAR;
                }
                cfg.boundingBoxEnabled = boundingBoxEnabled;
                cfg.startX = startX;
                cfg.startY = startY;
                cfg.startZ = startZ;
                cfg.endX = endX;
                cfg.endY = endY;
                cfg.endZ = endZ;
                cfg.excludePlayersAbove = excludePlayersAbove;
                blockConfigs.put(pos.toImmutable(), cfg);

                if (client.currentScreen instanceof MainScreen mainScreen && mainScreen.isForBlockPos(pos)) {
                    mainScreen.reloadFromTile();
                }
            });
        });

        // 2. Announcement start packet: Server -> Client
        ClientPlayNetworking.registerGlobalReceiver(AnnounceSendToClient.ANNOUNCE_START_ID, (client, handler, buf, responseSender) -> {
            try {
                BlockPos pos = buf.readBlockPos();
                long[] platformIdArray = buf.readLongArray();
                List<Long> selectedPlatforms = new ArrayList<>(platformIdArray.length);
                for (long pid : platformIdArray) {
                    selectedPlatforms.add(pid);
                }

                int formatVersion = buf.readByte() & 0xFF;
                boolean isRepeat = formatVersion >= 1 && buf.readBoolean();

                List<AnnouncementEntry> entries = new ArrayList<>();
                int entryCount = buf.readInt();
                for (int i = 0; i < entryCount; i++) {
                    String jsonName = AnnounceSendToClient.readString(buf);
                    int delaySeconds = buf.readInt();
                    entries.add(new AnnouncementEntry(jsonName, delaySeconds));
                }

                String destination = AnnounceSendToClient.readString(buf);
                String routeType = AnnounceSendToClient.readString(buf);
                String hh = AnnounceSendToClient.readString(buf);
                String mm = AnnounceSendToClient.readString(buf);
                long chosenPlatformId = buf.readLong();
                long chosenRouteId = buf.readLong();
                int chosenCurrentStationIndex = buf.readInt();

                String platformNameFromServer = formatVersion >= 2 ? AnnounceSendToClient.readString(buf) : "";
                String routeNameFromServer = formatVersion >= 2 ? AnnounceSendToClient.readString(buf) : "";
                String routeNumberFromServer = formatVersion >= 3 ? AnnounceSendToClient.readString(buf) : routeType;
                long playbackId = (formatVersion >= 3 && buf.readableBytes() >= 8) ? buf.readLong() : 0L;

                AnnouncementContext context = new AnnouncementContext(
                    selectedPlatforms, destination, routeType, hh, mm,
                    chosenPlatformId, chosenRouteId, chosenCurrentStationIndex,
                    platformNameFromServer, routeNameFromServer, routeNumberFromServer
                );

                client.execute(() -> playAnnouncements(client, pos.toImmutable(), entries, context, isRepeat, playbackId));
            } catch (Exception e) {
                LOGGER.warn("[EasyAnnouncement] Error parsing ANNOUNCE_START packet: {}", e.getMessage());
            }
        });

        // 3. Stop packet: Server -> Client
        ClientPlayNetworking.registerGlobalReceiver(AnnounceSendToClient.ANNOUNCE_STOP_ID, (client, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            client.execute(() -> stopActiveAnnouncements(client, pos.toImmutable()));
        });

        // 4. Remove block packet: Server -> Client (eliminates ghost announcements when block is broken)
        ClientPlayNetworking.registerGlobalReceiver(AnnounceSendToClient.ANNOUNCE_REMOVE_ID, (client, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            client.execute(() -> removeBlockState(client, pos.toImmutable()));
        });

        // 5. Auto-detect request: Server -> Client (direct compile-time MTR 4 API)
        ClientPlayNetworking.registerGlobalReceiver(AnnounceSendToClient.AUTO_DETECT_REQUEST_ID, (client, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            client.execute(() -> {
                List<Long> detected = detectNearbyPlatforms(pos);
                PacketByteBuf responseBuf = PacketByteBufs.create();
                responseBuf.writeBlockPos(pos);
                responseBuf.writeInt(detected.size());
                for (Long platformId : detected) {
                    responseBuf.writeLong(platformId);
                }
                ClientPlayNetworking.send(AnnounceSendToClient.AUTO_DETECT_RESPONSE_ID, responseBuf);
            });
        });
    }

    public static void stopAllAnnouncements() {
        MinecraftClient client = MinecraftClient.getInstance();
        for (BlockPos pos : new ArrayList<>(controllers.keySet())) {
            stopActiveAnnouncements(client, pos);
        }
        controllers.clear();
        blockConfigs.clear();
    }

    private static void removeBlockState(MinecraftClient client, BlockPos pos) {
        stopActiveAnnouncements(client, pos);
        controllers.remove(pos);
        blockConfigs.remove(pos);
    }

    // ========================================================================
    // DIRECT MTR 4 PLATFORM AUTO-DETECTION (STATION-CONSTRAINED, NO REFLECTION)
    // ========================================================================
    public static List<Long> detectNearbyPlatforms(BlockPos pos) {
        List<Long> platformIds = new ArrayList<>();
        try {
            org.mtr.mapping.holder.BlockPos basePos = Init.newBlockPos(pos.getX(), pos.getY(), pos.getZ());
            Station station = InitClient.findStation(basePos);
            if (station == null) {
                station = InitClient.findStation(basePos.down(4));
            }

            int[] yOffsets = {0, -1, -2, -3, -4, 1, 2};
            if (station != null && !station.savedRails.isEmpty()) {
                final long stationId = station.getId();
                // 1. Prefer closest platform within 12 blocks belonging to THIS station
                for (int dy : yOffsets) {
                    InitClient.findClosePlatform(basePos.up(dy), 12, platform -> {
                        if (platform.area != null && platform.area.getId() == stationId) {
                            long id = platform.getId();
                            if (id != 0L && !platformIds.contains(id)) {
                                platformIds.add(id);
                            }
                        }
                    });
                    if (!platformIds.isEmpty()) {
                        return platformIds;
                    }
                }
                // 2. Fallback: pick the single closest platform inside THIS station by midpoint distance
                Platform closest = null;
                double closestDistSq = Double.MAX_VALUE;
                for (Platform p : station.savedRails) {
                    if (p == null || p.getId() == 0L) continue;
                    org.mtr.core.data.Position mid = p.getMidPosition();
                    double dx = mid.getX() - pos.getX();
                    double dy = mid.getY() - pos.getY();
                    double dz = mid.getZ() - pos.getZ();
                    double distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq < closestDistSq) {
                        closestDistSq = distSq;
                        closest = p;
                    }
                }
                if (closest != null) {
                    platformIds.add(closest.getId());
                    return platformIds;
                }
            }

            // 3. Outside any station area: search within 10 blocks
            for (int dy : yOffsets) {
                InitClient.findClosePlatform(basePos.up(dy), 10, platform -> {
                    long id = platform.getId();
                    if (id != 0L && !platformIds.contains(id)) {
                        platformIds.add(id);
                    }
                });
                if (!platformIds.isEmpty()) {
                    return platformIds;
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("[EasyAnnouncement] detectNearbyPlatforms failed: {}", t.getMessage());
        }
        return platformIds;
    }

    /**
     * Suppress stale cross-station announcements (e.g. from previously copied blocks that still
     * hold another distant station's PlatformId).
     */
    private static boolean isPlatformValidForBlock(BlockPos pos, long chosenPlatformId, int soundRange) {
        if (chosenPlatformId == -1L) return true;
        try {
            MinecraftClientData data = MinecraftClientData.getInstance();
            if (data == null || data.platforms.isEmpty()) {
                // MTR client cache not yet populated after login -> allow
                return true;
            }
            Platform p = data.platformIdMap.get(chosenPlatformId);
            if (p == null) {
                // Platform is completely outside MTR's client sync radius around the player -> distant station!
                return false;
            }
            org.mtr.mapping.holder.BlockPos mtrPos = Init.newBlockPos(pos.getX(), pos.getY(), pos.getZ());
            Station blockStation = InitClient.findStation(mtrPos);
            if (blockStation == null) {
                blockStation = InitClient.findStation(mtrPos.down(4));
            }
            if (blockStation != null && p.area != null && p.area.getId() != blockStation.getId()) {
                double maxAllowedDist = Math.max(soundRange, 64);
                if (!p.closeTo(Init.blockPosToPosition(mtrPos), maxAllowedDist)) {
                    return false;
                }
            }
        } catch (Throwable ignored) {}
        return true;
    }

    /**
     * Pure timing helper: computes remaining wait time for an entry whose delaySeconds
     * is an offset from taskStartTimeMs, while never producing negative waits.
     */
    public static long computeRemainingEntryWaitMs(long taskStartTimeMs, int delaySeconds, long nowMs) {
        long targetTimeMs = taskStartTimeMs + (Math.max(0, delaySeconds) * 1000L);
        return Math.max(0L, targetTimeMs - nowMs);
    }

    // ========================================================================
    // SEQUENTIAL, RACE-FREE PLAYBACK CONTROLLER
    // ========================================================================
    private static ClientBlockConfig resolveConfig(MinecraftClient client, BlockPos pos) {
        ClientBlockConfig cfg = blockConfigs.get(pos);
        if (cfg != null) return cfg;

        ClientBlockConfig fromTile = new ClientBlockConfig();
        if (client != null && client.world != null && client.world.getBlockEntity(pos) instanceof AnnounceTile tile) {
            fromTile.soundVolume = tile.getSoundVolume();
            fromTile.soundRange = tile.getSoundRange();
            try {
                fromTile.attenuationType = SoundInstance.AttenuationType.valueOf(tile.getAttenuationType());
            } catch (IllegalArgumentException e) {
                fromTile.attenuationType = SoundInstance.AttenuationType.LINEAR;
            }
            fromTile.boundingBoxEnabled = tile.isBoundingBoxEnabled();
            fromTile.startX = tile.getStartX();
            fromTile.startY = tile.getStartY();
            fromTile.startZ = tile.getStartZ();
            fromTile.endX = tile.getEndX();
            fromTile.endY = tile.getEndY();
            fromTile.endZ = tile.getEndZ();
            fromTile.excludePlayersAbove = tile.isExcludePlayersAbove();
        }
        return fromTile;
    }

    private static boolean isPlayerInRange(MinecraftClient client, BlockPos pos, ClientBlockConfig cfg) {
        if (client == null || client.player == null) return false;
        return AnnounceTile.isPointInConfiguredRange(
            client.player.getX(), client.player.getY(), client.player.getZ(), client.player.getBlockY(),
            pos, cfg.soundRange, cfg.excludePlayersAbove, cfg.boundingBoxEnabled,
            cfg.startX, cfg.startY, cfg.startZ, cfg.endX, cfg.endY, cfg.endZ
        );
    }

    private static void playAnnouncements(MinecraftClient client, BlockPos pos, List<AnnouncementEntry> entries,
                                          AnnouncementContext context, boolean isRepeat, long playbackId) {
        if (client == null || entries == null || entries.isEmpty()) return;

        ClientBlockConfig cfg = resolveConfig(client, pos);
        if (!isPlayerInRange(client, pos, cfg)) {
            return;
        }
        if (!isPlatformValidForBlock(pos, context.chosenPlatformId, cfg.soundRange)) {
            return;
        }

        PlaybackController ctrl = controllers.computeIfAbsent(pos, k -> new PlaybackController());
        QueuedAnnouncement task = new QueuedAnnouncement(new ArrayList<>(entries), context, isRepeat, playbackId);

        synchronized (ctrl.lock) {
            if (ctrl.playing) {
                if (isRepeat) {
                    // Never interrupt or pile up repeats while something is already playing
                    return;
                }
                if (ctrl.playingRepeat) {
                    // Trigger interrupts repeat immediately
                    interruptControllerLocked(client, ctrl);
                    startTaskLocked(client, pos, ctrl, task, cfg);
                } else {
                    // Queue trigger behind currently playing trigger (cap queue size to prevent runaway)
                    if (ctrl.triggerQueue.size() < 8) {
                        ctrl.triggerQueue.addLast(task);
                    }
                }
                return;
            }
            startTaskLocked(client, pos, ctrl, task, cfg);
        }
    }

    private static void interruptControllerLocked(MinecraftClient client, PlaybackController ctrl) {
        ctrl.generation.incrementAndGet();
        for (Thread t : ctrl.activeThreads) {
            if (t != null && t.isAlive()) {
                t.interrupt();
            }
        }
        ctrl.activeThreads.clear();
        if (!ctrl.activeSounds.isEmpty()) {
            List<SoundInstance> toStop = new ArrayList<>(ctrl.activeSounds);
            ctrl.activeSounds.clear();
            if (client != null && client.getSoundManager() != null) {
                client.execute(() -> {
                    for (SoundInstance s : toStop) {
                        client.getSoundManager().stop(s);
                    }
                });
            }
        }
        ctrl.playing = false;
        ctrl.playingRepeat = false;
    }

    private static void stopActiveAnnouncements(MinecraftClient client, BlockPos pos) {
        PlaybackController ctrl = controllers.get(pos);
        if (ctrl == null) return;
        synchronized (ctrl.lock) {
            ctrl.triggerQueue.clear();
            interruptControllerLocked(client, ctrl);
        }
    }

    private static void abortSiblingStreams(MinecraftClient client, PlaybackController ctrl, long myGen) {
        List<Thread> toInterrupt;
        List<SoundInstance> toStop;
        synchronized (ctrl.lock) {
            if (ctrl.generation.get() != myGen) return;
            toInterrupt = new ArrayList<>(ctrl.activeThreads);
            toStop = new ArrayList<>(ctrl.activeSounds);
            ctrl.activeSounds.clear();
        }
        Thread self = Thread.currentThread();
        for (Thread t : toInterrupt) {
            if (t != null && t != self && t.isAlive()) {
                t.interrupt();
            }
        }
        if (!toStop.isEmpty() && client != null && client.getSoundManager() != null) {
            client.execute(() -> {
                for (SoundInstance s : toStop) {
                    client.getSoundManager().stop(s);
                }
            });
        }
    }

    private static void runSingleEntry(MinecraftClient client, BlockPos pos, PlaybackController ctrl, long myGen,
                                       AnnouncementEntry entry, AnnouncementContext context, ClientBlockConfig cfg,
                                       long taskStartTime, AtomicBoolean abortedOutOfRange, AtomicInteger clipsPlayed) {
        try {
            long remainingMs;
            while ((remainingMs = computeRemainingEntryWaitMs(taskStartTime, entry.getDelaySeconds(), System.currentTimeMillis())) > 0) {
                if (Thread.currentThread().isInterrupted() || ctrl.generation.get() != myGen || abortedOutOfRange.get()) {
                    return;
                }
                if (!isPlayerInRange(client, pos, cfg)) {
                    if (abortedOutOfRange.compareAndSet(false, true)) {
                        abortSiblingStreams(client, ctrl, myGen);
                    }
                    return;
                }
                Thread.sleep(Math.min(50L, remainingMs));
            }
            if (Thread.currentThread().isInterrupted() || ctrl.generation.get() != myGen || abortedOutOfRange.get()) {
                return;
            }
            if (!isPlayerInRange(client, pos, cfg)) {
                if (abortedOutOfRange.compareAndSet(false, true)) {
                    abortSiblingStreams(client, ctrl, myGen);
                }
                return;
            }

            List<SoundData> soundDataList = loadAnnouncementSequence(entry.getJsonName(), context);
            if (soundDataList.isEmpty()) return;

            int played = playSoundsSequential(client, pos, ctrl, myGen, soundDataList, cfg, abortedOutOfRange);
            if (played < 0) {
                if (abortedOutOfRange.compareAndSet(false, true)) {
                    abortSiblingStreams(client, ctrl, myGen);
                }
            } else {
                clipsPlayed.addAndGet(played);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOGGER.debug("[EasyAnnouncement] Entry playback error at {}: {}", pos, e.getMessage());
        }
    }

    private static void startTaskLocked(MinecraftClient client, BlockPos pos, PlaybackController ctrl,
                                        QueuedAnnouncement task, ClientBlockConfig cfg) {
        final long myGen = ctrl.generation.incrementAndGet();
        ctrl.playing = true;
        ctrl.playingRepeat = task.isRepeat;

        Thread coordinator = new Thread(() -> {
            boolean completedNormally = false;
            final AtomicBoolean abortedOutOfRange = new AtomicBoolean(false);
            final AtomicInteger clipsPlayed = new AtomicInteger(0);
            final long taskStartTime = System.currentTimeMillis();
            List<Thread> childThreads = new ArrayList<>();
            try {
                List<AnnouncementEntry> validEntries = new ArrayList<>();
                for (AnnouncementEntry entry : task.entries) {
                    if (entry != null && !entry.isEmpty()) {
                        validEntries.add(entry);
                    }
                }

                if (validEntries.size() == 1) {
                    runSingleEntry(client, pos, ctrl, myGen, validEntries.get(0), task.context, cfg, taskStartTime, abortedOutOfRange, clipsPlayed);
                } else if (validEntries.size() > 1) {
                    // Launch entries 1..N-1 concurrently so each entry plays strictly at its configured delaySeconds (allowing overlap!)
                    for (int i = 1; i < validEntries.size(); i++) {
                        final AnnouncementEntry entry = validEntries.get(i);
                        Thread entryThread = new Thread(
                            () -> runSingleEntry(client, pos, ctrl, myGen, entry, task.context, cfg, taskStartTime, abortedOutOfRange, clipsPlayed),
                            "EA-Entry-" + pos.toShortString() + "-" + i
                        );
                        entryThread.setDaemon(true);
                        boolean started = false;
                        synchronized (ctrl.lock) {
                            if (ctrl.generation.get() == myGen && !abortedOutOfRange.get()) {
                                ctrl.activeThreads.add(entryThread);
                                started = true;
                            }
                        }
                        if (started) {
                            childThreads.add(entryThread);
                            entryThread.start();
                        }
                    }

                    // Run entry 0 on coordinator thread concurrently with sibling threads
                    runSingleEntry(client, pos, ctrl, myGen, validEntries.get(0), task.context, cfg, taskStartTime, abortedOutOfRange, clipsPlayed);

                    // Wait for ALL overlapping entry streams of this task to finish before finishing playback
                    for (Thread child : childThreads) {
                        child.join();
                    }
                }

                if (!abortedOutOfRange.get() && clipsPlayed.get() > 0 && !Thread.currentThread().isInterrupted() && ctrl.generation.get() == myGen) {
                    completedNormally = true;
                }
            } catch (InterruptedException e) {
                for (Thread child : childThreads) {
                    if (child.isAlive()) child.interrupt();
                }
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                LOGGER.debug("[EasyAnnouncement] Playback worker error at {}: {}", pos, e.getMessage());
            } finally {
                if (completedNormally && client != null) {
                    client.execute(() -> {
                        try {
                            if (ClientPlayNetworking.canSend(AnnounceSendToClient.ANNOUNCEMENT_FINISHED_ID)) {
                                PacketByteBuf packetBuf = PacketByteBufs.create();
                                packetBuf.writeBlockPos(pos);
                                packetBuf.writeLong(task.playbackId);
                                ClientPlayNetworking.send(AnnounceSendToClient.ANNOUNCEMENT_FINISHED_ID, packetBuf);
                            }
                        } catch (Exception ignored) {}
                    });
                }

                synchronized (ctrl.lock) {
                    // Only touch controller state if our generation is still the active one
                    if (ctrl.generation.get() == myGen) {
                        ctrl.playing = false;
                        ctrl.playingRepeat = false;
                        ctrl.activeThreads.clear();
                        ctrl.activeSounds.clear();

                        ClientBlockConfig nextCfg = resolveConfig(client, pos);
                        QueuedAnnouncement next;
                        while ((next = ctrl.triggerQueue.pollFirst()) != null) {
                            if (isPlayerInRange(client, pos, nextCfg)
                                && isPlatformValidForBlock(pos, next.context.chosenPlatformId, nextCfg.soundRange)) {
                                startTaskLocked(client, pos, ctrl, next, nextCfg);
                                break;
                            }
                        }
                    }
                }
            }
        }, "EA-Player-" + pos.toShortString());

        coordinator.setDaemon(true);
        ctrl.activeThreads.clear();
        ctrl.activeThreads.add(coordinator);
        coordinator.start();
    }

    private static int playSoundsSequential(MinecraftClient client, BlockPos pos, PlaybackController ctrl, long myGen,
                                            List<SoundData> soundDataList, ClientBlockConfig cfg,
                                            AtomicBoolean abortedOutOfRange) throws InterruptedException {
        SoundManager soundManager = client.getSoundManager();
        if (soundManager == null) return 0;
        Random random = Random.create();
        int playedCount = 0;

        for (SoundData soundData : soundDataList) {
            if (Thread.currentThread().isInterrupted() || ctrl.generation.get() != myGen || abortedOutOfRange.get()) {
                return playedCount;
            }
            if (!isPlayerInRange(client, pos, cfg)) return -1;

            Identifier soundId = soundData.soundPath.contains(":")
                ? Identifier.tryParse(soundData.soundPath)
                : Identifier.tryParse(Easyannouncement.MOD_ID + ":" + soundData.soundPath);
            if (soundId == null) continue;

            SoundEvent soundEvent = Registries.SOUND_EVENT.getOrEmpty(soundId).orElseGet(() -> SoundEvent.of(soundId));

            // Compute OpenAL-compatible volume/position so soundRange > 16 blocks actually works!
            SoundInstance instance = buildSoundInstance(client, pos, soundEvent.getId(), random, cfg);
            if (instance == null) continue;

            synchronized (ctrl.lock) {
                if (ctrl.generation.get() != myGen || abortedOutOfRange.get()) return playedCount;
                ctrl.activeSounds.add(instance);
            }

            try {
                try {
                    client.submit(() -> soundManager.play(instance)).get(2, TimeUnit.SECONDS);
                    playedCount++;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return playedCount;
                } catch (Exception e) {
                    continue;
                }

                // Wait initial grace period so SoundEngine ticks and registers the active channel
                Thread.sleep(SOUND_START_GRACE_MS);

                long start = System.currentTimeMillis();
                while (ctrl.generation.get() == myGen && !abortedOutOfRange.get()) {
                    if (Thread.currentThread().isInterrupted()) {
                        client.execute(() -> soundManager.stop(instance));
                        return playedCount;
                    }
                    if (!isPlayerInRange(client, pos, cfg)) {
                        client.execute(() -> soundManager.stop(instance));
                        return -1;
                    }
                    boolean playing;
                    try {
                        CompletableFuture<Boolean> fut = client.submit(() -> soundManager.isPlaying(instance));
                        playing = fut.get(1, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        client.execute(() -> soundManager.stop(instance));
                        Thread.currentThread().interrupt();
                        return playedCount;
                    } catch (Exception e) {
                        break;
                    }
                    if (!playing) break;

                    if (System.currentTimeMillis() - start > MAX_SINGLE_SOUND_MS) {
                        client.execute(() -> soundManager.stop(instance));
                        break;
                    }
                    Thread.sleep(50L);
                }
            } finally {
                synchronized (ctrl.lock) {
                    ctrl.activeSounds.remove(instance);
                }
            }
        }
        return playedCount;
    }

    /**
     * Test hook for exercising real multi-threaded PlaybackController preemption, queueing & cancellation.
     */
    public static void enqueueForTest(BlockPos pos, boolean isRepeat, long playbackId, Runnable body) {
        BlockPos key = pos.toImmutable();
        PlaybackController ctrl = controllers.computeIfAbsent(key, k -> new PlaybackController());
        synchronized (ctrl.lock) {
            if (ctrl.playing) {
                if (isRepeat) {
                    return;
                }
                if (ctrl.playingRepeat) {
                    interruptControllerLocked(null, ctrl);
                    startTestTaskLocked(ctrl, false, playbackId, body);
                } else if (ctrl.triggerQueue.size() < 8) {
                    ctrl.triggerQueue.addLast(new QueuedAnnouncement(List.of(), null, false, playbackId, body));
                }
                return;
            }
            startTestTaskLocked(ctrl, isRepeat, playbackId, body);
        }
    }

    /**
     * Test hook for exercising concurrent timestamp-scheduled multi-entry overlapping playback.
     */
    public static void enqueueParallelEntriesForTest(BlockPos pos, boolean isRepeat, long playbackId,
                                                     List<Integer> delaysMs, List<Runnable> bodies) {
        Runnable parallelRunner = () -> {
            long startMs = System.currentTimeMillis();
            List<Thread> workers = new ArrayList<>();
            for (int i = 0; i < bodies.size(); i++) {
                final int delayMs = Math.max(0, delaysMs.get(i));
                final Runnable entryBody = bodies.get(i);
                Thread t = new Thread(() -> {
                    try {
                        long remaining;
                        while ((remaining = (startMs + delayMs) - System.currentTimeMillis()) > 0) {
                            Thread.sleep(Math.min(10L, remaining));
                        }
                        if (entryBody != null) {
                            entryBody.run();
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }, "EA-TestEntry-" + playbackId + "-" + i);
                t.setDaemon(true);
                workers.add(t);
                t.start();
            }
            for (Thread t : workers) {
                try {
                    t.join();
                } catch (InterruptedException ie) {
                    for (Thread w : workers) {
                        if (w.isAlive()) w.interrupt();
                    }
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        };
        enqueueForTest(pos, isRepeat, playbackId, parallelRunner);
    }

    private static void startTestTaskLocked(PlaybackController ctrl, boolean isRepeat, long playbackId, Runnable body) {
        final long myGen = ctrl.generation.incrementAndGet();
        ctrl.playing = true;
        ctrl.playingRepeat = isRepeat;
        Thread worker = new Thread(() -> {
            try {
                if (body != null) {
                    body.run();
                }
            } finally {
                synchronized (ctrl.lock) {
                    if (ctrl.generation.get() == myGen) {
                        ctrl.playing = false;
                        ctrl.playingRepeat = false;
                        ctrl.activeThreads.clear();
                        ctrl.activeSounds.clear();
                        QueuedAnnouncement next = ctrl.triggerQueue.pollFirst();
                        if (next != null) {
                            startTestTaskLocked(ctrl, next.isRepeat, next.playbackId, next.testBody);
                        }
                    }
                }
            }
        }, "EA-TestPlayer-" + playbackId);
        worker.setDaemon(true);
        ctrl.activeThreads.clear();
        ctrl.activeThreads.add(worker);
        worker.start();
    }

    public static void stopForTest(BlockPos pos) {
        BlockPos key = pos.toImmutable();
        stopActiveAnnouncements(null, key);
        controllers.remove(key);
    }

    /**
     * Build a SoundInstance whose audible distance matches cfg.soundRange (16..128 blocks)
     * instead of being capped at 16 blocks by vanilla OpenAL LINEAR attenuation.
     */
    private static SoundInstance buildSoundInstance(MinecraftClient client, BlockPos pos, Identifier soundId,
                                                    Random random, ClientBlockConfig cfg) {
        float volume = cfg.soundVolume;
        int range = cfg.soundRange;
        SoundInstance.AttenuationType atten = cfg.attenuationType;

        if (atten == SoundInstance.AttenuationType.NONE) {
            return new PositionedSoundInstance(
                soundId, SoundCategory.MASTER, volume, 1.0F, random, false, 0,
                SoundInstance.AttenuationType.NONE, 0.0, 0.0, 0.0, true
            );
        }

        double sx = pos.getX() + 0.5;
        double sy = pos.getY() + 0.5;
        double sz = pos.getZ() + 0.5;

        // OpenAL LINEAR attenuation distance = max(volume, 1.0) * 16 blocks.
        // If volume >= 1.0, boosting effectiveVolume to range/16 extends falloff cleanly to `range` blocks.
        // If volume < 1.0 and range > 16, scale distance-attenuated gain toward listener while keeping 3D direction.
        if (volume >= 1.0F) {
            float effectiveVol = Math.max(volume, range / 16.0F);
            return new PositionedSoundInstance(
                soundId, SoundCategory.MASTER, effectiveVol, 1.0F, random, false, 0,
                SoundInstance.AttenuationType.LINEAR, sx, sy, sz, false
            );
        } else if (range <= 16) {
            return new PositionedSoundInstance(
                soundId, SoundCategory.MASTER, volume, 1.0F, random, false, 0,
                SoundInstance.AttenuationType.LINEAR, sx, sy, sz, false
            );
        } else {
            Vec3d target = new Vec3d(sx, sy, sz);
            if (client.player == null) {
                return new PositionedSoundInstance(
                    soundId, SoundCategory.MASTER, volume, 1.0F, random, false, 0,
                    SoundInstance.AttenuationType.LINEAR, sx, sy, sz, false
                );
            }
            Vec3d pPos = client.player.getPos();
            double dist = pPos.distanceTo(target);
            if (dist > range) return null;
            float attenuatedGain = Math.max(0.02F, volume * (1.0F - (float) (dist / range)));
            // Keep true 3D directional positioning toward the speaker block instead of head-locked (0,0,0)
            Vec3d soundPos = dist > 1.0 ? pPos.add(target.subtract(pPos).normalize()) : target;
            return new PositionedSoundInstance(
                soundId, SoundCategory.MASTER, attenuatedGain, 1.0F, random, false, 0,
                SoundInstance.AttenuationType.LINEAR, soundPos.x, soundPos.y, soundPos.z, false
            );
        }
    }

    // ========================================================================
    // SOUND SEQUENCE LOADING & VARIABLE SUBSTITUTION
    // ========================================================================
    public static final class SoundStep {
        public final String soundPath;
        public final double durationSeconds;

        public SoundStep(String soundPath, double durationSeconds) {
            this.soundPath = soundPath;
            this.durationSeconds = durationSeconds;
        }
    }

    public static List<SoundStep> parseAnnouncementJson(java.io.Reader reader, String defaultNamespace) {
        List<SoundStep> steps = new ArrayList<>();
        if (reader == null) return steps;
        String ns = (defaultNamespace != null && !defaultNamespace.isEmpty()) ? defaultNamespace : Easyannouncement.MOD_ID;
        try {
            Gson gson = new Gson();
            JsonObject jsonObj = gson.fromJson(reader, JsonObject.class);
            if (jsonObj == null || !jsonObj.has("sounds") || !jsonObj.get("sounds").isJsonArray()) {
                return steps;
            }
            JsonArray soundsArr = jsonObj.getAsJsonArray("sounds");
            for (int i = 0; i < soundsArr.size(); i++) {
                try {
                    if (!soundsArr.get(i).isJsonObject()) continue;
                    JsonObject soundObj = soundsArr.get(i).getAsJsonObject();
                    String rawPath = null;
                    if (soundObj.has("soundPath") && !soundObj.get("soundPath").isJsonNull()) {
                        rawPath = soundObj.get("soundPath").getAsString();
                    } else if (soundObj.has("soundId") && !soundObj.get("soundId").isJsonNull()) {
                        rawPath = soundObj.get("soundId").getAsString();
                    }
                    if (rawPath == null) continue;
                    rawPath = rawPath.trim();
                    if (rawPath.isEmpty()) continue;
                    if (!rawPath.contains(":")) {
                        rawPath = ns + ":" + rawPath;
                    }
                    double duration = 0.0;
                    if (soundObj.has("duration") && !soundObj.get("duration").isJsonNull()) {
                        try {
                            duration = Math.max(0.0, soundObj.get("duration").getAsDouble());
                        } catch (Exception ignored) {}
                    }
                    steps.add(new SoundStep(rawPath, duration));
                } catch (Exception e) {
                    LOGGER.debug("[EasyAnnouncement] Skipping malformed sound entry: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            LOGGER.debug("[EasyAnnouncement] Failed parsing announcement JSON: {}", e.getMessage());
        }
        return steps;
    }

    private static List<SoundData> loadAnnouncementSequence(String jsonName, AnnouncementContext context) {
        List<SoundData> soundDataList = new ArrayList<>();
        String trimmed = jsonName == null ? "" : jsonName.trim();
        if (trimmed.isEmpty()) return soundDataList;

        Identifier jsonId;
        String jsonNamespace;
        if (trimmed.contains(":")) {
            String[] parts = trimmed.split(":", 2);
            jsonNamespace = parts[0];
            jsonId = Identifier.tryParse(parts[0] + ":sounds/" + parts[1] + ".json");
        } else {
            jsonNamespace = Easyannouncement.MOD_ID;
            jsonId = Identifier.tryParse(Easyannouncement.MOD_ID + ":sounds/" + trimmed + ".json");
        }

        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null) return soundDataList;

        try {
            Optional<Resource> resourceOpt = jsonId != null
                ? client.getResourceManager().getResource(jsonId)
                : Optional.empty();

            if (resourceOpt.isEmpty()) {
                List<String> formatted = getFormattedAnnouncement(trimmed, context);
                for (String path : formatted) {
                    Identifier soundId = path.contains(":")
                        ? Identifier.tryParse(path)
                        : Identifier.tryParse(Easyannouncement.MOD_ID + ":" + path);
                    if (soundId != null) {
                        soundDataList.add(new SoundData(soundId.toString(), 0.0));
                    }
                }
                return soundDataList;
            }

            try (InputStream is = resourceOpt.get().getInputStream();
                 InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
                List<SoundStep> steps = parseAnnouncementJson(reader, jsonNamespace);
                for (SoundStep step : steps) {
                    List<String> formatted = getFormattedAnnouncement(step.soundPath, context);
                    for (String path : formatted) {
                        soundDataList.add(new SoundData(path, step.durationSeconds));
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warn("[EasyAnnouncement] Failed loading announcement sequence '{}': {}", jsonName, e.getMessage());
        }

        return soundDataList;
    }

    public static List<String> getFormattedAnnouncement(String soundPath, AnnouncementContext context) {
        List<String> results = new ArrayList<>();
        if (soundPath == null || soundPath.isEmpty()) return results;

        long effectivePlatformId = context.chosenPlatformId != -1L
            ? context.chosenPlatformId
            : (context.platformIds != null && !context.platformIds.isEmpty() ? context.platformIds.get(0) : -1L);

        String platformName = context.platformName;
        if (platformName == null || platformName.isEmpty()) {
            platformName = lookupPlatformNameDirect(effectivePlatformId);
        }

        String routeName = context.routeName;
        if (routeName == null || routeName.isEmpty()) {
            routeName = lookupRouteName(context.chosenRouteId);
        }

        String destination = context.destination;
        if (destination == null || destination.isEmpty()) {
            destination = lookupRouteLastStationName(context.chosenRouteId);
        }

        String routeTypeVal = (context.routeNumber != null && !context.routeNumber.isEmpty())
            ? context.routeNumber
            : (context.routeType != null ? context.routeType : "");

        String trackNum = getTrackNumber(context.platformIds, effectivePlatformId, platformName);
        String currentStation = getCurrentStationName(context, effectivePlatformId);
        String nextStation = getNextStationName(context, effectivePlatformId);

        String formatted = formatSoundPath(
            soundPath, trackNum, platformName, destination, routeTypeVal, routeName,
            context.hh != null ? context.hh : "00",
            context.mm != null ? context.mm : "00",
            currentStation, nextStation
        );

        if (!formatted.isEmpty()) {
            results.add(formatted);
        }
        return results;
    }

    /**
     * Pure static formatter (unit-testable without MinecraftClient runtime).
     */
    public static String formatSoundPath(String soundPath, String trackNum, String platformName,
                                         String destination, String routeType, String routeName,
                                         String hh, String mm, String currentStation, String nextStation) {
        String formatted = soundPath
            .replace("($track)", trackNum != null ? trackNum : "")
            .replace("($platform)", extractEnglishNoSpace(platformName))
            .replace("($boundfor)", extractEnglishNoSpace(destination))
            .replace("($routetype)", extractAlnumNoSpace(routeType))
            .replace("($route)", extractEnglishNoSpace(routeName))
            .replace("($hh)", hh != null ? hh : "00")
            .replace("($mm)", mm != null ? mm : "00")
            .replace("($currentstation)", currentStation != null ? currentStation : "station_unknown")
            .replace("($nextstation)", nextStation != null ? nextStation : "next_station");

        return sanitizeSoundIdentifier(formatted);
    }

    public static String sanitizeSoundIdentifier(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String trimmed = raw.trim();
        if (trimmed.contains(":")) {
            String[] parts = trimmed.split(":", 2);
            String ns = parts[0].toLowerCase(Locale.ENGLISH).replaceAll("[^a-z0-9._-]", "");
            String path = parts[1].toLowerCase(Locale.ENGLISH)
                .replaceAll("[^a-z0-9/._-]", "")
                .replaceAll("^\\.+|\\.+$", "");
            if (ns.isEmpty() || path.isEmpty()) return "";
            return ns + ":" + path;
        }
        return trimmed.toLowerCase(Locale.ENGLISH)
            .replaceAll("[^a-z0-9/._-]", "")
            .replaceAll("^\\.+|\\.+$", "");
    }

    // ========================================================================
    // DIRECT COMPILE-TIME MTR 4 DATA LOOKUPS
    // ========================================================================
    private static String lookupPlatformNameDirect(long platformId) {
        if (platformId == -1L) return "";
        try {
            MinecraftClientData data = MinecraftClientData.getInstance();
            if (data != null) {
                Platform p = data.platformIdMap.get(platformId);
                if (p != null && p.getName() != null) {
                    return p.getName();
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static String lookupRouteName(long routeId) {
        if (routeId == -1L) return "";
        try {
            MinecraftClientData data = MinecraftClientData.getInstance();
            if (data != null) {
                SimplifiedRoute route = data.simplifiedRouteIdMap.get(routeId);
                if (route != null && route.getName() != null) {
                    return route.getName();
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static String lookupRouteLastStationName(long routeId) {
        if (routeId == -1L) return "";
        try {
            MinecraftClientData data = MinecraftClientData.getInstance();
            if (data != null) {
                SimplifiedRoute route = data.simplifiedRouteIdMap.get(routeId);
                if (route != null && !route.getPlatforms().isEmpty()) {
                    SimplifiedRoutePlatform last = route.getPlatforms().get(route.getPlatforms().size() - 1);
                    if (last != null && last.getStationName() != null) {
                        return last.getStationName();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static String getCurrentStationName(AnnouncementContext context, long effectivePlatformId) {
        try {
            MinecraftClientData data = MinecraftClientData.getInstance();
            if (data != null && effectivePlatformId != -1L) {
                Platform platform = data.platformIdMap.get(effectivePlatformId);
                if (platform != null && platform.area != null && platform.area.getName() != null && !platform.area.getName().isEmpty()) {
                    return extractEnglishNoSpace(platform.area.getName());
                }
                if (context.chosenRouteId != -1L) {
                    SimplifiedRoute route = data.simplifiedRouteIdMap.get(context.chosenRouteId);
                    if (route != null) {
                        int idx = route.getPlatformIndex(effectivePlatformId);
                        if (idx >= 0 && idx < route.getPlatforms().size()) {
                            String stName = route.getPlatforms().get(idx).getStationName();
                            if (stName != null && !stName.isEmpty()) {
                                return extractEnglishNoSpace(stName);
                            }
                        }
                    }
                }
                if (platform != null && platform.getName() != null && !platform.getName().isEmpty()) {
                    return extractEnglishNoSpace(platform.getName());
                }
            }
        } catch (Throwable ignored) {}
        return "station_unknown";
    }

    private static String getNextStationName(AnnouncementContext context, long effectivePlatformId) {
        if (context.chosenCurrentStationIndex == -2) {
            return "terminating";
        }
        try {
            MinecraftClientData data = MinecraftClientData.getInstance();
            if (data != null && context.chosenRouteId != -1L && effectivePlatformId != -1L) {
                SimplifiedRoute route = data.simplifiedRouteIdMap.get(context.chosenRouteId);
                if (route != null && !route.getPlatforms().isEmpty()) {
                    int idx = -1;
                    // On loop/circular routes, prefer a non-terminal stop index when not terminating
                    for (int i = 0; i < route.getPlatforms().size() - 1; i++) {
                        if (route.getPlatforms().get(i).getPlatformId() == effectivePlatformId) {
                            idx = i;
                            break;
                        }
                    }
                    if (idx >= 0 && idx + 1 < route.getPlatforms().size()) {
                        String nextSt = route.getPlatforms().get(idx + 1).getStationName();
                        if (nextSt != null && !nextSt.isEmpty()) {
                            return extractEnglishNoSpace(nextSt);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "next_station";
    }

    public static String getTrackNumber(List<Long> platformIds, long chosenPlatformId, String knownPlatformName) {
        if (chosenPlatformId == -1L) return "";
        String platformName = (knownPlatformName != null && !knownPlatformName.isEmpty())
            ? knownPlatformName
            : lookupPlatformNameDirect(chosenPlatformId);

        if (platformName != null && !platformName.isEmpty()) {
            String number = extractNumberFromText(platformName);
            if (number != null && !number.isEmpty()) {
                return number;
            }
        }
        if (platformIds != null && !platformIds.isEmpty()) {
            for (int i = 0; i < platformIds.size(); i++) {
                if (platformIds.get(i) == chosenPlatformId) {
                    return String.valueOf(i + 1);
                }
            }
        }
        return "";
    }

    public static String extractNumberFromText(String text) {
        if (text == null || text.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        boolean foundDigit = false;
        for (char c : text.toCharArray()) {
            if (Character.isDigit(c)) {
                sb.append(c);
                foundDigit = true;
            } else if (foundDigit) {
                break;
            }
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    public static String extractEnglishNoSpace(String text) {
        if (text == null || text.isEmpty()) return "";
        // Strip MTR || hidden subtitle/variant marker first
        int doublePipe = text.indexOf("||");
        String base = (doublePipe >= 0 ? text.substring(0, doublePipe) : text).trim();
        if (base.isEmpty()) return "";

        String chosen = base;
        if (base.contains("|")) {
            String[] parts = base.split("\\|");
            String pureAsciiCandidate = null;
            String anyAsciiCandidate = null;
            for (String rawPart : parts) {
                String part = rawPart.trim();
                if (part.isEmpty()) continue;
                boolean hasAsciiAlnum = false;
                boolean hasNonAsciiLetter = false;
                for (int i = 0; i < part.length(); i++) {
                    char c = part.charAt(i);
                    if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                        hasAsciiAlnum = true;
                    } else if (c > 127 && Character.isLetter(c)) {
                        hasNonAsciiLetter = true;
                    }
                }
                if (hasAsciiAlnum) {
                    anyAsciiCandidate = part;
                    if (!hasNonAsciiLetter && pureAsciiCandidate == null) {
                        pureAsciiCandidate = part;
                    }
                }
            }
            chosen = pureAsciiCandidate != null ? pureAsciiCandidate : (anyAsciiCandidate != null ? anyAsciiCandidate : "");
        }

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chosen.length(); i++) {
            char c = chosen.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    public static String extractAlnumNoSpace(String text) {
        return extractEnglishNoSpace(text);
    }

    private static double estimateJsonDurationSeconds(MinecraftClient client, String jsonName) {
        if (client == null || client.getResourceManager() == null || jsonName == null) return 0.0;
        String trimmed = jsonName.trim();
        if (trimmed.isEmpty()) return 0.0;
        String jsonNamespace;
        Identifier jsonId;
        if (trimmed.contains(":")) {
            String[] parts = trimmed.split(":", 2);
            jsonNamespace = parts[0];
            jsonId = Identifier.tryParse(parts[0] + ":sounds/" + parts[1] + ".json");
        } else {
            jsonNamespace = Easyannouncement.MOD_ID;
            jsonId = Identifier.tryParse(Easyannouncement.MOD_ID + ":sounds/" + trimmed + ".json");
        }
        if (jsonId == null) return 0.0;
        try {
            Optional<Resource> resOpt = client.getResourceManager().getResource(jsonId);
            if (resOpt.isEmpty()) return 0.0;
            try (InputStream is = resOpt.get().getInputStream();
                 InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
                double total = 0.0;
                for (SoundStep step : parseAnnouncementJson(reader, jsonNamespace)) {
                    total += Math.max(0.0, step.durationSeconds);
                }
                return total;
            }
        } catch (Exception ignored) {
            return 0.0;
        }
    }

    public static int calculateRepeatIntervalSeconds(List<AnnouncementEntry> repeatEntries) {
        if (repeatEntries == null || repeatEntries.isEmpty()) return 60;
        MinecraftClient client = null;
        try {
            client = MinecraftClient.getInstance();
        } catch (Throwable ignored) {}

        double maxEndSeconds = 0.0;
        for (AnnouncementEntry entry : repeatEntries) {
            if (entry == null || entry.isEmpty()) continue;
            double startSec = Math.max(0, entry.getDelaySeconds());
            double durationSec = estimateJsonDurationSeconds(client, entry.getJsonName());
            double endSec = startSec + durationSec;
            if (endSec > maxEndSeconds) {
                maxEndSeconds = endSec;
            }
        }
        int computed = (int) Math.ceil(maxEndSeconds);
        return computed > 0 ? computed : 60;
    }

    // ========================================================================
    // INNER CLASSES
    // ========================================================================
    public static class AnnouncementContext {
        public final List<Long> platformIds;
        public final String destination;
        public final String routeType;
        public final String hh;
        public final String mm;
        public final long chosenPlatformId;
        public final long chosenRouteId;
        public final int chosenCurrentStationIndex;
        public final String platformName;
        public final String routeName;
        public final String routeNumber;

        public AnnouncementContext(List<Long> platformIds, String destination, String routeType,
                                   String hh, String mm, long chosenPlatformId, long chosenRouteId,
                                   int chosenCurrentStationIndex, String platformName, String routeName,
                                   String routeNumber) {
            this.platformIds = platformIds != null ? platformIds : new ArrayList<>();
            this.destination = destination != null ? destination : "";
            this.routeType = routeType != null ? routeType : "";
            this.hh = hh != null ? hh : "00";
            this.mm = mm != null ? mm : "00";
            this.chosenPlatformId = chosenPlatformId;
            this.chosenRouteId = chosenRouteId;
            this.chosenCurrentStationIndex = chosenCurrentStationIndex;
            this.platformName = platformName != null ? platformName : "";
            this.routeName = routeName != null ? routeName : "";
            this.routeNumber = routeNumber != null ? routeNumber : "";
        }
    }

    private static class SoundData {
        final String soundPath;
        final double duration;

        SoundData(String soundPath, double duration) {
            this.soundPath = soundPath;
            this.duration = duration;
        }
    }
}
