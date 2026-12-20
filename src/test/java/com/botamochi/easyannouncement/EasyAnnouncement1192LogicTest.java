package com.botamochi.easyannouncement;

import com.botamochi.easyannouncement.client.AnnounceReceiveFromServer;
import com.botamochi.easyannouncement.client.AnnouncementContext;
import com.botamochi.easyannouncement.client.MainScreen;
import com.botamochi.easyannouncement.data.AnnouncementEntry;
import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import com.botamochi.easyannouncement.world.AnnounceTilePositionsSavedData;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import io.netty.buffer.Unpooled;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class EasyAnnouncement1192LogicTest {

    // ========================================================================
    // 1. Trigger Timing & Deduplication
    // ========================================================================

    @Test
    void testTriggerWindowAndCatchupBoundaries() {
        // Positive threshold (10s before arrival): [6000ms .. 10000ms]
        assertFalse(AnnounceTile.shouldTriggerTrain(10_001L, 10));
        assertTrue(AnnounceTile.shouldTriggerTrain(10_000L, 10));
        assertTrue(AnnounceTile.shouldTriggerTrain(6_000L, 10));
        assertFalse(AnnounceTile.shouldTriggerTrain(5_999L, 10));

        // Zero threshold (at arrival): [-4000ms .. 500ms]
        assertFalse(AnnounceTile.shouldTriggerTrain(501L, 0));
        assertTrue(AnnounceTile.shouldTriggerTrain(500L, 0));
        assertTrue(AnnounceTile.shouldTriggerTrain(-4_000L, 0));
        assertFalse(AnnounceTile.shouldTriggerTrain(-4_001L, 0));

        // Negative threshold (-5s after arrival): [-9000ms .. -5000ms]
        assertFalse(AnnounceTile.shouldTriggerTrain(-4_999L, -5));
        assertTrue(AnnounceTile.shouldTriggerTrain(-5_000L, -5));
        assertTrue(AnnounceTile.shouldTriggerTrain(-9_000L, -5));
        assertFalse(AnnounceTile.shouldTriggerTrain(-9_001L, -5));
    }

    @Test
    void testTrainStopKeyUniqueness() {
        assertEquals("1001:2002:3", AnnounceTile.buildTrainStopKey(1001L, 2002L, 3));
        assertNotEquals(
            AnnounceTile.buildTrainStopKey(1001L, 2002L, 3),
            AnnounceTile.buildTrainStopKey(1001L, 2002L, 4)
        );
        assertNotEquals(
            AnnounceTile.buildTrainStopKey(1001L, 2002L, 3),
            AnnounceTile.buildTrainStopKey(1002L, 2002L, 3)
        );
    }

    @Test
    void testFormatLocalHhMmUsesTimezoneAndHandlesInvalidEpoch() {
        long epochMs = Instant.parse("2025-01-01T00:05:00Z").toEpochMilli();
        assertArrayEquals(new String[]{"00", "05"}, AnnounceTile.formatLocalHhMm(epochMs, ZoneId.of("UTC")));
        assertArrayEquals(new String[]{"08", "05"}, AnnounceTile.formatLocalHhMm(epochMs, ZoneId.of("Asia/Hong_Kong")));
        assertArrayEquals(new String[]{"00", "00"}, AnnounceTile.formatLocalHhMm(0L, ZoneId.of("UTC")));
        assertArrayEquals(new String[]{"00", "00"}, AnnounceTile.formatLocalHhMm(-1000L, ZoneId.of("UTC")));
    }

    // ========================================================================
    // 2. Spatial Range & 3D Bounding Box
    // ========================================================================

    @Test
    void testConfiguredRangeBoundingBoxAndExcludeAbove() {
        BlockPos blockPos = new BlockPos(100, 64, 200);

        // Inside reversed bounding box (110..90, 60..70, 210..190) with inclusive +1.0 upper block bound
        assertTrue(AnnounceTile.isPointInConfiguredRange(
            110.99, 64.0, 200.5, 64, blockPos, 32, false, true,
            110, 70, 210, 90, 60, 190
        ));
        // Exactly on min edge
        assertTrue(AnnounceTile.isPointInConfiguredRange(
            90.0, 60.0, 190.0, 60, blockPos, 32, false, true,
            110, 70, 210, 90, 60, 190
        ));
        // Just outside max+1.0 edge
        assertFalse(AnnounceTile.isPointInConfiguredRange(
            111.01, 64.0, 200.5, 64, blockPos, 32, false, true,
            90, 60, 190, 110, 70, 210
        ));
        // Outside soundRange even when inside bounding box
        assertFalse(AnnounceTile.isPointInConfiguredRange(
            150.0, 64.0, 200.5, 64, blockPos, 32, false, true,
            50, 60, 150, 200, 70, 250
        ));
        // excludePlayersAbove
        assertFalse(AnnounceTile.isPointInConfiguredRange(
            100.5, 65.0, 200.5, 65, blockPos, 64, true, false,
            0, 0, 0, 0, 0, 0
        ));
        assertTrue(AnnounceTile.isPointInConfiguredRange(
            100.5, 64.0, 200.5, 64, blockPos, 64, true, false,
            0, 0, 0, 0, 0, 0
        ));
    }

    // ========================================================================
    // 3. Packet Codecs (Round-Trip, V1 Back-Compat & Malformed Fuzzing)
    // ========================================================================

    @Test
    void testConfigPayloadRoundTrip() {
        AnnounceTile tile = AnnounceTile.createForTest(new BlockPos(10, 65, -20));
        tile.updateConfig(
            15,
            List.of(101L, 202L),
            List.of(new AnnouncementEntry("mtr:arriving", 2)),
            List.of(new AnnouncementEntry("easyannouncement:safety", 5)),
            2.5F,
            96,
            "NONE",
            true,
            0, 60, -30, 20, 75, -10,
            "EXACT",
            true,
            45
        );

        PacketByteBuf buf = new PacketByteBuf(Unpooled.buffer());
        AnnounceSendToClient.writeConfigPayload(buf, tile);
        AnnounceSendToClient.ConfigPayload decoded = AnnounceSendToClient.readConfigPayload(buf);

        assertEquals(new BlockPos(10, 65, -20), decoded.pos);
        assertEquals(15, decoded.seconds);
        assertEquals(List.of(101L, 202L), decoded.selectedPlatforms);
        assertEquals(List.of(new AnnouncementEntry("mtr:arriving", 2)), decoded.announcementEntries);
        assertEquals(List.of(new AnnouncementEntry("easyannouncement:safety", 5)), decoded.repeatEntries);
        assertEquals(2.5F, decoded.volume, 0.0001F);
        assertEquals(96, decoded.range);
        assertEquals("NONE", decoded.attenuationType);
        assertTrue(decoded.boundingBoxEnabled);
        assertEquals(0, decoded.startX);
        assertEquals(60, decoded.startY);
        assertEquals(-30, decoded.startZ);
        assertEquals(20, decoded.endX);
        assertEquals(75, decoded.endY);
        assertEquals(-10, decoded.endZ);
        assertEquals("EXACT", decoded.triggerMode);
        assertTrue(decoded.excludePlayersAbove);
        assertEquals(45, decoded.repeatIntervalSeconds);
        assertEquals(0, buf.readableBytes());
    }

    @Test
    void testConfigPayloadSanitizesMalformedAndOutOfRangeValues() {
        // Out-of-range values
        PacketByteBuf buf = new PacketByteBuf(Unpooled.buffer());
        AnnounceSendToClient.writeConfigPayload(
            buf, new BlockPos(1, 2, 3), 5, List.of(1L),
            List.of(), List.of(),
            Float.NaN, -50, "INVALID_ATTEN", false,
            0, 0, 0, 0, 0, 0,
            "", false, -10
        );
        AnnounceSendToClient.ConfigPayload decoded = AnnounceSendToClient.readConfigPayload(buf);
        assertEquals(2.0F, decoded.volume, 0.0001F);
        assertEquals(64, decoded.range);
        assertEquals("LINEAR", decoded.attenuationType);
        assertEquals("EXACT", decoded.triggerMode);
        assertEquals(60, decoded.repeatIntervalSeconds);

        // Oversized entryCount (DoS / corrupted packet like old PlatformSelectionScreen bug)
        PacketByteBuf badBuf = new PacketByteBuf(Unpooled.buffer());
        badBuf.writeBlockPos(new BlockPos(5, 6, 7));
        badBuf.writeInt(10);
        badBuf.writeLongArray(new long[]{42L});
        badBuf.writeInt(1_073_741_824); // float 2.0f bits misinterpreted as count
        AnnounceSendToClient.ConfigPayload badDecoded = AnnounceSendToClient.readConfigPayload(badBuf);
        assertEquals(new BlockPos(5, 6, 7), badDecoded.pos);
        assertEquals(List.of(42L), badDecoded.selectedPlatforms);
        assertTrue(badDecoded.announcementEntries.isEmpty());
        assertEquals(2.0F, badDecoded.volume, 0.0001F);
        assertEquals(64, badDecoded.range);
        assertEquals(60, badDecoded.repeatIntervalSeconds);
    }

    @Test
    void testAnnounceStartPayloadV2AndV1BackwardCompatibility() {
        // Format v2 round-trip
        PacketByteBuf v2 = new PacketByteBuf(Unpooled.buffer());
        BlockPos pos = new BlockPos(1, 2, 3);
        AnnounceSendToClient.writeAnnounceStartPayload(
            v2, List.of(77L), pos,
            List.of(new AnnouncementEntry("mtr:next_train", 1)),
            "central", "express", "09", "30",
            77L, 88L, 4, true, 9999L
        );
        AnnounceSendToClient.AnnounceStartPayload d2 = AnnounceSendToClient.readAnnounceStartPayload(v2);
        assertEquals(pos, d2.pos);
        assertEquals(List.of(77L), d2.selectedPlatforms);
        assertTrue(d2.isRepeat);
        assertEquals(1, d2.announcementEntries.size());
        assertEquals("mtr:next_train", d2.announcementEntries.get(0).getJsonName());
        assertEquals("central", d2.destination);
        assertEquals("express", d2.routeType);
        assertEquals("09", d2.hh);
        assertEquals("30", d2.mm);
        assertEquals(77L, d2.chosenPlatformId);
        assertEquals(88L, d2.chosenRouteId);
        assertEquals(4, d2.chosenCurrentStationIndex);
        assertEquals(9999L, d2.playbackId);
        assertEquals(0, v2.readableBytes());

        // Format v1 (no playbackId)
        PacketByteBuf v1 = new PacketByteBuf(Unpooled.buffer());
        v1.writeBlockPos(pos);
        v1.writeLongArray(new long[]{77L});
        v1.writeByte(1);
        v1.writeBoolean(false);
        v1.writeInt(1);
        v1.writeString("mtr:arriving");
        v1.writeInt(0);
        v1.writeString("admiralty");
        v1.writeString("normal");
        v1.writeString("12");
        v1.writeString("00");
        v1.writeLong(77L);
        v1.writeLong(88L);
        v1.writeInt(2);
        AnnounceSendToClient.AnnounceStartPayload d1 = AnnounceSendToClient.readAnnounceStartPayload(v1);
        assertFalse(d1.isRepeat);
        assertEquals("admiralty", d1.destination);
        assertEquals(0L, d1.playbackId);
    }

    // ========================================================================
    // 4. NBT Copy-Block & Self-Healing Persistence
    // ========================================================================

    @Test
    void testCopyBlockNbtSamePosSameStationVerticalAndCrossStation() {
        AnnounceTile source = AnnounceTile.createForTest(new BlockPos(100, 64, 100));
        source.updateConfig(
            12,
            List.of(501L, 502L),
            new ArrayList<>(), // Intentionally empty trigger entries (Repeat-only mode)
            List.of(new AnnouncementEntry("easyannouncement:repeat_msg", 0)),
            1.8F, 80, "LINEAR", true,
            90, 60, 90, 110, 70, 110,
            "EXACT", false, 30
        );

        NbtCompound nbt = new NbtCompound();
        source.writeNbt(nbt);

        // 1. Same position reload: preserves empty trigger entries & exact box
        AnnounceTile samePos = AnnounceTile.createForTest(new BlockPos(100, 64, 100));
        samePos.readNbt(nbt);
        assertTrue(samePos.getAnnouncementEntries().isEmpty());
        assertEquals(1, samePos.getRepeatEntries().size());
        assertEquals(List.of(501L, 502L), samePos.getSelectedPlatformIds());
        assertEquals(90, samePos.getStartX());
        assertEquals(110, samePos.getEndX());

        // 2. Same station exact boundary (dx = 64, dz = 0 -> 64^2 == 4096): keeps platforms & shifts box
        AnnounceTile boundarySameStation = AnnounceTile.createForTest(new BlockPos(164, 66, 100));
        boundarySameStation.readNbt(nbt);
        assertEquals(List.of(501L, 502L), boundarySameStation.getSelectedPlatformIds());
        assertEquals(154, boundarySameStation.getStartX());
        assertEquals(62, boundarySameStation.getStartY());
        assertEquals(174, boundarySameStation.getEndX());

        // 3. Vertical-only copy (+30 Y): keeps platforms & shifts Y
        AnnounceTile verticalCopy = AnnounceTile.createForTest(new BlockPos(100, 94, 100));
        verticalCopy.readNbt(nbt);
        assertEquals(List.of(501L, 502L), verticalCopy.getSelectedPlatformIds());
        assertEquals(90, verticalCopy.getStartY());
        assertEquals(100, verticalCopy.getEndY());

        // 4. Cross-station (dx = 65, dz = 0 -> 4225 > 4096): clears platforms & shifts box
        AnnounceTile crossStation = AnnounceTile.createForTest(new BlockPos(165, 64, 100));
        crossStation.readNbt(nbt);
        assertTrue(crossStation.getSelectedPlatformIds().isEmpty());
        assertEquals(155, crossStation.getStartX());
        assertEquals(175, crossStation.getEndX());
    }

    @Test
    void testReadNbtSelfHealsCorruptedValuesAndMigratesLegacyFormat() {
        // Corrupted NBT from old buggy packet
        NbtCompound corrupted = new NbtCompound();
        corrupted.putLongArray("PlatformId", new long[]{99L});
        corrupted.putString("SelectedJson", "legacy_bell");
        corrupted.putFloat("SoundVolume", 0.0F);
        corrupted.putInt("SoundRange", 0);
        corrupted.putString("AttenuationType", "CORRUPT");
        corrupted.putString("TriggerMode", "");
        corrupted.putInt("RepeatIntervalSeconds", -5);

        AnnounceTile tile = AnnounceTile.createForTest(new BlockPos(0, 64, 0));
        tile.readNbt(corrupted);
        assertEquals(2.0F, tile.getSoundVolume(), 0.0001F);
        assertEquals(64, tile.getSoundRange());
        assertEquals("LINEAR", tile.getAttenuationType());
        assertEquals("EXACT", tile.getTriggerMode());
        assertEquals(60, tile.getRepeatIntervalSeconds());
        assertEquals(1, tile.getAnnouncementEntries().size());
        assertEquals("legacy_bell", tile.getAnnouncementEntries().get(0).getJsonName());

        // Very old legacy NBT with platforms but neither AnnouncementEntries nor SelectedJson
        NbtCompound veryOld = new NbtCompound();
        veryOld.putLongArray("PlatformId", new long[]{77L});
        AnnounceTile oldTile = AnnounceTile.createForTest(new BlockPos(1, 64, 1));
        oldTile.readNbt(veryOld);
        assertEquals(1, oldTile.getAnnouncementEntries().size());
        assertEquals("station_bell", oldTile.getAnnouncementEntries().get(0).getJsonName());
    }

    // ========================================================================
    // 5. MTR Bilingual Parsing, Formatting & JSON Sequence Loader
    // ========================================================================

    @Test
    void testMtrBilingualAndDoublePipeExtraction() {
        assertEquals("central", AnnounceTile.extractAfterLastPipe("中環|Central||Platform 1"));
        assertEquals("line 1", AnnounceTile.extractAfterLastPipe("1號綫|Line 1||Northbound"));
        assertEquals("kwun tong line", AnnounceTile.extractAfterLastPipe("KTL觀塘綫|Kwun Tong Line"));
        assertEquals("central", AnnounceTile.extractAfterLastPipe("Central|"));
        assertEquals("610p", AnnounceTile.extractAfterLastPipe("610P"));
        assertEquals("", AnnounceTile.extractAfterLastPipe(""));
        assertEquals("", AnnounceTile.extractAfterLastPipe(null));

        assertEquals("line1", AnnounceReceiveFromServer.cleanRouteText(
            AnnounceReceiveFromServer.extractEnglishPart("1號綫|Line 1||Northbound")
        ));
        assertEquals("kwuntongline", AnnounceReceiveFromServer.cleanRouteText(
            AnnounceReceiveFromServer.extractEnglishPart("KTL觀塘綫|Kwun Tong Line||Up")
        ));
    }

    @Test
    void testFormatSoundPathAndSanitizeIdentifier() {
        String formatted = AnnounceReceiveFromServer.formatSoundPath(
            "mtr:announce/($track)_($boundfor)_($routetype)_($route)_($hh)_($mm)_($currentstation)_($nextstation)",
            "1",
            "St. John",
            "Express Line",
            "1號綫|Island Line||Eastbound",
            "08",
            "45",
            "Admiralty",
            "Wan Chai"
        );
        assertEquals("mtr:announce/1_stjohn_expressline_islandline_08_45_admiralty_wanchai", formatted);

        String airportDest = AnnounceReceiveFromServer.formatSoundPath(
            "mtr:dest/($boundfor)", "1", "Airport (AsiaWorld-Expo)", "", "", "00", "00", "", ""
        );
        assertEquals("mtr:dest/airportasiaworld-expo", airportDest);

        assertEquals("my_pack:custom/sound1", AnnounceReceiveFromServer.sanitizeSoundIdentifier("My_Pack:Custom/Sound 1!"));
        assertEquals("", AnnounceReceiveFromServer.sanitizeSoundIdentifier(":onlypath"));
        assertEquals("", AnnounceReceiveFromServer.sanitizeSoundIdentifier("onlyns:"));
    }

    @Test
    void testParseAnnouncementJsonDefaultAndFallback() throws Exception {
        // 1. Parse actual bundled sounds/default.json
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("assets/easyannouncement/sounds/default.json")) {
            assertNotNull(is, "default.json must exist on classpath");
            List<AnnounceReceiveFromServer.SoundStep> steps = AnnounceReceiveFromServer.parseAnnouncementJson(
                new InputStreamReader(is, StandardCharsets.UTF_8), "easyannouncement"
            );
            assertEquals(2, steps.size());
            assertEquals("easyannouncement:mamonaku", steps.get(0).rawSoundPath);
            assertEquals(1.0, steps.get(0).duration, 0.001);
            assertEquals("easyannouncement:mairimasu", steps.get(1).rawSoundPath);
            assertEquals(0.0, steps.get(1).duration, 0.001);
        }

        // 2. Custom namespace, soundId fallback, whitespace trimming, and malformed entry skipping
        String customJson = "{\n"
            + "  \"sounds\": [\n"
            + "    {\"soundPath\": \" chime \", \"duration\": 1.5},\n"
            + "    {\"soundId\": \"mtr:bound_($boundfor)\", \"duration\": 2.0},\n"
            + "    {\"soundPath\": \"   \"},\n"
            + "    {\"other\": 123}\n"
            + "  ]\n"
            + "}";
        List<AnnounceReceiveFromServer.SoundStep> custom = AnnounceReceiveFromServer.parseAnnouncementJson(
            new StringReader(customJson), "hk_mtr"
        );
        assertEquals(2, custom.size());
        assertEquals("hk_mtr:chime", custom.get(0).rawSoundPath);
        assertEquals("mtr:bound_($boundfor)", custom.get(1).rawSoundPath);
    }

    // ========================================================================
    // 6. Server Playback Lifecycle & Multi-Threaded Client Concurrency
    // ========================================================================

    @Test
    void testAnnounceTileOnAnnouncementFinishedPlaybackIdGuard() {
        AnnounceTile tile = AnnounceTile.createForTest(new BlockPos(10, 64, 10));
        tile.setRepeatIntervalSeconds(25);
        long now = System.currentTimeMillis();
        long id1 = tile.startSimulatedTriggerForTest(List.of(new AnnouncementEntry("mtr:a", 0)), now);

        assertTrue(tile.isTriggerPlaying());
        assertEquals(id1, tile.getActivePlaybackId());

        // Stale playbackId must be ignored
        tile.onAnnouncementFinished(id1 + 99);
        assertTrue(tile.isTriggerPlaying());

        // Matching playbackId clears playing flag and schedules nextRepeatTime
        tile.onAnnouncementFinished(id1);
        assertFalse(tile.isTriggerPlaying());
        assertFalse(tile.isRepeatPlaying());
        assertTrue(tile.getNextRepeatTime() >= now + 24_000L);
    }

    @Test
    void testPlaybackControllerSequentialTriggerQueueingNoOverlap() throws Exception {
        BlockPos pos = new BlockPos(500, 64, 500);
        AnnounceReceiveFromServer.stopForTest(pos);
        try {
            AtomicInteger concurrent = new AtomicInteger(0);
            AtomicInteger maxConcurrent = new AtomicInteger(0);
            List<String> events = new CopyOnWriteArrayList<>();
            List<Long> finishedIds = new CopyOnWriteArrayList<>();
            CountDownLatch done = new CountDownLatch(2);

            AnnounceReceiveFromServer.TestEntryPlayer player = (entry, ctx, cancelled) -> {
                int c = concurrent.incrementAndGet();
                maxConcurrent.accumulateAndGet(c, Math::max);
                events.add("start:" + entry.getJsonName());
                try {
                    Thread.sleep(60L);
                } finally {
                    events.add("end:" + entry.getJsonName());
                    concurrent.decrementAndGet();
                }
            };
            AnnounceReceiveFromServer.TestFinishListener listener = (p, id) -> {
                finishedIds.add(id);
                done.countDown();
            };

            AnnouncementContext ctx = new AnnouncementContext(List.of(1L), "central", "", "08", "00", 1L, 2L, 0);
            AnnounceReceiveFromServer.enqueueForTest(pos, List.of(new AnnouncementEntry("first", 0)), ctx, false, 101L, player, listener);
            AnnounceReceiveFromServer.enqueueForTest(pos, List.of(new AnnouncementEntry("second", 0)), ctx, false, 102L, player, listener);

            assertTrue(done.await(3, TimeUnit.SECONDS), "Both queued triggers should complete");
            assertEquals(1, maxConcurrent.get(), "Triggers on same block must NEVER overlap");
            assertEquals(List.of("start:first", "end:first", "start:second", "end:second"), events);
            assertEquals(List.of(101L, 102L), finishedIds);
        } finally {
            AnnounceReceiveFromServer.stopForTest(pos);
        }
    }

    @Test
    void testPlaybackControllerTriggerPreemptsRepeat() throws Exception {
        BlockPos pos = new BlockPos(501, 64, 501);
        AnnounceReceiveFromServer.stopForTest(pos);
        try {
            CountDownLatch repeatStarted = new CountDownLatch(1);
            CountDownLatch triggerFinished = new CountDownLatch(1);
            List<Long> finishedIds = new CopyOnWriteArrayList<>();

            AnnounceReceiveFromServer.TestEntryPlayer player = (entry, ctx, cancelled) -> {
                if ("repeat_clip".equals(entry.getJsonName())) {
                    repeatStarted.countDown();
                    Thread.sleep(5_000L); // Should be interrupted almost immediately
                } else {
                    Thread.sleep(40L);
                }
            };
            AnnounceReceiveFromServer.TestFinishListener listener = (p, id) -> {
                finishedIds.add(id);
                if (id == 202L) triggerFinished.countDown();
            };

            AnnouncementContext ctx = new AnnouncementContext(List.of(1L), "central", "", "08", "00", 1L, 2L, 0);
            AnnounceReceiveFromServer.enqueueForTest(pos, List.of(new AnnouncementEntry("repeat_clip", 0)), ctx, true, 201L, player, listener);
            assertTrue(repeatStarted.await(2, TimeUnit.SECONDS));

            // Train trigger arrives -> must interrupt repeat and run immediately
            AnnounceReceiveFromServer.enqueueForTest(pos, List.of(new AnnouncementEntry("train_clip", 0)), ctx, false, 202L, player, listener);
            assertTrue(triggerFinished.await(2, TimeUnit.SECONDS), "Train trigger must preempt repeat promptly");
            assertEquals(List.of(202L), finishedIds, "Interrupted repeat must NOT fire finish callback");
        } finally {
            AnnounceReceiveFromServer.stopForTest(pos);
        }
    }

    @Test
    void testPlaybackControllerStopCancelsActiveAndQueued() throws Exception {
        BlockPos pos = new BlockPos(502, 64, 502);
        AnnounceReceiveFromServer.stopForTest(pos);
        try {
            CountDownLatch started = new CountDownLatch(1);
            List<Long> finishedIds = new CopyOnWriteArrayList<>();

            AnnounceReceiveFromServer.TestEntryPlayer player = (entry, ctx, cancelled) -> {
                started.countDown();
                Thread.sleep(5_000L);
            };
            AnnounceReceiveFromServer.TestFinishListener listener = (p, id) -> finishedIds.add(id);

            AnnouncementContext ctx = new AnnouncementContext(List.of(1L), "central", "", "08", "00", 1L, 2L, 0);
            AnnounceReceiveFromServer.enqueueForTest(pos, List.of(new AnnouncementEntry("active", 0)), ctx, false, 301L, player, listener);
            AnnounceReceiveFromServer.enqueueForTest(pos, List.of(new AnnouncementEntry("queued", 0)), ctx, false, 302L, player, listener);
            assertTrue(started.await(2, TimeUnit.SECONDS));

            AnnounceReceiveFromServer.stopForTest(pos);
            Thread.sleep(100L);
            assertTrue(finishedIds.isEmpty(), "Stopped/removed block must not fire finish callbacks");
        } finally {
            AnnounceReceiveFromServer.stopForTest(pos);
        }
    }

    // ========================================================================
    // 7. GUI Clipboard Parsing, SavedData Concurrency & Resource Integrity
    // ========================================================================

    @Test
    void testMainScreenParseAllPositionsFormats() {
        assertArrayEquals(new int[]{1, 2, 3, 4, 5, 6}, MainScreen.parseAllPositions("1 2 3 4 5 6"));
        assertArrayEquals(new int[]{-10, 64, -20, 30, 80, 40}, MainScreen.parseAllPositions("-10, 64, -20, 30, 80, 40"));
        assertArrayEquals(new int[]{10, 20, 30, -40, -50, -60}, MainScreen.parseAllPositions("10,20,30 -40,-50,-60"));
        assertArrayEquals(new int[]{5, 64, -8, 5, 64, -8}, MainScreen.parseAllPositions("5, 64, -8"));
        assertNull(MainScreen.parseAllPositions(""));
        assertNull(MainScreen.parseAllPositions("1 2"));
        assertNull(MainScreen.parseAllPositions("a b c d e f"));
    }

    @Test
    void testSavedDataConcurrentAccessAndNbtRoundTrip() throws Exception {
        AnnounceTilePositionsSavedData data = new AnnounceTilePositionsSavedData();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch latch = new CountDownLatch(4);
        for (int t = 0; t < 4; t++) {
            final int base = t * 50;
            pool.submit(() -> {
                try {
                    for (int i = 0; i < 50; i++) {
                        BlockPos p = new BlockPos(base + i, 64, i);
                        data.addPosition(p);
                        data.getPositions();
                    }
                } finally {
                    latch.countDown();
                }
            });
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        pool.shutdownNow();
        assertEquals(200, data.getPositions().size());

        NbtCompound nbt = new NbtCompound();
        data.writeNbt(nbt);
        AnnounceTilePositionsSavedData restored = AnnounceTilePositionsSavedData.fromNbt(nbt);
        assertEquals(200, restored.getPositions().size());
        assertTrue(restored.getPositions().contains(new BlockPos(0, 64, 0)));
        assertTrue(restored.getPositions().contains(new BlockPos(199, 64, 49)));
    }

    @Test
    void testResourcesAndAllLocaleFilesIntegrityAndKeyParity() throws Exception {
        // Verify core JSON assets parse cleanly
        for (String res : List.of(
            "fabric.mod.json",
            "assets/easyannouncement/sounds.json",
            "assets/easyannouncement/sounds/default.json",
            "data/easyannouncement/loot_tables/blocks/announce_block.json"
        )) {
            try (InputStream is = getClass().getClassLoader().getResourceAsStream(res)) {
                assertNotNull(is, "Missing resource: " + res);
                JsonObject obj = JsonParser.parseReader(new InputStreamReader(is, StandardCharsets.UTF_8)).getAsJsonObject();
                assertNotNull(obj);
            }
        }

        // Verify all 5 language files have zero duplicate keys and identical key sets
        List<String> locales = List.of("en_us", "zh_hk", "zh_tw", "zh_cn", "ja_jp");
        Set<String> baselineKeys = null;
        for (String locale : locales) {
            Path path = Path.of("src/main/resources/assets/easyannouncement/lang/" + locale + ".json");
            assertTrue(Files.exists(path), "Missing locale file: " + path);
            String content = Files.readString(path, StandardCharsets.UTF_8);
            Set<String> keys = new HashSet<>();
            try (JsonReader reader = new JsonReader(new StringReader(content))) {
                reader.beginObject();
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    assertTrue(keys.add(key), "Duplicate translation key '" + key + "' in " + locale + ".json");
                    assertEquals(JsonToken.STRING, reader.peek(), "Non-string value for '" + key + "' in " + locale + ".json");
                    assertFalse(reader.nextString().isEmpty(), "Empty translation value for '" + key + "' in " + locale + ".json");
                }
                reader.endObject();
            }
            if (baselineKeys == null) {
                baselineKeys = keys;
            } else {
                Set<String> missing = new HashSet<>(baselineKeys);
                missing.removeAll(keys);
                Set<String> extra = new HashSet<>(keys);
                extra.removeAll(baselineKeys);
                assertTrue(missing.isEmpty(), locale + ".json missing keys: " + missing);
                assertTrue(extra.isEmpty(), locale + ".json extra keys: " + extra);
            }
        }
    }
}
