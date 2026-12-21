package com.botamochi.easyannouncement.client;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public class JsonSelectionScreen extends Screen {
    private static final int ITEM_SPACING = 26;
    private static final int MAX_VISIBLE_ITEMS = 8;

    private final Screen parent;
    private final List<String> allJsonFiles;
    private final Consumer<String> onJsonSelected;
    private final String currentSelection;

    private List<String> filteredJsonFiles;
    private TextFieldWidget searchField;
    private List<ButtonWidget> jsonButtons;
    private ButtonWidget cancelButton;
    private boolean draggingScrollbar = false;
    private String searchText = "";
    private int scrollOffset = 0;
    private boolean initialScrollApplied = false;

    public JsonSelectionScreen(Screen parent, List<String> availableJsonFiles,
                               Consumer<String> onJsonSelected, String currentSelection) {
        super(Text.translatable("gui.easyannouncement.select_json"));
        this.parent = parent;
        this.allJsonFiles = new ArrayList<>(availableJsonFiles);
        this.onJsonSelected = onJsonSelected;
        this.currentSelection = currentSelection != null ? currentSelection : "";
        this.filteredJsonFiles = new ArrayList<>(allJsonFiles);
    }

    private int getButtonWidth() {
        return Math.min(280, Math.max(160, this.width - 40));
    }

    private int getSearchY() {
        return Math.max(28, Math.min(44, this.height / 9));
    }

    private int getListStartY() {
        return getSearchY() + 30;
    }

    private int getBottomY() {
        return this.height - 26;
    }

    private int getVisibleItemCount() {
        int availableHeight = Math.max(ITEM_SPACING, getBottomY() - getListStartY() - 8);
        return Math.max(1, Math.min(MAX_VISIBLE_ITEMS, availableHeight / ITEM_SPACING));
    }

    private String formatButtonLabel(String jsonName, int maxWidth) {
        String base = jsonName.isEmpty() ? Text.translatable("gui.easyannouncement.empty").getString() : jsonName;
        String suffix = (!currentSelection.isEmpty() && jsonName.equals(currentSelection))
            ? Text.translatable("gui.easyannouncement.selected").getString()
            : "";
        int suffixW = textRenderer.getWidth(suffix);
        int availBase = Math.max(20, maxWidth - suffixW);
        if (textRenderer.getWidth(base) > availBase) {
            String trimmed = base;
            while (trimmed.length() > 1 && textRenderer.getWidth(trimmed + "...") > availBase) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            base = trimmed + "...";
        }
        return base + suffix;
    }

    @Override
    protected void init() {
        this.clearChildren();
        jsonButtons = new ArrayList<>();

        int buttonWidth = getButtonWidth();
        int buttonHeight = 20;
        int x = this.width / 2 - buttonWidth / 2;
        int yStart = getSearchY();
        int listStartY = getListStartY();
        int visibleCount = getVisibleItemCount();

        if (!initialScrollApplied && searchText.isEmpty() && !currentSelection.isEmpty()) {
            int idx = filteredJsonFiles.indexOf(currentSelection);
            if (idx >= 0) {
                scrollOffset = Math.max(0, idx - visibleCount / 2);
            }
            initialScrollApplied = true;
        }
        scrollOffset = Math.max(0, Math.min(scrollOffset, Math.max(0, filteredJsonFiles.size() - visibleCount)));

        searchField = new TextFieldWidget(textRenderer, x, yStart, buttonWidth, buttonHeight,
            Text.translatable("gui.easyannouncement.search"));
        searchField.setText(searchText);
        searchField.setMaxLength(256);
        searchField.setChangedListener(this::onSearchChanged);
        addDrawableChild(searchField);

        for (int i = 0; i < visibleCount && (i + scrollOffset) < filteredJsonFiles.size(); i++) {
            final int fileIndex = i + scrollOffset;
            String jsonName = filteredJsonFiles.get(fileIndex);
            int y = listStartY + i * ITEM_SPACING;
            String displayText = formatButtonLabel(jsonName, buttonWidth - 12);
            ButtonWidget jsonButton = ButtonWidget.builder(Text.literal(displayText), button -> selectJson(jsonName))
                .dimensions(x, y, buttonWidth, buttonHeight).build();

            jsonButtons.add(jsonButton);
            addDrawableChild(jsonButton);
        }

        int bottomY = getBottomY();
        int halfWidth = (buttonWidth - 6) / 2;

        ButtonWidget clearButton = ButtonWidget.builder(Text.translatable("gui.easyannouncement.clear"), button -> clearSearch())
            .dimensions(x, bottomY, halfWidth, buttonHeight).build();
        addDrawableChild(clearButton);

        cancelButton = ButtonWidget.builder(Text.translatable("gui.easyannouncement.cancel"), button -> close())
            .dimensions(x + halfWidth + 6, bottomY, halfWidth, buttonHeight).build();
        addDrawableChild(cancelButton);

        setFocused(searchField);
    }

    private void refreshJsonButtons() {
        if (searchField == null) return;

        if (jsonButtons != null) {
            for (ButtonWidget btn : jsonButtons) {
                this.remove(btn);
            }
            jsonButtons.clear();
        } else {
            jsonButtons = new ArrayList<>();
        }

        int buttonWidth = getButtonWidth();
        int buttonHeight = 20;
        int x = this.width / 2 - buttonWidth / 2;
        int listStartY = getListStartY();
        int visibleCount = getVisibleItemCount();
        scrollOffset = Math.max(0, Math.min(scrollOffset, Math.max(0, filteredJsonFiles.size() - visibleCount)));

        for (int i = 0; i < visibleCount && (i + scrollOffset) < filteredJsonFiles.size(); i++) {
            final int fileIndex = i + scrollOffset;
            String jsonName = filteredJsonFiles.get(fileIndex);
            int y = listStartY + i * ITEM_SPACING;
            String displayText = formatButtonLabel(jsonName, buttonWidth - 12);
            ButtonWidget jsonButton = ButtonWidget.builder(Text.literal(displayText), button -> selectJson(jsonName))
                .dimensions(x, y, buttonWidth, buttonHeight).build();
            jsonButtons.add(jsonButton);
            addDrawableChild(jsonButton);
        }

        setFocused(searchField);
    }

    private void onSearchChanged(String searchText) {
        this.searchText = searchText;
        if (searchText.trim().isEmpty()) {
            filteredJsonFiles = new ArrayList<>(allJsonFiles);
        } else {
            String lowerSearch = searchText.toLowerCase().trim();
            filteredJsonFiles = allJsonFiles.stream()
                .filter(jsonName -> jsonName.toLowerCase().contains(lowerSearch))
                .collect(Collectors.toList());
        }
        scrollOffset = 0;
        refreshJsonButtons();
    }

    private void clearSearch() {
        searchText = "";
        searchField.setText("");
        onSearchChanged("");
    }

    private void selectJson(String jsonName) {
        onJsonSelected.accept(jsonName);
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
        context.drawCenteredTextWithShadow(textRenderer, title, width / 2, 12, 0xFFFFFF);

        int visibleCount = getVisibleItemCount();
        int totalItems = filteredJsonFiles.size();
        if (totalItems == 0) {
            context.drawCenteredTextWithShadow(
                textRenderer,
                Text.translatable("gui.easyannouncement.no_search_results"),
                this.width / 2,
                getListStartY() + 16,
                0xFFAAAAAA
            );
        } else if (totalItems > visibleCount) {
            int buttonWidth = getButtonWidth();
            int x = this.width / 2 - buttonWidth / 2;
            int listStartY = getListStartY();
            int trackX = x + buttonWidth + 6;
            int trackTop = listStartY;
            int trackHeight = visibleCount * ITEM_SPACING - 6;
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
        int maxOffset = Math.max(0, filteredJsonFiles.size() - getVisibleItemCount());
        int clamped = Math.max(0, Math.min(maxOffset, newOffset));
        if (clamped != scrollOffset) {
            scrollOffset = clamped;
            refreshJsonButtons();
        }
    }

    private int computeOffsetFromMouseY(double mouseY) {
        int visibleCount = getVisibleItemCount();
        int totalItems = filteredJsonFiles.size();
        int maxOffset = Math.max(0, totalItems - visibleCount);
        if (maxOffset == 0) return 0;
        int trackTop = getListStartY();
        int trackHeight = visibleCount * ITEM_SPACING - 6;
        int thumbHeight = Math.max(20, (int) Math.round((double) trackHeight * visibleCount / totalItems));
        double clampedY = Math.max(trackTop, Math.min(mouseY - thumbHeight / 2.0, trackTop + trackHeight - thumbHeight));
        double denom = Math.max(1.0, trackHeight - thumbHeight);
        int offset = (int) Math.round(((clampedY - trackTop) / denom) * maxOffset);
        return Math.max(0, Math.min(maxOffset, offset));
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double amount) {
        if (filteredJsonFiles.size() > getVisibleItemCount()) {
            int delta = amount > 0 ? -1 : 1;
            setScrollOffset(scrollOffset + delta);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, amount);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        int visibleCount = getVisibleItemCount();
        if (filteredJsonFiles.size() > visibleCount && button == 0) {
            int buttonWidth = getButtonWidth();
            int x = this.width / 2 - buttonWidth / 2;
            int trackX = x + buttonWidth + 6;
            int trackTop = getListStartY();
            int trackHeight = visibleCount * ITEM_SPACING - 6;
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
        if (draggingScrollbar && button == 0) {
            setScrollOffset(computeOffsetFromMouseY(mouseY));
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        draggingScrollbar = false;
        return super.mouseReleased(mouseX, mouseY, button);
    }
}
