package com.botamochi.easyannouncement.client;

import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Style;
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

public class RouteSelectionScreen extends Screen {
    private static final Logger LOGGER = LoggerFactory.getLogger("EasyAnnouncement");
    private final Screen parent;
    private final BlockPos blockPos;
    // Use Long (64-bit) instead of Integer so MTR route IDs are NEVER truncated!
    private final Set<Long> selectedRouteIds = new HashSet<>();
    private final List<Long> preselectedPlatformIds;
    private final List<Long> preselectedRouteIds;
    private final boolean selectAllMode;

    private int scrollOffset = 0;
    private int maxScroll = 0;
    private static final int BUTTON_HEIGHT = 20;
    private static final int BUTTON_SPACING = 5;
    private static final int VISIBLE_BUTTONS = 6;
    private static final int BUTTON_WIDTH = 220;

    private boolean showNoNearbyMessage = false;
    private final List<MTRRouteEntry> mtrRoutes = new ArrayList<>();

    private static class MTRRouteEntry {
        final long routeId;
        final String stationLabel;
        final String routeName;
        final int color;
        final Set<Long> servedPlatformIds;

        MTRRouteEntry(long routeId, String stationLabel, String routeName, int color, Set<Long> servedPlatformIds) {
            this.routeId = routeId;
            this.stationLabel = stationLabel;
            this.routeName = routeName;
            this.color = color;
            this.servedPlatformIds = servedPlatformIds;
        }
    }

    public RouteSelectionScreen(BlockPos blockPos, List<Long> preselectedPlatformIds) {
        this(null, blockPos, preselectedPlatformIds, List.of(), false);
    }

    public RouteSelectionScreen(Screen parent, BlockPos blockPos, List<Long> preselectedPlatformIds) {
        this(parent, blockPos, preselectedPlatformIds, List.of(), false);
    }

    public RouteSelectionScreen(Screen parent, BlockPos blockPos, List<Long> preselectedPlatformIds, boolean forceSelectAll) {
        this(parent, blockPos, preselectedPlatformIds, List.of(), forceSelectAll);
    }

    public RouteSelectionScreen(Screen parent, BlockPos blockPos, List<Long> preselectedPlatformIds, List<Long> preselectedRouteIds, boolean forceSelectAll) {
        super(Text.translatable("gui.easyannouncement.route_selection"));
        this.parent = parent;
        this.blockPos = blockPos;
        this.preselectedPlatformIds = preselectedPlatformIds != null ? new ArrayList<>(preselectedPlatformIds) : new ArrayList<>();
        this.preselectedRouteIds = preselectedRouteIds != null ? new ArrayList<>(preselectedRouteIds) : new ArrayList<>();
        this.selectAllMode = forceSelectAll;
    }

    @Override
    protected void init() {
        super.init();
        loadMTRRoutes();
        selectedRouteIds.clear();

        if (!preselectedRouteIds.isEmpty()) {
            Set<Long> savedSet = new HashSet<>(preselectedRouteIds);
            for (MTRRouteEntry entry : mtrRoutes) {
                if (savedSet.contains(entry.routeId)) {
                    selectedRouteIds.add(entry.routeId);
                }
            }
        } else if (!preselectedPlatformIds.isEmpty()) {
            for (MTRRouteEntry entry : mtrRoutes) {
                for (long pid : entry.servedPlatformIds) {
                    if (preselectedPlatformIds.contains(pid)) {
                        selectedRouteIds.add(entry.routeId);
                        break;
                    }
                }
            }
        } else if (selectAllMode) {
            for (MTRRouteEntry entry : mtrRoutes) {
                selectedRouteIds.add(entry.routeId);
            }
        }

        updateButtons();
    }

    private void loadMTRRoutes() {
        mtrRoutes.clear();
        showNoNearbyMessage = false;

        try {
            MinecraftClientData data = MinecraftClientData.getInstance();
            if (data == null) {
                showNoNearbyMessage = true;
                return;
            }

            Set<Long> candidatePlatformIds = new HashSet<>();
            String fallbackStationName = "";
            Station localStation = findStationAtPosition();
            org.mtr.mapping.holder.BlockPos basePos = Init.newBlockPos(blockPos.getX(), blockPos.getY(), blockPos.getZ());

            if (!preselectedPlatformIds.isEmpty()) {
                for (long pid : preselectedPlatformIds) {
                    if (localStation != null && !data.platforms.isEmpty()) {
                        Platform p = data.platformIdMap.get(pid);
                        if (p == null) continue; // Ignore distant station platform not even in client radius
                        if (p.area != null && p.area.getId() != localStation.getId()
                            && !p.closeTo(Init.blockPosToPosition(basePos), 64)) {
                            continue;
                        }
                    }
                    candidatePlatformIds.add(pid);
                }
            }
            if (candidatePlatformIds.isEmpty() && localStation != null) {
                fallbackStationName = localStation.getName() != null ? localStation.getName() : "Unknown Station";
                for (Platform p : localStation.savedRails) {
                    candidatePlatformIds.add(p.getId());
                }
            }

            if (candidatePlatformIds.isEmpty()) {
                showNoNearbyMessage = true;
                return;
            }

            Set<Long> addedRouteIds = new HashSet<>();
            for (SimplifiedRoute route : data.simplifiedRoutes) {
                long routeId = route.getId();
                if (addedRouteIds.contains(routeId)) continue;

                Set<Long> matchingPlatforms = new HashSet<>();
                List<String> platformNames = new ArrayList<>();
                for (SimplifiedRoutePlatform rp : route.getPlatforms()) {
                    long pid = rp.getPlatformId();
                    if (candidatePlatformIds.contains(pid)) {
                        matchingPlatforms.add(pid);
                        Platform p = data.platformIdMap.get(pid);
                        if (p != null && p.getName() != null && !p.getName().isEmpty()) {
                            platformNames.add(p.getName());
                        }
                    }
                }

                if (!matchingPlatforms.isEmpty()) {
                    addedRouteIds.add(routeId);
                    String label;
                    if (platformNames.size() > 1) {
                        label = platformNames.get(0) + " +" + (platformNames.size() - 1);
                    } else if (!platformNames.isEmpty()) {
                        label = platformNames.get(0);
                    } else if (!fallbackStationName.isEmpty()) {
                        label = fallbackStationName;
                    } else {
                        label = "Platform";
                    }
                    String rName = route.getName() != null ? route.getName() : ("Route " + routeId);
                    mtrRoutes.add(new MTRRouteEntry(routeId, label, rName, route.getColor(), matchingPlatforms));
                }
            }

            mtrRoutes.sort(Comparator.comparing(r -> r.routeName));
            if (mtrRoutes.isEmpty()) {
                showNoNearbyMessage = true;
            }
        } catch (Throwable t) {
            LOGGER.warn("[EasyAnnouncement] Failed loading MTR 4 routes: {}", t.getMessage());
            showNoNearbyMessage = true;
        }
    }

    private Station findStationAtPosition() {
        org.mtr.mapping.holder.BlockPos basePos = Init.newBlockPos(blockPos.getX(), blockPos.getY(), blockPos.getZ());
        Station station = InitClient.findStation(basePos);
        if (station != null) return station;

        station = InitClient.findStation(basePos.down(4));
        if (station != null) return station;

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

        int totalRoutes = mtrRoutes.size();
        maxScroll = Math.max(0, totalRoutes - VISIBLE_BUTTONS);

        if (showNoNearbyMessage) {
            this.addDrawableChild(ButtonWidget.builder(Text.literal("No nearby platforms!"), button -> {})
                .dimensions(x, yStart - 25, BUTTON_WIDTH, BUTTON_HEIGHT).build());
        } else {
            String headerText = (!preselectedPlatformIds.isEmpty()
                ? "Routes for selected platform(s): "
                : "Routes at this station: ") + "(" + totalRoutes + ")";
            this.addDrawableChild(ButtonWidget.builder(Text.literal(headerText), button -> {})
                .dimensions(x, yStart - 25, BUTTON_WIDTH, BUTTON_HEIGHT).build());
        }

        for (int i = 0; i < VISIBLE_BUTTONS && i + scrollOffset < totalRoutes; i++) {
            MTRRouteEntry entry = mtrRoutes.get(i + scrollOffset);
            boolean isSelected = selectedRouteIds.contains(entry.routeId);
            String displayText = entry.routeName + " @ " + entry.stationLabel + (isSelected ? "  [Selected]" : "");
            Text buttonText = Text.literal(displayText).setStyle(Style.EMPTY.withColor(entry.color));

            this.addDrawableChild(ButtonWidget.builder(buttonText, button -> {
                if (selectedRouteIds.contains(entry.routeId)) {
                    selectedRouteIds.remove(entry.routeId);
                } else {
                    selectedRouteIds.add(entry.routeId);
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
        // Save BOTH filtered platforms AND exact selectedRouteIds so shared platforms only trigger selected routes!
        Set<Long> filteredPlatforms = new HashSet<>();
        List<Long> finalRouteIds = new ArrayList<>();
        for (MTRRouteEntry entry : mtrRoutes) {
            if (selectedRouteIds.contains(entry.routeId)) {
                filteredPlatforms.addAll(entry.servedPlatformIds);
                finalRouteIds.add(entry.routeId);
            }
        }

        List<Long> finalPlatformIds = new ArrayList<>(filteredPlatforms);
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(blockPos);
        buf.writeLongArray(finalPlatformIds.stream().mapToLong(Long::longValue).toArray());
        buf.writeLongArray(finalRouteIds.stream().mapToLong(Long::longValue).toArray());
        ClientPlayNetworking.send(AnnounceSendToClient.PLATFORM_SELECTION_ID, buf);

        if (client != null && client.world != null && client.world.getBlockEntity(blockPos) instanceof AnnounceTile tile) {
            tile.setSelectedPlatformIds(finalPlatformIds);
            tile.setSelectedRouteIds(finalRouteIds);
        }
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
        context.drawCenteredTextWithShadow(textRenderer, this.title, this.width / 2, 20, 0xFFFFFF);

        if (showNoNearbyMessage) {
            context.drawCenteredTextWithShadow(textRenderer,
                Text.literal("Place the announcement block near MTR platforms"),
                this.width / 2, this.height / 2 - 30, 0xFFAA00);
        }
    }
}
