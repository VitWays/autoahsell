package com.example.autoah;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

public class AutoAhConfig {

    private static final Logger LOGGER = LoggerFactory.getLogger("autoah");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance()
            .getConfigDir()
            .resolve("autoah.json");

    // Cấu hình bán cơ bản
    public String targetItemId = "minecraft:diamond";
    public long sellPrice = 5000L;
    public int actionDelayTicks = 25;
    public int guiTransitionDelayTicks = 15;
    public boolean debugLog = false;

    // Cấu hình quét giá thấp nhất trên /ah
    public boolean autoTrackLowestPrice = true;
    public String priceTrackSource = "api"; // "api" hoặc "gui"
    public boolean autoSortLowestPrice = true;
    public boolean scalePriceByStack = true;
    public boolean skipOwnListings = true;
    public long undercutAmount = 100L;
    public long minSellPrice = 1000L;
    public double buyerTaxPercent = 2.0; // DonutSMP áp dụng thuế người mua 2%
    public int priceTrackIntervalSeconds = 60;

    // Cấu hình DonutSMP Public API
    public String donutApiBaseUrl = "https://api.donutsmp.net";
    public String donutApiKey = "";
    public String donutApiAuthPrefix = "Bearer "; // Đặt "" nếu endpoint nhận key không có "Bearer "
    public int donutApiMaxPages = 3;
    public int donutApiPageDelayMs = 250; // Giữ khoảng cách request tránh vượt 250 req/phút
    public boolean donutApiSendFilterBody = false; // Bật true nếu muốn gửi JSON body search/sort trong GET
    public String donutApiSortValue = "lowest_price";

    // Lệnh server (không kèm dấu "/")
    public String ordersCommand = "orders";
    public String ahSellPrefix = "ah sell";
    public String ahSearchPrefix = "ah";
    public String ahSearchQuery = ""; // Để trống sẽ tự lấy theo tên vật phẩm

    // Từ khóa nhận diện nút / lore (viết thường)
    public String confirmKeyword = "confirm";
    public String yourOrdersKeyword = "your orders";
    public String collectKeyword = "collect";
    public String sortButtonKeyword = "sort";
    public String filterButtonKeyword = "filter";
    public String lowestPriceKeyword = "lowest";
    public String sellerKeyword = "seller";

    public static AutoAhConfig load() {
        AutoAhConfig config = new AutoAhConfig();

        if (Files.exists(CONFIG_PATH)) {
            try (Reader reader = Files.newBufferedReader(CONFIG_PATH, StandardCharsets.UTF_8)) {
                AutoAhConfig loaded = GSON.fromJson(reader, AutoAhConfig.class);
                if (loaded != null) {
                    config = loaded;
                }
            } catch (IOException | JsonParseException e) {
                LOGGER.warn("Khong the doc file cau hinh {}, su dung gia tri mac dinh.", CONFIG_PATH, e);
            }
            config.sanitize();
        } else {
            config.sanitize();
            config.save();
        }

        return config;
    }

    public void save() {
        sanitize();
        try {
            Path parent = CONFIG_PATH.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (Writer writer = Files.newBufferedWriter(CONFIG_PATH, StandardCharsets.UTF_8)) {
                GSON.toJson(this, writer);
            }
        } catch (IOException e) {
            LOGGER.error("Khong the luu file cau hinh {}.", CONFIG_PATH, e);
        }
    }

    public boolean usesApiPriceTracking() {
        return "api".equalsIgnoreCase(priceTrackSource);
    }

    public Item getTargetItem() {
        Identifier id = Identifier.tryParse(targetItemId);
        if (id != null && BuiltInRegistries.ITEM.containsKey(id)) {
            Item item = BuiltInRegistries.ITEM.getValue(id);
            if (item != Items.AIR) {
                return item;
            }
        }
        return Items.DIAMOND;
    }

    public void setTargetItem(Item item) {
        if (item != null && item != Items.AIR) {
            this.targetItemId = BuiltInRegistries.ITEM.getKey(item).toString();
        }
    }

    public String getEffectiveSearchQuery() {
        if (ahSearchQuery != null && !ahSearchQuery.isBlank()) {
            return ahSearchQuery.trim();
        }
        return BuiltInRegistries.ITEM.getKey(getTargetItem()).getPath().replace('_', ' ');
    }

    public Path getConfigPath() {
        return CONFIG_PATH;
    }

    private void sanitize() {
        if (targetItemId == null || targetItemId.isBlank()) {
            targetItemId = "minecraft:diamond";
        } else {
            Identifier id = Identifier.tryParse(targetItemId.trim());
            if (id == null || !BuiltInRegistries.ITEM.containsKey(id) || BuiltInRegistries.ITEM.getValue(id) == Items.AIR) {
                targetItemId = "minecraft:diamond";
            } else {
                targetItemId = id.toString();
            }
        }

        if (sellPrice < 1L) sellPrice = 1L;
        if (undercutAmount < 0L) undercutAmount = 0L;
        if (minSellPrice < 1L) minSellPrice = 1L;
        buyerTaxPercent = Math.max(0.0, Math.min(50.0, buyerTaxPercent));
        priceTrackIntervalSeconds = Math.max(10, Math.min(3600, priceTrackIntervalSeconds));
        actionDelayTicks = Math.max(5, Math.min(200, actionDelayTicks));
        guiTransitionDelayTicks = Math.max(5, Math.min(100, guiTransitionDelayTicks));

        if (!"api".equalsIgnoreCase(priceTrackSource) && !"gui".equalsIgnoreCase(priceTrackSource)) {
            priceTrackSource = "api";
        } else {
            priceTrackSource = priceTrackSource.trim().toLowerCase(Locale.ROOT);
        }

        if (donutApiBaseUrl == null || donutApiBaseUrl.isBlank()) {
            donutApiBaseUrl = "https://api.donutsmp.net";
        } else {
            donutApiBaseUrl = donutApiBaseUrl.trim();
            while (donutApiBaseUrl.endsWith("/")) {
                donutApiBaseUrl = donutApiBaseUrl.substring(0, donutApiBaseUrl.length() - 1);
            }
        }
        if (donutApiKey == null) donutApiKey = "";
        else donutApiKey = donutApiKey.trim();

        if (donutApiAuthPrefix == null) donutApiAuthPrefix = "Bearer ";
        donutApiMaxPages = Math.max(1, Math.min(10, donutApiMaxPages));
        donutApiPageDelayMs = Math.max(100, Math.min(5000, donutApiPageDelayMs));
        if (donutApiSortValue == null || donutApiSortValue.isBlank()) donutApiSortValue = "lowest_price";

        ordersCommand = normalizeCommand(ordersCommand, "orders");
        ahSellPrefix = normalizeCommand(ahSellPrefix, "ah sell");
        ahSearchPrefix = normalizeCommand(ahSearchPrefix, "ah");
        if (ahSearchQuery == null) ahSearchQuery = "";

        confirmKeyword = normalizeKeyword(confirmKeyword, "confirm");
        yourOrdersKeyword = normalizeKeyword(yourOrdersKeyword, "your orders");
        collectKeyword = normalizeKeyword(collectKeyword, "collect");
        sortButtonKeyword = normalizeKeyword(sortButtonKeyword, "sort");
        filterButtonKeyword = normalizeKeyword(filterButtonKeyword, "filter");
        lowestPriceKeyword = normalizeKeyword(lowestPriceKeyword, "lowest");
        sellerKeyword = normalizeKeyword(sellerKeyword, "seller");
    }

    private String normalizeCommand(String value, String fallback) {
        if (value == null || value.isBlank()) return fallback;
        String trimmed = value.trim();
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1).trim();
        }
        return trimmed.isEmpty() ? fallback : trimmed;
    }

    private String normalizeKeyword(String value, String fallback) {
        if (value == null || value.isBlank()) return fallback;
        return value.trim().toLowerCase(Locale.ROOT);
    }
}
