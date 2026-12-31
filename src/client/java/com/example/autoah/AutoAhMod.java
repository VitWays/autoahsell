package com.example.autoah;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.commands.arguments.item.ItemArgument;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import org.lwjgl.glfw.GLFW;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AutoAhMod implements ClientModInitializer {

    private static final Item CONFIRM_BUTTON_ITEM = Items.LIME_STAINED_GLASS_PANE;
    private static final Item YOUR_ORDERS_BUTTON_ITEM = Items.CHEST;
    private static final Item SORT_BUTTON_FALLBACK_1 = Items.HOPPER;
    private static final Item SORT_BUTTON_FALLBACK_2 = Items.CAULDRON;

    private static final Pattern KEYWORD_PRICE_PATTERN = Pattern.compile(
            "(?:price|cost|bin|gia)\\s*[:\\-]?\\s*\\$?\\s*([0-9]{1,3}(?:,[0-9]{3})+(?:\\.[0-9]+)?|[0-9]+(?:\\.[0-9]+)?)\\s*([kmb])?(?![a-z])"
    );
    private static final Pattern DOLLAR_PATTERN = Pattern.compile(
            "\\$\\s*([0-9]{1,3}(?:,[0-9]{3})+(?:\\.[0-9]+)?|[0-9]+(?:\\.[0-9]+)?)\\s*([kmb])?(?![a-z])"
    );

    private enum State {
        CHECK_INVENTORY,
        OPEN_AH_SEARCH,
        SCAN_AH_LOWEST,
        SELL_ITEM,
        WAIT_CONFIRM_GUI,
        OPEN_ORDERS,
        CLICK_YOUR_ORDERS,
        SELECT_OWN_ORDER,
        COLLECT_ORDER_ITEMS
    }

    private static KeyMapping toggleKey;
    private AutoAhConfig config;
    private DonutApiClient apiClient;
    private boolean enabled = false;
    private boolean manualTrackOnly = false;
    private State currentState = State.CHECK_INVENTORY;

    private int tickCooldown = 0;
    private int guiWaitTicks = 0;
    private int lastContainerId = -1;
    private String lastScreenTitle = "";

    private boolean clickedCollectButton = false;
    private int previousInvCount = -1;
    private int stalledCollectAttempts = 0;

    private boolean sortCompleted = false;
    private int sortClickAttempts = 0;
    private double trackedLowestUnitPrice = -1.0;
    private long trackedLowestListingPrice = -1L;
    private int trackedLowestStackCount = 1;
    private long trackedPriceTimestamp = 0L;
    private String lastTrackedSource = "";
    private long nextApiRetryAtMs = 0L;

    @Override
    public void onInitializeClient() {
        config = AutoAhConfig.load();
        apiClient = new DonutApiClient();

        KeyMapping.Category autoAhCategory = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("autoah", "main"));
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.autoah.toggle",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_K,
                autoAhCategory
        ));

        registerCommands();
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    // ==================== LỆNH CLIENT (/autoah) ====================

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("autoah")
                    .executes(context -> {
                        context.getSource().sendFeedback(buildStatusText());
                        return 1;
                    })
                    .then(ClientCommandManager.literal("status")
                            .executes(context -> {
                                context.getSource().sendFeedback(buildStatusText());
                                return 1;
                            })
                    )
                    .then(ClientCommandManager.literal("toggle")
                            .executes(context -> {
                                toggleMod(context.getSource().getClient(), false);
                                return 1;
                            })
                    )
                    .then(ClientCommandManager.literal("track")
                            .executes(context -> startManualTrack(context.getSource().getClient()))
                    )
                    .then(ClientCommandManager.literal("check")
                            .executes(context -> startManualTrack(context.getSource().getClient()))
                    )
                    .then(ClientCommandManager.literal("autotrack")
                            .executes(context -> {
                                config.autoTrackLowestPrice = !config.autoTrackLowestPrice;
                                config.save();
                                String s = config.autoTrackLowestPrice ? "§aBẬT" : "§cTẮT";
                                context.getSource().sendFeedback(Component.literal(
                                        "§6[AutoAH] §fTự động track giá thấp nhất khi bán: " + s
                                ));
                                return 1;
                            })
                    )
                    .then(ClientCommandManager.literal("source")
                            .then(ClientCommandManager.literal("api")
                                    .executes(context -> {
                                        config.priceTrackSource = "api";
                                        config.save();
                                        nextApiRetryAtMs = 0L;
                                        context.getSource().sendFeedback(Component.literal(
                                                "§6[AutoAH] §fNguồn tra giá: §bDonutSMP Public API"
                                        ));
                                        return 1;
                                    })
                            )
                            .then(ClientCommandManager.literal("gui")
                                    .executes(context -> {
                                        config.priceTrackSource = "gui";
                                        config.save();
                                        context.getSource().sendFeedback(Component.literal(
                                                "§6[AutoAH] §fNguồn tra giá: §eQuét GUI /ah"
                                        ));
                                        return 1;
                                    })
                            )
                    )
                    .then(ClientCommandManager.literal("apikey")
                            .then(ClientCommandManager.argument("key", StringArgumentType.greedyString())
                                    .executes(context -> {
                                        config.donutApiKey = StringArgumentType.getString(context, "key").trim();
                                        config.save();
                                        nextApiRetryAtMs = 0L;
                                        context.getSource().sendFeedback(Component.literal(
                                                "§6[AutoAH] §fĐã lưu API key: §e" + maskSecret(config.donutApiKey)
                                                        + " §7(không chia sẻ file config/autoah.json)"
                                        ));
                                        return 1;
                                    })
                            )
                    )
                    .then(ClientCommandManager.literal("apipages")
                            .then(ClientCommandManager.argument("pages", IntegerArgumentType.integer(1, 10))
                                    .executes(context -> {
                                        config.donutApiMaxPages = IntegerArgumentType.getInteger(context, "pages");
                                        config.save();
                                        context.getSource().sendFeedback(Component.literal(
                                                "§6[AutoAH] §fSố trang API quét tối đa: §e" + config.donutApiMaxPages
                                        ));
                                        return 1;
                                    })
                            )
                    )
                    .then(ClientCommandManager.literal("reload")
                            .executes(context -> {
                                String oldItem = config.targetItemId;
                                config = AutoAhConfig.load();
                                if (!config.targetItemId.equals(oldItem)) {
                                    resetPriceCache();
                                }
                                nextApiRetryAtMs = 0L;
                                resetState();
                                context.getSource().sendFeedback(Component.literal(
                                        "§6[AutoAH] §fĐã nạp lại cấu hình từ §e" + config.getConfigPath().getFileName()
                                ));
                                context.getSource().sendFeedback(buildStatusText());
                                return 1;
                            })
                    )
                    .then(ClientCommandManager.literal("item")
                            .then(ClientCommandManager.literal("hand")
                                    .executes(context -> {
                                        var player = context.getSource().getPlayer();
                                        ItemStack held = player.getMainHandItem();
                                        if (held.isEmpty()) {
                                            context.getSource().sendError(Component.literal("§c[AutoAH] Bạn chưa cầm vật phẩm nào trên tay chính."));
                                            return 0;
                                        }
                                        config.setTargetItem(held.getItem());
                                        config.save();
                                        resetPriceCache();
                                        resetState();
                                        context.getSource().sendFeedback(Component.literal(
                                                "§6[AutoAH] §fĐã lưu vật phẩm mục tiêu: §b" + config.targetItemId
                                        ));
                                        return 1;
                                    })
                            )
                            .then(ClientCommandManager.argument("item", ItemArgument.item(registryAccess))
                                    .executes(context -> {
                                        ItemInput arg = context.getArgument("item", ItemInput.class);
                                        Item chosen = arg.getItem();
                                        if (chosen == Items.AIR) {
                                            context.getSource().sendError(Component.literal("§c[AutoAH] Không thể đặt vật phẩm là minecraft:air."));
                                            return 0;
                                        }
                                        config.setTargetItem(chosen);
                                        config.save();
                                        resetPriceCache();
                                        resetState();
                                        context.getSource().sendFeedback(Component.literal(
                                                "§6[AutoAH] §fĐã lưu vật phẩm mục tiêu: §b" + config.targetItemId
                                        ));
                                        return 1;
                                    })
                            )
                    )
                    .then(ClientCommandManager.literal("price")
                            .then(ClientCommandManager.argument("amount", LongArgumentType.longArg(1L))
                                    .executes(context -> {
                                        config.sellPrice = LongArgumentType.getLong(context, "amount");
                                        config.save();
                                        context.getSource().sendFeedback(Component.literal(
                                                "§6[AutoAH] §fĐã lưu giá bán cố định: §a$" + formatMoney(config.sellPrice)
                                        ));
                                        return 1;
                                    })
                            )
                    )
                    .then(ClientCommandManager.literal("undercut")
                            .then(ClientCommandManager.argument("amount", LongArgumentType.longArg(0L))
                                    .executes(context -> {
                                        config.undercutAmount = LongArgumentType.getLong(context, "amount");
                                        config.save();
                                        context.getSource().sendFeedback(Component.literal(
                                                "§6[AutoAH] §fĐã lưu undercut: §e$" + formatMoney(config.undercutAmount)
                                        ));
                                        return 1;
                                    })
                            )
                    )
                    .then(ClientCommandManager.literal("minprice")
                            .then(ClientCommandManager.argument("amount", LongArgumentType.longArg(1L))
                                    .executes(context -> {
                                        config.minSellPrice = LongArgumentType.getLong(context, "amount");
                                        config.save();
                                        context.getSource().sendFeedback(Component.literal(
                                                "§6[AutoAH] §fĐã lưu giá sàn tối thiểu: §c$" + formatMoney(config.minSellPrice)
                                        ));
                                        return 1;
                                    })
                            )
                    )
                    .then(ClientCommandManager.literal("interval")
                            .then(ClientCommandManager.argument("seconds", IntegerArgumentType.integer(10, 3600))
                                    .executes(context -> {
                                        config.priceTrackIntervalSeconds = IntegerArgumentType.getInteger(context, "seconds");
                                        config.save();
                                        context.getSource().sendFeedback(Component.literal(
                                                "§6[AutoAH] §fChu kỳ quét giá AH: §e" + config.priceTrackIntervalSeconds + " giây"
                                        ));
                                        return 1;
                                    })
                            )
                    )
                    .then(ClientCommandManager.literal("tax")
                            .then(ClientCommandManager.argument("percent", DoubleArgumentType.doubleArg(0.0, 50.0))
                                    .executes(context -> {
                                        config.buyerTaxPercent = DoubleArgumentType.getDouble(context, "percent");
                                        config.save();
                                        context.getSource().sendFeedback(Component.literal(
                                                "§6[AutoAH] §fĐã lưu thuế người mua AH: §e" + config.buyerTaxPercent + "%"
                                        ));
                                        return 1;
                                    })
                            )
                    )
                    .then(ClientCommandManager.literal("delay")
                            .then(ClientCommandManager.argument("ticks", IntegerArgumentType.integer(5, 200))
                                    .executes(context -> {
                                        config.actionDelayTicks = IntegerArgumentType.getInteger(context, "ticks");
                                        config.save();
                                        context.getSource().sendFeedback(Component.literal(
                                                "§6[AutoAH] §fĐã lưu độ trễ hành động: §e" + config.actionDelayTicks + " ticks"
                                        ));
                                        return 1;
                                    })
                            )
                    )
                    .then(ClientCommandManager.literal("debug")
                            .executes(context -> {
                                config.debugLog = !config.debugLog;
                                config.save();
                                String status = config.debugLog ? "§aBẬT" : "§cTẮT";
                                context.getSource().sendFeedback(Component.literal(
                                        "§6[AutoAH] §fChế độ Debug Log: " + status
                                ));
                                return 1;
                            })
                    )
            );
        });
    }

    private int startManualTrack(Minecraft client) {
        if (client.player == null) return 0;

        if (config.usesApiPriceTracking()) {
            return startApiTrack(client, true) ? 1 : 0;
        }

        if (client.player.connection == null) return 0;
        manualTrackOnly = true;
        currentState = State.OPEN_AH_SEARCH;
        tickCooldown = 2;
        guiWaitTicks = 0;
        sortCompleted = false;
        sortClickAttempts = 0;
        client.player.displayClientMessage(Component.literal(
                "§6[AutoAH] §fĐang mở GUI /ah quét giá cho §b" + config.getEffectiveSearchQuery() + "§f..."
        ), false);
        return 1;
    }

    private boolean startApiTrack(Minecraft client, boolean announceStart) {
        if (client.player == null) return false;

        if (config.donutApiKey.isEmpty()) {
            client.player.displayClientMessage(Component.literal(
                    "§c[AutoAH] Chưa đặt API key. Dùng §e/autoah apikey [key] §c(lấy bằng /api) hoặc chuyển §e/autoah source gui§c."
            ), false);
            nextApiRetryAtMs = System.currentTimeMillis() + 30_000L;
            return false;
        }

        if (apiClient.isRequestInFlight()) {
            if (announceStart) {
                client.player.displayClientMessage(Component.literal("§e[AutoAH] Đang có truy vấn API khác chạy, vui lòng chờ."), false);
            }
            return false;
        }

        String requestedItemId = config.targetItemId;
        String ownName = client.player.getName().getString();
        DonutApiClient.ScanParams params = new DonutApiClient.ScanParams(
                config.donutApiBaseUrl,
                config.donutApiKey,
                config.donutApiAuthPrefix,
                requestedItemId,
                config.getEffectiveSearchQuery(),
                ownName,
                config.skipOwnListings,
                config.donutApiSendFilterBody,
                config.donutApiSortValue,
                config.donutApiMaxPages,
                config.donutApiPageDelayMs
        );

        boolean started = apiClient.fetchLowestPriceAsync(params, result ->
                client.execute(() -> handleApiResult(client, requestedItemId, result, announceStart))
        );

        if (started && announceStart) {
            client.player.displayClientMessage(Component.literal(
                    "§6[AutoAH] §fĐang gọi DonutSMP API (" + config.donutApiMaxPages + " trang) cho §b"
                            + requestedItemId + "§f..."
            ), false);
        }
        return started;
    }

    private void handleApiResult(
            Minecraft client,
            String requestedItemId,
            DonutApiClient.ScanResult result,
            boolean announceAlways
    ) {
        if (client.player == null) return;

        if (!requestedItemId.equals(config.targetItemId)) {
            return;
        }

        if (config.debugLog && !result.rawSample().isEmpty()) {
            client.player.displayClientMessage(Component.literal("§7[AutoAH-Debug] Mẫu JSON API: " + result.rawSample()), false);
        }

        if (!result.success()) {
            nextApiRetryAtMs = System.currentTimeMillis() + result.retryAfterSeconds() * 1000L;
            client.player.displayClientMessage(Component.literal("§c[AutoAH] " + result.errorMessage()), false);
            return;
        }

        trackedPriceTimestamp = System.currentTimeMillis();
        nextApiRetryAtMs = 0L;

        if (result.hasMatch()) {
            trackedLowestUnitPrice = result.lowestUnitPrice();
            trackedLowestListingPrice = result.lowestListingPrice();
            trackedLowestStackCount = result.lowestStackCount();
            lastTrackedSource = "API";

            double sellerUnit = stripBuyerTax(trackedLowestUnitPrice);
            long suggestOne = Math.max(config.minSellPrice, Math.round(sellerUnit) - config.undercutAmount);

            client.player.displayClientMessage(Component.literal(
                    "§6[AutoAH] §b[API] §fGiá thấp nhất (§b" + result.matchCount() + "§f listing / "
                            + result.pagesScanned() + " trang, quét " + result.totalListingsScanned() + " mục): "
                            + "§a$" + formatMoney(result.lowestListingPrice()) + "§7 (x" + result.lowestStackCount()
                            + " → §a$" + formatMoney(Math.round(result.lowestUnitPrice())) + "/cái§7)"
                            + " | Đề xuất treo 1 cái: §e$" + formatMoney(suggestOne)
            ), false);
        } else if (announceAlways || config.debugLog) {
            client.player.displayClientMessage(Component.literal(
                    "§e[AutoAH] [API] Không thấy " + requestedItemId + " trong "
                            + result.pagesScanned() + " trang đầu (" + result.totalListingsScanned()
                            + " listing). Tăng /autoah apipages hoặc bật donutApiSendFilterBody trong config."
            ), false);
        }
    }

    private Component buildStatusText() {
        String status = enabled ? "§aĐANG CHẠY" : "§cĐANG TẮT";
        String trackStatus = config.autoTrackLowestPrice ? "§aBẬT" : "§cTẮT";
        String debugStatus = config.debugLog ? "§aBẬT" : "§cTẮT";
        String sourceLabel = config.usesApiPriceTracking()
                ? ("§bAPI §7(Key: " + maskSecret(config.donutApiKey) + ", " + config.donutApiMaxPages + " trang)")
                : "§eGUI /ah";

        String trackedLine;
        if (trackedLowestUnitPrice > 0) {
            long ageSec = Math.max(0L, (System.currentTimeMillis() - trackedPriceTimestamp) / 1000L);
            trackedLine = "§a$" + formatMoney(Math.round(trackedLowestUnitPrice)) + "/cái §7("
                    + lastTrackedSource + ", listing $" + formatMoney(trackedLowestListingPrice)
                    + " x" + trackedLowestStackCount + ", " + ageSec + "s trước)";
        } else {
            trackedLine = "§7Chưa có dữ liệu";
        }

        return Component.literal(
                "§6[AutoAH] §fCấu hình hiện tại:\n"
                        + "§7- Trạng thái: " + status + "\n"
                        + "§7- Vật phẩm: §b" + config.targetItemId + "\n"
                        + "§7- Giá cố định (dự phòng): §a$" + formatMoney(config.sellPrice) + "\n"
                        + "§7- Auto-Track AH: " + trackStatus + " §7| Nguồn: " + sourceLabel + "\n"
                        + "§7- Chu kỳ quét: §e" + config.priceTrackIntervalSeconds + "s"
                        + " §7| Undercut: §e$" + formatMoney(config.undercutAmount)
                        + " §7| Sàn: §c$" + formatMoney(config.minSellPrice) + "\n"
                        + "§7- Thuế người mua AH: §e" + config.buyerTaxPercent + "%\n"
                        + "§7- Giá thấp nhất đã quét: " + trackedLine + "\n"
                        + "§7- Độ trễ: §e" + config.actionDelayTicks + " ticks §7| Debug: " + debugStatus + "\n"
                        + "§7- File cấu hình: §fconfig/" + config.getConfigPath().getFileName()
        );
    }

    private void toggleMod(Minecraft client, boolean overlay) {
        enabled = !enabled;
        manualTrackOnly = false;
        resetState();
        if (client.player != null) {
            String status = enabled ? "§aBẬT" : "§cTẮT";
            String itemPath = BuiltInRegistries.ITEM.getKey(config.getTargetItem()).getPath();
            String mode = config.autoTrackLowestPrice
                    ? ("AutoTrack-" + (config.usesApiPriceTracking() ? "API" : "GUI"))
                    : ("$" + formatMoney(config.sellPrice));
            client.player.displayClientMessage(Component.literal(
                    "§6[AutoAH] §fTrạng thái: " + status + " §7(" + itemPath + " - " + mode + ")"
            ), overlay);
        }
    }

    // ==================== VÒNG LẶP TICK ====================

    private void onClientTick(Minecraft client) {
        if (client.player == null || client.gameMode == null) return;

        while (toggleKey.consumeClick()) {
            toggleMod(client, true);
        }

        if (!enabled && !manualTrackOnly) return;

        if (tickCooldown > 0) {
            tickCooldown--;
            return;
        }

        Item targetItem = config.getTargetItem();

        switch (currentState) {
            case CHECK_INVENTORY -> handleCheckInventory(client, targetItem);
            case OPEN_AH_SEARCH -> handleOpenAhSearch(client);
            case SCAN_AH_LOWEST -> handleScanAhLowest(client, targetItem);
            case SELL_ITEM -> handleSellItem(client);
            case WAIT_CONFIRM_GUI -> handleConfirmGui(client);
            case OPEN_ORDERS -> handleOpenOrder(client);
            case CLICK_YOUR_ORDERS -> handleClickYourOrders(client);
            case SELECT_OWN_ORDER -> handleSelectOwnOrder(client, targetItem);
            case COLLECT_ORDER_ITEMS -> handleCollectOrderItems(client, targetItem);
        }
    }

    private void resetState() {
        currentState = State.CHECK_INVENTORY;
        tickCooldown = 0;
        guiWaitTicks = 0;
        lastContainerId = -1;
        lastScreenTitle = "";
        clickedCollectButton = false;
        previousInvCount = -1;
        stalledCollectAttempts = 0;
        sortCompleted = false;
        sortClickAttempts = 0;
    }

    private void resetPriceCache() {
        trackedLowestUnitPrice = -1.0;
        trackedLowestListingPrice = -1L;
        trackedLowestStackCount = 1;
        trackedPriceTimestamp = 0L;
        lastTrackedSource = "";
        nextApiRetryAtMs = 0L;
    }

    // ==================== TRACK GIÁ THẤP NHẤT (GUI DỰ PHÒNG) ====================

    private boolean shouldRefreshLowestPrice() {
        if (!config.autoTrackLowestPrice) return false;
        if (trackedPriceTimestamp == 0L) return true;
        long elapsedMs = System.currentTimeMillis() - trackedPriceTimestamp;
        return elapsedMs >= config.priceTrackIntervalSeconds * 1000L;
    }

    private void handleOpenAhSearch(Minecraft client) {
        if (client.player.connection == null) {
            finishTrackAndContinue(client, false);
            return;
        }

        if (client.screen != null) {
            client.player.closeContainer();
            tickCooldown = 8;
            return;
        }

        String query = config.getEffectiveSearchQuery();
        String cmd = query.isEmpty() ? config.ahSearchPrefix : (config.ahSearchPrefix + " " + query);
        debug(client, "Mở AH quét giá: /" + cmd);
        client.player.connection.sendCommand(cmd);

        guiWaitTicks = 0;
        sortCompleted = false;
        sortClickAttempts = 0;
        currentState = State.SCAN_AH_LOWEST;
        tickCooldown = config.guiTransitionDelayTicks;
    }

    private void handleScanAhLowest(Minecraft client, Item targetItem) {
        if (!(client.screen instanceof AbstractContainerScreen<?> handledScreen)) {
            if (++guiWaitTicks >= 5) {
                client.player.displayClientMessage(Component.literal("§c[AutoAH] Không mở được menu /" + config.ahSearchPrefix + "."), false);
                trackedPriceTimestamp = System.currentTimeMillis();
                finishTrackAndContinue(client, false);
            } else {
                tickCooldown = 10;
            }
            return;
        }

        AbstractContainerMenu handler = handledScreen.getMenu();
        int containerSlots = Math.max(0, handler.slots.size() - 36);
        String screenTitle = normalizeText(handledScreen.getTitle());
        debug(client, "Quét AH - Title: \"" + screenTitle + "\" | Slots: " + containerSlots);

        if (config.autoSortLowestPrice && !sortCompleted) {
            int sortSlot = findSortButtonSlot(handler, containerSlots);
            if (sortSlot != -1) {
                ItemStack sortStack = handler.getSlot(sortSlot).getItem();
                if (!isLowestPriceSelected(sortStack) && sortClickAttempts < 4) {
                    debug(client, "Click nút Sort/Filter ở slot " + sortSlot + " (lần " + (sortClickAttempts + 1) + ")");
                    sortClickAttempts++;
                    client.gameMode.handleInventoryMouseClick(
                            handler.containerId,
                            sortSlot,
                            0,
                            ClickType.PICKUP,
                            client.player
                    );
                    tickCooldown = config.guiTransitionDelayTicks;
                    return;
                }
            }
            sortCompleted = true;
        }

        int searchLimit = containerSlots >= 18 ? containerSlots - 9 : containerSlots;
        String ownName = client.player.getName().getString().toLowerCase(Locale.ROOT);

        double bestUnit = Double.MAX_VALUE;
        long bestListingPrice = -1L;
        int bestCount = 1;
        int matched = 0;

        for (int i = 0; i < searchLimit; i++) {
            ItemStack stack = handler.getSlot(i).getItem();
            if (stack.isEmpty() || !stack.is(targetItem)) continue;

            if (config.skipOwnListings && isOwnListing(stack, ownName)) {
                debug(client, "Bỏ qua listing của chính mình ở slot " + i);
                continue;
            }

            ParsedPrice parsed = extractPriceFromLore(stack);
            if (parsed == null) continue;

            int count = Math.max(1, stack.getCount());
            double unitPrice = parsed.isPerUnit ? parsed.amount : ((double) parsed.amount / count);
            long listingPrice = parsed.isPerUnit ? Math.round(parsed.amount * count) : parsed.amount;

            matched++;
            if (unitPrice < bestUnit) {
                bestUnit = unitPrice;
                bestListingPrice = listingPrice;
                bestCount = count;
            }
        }

        client.player.closeContainer();
        trackedPriceTimestamp = System.currentTimeMillis();

        if (matched > 0 && bestListingPrice > 0) {
            trackedLowestUnitPrice = bestUnit;
            trackedLowestListingPrice = bestListingPrice;
            trackedLowestStackCount = bestCount;
            lastTrackedSource = "GUI";

            double sellerUnit = stripBuyerTax(bestUnit);
            long suggestOne = Math.max(config.minSellPrice, Math.round(sellerUnit) - config.undercutAmount);

            client.player.displayClientMessage(Component.literal(
                    "§6[AutoAH] §e[GUI] §fGiá thấp nhất AH (§b" + matched + "§f listing): "
                            + "§a$" + formatMoney(bestListingPrice) + "§7 (x" + bestCount
                            + " → §a$" + formatMoney(Math.round(bestUnit)) + "/cái§7)"
                            + " | Đề xuất treo 1 cái: §e$" + formatMoney(suggestOne)
            ), false);
            finishTrackAndContinue(client, true);
        } else {
            client.player.displayClientMessage(Component.literal(
                    "§e[AutoAH] [GUI] Không tìm thấy giá hợp lệ trên trang 1 /"
                            + config.ahSearchPrefix + ". Dùng giá cũ/cố định: $"
                            + formatMoney(config.sellPrice)
            ), false);
            finishTrackAndContinue(client, false);
        }
    }

    private void finishTrackAndContinue(Minecraft client, boolean foundPrice) {
        sortCompleted = false;
        sortClickAttempts = 0;

        if (manualTrackOnly && !enabled) {
            manualTrackOnly = false;
            currentState = State.CHECK_INVENTORY;
            tickCooldown = 5;
            return;
        }

        manualTrackOnly = false;
        currentState = State.CHECK_INVENTORY;
        tickCooldown = foundPrice ? 12 : config.actionDelayTicks;
    }

    private int findSortButtonSlot(AbstractContainerMenu handler, int containerSlots) {
        int navStart = containerSlots >= 9 ? containerSlots - 9 : 0;

        for (int i = navStart; i < containerSlots; i++) {
            ItemStack stack = handler.getSlot(i).getItem();
            if (stack.isEmpty()) continue;
            String name = normalizeText(stack.getHoverName());
            if (name.contains(config.sortButtonKeyword) || name.contains(config.filterButtonKeyword)
                    || name.contains(config.lowestPriceKeyword)) {
                return i;
            }
        }

        for (int i = navStart; i < containerSlots; i++) {
            ItemStack stack = handler.getSlot(i).getItem();
            if (stack.isEmpty()) continue;
            if (stack.is(SORT_BUTTON_FALLBACK_1) || stack.is(SORT_BUTTON_FALLBACK_2)) {
                return i;
            }
        }

        return -1;
    }

    private boolean isLowestPriceSelected(ItemStack stack) {
        String nameNorm = normalizeText(stack.getHoverName());
        if (nameNorm.contains(config.lowestPriceKeyword)) {
            return true;
        }

        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore == null) return false;

        boolean lowestHighlighted = false;
        boolean otherSortHighlighted = false;
        int otherSortCount = 0;

        for (Component line : lore.lines()) {
            String raw = line.getString();
            String norm = normalizeText(line);

            if (norm.contains(config.lowestPriceKeyword)) {
                if (raw.contains("▸") || raw.contains("▶") || raw.contains("►")
                        || raw.contains("»") || raw.contains("●") || raw.contains("•")
                        || raw.contains("✔") || raw.contains("✓") || norm.startsWith(">")) {
                    return true;
                }
                lowestHighlighted = isHighlightedText(line);
            } else if (norm.contains("highest") || norm.contains("recent")
                    || norm.contains("ending") || norm.contains("oldest") || norm.contains("newest")) {
                otherSortCount++;
                if (isHighlightedText(line)) {
                    otherSortHighlighted = true;
                }
            }
        }

        return lowestHighlighted && otherSortCount > 0 && !otherSortHighlighted;
    }

    private boolean isHighlightedText(Component text) {
        if (text.getStyle() != null) {
            if (text.getStyle().isBold()) return true;
            if (text.getStyle().getColor() != null) {
                int rgb = text.getStyle().getColor().getValue();
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                if (g >= 180 && g > r + 40 && g > b + 40) return true;
                if (r >= 200 && g >= 200 && b <= 100) return true;
                if (b >= 200 && g >= 180 && r <= 100) return true;
            }
        }
        for (Component sibling : text.getSiblings()) {
            if (isHighlightedText(sibling)) return true;
        }
        return false;
    }

    private boolean isOwnListing(ItemStack stack, String ownNameLower) {
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore == null) return false;

        for (Component line : lore.lines()) {
            String norm = normalizeText(line);
            if (norm.contains(config.sellerKeyword) && norm.contains(ownNameLower)) {
                return true;
            }
        }
        return false;
    }

    private record ParsedPrice(long amount, boolean isPerUnit) {}

    private ParsedPrice extractPriceFromLore(ItemStack stack) {
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore == null) return null;

        long fallbackUnitPrice = -1L;

        for (Component line : lore.lines()) {
            String norm = normalizeText(line);
            if (norm.isEmpty()) continue;

            if (norm.contains("time") || norm.contains("expire") || norm.contains("left")
                    || norm.contains(config.sellerKeyword)) {
                continue;
            }

            long parsed = parsePriceFromLine(norm);
            if (parsed <= 0) continue;

            if (norm.contains("each") || norm.contains("per item") || norm.contains("/item")) {
                fallbackUnitPrice = parsed;
            } else {
                return new ParsedPrice(parsed, false);
            }
        }

        return fallbackUnitPrice > 0 ? new ParsedPrice(fallbackUnitPrice, true) : null;
    }

    private long parsePriceFromLine(String normLine) {
        Matcher kwMatcher = KEYWORD_PRICE_PATTERN.matcher(normLine);
        if (kwMatcher.find()) {
            return parseNumberWithSuffix(kwMatcher.group(1), kwMatcher.group(2));
        }

        Matcher dollarMatcher = DOLLAR_PATTERN.matcher(normLine);
        if (dollarMatcher.find()) {
            return parseNumberWithSuffix(dollarMatcher.group(1), dollarMatcher.group(2));
        }

        return -1L;
    }

    private long parseNumberWithSuffix(String numberPart, String suffix) {
        try {
            double value = Double.parseDouble(numberPart.replace(",", ""));
            if (suffix != null) {
                switch (suffix.toLowerCase(Locale.ROOT)) {
                    case "k" -> value *= 1_000.0;
                    case "m" -> value *= 1_000_000.0;
                    case "b" -> value *= 1_000_000_000.0;
                    default -> {}
                }
            }
            long rounded = Math.round(value);
            return rounded > 0 ? rounded : -1L;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private double stripBuyerTax(double displayedPrice) {
        if (config.buyerTaxPercent <= 0.0) return displayedPrice;
        return displayedPrice / (1.0 + config.buyerTaxPercent / 100.0);
    }

    private long computeSellPrice(ItemStack handStack) {
        if (config.autoTrackLowestPrice && trackedLowestUnitPrice > 0) {
            double rawPrice;
            if (config.scalePriceByStack) {
                int qty = Math.max(1, handStack.getCount());
                rawPrice = stripBuyerTax(trackedLowestUnitPrice) * qty;
            } else {
                rawPrice = stripBuyerTax(trackedLowestListingPrice);
            }
            long target = Math.round(rawPrice) - config.undercutAmount;
            return Math.max(config.minSellPrice, target);
        }
        return config.sellPrice;
    }

    // ==================== BÁN LÊN AH ====================

    private void handleCheckInventory(Minecraft client, Item item) {
        if (client.screen != null) {
            client.player.closeContainer();
            tickCooldown = 10;
            return;
        }

        if (hasTargetItemInInventory(client, item) && shouldRefreshLowestPrice()) {
            if (config.usesApiPriceTracking()) {
                long now = System.currentTimeMillis();
                if (!apiClient.isRequestInFlight() && now >= nextApiRetryAtMs) {
                    startApiTrack(client, false);
                }
                if (trackedPriceTimestamp == 0L && apiClient.isRequestInFlight()) {
                    tickCooldown = 10;
                    return;
                }
            } else {
                currentState = State.OPEN_AH_SEARCH;
                tickCooldown = 5;
                return;
            }
        }

        for (int i = 0; i < 9; i++) {
            ItemStack stack = client.player.getInventory().getItem(i);
            if (!stack.isEmpty() && stack.is(item)) {
                client.player.getInventory().setSelectedSlot(i);
                currentState = State.SELL_ITEM;
                tickCooldown = 5;
                return;
            }
        }

        for (int i = 9; i < 36; i++) {
            ItemStack stack = client.player.getInventory().getItem(i);
            if (!stack.isEmpty() && stack.is(item)) {
                client.gameMode.handleInventoryMouseClick(
                        client.player.inventoryMenu.containerId,
                        i,
                        0,
                        ClickType.SWAP,
                        client.player
                );
                client.player.getInventory().setSelectedSlot(0);
                currentState = State.SELL_ITEM;
                tickCooldown = 10;
                return;
            }
        }

        currentState = State.OPEN_ORDERS;
        tickCooldown = 5;
    }

    private void handleSellItem(Minecraft client) {
        if (client.player.connection == null) return;

        ItemStack held = client.player.getMainHandItem();
        long finalPrice = computeSellPrice(held);
        String command = config.ahSellPrefix + " " + finalPrice;

        debug(client, "Gửi lệnh: /" + command + " (x" + held.getCount() + ")");
        client.player.connection.sendCommand(command);
        guiWaitTicks = 0;
        currentState = State.WAIT_CONFIRM_GUI;
        tickCooldown = 10;
    }

    private void handleConfirmGui(Minecraft client) {
        if (client.screen instanceof AbstractContainerScreen<?> handledScreen) {
            AbstractContainerMenu handler = handledScreen.getMenu();
            int containerSlots = Math.max(0, handler.slots.size() - 36);

            for (int i = 0; i < containerSlots; i++) {
                ItemStack stack = handler.getSlot(i).getItem();
                if (stack.isEmpty()) continue;

                String itemName = normalizeText(stack.getHoverName());
                if (stack.is(CONFIRM_BUTTON_ITEM) || itemName.contains(config.confirmKeyword)) {
                    debug(client, "Bấm xác nhận AH ở slot " + i);
                    client.gameMode.handleInventoryMouseClick(
                            handler.containerId,
                            i,
                            0,
                            ClickType.PICKUP,
                            client.player
                    );
                    currentState = State.CHECK_INVENTORY;
                    tickCooldown = config.actionDelayTicks;
                    return;
                }
            }
        }

        guiWaitTicks++;
        if (guiWaitTicks >= 4) {
            currentState = State.CHECK_INVENTORY;
            tickCooldown = config.actionDelayTicks;
        } else {
            tickCooldown = 10;
        }
    }

    // ==================== LUỒNG 3 LỚP MENU /ORDERS ====================

    private void handleOpenOrder(Minecraft client) {
        if (client.player.connection == null) return;

        debug(client, "Gửi lệnh: /" + config.ordersCommand);
        client.player.connection.sendCommand(config.ordersCommand);
        guiWaitTicks = 0;
        lastContainerId = -1;
        lastScreenTitle = "";
        currentState = State.CLICK_YOUR_ORDERS;
        tickCooldown = config.guiTransitionDelayTicks;
    }

    private void handleClickYourOrders(Minecraft client) {
        if (!(client.screen instanceof AbstractContainerScreen<?> handledScreen)) {
            if (++guiWaitTicks >= 5) {
                stopWithMessage(client, "§c[AutoAH] Không mở được menu /" + config.ordersCommand + ".");
            } else {
                tickCooldown = 10;
            }
            return;
        }

        AbstractContainerMenu handler = handledScreen.getMenu();
        int containerSlots = Math.max(0, handler.slots.size() - 36);
        String screenTitle = normalizeText(handledScreen.getTitle());
        debug(client, "Lớp 1 - Title: \"" + screenTitle + "\" | Slots: " + containerSlots);

        if (screenTitle.contains(config.yourOrdersKeyword)) {
            lastContainerId = handler.containerId;
            lastScreenTitle = screenTitle;
            guiWaitTicks = 0;
            currentState = State.SELECT_OWN_ORDER;
            tickCooldown = 5;
            return;
        }

        int targetSlot = -1;

        for (int i = 0; i < containerSlots; i++) {
            ItemStack stack = handler.getSlot(i).getItem();
            if (!stack.isEmpty() && normalizeText(stack.getHoverName()).contains(config.yourOrdersKeyword)) {
                targetSlot = i;
                break;
            }
        }

        if (targetSlot == -1 && containerSlots >= 9) {
            for (int i = containerSlots - 9; i < containerSlots; i++) {
                ItemStack stack = handler.getSlot(i).getItem();
                if (!stack.isEmpty() && stack.is(YOUR_ORDERS_BUTTON_ITEM)) {
                    targetSlot = i;
                    break;
                }
            }
        }

        if (targetSlot != -1) {
            debug(client, "Click nút Your Orders tại slot " + targetSlot);
            lastContainerId = handler.containerId;
            lastScreenTitle = screenTitle;
            client.gameMode.handleInventoryMouseClick(
                    handler.containerId,
                    targetSlot,
                    0,
                    ClickType.PICKUP,
                    client.player
            );
            guiWaitTicks = 0;
            currentState = State.SELECT_OWN_ORDER;
            tickCooldown = config.guiTransitionDelayTicks;
        } else if (++guiWaitTicks >= 4) {
            stopWithMessage(client, "§c[AutoAH] Không tìm thấy nút 'Your Orders' trong menu.");
        } else {
            tickCooldown = 10;
        }
    }

    private void handleSelectOwnOrder(Minecraft client, Item item) {
        if (!(client.screen instanceof AbstractContainerScreen<?> handledScreen)) {
            if (++guiWaitTicks >= 5) {
                stopWithMessage(client, "§c[AutoAH] Menu 'Your Orders' đã bị đóng bất ngờ.");
            } else {
                tickCooldown = 10;
            }
            return;
        }

        AbstractContainerMenu handler = handledScreen.getMenu();
        String currentTitle = normalizeText(handledScreen.getTitle());

        if (handler.containerId == lastContainerId && currentTitle.equals(lastScreenTitle) && !currentTitle.contains(config.yourOrdersKeyword)) {
            if (++guiWaitTicks < 5) {
                tickCooldown = 8;
                return;
            }
        }

        int containerSlots = Math.max(0, handler.slots.size() - 36);
        int searchLimit = containerSlots >= 18 ? containerSlots - 9 : containerSlots;
        debug(client, "Lớp 2 - Title: \"" + currentTitle + "\" | Quét 0.." + (searchLimit - 1));

        for (int i = 0; i < searchLimit; i++) {
            ItemStack stack = handler.getSlot(i).getItem();
            if (!stack.isEmpty() && stack.is(item)) {
                debug(client, "Mở đơn hàng khớp vật phẩm tại slot " + i);
                lastContainerId = handler.containerId;
                lastScreenTitle = currentTitle;
                client.gameMode.handleInventoryMouseClick(
                        handler.containerId,
                        i,
                        0,
                        ClickType.PICKUP,
                        client.player
                );
                guiWaitTicks = 0;
                clickedCollectButton = false;
                previousInvCount = countTargetItemsInInventory(client, item);
                stalledCollectAttempts = 0;
                currentState = State.COLLECT_ORDER_ITEMS;
                tickCooldown = config.guiTransitionDelayTicks;
                return;
            }
        }

        client.player.closeContainer();
        stopWithMessage(client, "§e[AutoAH] Không còn đơn hàng nào cho vật phẩm này trong Your Orders.");
    }

    private void handleCollectOrderItems(Minecraft client, Item item) {
        int currentInvCount = countTargetItemsInInventory(client, item);

        if (!hasInventorySpaceFor(client, item)) {
            debug(client, "Kho đồ đã đầy, chuyển sang bán.");
            if (client.screen != null) {
                client.player.closeContainer();
            }
            currentState = State.CHECK_INVENTORY;
            tickCooldown = config.actionDelayTicks;
            return;
        }

        if (!(client.screen instanceof AbstractContainerScreen<?> handledScreen)) {
            if (currentInvCount > 0) {
                currentState = State.CHECK_INVENTORY;
                tickCooldown = config.actionDelayTicks;
            } else if (++guiWaitTicks >= 4) {
                stopWithMessage(client, "§e[AutoAH] Đơn hàng không có vật phẩm để rút.");
            } else {
                tickCooldown = 10;
            }
            return;
        }

        AbstractContainerMenu handler = handledScreen.getMenu();
        int containerSlots = Math.max(0, handler.slots.size() - 36);
        String currentTitle = normalizeText(handledScreen.getTitle());
        debug(client, "Lớp 3 - Title: \"" + currentTitle + "\" | ClickedCollect=" + clickedCollectButton);

        int collectSlot = -1;
        for (int i = 0; i < containerSlots; i++) {
            ItemStack stack = handler.getSlot(i).getItem();
            if (stack.isEmpty()) continue;
            String name = normalizeText(stack.getHoverName());
            if (name.contains(config.collectKeyword) || name.contains("claim")) {
                collectSlot = i;
                break;
            }
        }

        if (collectSlot != -1) {
            if (!clickedCollectButton) {
                debug(client, "Bấm nút Collect tại slot " + collectSlot);
                clickedCollectButton = true;
                previousInvCount = currentInvCount;
                lastContainerId = handler.containerId;
                lastScreenTitle = currentTitle;
                client.gameMode.handleInventoryMouseClick(
                        handler.containerId,
                        collectSlot,
                        0,
                        ClickType.PICKUP,
                        client.player
                );
                tickCooldown = config.guiTransitionDelayTicks;
                return;
            }

            client.player.closeContainer();
            if (currentInvCount > 0) {
                currentState = State.CHECK_INVENTORY;
                tickCooldown = config.actionDelayTicks;
            } else {
                stopWithMessage(client, "§e[AutoAH] Đã bấm Collect nhưng không nhận được thêm vật phẩm.");
            }
            return;
        }

        if (previousInvCount != -1 && currentInvCount == previousInvCount) {
            stalledCollectAttempts++;
        } else {
            stalledCollectAttempts = 0;
        }
        previousInvCount = currentInvCount;

        if (stalledCollectAttempts >= 3) {
            client.player.closeContainer();
            if (currentInvCount > 0) {
                currentState = State.CHECK_INVENTORY;
                tickCooldown = config.actionDelayTicks;
            } else {
                stopWithMessage(client, "§e[AutoAH] Không rút được thêm vật phẩm từ kho order.");
            }
            return;
        }

        for (int i = 0; i < containerSlots; i++) {
            ItemStack stack = handler.getSlot(i).getItem();
            if (!stack.isEmpty() && stack.is(item)) {
                debug(client, "Shift-Click lấy vật phẩm tại slot " + i);
                client.gameMode.handleInventoryMouseClick(
                        handler.containerId,
                        i,
                        0,
                        ClickType.QUICK_MOVE,
                        client.player
                );
                tickCooldown = 8;
                return;
            }
        }

        client.player.closeContainer();
        if (currentInvCount > 0) {
            currentState = State.CHECK_INVENTORY;
            tickCooldown = config.actionDelayTicks;
        } else {
            stopWithMessage(client, "§e[AutoAH] Kho order không còn vật phẩm cần bán.");
        }
    }

    // ==================== HÀM HỖ TRỢ ====================

    private boolean hasTargetItemInInventory(Minecraft client, Item item) {
        for (int i = 0; i < 36; i++) {
            ItemStack stack = client.player.getInventory().getItem(i);
            if (!stack.isEmpty() && stack.is(item)) return true;
        }
        return false;
    }

    private int countTargetItemsInInventory(Minecraft client, Item item) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = client.player.getInventory().getItem(i);
            if (!stack.isEmpty() && stack.is(item)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    private boolean hasInventorySpaceFor(Minecraft client, Item item) {
        for (int i = 0; i < 36; i++) {
            ItemStack stack = client.player.getInventory().getItem(i);
            if (stack.isEmpty()) return true;
            if (stack.is(item) && stack.getCount() < stack.getMaxStackSize()) return true;
        }
        return false;
    }

    private String normalizeText(Component text) {
        if (text == null) return "";
        String stripped = ChatFormatting.stripFormatting(text.getString());
        if (stripped == null) return "";

        StringBuilder sb = new StringBuilder(stripped.length());
        for (char c : stripped.toCharArray()) {
            sb.append(mapSmallCap(c));
        }
        return sb.toString().trim().toLowerCase(Locale.ROOT);
    }

    private char mapSmallCap(char c) {
        return switch (c) {
            case 'ᴀ' -> 'a';
            case 'ʙ' -> 'b';
            case 'ᴄ' -> 'c';
            case 'ᴅ' -> 'd';
            case 'ᴇ' -> 'e';
            case 'ꜰ' -> 'f';
            case 'ɢ' -> 'g';
            case 'ʜ' -> 'h';
            case 'ɪ' -> 'i';
            case 'ᴊ' -> 'j';
            case 'ᴋ' -> 'k';
            case 'ʟ' -> 'l';
            case 'ᴍ' -> 'm';
            case 'ɴ' -> 'n';
            case 'ᴏ' -> 'o';
            case 'ᴘ' -> 'p';
            case 'ǫ' -> 'q';
            case 'ʀ' -> 'r';
            case 'ꜱ', 'ѕ' -> 's';
            case 'ᴛ' -> 't';
            case 'ᴜ' -> 'u';
            case 'ᴠ' -> 'v';
            case 'ᴡ' -> 'w';
            case 'ʏ' -> 'y';
            case 'ᴢ' -> 'z';
            default -> c;
        };
    }

    private String formatMoney(long amount) {
        return String.format(Locale.US, "%,d", amount);
    }

    private String maskSecret(String secret) {
        if (secret == null || secret.isBlank()) return "Chưa đặt";
        if (secret.length() <= 6) return "******";
        return "****" + secret.substring(secret.length() - 4);
    }

    private void stopWithMessage(Minecraft client, String message) {
        enabled = false;
        manualTrackOnly = false;
        resetState();
        if (client.player != null) {
            client.player.displayClientMessage(Component.literal(message), false);
        }
    }

    private void debug(Minecraft client, String msg) {
        if (config.debugLog && client.player != null) {
            client.player.displayClientMessage(Component.literal("§7[AutoAH-Debug] " + msg), false);
        }
    }
}
