package com.botamochi.easyannouncement.client;

import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.network.PacketByteBuf;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class PlatformSelectionScreen extends Screen {
    private static final Logger LOGGER = LoggerFactory.getLogger("EasyAnnouncement");
    private static final int BUTTON_HEIGHT = 20;
    private static final int ROW_STEP = 24;
    private static final int LIST_START_Y = 42;

    private final Screen parent;
    private final BlockPos blockPos;
    private final Set<Long> selectedPlatforms;
    private final boolean selectAllMode;

    private int scrollOffset = 0;
    private int maxScroll = 0;
    private boolean draggingScrollbar = false;
    private boolean showNoNearbyMessage = false;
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

    /**
     * Strip MTR 4 hidden || subtitle metadata and format | separators cleanly for GUI display.
     */
    public static String cleanDisplayText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int doublePipe = raw.indexOf("||");
        String base = (doublePipe >= 0 ? raw.substring(0, doublePipe) : raw).trim();
        if (base.isEmpty()) return "";
        if (!base.contains("|")) return base;
        String[] parts = base.split("\\|");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            String trimmed = p.trim();
            if (trimmed.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" | ");
            sb.append(trimmed);
        }
        return sb.toString();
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
        showNoNearbyMessage = false;

        try {
            Station station = findStationAtPosition();
            if (station != null) {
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
                        }
                    });
                }
            }

            if (mtrPlatforms.isEmpty()) {
                showNoNearbyMessage = true;
            } else {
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
        int platformCount = mtrPlatforms.size();
        maxScroll = Math.max(0, platformCount - visibleCount);
        scrollOffset = Math.max(0, Math.min(maxScroll, scrollOffset));

        String platformWord = Text.translatable("gui.easyannouncement.platform").getString();
        String selectedMark = Text.translatable("gui.easyannouncement.selected").getString();

        for (int i = 0; i < visibleCount && i + scrollOffset < platformCount; i++) {
            MTRPlatformInfo platform = mtrPlatforms.get(i + scrollOffset);
            boolean isSelected = selectedPlatforms.contains(platform.platformId);
            String baseText = cleanDisplayText(platform.stationName) + " - " + platformWord + " " + cleanDisplayText(platform.platformDisplayName);
            String displayText = truncateWithSuffix(baseText, isSelected ? selectedMark : "", buttonWidth - 12);

            this.addDrawableChild(ButtonWidget.builder(Text.literal(displayText), button -> {
                if (selectedPlatforms.contains(platform.platformId)) {
                    selectedPlatforms.remove(platform.platformId);
                } else {
                    selectedPlatforms.add(platform.platformId);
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

    private int computeOffsetFromMouseY(double mouseY) {
        if (maxScroll <= 0) return 0;
        int visibleCount = getVisibleButtonCount();
        int trackTop = LIST_START_Y;
        int trackHeight = visibleCount * ROW_STEP - 4;
        int thumbHeight = Math.max(20, (int) Math.round((double) trackHeight * visibleCount / mtrPlatforms.size()));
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
            context.drawCenteredTextWithShadow(textRenderer,
                Text.translatable("gui.easyannouncement.nearby_platforms_count", mtrPlatforms.size()),
                this.width / 2, 26, 0xFFCCCCCC);
        }

        if (maxScroll > 0) {
            int buttonWidth = getButtonWidth();
            int visibleCount = getVisibleButtonCount();
            int trackX = this.width / 2 - buttonWidth / 2 + buttonWidth + 6;
            int trackTop = LIST_START_Y;
            int trackHeight = visibleCount * ROW_STEP - 4;
            int thumbHeight = Math.max(20, (int) Math.round((double) trackHeight * visibleCount / mtrPlatforms.size()));
            int thumbY = trackTop + (int) Math.round((double) (trackHeight - thumbHeight) * scrollOffset / maxScroll);
            context.fill(trackX, trackTop, trackX + 4, trackTop + trackHeight, 0xFF444444);
            context.fill(trackX, thumbY, trackX + 4, thumbY + thumbHeight, draggingScrollbar ? 0xFFCCCCCC : 0xFF888888);
        }

        super.render(context, mouseX, mouseY, delta);
    }
}
