package com.botamochi.easyannouncement.client;

import com.botamochi.easyannouncement.data.AnnouncementEntry;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.resource.Resource;
import net.minecraft.resource.ResourceManager;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

public class MultiJsonSelectionScreen extends Screen {
    private static final int ROW_MARGIN = 12;
    private static final int START_Y_OFFSET = 48;
    private static final int ROW_SPACING = 32;
    private static final int MAX_VISIBLE_CAP = 5;

    private final AnnounceTile announceTile;
    private final Screen parent;
    private final Text screenTitle;
    private final Callback callback;
    private List<AnnouncementEntry> workingEntries;
    private List<String> availableJsonFiles;
    private List<ButtonWidget> entryButtons;
    private List<TextFieldWidget> delayFields;
    private ButtonWidget addButton;
    private ButtonWidget saveButton;
    private ButtonWidget cancelButton;
    private boolean draggingScrollbar = false;
    private int scrollOffset = 0;

    public interface Callback {
        void onSave(List<AnnouncementEntry> entries);
    }

    private int[] calculatePanelDimensions() {
        int margin = 20;
        int availableWidth = Math.max(280, width - margin * 2);
        int availableHeight = Math.max(180, height - margin * 2);
        int panelWidth = Math.min(width - 12, Math.max(304, Math.min(400, availableWidth)));
        int panelHeight = Math.min(450, availableHeight);
        int panelX = (width - panelWidth) / 2;
        int panelY = (height - panelHeight) / 2;
        return new int[]{panelX, panelY, panelWidth, panelHeight};
    }

    private int getBottomStartY(int panelY, int panelHeight) {
        return Math.min(this.height - 52, panelY + panelHeight - 54);
    }

    private int getVisibleEntriesCount() {
        int[] panelDims = calculatePanelDimensions();
        int panelY = panelDims[1];
        int panelHeight = panelDims[3];
        int startY = panelY + START_Y_OFFSET;
        int bottomStartY = getBottomStartY(panelY, panelHeight);
        int available = Math.max(ROW_SPACING, bottomStartY - startY - 4);
        return Math.max(1, Math.min(MAX_VISIBLE_CAP, available / ROW_SPACING));
    }

    // Returns [jsonX, jsonWidth, delayX, delayWidth, removeX, removeWidth]
    private int[] computeRowLayout(int panelX, int panelWidth) {
        int removeButtonWidth = 24;
        int delayFieldWidth = 58;
        int elementSpacing = 8;
        int scrollbarReserve = 12;
        int usedWidth = ROW_MARGIN + delayFieldWidth + elementSpacing + removeButtonWidth + elementSpacing + scrollbarReserve + ROW_MARGIN;
        int jsonButtonWidth = Math.max(140, panelWidth - usedWidth);
        int jsonX = panelX + ROW_MARGIN;
        int delayX = jsonX + jsonButtonWidth + elementSpacing;
        int removeX = delayX + delayFieldWidth + elementSpacing;
        return new int[]{jsonX, jsonButtonWidth, delayX, delayFieldWidth, removeX, removeButtonWidth};
    }

    public MultiJsonSelectionScreen(AnnounceTile announceTile, Screen parent, List<AnnouncementEntry> entries, Text screenTitle, Callback callback) {
        super(Text.translatable("gui.easyannouncement.multi_json_selection"));
        this.announceTile = announceTile;
        this.parent = parent;
        this.screenTitle = screenTitle;
        this.callback = callback;
        this.workingEntries = new ArrayList<>();

        for (AnnouncementEntry entry : entries) {
            this.workingEntries.add(entry.copy());
        }

        if (workingEntries.isEmpty()) {
            workingEntries.add(new AnnouncementEntry("", 0));
        }

        loadAvailableJsonFiles();
    }

    public MultiJsonSelectionScreen(AnnounceTile announceTile, Screen parent) {
        this(announceTile, parent, new ArrayList<>(), Text.translatable("gui.easyannouncement.multi_json_selection"), null);
    }

    private void loadAvailableJsonFiles() {
        Set<String> collected = new LinkedHashSet<>();

        try {
            ResourceManager rm = MinecraftClient.getInstance().getResourceManager();
            Set<String> namespaces = rm.getAllNamespaces();

            for (String ns : namespaces) {
                try {
                    Identifier soundsJsonId = new Identifier(ns, "sounds.json");
                    Optional<Resource> resOpt = rm.getResource(soundsJsonId);
                    if (resOpt.isPresent()) {
                        try (InputStream in = resOpt.get().getInputStream();
                             InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                            JsonObject obj = JsonParser.parseReader(reader).getAsJsonObject();
                            parseSoundEvents(ns, obj, "", collected);
                        } catch (Exception ignored) {}
                    }

                    if (ns.equals("minecraft") || ns.equals("mtr")) {
                        for (Identifier id : rm.findResources("sounds", path -> {
                            String pathStr = path.getPath().toLowerCase();
                            return pathStr.endsWith(".ogg") || pathStr.endsWith(".mp3") ||
                                   pathStr.endsWith(".wav") || pathStr.endsWith(".flac");
                        }).keySet()) {
                            if (ns.equals(id.getNamespace())) {
                                String path = id.getPath();
                                String soundName = path.replace("sounds/", "").replaceAll("\\.(ogg|mp3|wav|flac)$", "");
                                collected.add(ns + ":" + soundName);
                            }
                        }
                    }

                    for (Identifier id : rm.findResources("sounds", path -> {
                        String pathStr = path.getPath().toLowerCase();
                        return pathStr.endsWith(".json") && !pathStr.equals("sounds.json");
                    }).keySet()) {
                        if (ns.equals(id.getNamespace())) {
                            String path = id.getPath();
                            String jsonName = path.replace("sounds/", "").replace(".json", "");
                            collected.add(ns + ":" + jsonName);
                        }
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            System.err.println("[EasyAnnouncement] Failed to load sounds: " + e.getMessage());
        }

        availableJsonFiles = new ArrayList<>(collected);
        availableJsonFiles.sort(String::compareToIgnoreCase);
    }

    private void parseSoundEvents(String namespace, JsonObject obj, String prefix, Set<String> target) {
        for (String key : obj.keySet()) {
            JsonElement element = obj.get(key);
            if (element.isJsonPrimitive() || element.isJsonArray()) {
                target.add(namespace + ":" + prefix + key);
            } else if (element.isJsonObject()) {
                JsonObject nestedObj = element.getAsJsonObject();
                if (nestedObj.has("sounds")) {
                    target.add(namespace + ":" + prefix + key);
                } else {
                    parseSoundEvents(namespace, nestedObj, prefix + key + ".", target);
                }
            }
        }
    }

    @Override
    protected void init() {
        this.clearChildren();

        entryButtons = new ArrayList<>();
        delayFields = new ArrayList<>();

        int[] panelDims = calculatePanelDimensions();
        int panelX = panelDims[0];
        int panelY = panelDims[1];
        int panelWidth = panelDims[2];
        int panelHeight = panelDims[3];

        int startY = panelY + START_Y_OFFSET;
        int visibleCount = getVisibleEntriesCount();
        scrollOffset = Math.max(0, Math.min(scrollOffset, Math.max(0, workingEntries.size() - visibleCount)));

        int buttonWidth = Math.min(200, panelWidth - 24);
        int buttonHeight = 20;
        int centerX = this.width / 2 - buttonWidth / 2;

        int[] layout = computeRowLayout(panelX, panelWidth);
        int jsonX = layout[0];
        int jsonButtonWidth = layout[1];
        int delayX = layout[2];
        int delayFieldWidth = layout[3];
        int removeX = layout[4];
        int removeButtonWidth = layout[5];

        for (int i = 0; i < visibleCount && (i + scrollOffset) < workingEntries.size(); i++) {
            final int entryIndex = i + scrollOffset;
            int y = startY + i * ROW_SPACING;

            String displayText = getEntryDisplayText(entryIndex);
            if (textRenderer.getWidth(displayText) > jsonButtonWidth - 10) {
                while (textRenderer.getWidth(displayText + "...") > jsonButtonWidth - 10 && displayText.length() > 1) {
                    displayText = displayText.substring(0, displayText.length() - 1);
                }
                if (displayText.length() > 1) {
                    displayText += "...";
                }
            }

            ButtonWidget jsonButton = ButtonWidget.builder(Text.literal(displayText),
                button -> openJsonSelector(entryIndex)).dimensions(jsonX, y, jsonButtonWidth, buttonHeight).build();
            entryButtons.add(jsonButton);
            addDrawableChild(jsonButton);

            TextFieldWidget delayField = new TextFieldWidget(textRenderer, delayX, y, delayFieldWidth, buttonHeight, Text.literal(""));
            delayField.setMaxLength(5);
            delayField.setText(String.valueOf(getEntryDelay(entryIndex)));
            delayField.setChangedListener(text -> updateEntryDelay(entryIndex, text));
            delayFields.add(delayField);
            addDrawableChild(delayField);

            ButtonWidget removeButton = ButtonWidget.builder(Text.of("×"),
                button -> removeEntry(entryIndex)).dimensions(removeX, y, removeButtonWidth, buttonHeight).build();
            addDrawableChild(removeButton);
        }

        int bottomStartY = getBottomStartY(panelY, panelHeight);
        addButton = ButtonWidget.builder(Text.translatable("gui.easyannouncement.add_entry"),
            button -> addNewEntry()).dimensions(centerX, bottomStartY, buttonWidth, buttonHeight).build();
        addDrawableChild(addButton);

        int halfWidth = (buttonWidth - 8) / 2;
        saveButton = ButtonWidget.builder(Text.translatable("gui.easyannouncement.save"),
            button -> saveAndClose()).dimensions(centerX, bottomStartY + 26, halfWidth, buttonHeight).build();
        addDrawableChild(saveButton);

        cancelButton = ButtonWidget.builder(Text.translatable("gui.easyannouncement.cancel"),
            button -> close()).dimensions(centerX + halfWidth + 8, bottomStartY + 26, halfWidth, buttonHeight).build();
        addDrawableChild(cancelButton);
    }

    private String getEntryDisplayText(int index) {
        if (index >= workingEntries.size()) return "";
        String jsonName = workingEntries.get(index).getJsonName();
        if (jsonName.isEmpty()) {
            return Text.translatable("gui.easyannouncement.select_json").getString();
        }
        return jsonName;
    }

    private int getEntryDelay(int index) {
        if (index >= workingEntries.size()) return 0;
        return workingEntries.get(index).getDelaySeconds();
    }

    private void updateEntryDelay(int index, String text) {
        if (index >= workingEntries.size()) return;
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) {
            workingEntries.get(index).setDelaySeconds(0);
            return;
        }
        try {
            int delay = Integer.parseInt(trimmed);
            workingEntries.get(index).setDelaySeconds(Math.max(0, delay));
        } catch (NumberFormatException ignored) {}
    }

    private void openJsonSelector(int entryIndex) {
        if (entryIndex >= workingEntries.size()) return;
        AnnouncementEntry entry = workingEntries.get(entryIndex);
        String currentJson = entry.getJsonName();

        JsonSelectionScreen jsonSelectionScreen = new JsonSelectionScreen(
            this,
            availableJsonFiles,
            selectedJson -> {
                entry.setJsonName(selectedJson);
                init();
            },
            currentJson
        );
        client.setScreen(jsonSelectionScreen);
    }

    private void addNewEntry() {
        workingEntries.add(new AnnouncementEntry("", 0));
        scrollOffset = Math.max(0, workingEntries.size() - getVisibleEntriesCount());
        init();
    }

    private void removeEntry(int index) {
        if (index >= 0 && index < workingEntries.size()) {
            workingEntries.remove(index);
            int visibleCount = getVisibleEntriesCount();
            scrollOffset = Math.max(0, Math.min(scrollOffset, Math.max(0, workingEntries.size() - visibleCount)));
            init();
        }
    }

    private void saveAndClose() {
        List<AnnouncementEntry> validEntries = workingEntries.stream()
            .filter(entry -> !entry.isEmpty())
            .collect(Collectors.toList());

        if (callback != null) {
            callback.onSave(validEntries);
        }

        close();
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    @Override
    public void close() {
        client.setScreen(parent);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        this.renderBackground(context);

        int[] panelDims = calculatePanelDimensions();
        int panelX = panelDims[0];
        int panelY = panelDims[1];
        int panelWidth = panelDims[2];

        Text displayTitle = screenTitle != null ? screenTitle : title;
        context.drawCenteredTextWithShadow(textRenderer, displayTitle, width / 2, panelY + 10, 0xFFFFFFFF);

        int[] layout = computeRowLayout(panelX, panelWidth);
        int jsonX = layout[0];
        int delayX = layout[2];
        int labelY = panelY + 30;
        context.drawTextWithShadow(textRenderer, Text.translatable("gui.easyannouncement.json_files"), jsonX, labelY, 0xFFCCCCCC);
        context.drawTextWithShadow(textRenderer, Text.translatable("gui.easyannouncement.delay_short"), delayX, labelY, 0xFFCCCCCC);

        int visibleCount = getVisibleEntriesCount();
        if (workingEntries.size() > visibleCount) {
            int startY = panelY + START_Y_OFFSET;
            int trackX = panelX + panelWidth - 10;
            int trackTop = startY;
            int trackHeight = visibleCount * ROW_SPACING - 8;
            int totalItems = workingEntries.size();
            int maxOffset = Math.max(0, totalItems - visibleCount);
            int thumbHeight = Math.max(20, (int) Math.round((double) trackHeight * visibleCount / totalItems));
            int thumbY = trackTop;
            if (maxOffset > 0) {
                thumbY = trackTop + (int) Math.round((double) (trackHeight - thumbHeight) * scrollOffset / maxOffset);
            }
            context.fill(trackX, trackTop, trackX + 4, trackTop + trackHeight, 0xFF444444);
            int thumbColor = draggingScrollbar ? 0xFFCCCCCC : 0xFF888888;
            context.fill(trackX, thumbY, trackX + 4, thumbY + thumbHeight, thumbColor);
        }

        super.render(context, mouseX, mouseY, delta);
    }

    private void setScrollOffset(int newOffset) {
        int maxOffset = Math.max(0, workingEntries.size() - getVisibleEntriesCount());
        int clamped = Math.max(0, Math.min(maxOffset, newOffset));
        if (clamped != scrollOffset) {
            scrollOffset = clamped;
            init();
        }
    }

    private int computeOffsetFromMouseY(double mouseY) {
        int visibleCount = getVisibleEntriesCount();
        int totalItems = workingEntries.size();
        int maxOffset = Math.max(0, totalItems - visibleCount);
        if (maxOffset == 0) return 0;
        int[] panelDims = calculatePanelDimensions();
        int panelY = panelDims[1];
        int trackTop = panelY + START_Y_OFFSET;
        int trackHeight = visibleCount * ROW_SPACING - 8;
        int thumbHeight = Math.max(20, (int) Math.round((double) trackHeight * visibleCount / totalItems));
        double clampedY = Math.max(trackTop, Math.min(mouseY - thumbHeight / 2.0, trackTop + trackHeight - thumbHeight));
        double denom = Math.max(1.0, trackHeight - thumbHeight);
        int offset = (int) Math.round(((clampedY - trackTop) / denom) * maxOffset);
        return Math.max(0, Math.min(maxOffset, offset));
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double amount) {
        if (workingEntries.size() > getVisibleEntriesCount()) {
            int delta = amount > 0 ? -1 : 1;
            setScrollOffset(scrollOffset + delta);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, amount);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        int visibleCount = getVisibleEntriesCount();
        if (workingEntries.size() > visibleCount && button == 0) {
            int[] panelDims = calculatePanelDimensions();
            int panelX = panelDims[0];
            int panelY = panelDims[1];
            int panelWidth = panelDims[2];
            int trackX = panelX + panelWidth - 10;
            int trackTop = panelY + START_Y_OFFSET;
            int trackHeight = visibleCount * ROW_SPACING - 8;
            if (mouseX >= trackX - 3 && mouseX <= trackX + 7 && mouseY >= trackTop && mouseY <= trackTop + trackHeight) {
                draggingScrollbar = true;
                setScrollOffset(computeOffsetFromMouseY(mouseY));
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (draggingScrollbar) {
            setScrollOffset(computeOffsetFromMouseY(mouseY));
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
}
