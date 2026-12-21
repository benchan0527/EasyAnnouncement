package com.botamochi.easyannouncement.client;

import com.botamochi.easyannouncement.data.AnnouncementEntry;
import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.screen.MainScreenHandler;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.ScreenHandlerProvider;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.CheckboxWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public class MainScreen extends Screen implements ScreenHandlerProvider<MainScreenHandler> {
    private static final int VIEWPORT_TOP = 24;
    private static final int FOOTER_HEIGHT = 32;
    private static final int CONTENT_HEIGHT = 362;
    private static final int BUTTON_HEIGHT = 20;

    private record ScrollEntry(ClickableWidget widget, int baseY) {}

    private final MainScreenHandler handler;
    private final List<ScrollEntry> scrollEntries = new ArrayList<>();

    private List<Long> selectedPlatforms = new ArrayList<>();
    private List<Long> selectedRoutes = new ArrayList<>();
    public TextFieldWidget secondsField;
    public TextFieldWidget repeatIntervalField;

    // Sound configuration widgets
    private SliderWidget volumeSlider;
    private SliderWidget rangeSlider;
    private String currentAttenuationType = "LINEAR";
    private float currentVolume = 2.0F;
    private int currentRange = 64;

    // XYZ coordinate input fields
    private CheckboxWidget boundingBoxCheckbox;
    private TextFieldWidget startXField;
    private TextFieldWidget startYField;
    private TextFieldWidget startZField;
    private TextFieldWidget endXField;
    private TextFieldWidget endYField;
    private TextFieldWidget endZField;
    private ButtonWidget doneButton;

    // Scroll state
    private int scrollOffset = 0;
    private boolean draggingScrollbar = false;

    // Working announcement entries
    private List<AnnouncementEntry> workingTriggerEntries = new ArrayList<>();
    private List<AnnouncementEntry> workingRepeatEntries = new ArrayList<>();

    // Exclude players above the block
    private CheckboxWidget excludePlayersAboveCheckbox;

    // Legacy migration flag
    private boolean needsLegacyMigration = false;

    // Live-typing & server-echo guard
    private long lastLocalEditTimeMs = 0L;
    private boolean suppressAutoSave = false;

    public MainScreen(MainScreenHandler handler, PlayerInventory inventory, Text title) {
        super(title);
        this.handler = handler;
    }

    public static boolean isCompleteInteger(String text) {
        if (text == null) return false;
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return false;
        try {
            Integer.parseInt(trimmed);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public boolean isActivelyEditing() {
        if (System.currentTimeMillis() - lastLocalEditTimeMs < 800L) {
            return true;
        }
        if (this.isDragging()) {
            return true;
        }
        return this.getFocused() instanceof TextFieldWidget;
    }

    private int getViewportBottom() {
        return Math.max(VIEWPORT_TOP + 40, this.height - FOOTER_HEIGHT);
    }

    private int getMaxScrollOffset() {
        int viewportHeight = getViewportBottom() - VIEWPORT_TOP;
        return Math.max(0, CONTENT_HEIGHT + 8 - viewportHeight);
    }

    private int getColumnWidth() {
        return Math.min(220, Math.max(160, this.width - 40));
    }

    private int getColumnX() {
        return this.width / 2 - getColumnWidth() / 2;
    }

    private void refreshFromTile() {
        AnnounceTile announceTile = getAnnounceTile();
        if (announceTile != null) {
            selectedPlatforms = announceTile.getSelectedPlatformIds();
            selectedRoutes = announceTile.getSelectedRouteIds();
        }
    }

    private <T extends ClickableWidget> T addScrollableWidget(T widget, int baseY) {
        scrollEntries.add(new ScrollEntry(widget, baseY));
        return this.addDrawableChild(widget);
    }

    private void updateScrollPositions() {
        int maxScroll = getMaxScrollOffset();
        scrollOffset = Math.max(0, Math.min(maxScroll, scrollOffset));
        int contentOriginY = VIEWPORT_TOP + 4;
        for (ScrollEntry entry : scrollEntries) {
            entry.widget.setY(contentOriginY + entry.baseY - scrollOffset);
        }
    }

    private void onIntegerFieldChanged(String text) {
        if (suppressAutoSave) return;
        lastLocalEditTimeMs = System.currentTimeMillis();
        if (isCompleteInteger(text)) {
            autoSave(false);
        }
    }

    private Text withCount(String translationKey, int count) {
        Text base = Text.translatable(translationKey);
        if (count > 0) {
            return Text.literal(base.getString() + " (" + count + ")");
        }
        return base;
    }

    @Override
    protected void init() {
        refreshFromTile();
        this.clearChildren();
        scrollEntries.clear();

        int buttonWidth = getColumnWidth();
        int x = getColumnX();
        int contentOriginY = VIEWPORT_TOP + 4;

        AnnounceTile announceTile = getAnnounceTile();
        if (announceTile != null) {
            selectedPlatforms = announceTile.getSelectedPlatformIds();
            selectedRoutes = announceTile.getSelectedRouteIds();
            needsLegacyMigration = announceTile.needsLegacyMigration();

            workingTriggerEntries = new ArrayList<>();
            for (AnnouncementEntry entry : announceTile.getAnnouncementEntries()) {
                workingTriggerEntries.add(entry.copy());
            }
            workingRepeatEntries = new ArrayList<>();
            for (AnnouncementEntry entry : announceTile.getRepeatEntries()) {
                workingRepeatEntries.add(entry.copy());
            }

            currentAttenuationType = announceTile.getAttenuationType();
            currentVolume = announceTile.getSoundVolume();
            currentRange = announceTile.getSoundRange();
        }

        int validTriggerCount = (int) workingTriggerEntries.stream().filter(e -> !e.isEmpty()).count();
        int validRepeatCount = (int) workingRepeatEntries.stream().filter(e -> !e.isEmpty()).count();

        suppressAutoSave = true;
        try {
            // Row 0: Platform Selection Button
            ButtonWidget platformButton = ButtonWidget.builder(
                withCount("gui.easyannouncement.platform_selection", selectedPlatforms.size()),
                button -> {
                    if (announceTile != null) {
                        autoSave(true);
                        this.client.setScreen(new PlatformSelectionScreen(this, announceTile.getPos(), announceTile.getSelectedPlatformIds(), announceTile.needsLegacyMigration()));
                    }
                }
            ).dimensions(x, contentOriginY, buttonWidth, BUTTON_HEIGHT).build();
            addScrollableWidget(platformButton, 0);

            // Row 1: Route Selection Button
            ButtonWidget routeButton = ButtonWidget.builder(
                withCount("gui.easyannouncement.route_selection", selectedRoutes.size()),
                button -> {
                    if (announceTile != null) {
                        autoSave(true);
                        this.client.setScreen(new RouteSelectionScreen(this, announceTile.getPos(), announceTile.getSelectedPlatformIds(), announceTile.getSelectedRouteIds(), false));
                    }
                }
            ).dimensions(x, contentOriginY + 26, buttonWidth, BUTTON_HEIGHT).build();
            addScrollableWidget(routeButton, 26);

            // Row 2: Trigger Seconds Input (label on left, 68px field on right)
            if (announceTile != null) {
                int fieldW = 68;
                secondsField = new TextFieldWidget(textRenderer, x + buttonWidth - fieldW, contentOriginY + 52, fieldW, BUTTON_HEIGHT, Text.translatable("gui.easyannouncement.seconds_input"));
                secondsField.setMaxLength(5);
                secondsField.setText(String.valueOf(announceTile.getSeconds()));
                secondsField.setChangedListener(this::onIntegerFieldChanged);
                addScrollableWidget(secondsField, 52);
            }

            // Row 3: Trigger JSON Selection Button
            ButtonWidget triggerJsonButton = ButtonWidget.builder(
                withCount("gui.easyannouncement.trigger_json_selection", validTriggerCount),
                button -> {
                    if (announceTile != null) {
                        autoSave(true);
                        this.client.setScreen(new MultiJsonSelectionScreen(announceTile, this, workingTriggerEntries, Text.translatable("gui.easyannouncement.trigger_json_selection"), entries -> {
                            workingTriggerEntries = entries;
                            announceTile.setAnnouncementEntries(entries);
                            announceTile.markDirty();
                            client.setScreen(this);
                            autoSave(true);
                        }));
                    }
                }
            ).dimensions(x, contentOriginY + 78, buttonWidth, BUTTON_HEIGHT).build();
            addScrollableWidget(triggerJsonButton, 78);

            // Row 4: Repeat JSON Selection Button
            ButtonWidget repeatJsonButton = ButtonWidget.builder(
                withCount("gui.easyannouncement.repeat_json_selection", validRepeatCount),
                button -> {
                    if (announceTile != null) {
                        autoSave(true);
                        this.client.setScreen(new MultiJsonSelectionScreen(announceTile, this, workingRepeatEntries, Text.translatable("gui.easyannouncement.repeat_json_selection"), entries -> {
                            workingRepeatEntries = entries;
                            announceTile.setRepeatEntries(entries);
                            if (repeatIntervalField != null && repeatIntervalField.getText().trim().isEmpty()) {
                                int repeatIntervalSeconds = AnnounceReceiveFromServer.calculateRepeatIntervalSeconds(entries);
                                announceTile.setRepeatIntervalSeconds(repeatIntervalSeconds);
                                repeatIntervalField.setText(String.valueOf(repeatIntervalSeconds));
                            }
                            announceTile.markDirty();
                            client.setScreen(this);
                            autoSave(true);
                        }));
                    }
                }
            ).dimensions(x, contentOriginY + 104, buttonWidth, BUTTON_HEIGHT).build();
            addScrollableWidget(repeatJsonButton, 104);

            // Row 5: Repeat Interval Input (label on left, 68px field on right)
            if (announceTile != null) {
                int fieldW = 68;
                repeatIntervalField = new TextFieldWidget(textRenderer, x + buttonWidth - fieldW, contentOriginY + 130, fieldW, BUTTON_HEIGHT, Text.translatable("gui.easyannouncement.repeat_interval_input"));
                repeatIntervalField.setMaxLength(5);
                repeatIntervalField.setText(String.valueOf(announceTile.getRepeatIntervalSeconds()));
                repeatIntervalField.setChangedListener(this::onIntegerFieldChanged);
                addScrollableWidget(repeatIntervalField, 130);
            }

            if (announceTile != null) {
                // Row 6: Volume Slider (0.1 - 3.0)
                volumeSlider = new SliderWidget(x, contentOriginY + 156, buttonWidth, BUTTON_HEIGHT,
                    Text.translatable("gui.easyannouncement.volume_label", String.format("%.1f", announceTile.getSoundVolume())),
                    (announceTile.getSoundVolume() - 0.1) / 2.9) {
                    @Override
                    protected void updateMessage() {
                        lastLocalEditTimeMs = System.currentTimeMillis();
                        currentVolume = (float) (0.1 + this.value * 2.9);
                        this.setMessage(Text.translatable("gui.easyannouncement.volume_label", String.format("%.1f", currentVolume)));
                    }

                    @Override
                    protected void applyValue() {
                        lastLocalEditTimeMs = System.currentTimeMillis();
                        currentVolume = (float) (0.1 + this.value * 2.9);
                        autoSave(false);
                    }
                };
                addScrollableWidget(volumeSlider, 156);

                // Row 7: Range Slider (16 - 128 blocks)
                rangeSlider = new SliderWidget(x, contentOriginY + 182, buttonWidth, BUTTON_HEIGHT,
                    Text.translatable("gui.easyannouncement.range_label", announceTile.getSoundRange()),
                    (announceTile.getSoundRange() - 16.0) / 112.0) {
                    @Override
                    protected void updateMessage() {
                        lastLocalEditTimeMs = System.currentTimeMillis();
                        int range = (int) (16 + this.value * 112);
                        currentRange = range;
                        this.setMessage(Text.translatable("gui.easyannouncement.range_label", range));
                    }

                    @Override
                    protected void applyValue() {
                        lastLocalEditTimeMs = System.currentTimeMillis();
                        int range = (int) (16 + this.value * 112);
                        currentRange = range;
                        autoSave(false);
                    }
                };
                addScrollableWidget(rangeSlider, 182);

                // Row 8: Exclude Players Above Checkbox
                excludePlayersAboveCheckbox = new CheckboxWidget(x, contentOriginY + 208, buttonWidth, BUTTON_HEIGHT,
                    Text.translatable("gui.easyannouncement.exclude_players_above"), announceTile.isExcludePlayersAbove()) {
                    @Override
                    public void onPress() {
                        super.onPress();
                        lastLocalEditTimeMs = System.currentTimeMillis();
                        autoSave(false);
                    }
                };
                addScrollableWidget(excludePlayersAboveCheckbox, 208);

                // Row 9: Bounding Box Checkbox
                boundingBoxCheckbox = new CheckboxWidget(x, contentOriginY + 234, buttonWidth, BUTTON_HEIGHT,
                    Text.translatable("gui.easyannouncement.enable_area_limit"), announceTile.isBoundingBoxEnabled()) {
                    @Override
                    public void onPress() {
                        super.onPress();
                        lastLocalEditTimeMs = System.currentTimeMillis();
                        autoSave(false);
                    }
                };
                addScrollableWidget(boundingBoxCheckbox, 234);

                // Rows 10 & 11: Start & End XYZ Coordinate Fields (strictly inside [x, x + buttonWidth])
                int gap = 6;
                int coordW = (buttonWidth - gap * 2) / 3;
                int x1 = x;
                int x2 = x + coordW + gap;
                int x3 = x + 2 * (coordW + gap);

                startXField = new TextFieldWidget(this.textRenderer, x1, contentOriginY + 272, coordW, BUTTON_HEIGHT, Text.translatable("gui.easyannouncement.start_x"));
                startXField.setMaxLength(10);
                startXField.setText(String.valueOf(announceTile.getStartX()));
                startXField.setChangedListener(this::onIntegerFieldChanged);
                addScrollableWidget(startXField, 272);

                startYField = new TextFieldWidget(this.textRenderer, x2, contentOriginY + 272, coordW, BUTTON_HEIGHT, Text.translatable("gui.easyannouncement.start_y"));
                startYField.setMaxLength(10);
                startYField.setText(String.valueOf(announceTile.getStartY()));
                startYField.setChangedListener(this::onIntegerFieldChanged);
                addScrollableWidget(startYField, 272);

                startZField = new TextFieldWidget(this.textRenderer, x3, contentOriginY + 272, coordW, BUTTON_HEIGHT, Text.translatable("gui.easyannouncement.start_z"));
                startZField.setMaxLength(10);
                startZField.setText(String.valueOf(announceTile.getStartZ()));
                startZField.setChangedListener(this::onIntegerFieldChanged);
                addScrollableWidget(startZField, 272);

                endXField = new TextFieldWidget(this.textRenderer, x1, contentOriginY + 310, coordW, BUTTON_HEIGHT, Text.translatable("gui.easyannouncement.end_x"));
                endXField.setMaxLength(10);
                endXField.setText(String.valueOf(announceTile.getEndX()));
                endXField.setChangedListener(this::onIntegerFieldChanged);
                addScrollableWidget(endXField, 310);

                endYField = new TextFieldWidget(this.textRenderer, x2, contentOriginY + 310, coordW, BUTTON_HEIGHT, Text.translatable("gui.easyannouncement.end_y"));
                endYField.setMaxLength(10);
                endYField.setText(String.valueOf(announceTile.getEndY()));
                endYField.setChangedListener(this::onIntegerFieldChanged);
                addScrollableWidget(endYField, 310);

                endZField = new TextFieldWidget(this.textRenderer, x3, contentOriginY + 310, coordW, BUTTON_HEIGHT, Text.translatable("gui.easyannouncement.end_z"));
                endZField.setMaxLength(10);
                endZField.setText(String.valueOf(announceTile.getEndZ()));
                endZField.setChangedListener(this::onIntegerFieldChanged);
                addScrollableWidget(endZField, 310);

                // Row 12: Side-by-side Copy / Paste All Positions strictly inside [x, x + buttonWidth]
                int halfW = (buttonWidth - gap) / 2;
                ButtonWidget copyAllButton = ButtonWidget.builder(Text.translatable("gui.easyannouncement.copy_all_positions"), button -> copyAllPositions())
                    .dimensions(x, contentOriginY + 336, halfW, BUTTON_HEIGHT).build();
                addScrollableWidget(copyAllButton, 336);

                ButtonWidget pasteAllButton = ButtonWidget.builder(Text.translatable("gui.easyannouncement.paste_all_positions"), button -> pasteAllPositions())
                    .dimensions(x + halfW + gap, contentOriginY + 336, halfW, BUTTON_HEIGHT).build();
                addScrollableWidget(pasteAllButton, 336);
            }

            // Pinned Done button in footer
            doneButton = ButtonWidget.builder(Text.translatable("gui.easyannouncement.done"), button -> saveAndClose())
                .dimensions(x, this.height - 26, buttonWidth, BUTTON_HEIGHT).build();
            this.addDrawableChild(doneButton);
        } finally {
            suppressAutoSave = false;
        }

        updateScrollPositions();
    }

    @Override
    public void resize(MinecraftClient client, int width, int height) {
        autoSave(false);
        this.scrollOffset = 0;
        super.resize(client, width, height);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double amount) {
        int maxScroll = getMaxScrollOffset();
        if (maxScroll > 0) {
            int next = amount > 0 ? Math.max(0, scrollOffset - 26) : Math.min(maxScroll, scrollOffset + 26);
            if (next != scrollOffset) {
                scrollOffset = next;
                updateScrollPositions();
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, amount);
    }

    private int computeScrollFromMouseY(double mouseY) {
        int maxScroll = getMaxScrollOffset();
        if (maxScroll <= 0) return 0;
        int trackTop = VIEWPORT_TOP;
        int trackHeight = getViewportBottom() - VIEWPORT_TOP;
        int thumbHeight = Math.max(20, (int) Math.round((double) trackHeight * trackHeight / (CONTENT_HEIGHT + 8.0)));
        double clampedY = Math.max(trackTop, Math.min(mouseY - thumbHeight / 2.0, trackTop + trackHeight - thumbHeight));
        double denom = Math.max(1.0, trackHeight - thumbHeight);
        return (int) Math.round(((clampedY - trackTop) / denom) * maxScroll);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        int maxScroll = getMaxScrollOffset();
        int viewportBottom = getViewportBottom();
        if (maxScroll > 0 && button == 0) {
            int trackX = getColumnX() + getColumnWidth() + 6;
            if (mouseX >= trackX - 3 && mouseX <= trackX + 7 && mouseY >= VIEWPORT_TOP && mouseY <= viewportBottom) {
                draggingScrollbar = true;
                scrollOffset = computeScrollFromMouseY(mouseY);
                updateScrollPositions();
                return true;
            }
        }
        // Prevent clicking scrollable widgets clipped behind pinned header or footer
        if (mouseY < VIEWPORT_TOP || mouseY >= viewportBottom) {
            if (doneButton != null && doneButton.mouseClicked(mouseX, mouseY, button)) {
                return true;
            }
            return false;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (draggingScrollbar && button == 0) {
            scrollOffset = computeScrollFromMouseY(mouseY);
            updateScrollPositions();
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (draggingScrollbar && button == 0) {
            draggingScrollbar = false;
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    public boolean isForBlockPos(BlockPos pos) {
        AnnounceTile tile = getAnnounceTile();
        return tile != null && pos != null && tile.getPos().equals(pos);
    }

    public void reloadFromTile() {
        if (this.client != null && !isActivelyEditing()) {
            this.init();
        }
    }

    private AnnounceTile getAnnounceTile() {
        AnnounceTile handlerTile = handler.getBlockEntity();
        if (handlerTile != null && this.client != null && this.client.world != null) {
            if (this.client.world.getBlockEntity(handlerTile.getPos()) instanceof AnnounceTile liveTile) {
                return liveTile;
            }
        }
        return handlerTile;
    }

    private void saveAndClose() {
        autoSave(true);
        this.close();
    }

    @Override
    public void close() {
        if (this.client != null && this.client.player != null) {
            this.client.player.closeHandledScreen();
        } else {
            super.close();
        }
    }

    private void autoSave() {
        autoSave(false);
    }

    private void autoSave(boolean finalizing) {
        AnnounceTile announceTile = getAnnounceTile();
        if (announceTile == null) return;

        lastLocalEditTimeMs = System.currentTimeMillis();

        int seconds = announceTile.getSeconds();
        if (secondsField != null) {
            String rawSec = secondsField.getText().trim();
            if (rawSec.isEmpty()) {
                if (finalizing) {
                    seconds = 0;
                }
            } else {
                try {
                    seconds = Integer.parseInt(rawSec);
                } catch (NumberFormatException ignored) {}
            }
        }

        float volume = currentVolume;
        int range = currentRange;
        if (volume < 0.1f || volume > 3.0f) volume = announceTile.getSoundVolume();
        if (range < 16 || range > 128) range = announceTile.getSoundRange();

        int startX = parseFieldOrDefault(startXField, announceTile.getStartX());
        int startY = parseFieldOrDefault(startYField, announceTile.getStartY());
        int startZ = parseFieldOrDefault(startZField, announceTile.getStartZ());
        int endX = parseFieldOrDefault(endXField, announceTile.getEndX());
        int endY = parseFieldOrDefault(endYField, announceTile.getEndY());
        int endZ = parseFieldOrDefault(endZField, announceTile.getEndZ());

        boolean boundingBoxEnabled = boundingBoxCheckbox != null ? boundingBoxCheckbox.isChecked() : announceTile.isBoundingBoxEnabled();
        boolean excludePlayersAbove = excludePlayersAboveCheckbox != null ? excludePlayersAboveCheckbox.isChecked() : announceTile.isExcludePlayersAbove();
        String triggerMode = announceTile.getTriggerMode();

        List<AnnouncementEntry> triggerEntries = workingTriggerEntries.stream()
            .filter(entry -> !entry.isEmpty())
            .collect(Collectors.toList());
        List<AnnouncementEntry> repeatEntries = workingRepeatEntries.stream()
            .filter(entry -> !entry.isEmpty())
            .collect(Collectors.toList());

        int repeatIntervalSeconds = announceTile.getRepeatIntervalSeconds();
        if (repeatIntervalField != null) {
            String rawRep = repeatIntervalField.getText().trim();
            if (rawRep.isEmpty()) {
                if (finalizing) {
                    repeatIntervalSeconds = AnnounceReceiveFromServer.calculateRepeatIntervalSeconds(repeatEntries);
                }
            } else {
                try {
                    repeatIntervalSeconds = Math.max(1, Integer.parseInt(rawRep));
                } catch (NumberFormatException ignored) {}
            }
        }

        sendUpdatePacket(announceTile.getPos(), seconds, selectedPlatforms, triggerEntries, repeatEntries, volume, range, currentAttenuationType, boundingBoxEnabled, startX, startY, startZ, endX, endY, endZ, triggerMode, excludePlayersAbove, repeatIntervalSeconds);

        announceTile.setSeconds(seconds);
        announceTile.setSelectedPlatformIds(selectedPlatforms);
        announceTile.setAnnouncementEntries(triggerEntries);
        announceTile.setRepeatEntries(repeatEntries);
        announceTile.setRepeatIntervalSeconds(repeatIntervalSeconds);
        announceTile.setSoundVolume(volume);
        announceTile.setSoundRange(range);
        announceTile.setAttenuationType(currentAttenuationType);
        announceTile.setBoundingBoxEnabled(boundingBoxEnabled);
        announceTile.setExcludePlayersAbove(excludePlayersAbove);
        announceTile.setStartX(startX);
        announceTile.setStartY(startY);
        announceTile.setStartZ(startZ);
        announceTile.setEndX(endX);
        announceTile.setEndY(endY);
        announceTile.setEndZ(endZ);
    }

    private static int parseFieldOrDefault(TextFieldWidget field, int fallback) {
        if (field == null) return fallback;
        String text = field.getText().trim();
        if (text.isEmpty()) return fallback;
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private void sendUpdatePacket(BlockPos pos, int seconds, List<Long> selectedPlatforms, List<AnnouncementEntry> announcementEntries, List<AnnouncementEntry> repeatEntries, float volume, int range, String attenuationType, boolean boundingBoxEnabled, int startX, int startY, int startZ, int endX, int endY, int endZ, String triggerMode, boolean excludePlayersAbove, int repeatIntervalSeconds) {
        if (MinecraftClient.getInstance().player == null) {
            return;
        }

        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(pos);
        buf.writeInt(seconds);
        buf.writeLongArray(selectedPlatforms.stream().mapToLong(Long::longValue).toArray());

        buf.writeInt(announcementEntries.size());
        for (AnnouncementEntry entry : announcementEntries) {
            writeString(buf, entry.getJsonName());
            buf.writeInt(entry.getDelaySeconds());
        }

        buf.writeInt(repeatEntries.size());
        for (AnnouncementEntry entry : repeatEntries) {
            writeString(buf, entry.getJsonName());
            buf.writeInt(entry.getDelaySeconds());
        }

        buf.writeFloat(volume);
        buf.writeInt(range);
        writeString(buf, attenuationType);
        buf.writeBoolean(boundingBoxEnabled);
        buf.writeInt(startX);
        buf.writeInt(startY);
        buf.writeInt(startZ);
        buf.writeInt(endX);
        buf.writeInt(endY);
        buf.writeInt(endZ);
        writeString(buf, triggerMode);
        buf.writeBoolean(excludePlayersAbove);
        buf.writeInt(repeatIntervalSeconds);

        List<Long> safeRoutes = selectedRoutes != null ? selectedRoutes : List.of();
        buf.writeLongArray(safeRoutes.stream().mapToLong(Long::longValue).toArray());

        ClientPlayNetworking.send(AnnounceSendToClient.ID, buf);
    }

    private static void writeString(PacketByteBuf buf, String str) {
        if (str == null) str = "";
        byte[] bytes = str.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        buf.writeVarInt(bytes.length);
        buf.writeBytes(bytes);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            saveAndClose();
            return true;
        }

        int maxScroll = getMaxScrollOffset();
        if (maxScroll > 0 && !(this.getFocused() instanceof TextFieldWidget)) {
            if (keyCode == GLFW.GLFW_KEY_UP) {
                scrollOffset = Math.max(0, scrollOffset - 26);
                updateScrollPositions();
                return true;
            } else if (keyCode == GLFW.GLFW_KEY_DOWN) {
                scrollOffset = Math.min(maxScroll, scrollOffset + 26);
                updateScrollPositions();
                return true;
            }
        }

        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    private String truncateLabel(String text, int maxWidth) {
        if (text == null || textRenderer.getWidth(text) <= maxWidth) return text != null ? text : "";
        String t = text;
        while (t.length() > 1 && textRenderer.getWidth(t + "...") > maxWidth) {
            t = t.substring(0, t.length() - 1);
        }
        return t + "...";
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        this.renderBackground(context);
        context.drawCenteredTextWithShadow(textRenderer, this.title, this.width / 2, 8, 0xFFFFFF);

        int viewportBottom = getViewportBottom();
        int buttonWidth = getColumnWidth();
        int x = getColumnX();
        int contentOriginY = VIEWPORT_TOP + 4;
        int effectiveMouseY = (mouseY >= VIEWPORT_TOP && mouseY < viewportBottom) ? mouseY : -1000;

        // Render scrollable viewport clipped neatly between header and footer
        context.enableScissor(0, VIEWPORT_TOP, this.width, viewportBottom);
        for (ScrollEntry entry : scrollEntries) {
            entry.widget.render(context, mouseX, effectiveMouseY, delta);
        }

        int labelMaxW = Math.max(40, buttonWidth - 74);
        if (secondsField != null) {
            String secLabel = truncateLabel(Text.translatable("gui.easyannouncement.seconds_input").getString(), labelMaxW);
            context.drawTextWithShadow(textRenderer, secLabel, x, contentOriginY + 52 - scrollOffset + 6, 0xFFE0E0E0);
        }
        if (repeatIntervalField != null) {
            String repLabel = truncateLabel(Text.translatable("gui.easyannouncement.repeat_interval_input").getString(), labelMaxW);
            context.drawTextWithShadow(textRenderer, repLabel, x, contentOriginY + 130 - scrollOffset + 6, 0xFFE0E0E0);
        }
        if (startXField != null) {
            int coordColor = (boundingBoxCheckbox != null && boundingBoxCheckbox.isChecked()) ? 0xFFFFFFFF : 0xFF999999;
            context.drawTextWithShadow(textRenderer, Text.translatable("gui.easyannouncement.start_coordinates"), x, contentOriginY + 260 - scrollOffset, coordColor);
        }
        if (endXField != null) {
            int coordColor = (boundingBoxCheckbox != null && boundingBoxCheckbox.isChecked()) ? 0xFFFFFFFF : 0xFF999999;
            context.drawTextWithShadow(textRenderer, Text.translatable("gui.easyannouncement.end_coordinates"), x, contentOriginY + 298 - scrollOffset, coordColor);
        }
        context.disableScissor();

        // Render pinned footer Done button
        if (doneButton != null) {
            doneButton.render(context, mouseX, mouseY, delta);
        }

        // Render vertical scrollbar when content overflows viewport
        int maxScroll = getMaxScrollOffset();
        if (maxScroll > 0) {
            int trackX = x + buttonWidth + 6;
            int trackTop = VIEWPORT_TOP;
            int trackHeight = viewportBottom - VIEWPORT_TOP;
            int thumbHeight = Math.max(20, (int) Math.round((double) trackHeight * trackHeight / (CONTENT_HEIGHT + 8.0)));
            int thumbY = trackTop + (int) Math.round((double) (trackHeight - thumbHeight) * scrollOffset / maxScroll);
            context.fill(trackX, trackTop, trackX + 4, trackTop + trackHeight, 0xFF444444);
            context.fill(trackX, thumbY, trackX + 4, thumbY + thumbHeight, draggingScrollbar ? 0xFFCCCCCC : 0xFF888888);
        }
    }

    @Override
    public MainScreenHandler getScreenHandler() {
        return handler;
    }

    public void updateData(int seconds, List<Long> selectedPlatforms, List<AnnouncementEntry> announcementEntries) {
        updateData(seconds, selectedPlatforms, announcementEntries, new ArrayList<>());
    }

    public void updateData(int seconds, List<Long> selectedPlatforms, List<AnnouncementEntry> announcementEntries, List<AnnouncementEntry> repeatEntries) {
        suppressAutoSave = true;
        try {
            if (this.secondsField != null) this.secondsField.setText(String.valueOf(seconds));
            this.selectedPlatforms = new ArrayList<>(selectedPlatforms);
            this.workingTriggerEntries = new ArrayList<>(announcementEntries);
            this.workingRepeatEntries = new ArrayList<>(repeatEntries);

            AnnounceTile announceTile = getAnnounceTile();
            if (announceTile != null) {
                announceTile.setSelectedPlatformIds(selectedPlatforms);
                announceTile.setAnnouncementEntries(announcementEntries);
                announceTile.setRepeatEntries(repeatEntries);
                announceTile.setRepeatIntervalSeconds(announceTile.getRepeatIntervalSeconds());
                announceTile.markDirty();

                if (startXField != null) startXField.setText(String.valueOf(announceTile.getStartX()));
                if (startYField != null) startYField.setText(String.valueOf(announceTile.getStartY()));
                if (startZField != null) startZField.setText(String.valueOf(announceTile.getStartZ()));
                if (endXField != null) endXField.setText(String.valueOf(announceTile.getEndX()));
                if (endYField != null) endYField.setText(String.valueOf(announceTile.getEndY()));
                if (endZField != null) endZField.setText(String.valueOf(announceTile.getEndZ()));
            }
        } finally {
            suppressAutoSave = false;
        }
    }

    public void updateData(int seconds, List<Long> selectedPlatforms, List<AnnouncementEntry> announcementEntries, List<AnnouncementEntry> repeatEntries, boolean needsLegacyMigration) {
        this.needsLegacyMigration = needsLegacyMigration;
        updateData(seconds, selectedPlatforms, announcementEntries, repeatEntries);
    }

    public void updateData(int seconds, List<Long> selectedPlatforms, String selectedJson) {
        List<AnnouncementEntry> entries = new ArrayList<>();
        if (selectedJson != null && !selectedJson.trim().isEmpty()) {
            entries.add(new AnnouncementEntry(selectedJson, 0));
        }
        updateData(seconds, selectedPlatforms, entries);
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    @Override
    public void tick() {
        refreshFromTile();
        super.tick();
    }

    public static List<String> getAvailableJsonFiles() {
        Set<String> jsonFiles = new LinkedHashSet<>();
        try {
            net.minecraft.resource.ResourceManager rm = MinecraftClient.getInstance().getResourceManager();
            Set<String> namespaces = rm.getAllNamespaces();

            for (String ns : namespaces) {
                Identifier soundsJsonId = new Identifier(ns, "sounds.json");
                java.util.Optional<net.minecraft.resource.Resource> resOpt = rm.getResource(soundsJsonId);
                if (resOpt.isPresent()) {
                    try (java.io.InputStream in = resOpt.get().getInputStream();
                         java.io.InputStreamReader reader = new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)) {
                        com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseReader(reader).getAsJsonObject();
                        parseSoundEventsRecursive(ns, obj, "", jsonFiles);
                    } catch (Exception ignored) {}
                }

                if (ns.equals("minecraft") || ns.equals("mtr")) {
                    try {
                        for (Identifier id : rm.findResources("sounds", path -> {
                            String pathStr = path.getPath().toLowerCase();
                            return pathStr.endsWith(".ogg") || pathStr.endsWith(".mp3") ||
                                   pathStr.endsWith(".wav") || pathStr.endsWith(".flac");
                        }).keySet()) {
                            if (ns.equals(id.getNamespace())) {
                                String path = id.getPath();
                                String soundName = path.replace("sounds/", "").replaceAll("\\.(ogg|mp3|wav|flac)$", "");
                                jsonFiles.add(ns + ":" + soundName);
                            }
                        }
                    } catch (Exception ignored) {}
                }

                try {
                    for (Identifier id : rm.findResources("sounds", path -> {
                        String pathStr = path.getPath().toLowerCase();
                        return pathStr.endsWith(".json") && !pathStr.equals("sounds.json");
                    }).keySet()) {
                        if (ns.equals(id.getNamespace())) {
                            String path = id.getPath();
                            String jsonName = path.replace("sounds/", "").replace(".json", "");
                            jsonFiles.add(ns + ":" + jsonName);
                        }
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}

        return new ArrayList<>(jsonFiles);
    }

    public static List<String> getSoundsFromNamespace(String namespace) {
        Set<String> sounds = new LinkedHashSet<>();
        try {
            net.minecraft.resource.ResourceManager rm = MinecraftClient.getInstance().getResourceManager();
            Identifier soundsJsonId = new Identifier(namespace, "sounds.json");
            java.util.Optional<net.minecraft.resource.Resource> resOpt = rm.getResource(soundsJsonId);
            if (resOpt.isPresent()) {
                try (java.io.InputStream in = resOpt.get().getInputStream();
                     java.io.InputStreamReader reader = new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)) {
                    com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseReader(reader).getAsJsonObject();
                    parseSoundEventsRecursive(namespace, obj, "", sounds);
                } catch (Exception ignored) {}
            }

            for (Identifier id : rm.findResources("sounds", path -> {
                String pathStr = path.getPath().toLowerCase();
                return pathStr.endsWith(".ogg") || pathStr.endsWith(".mp3") ||
                       pathStr.endsWith(".wav") || pathStr.endsWith(".flac");
            }).keySet()) {
                if (namespace.equals(id.getNamespace())) {
                    String path = id.getPath();
                    String soundName = path.replace("sounds/", "").replaceAll("\\.(ogg|mp3|wav|flac)$", "");
                    sounds.add(namespace + ":" + soundName);
                }
            }

            for (Identifier id : rm.findResources("sounds", path -> {
                String pathStr = path.getPath().toLowerCase();
                return pathStr.endsWith(".json") && !pathStr.equals("sounds.json");
            }).keySet()) {
                if (namespace.equals(id.getNamespace())) {
                    String path = id.getPath();
                    String jsonName = path.replace("sounds/", "").replace(".json", "");
                    sounds.add(namespace + ":" + jsonName);
                }
            }
        } catch (Exception ignored) {}

        List<String> list = new ArrayList<>(sounds);
        list.sort(String::compareToIgnoreCase);
        return list;
    }

    private static void parseSoundEventsRecursive(String namespace, com.google.gson.JsonObject obj, String prefix, Set<String> jsonFiles) {
        for (String key : obj.keySet()) {
            com.google.gson.JsonElement element = obj.get(key);
            if (element.isJsonPrimitive() || element.isJsonArray()) {
                jsonFiles.add(namespace + ":" + prefix + key);
            } else if (element.isJsonObject()) {
                com.google.gson.JsonObject nestedObj = element.getAsJsonObject();
                if (nestedObj.has("sounds")) {
                    jsonFiles.add(namespace + ":" + prefix + key);
                } else {
                    parseSoundEventsRecursive(namespace, nestedObj, prefix + key + ".", jsonFiles);
                }
            }
        }
    }

    private void copyAllPositions() {
        AnnounceTile announceTile = getAnnounceTile();
        if (announceTile == null) return;

        int startX = parseFieldOrDefault(startXField, announceTile.getStartX());
        int startY = parseFieldOrDefault(startYField, announceTile.getStartY());
        int startZ = parseFieldOrDefault(startZField, announceTile.getStartZ());
        int endX = parseFieldOrDefault(endXField, announceTile.getEndX());
        int endY = parseFieldOrDefault(endYField, announceTile.getEndY());
        int endZ = parseFieldOrDefault(endZField, announceTile.getEndZ());

        String positionStr = String.format("%d %d %d %d %d %d", startX, startY, startZ, endX, endY, endZ);
        long windowHandle = client.getWindow().getHandle();
        GLFW.glfwSetClipboardString(windowHandle, positionStr);

        if (client.player != null) {
            client.player.sendMessage(Text.translatable("gui.easyannouncement.all_positions_copied"), false);
        }
    }

    private void pasteAllPositions() {
        try {
            long windowHandle = client.getWindow().getHandle();
            String clipboardText = GLFW.glfwGetClipboardString(windowHandle);

            if (clipboardText == null || clipboardText.trim().isEmpty()) {
                if (client.player != null) {
                    client.player.sendMessage(Text.translatable("gui.easyannouncement.clipboard_empty"), false);
                }
                return;
            }

            int[] coords = parseAllPositions(clipboardText);
            if (coords != null) {
                suppressAutoSave = true;
                try {
                    if (startXField != null) startXField.setText(String.valueOf(coords[0]));
                    if (startYField != null) startYField.setText(String.valueOf(coords[1]));
                    if (startZField != null) startZField.setText(String.valueOf(coords[2]));
                    if (endXField != null) endXField.setText(String.valueOf(coords[3]));
                    if (endYField != null) endYField.setText(String.valueOf(coords[4]));
                    if (endZField != null) endZField.setText(String.valueOf(coords[5]));
                } finally {
                    suppressAutoSave = false;
                }
                autoSave(true);

                if (client.player != null) {
                    client.player.sendMessage(Text.translatable("gui.easyannouncement.all_positions_pasted"), false);
                }
            } else {
                if (client.player != null) {
                    client.player.sendMessage(Text.translatable("gui.easyannouncement.invalid_position_format"), false);
                }
            }
        } catch (Exception e) {
            if (client.player != null) {
                client.player.sendMessage(Text.translatable("gui.easyannouncement.paste_failed"), false);
            }
        }
    }

    public static int[] parseAllPositions(String text) {
        if (text == null || text.trim().isEmpty()) {
            return null;
        }
        String[] parts = text.trim().split("[\\s,]+");
        if (parts.length == 6) {
            try {
                return new int[]{
                    Integer.parseInt(parts[0]),
                    Integer.parseInt(parts[1]),
                    Integer.parseInt(parts[2]),
                    Integer.parseInt(parts[3]),
                    Integer.parseInt(parts[4]),
                    Integer.parseInt(parts[5])
                };
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (parts.length == 3) {
            try {
                int x = Integer.parseInt(parts[0]);
                int y = Integer.parseInt(parts[1]);
                int z = Integer.parseInt(parts[2]);
                return new int[]{x, y, z, x, y, z};
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }
}
