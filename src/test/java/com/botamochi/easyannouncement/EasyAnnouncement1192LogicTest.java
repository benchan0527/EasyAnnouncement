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

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class EasyAnnouncement1192LogicTest {

    @Test
    void testTriggerWindowAndCatchup() {
        // Positive threshold (10s before arrival): [6000ms .. 10000ms]
        assertFalse(AnnounceTile.shouldTriggerTrain(10_500L, 10));
        assertTrue(AnnounceTile.shouldTriggerTrain(10_000L, 10));
        assertTrue(AnnounceTile.shouldTriggerTrain(6_500L, 10));
        assertFalse(AnnounceTile.shouldTriggerTrain(5_500L, 10));

        // Zero threshold (at arrival): [-4000ms .. 500ms]
        assertFalse(AnnounceTile.shouldTriggerTrain(600L, 0));
        assertTrue(AnnounceTile.shouldTriggerTrain(400L, 0));
        assertTrue(AnnounceTile.shouldTriggerTrain(-3_500L, 0));
        assertFalse(AnnounceTile.shouldTriggerTrain(-4_500L, 0));

        // Negative threshold (-5s after arrival): [-9000ms .. -5000ms]
        assertFalse(AnnounceTile.shouldTriggerTrain(-4_500L, -5));
        assertTrue(AnnounceTile.shouldTriggerTrain(-5_000L, -5));
        assertTrue(AnnounceTile.shouldTriggerTrain(-8_500L, -5));
        assertFalse(AnnounceTile.shouldTriggerTrain(-9_500L, -5));
    }

    @Test
    void testTrainStopKey() {
        assertEquals("1001:2002:3", AnnounceTile.buildTrainStopKey(1001L, 2002L, 3));
        assertNotEquals(
            AnnounceTile.buildTrainStopKey(1001L, 2002L, 3),
            AnnounceTile.buildTrainStopKey(1001L, 2002L, 4)
        );
    }

    @Test
    void testFormatLocalHhMmUsesTimezone() {
        // 2025-01-01T00:05:00Z -> UTC 00:05, Asia/Hong_Kong 08:05
        long epochMs = Instant.parse("2025-01-01T00:05:00Z").toEpochMilli();
        assertArrayEquals(new String[]{"00", "05"}, AnnounceTile.formatLocalHhMm(epochMs, ZoneId.of("UTC")));
        assertArrayEquals(new String[]{"08", "05"}, AnnounceTile.formatLocalHhMm(epochMs, ZoneId.of("Asia/Hong_Kong")));
        assertArrayEquals(new String[]{"00", "00"}, AnnounceTile.formatLocalHhMm(0L, ZoneId.of("UTC")));
    }

    @Test
    void testConfiguredRangeAndBoundingBox() {
        BlockPos blockPos = new BlockPos(100, 64, 200);

        // Within soundRange=32 and inside reversed bounding box (110..90, 60..70, 210..190)
        // Note inclusive block max + 1.0 -> x in [90.0, 111.0]
        assertTrue(AnnounceTile.isPointInConfiguredRange(
            110.9, 64.0, 200.5, 64, blockPos, 32, false, true,
            110, 70, 210, 90, 60, 190
        ));

        // Outside bounding box
        assertFalse(AnnounceTile.isPointInConfiguredRange(
            112.0, 64.0, 200.5, 64, blockPos, 32, false, true,
            90, 60, 190, 110, 70, 210
        ));

        // Outside soundRange even if inside box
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

        assertEquals(new BlockPos(10, 65, -20), buf.readBlockPos());
        assertEquals(15, buf.readInt());
        assertArrayEquals(new long[]{101L, 202L}, buf.readLongArray());

        assertEquals(1, buf.readInt());
        assertEquals("mtr:arriving", buf.readString());
        assertEquals(2, buf.readInt());

        assertEquals(1, buf.readInt());
        assertEquals("easyannouncement:safety", buf.readString());
        assertEquals(5, buf.readInt());

        assertEquals(2.5F, buf.readFloat(), 0.0001F);
        assertEquals(96, buf.readInt());
        assertEquals("NONE", buf.readString());
        assertTrue(buf.readBoolean());
        assertEquals(0, buf.readInt());
        assertEquals(60, buf.readInt());
        assertEquals(-30, buf.readInt());
        assertEquals(20, buf.readInt());
        assertEquals(75, buf.readInt());
        assertEquals(-10, buf.readInt());
        assertEquals("EXACT", buf.readString());
        assertTrue(buf.readBoolean());
        assertEquals(45, buf.readInt());
        assertEquals(0, buf.readableBytes());
    }

    @Test
    void testAnnounceStartPayloadV2RoundTrip() {
        PacketByteBuf buf = new PacketByteBuf(Unpooled.buffer());
        BlockPos pos = new BlockPos(1, 2, 3);
        AnnounceSendToClient.writeAnnounceStartPayload(
            buf,
            List.of(77L),
            pos,
            List.of(new AnnouncementEntry("mtr:next_train", 1)),
            "central",
            "express",
            "09",
            "30",
            77L,
            88L,
            4,
            true,
            9999L
        );

        assertEquals(pos, buf.readBlockPos());
        assertArrayEquals(new long[]{77L}, buf.readLongArray());
        assertEquals(2, buf.readByte());
        assertTrue(buf.readBoolean());
        assertEquals(1, buf.readInt());
        assertEquals("mtr:next_train", buf.readString());
        assertEquals(1, buf.readInt());
        assertEquals("central", buf.readString());
        assertEquals("express", buf.readString());
        assertEquals("09", buf.readString());
        assertEquals("30", buf.readString());
        assertEquals(77L, buf.readLong());
        assertEquals(88L, buf.readLong());
        assertEquals(4, buf.readInt());
        assertEquals(9999L, buf.readLong());
        assertEquals(0, buf.readableBytes());
    }

    @Test
    void testCopyBlockNbtSamePosSameStationAndCrossStation() {
        AnnounceTile source = AnnounceTile.createForTest(new BlockPos(100, 64, 100));
        source.updateConfig(
            12,
            List.of(501L, 502L),
            new ArrayList<>(), // Intentionally empty trigger entries (Repeat-only mode)
            List.of(new AnnouncementEntry("easyannouncement:repeat_msg", 0)),
            1.8F,
            80,
            "LINEAR",
            true,
            90, 60, 90, 110, 70, 110,
            "EXACT",
            false,
            30
        );

        NbtCompound nbt = new NbtCompound();
        source.writeNbt(nbt);

        // 1. Reload at same position: preserves empty trigger entries, platforms, and exact box
        AnnounceTile samePos = AnnounceTile.createForTest(new BlockPos(100, 64, 100));
        samePos.readNbt(nbt);
        assertTrue(samePos.getAnnouncementEntries().isEmpty());
        assertEquals(1, samePos.getRepeatEntries().size());
        assertEquals(List.of(501L, 502L), samePos.getSelectedPlatformIds());
        assertEquals(90, samePos.getStartX());
        assertEquals(110, samePos.getEndX());

        // 2. Copy within same station (<=64 blocks, +10, +2, -5): keeps platforms & shifts bounding box
        AnnounceTile sameStation = AnnounceTile.createForTest(new BlockPos(110, 66, 95));
        sameStation.readNbt(nbt);
        assertEquals(List.of(501L, 502L), sameStation.getSelectedPlatformIds());
        assertEquals(100, sameStation.getStartX());
        assertEquals(62, sameStation.getStartY());
        assertEquals(85, sameStation.getStartZ());
        assertEquals(120, sameStation.getEndX());
        assertEquals(72, sameStation.getEndY());
        assertEquals(105, sameStation.getEndZ());
        assertTrue(sameStation.getAnnouncementEntries().isEmpty());

        // 3. Copy across stations (>64 blocks, +200, 0, 0): clears platforms & shifts bounding box
        AnnounceTile crossStation = AnnounceTile.createForTest(new BlockPos(300, 64, 100));
        crossStation.readNbt(nbt);
        assertTrue(crossStation.getSelectedPlatformIds().isEmpty());
        assertEquals(290, crossStation.getStartX());
        assertEquals(310, crossStation.getEndX());
    }

    @Test
    void testFormatSoundPathAndSanitizeIdentifier() {
        String formatted = AnnounceReceiveFromServer.formatSoundPath(
            "mtr:announce/($track)_($boundfor)_($routetype)_($route)_($hh)_($mm)_($currentstation)_($nextstation)",
            "1",
            "Central",
            "Express Line",
            "Island Line",
            "08",
            "45",
            "Admiralty",
            "Wan Chai"
        );
        assertEquals("mtr:announce/1_central_expressline_islandline_08_45_admiralty_wanchai", formatted);

        assertEquals("my_pack:custom/sound1", AnnounceReceiveFromServer.sanitizeSoundIdentifier("My_Pack:Custom/Sound 1!"));
        assertEquals("", AnnounceReceiveFromServer.sanitizeSoundIdentifier(":onlypath"));
    }
}
