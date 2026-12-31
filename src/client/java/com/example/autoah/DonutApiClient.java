package com.example.autoah;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public class DonutApiClient {

    private static final Logger LOGGER = LoggerFactory.getLogger("autoah");
    private static final int EXPECTED_PAGE_SIZE = 44;

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    private final AtomicBoolean requestInFlight = new AtomicBoolean(false);

    public record ScanParams(
            String baseUrl,
            String apiKey,
            String authPrefix,
            String targetItemId,
            String searchQuery,
            String ownPlayerName,
            boolean skipOwnListings,
            boolean sendFilterBody,
            String sortValue,
            int maxPages,
            int pageDelayMs
    ) {}

    public record ScanResult(
            boolean success,
            boolean hasMatch,
            double lowestUnitPrice,
            long lowestListingPrice,
            int lowestStackCount,
            int matchCount,
            int pagesScanned,
            int totalListingsScanned,
            String errorMessage,
            long retryAfterSeconds,
            String rawSample
    ) {}

    private static final class ScanAccumulator {
        double bestUnitPrice = Double.MAX_VALUE;
        long bestListingPrice = -1L;
        int bestStackCount = 1;
        int matchCount = 0;
        int pagesScanned = 0;
        int totalListingsScanned = 0;
        String rawSample = "";

        ScanResult toSuccessResult() {
            boolean found = matchCount > 0 && bestListingPrice > 0;
            return new ScanResult(
                    true,
                    found,
                    found ? bestUnitPrice : -1.0,
                    found ? bestListingPrice : -1L,
                    found ? bestStackCount : 1,
                    matchCount,
                    pagesScanned,
                    totalListingsScanned,
                    "",
                    0L,
                    rawSample
            );
        }

        static ScanResult error(String message, long retryAfterSeconds, int pagesScanned) {
            return new ScanResult(false, false, -1.0, -1L, 1, 0, pagesScanned, 0, message, retryAfterSeconds, "");
        }
    }

    public boolean isRequestInFlight() {
        return requestInFlight.get();
    }

    public boolean fetchLowestPriceAsync(ScanParams params, Consumer<ScanResult> onComplete) {
        if (!requestInFlight.compareAndSet(false, true)) {
            return false;
        }

        ScanAccumulator acc = new ScanAccumulator();
        String normalizedTarget = normalizeItemId(params.targetItemId());
        String ownNameLower = params.ownPlayerName() == null ? "" : params.ownPlayerName().toLowerCase(Locale.ROOT);

        fetchPageRecursive(params, normalizedTarget, ownNameLower, 1, acc)
                .exceptionally(ex -> {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    LOGGER.warn("Loi goi DonutSMP API: {}", cause.getMessage());
                    return ScanAccumulator.error("Lỗi kết nối API: " + cause.getMessage(), 15L, acc.pagesScanned);
                })
                .whenComplete((result, ignored) -> {
                    requestInFlight.set(false);
                    if (result != null) {
                        onComplete.accept(result);
                    }
                });

        return true;
    }

    private CompletableFuture<ScanResult> fetchPageRecursive(
            ScanParams params,
            String normalizedTarget,
            String ownNameLower,
            int page,
            ScanAccumulator acc
    ) {
        HttpRequest request = buildAuctionListRequest(params, page);

        return HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenCompose(response -> {
                    int status = response.statusCode();

                    if (status == 429) {
                        long retryAfter = parseRetryAfterSeconds(response);
                        return CompletableFuture.completedFuture(ScanAccumulator.error(
                                "API giới hạn tốc độ (HTTP 429). Chờ " + retryAfter + "s rồi thử lại.",
                                retryAfter,
                                acc.pagesScanned
                        ));
                    }

                    if (status == 401 || status == 403) {
                        return CompletableFuture.completedFuture(ScanAccumulator.error(
                                "API key không hợp lệ hoặc hết hạn (HTTP " + status + "). Kiểm tra /api và donutApiAuthPrefix.",
                                60L,
                                acc.pagesScanned
                        ));
                    }

                    if (status == 400) {
                        String bodyPreview = truncate(response.body(), 140);
                        return CompletableFuture.completedFuture(ScanAccumulator.error(
                                "HTTP 400 Bad Request (thử đổi donutApiSendFilterBody). Phản hồi: " + bodyPreview,
                                30L,
                                acc.pagesScanned
                        ));
                    }

                    if (status < 200 || status >= 300) {
                        return CompletableFuture.completedFuture(ScanAccumulator.error(
                                "API trả về HTTP " + status + ": " + truncate(response.body(), 120),
                                20L,
                                acc.pagesScanned
                        ));
                    }

                    JsonArray listings = extractListingsArray(response.body());
                    if (listings == null) {
                        return CompletableFuture.completedFuture(ScanAccumulator.error(
                                "Không đọc được danh sách JSON từ API. Mẫu: " + truncate(response.body(), 140),
                                30L,
                                acc.pagesScanned
                        ));
                    }

                    acc.pagesScanned++;
                    acc.totalListingsScanned += listings.size();

                    if (acc.rawSample.isEmpty() && !listings.isEmpty()) {
                        acc.rawSample = truncate(listings.get(0).toString(), 220);
                    }

                    processListings(listings, normalizedTarget, ownNameLower, params.skipOwnListings(), acc);

                    boolean reachedEnd = listings.size() < EXPECTED_PAGE_SIZE;
                    boolean reachedMaxPages = page >= params.maxPages();
                    boolean foundWithServerSort = params.sendFilterBody() && acc.matchCount > 0;

                    if (reachedEnd || reachedMaxPages || foundWithServerSort) {
                        return CompletableFuture.completedFuture(acc.toSuccessResult());
                    }

                    Executor delayExecutor = CompletableFuture.delayedExecutor(
                            params.pageDelayMs(),
                            TimeUnit.MILLISECONDS
                    );

                    return CompletableFuture.completedFuture(null)
                            .thenComposeAsync(
                                    v -> fetchPageRecursive(params, normalizedTarget, ownNameLower, page + 1, acc),
                                    delayExecutor
                            );
                });
    }

    private HttpRequest buildAuctionListRequest(ScanParams params, int page) {
        String url = params.baseUrl() + "/v1/auction/list/" + page;
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("Accept", "application/json")
                .header("User-Agent", "AutoAhMod/1.0");

        if (!params.apiKey().isEmpty()) {
            builder.header("Authorization", params.authPrefix() + params.apiKey());
        }

        if (params.sendFilterBody()) {
            JsonObject body = new JsonObject();
            if (params.searchQuery() != null && !params.searchQuery().isBlank()) {
                body.addProperty("search", params.searchQuery().trim());
            }
            if (params.sortValue() != null && !params.sortValue().isBlank()) {
                body.addProperty("sort", params.sortValue().trim());
            }
            builder.header("Content-Type", "application/json")
                    .method("GET", HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        } else {
            builder.GET();
        }

        return builder.build();
    }

    private JsonArray extractListingsArray(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return null;
        try {
            JsonElement root = JsonParser.parseString(rawJson);
            if (root.isJsonArray()) {
                return root.getAsJsonArray();
            }
            if (root.isJsonObject()) {
                JsonObject obj = root.getAsJsonObject();
                for (String key : new String[]{"result", "results", "items", "auctions", "listings", "data"}) {
                    if (obj.has(key) && obj.get(key).isJsonArray()) {
                        return obj.getAsJsonArray(key);
                    }
                }
            }
        } catch (RuntimeException e) {
            LOGGER.warn("JSON khong hop le tu DonutSMP API: {}", e.getMessage());
        }
        return null;
    }

    private void processListings(
            JsonArray listings,
            String normalizedTarget,
            String ownNameLower,
            boolean skipOwnListings,
            ScanAccumulator acc
    ) {
        for (JsonElement element : listings) {
            if (!element.isJsonObject()) continue;
            JsonObject listing = element.getAsJsonObject();

            if (skipOwnListings && !ownNameLower.isEmpty() && isOwnListing(listing, ownNameLower)) {
                continue;
            }

            String listingItemId = extractItemId(listing);
            if (listingItemId == null || !normalizeItemId(listingItemId).equals(normalizedTarget)) {
                continue;
            }

            long listingPrice = extractLong(listing, "price", "buyout", "cost");
            if (listingPrice <= 0L) continue;

            int count = Math.max(1, extractItemCount(listing));
            double unitPrice = (double) listingPrice / count;

            acc.matchCount++;
            if (unitPrice < acc.bestUnitPrice) {
                acc.bestUnitPrice = unitPrice;
                acc.bestListingPrice = listingPrice;
                acc.bestStackCount = count;
            }
        }
    }

    private boolean isOwnListing(JsonObject listing, String ownNameLower) {
        JsonElement sellerEl = listing.get("seller");
        if (sellerEl == null || sellerEl.isJsonNull()) return false;

        if (sellerEl.isJsonPrimitive()) {
            return ownNameLower.equals(sellerEl.getAsString().trim().toLowerCase(Locale.ROOT));
        }

        if (sellerEl.isJsonObject()) {
            JsonObject sellerObj = sellerEl.getAsJsonObject();
            String sellerName = extractString(sellerObj, "name", "username", "player");
            if (sellerName != null && ownNameLower.equals(sellerName.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private String extractItemId(JsonObject listing) {
        JsonElement itemEl = listing.get("item");
        if (itemEl != null && itemEl.isJsonObject()) {
            String nestedId = extractString(itemEl.getAsJsonObject(), "id", "material", "type", "item_id");
            if (nestedId != null && !nestedId.isBlank()) return nestedId;
        } else if (itemEl != null && itemEl.isJsonPrimitive()) {
            return itemEl.getAsString();
        }
        return extractString(listing, "item_id", "material", "id");
    }

    private int extractItemCount(JsonObject listing) {
        JsonElement itemEl = listing.get("item");
        if (itemEl != null && itemEl.isJsonObject()) {
            long nested = extractLong(itemEl.getAsJsonObject(), "count", "amount", "quantity");
            if (nested > 0 && nested <= 6400) return (int) nested;
        }
        long top = extractLong(listing, "count", "amount", "quantity");
        if (top > 0 && top <= 6400) return (int) top;
        return 1;
    }

    private String extractString(JsonObject obj, String... keys) {
        for (String key : keys) {
            JsonElement el = obj.get(key);
            if (el != null && el.isJsonPrimitive()) {
                return el.getAsString();
            }
        }
        return null;
    }

    private long extractLong(JsonObject obj, String... keys) {
        for (String key : keys) {
            JsonElement el = obj.get(key);
            if (el == null || !el.isJsonPrimitive()) continue;
            JsonPrimitive prim = el.getAsJsonPrimitive();
            try {
                if (prim.isNumber()) {
                    return Math.round(prim.getAsDouble());
                }
                if (prim.isString()) {
                    String cleaned = prim.getAsString().replace(",", "").replace("$", "").trim();
                    return Math.round(Double.parseDouble(cleaned));
                }
            } catch (NumberFormatException ignored) {}
        }
        return -1L;
    }

    private long parseRetryAfterSeconds(HttpResponse<String> response) {
        long parsed = response.headers().firstValue("Retry-After")
                .map(val -> {
                    try {
                        return Long.parseLong(val.trim());
                    } catch (NumberFormatException e) {
                        return 0L;
                    }
                })
                .orElse(0L);
        return Math.max(10L, Math.min(300L, parsed > 0L ? parsed : 30L));
    }

    private String normalizeItemId(String raw) {
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return lower.contains(":") ? lower : ("minecraft:" + lower);
    }

    private String truncate(String s, int maxLen) {
        if (s == null) return "";
        String oneLine = s.replace('\n', ' ').replace('\r', ' ');
        return oneLine.length() <= maxLen ? oneLine : oneLine.substring(0, maxLen) + "...";
    }
}
