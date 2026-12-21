package com.botamochi.easyannouncement.client;

import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import org.mtr.core.data.Platform;
import org.mtr.core.data.SimplifiedRoute;
import org.mtr.core.data.SimplifiedRoutePlatform;
import org.mtr.core.data.Station;
import org.mtr.mod.Init;
import org.mtr.mod.InitClient;
import org.mtr.mod.client.MinecraftClientData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class PlatformSelectionScreen extends Screen {
    private static final Logger LOGGER = LoggerFactory.getLogger("EasyAnnouncement");
    private final Screen parent;
    private final BlockPos blockPos;
    private final Set<Long> selectedPlatforms;
    private final boolean selectAllMode;

    private int scrollOffset = 0;
    private int maxScroll = 0;
    private static final int BUTTON_HEIGHT = 20;
    private static final int BUTTON_SPACING = 5;
    private static final int VISIBLE_BUTTONS = 5;
    private static final int BUTTON_WIDTH = 220;

    private boolean showNoNearbyMessage = false;
    private boolean hasNearbyPlatforms = false;
    private final List<MTRPlatformInfo> mtrPlatforms = new ArrayList<>();

    private static class MTRPlatformInfo {
        final long platformId;
        final String stationName;
        final String platformDisplayName;

        MTRPlatformInfo(long platformId, String stationName, String platformDisplayName) {
            this.platformId = platformId;
            this.stationName = stationName;
            this.platformDisplayName = platformDisplayName;
        }
    }

    public PlatformSelectionScreen(BlockPos blockPos, List<Long> selectedPlatforms) {
        this(null, blockPos, selectedPlatforms, false);
    }

    public PlatformSelectionScreen(BlockPos blockPos, List<Long> selectedPlatforms, boolean forceSelectAll) {
        this(null, blockPos, selectedPlatforms, forceSelectAll);
    }

    public PlatformSelectionScreen(Screen parent, BlockPos blockPos, List<Long> selectedPlatforms, boolean forceSelectAll) {
        super(Text.translatable("gui.easyannouncement.platform_selection"));
        this.parent = parent;
        this.blockPos = blockPos;
        this.selectedPlatforms = new HashSet<>(selectedPlatforms != null ? selectedPlatforms : List.of());
        this.selectAllMode = forceSelectAll;
    }

    @Override
    protected void init() {
        super.init();
        loadMTRPlatforms();

        if (selectAllMode && !mtrPlatforms.isEmpty() && selectedPlatforms.isEmpty()) {
            for (MTRPlatformInfo platform : mtrPlatforms) {
                selectedPlatforms.add(platform.platformId);
            }
        }

        updateButtons();
    }

    private void loadMTRPlatforms() {
        mtrPlatforms.clear();
        hasNearbyPlatforms = false;
        showNoNearbyMessage = false;

        try {
            Station station = findStationAtPosition();
            if (station != null) {
                hasNearbyPlatforms = true;
                String stationName = station.getName() != null ? station.getName() : "Unknown Station";
                Set<Long> addedIds = new HashSet<>();
                for (Platform p : station.savedRails) {
                    long pid = p.getId();
                    if (addedIds.add(pid)) {
                        String pName = (p.getName() != null && !p.getName().isEmpty())
                            ? p.getName()
                            : String.valueOf(Math.abs(pid % 100));
                        mtrPlatforms.add(new MTRPlatformInfo(pid, stationName, pName));
                    }
                }
            }

            // Fallback: search nearby platforms directly via InitClient.findClosePlatform
            if (mtrPlatforms.isEmpty()) {
                org.mtr.mapping.holder.BlockPos basePos = Init.newBlockPos(blockPos.getX(), blockPos.getY(), blockPos.getZ());
                Set<Long> addedIds = new HashSet<>();
                int[] yOffsets = {0, -1, -2, -3, -4, 1, 2};
                for (int dy : yOffsets) {
                    InitClient.findClosePlatform(basePos.up(dy), 20, p -> {
                        long pid = p.getId();
                        if (addedIds.add(pid)) {
                            String stName = (p.area != null && p.area.getName() != null) ? p.area.getName() : "Nearby";
                            String pName = (p.getName() != null && !p.getName().isEmpty())
                                ? p.getName()
                                : String.valueOf(Math.abs(pid % 100));
                            mtrPlatforms.add(new MTRPlatformInfo(pid, stName, pName));
                            hasNearbyPlatforms = true;
                        }
                    });
                }
            }

            if (mtrPlatforms.isEmpty()) {
                showNoNearbyMessage = true;
            } else {
                // Purge any hidden stale PlatformIds from other stations (e.g. copied blocks)
                Set<Long> visibleIds = new HashSet<>();
                for (MTRPlatformInfo info : mtrPlatforms) {
                    visibleIds.add(info.platformId);
                }
                selectedPlatforms.retainAll(visibleIds);
                mtrPlatforms.sort((a, b) -> comparePlatformNames(a.platformDisplayName, b.platformDisplayName));
            }
        } catch (Throwable t) {
            LOGGER.warn("[EasyAnnouncement] Failed to load MTR 4 platforms: {}", t.getMessage());
            showNoNearbyMessage = true;
        }
    }

    private Station findStationAtPosition() {
        org.mtr.mapping.holder.BlockPos basePos = Init.newBlockPos(blockPos.getX(), blockPos.getY(), blockPos.getZ());
        Station station = InitClient.findStation(basePos);
        if (station != null) return station;

        station = InitClient.findStation(basePos.down(4));
        if (station != null) return station;

        // Fallback: find closest platform and use platform.area (Station)
        final Station[] found = {null};
        int[] yOffsets = {0, -1, -2, -3, -4, 1, 2};
        for (int dy : yOffsets) {
            InitClient.findClosePlatform(basePos.up(dy), 16, platform -> {
                if (platform.area != null) {
                    found[0] = platform.area;
                }
            });
            if (found[0] != null) return found[0];
        }
        return null;
    }

    private void updateButtons() {
        this.clearChildren();

        int x = this.width / 2 - BUTTON_WIDTH / 2;
        int yStart = this.height / 4;
        int yOffset = BUTTON_HEIGHT + BUTTON_SPACING;

        int platformCount = mtrPlatforms.size();
        maxScroll = Math.max(0, platformCount - VISIBLE_BUTTONS);

        if (showNoNearbyMessage) {
            this.addDrawableChild(ButtonWidget.builder(Text.literal("No nearby platforms!"), button -> {})
                .dimensions(x, yStart - 25, BUTTON_WIDTH, BUTTON_HEIGHT).build());
        } else {
            String headerText = (hasNearbyPlatforms ? "Nearby Platforms: " : "All Platforms: ") + "(" + platformCount + ")";
            this.addDrawableChild(ButtonWidget.builder(Text.literal(headerText), button -> {})
                .dimensions(x, yStart - 25, BUTTON_WIDTH, BUTTON_HEIGHT).build());
        }

        for (int i = 0; i < VISIBLE_BUTTONS && i + scrollOffset < platformCount; i++) {
            MTRPlatformInfo platform = mtrPlatforms.get(i + scrollOffset);
            boolean isSelected = selectedPlatforms.contains(platform.platformId);
            String displayText = platform.stationName + " - Platform " + platform.platformDisplayName
                + (isSelected ? "  [Selected]" : "");

            this.addDrawableChild(ButtonWidget.builder(Text.literal(displayText), button -> {
                // Multi-platform toggle selection
                if (selectedPlatforms.contains(platform.platformId)) {
                    selectedPlatforms.remove(platform.platformId);
                } else {
                    selectedPlatforms.add(platform.platformId);
                }
                updateButtons();
            }).dimensions(x, yStart + i * yOffset, BUTTON_WIDTH, BUTTON_HEIGHT).build());
        }

        if (scrollOffset > 0) {
            this.addDrawableChild(ButtonWidget.builder(Text.literal("<"), button -> {
                scrollOffset = Math.max(0, scrollOffset - 1);
                updateButtons();
            }).dimensions(x - 30, yStart, 25, BUTTON_HEIGHT).build());
        }
        if (scrollOffset < maxScroll) {
            this.addDrawableChild(ButtonWidget.builder(Text.literal(">"), button -> {
                scrollOffset = Math.min(maxScroll, scrollOffset + 1);
                updateButtons();
            }).dimensions(x + BUTTON_WIDTH + 5, yStart, 25, BUTTON_HEIGHT).build());
        }

        int bottomY = yStart + (VISIBLE_BUTTONS + 1) * yOffset;
        int halfWidth = (BUTTON_WIDTH - 6) / 2;
        this.addDrawableChild(ButtonWidget.builder(Text.translatable("gui.easyannouncement.save"), button -> saveSelectionAndClose())
            .dimensions(x, bottomY, halfWidth, BUTTON_HEIGHT).build());
        this.addDrawableChild(ButtonWidget.builder(Text.translatable("gui.easyannouncement.cancel"), button -> close())
            .dimensions(x + halfWidth + 6, bottomY, halfWidth, BUTTON_HEIGHT).build());
    }

    private void saveSelectionAndClose() {
        List<Long> newList = new ArrayList<>(selectedPlatforms);
        List<Long> survivingRoutes = new ArrayList<>();
        if (client != null && client.world != null && client.world.getBlockEntity(blockPos) instanceof AnnounceTile tile) {
            List<Long> existingRoutes = tile.getSelectedRouteIds();
            if (!existingRoutes.isEmpty() && !newList.isEmpty()) {
                Set<Long> newPlatformSet = new HashSet<>(newList);
                MinecraftClientData data = MinecraftClientData.getInstance();
                if (data != null && !data.simplifiedRoutes.isEmpty()) {
                    for (Long rid : existingRoutes) {
                        SimplifiedRoute route = data.simplifiedRouteIdMap.get(rid.longValue());
                        if (route != null) {
                            for (SimplifiedRoutePlatform rp : route.getPlatforms()) {
                                if (newPlatformSet.contains(rp.getPlatformId())) {
                                    survivingRoutes.add(rid);
                                    break;
                                }
                            }
                        }
                    }
                } else {
                    survivingRoutes.addAll(existingRoutes);
                }
            }
            tile.setSelectedPlatformIds(newList);
            tile.setSelectedRouteIds(survivingRoutes);
        }

        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(blockPos);
        buf.writeLongArray(newList.stream().mapToLong(Long::longValue).toArray());
        buf.writeLongArray(survivingRoutes.stream().mapToLong(Long::longValue).toArray());
        ClientPlayNetworking.send(AnnounceSendToClient.PLATFORM_SELECTION_ID, buf);

        close();
    }

    @Override
    public void close() {
        if (client != null) {
            if (parent != null) {
                client.setScreen(parent);
            } else {
                super.close();
            }
        }
    }

    /**
     * Natural numeric sort for platform names (Platform 1, 2, ..., 10, 20 instead of 1, 10, 2, 20).
     */
    public static int comparePlatformNames(String a, String b) {
        String sa = a != null ? a : "";
        String sb = b != null ? b : "";
        String numA = AnnounceReceiveFromServer.extractNumberFromText(sa);
        String numB = AnnounceReceiveFromServer.extractNumberFromText(sb);
        if (numA != null && numB != null) {
            try {
                int cmp = Long.compare(Long.parseLong(numA), Long.parseLong(numB));
                if (cmp != 0) return cmp;
            } catch (NumberFormatException ignored) {}
        } else if (numA != null) {
            return -1;
        } else if (numB != null) {
            return 1;
        }
        return sa.compareToIgnoreCase(sb);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double amount) {
        if (maxScroll > 0) {
            int next = amount > 0 ? Math.max(0, scrollOffset - 1) : Math.min(maxScroll, scrollOffset + 1);
            if (next != scrollOffset) {
                scrollOffset = next;
                updateButtons();
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, amount);
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        this.renderBackground(context);
        super.render(context, mouseX, mouseY, delta);
        context.drawCenteredTextWithShadow(textRenderer, this.title, this.width / 2, 15, 0xFFFFFF);
    }
}
