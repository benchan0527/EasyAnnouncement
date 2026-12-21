package com.botamochi.easyannouncement;

import com.botamochi.easyannouncement.client.AnnounceReceiveFromServer;
import com.botamochi.easyannouncement.client.MainScreen;
import com.botamochi.easyannouncement.client.PlatformSelectionScreen;
import com.botamochi.easyannouncement.client.RouteSelectionScreen;
import com.botamochi.easyannouncement.data.AnnouncementEntry;
import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import com.botamochi.easyannouncement.world.AnnounceTilePositionsSavedData;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.netty.buffer.Unpooled;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class EasyAnnouncementLogicTest {

    @Test
    void testTriggerWindowPositiveZeroAndNegativeThresholds() {
        long now = 1_700_000_000_000L;

        // Positive threshold: 30 seconds before arrival
        assertFalse(AnnounceTile.shouldTriggerTrain(31_000L, now + 45_000L, now, 30));
        assertTrue(AnnounceTile.shouldTriggerTrain(30_000L, now + 45_000L, now, 30));
        // Server lagged 2.5 seconds -> still caught within 4s catch-up window!
        assertTrue(AnnounceTile.shouldTriggerTrain(27_500L, now + 42_500L, now, 30));
        // Too late (>4s past threshold)
        assertFalse(AnnounceTile.shouldTriggerTrain(25_500L, now + 40_500L, now, 30));
        // Already departed
        assertFalse(AnnounceTile.shouldTriggerTrain(28_000L, now - 1000L, now, 30));

        // Zero threshold: play on arrival
        assertFalse(AnnounceTile.shouldTriggerTrain(1000L, now + 20_000L, now, 0));
        assertTrue(AnnounceTile.shouldTriggerTrain(400L, now + 20_000L, now, 0));
        assertTrue(AnnounceTile.shouldTriggerTrain(-2000L, now + 18_000L, now, 0));

        // Negative threshold: 5 seconds after arrival
        assertFalse(AnnounceTile.shouldTriggerTrain(-4000L, now + 15_000L, now, -5));
        assertTrue(AnnounceTile.shouldTriggerTrain(-5000L, now + 15_000L, now, -5));
        assertTrue(AnnounceTile.shouldTriggerTrain(-8500L, now + 15_000L, now, -5));
        assertFalse(AnnounceTile.shouldTriggerTrain(-9500L, now + 15_000L, now, -5));
    }

    @Test
    void testTrainKeyStableAcrossEtaJitter() {
        long platformId = 9876543210123L;
        long routeId = 1234567890123L;
        long departureIndex = 42L;

        String key1 = AnnounceTile.buildTrainKey(platformId, routeId, departureIndex);
        String key2 = AnnounceTile.buildTrainKey(platformId, routeId, departureIndex);
        String keyNextTrain = AnnounceTile.buildTrainKey(platformId, routeId, departureIndex + 1);

        assertEquals(key1, key2);
        assertNotEquals(key1, keyNextTrain);
    }

    @Test
    void testRouteAndTerminatingArrivalFiltering() {
        long now = 1_700_000_000_000L;
        List<AnnounceTile.ArrivalCandidate> arrivals = List.of(
            new AnnounceTile.ArrivalCandidate(100L, true, now + 5_000L),   // Terminating inbound Route 100
            new AnnounceTile.ArrivalCandidate(200L, false, now - 2_000L),  // Already departed Route 200
            new AnnounceTile.ArrivalCandidate(200L, false, now + 15_000L), // Upcoming outbound Route 200
            new AnnounceTile.ArrivalCandidate(300L, false, now + 20_000L)  // Upcoming outbound Route 300
        );

        // 1. Trigger mode with no route filter: skips terminating inbound Route 100 because non-terminating routes exist
        List<AnnounceTile.ArrivalCandidate> triggerAll = AnnounceTile.filterArrivalCandidates(arrivals, List.of(), now, false);
        assertEquals(3, triggerAll.size());
        assertTrue(triggerAll.stream().noneMatch(a -> a.terminating));

        // 2. Trigger mode filtered to ONLY Route 300: ignores Route 100 & Route 200 on shared platform
        List<AnnounceTile.ArrivalCandidate> triggerRoute300 = AnnounceTile.filterArrivalCandidates(arrivals, List.of(300L), now, false);
        assertEquals(1, triggerRoute300.size());
        assertEquals(300L, triggerRoute300.get(0).routeId);

        // 3. Repeat mode: skips terminating AND skips already-departed (now - 2000ms)
        List<AnnounceTile.ArrivalCandidate> repeatAll = AnnounceTile.filterArrivalCandidates(arrivals, List.of(), now, true);
        assertEquals(2, repeatAll.size());
        assertEquals(200L, repeatAll.get(0).routeId);
        assertEquals(now + 15_000L, repeatAll.get(0).departureMs);

        // 4. Dedicated alighting-only platform (100% terminating): still allowed for trigger!
        List<AnnounceTile.ArrivalCandidate> onlyTerminating = List.of(
            new AnnounceTile.ArrivalCandidate(100L, true, now + 5_000L)
        );
        List<AnnounceTile.ArrivalCandidate> triggerAlighOnly = AnnounceTile.filterArrivalCandidates(onlyTerminating, List.of(), now, false);
        assertEquals(1, triggerAlighOnly.size());
        assertTrue(triggerAlighOnly.get(0).terminating);
    }

    @Test
    void testLocalTimezoneHhMmHongKongVsUtc() {
        // 2026-06-01 01:30:00 UTC == 09:30:00 Asia/Hong_Kong (UTC+8)
        long epochMs = ZonedDateTime.of(2026, 6, 1, 1, 30, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli();

        String[] utc = AnnounceTile.formatLocalHhMm(epochMs, ZoneId.of("UTC"));
        String[] hk = AnnounceTile.formatLocalHhMm(epochMs, ZoneId.of("Asia/Hong_Kong"));

        assertArrayEquals(new String[]{"01", "30"}, utc);
        assertArrayEquals(new String[]{"09", "30"}, hk);
        assertArrayEquals(new String[]{"00", "00"}, AnnounceTile.formatLocalHhMm(0L, ZoneId.of("Asia/Hong_Kong")));
    }

    @Test
    void testWorldCoordinateBoundingBoxRangeAndExcludeAbove() {
        BlockPos blockPos = new BlockPos(1500, 70, -2300);

        int startX = 1510, startY = 75, startZ = -2290;
        int endX = 1490, endY = 68, endZ = -2310;

        assertTrue(AnnounceTile.isPointInConfiguredRange(
            1510.8, 70.0, -2300.5, 70,
            blockPos, 64, false, true,
            startX, startY, startZ, endX, endY, endZ
        ));
        assertFalse(AnnounceTile.isPointInConfiguredRange(
            1515.0, 70.0, -2300.5, 70,
            blockPos, 64, false, true,
            startX, startY, startZ, endX, endY, endZ
        ));
        assertFalse(AnnounceTile.isPointInConfiguredRange(
            1500.5, 70.0, -2300.5, 70,
            new BlockPos(1400, 70, -2300), 64, false, true,
            1300, 60, -2400, 1600, 80, -2200
        ));
        assertTrue(AnnounceTile.isPointInConfiguredRange(
            1500.5, 70.0, -2300.5, 70,
            blockPos, 64, true, false,
            0, 0, 0, 0, 0, 0
        ));
        assertFalse(AnnounceTile.isPointInConfiguredRange(
            1500.5, 71.0, -2300.5, 71,
            blockPos, 64, true, false,
            0, 0, 0, 0, 0, 0
        ));
    }

    @Test
    void testConfigPacketRoundTripPreservesSecondsRoutesAndUtf8() {
        PacketByteBuf buf = new PacketByteBuf(Unpooled.buffer());
        BlockPos pos = new BlockPos(123, 64, -456);
        List<Long> platforms = List.of(1000000000001L, 2000000000002L);
        List<Long> routes = List.of(3000000000003L, 4000000000004L);
        List<AnnouncementEntry> triggers = List.of(
            new AnnouncementEntry("easyannouncement:z_nrplatmusic116_012", 0),
            new AnnouncementEntry("easyannouncement:normalsoondoors", 12)
        );
        List<AnnouncementEntry> repeats = List.of(
            new AnnouncementEntry("easyannouncement:safety_reminder", 0)
        );

        AnnounceSendToClient.writeConfigPayload(
            buf, pos, 40, platforms, triggers, repeats,
            1.8F, 96, "LINEAR", true,
            100, 60, -500, 150, 80, -400,
            "EXACT", true, 40, false, routes
        );

        assertEquals(pos, buf.readBlockPos());
        assertEquals(40, buf.readInt());
        assertArrayEquals(new long[]{1000000000001L, 2000000000002L}, buf.readLongArray());

        assertEquals(2, buf.readInt());
        assertEquals("easyannouncement:z_nrplatmusic116_012", AnnounceSendToClient.readString(buf));
        assertEquals(0, buf.readInt());
        assertEquals("easyannouncement:normalsoondoors", AnnounceSendToClient.readString(buf));
        assertEquals(12, buf.readInt());

        assertEquals(1, buf.readInt());
        assertEquals("easyannouncement:safety_reminder", AnnounceSendToClient.readString(buf));
        assertEquals(0, buf.readInt());

        assertEquals(1.8F, buf.readFloat(), 0.001F);
        assertEquals(96, buf.readInt());
        assertEquals("LINEAR", AnnounceSendToClient.readString(buf));
        assertTrue(buf.readBoolean());
        assertEquals(100, buf.readInt());
        assertEquals(60, buf.readInt());
        assertEquals(-500, buf.readInt());
        assertEquals(150, buf.readInt());
        assertEquals(80, buf.readInt());
        assertEquals(-400, buf.readInt());
        assertEquals("EXACT", AnnounceSendToClient.readString(buf));
        assertTrue(buf.readBoolean());
        assertEquals(40, buf.readInt());
        assertFalse(buf.readBoolean());
        assertArrayEquals(new long[]{3000000000003L, 4000000000004L}, buf.readLongArray());
        assertEquals(0, buf.readableBytes());
        buf.release();
    }

    @Test
    void testAnnounceStartV3PacketRoundTripIncludesRouteNumberAndPlaybackId() {
        PacketByteBuf buf = new PacketByteBuf(Unpooled.buffer());
        BlockPos pos = new BlockPos(10, 70, 20);
        List<Long> platforms = List.of(555555555555L);
        List<AnnouncementEntry> entries = List.of(new AnnouncementEntry("mtr:arriving", 0));

        AnnounceSendToClient.writeAnnounceStartPayload(
            buf, platforms, pos, entries,
            "羅湖|Lo Wu", "G04", "09", "30",
            555555555555L, 999999999999L, -2,
            true, "Platform 2", "東中線|East Central Line", "G04", 77L
        );

        assertEquals(pos, buf.readBlockPos());
        assertArrayEquals(new long[]{555555555555L}, buf.readLongArray());
        assertEquals(3, buf.readByte() & 0xFF);
        assertTrue(buf.readBoolean());
        assertEquals(1, buf.readInt());
        assertEquals("mtr:arriving", AnnounceSendToClient.readString(buf));
        assertEquals(0, buf.readInt());
        assertEquals("羅湖|Lo Wu", AnnounceSendToClient.readString(buf));
        assertEquals("G04", AnnounceSendToClient.readString(buf));
        assertEquals("09", AnnounceSendToClient.readString(buf));
        assertEquals("30", AnnounceSendToClient.readString(buf));
        assertEquals(555555555555L, buf.readLong());
        assertEquals(999999999999L, buf.readLong());
        assertEquals(-2, buf.readInt());
        assertEquals("Platform 2", AnnounceSendToClient.readString(buf));
        assertEquals("東中線|East Central Line", AnnounceSendToClient.readString(buf));
        assertEquals("G04", AnnounceSendToClient.readString(buf));
        assertEquals(77L, buf.readLong());
        assertEquals(0, buf.readableBytes());
        buf.release();
    }

    @Test
    void testNbtRoundTripSelfHealingAndCopyBlockVerticalOrCrossStation() {
        NbtCompound nbt = new NbtCompound();
        nbt.putLongArray("PlatformId", new long[]{1111111111L, 2222222222L});
        nbt.putLongArray("SelectedRouteIds", new long[]{7777777L});
        nbt.putInt("TimeBeforeAnnounce", 40);
        nbt.put("AnnouncementEntries", new net.minecraft.nbt.NbtList()); // Deliberately empty
        nbt.putFloat("SoundVolume", 0.0F);      // Corrupted -> self-heals to 2.0F
        nbt.putInt("SoundRange", 0);            // Corrupted -> self-heals to 64
        nbt.putString("AttenuationType", "BAD");// Corrupted -> self-heals to LINEAR
        nbt.putInt("RepeatIntervalSeconds", 0); // Corrupted -> self-heals to 60
        nbt.putBoolean("BoundingBoxEnabled", true);
        nbt.putInt("StartX", 90);
        nbt.putInt("StartY", 60);
        nbt.putInt("StartZ", 190);
        nbt.putInt("EndX", 110);
        nbt.putInt("EndY", 70);
        nbt.putInt("EndZ", 210);
        nbt.putInt("SavedPosX", 100);
        nbt.putInt("SavedPosY", 64);
        nbt.putInt("SavedPosZ", 200);

        // 1. Same position: self-heals corrupted fields, keeps platforms & routes
        AnnounceTile samePosTile = AnnounceTile.createForTest(new BlockPos(100, 64, 200));
        samePosTile.readNbt(nbt);
        assertEquals(40, samePosTile.getSeconds());
        assertEquals(List.of(1111111111L, 2222222222L), samePosTile.getSelectedPlatformIds());
        assertEquals(List.of(7777777L), samePosTile.getSelectedRouteIds());
        assertTrue(samePosTile.getAnnouncementEntries().isEmpty());
        assertEquals(2.0F, samePosTile.getSoundVolume(), 0.001F);
        assertEquals(64, samePosTile.getSoundRange());
        assertEquals("LINEAR", samePosTile.getAttenuationType());
        assertEquals(60, samePosTile.getRepeatIntervalSeconds());

        // 2. Copy along same platform (+20 X, +0 Y, -10 Z -> dist^2=500 <= 1024, |dy|<=6): keeps platforms & routes, shifts box
        AnnounceTile samePlatformCopy = AnnounceTile.createForTest(new BlockPos(120, 64, 190));
        samePlatformCopy.readNbt(nbt);
        assertEquals(List.of(1111111111L, 2222222222L), samePlatformCopy.getSelectedPlatformIds());
        assertEquals(List.of(7777777L), samePlatformCopy.getSelectedRouteIds());
        assertEquals(110, samePlatformCopy.getStartX());
        assertEquals(180, samePlatformCopy.getStartZ());

        // 3. Copy to different floor/level (+0 X, -12 Y -> |dy| > 6): clears BOTH platforms & routes!
        AnnounceTile lowerLevelCopy = AnnounceTile.createForTest(new BlockPos(100, 52, 200));
        lowerLevelCopy.readNbt(nbt);
        assertTrue(lowerLevelCopy.getSelectedPlatformIds().isEmpty());
        assertTrue(lowerLevelCopy.getSelectedRouteIds().isEmpty());
        assertEquals(48, lowerLevelCopy.getStartY());

        // 4. Copy >32 blocks horizontally (+50 X): clears BOTH platforms & routes!
        AnnounceTile otherStationCopy = AnnounceTile.createForTest(new BlockPos(150, 64, 200));
        otherStationCopy.readNbt(nbt);
        assertTrue(otherStationCopy.getSelectedPlatformIds().isEmpty());
        assertTrue(otherStationCopy.getSelectedRouteIds().isEmpty());
        assertEquals(140, otherStationCopy.getStartX());
    }

    @Test
    void testExtractEnglishNoSpaceMtr4DoublePipeThreeLangAndHyphenRemoval() {
        // MTR 4 || hidden subtitle stripping
        assertEquals("eastcentralline", AnnounceReceiveFromServer.extractEnglishNoSpace("East Central Line||South Mountain"));
        assertEquals("eastcentralline", AnnounceReceiveFromServer.extractEnglishNoSpace("東中線|East Central Line||快速 往南山"));
        assertEquals("", AnnounceReceiveFromServer.extractEnglishNoSpace("東中線||South Mountain"));
        assertEquals("g04", AnnounceReceiveFromServer.extractEnglishNoSpace("G04||Hillford"));

        // 3-language pipes & CJK with digits
        assertEquals("eastcentralline", AnnounceReceiveFromServer.extractEnglishNoSpace("東中線|东中线|East Central Line"));
        assertEquals("kimizaki", AnnounceReceiveFromServer.extractEnglishNoSpace("君崎|きみざき|Kimizaki"));
        assertEquals("line1", AnnounceReceiveFromServer.extractEnglishNoSpace("1號綫|Line 1||Up"));
        assertEquals("eastrailline", AnnounceReceiveFromServer.extractEnglishNoSpace("東鐵綫|East Rail Line|Express"));

        // Hyphen '-' removal explicitly confirmed as desired behavior
        assertEquals("islandmid", AnnounceReceiveFromServer.extractEnglishNoSpace("中島|Island-Mid"));
    }

    @Test
    void testMultiEntryTimingOffsetNoDoubleWait() {
        long taskStart = 100_000L;
        // Entry 1 (delay=0, 12s music) finishes at taskStart + 12_000ms
        long afterMusic = taskStart + 12_000L;

        // Entry 2 (delay=12) -> remaining wait at t=12s is 0ms (starts immediately at t=12s, NOT t=24s!)
        assertEquals(0L, AnnounceReceiveFromServer.computeRemainingEntryWaitMs(taskStart, 12, afterMusic));

        // Entry 2 (delay=15) -> remaining wait at t=12s is 3000ms (starts at t=15s)
        assertEquals(3_000L, AnnounceReceiveFromServer.computeRemainingEntryWaitMs(taskStart, 15, afterMusic));

        // Entry 2 (delay=0) -> remaining wait at t=12s is 0ms (waited for Entry 1 to finish -> no overlap)
        assertEquals(0L, AnnounceReceiveFromServer.computeRemainingEntryWaitMs(taskStart, 0, afterMusic));
    }

    @Test
    void testVariableFormattingAndClipboardParsing() {
        List<Long> selected = List.of(101L, 202L);
        assertEquals("2", AnnounceReceiveFromServer.getTrackNumber(selected, 202L, "Platform 2"));
        assertEquals("2", AnnounceReceiveFromServer.getTrackNumber(selected, 202L, ""));

        String path = AnnounceReceiveFromServer.formatSoundPath(
            "cnr:announce/($route)_to_($boundfor)_p($track)_($routetype)_($hh)($mm)_($currentstation)_($nextstation)",
            "2", "Platform 2", "羅湖|Lo Wu", "G04||Hillford", "東鐵綫|East Rail Line||Express",
            "09", "30", "admiralty", "exhibitioncentre"
        );
        assertEquals("cnr:announce/eastrailline_to_lowu_p2_g04_0930_admiralty_exhibitioncentre", path);
        assertEquals("mtr:validpath/123-abc.ogg", AnnounceReceiveFromServer.sanitizeSoundIdentifier("MTR:Valid Path/123-ABC.ogg!?"));

        assertArrayEquals(new int[]{10, 64, -20, 30, 80, 40}, MainScreen.parseAllPositions("10, 64, -20, 30, 80, 40"));
        assertArrayEquals(new int[]{10, 64, -20, 30, 80, 40}, MainScreen.parseAllPositions("10,64,-20 30,80,40"));
        assertArrayEquals(new int[]{5, 64, -8, 5, 64, -8}, MainScreen.parseAllPositions("5 64 -8"));
        assertNull(MainScreen.parseAllPositions("bad"));
    }

    @Test
    void testMultiSidingSameDepartureIndexDifferentArrivalTimes() {
        long firstArrival = 1_700_000_000_000L;
        // Same train with 4s ETA jitter -> still considered the same train (deduplicated)
        assertTrue(AnnounceTile.isSameTrainArrival(firstArrival, firstArrival + 4_000L));
        assertTrue(AnnounceTile.isSameTrainArrival(firstArrival, firstArrival - 10_000L));
        // Second siding on the same route with same departureIndex arriving 30s later -> distinct train!
        assertFalse(AnnounceTile.isSameTrainArrival(firstArrival, firstArrival + 30_000L));
        assertFalse(AnnounceTile.isSameTrainArrival(null, firstArrival));
    }

    @Test
    void testSanitizeSoundIdentifierStripsLeadingTrailingDotsButKeepsInternalDots() {
        // Fixes CNR startremind.json / startremind_se.json "c_ofthetrain." trailing dot bug
        assertEquals("easyannouncement:c_ofthetrain", AnnounceReceiveFromServer.sanitizeSoundIdentifier("easyannouncement:c_ofthetrain."));
        assertEquals("easyannouncement:c_ofthetrain", AnnounceReceiveFromServer.sanitizeSoundIdentifier("  easyannouncement:..c_ofthetrain..  "));
        assertEquals("c_ofthetrain", AnnounceReceiveFromServer.sanitizeSoundIdentifier("c_ofthetrain."));
        // Preserves valid internal dots in vanilla/mod sound event IDs
        assertEquals("minecraft:block.note_block.pling", AnnounceReceiveFromServer.sanitizeSoundIdentifier("minecraft:block.note_block.pling"));
        assertEquals("", AnnounceReceiveFromServer.sanitizeSoundIdentifier("easyannouncement:..."));
    }

    @Test
    void testParseAnnouncementJsonSoundPathSoundIdAndDuration() {
        String json = """
            {
              "sounds": [
                { "soundPath": "  c_ofthetrain.  ", "duration": 2.5 },
                { "soundId": "mtr:bell", "duration": 1.2 },
                { "soundPath": "   " },
                "not_an_object",
                { "soundPath": "custom/clip", "duration": -3.0 }
              ]
            }
            """;
        List<AnnounceReceiveFromServer.SoundStep> steps = AnnounceReceiveFromServer.parseAnnouncementJson(
            new StringReader(json), "easyannouncement"
        );
        assertEquals(3, steps.size());
        assertEquals("easyannouncement:c_ofthetrain.", steps.get(0).soundPath);
        assertEquals(2.5, steps.get(0).durationSeconds, 0.001);
        assertEquals("easyannouncement:c_ofthetrain", AnnounceReceiveFromServer.sanitizeSoundIdentifier(steps.get(0).soundPath));
        assertEquals("mtr:bell", steps.get(1).soundPath);
        assertEquals(1.2, steps.get(1).durationSeconds, 0.001);
        assertEquals("easyannouncement:custom/clip", steps.get(2).soundPath);
        assertEquals(0.0, steps.get(2).durationSeconds, 0.001);
    }

    @Test
    void testPlatformNaturalNumericSorting() {
        List<String> platforms = new ArrayList<>(List.of("10", "2", "1", "23", "11", "20", "A", "Platform 3"));
        platforms.sort(PlatformSelectionScreen::comparePlatformNames);
        assertEquals(List.of("1", "2", "Platform 3", "10", "11", "20", "23", "A"), platforms);
    }

    @Test
    void testMultiplayerAnnouncementFinishedWaitsForAllActiveListeners() {
        AnnounceTile tile = AnnounceTile.createForTest(new BlockPos(0, 64, 0));
        UUID playerA = UUID.randomUUID();
        UUID playerB = UUID.randomUUID();

        long playbackId = tile.startSimulatedTriggerForTest(List.of(playerA, playerB), System.currentTimeMillis());
        assertTrue(tile.isTriggerPlaying());

        // Stale playbackId must be ignored
        tile.onAnnouncementFinished(playerA, playbackId - 1);
        assertTrue(tile.isTriggerPlaying());

        // Player A finishes early -> Player B is still listening, so lock MUST stay active
        tile.onAnnouncementFinished(playerA, playbackId);
        assertTrue(tile.isTriggerPlaying());

        // Player B finishes -> all listeners done, lock released!
        tile.onAnnouncementFinished(playerB, playbackId);
        assertFalse(tile.isTriggerPlaying());
    }

    @Test
    void testPlaybackControllerTriggerPreemptsRepeatAndQueuesSecondTrigger() throws Exception {
        BlockPos pos = new BlockPos(999, 64, 999);
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch repeatStarted = new CountDownLatch(1);
        CountDownLatch repeatInterruptedLatch = new CountDownLatch(1);
        CountDownLatch trigger1Started = new CountDownLatch(1);
        CountDownLatch allowTrigger1Finish = new CountDownLatch(1);
        CountDownLatch trigger2Done = new CountDownLatch(1);

        try {
            // 1. Start repeat
            AnnounceReceiveFromServer.enqueueForTest(pos, true, 1L, () -> {
                events.add("repeat_start");
                repeatStarted.countDown();
                try {
                    Thread.sleep(5000L);
                } catch (InterruptedException e) {
                    events.add("repeat_interrupted");
                    repeatInterruptedLatch.countDown();
                }
            });
            assertTrue(repeatStarted.await(2, TimeUnit.SECONDS));

            // 2. Trigger 1 preempts repeat immediately
            AnnounceReceiveFromServer.enqueueForTest(pos, false, 2L, () -> {
                events.add("trigger1_start");
                trigger1Started.countDown();
                try {
                    allowTrigger1Finish.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
                events.add("trigger1_end");
            });
            assertTrue(trigger1Started.await(2, TimeUnit.SECONDS));

            // 3. Repeat arriving while trigger is playing is dropped
            AnnounceReceiveFromServer.enqueueForTest(pos, true, 3L, () -> events.add("dropped_repeat"));

            // 4. Trigger 2 queues behind Trigger 1
            AnnounceReceiveFromServer.enqueueForTest(pos, false, 4L, () -> {
                events.add("trigger2_run");
                trigger2Done.countDown();
            });

            allowTrigger1Finish.countDown();
            assertTrue(trigger2Done.await(2, TimeUnit.SECONDS));

            assertTrue(repeatInterruptedLatch.await(2, TimeUnit.SECONDS), "Trigger should interrupt active repeat");
            assertFalse(events.contains("dropped_repeat"), "Repeat must not run during trigger");
            assertTrue(events.indexOf("trigger1_end") < events.indexOf("trigger2_run"),
                "Trigger 2 must run strictly after Trigger 1 finishes");
        } finally {
            AnnounceReceiveFromServer.stopForTest(pos);
        }
    }

    @Test
    void testSavedDataNbtRoundTripAndConcurrency() throws Exception {
        AnnounceTilePositionsSavedData data = new AnnounceTilePositionsSavedData();
        CountDownLatch done = new CountDownLatch(2);
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());

        Thread writer = new Thread(() -> {
            try {
                for (int i = 0; i < 200; i++) {
                    data.addPosition(new BlockPos(i, 64, i));
                    if (i % 5 == 0) {
                        data.removePosition(new BlockPos(i / 2, 64, i / 2));
                    }
                }
            } catch (Throwable t) {
                errors.add(t);
            } finally {
                done.countDown();
            }
        });
        Thread serializer = new Thread(() -> {
            try {
                for (int i = 0; i < 100; i++) {
                    NbtCompound tag = new NbtCompound();
                    data.writeNbt(tag);
                }
            } catch (Throwable t) {
                errors.add(t);
            } finally {
                done.countDown();
            }
        });
        writer.start();
        serializer.start();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertTrue(errors.isEmpty(), "Concurrent SavedData access threw: " + errors);

        NbtCompound saved = new NbtCompound();
        data.writeNbt(saved);
        AnnounceTilePositionsSavedData restored = AnnounceTilePositionsSavedData.fromNbt(saved);
        assertEquals(data.getPositions(), restored.getPositions());
    }

    @Test
    void testAllFiveLocaleFilesValidJsonNoDuplicatesAndIdenticalKeys() throws Exception {
        Path langDir = Path.of("src/main/resources/assets/easyannouncement/lang");
        List<String> locales = List.of("en_us.json", "zh_hk.json", "zh_tw.json", "zh_cn.json", "ja_jp.json");
        Pattern keyPattern = Pattern.compile("^\\s*\"([^\"]+)\"\\s*:", Pattern.MULTILINE);

        Set<String> referenceKeys = null;
        for (String file : locales) {
            String content = Files.readString(langDir.resolve(file), StandardCharsets.UTF_8);
            JsonObject obj = JsonParser.parseString(content).getAsJsonObject();

            // Check no duplicate keys in raw JSON text
            Set<String> seenKeys = new HashSet<>();
            Matcher m = keyPattern.matcher(content);
            while (m.find()) {
                String k = m.group(1);
                assertTrue(seenKeys.add(k), "Duplicate key '" + k + "' in " + file);
            }

            if (referenceKeys == null) {
                referenceKeys = new HashSet<>(obj.keySet());
            } else {
                assertEquals(referenceKeys, obj.keySet(), "Key mismatch in " + file);
            }
        }
        assertNotNull(referenceKeys);
        assertTrue(referenceKeys.contains("gui.easyannouncement.done"));
        assertTrue(referenceKeys.contains("gui.easyannouncement.no_nearby_platforms"));
        assertTrue(referenceKeys.contains("gui.easyannouncement.place_near_platforms"));
        assertTrue(referenceKeys.contains("gui.easyannouncement.nearby_platforms_count"));
        assertTrue(referenceKeys.contains("gui.easyannouncement.routes_for_platforms_count"));
        assertTrue(referenceKeys.contains("gui.easyannouncement.routes_at_station_count"));
        assertTrue(referenceKeys.contains("gui.easyannouncement.no_search_results"));
    }

    @Test
    void testUiInputDisplayAndRouteColorHelpers() {
        // MainScreen integer input guard (prevents premature autoSave on "" or "-")
        assertFalse(MainScreen.isCompleteInteger(null));
        assertFalse(MainScreen.isCompleteInteger(""));
        assertFalse(MainScreen.isCompleteInteger("   "));
        assertFalse(MainScreen.isCompleteInteger("-"));
        assertFalse(MainScreen.isCompleteInteger("+"));
        assertFalse(MainScreen.isCompleteInteger("12a"));
        assertTrue(MainScreen.isCompleteInteger("0"));
        assertTrue(MainScreen.isCompleteInteger("-5"));
        assertTrue(MainScreen.isCompleteInteger("40"));

        // MTR 4 display text cleanup (strips || hidden subtitle, formats | neatly)
        assertEquals("東中線 | East Central Line", PlatformSelectionScreen.cleanDisplayText("東中線|East Central Line||快速"));
        assertEquals("Hillford", PlatformSelectionScreen.cleanDisplayText("Hillford||Platform 1"));
        assertEquals("", PlatformSelectionScreen.cleanDisplayText(""));

        // RouteSelectionScreen dark-color readability boost
        assertEquals(0xFFFFFF, RouteSelectionScreen.ensureReadableRouteColor(0x000000));
        int liftedDarkBlue = RouteSelectionScreen.ensureReadableRouteColor(0x050520);
        int r = (liftedDarkBlue >> 16) & 0xFF;
        int g = (liftedDarkBlue >> 8) & 0xFF;
        int b = liftedDarkBlue & 0xFF;
        double lum = 0.299 * r + 0.587 * g + 0.114 * b;
        assertTrue(lum >= 85.0, "Dark route color should be lifted for button legibility, got lum=" + lum);
        assertEquals(0xFF5500, RouteSelectionScreen.ensureReadableRouteColor(0xFF5500));
    }

    @Test
    void testParallelMultiEntryOverlappingPlaybackFollowsExactDelayTimestamps() throws Exception {
        BlockPos pos = new BlockPos(777, 64, 777);
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch entryBStarted = new CountDownLatch(1);
        CountDownLatch queuedTriggerDone = new CountDownLatch(1);
        AtomicBoolean entryAFinished = new AtomicBoolean(false);
        AtomicBoolean overlappedWhileAStillRunning = new AtomicBoolean(false);

        try {
            // Task 1: Entry A starts at t=0ms (runs ~250ms), Entry B starts at t=60ms (runs ~150ms) -> MUST overlap!
            AnnounceReceiveFromServer.enqueueParallelEntriesForTest(
                pos, false, 10L,
                List.of(0, 60),
                List.of(
                    () -> {
                        events.add("A_start");
                        try { Thread.sleep(250L); } catch (InterruptedException ignored) {}
                        entryAFinished.set(true);
                        events.add("A_end");
                    },
                    () -> {
                        events.add("B_start");
                        overlappedWhileAStillRunning.set(!entryAFinished.get());
                        entryBStarted.countDown();
                        try { Thread.sleep(150L); } catch (InterruptedException ignored) {}
                        events.add("B_end");
                    }
                )
            );
            assertTrue(entryBStarted.await(2, TimeUnit.SECONDS));

            // Task 2: Queued second trigger must wait until BOTH A and B finish!
            AnnounceReceiveFromServer.enqueueForTest(pos, false, 11L, () -> {
                events.add("Task2_run");
                queuedTriggerDone.countDown();
            });
            assertTrue(queuedTriggerDone.await(3, TimeUnit.SECONDS));

            assertTrue(overlappedWhileAStillRunning.get(), "Entry B (delay=60ms) must start while Entry A (250ms) is still playing!");
            assertTrue(events.indexOf("A_end") < events.indexOf("Task2_run"), "Queued Task 2 must wait for Entry A");
            assertTrue(events.indexOf("B_end") < events.indexOf("Task2_run"), "Queued Task 2 must wait for Entry B");
        } finally {
            AnnounceReceiveFromServer.stopForTest(pos);
        }
    }

    @Test
    void testMainScreenHandlerCanUseChecksRemovedTileAndRange() {
        AnnounceTile tile = AnnounceTile.createForTest(new BlockPos(10, 64, 20));
        assertTrue(AnnounceTile.isUsableAt(tile, 12.0, 64.0, 20.5));
        assertFalse(AnnounceTile.isUsableAt(tile, 25.0, 64.0, 20.5));

        tile.markRemoved();
        assertFalse(AnnounceTile.isUsableAt(tile, 10.5, 64.5, 20.5));
        assertFalse(AnnounceTile.isUsableAt(null, 10.5, 64.5, 20.5));
    }

    @Test
    void testScreenOpeningDataReadMatchesWrite() {
        BlockPos pos = new BlockPos(42, 70, -88);
        AnnounceTile tile = AnnounceTile.createForTest(pos);
        PacketByteBuf buf = new PacketByteBuf(Unpooled.buffer());
        tile.writeScreenOpeningData(null, buf);

        assertEquals(pos, buf.readBlockPos());
        assertFalse(buf.readBoolean());
        assertEquals(0, buf.readableBytes());
        buf.release();
    }
}
