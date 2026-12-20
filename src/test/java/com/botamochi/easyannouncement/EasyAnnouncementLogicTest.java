package com.botamochi.easyannouncement;

import com.botamochi.easyannouncement.client.AnnounceReceiveFromServer;
import com.botamochi.easyannouncement.data.AnnouncementEntry;
import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import io.netty.buffer.Unpooled;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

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

        // World coordinates from /ea1 and /ea2 (reversed start > end to test normalization)
        int startX = 1510, startY = 75, startZ = -2290;
        int endX = 1490, endY = 68, endZ = -2310;

        // Player inside bounding box, including upper block face (1510.8 is inside block 1510 -> maxX + 1.0 = 1511.0)
        assertTrue(AnnounceTile.isPointInConfiguredRange(
            1510.8, 70.0, -2300.5, 70,
            blockPos, 64, false, true,
            startX, startY, startZ, endX, endY, endZ
        ));

        // Player outside bounding box even though within soundRange
        assertFalse(AnnounceTile.isPointInConfiguredRange(
            1515.0, 70.0, -2300.5, 70,
            blockPos, 64, false, true,
            startX, startY, startZ, endX, endY, endZ
        ));

        // Player outside soundRange even though inside bounding box
        assertFalse(AnnounceTile.isPointInConfiguredRange(
            1500.5, 70.0, -2300.5, 70,
            new BlockPos(1400, 70, -2300), 64, false, true,
            1300, 60, -2400, 1600, 80, -2200
        ));

        // Exclude players above block (playerBlockY > blockPos.getY())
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
    void testConfigPacketRoundTripPreservesSecondsAndUtf8() {
        PacketByteBuf buf = new PacketByteBuf(Unpooled.buffer());
        BlockPos pos = new BlockPos(123, 64, -456);
        List<Long> platforms = List.of(1000000000001L, 2000000000002L);
        List<AnnouncementEntry> triggers = List.of(
            new AnnouncementEntry("easyannouncement:cantonese_arrive", 0),
            new AnnouncementEntry("easyannouncement:english_arrive", 3)
        );
        List<AnnouncementEntry> repeats = List.of(
            new AnnouncementEntry("easyannouncement:safety_reminder", 0)
        );

        AnnounceSendToClient.writeConfigPayload(
            buf, pos, 25, platforms, triggers, repeats,
            1.8F, 96, "LINEAR", true,
            100, 60, -500, 150, 80, -400,
            "EXACT", true, 45, false
        );

        assertEquals(pos, buf.readBlockPos());
        assertEquals(25, buf.readInt());
        assertArrayEquals(new long[]{1000000000001L, 2000000000002L}, buf.readLongArray());

        assertEquals(2, buf.readInt());
        assertEquals("easyannouncement:cantonese_arrive", AnnounceSendToClient.readString(buf));
        assertEquals(0, buf.readInt());
        assertEquals("easyannouncement:english_arrive", AnnounceSendToClient.readString(buf));
        assertEquals(3, buf.readInt());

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
        assertEquals(45, buf.readInt());
        assertFalse(buf.readBoolean());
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
            "羅湖|Lo Wu", "LR507", "09", "30",
            555555555555L, 999999999999L, 4,
            true, "Platform 2", "東鐵綫|East Rail Line", "507", 77L
        );

        assertEquals(pos, buf.readBlockPos());
        assertArrayEquals(new long[]{555555555555L}, buf.readLongArray());
        assertEquals(3, buf.readByte() & 0xFF);
        assertTrue(buf.readBoolean()); // isRepeat
        assertEquals(1, buf.readInt());
        assertEquals("mtr:arriving", AnnounceSendToClient.readString(buf));
        assertEquals(0, buf.readInt());
        assertEquals("羅湖|Lo Wu", AnnounceSendToClient.readString(buf));
        assertEquals("LR507", AnnounceSendToClient.readString(buf));
        assertEquals("09", AnnounceSendToClient.readString(buf));
        assertEquals("30", AnnounceSendToClient.readString(buf));
        assertEquals(555555555555L, buf.readLong());
        assertEquals(999999999999L, buf.readLong());
        assertEquals(4, buf.readInt());
        assertEquals("Platform 2", AnnounceSendToClient.readString(buf));
        assertEquals("東鐵綫|East Rail Line", AnnounceSendToClient.readString(buf));
        assertEquals("507", AnnounceSendToClient.readString(buf));
        assertEquals(77L, buf.readLong());
        assertEquals(0, buf.readableBytes());
        buf.release();
    }

    @Test
    void testNbtRoundTripAndCopyBlockSameStationVsCrossStation() {
        // Build source NBT at (100, 64, 200)
        NbtCompound nbt = new NbtCompound();
        nbt.putLongArray("PlatformId", new long[]{1111111111L, 2222222222L});
        nbt.putInt("TimeBeforeAnnounce", 15);
        nbt.put("AnnouncementEntries", new net.minecraft.nbt.NbtList()); // Deliberately empty (repeat-only block)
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

        // 1. Normal reload at same pos: everything unchanged, empty AnnouncementEntries NOT overwritten with station_bell
        AnnounceTile samePosTile = AnnounceTile.createForTest(new BlockPos(100, 64, 200));
        samePosTile.readNbt(nbt);
        assertEquals(15, samePosTile.getSeconds());
        assertEquals(List.of(1111111111L, 2222222222L), samePosTile.getSelectedPlatformIds());
        assertTrue(samePosTile.getAnnouncementEntries().isEmpty());
        assertEquals(90, samePosTile.getStartX());

        // 2. Copy within same station (+20 X, +0 Y, -10 Z): keeps platforms AND shifts bounding box!
        AnnounceTile sameStationCopy = AnnounceTile.createForTest(new BlockPos(120, 64, 190));
        sameStationCopy.readNbt(nbt);
        assertEquals(List.of(1111111111L, 2222222222L), sameStationCopy.getSelectedPlatformIds());
        assertEquals(110, sameStationCopy.getStartX());
        assertEquals(180, sameStationCopy.getStartZ());
        assertEquals(130, sameStationCopy.getEndX());
        assertEquals(200, sameStationCopy.getEndZ());

        // 3. Copy to a DIFFERENT station (+500 X): clears old station platforms for auto-detect AND shifts bounding box!
        AnnounceTile crossStationCopy = AnnounceTile.createForTest(new BlockPos(600, 64, 200));
        crossStationCopy.readNbt(nbt);
        assertTrue(crossStationCopy.getSelectedPlatformIds().isEmpty());
        assertEquals(590, crossStationCopy.getStartX());
        assertEquals(610, crossStationCopy.getEndX());
    }

    @Test
    void testVariableFormattingAndIdentifierSanitization() {
        // Multi-platform track number uses chosenPlatformId (Platform 2), NOT platformIds.get(0)
        List<Long> selected = List.of(101L, 202L);
        assertEquals("2", AnnounceReceiveFromServer.getTrackNumber(selected, 202L, "Platform 2"));
        assertEquals("2", AnnounceReceiveFromServer.getTrackNumber(selected, 202L, ""));

        // Pipe-format extraction & Identifier sanitization
        String path = AnnounceReceiveFromServer.formatSoundPath(
            "cnr:announce/($route)_to_($boundfor)_p($track)_($routetype)_($hh)($mm)_($currentstation)_($nextstation)",
            "2",
            "Platform 2",
            "羅湖|Lo Wu",
            "LR 507",
            "東鐵綫|East Rail Line|Express",
            "09",
            "30",
            "admiralty",
            "exhibitioncentre"
        );
        assertEquals("cnr:announce/eastrailline_to_lowu_p2_lr507_0930_admiralty_exhibitioncentre", path);
        assertEquals("mtr:validpath/123-abc.ogg", AnnounceReceiveFromServer.sanitizeSoundIdentifier("MTR:Valid Path/123-ABC.ogg!?"));
    }
}
