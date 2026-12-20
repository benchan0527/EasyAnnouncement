package com.botamochi.easyannouncement.client;

import com.botamochi.easyannouncement.Easyannouncement;
import com.botamochi.easyannouncement.data.AnnouncementEntry;
import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import mtr.client.ClientCache;
import mtr.client.ClientData;
import mtr.data.Platform;
import mtr.data.Route;
import mtr.data.ScheduleEntry;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.client.sound.SoundInstance;
import net.minecraft.client.sound.SoundManager;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.resource.Resource;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvent;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.random.Random;
import net.minecraft.util.registry.Registry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class AnnounceReceiveFromServer {
    private static final Logger LOGGER = LoggerFactory.getLogger("EasyAnnouncement");
    public static final Identifier ID = AnnounceSendToClient.ID;
    public static final Identifier ANNOUNCE_START_ID = AnnounceSendToClient.ANNOUNCE_START_ID;
    public static final Identifier ANNOUNCEMENT_FINISHED_ID = AnnounceSendToClient.ANNOUNCEMENT_FINISHED_ID;

    private static final long MAX_SINGLE_SOUND_MS = 120_000L;
    private static final long SOUND_START_GRACE_MS = 120L;

    public static final class SoundStep {
        public final String rawSoundPath;
        public final double duration;

        public SoundStep(String rawSoundPath, double duration) {
            this.rawSoundPath = rawSoundPath;
            this.duration = duration;
        }
    }

    public interface TestEntryPlayer {
        void playEntry(AnnouncementEntry entry, AnnouncementContext context, java.util.function.BooleanSupplier cancelled) throws InterruptedException;
    }

    public interface TestFinishListener {
        void onFinished(BlockPos pos, long playbackId);
    }

    private static final Map<BlockPos, PlaybackController> controllers = new ConcurrentHashMap<>();

    private static class QueuedAnnouncement {
        final List<AnnouncementEntry> entries;
        final AnnouncementContext context;
        final boolean isRepeat;
        final long playbackId;

        QueuedAnnouncement(List<AnnouncementEntry> entries, AnnouncementContext context, boolean isRepeat, long playbackId) {
            this.entries = entries;
            this.context = context;
            this.isRepeat = isRepeat;
            this.playbackId = playbackId;
        }
    }

    private static class PlaybackController {
        final Object lock = new Object();
        final AtomicLong generation = new AtomicLong(0);
        final Deque<QueuedAnnouncement> triggerQueue = new ArrayDeque<>();
        Thread activeThread = null;
        SoundInstance activeSound = null;
        boolean playing = false;
        boolean playingRepeat = false;
    }

    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(ANNOUNCE_START_ID, (client, handler, buf, responseSender) -> {
            try {
                final AnnounceSendToClient.AnnounceStartPayload payload = AnnounceSendToClient.readAnnounceStartPayload(buf);

                String routeTypeResolved = payload.routeType;
                if (routeTypeResolved == null || routeTypeResolved.isEmpty()
                    || "unknown".equalsIgnoreCase(routeTypeResolved)
                    || "route_type_unknown".equalsIgnoreCase(routeTypeResolved)) {
                    String derived = deriveRouteTypeFromClientData(payload.chosenRouteId, payload.selectedPlatforms);
                    if (derived != null) {
                        routeTypeResolved = derived;
                    }
                }

                final AnnouncementContext context = new AnnouncementContext(
                    payload.selectedPlatforms, payload.destination, routeTypeResolved,
                    payload.hh, payload.mm, payload.chosenPlatformId, payload.chosenRouteId, payload.chosenCurrentStationIndex
                );

                client.execute(() -> playMultiJsonAnnouncements(client, payload.pos.toImmutable(), payload.announcementEntries, context, payload.isRepeat, payload.playbackId));
            } catch (Exception e) {
                LOGGER.warn("[EasyAnnouncement] Error reading announce_start packet: {}", e.getMessage());
            }
        });

        ClientPlayNetworking.registerGlobalReceiver(AnnounceSendToClient.ANNOUNCE_STOP_ID, (client, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            client.execute(() -> stopActiveAnnouncements(client, pos.toImmutable()));
        });

        ClientPlayNetworking.registerGlobalReceiver(AnnounceSendToClient.ANNOUNCE_REMOVE_ID, (client, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            client.execute(() -> {
                stopActiveAnnouncements(client, pos.toImmutable());
                controllers.remove(pos);
            });
        });
    }

    public static void stopAllAnnouncements() {
        MinecraftClient client = MinecraftClient.getInstance();
        for (BlockPos pos : new ArrayList<>(controllers.keySet())) {
            stopActiveAnnouncements(client, pos);
        }
        controllers.clear();
    }

    private static void interruptControllerLocked(MinecraftClient client, PlaybackController ctrl) {
        ctrl.generation.incrementAndGet();
        if (ctrl.activeThread != null && ctrl.activeThread.isAlive()) {
            ctrl.activeThread.interrupt();
        }
        if (ctrl.activeSound != null && client != null && client.getSoundManager() != null) {
            SoundInstance toStop = ctrl.activeSound;
            client.execute(() -> client.getSoundManager().stop(toStop));
            ctrl.activeSound = null;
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

    private static void playMultiJsonAnnouncements(MinecraftClient client, BlockPos pos,
                                                   List<AnnouncementEntry> entries, AnnouncementContext context,
                                                   boolean isRepeat, long playbackId) {
        if (client == null || entries == null || entries.isEmpty()) return;

        float volume = 2.0F;
        int range = 64;
        SoundInstance.AttenuationType attenuationType = SoundInstance.AttenuationType.LINEAR;
        boolean boundingBoxEnabled = false;
        int startX = -100, startY = -64, startZ = -100, endX = 100, endY = 320, endZ = 100;
        boolean excludePlayersAbove = false;

        if (client.world != null && client.world.getBlockEntity(pos) instanceof AnnounceTile tile) {
            volume = tile.getSoundVolume();
            range = tile.getSoundRange();
            try {
                attenuationType = SoundInstance.AttenuationType.valueOf(tile.getAttenuationType());
            } catch (IllegalArgumentException e) {
                attenuationType = SoundInstance.AttenuationType.LINEAR;
            }
            boundingBoxEnabled = tile.isBoundingBoxEnabled();
            startX = tile.getStartX();
            startY = tile.getStartY();
            startZ = tile.getStartZ();
            endX = tile.getEndX();
            endY = tile.getEndY();
            endZ = tile.getEndZ();
            excludePlayersAbove = tile.isExcludePlayersAbove();
        }

        if (client.player == null || !AnnounceTile.isPointInConfiguredRange(
            client.player.getX(), client.player.getY(), client.player.getZ(), client.player.getBlockY(),
            pos, range, excludePlayersAbove, boundingBoxEnabled,
            startX, startY, startZ, endX, endY, endZ
        )) {
            return;
        }

        PlaybackController ctrl = controllers.computeIfAbsent(pos, k -> new PlaybackController());
        QueuedAnnouncement task = new QueuedAnnouncement(new ArrayList<>(entries), context, isRepeat, playbackId);

        final float finalVol = volume;
        final int finalRange = range;
        final SoundInstance.AttenuationType finalAtten = attenuationType;

        synchronized (ctrl.lock) {
            if (ctrl.playing) {
                if (isRepeat) {
                    return;
                }
                if (ctrl.playingRepeat) {
                    interruptControllerLocked(client, ctrl);
                    startTaskLocked(client, pos, ctrl, task, finalVol, finalRange, finalAtten);
                } else if (ctrl.triggerQueue.size() < 8) {
                    ctrl.triggerQueue.addLast(task);
                }
                return;
            }
            startTaskLocked(client, pos, ctrl, task, finalVol, finalRange, finalAtten);
        }
    }

    private static void startTaskLocked(MinecraftClient client, BlockPos pos, PlaybackController ctrl,
                                        QueuedAnnouncement task, float volume, int range,
                                        SoundInstance.AttenuationType attenuationType) {
        final long myGen = ctrl.generation.incrementAndGet();
        ctrl.playing = true;
        ctrl.playingRepeat = task.isRepeat;

        Thread worker = new Thread(() -> {
            boolean completedNormally = false;
            try {
                for (AnnouncementEntry entry : task.entries) {
                    if (Thread.currentThread().isInterrupted() || ctrl.generation.get() != myGen) break;
                    if (entry.isEmpty()) continue;

                    long delayMs = Math.max(0, entry.getDelaySeconds()) * 1000L;
                    if (delayMs > 0) {
                        long endWait = System.currentTimeMillis() + delayMs;
                        while (System.currentTimeMillis() < endWait) {
                            if (Thread.currentThread().isInterrupted() || ctrl.generation.get() != myGen) break;
                            Thread.sleep(Math.min(50L, Math.max(1L, endWait - System.currentTimeMillis())));
                        }
                    }
                    if (Thread.currentThread().isInterrupted() || ctrl.generation.get() != myGen) break;

                    List<SoundData> soundDataList = loadAnnouncementSequence(entry.getJsonName(), task.context);
                    if (soundDataList.isEmpty()) continue;

                    playSoundsSequential(client, pos, ctrl, myGen, soundDataList, volume, range, attenuationType);
                }

                if (!Thread.currentThread().isInterrupted() && ctrl.generation.get() == myGen) {
                    completedNormally = true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                LOGGER.debug("[EasyAnnouncement] Playback worker error at {}: {}", pos, e.getMessage());
            } finally {
                if (completedNormally && client != null) {
                    client.execute(() -> {
                        try {
                            if (ClientPlayNetworking.canSend(ANNOUNCEMENT_FINISHED_ID)) {
                                PacketByteBuf packetBuf = PacketByteBufs.create();
                                packetBuf.writeBlockPos(pos);
                                packetBuf.writeLong(task.playbackId);
                                ClientPlayNetworking.send(ANNOUNCEMENT_FINISHED_ID, packetBuf);
                            }
                        } catch (Exception ignored) {}
                    });
                }

                synchronized (ctrl.lock) {
                    if (ctrl.generation.get() == myGen) {
                        ctrl.playing = false;
                        ctrl.playingRepeat = false;
                        ctrl.activeThread = null;
                        ctrl.activeSound = null;

                        QueuedAnnouncement next = ctrl.triggerQueue.pollFirst();
                        if (next != null) {
                            startTaskLocked(client, pos, ctrl, next, volume, range, attenuationType);
                        }
                    }
                }
            }
        }, "EA-Player-" + pos.toShortString());

        worker.setDaemon(true);
        ctrl.activeThread = worker;
        worker.start();
    }

    private static void playSoundsSequential(MinecraftClient client, BlockPos pos, PlaybackController ctrl, long myGen,
                                             List<SoundData> soundDataList, float volume, int range,
                                             SoundInstance.AttenuationType attenuationType) throws InterruptedException {
        SoundManager soundManager = client.getSoundManager();
        if (soundManager == null) return;
        Random random = Random.create();

        for (SoundData soundData : soundDataList) {
            if (Thread.currentThread().isInterrupted() || ctrl.generation.get() != myGen) return;

            Identifier soundId = soundData.soundPath.contains(":")
                ? Identifier.tryParse(soundData.soundPath)
                : Identifier.tryParse(Easyannouncement.MOD_ID + ":" + soundData.soundPath);
            if (soundId == null) continue;

            SoundEvent soundEvent = Registry.SOUND_EVENT.getOrEmpty(soundId).orElseGet(() -> new SoundEvent(soundId));
            SoundInstance instance = buildSoundInstance(client, pos, soundEvent.getId(), random, volume, range, attenuationType);
            if (instance == null) continue;

            synchronized (ctrl.lock) {
                if (ctrl.generation.get() != myGen) return;
                ctrl.activeSound = instance;
            }

            try {
                client.submit(() -> soundManager.play(instance)).get(2, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                continue;
            }

            Thread.sleep(SOUND_START_GRACE_MS);

            long start = System.currentTimeMillis();
            while (ctrl.generation.get() == myGen) {
                if (Thread.currentThread().isInterrupted()) {
                    client.execute(() -> soundManager.stop(instance));
                    return;
                }
                boolean playing;
                try {
                    CompletableFuture<Boolean> fut = client.submit(() -> soundManager.isPlaying(instance));
                    playing = fut.get(1, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    client.execute(() -> soundManager.stop(instance));
                    Thread.currentThread().interrupt();
                    return;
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
        }
    }

    private static SoundInstance buildSoundInstance(MinecraftClient client, BlockPos pos, Identifier soundId,
                                                    Random random, float volume, int range,
                                                    SoundInstance.AttenuationType atten) {
        if (atten == SoundInstance.AttenuationType.NONE) {
            return new PositionedSoundInstance(
                soundId, SoundCategory.MASTER, volume, 1.0F, random, false, 0,
                SoundInstance.AttenuationType.NONE, 0.0, 0.0, 0.0, true
            );
        }

        double sx = pos.getX() + 0.5;
        double sy = pos.getY() + 0.5;
        double sz = pos.getZ() + 0.5;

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
            double dist = client.player != null ? client.player.getPos().distanceTo(new Vec3d(sx, sy, sz)) : 0.0;
            if (dist > range) return null;
            float attenuatedGain = Math.max(0.02F, volume * (1.0F - (float) (dist / range)));
            return new PositionedSoundInstance(
                soundId, SoundCategory.MASTER, attenuatedGain, 1.0F, random, false, 0,
                SoundInstance.AttenuationType.NONE, 0.0, 0.0, 0.0, true
            );
        }
    }

    // ========================================================================
    // MTR 3 DATA LOOKUPS & VARIABLE FORMATTING
    // ========================================================================

    private static String deriveRouteTypeFromClientData(long chosenRouteId, List<Long> platforms) {
        try {
            if (chosenRouteId != -1L) {
                Route route = ClientData.DATA_CACHE.routeIdMap.get(chosenRouteId);
                String val = deriveFromRoute(route);
                if (val != null) return val;
            }
            if (platforms != null && !platforms.isEmpty()) {
                final List<ScheduleEntry> all = new ArrayList<>();
                final long now = System.currentTimeMillis();
                for (long pid : platforms) {
                    final Set<ScheduleEntry> schedules = ClientData.SCHEDULES_FOR_PLATFORM.get(pid);
                    if (schedules != null) {
                        for (ScheduleEntry se : schedules) {
                            if (se.arrivalMillis >= now) {
                                final Route r = ClientData.DATA_CACHE.routeIdMap.get(se.routeId);
                                if (r != null && se.currentStationIndex < r.platformIds.size() - 1) {
                                    all.add(se);
                                }
                            }
                        }
                    }
                }
                if (!all.isEmpty()) {
                    Collections.sort(all);
                    Route route = ClientData.DATA_CACHE.routeIdMap.get(all.get(0).routeId);
                    String val = deriveFromRoute(route);
                    if (val != null) return val;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static void enqueueForTest(BlockPos pos, List<AnnouncementEntry> entries, AnnouncementContext context,
                                      boolean isRepeat, long playbackId,
                                      TestEntryPlayer entryPlayer, TestFinishListener finishListener) {
        if (entries == null || entries.isEmpty()) return;
        PlaybackController ctrl = controllers.computeIfAbsent(pos.toImmutable(), k -> new PlaybackController());
        QueuedAnnouncement task = new QueuedAnnouncement(new ArrayList<>(entries), context, isRepeat, playbackId);
        synchronized (ctrl.lock) {
            if (ctrl.playing) {
                if (isRepeat) {
                    return;
                }
                if (ctrl.playingRepeat) {
                    interruptControllerLocked(null, ctrl);
                    startTestTaskLocked(pos.toImmutable(), ctrl, task, entryPlayer, finishListener);
                } else if (ctrl.triggerQueue.size() < 8) {
                    ctrl.triggerQueue.addLast(task);
                }
                return;
            }
            startTestTaskLocked(pos.toImmutable(), ctrl, task, entryPlayer, finishListener);
        }
    }

    public static void stopForTest(BlockPos pos) {
        stopActiveAnnouncements(null, pos.toImmutable());
        controllers.remove(pos.toImmutable());
    }

    private static void startTestTaskLocked(BlockPos pos, PlaybackController ctrl, QueuedAnnouncement task,
                                            TestEntryPlayer entryPlayer, TestFinishListener finishListener) {
        final long myGen = ctrl.generation.incrementAndGet();
        ctrl.playing = true;
        ctrl.playingRepeat = task.isRepeat;

        Thread worker = new Thread(() -> {
            boolean completedNormally = false;
            try {
                for (AnnouncementEntry entry : task.entries) {
                    if (Thread.currentThread().isInterrupted() || ctrl.generation.get() != myGen) break;
                    if (entry.isEmpty()) continue;
                    entryPlayer.playEntry(entry, task.context, () -> Thread.currentThread().isInterrupted() || ctrl.generation.get() != myGen);
                }
                if (!Thread.currentThread().isInterrupted() && ctrl.generation.get() == myGen) {
                    completedNormally = true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                if (completedNormally && finishListener != null) {
                    finishListener.onFinished(pos, task.playbackId);
                }
                synchronized (ctrl.lock) {
                    if (ctrl.generation.get() == myGen) {
                        ctrl.playing = false;
                        ctrl.playingRepeat = false;
                        ctrl.activeThread = null;
                        ctrl.activeSound = null;
                        QueuedAnnouncement next = ctrl.triggerQueue.pollFirst();
                        if (next != null) {
                            startTestTaskLocked(pos, ctrl, next, entryPlayer, finishListener);
                        }
                    }
                }
            }
        }, "EA-TestPlayer-" + pos.toShortString());

        worker.setDaemon(true);
        ctrl.activeThread = worker;
        worker.start();
    }

    private static String deriveFromRoute(Route route) {
        if (route == null) return null;
        if (route.lightRailRouteNumber != null && !route.lightRailRouteNumber.isEmpty()) {
            return extractEnglishPart(route.lightRailRouteNumber);
        }
        if (route.routeType == mtr.data.RouteType.HIGH_SPEED) {
            return "high_speed";
        }
        return null;
    }

    public static List<SoundStep> parseAnnouncementJson(java.io.Reader reader, String jsonNamespace) {
        List<SoundStep> steps = new ArrayList<>();
        if (reader == null) return steps;
        String ns = (jsonNamespace == null || jsonNamespace.trim().isEmpty()) ? Easyannouncement.MOD_ID : jsonNamespace.trim();
        Gson gson = new Gson();
        JsonObject jsonObject = gson.fromJson(reader, JsonObject.class);
        if (jsonObject != null && jsonObject.has("sounds")) {
            JsonArray announcementArray = jsonObject.getAsJsonArray("sounds");
            if (announcementArray != null) {
                for (int i = 0; i < announcementArray.size(); i++) {
                    try {
                        JsonObject announcementObject = announcementArray.get(i).getAsJsonObject();
                        String rawSoundPath = null;
                        if (announcementObject.has("soundPath") && !announcementObject.get("soundPath").isJsonNull()) {
                            rawSoundPath = announcementObject.get("soundPath").getAsString();
                        } else if (announcementObject.has("soundId") && !announcementObject.get("soundId").isJsonNull()) {
                            rawSoundPath = announcementObject.get("soundId").getAsString();
                        }
                        if (rawSoundPath == null) continue;
                        rawSoundPath = rawSoundPath.trim();
                        if (rawSoundPath.isEmpty()) continue;
                        if (!rawSoundPath.contains(":")) {
                            rawSoundPath = ns + ":" + rawSoundPath;
                        }
                        double duration = (announcementObject.has("duration") && !announcementObject.get("duration").isJsonNull())
                            ? announcementObject.get("duration").getAsDouble()
                            : 0.0;
                        steps.add(new SoundStep(rawSoundPath, duration));
                    } catch (Exception ignored) {}
                }
            }
        }
        return steps;
    }

    private static List<SoundData> loadAnnouncementSequence(String selectedJson, AnnouncementContext context) {
        List<SoundData> soundDataList = new ArrayList<>();
        String trimmed = selectedJson == null ? "" : selectedJson.trim();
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

        Optional<Resource> resourceOptional = jsonId != null
            ? client.getResourceManager().getResource(jsonId)
            : Optional.empty();

        if (resourceOptional.isPresent()) {
            try (InputStream inputStream = resourceOptional.get().getInputStream();
                 InputStreamReader reader = new InputStreamReader(inputStream, StandardCharsets.UTF_8)) {
                List<SoundStep> steps = parseAnnouncementJson(reader, jsonNamespace);
                for (SoundStep step : steps) {
                    for (String formatted : getFormattedAnnouncement(step.rawSoundPath, context)) {
                        soundDataList.add(new SoundData(formatted, step.duration));
                    }
                }
                return soundDataList;
            } catch (Exception e) {
                LOGGER.warn("[EasyAnnouncement] Failed loading JSON '{}': {}", selectedJson, e.getMessage());
            }
        }

        // Direct sound event fallback (NOW ALSO applies variable substitution!)
        for (String formatted : getFormattedAnnouncement(trimmed, context)) {
            Identifier soundId = formatted.contains(":")
                ? Identifier.tryParse(formatted)
                : Identifier.tryParse(Easyannouncement.MOD_ID + ":" + formatted);
            if (soundId != null) {
                soundDataList.add(new SoundData(soundId.toString(), 0.0));
            }
        }
        return soundDataList;
    }

    private static List<String> getFormattedAnnouncement(String soundPath, AnnouncementContext context) {
        List<String> formattedSoundPaths = new ArrayList<>();
        String platformName = getPlatformName(context);
        String routeName = getRouteName(context);
        String currentStationName = getCurrentStationName(context);
        String nextStationName = getNextStationName(context);

        String formatted = formatSoundPath(
            soundPath,
            platformName,
            context.getDestination(),
            context.getRouteType(),
            routeName,
            context.getHh(),
            context.getMm(),
            currentStationName,
            nextStationName
        );
        if (!formatted.isEmpty()) {
            formattedSoundPaths.add(formatted);
        }
        return formattedSoundPaths;
    }

    public static String formatSoundPath(String soundPath, String platformName, String destination,
                                         String routeType, String routeName, String hh, String mm,
                                         String currentStationName, String nextStationName) {
        if (soundPath == null || soundPath.isEmpty()) return "";
        String formatted = soundPath
            .replace("($track)", platformName == null ? "" : cleanMtrText(platformName))
            .replace("($boundfor)", destination == null ? "" : cleanMtrText(destination))
            .replace("($routetype)", cleanRouteText(routeType))
            .replace("($route)", routeName == null ? "" : cleanRouteText(extractEnglishPart(routeName)))
            .replace("($hh)", hh == null ? "00" : hh)
            .replace("($mm)", mm == null ? "00" : mm)
            .replace("($currentstation)", currentStationName == null ? "" : cleanMtrText(currentStationName))
            .replace("($nextstation)", nextStationName == null ? "" : cleanMtrText(nextStationName));
        return sanitizeSoundIdentifier(formatted);
    }

    public static String sanitizeSoundIdentifier(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (raw.contains(":")) {
            String[] parts = raw.split(":", 2);
            String ns = parts[0].toLowerCase(Locale.ENGLISH).replaceAll("[^a-z0-9._-]", "");
            String path = parts[1].toLowerCase(Locale.ENGLISH).replaceAll("[^a-z0-9/._-]", "");
            if (ns.isEmpty() || path.isEmpty()) return "";
            return ns + ":" + path;
        }
        return raw.toLowerCase(Locale.ENGLISH).replaceAll("[^a-z0-9/._-]", "");
    }

    private static String getPlatformName(AnnouncementContext context) {
        if (context.getChosenPlatformId() != -1L) {
            Platform platform = ClientData.DATA_CACHE.platformIdMap.get(context.getChosenPlatformId());
            return platform != null && platform.name != null ? cleanMtrText(platform.name) : "platform_name_unknown";
        }
        List<Long> selectedPlatforms = context.getPlatformIds();
        if (selectedPlatforms.isEmpty()) return "platform_name_not_found";
        Platform platform = ClientData.DATA_CACHE.platformIdMap.get(selectedPlatforms.get(0));
        return platform != null && platform.name != null ? cleanMtrText(platform.name) : "platform_name_unknown";
    }

    private static String getRouteName(AnnouncementContext context) {
        if (context.getChosenRouteId() != -1L) {
            Route route = ClientData.DATA_CACHE.routeIdMap.get(context.getChosenRouteId());
            if (route == null || route.name == null || route.name.isEmpty()) return "route_name_unknown";
            return cleanRouteText(extractEnglishPart(route.name));
        }
        List<Long> selectedPlatforms = context.getPlatformIds();
        if (selectedPlatforms.isEmpty()) return "route_name_not_found";
        final List<ScheduleEntry> all = new ArrayList<>();
        final long now = System.currentTimeMillis();
        for (long platformId : selectedPlatforms) {
            final Set<ScheduleEntry> schedules = ClientData.SCHEDULES_FOR_PLATFORM.get(platformId);
            if (schedules != null) {
                for (ScheduleEntry se : schedules) {
                    if (se.arrivalMillis >= now) {
                        Route r = ClientData.DATA_CACHE.routeIdMap.get(se.routeId);
                        if (r != null && se.currentStationIndex < r.platformIds.size() - 1) {
                            all.add(se);
                        }
                    }
                }
            }
        }
        if (all.isEmpty()) return "route_name_unknown";
        Collections.sort(all);
        Route route = ClientData.DATA_CACHE.routeIdMap.get(all.get(0).routeId);
        if (route == null || route.name == null || route.name.isEmpty()) return "route_name_unknown";
        return cleanRouteText(extractEnglishPart(route.name));
    }

    private static String getCurrentStationName(AnnouncementContext context) {
        if (context.getChosenRouteId() != -1L && context.getChosenCurrentStationIndex() >= 0) {
            Route route = ClientData.DATA_CACHE.routeIdMap.get(context.getChosenRouteId());
            if (route != null && context.getChosenCurrentStationIndex() < route.platformIds.size()) {
                long currentPlatformId = route.platformIds.get(context.getChosenCurrentStationIndex()).platformId;
                var st = ClientData.DATA_CACHE.platformIdToStation.get(currentPlatformId);
                if (st != null && st.name != null && !st.name.isEmpty()) {
                    return extractEnglishClean(st.name);
                }
            }
        }
        long pid = context.getChosenPlatformId() != -1L
            ? context.getChosenPlatformId()
            : (!context.getPlatformIds().isEmpty() ? context.getPlatformIds().get(0) : -1L);
        if (pid != -1L) {
            var st = ClientData.DATA_CACHE.platformIdToStation.get(pid);
            if (st != null && st.name != null && !st.name.isEmpty()) {
                return extractEnglishClean(st.name);
            }
        }
        return "station_name_unknown";
    }

    private static String getNextStationName(AnnouncementContext context) {
        if (context.getChosenRouteId() != -1L && context.getChosenCurrentStationIndex() != -1) {
            Route route = ClientData.DATA_CACHE.routeIdMap.get(context.getChosenRouteId());
            if (route != null && route.platformIds != null && context.getChosenCurrentStationIndex() + 1 < route.platformIds.size()) {
                var platformInfo = route.platformIds.get(context.getChosenCurrentStationIndex() + 1);
                if (platformInfo != null) {
                    var st = ClientData.DATA_CACHE.platformIdToStation.get(platformInfo.platformId);
                    if (st != null && st.name != null && !st.name.isEmpty()) {
                        return extractEnglishClean(st.name);
                    }
                }
            }
        }
        List<Long> selectedPlatforms = context.getPlatformIds();
        if (selectedPlatforms == null || selectedPlatforms.isEmpty()) return "next_station_name_not_found";
        long pid = context.getChosenPlatformId() != -1L ? context.getChosenPlatformId() : selectedPlatforms.get(0);
        List<ClientCache.PlatformRouteDetails> routeDetails = ClientData.DATA_CACHE.requestPlatformIdToRoutes(pid);
        if (routeDetails != null && !routeDetails.isEmpty()) {
            ClientCache.PlatformRouteDetails details = routeDetails.get(0);
            int nextIndex = details != null ? details.currentStationIndex + 1 : -1;
            if (details != null && details.stationDetails != null && nextIndex >= 0 && nextIndex < details.stationDetails.size()) {
                var stationDetail = details.stationDetails.get(nextIndex);
                if (stationDetail != null && stationDetail.stationName != null && !stationDetail.stationName.isEmpty()) {
                    return extractEnglishClean(stationDetail.stationName);
                }
            }
        }
        return "next_station_name_unknown";
    }

    public static String extractEnglishPart(String rawName) {
        return AnnounceTile.extractAfterLastPipe(rawName);
    }

    private static String extractEnglishClean(String rawName) {
        return cleanMtrText(extractEnglishPart(rawName));
    }

    public static String cleanMtrText(String text) {
        if (text == null || text.isEmpty()) return text;
        return text.replaceAll("[(),.& ]", "").toLowerCase(Locale.ENGLISH);
    }

    public static String cleanRouteText(String text) {
        if (text == null || text.isEmpty()) return "";
        String removed = text.replaceAll("[(),.& ]", "");
        String lowered = removed.toLowerCase(Locale.ENGLISH);
        String underscored = lowered.replaceAll("[\\s-]+", "_");
        String filtered = underscored.replaceAll("[^a-z0-9_/]", "");
        return filtered.replaceAll("_+", "_").replaceAll("^_+|_+$", "");
    }

    public static int calculateRepeatIntervalSeconds(List<AnnouncementEntry> repeatEntries) {
        if (repeatEntries == null || repeatEntries.isEmpty()) return 60;
        int totalSeconds = 0;
        MinecraftClient client = MinecraftClient.getInstance();
        for (AnnouncementEntry entry : repeatEntries) {
            if (entry.isEmpty()) continue;
            totalSeconds += Math.max(0, entry.getDelaySeconds());
            if (client == null || client.getResourceManager() == null) continue;
            String trimmed = entry.getJsonName().trim();
            Identifier jsonId = trimmed.contains(":")
                ? Identifier.tryParse(trimmed.split(":", 2)[0] + ":sounds/" + trimmed.split(":", 2)[1] + ".json")
                : Identifier.tryParse(Easyannouncement.MOD_ID + ":sounds/" + trimmed + ".json");
            if (jsonId == null) continue;
            try {
                Optional<Resource> resOpt = client.getResourceManager().getResource(jsonId);
                if (resOpt.isPresent()) {
                    try (InputStream is = resOpt.get().getInputStream()) {
                        JsonObject jsonObject = new Gson().fromJson(new InputStreamReader(is, StandardCharsets.UTF_8), JsonObject.class);
                        if (jsonObject != null && jsonObject.has("sounds")) {
                            JsonArray soundsArray = jsonObject.getAsJsonArray("sounds");
                            if (soundsArray != null) {
                                for (int i = 0; i < soundsArray.size(); i++) {
                                    JsonObject soundObj = soundsArray.get(i).getAsJsonObject();
                                    if (soundObj.has("duration")) {
                                        totalSeconds += (int) Math.ceil(soundObj.get("duration").getAsDouble());
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        return Math.max(totalSeconds, 1);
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
