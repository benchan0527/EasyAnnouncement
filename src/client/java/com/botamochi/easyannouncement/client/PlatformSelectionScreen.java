package com.botamochi.easyannouncement.client;

import com.botamochi.easyannouncement.network.AnnounceSendToClient;
import com.botamochi.easyannouncement.tile.AnnounceTile;
import com.botamochi.easyannouncement.data.AnnouncementEntry;
import mtr.client.ClientData;
import mtr.data.Platform;
import mtr.data.RailwayData;
import mtr.data.Station;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

public class PlatformSelectionScreen extends Screen {
    private final Screen parent;
    private final BlockPos blockPos;
    private List<Platform> platforms;
    private HashSet<Long> selectedPlatforms;
    private int scrollOffset = 0;
    private static final int BUTTON_HEIGHT = 20;
    private static final int BUTTON_SPACING = 5;
    private static final int VISIBLE_BUTTONS = 5;
    private static final int BUTTON_WIDTH = 200;
    private int maxScroll = 0;
    private int listX;
    private int listYStart;
    private int listYOffset;
    private String stationName = "";

    public PlatformSelectionScreen(BlockPos blockPos, List<Long> selectedPlatforms) {
        this(null, blockPos, selectedPlatforms);
    }

    public PlatformSelectionScreen(Screen parent, BlockPos blockPos, List<Long> selectedPlatforms) {
        super(Text.translatable("gui.easyannouncement.platform_selection"));
        this.parent = parent;
        this.blockPos = blockPos;
        this.selectedPlatforms = new HashSet<>(selectedPlatforms); // 初期化
        this.platforms = getPlatforms();
        
        // Get the station name for display
        World world = MinecraftClient.getInstance().world;
        if (world != null) {
            Station station = RailwayData.getStation(ClientData.STATIONS, ClientData.DATA_CACHE, blockPos);
            if (station != null) {
                stationName = cleanMtrText(station.name);
            }
        }
    }

    private List<Platform> getPlatforms() {
        World world = MinecraftClient.getInstance().world;
        if (world == null) {
            return new ArrayList<>();  // 空のリストを返す
        }

        // 駅情報を取得する
        Station station = RailwayData.getStation(ClientData.STATIONS, ClientData.DATA_CACHE, blockPos);
        if (station == null) {
            return new ArrayList<>();  // 駅がnullの場合、空のリストを返す
        }

        // 駅のプラットフォームをリクエストして返す
        return new ArrayList<>(ClientData.DATA_CACHE.requestStationIdToPlatforms(station.id).values());
    }

    @Override
    protected void init() {
        super.init();

        // プラットフォームの選択ボタンを更新
        updateButtons();
    }

    private void updateButtons() {
        this.clearChildren();  // 既存のボタンをクリア

        int x = this.width / 2 - BUTTON_WIDTH / 2;
        int yStart = this.height / 4;
        int yOffset = BUTTON_HEIGHT + BUTTON_SPACING;
        listX = x;
        listYStart = yStart;
        listYOffset = yOffset;
        maxScroll = Math.max(0, platforms.size() - VISIBLE_BUTTONS);

        for (int i = 0; i < VISIBLE_BUTTONS && i + scrollOffset < platforms.size(); i++) {
            Platform platform = platforms.get(i + scrollOffset);
            boolean isSelected = selectedPlatforms.contains(platform.id);
            this.addDrawableChild(new ButtonWidget(x, yStart + i * yOffset, BUTTON_WIDTH, BUTTON_HEIGHT,
                    Text.translatable("gui.easyannouncement.platform").append(" ").append(Text.of(cleanMtrText(platform.name))).append(isSelected ? Text.translatable("gui.easyannouncement.selected") : Text.of("")), button -> {
                if (selectedPlatforms.contains(platform.id)) {
                    selectedPlatforms.remove(platform.id);
                } else {
                    selectedPlatforms.add(platform.id);
                }
                updateButtons();
            }));
        }

        // スクロールボタンの追加
        addScrollButtons(x, yStart, yOffset);

        // 保存 / キャンセルボタン
        int halfWidth = (BUTTON_WIDTH - 6) / 2;
        int actionY = yStart + (VISIBLE_BUTTONS + 1) * yOffset;
        this.addDrawableChild(new ButtonWidget(x, actionY, halfWidth, BUTTON_HEIGHT, Text.translatable("gui.easyannouncement.save"), button -> {
            saveSelectionAndClose();
        }));
        this.addDrawableChild(new ButtonWidget(x + halfWidth + 6, actionY, halfWidth, BUTTON_HEIGHT, Text.translatable("gui.easyannouncement.cancel"), button -> {
            close();
        }));
    }

    private void addScrollButtons(int x, int yStart, int yOffset) {
        // 上スクロールボタン
        if (scrollOffset > 0) {
            this.addDrawableChild(new ButtonWidget(x, yStart - yOffset, BUTTON_WIDTH, BUTTON_HEIGHT, Text.translatable("gui.easyannouncement.scroll_up"), button -> {
                scrollOffset = Math.max(0, scrollOffset - 1);
                updateButtons();
            }));
        }

        // 下スクロールボタン
        if (scrollOffset + VISIBLE_BUTTONS < platforms.size()) {
            this.addDrawableChild(new ButtonWidget(x, yStart + VISIBLE_BUTTONS * yOffset, BUTTON_WIDTH, BUTTON_HEIGHT, Text.translatable("gui.easyannouncement.scroll_down"), button -> {
                scrollOffset = Math.min(platforms.size() - VISIBLE_BUTTONS, scrollOffset + 1);
                updateButtons();
            }));
        }
    }

    private void saveSelectionAndClose() {
        World world = MinecraftClient.getInstance().world;
        if (world != null) {
            BlockEntity blockEntity = world.getBlockEntity(blockPos);
            if (blockEntity instanceof AnnounceTile announceTile) {
                announceTile.setSelectedPlatformIds(new ArrayList<>(selectedPlatforms));
                announceTile.markDirty();
                MainScreen.sendFullConfigPacket(announceTile);
            }
        }
        close();
    }

    @Override
    public void close() {
        if (this.client != null) {
            this.client.setScreen(parent);
        }
    }

    /**
     * Cleans MTR text by removing parentheses, periods, commas, and spaces,
     * then converts to lowercase
     */
    private String cleanMtrText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        
        // Remove (), ., , and spaces, then convert to lowercase
        return text.replaceAll("[(),. ]", "").toLowerCase();
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double amount) {
        if (platforms == null || platforms.isEmpty()) {
            return super.mouseScrolled(mouseX, mouseY, amount);
        }
        int listTop = listYStart - listYOffset;
        int listBottom = listYStart + VISIBLE_BUTTONS * listYOffset;
        int listLeft = listX;
        int listRight = listX + BUTTON_WIDTH;
        if (mouseY >= listTop && mouseY <= listBottom && mouseX >= listLeft && mouseX <= listRight) {
            if (amount < 0) {
                scrollOffset = Math.min(maxScroll, scrollOffset + 1);
            } else if (amount > 0) {
                scrollOffset = Math.max(0, scrollOffset - 1);
            }
            updateButtons();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, amount);
    }

    @Override
    public void render(MatrixStack matrices, int mouseX, int mouseY, float delta) {
        this.renderBackground(matrices);
        
        // Draw station name at the top
        if (!stationName.isEmpty()) {
            drawCenteredText(matrices, this.textRenderer, Text.of(stationName), this.width / 2, this.height / 4 - 35, 0xFFFF00);
        }
        
        drawCenteredText(matrices, this.textRenderer, this.title, this.width / 2, this.height / 4 - 20, 0xFFFFFF);
        super.render(matrices, mouseX, mouseY, delta);

        // draw a simple scrollbar track and thumb to indicate position
        if (platforms != null && platforms.size() > VISIBLE_BUTTONS) {
            int trackX = listX + BUTTON_WIDTH + 6;
            int trackY = listYStart - 2;
            int trackH = VISIBLE_BUTTONS * listYOffset - (listYOffset - BUTTON_HEIGHT);
            fill(matrices, trackX, trackY, trackX + 4, trackY + trackH, 0x55000000);

            // thumb height proportional to visible fraction
            int thumbH = Math.max(12, (int) Math.round(trackH * (VISIBLE_BUTTONS / (double) platforms.size())));
            int thumbY = trackY + (int) Math.round((trackH - thumbH) * (scrollOffset / (double) Math.max(1, maxScroll)));
            fill(matrices, trackX, thumbY, trackX + 4, thumbY + thumbH, 0x99FFFFFF);
        }
    }

    @Override
    public boolean shouldPause() {
        return false;  // この画面を開いている間、ゲームを一時停止させない
    }
}