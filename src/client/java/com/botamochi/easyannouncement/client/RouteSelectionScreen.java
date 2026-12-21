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
import org.lwjgl.glfw.GLFW;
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
    private static final int BUTTON_HEIGHT = 20;
    private static final int ROW_STEP = 24;
    private static final int LIST_START_Y = 42;

    private final Screen parent;
    private final BlockPos blockPos;
    private final Set<Long> selectedRouteIds = new HashSet<>();
    private final List<Long> preselectedPlatformIds;
    private final List<Long> preselectedRouteIds;
    private final boolean selectAllMode;

    private int scrollOffset = 0;
    private int maxScroll = 0;
    private boolean draggingScrollbar = false;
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

    /**
     * Lift very dark MTR route colors so button text stays legible on dark Minecraft buttons while preserving hue.
     */
    public static int ensureReadableRouteColor(int rgb) {
        int color = rgb & 0xFFFFFF;
        if (color == 0) {
            return 0xFFFFFF;
        }
        int r = (color >> 16) & 0xFF;
        int g = (color >> 8) & 0xFF;
        int b = color & 0xFF;
        double luminance = 0.299 * r + 0.587 * g + 0.114 * b;
        if (luminance >= 85.0) {
            return color;
        }
        double blend = Math.min(0.75, (120.0 - luminance) / 255.0 + 0.25);
        int nr = Math.min(255, (int) Math.round(r + (255 - r) * blend));
        int ng = Math.min(255, (int) Math.round(g + (255 - g) * blend));
        int nb = Math.min(255, (int) Math.round(b + (255 - b) * blend));
        return (nr << 16) | (ng << 8) | nb;
    }

    private int getButtonWidth() {
        return Math.min(280, Math.max(160, this.width - 50));
    }

    private int getBottomY() {
        return this.height - 28;
    }

    private int getVisibleButtonCount() {
        int available = Math.max(ROW_STEP, getBottomY() - LIST_START_Y - 6);
        return Math.max(1, Math.min(7, available / ROW_STEP));
    }

    private String truncateWithSuffix(String base, String suffix, int maxWidth) {
        int suffixW = textRenderer.getWidth(suffix);
        int avail = Math.max(20, maxWidth - suffixW);
        if (textRenderer.getWidth(base) <= avail) {
            return base + suffix;
        }
        String t = base;
        while (t.length() > 1 && textRenderer.getWidth(t + "...") > avail) {
            t = t.substring(0, t.length() - 1);
        }
        return t + "..." + suffix;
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
                        if (p == null) continue;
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
                        label = Text.translatable("gui.easyannouncement.platform").getString();
                    }
                    String rName = route.getName() != null ? route.getName() : ("Route " + routeId);
                    mtrRoutes.add(new MTRRouteEntry(routeId, label, rName, route.getColor(), matchingPlatforms));
                }
            }

            mtrRoutes.sort(Comparator.comparing(r -> PlatformSelectionScreen.cleanDisplayText(r.routeName), String.CASE_INSENSITIVE_ORDER));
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
        int buttonWidth = getButtonWidth();
        int x = this.width / 2 - buttonWidth / 2;
        int visibleCount = getVisibleButtonCount();
        int totalRoutes = mtrRoutes.size();
        maxScroll = Math.max(0, totalRoutes - visibleCount);
        scrollOffset = Math.max(0, Math.min(maxScroll, scrollOffset));

        String selectedMark = Text.translatable("gui.easyannouncement.selected").getString();

        for (int i = 0; i < visibleCount && i + scrollOffset < totalRoutes; i++) {
            MTRRouteEntry entry = mtrRoutes.get(i + scrollOffset);
            boolean isSelected = selectedRouteIds.contains(entry.routeId);
            String baseText = PlatformSelectionScreen.cleanDisplayText(entry.routeName) + " @ " + PlatformSelectionScreen.cleanDisplayText(entry.stationLabel);
            String displayText = truncateWithSuffix(baseText, isSelected ? selectedMark : "", buttonWidth - 12);
            Text buttonText = Text.literal(displayText).setStyle(Style.EMPTY.withColor(ensureReadableRouteColor(entry.color)));

            this.addDrawableChild(ButtonWidget.builder(buttonText, button -> {
                if (selectedRouteIds.contains(entry.routeId)) {
                    selectedRouteIds.remove(entry.routeId);
                } else {
                    selectedRouteIds.add(entry.routeId);
                }
                updateButtons();
            }).dimensions(x, LIST_START_Y + i * ROW_STEP, buttonWidth, BUTTON_HEIGHT).build());
        }

        int bottomY = getBottomY();
        int halfWidth = (buttonWidth - 6) / 2;
        this.addDrawableChild(ButtonWidget.builder(Text.translatable("gui.easyannouncement.save"), button -> saveSelectionAndClose())
            .dimensions(x, bottomY, halfWidth, BUTTON_HEIGHT).build());
        this.addDrawableChild(ButtonWidget.builder(Text.translatable("gui.easyannouncement.cancel"), button -> close())
            .dimensions(x + halfWidth + 6, bottomY, halfWidth, BUTTON_HEIGHT).build());
    }

    private void saveSelectionAndClose() {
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

    private int computeOffsetFromMouseY(double mouseY) {
        if (maxScroll <= 0) return 0;
        int visibleCount = getVisibleButtonCount();
        int trackTop = LIST_START_Y;
        int trackHeight = visibleCount * ROW_STEP - 4;
        int thumbHeight = Math.max(20, (int) Math.round((double) trackHeight * visibleCount / mtrRoutes.size()));
        double clampedY = Math.max(trackTop, Math.min(mouseY - thumbHeight / 2.0, trackTop + trackHeight - thumbHeight));
        double denom = Math.max(1.0, trackHeight - thumbHeight);
        return Math.max(0, Math.min(maxScroll, (int) Math.round(((clampedY - trackTop) / denom) * maxScroll)));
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
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (maxScroll > 0 && button == 0) {
            int buttonWidth = getButtonWidth();
            int trackX = this.width / 2 - buttonWidth / 2 + buttonWidth + 6;
            int trackHeight = getVisibleButtonCount() * ROW_STEP - 4;
            if (mouseX >= trackX - 3 && mouseX <= trackX + 7 && mouseY >= LIST_START_Y && mouseY <= LIST_START_Y + trackHeight) {
                draggingScrollbar = true;
                scrollOffset = computeOffsetFromMouseY(mouseY);
                updateButtons();
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (draggingScrollbar && button == 0) {
            int next = computeOffsetFromMouseY(mouseY);
            if (next != scrollOffset) {
                scrollOffset = next;
                updateButtons();
            }
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        draggingScrollbar = false;
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (maxScroll > 0) {
            if (keyCode == GLFW.GLFW_KEY_UP && scrollOffset > 0) {
                scrollOffset--;
                updateButtons();
                return true;
            } else if (keyCode == GLFW.GLFW_KEY_DOWN && scrollOffset < maxScroll) {
                scrollOffset++;
                updateButtons();
                return true;
            }
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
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
    public boolean shouldPause() {
        return false;
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        this.renderBackground(context);
        context.drawCenteredTextWithShadow(textRenderer, this.title, this.width / 2, 12, 0xFFFFFF);

        if (showNoNearbyMessage) {
            context.drawCenteredTextWithShadow(textRenderer,
                Text.translatable("gui.easyannouncement.no_nearby_platforms"),
                this.width / 2, 26, 0xFFFF7777);
            context.drawCenteredTextWithShadow(textRenderer,
                Text.translatable("gui.easyannouncement.place_near_platforms"),
                this.width / 2, LIST_START_Y + 18, 0xFFFFAA00);
        } else {
            String headerKey = !preselectedPlatformIds.isEmpty()
                ? "gui.easyannouncement.routes_for_platforms_count"
                : "gui.easyannouncement.routes_at_station_count";
            context.drawCenteredTextWithShadow(textRenderer,
                Text.translatable(headerKey, mtrRoutes.size()),
                this.width / 2, 26, 0xFFCCCCCC);
        }

        if (maxScroll > 0) {
            int buttonWidth = getButtonWidth();
            int visibleCount = getVisibleButtonCount();
            int trackX = this.width / 2 - buttonWidth / 2 + buttonWidth + 6;
            int trackTop = LIST_START_Y;
            int trackHeight = visibleCount * ROW_STEP - 4;
            int thumbHeight = Math.max(20, (int) Math.round((double) trackHeight * visibleCount / mtrRoutes.size()));
            int thumbY = trackTop + (int) Math.round((double) (trackHeight - thumbHeight) * scrollOffset / maxScroll);
            context.fill(trackX, trackTop, trackX + 4, trackTop + trackHeight, 0xFF444444);
            context.fill(trackX, thumbY, trackX + 4, thumbY + thumbHeight, draggingScrollbar ? 0xFFCCCCCC : 0xFF888888);
        }

        super.render(context, mouseX, mouseY, delta);
    }
}
