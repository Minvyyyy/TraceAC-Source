package ru.mevir.nyashac.cloud;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;
import ru.mevir.nyashac.BuildType;
import ru.mevir.nyashac.NyashAC;
import ru.mevir.nyashac.data.CheckType;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Manages Cloud AI Inference and server synchronization via Render.com (DeapAPI).
 * The Minecraft plugin communicates ONLY with the Render web service using its API key.
 * All model weights, neural networks, and verdict decisions are STRICTLY on the cloud server.
 * All Firebase database operations (IP lock, player count, hourly quotas, subscriptions)
 * are handled entirely on the Render cloud server.
 */
public class CloudManager {

    private final NyashAC plugin;
    private final Gson gson = new Gson();

    private boolean enabled = true;
    private String apiUrl = "https://deapapi-new.onrender.com";
    private String apiKey = "";
    private int timeoutMs = 4000;
    private boolean fallbackToLocal = false;
    private volatile boolean apiKeyInvalidated = false;

    // Subscription & Quota info received from Render
    private String subscription = "Free"; // "Free" or "Starter"
    private int hourlyQuota = 3250;
    private double remainingRequests = 3250.0;
    private long rateLimitMs = 500L;
    private final List<String> activeModels = new ArrayList<>(List.of("Mini"));

    // Каталог моделей от облака: ключ (mini/pro) -> описание и цены.
    private final Map<String, ModelInfo> modelCatalog = new ConcurrentHashMap<>();
    private volatile String activeModelDisplay = "";

    /** Описание модели: имя, доступность, минимальная подписка и цены за проверку. */
    public record ModelInfo(String key, String name, boolean enabled, boolean hidden, boolean devOnly,
                            String minSub, double aimPrice, double attackPrice, double blockPrice) {
        public String priceLine() {
            return "AIM — " + CloudManager.fmtPrice(aimPrice) + " ток., ATTACK — "
                    + CloudManager.fmtPrice(attackPrice) + " ток., BLOCK — "
                    + CloudManager.fmtPrice(blockPrice) + " ток.";
        }

        public String summary() {
            return "§b" + name + " §7: §f" + priceLine();
        }
    }

    private String boundServerIp = "";
    private boolean ipValid = true;
    private String ipLockReason = "";
    private String serverId = "";

    private BukkitTask heartbeatTask;
    private BukkitTask batchDispatcherTask;

    // Fair player queue: whoever waited longest is served first. Memory is bounded
    // (3 windows per player, 40 total), stale windows (>15s) are discarded.
    private final Map<UUID, ConcurrentLinkedDeque<QueuedWindow>> playerQueues = new ConcurrentHashMap<>();
    private final Map<UUID, Long> playerLastHitTime = new ConcurrentHashMap<>();
    private final Map<UUID, Long> playerLastServed = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean dispatchInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final int MAX_WINDOWS_PER_PLAYER = 10;
    private static final int MAX_TOTAL_WINDOWS = 120;
    /** Батч уходит раз в 5 секунд, если появились новые удары. */
    private static final long BATCH_INTERVAL_MS = 5000L;
    private long lastBatchDispatchTime = 0L;

    /** Вердикты из облака показываем в игре по одному в секунду. */
    private final java.util.concurrent.ConcurrentLinkedQueue<PendingVerdict> verdictQueue =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private BukkitTask verdictTask;

    private record PendingVerdict(QueuedWindow window, CloudResult result) {}

    // Statistics
    private long totalCloudRequests = 0;
    private long totalCloudWindows = 0;
    private long totalFallbackWindows = 0;
    private long lastCloudLatencyMs = 0;
    private String lastCloudStatus = "Initialized";

    public record QueuedWindow(
            UUID playerId,
            String playerName,
            CheckType checkType,
            double[] features,
            double[][] seq,
            long timestamp,
            Consumer<CloudResult> callback
    ) {}

    public record CloudResult(
            double cheatProb,
            double miniProb,
            double proProb,
            String modelTag,
            boolean fromCloud,
            String forceVl
    ) {
        public CloudResult(double cheatProb, double miniProb, double proProb, String modelTag, boolean fromCloud) {
            this(cheatProb, miniProb, proProb, modelTag, fromCloud, null);
        }
    }

    public CloudManager(NyashAC plugin) {
        this.plugin = plugin;
    }

    public void reloadConfig() {
        this.enabled = true; // Облачный инференс включен по умолчанию
        this.apiUrl = plugin.getConfig().getString("cloud.api-url", "https://deapapi-new.onrender.com");
        if (this.apiUrl.endsWith("/")) this.apiUrl = this.apiUrl.substring(0, this.apiUrl.length() - 1);
        this.timeoutMs = plugin.getConfig().getInt("cloud.timeout-ms", 600000); // 10 минут таймаут для холодного старта Render
        this.fallbackToLocal = false; // Все веса строго на сервере
        // Ключ мог быть обнулён старой логикой (VL4): при перечитывании конфига
        // восстанавливаем валидность, если в config.yml указан рабочий ключ.
        this.apiKeyInvalidated = false;

        // Чтение API-ключа из license-key или cloud.api-key
        String lk = plugin.getConfig().getString("license-key", "").replace("\"", "").replace("'", "").trim();
        String ck = plugin.getConfig().getString("cloud.api-key", "").replace("\"", "").replace("'", "").trim();

        // cloud.api-key — основной ключ. license-key может быть старым/шаблонным
        // (например, "your-key"), поэтому он используется только как резерв.
        String key = "";
        if (isUsableKey(ck)) {
            key = ck;
        } else if (isUsableKey(lk)) {
            key = lk;
        } else if (!ck.isBlank()) {
            key = ck;
        } else {
            key = lk;
        }
        this.apiKey = key;
        if (!isUsableKey(this.apiKey)) {
            try {
                java.io.File cfgFile = new java.io.File(plugin.getDataFolder(), "config.yml");
                if (cfgFile.exists()) {
                    for (String line : java.nio.file.Files.readAllLines(cfgFile.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
                        line = line.trim();
                        if (line.startsWith("#") || !line.contains(":")) continue;
                        String[] parts = line.split(":", 2);
                        String k = parts[0].trim().toLowerCase();
                        if (k.contains("key") || k.contains("token") || k.contains("license")) {
                            String v = parts[1].replace("\"", "").replace("'", "").trim();
                            if (isUsableKey(v) && v.length() >= 3) {
                                this.apiKey = v;
                                break;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        plugin.getLogger().info("§a[DeapAC] Загружен API токен: " + (this.apiKey.length() > 8 ? this.apiKey.substring(0, 4) + "..." + this.apiKey.substring(this.apiKey.length() - 4) : this.apiKey));

        if (this.serverId.isBlank()) {
            java.io.File serverIdFile = new java.io.File(plugin.getDataFolder(), "server-id.txt");
            String sid = null;
            if (serverIdFile.exists()) {
                try {
                    sid = java.nio.file.Files.readString(serverIdFile.toPath()).trim();
                } catch (Exception ignored) {}
            }
            if (sid == null || sid.length() < 8) {
                sid = "srv_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                try {
                    if (!plugin.getDataFolder().exists()) plugin.getDataFolder().mkdirs();
                    java.nio.file.Files.writeString(serverIdFile.toPath(), sid);
                } catch (Exception ignored) {}
            }
            this.serverId = sid;
        }

        parseConfiguredModels();

        if (enabled && (batchDispatcherTask == null || batchDispatcherTask.isCancelled())) {
            batchDispatcherTask = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::dispatchPendingBatch, 1L, 1L);
        }
        if (verdictTask == null || verdictTask.isCancelled()) {
            verdictTask = Bukkit.getScheduler().runTaskTimer(plugin, this::pumpVerdicts, 1L, 20L);
        }
        if (enabled && (heartbeatTask == null || heartbeatTask.isCancelled())) {
            heartbeatTask = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::syncHeartbeat, 100L, 1200L);
        }

        if (enabled && !this.apiKey.isBlank()) {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, this::syncHeartbeat);
        }
    }

    public void parseConfiguredModels() {
        activeModels.clear();
        if (plugin.getConfig().isList("models")) {
            boolean hasMini = false;
            boolean hasPro = false;
            for (String m : plugin.getConfig().getStringList("models")) {
                String v = m == null ? "" : m.trim();
                if (v.equalsIgnoreCase("mini")) hasMini = true;
                else if (v.equalsIgnoreCase("mas") || v.equalsIgnoreCase("pro")) hasPro = true;
            }
            // Разрешена только одна модель: Pro включается явно и только вместо Mini.
            activeModels.add(hasPro && !hasMini ? "Pro" : "Mini");
        } else {
            String mStr = plugin.getConfig().getString("models", plugin.getConfig().getString("active-model", "Mini"));
            setActiveModels(mStr);
        }
        // Pro по умолчанию выключена: без явного "Pro" в конфиге работает только Mini.
        if (activeModels.isEmpty()) {
            activeModels.add("Mini");
        }
        if (activeModels.size() > 1) {
            activeModels.clear();
            activeModels.add("Mini");
        }
    }

    /** Включена ли платная Pro-модель (тариф: 4 токена/AIM, 5/Pro-Attack). */
    /** Текст тарификации Pro для админов. */
    public static String proCostMessage() {
        return "§e§lВНИМАНИЕ: §fмодель §bPro §fвключена. §7Тарификация: §c4 токена §7за AIM-проверку и §c5 токенов §7за Pro-Attack.";
    }

    public boolean isProActive() {
        for (String m : activeModels) {
            if (m.equalsIgnoreCase("Pro")) return true;
        }
        return false;
    }

    private long lastModelChangeTime = 0L;

    /** Кулдаун между сменами модели: 15 секунд (сервер проверяет то же самое). */
    public static final long MODEL_CHANGE_COOLDOWN_MS = 15_000L;

    public long getModelChangeCooldownLeftMs() {
        if (lastModelChangeTime <= 0) return 0L;
        long wait = MODEL_CHANGE_COOLDOWN_MS - (System.currentTimeMillis() - lastModelChangeTime);
        return Math.max(0L, wait);
    }

    /**
     * Одновременно активна только одна модель: либо Mini, либо Pro.
     * Комбинации ("Mini, Pro", "both", "dual", "all") трактуются как Mini.
     */
    public void setActiveModels(String input) {
        activeModels.clear();
        if (input == null || input.isBlank()) {
            activeModels.add("Mini");
            return;
        }
        String clean = input.replace("[", "").replace("]", "").replace("\"", "").replace("'", "").trim();
        String[] parts = clean.split("[,/\\s]+");
        boolean hasMini = false;
        boolean hasPro = false;
        for (String p : parts) {
            if (p.equalsIgnoreCase("both") || p.equalsIgnoreCase("dual") || p.equalsIgnoreCase("all")) {
                hasMini = true;
                hasPro = true;
            } else if (p.equalsIgnoreCase("mini")) {
                hasMini = true;
            } else if (p.equalsIgnoreCase("mas") || p.equalsIgnoreCase("pro")) {
                hasPro = true;
            }
        }
        activeModels.add(hasPro && !hasMini ? "Pro" : "Mini");
    }

    public record ModelChangeResult(boolean success, String message, String activeModels, String firebaseModel) {}

    public String toFirebaseModelString(String input) {
        String clean = input.replace("[", "").replace("]", "").replace("\"", "").replace("'", "").toLowerCase().trim();
        boolean hasMini = clean.contains("mini");
        boolean hasPro = clean.contains("pro") || clean.contains("mas");
        // Только одна модель: при смешанном вводе остаётся Mini.
        return (hasPro && !hasMini) ? "pro" : "mini";
    }

    public String getFirebaseModelString() {
        for (String m : activeModels) {
            if (m.equalsIgnoreCase("Pro")) return "pro";
        }
        return "mini";
    }

    public static String fmtPrice(double v) {
        if (v == Math.rint(v)) return String.valueOf((long) v);
        return String.format(Locale.US, "%.2f", v);
    }

    /** Каталог, который можно показывать игроку: без скрытых и Release-недоступных моделей. */
    public List<ModelInfo> getVisibleModels() {
        List<ModelInfo> out = new ArrayList<>();
        for (String key : List.of("mini", "pro")) {
            ModelInfo info = modelCatalog.get(key);
            if (info == null) continue;
            if (info.hidden()) continue;
            if (info.devOnly()) continue;
            out.add(info);
        }
        return out;
    }

    public List<ModelInfo> getAllModels() {
        List<ModelInfo> out = new ArrayList<>();
        for (String key : List.of("mini", "pro")) {
            ModelInfo info = modelCatalog.get(key);
            if (info != null) out.add(info);
        }
        return out;
    }

    public ModelInfo getModelInfo(String key) {
        return key == null ? null : modelCatalog.get(key.toLowerCase(Locale.ROOT));
    }

    public ModelInfo getActiveModelInfo() {
        return getModelInfo(getFirebaseModelString());
    }

    public String getActiveModelDisplayName() {
        ModelInfo info = getActiveModelInfo();
        if (info != null && info.name() != null && !info.name().isBlank()) return info.name();
        if (!activeModelDisplay.isBlank()) return activeModelDisplay;
        return getActiveModelsString();
    }

    /** Статус модели для чата: имя, подписка и цены за каждый тип проверки. */
    public String getActiveModelSummary() {
        ModelInfo info = getActiveModelInfo();
        String name = getActiveModelDisplayName();
        if (info == null) return "§b" + name;
        return "§b" + name + " §7: §f" + info.priceLine();
    }

    private void applyModelCatalog(JsonElement element) {
        if (element == null || !element.isJsonArray()) return;
        Map<String, ModelInfo> fresh = new LinkedHashMap<>();
        for (JsonElement item : element.getAsJsonArray()) {
            if (!item.isJsonObject()) continue;
            JsonObject o = item.getAsJsonObject();
            String key = o.has("key") ? o.get("key").getAsString() : "";
            if (key.isBlank()) continue;
            JsonObject prices = o.has("prices") && o.get("prices").isJsonObject()
                    ? o.getAsJsonObject("prices") : new JsonObject();
            fresh.put(key.toLowerCase(Locale.ROOT), new ModelInfo(
                    key.toLowerCase(Locale.ROOT),
                    o.has("name") ? o.get("name").getAsString() : key,
                    !o.has("enabled") || o.get("enabled").getAsBoolean(),
                    o.has("hidden") && o.get("hidden").getAsBoolean(),
                    o.has("dev_only") && o.get("dev_only").getAsBoolean(),
                    o.has("min_sub") ? o.get("min_sub").getAsString() : "Free",
                    prices.has("AIM") ? prices.get("AIM").getAsDouble() : 1.0,
                    prices.has("ATTACK") ? prices.get("ATTACK").getAsDouble() : 1.0,
                    prices.has("BLOCK") ? prices.get("BLOCK").getAsDouble() : 1.0
            ));
        }
        if (fresh.isEmpty()) return;
        modelCatalog.clear();
        modelCatalog.putAll(fresh);
    }

    /**
     * Sends request to Render cloud server to change active model in Firebase.
     * Между сменами модели — кулдаун 15 секунд (проверяется и здесь, и на сервере).
     */
    public void requestModelChangeAsync(String input, Consumer<ModelChangeResult> callback) {
        if (apiKey == null || apiKey.isBlank() || apiKey.equalsIgnoreCase("pidorsks") || apiKey.contains("mcsh.gg")) {
            callback.accept(new ModelChangeResult(
                    false,
                    "§cСначала укажите ваш токен: /dac token <токен>",
                    getActiveModelsString(),
                    getFirebaseModelString()
            ));
            return;
        }

        long cooldownLeft = getModelChangeCooldownLeftMs();
        if (cooldownLeft > 0) {
            callback.accept(new ModelChangeResult(
                    false,
                    "§cСмена модели доступна раз в " + (MODEL_CHANGE_COOLDOWN_MS / 1000) + " сек. Подождите ещё "
                            + ((cooldownLeft + 999) / 1000) + " сек.",
                    getActiveModelsString(),
                    getFirebaseModelString()
            ));
            return;
        }

        ModelInfo selected = getModelInfo(toFirebaseModelString(input));
        if (selected != null && !selected.enabled()) {
            callback.accept(new ModelChangeResult(
                    false,
                    "§cМодель " + selected.name() + " отключена администратором.",
                    getActiveModelsString(),
                    getFirebaseModelString()
            ));
            return;
        }

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            String candidateFirebase = toFirebaseModelString(input);
            try {
                JsonObject payload = new JsonObject();
                payload.addProperty("apiKey", apiKey);
                payload.addProperty("model", candidateFirebase);

                URI uri = new URI(apiUrl + "/set_model");
                HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setRequestProperty("User-Agent", "DeapAC-Client/2.0 (PaperMC; Minecraft)");

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(gson.toJson(payload).getBytes(StandardCharsets.UTF_8));
                }

                int code = conn.getResponseCode();
                InputStream is = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
                StringBuilder response = new StringBuilder();
                if (is != null) {
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) response.append(line);
                    }
                }

                String respStr = response.toString().trim();
                JsonObject resObj = null;
                if (!respStr.isEmpty()) {
                    try {
                        JsonElement elem = JsonParser.parseString(respStr);
                        if (elem.isJsonObject()) {
                            resObj = elem.getAsJsonObject();
                        }
                    } catch (Exception ignored) {}
                }

                if (resObj == null) {
                    String reason = (code == 405) ? "Неверный API токен или запрос отклонён (HTTP 405)"
                            : (code == 401) ? "Неверный API токен в базе данных (HTTP 401)"
                            : (code == 429) ? "Не так быстро! Подождите перед следующим запросом (HTTP 429)"
                            : ("Ошибка сервера HTTP " + code);
                    Bukkit.getScheduler().runTask(plugin, () -> callback.accept(new ModelChangeResult(
                            false,
                            reason,
                            getActiveModelsString(),
                            getFirebaseModelString()
                    )));
                    return;
                }

                if (code == 200 && resObj.has("success") && resObj.get("success").getAsBoolean()) {
                    lastModelChangeTime = System.currentTimeMillis();
                    setActiveModels(input);
                    if (resObj.has("model_name")) activeModelDisplay = resObj.get("model_name").getAsString();
                    if (resObj.has("catalog")) applyModelCatalog(resObj.get("catalog"));
                    plugin.getConfig().set("models", activeModels);
                    updateModelsInConfigSafely(getActiveModelsString());

                    String okMsg = resObj.has("message") ? resObj.get("message").getAsString()
                            : "Модель переключена.";

                    Bukkit.getScheduler().runTask(plugin, () -> callback.accept(new ModelChangeResult(
                            true,
                            okMsg,
                            getActiveModelsString(),
                            getFirebaseModelString()
                    )));
                } else {
                    String errorMsg = resObj.has("message") ? resObj.get("message").getAsString()
                            : (resObj.has("error") ? resObj.get("error").getAsString()
                            : "Смена модели доступна раз в 15 секунд! Подождите немного.");
                    Bukkit.getScheduler().runTask(plugin, () -> callback.accept(new ModelChangeResult(
                            false,
                            errorMsg,
                            getActiveModelsString(),
                            getFirebaseModelString()
                    )));
                }
            } catch (Exception e) {
                Bukkit.getScheduler().runTask(plugin, () -> callback.accept(new ModelChangeResult(
                        false,
                        "Временная ошибка подключения: " + e.getMessage(),
                        getActiveModelsString(),
                        getFirebaseModelString()
                )));
            }
        });
    }

    public List<String> getActiveModels() {
        return Collections.unmodifiableList(activeModels);
    }

    public String getActiveModelsString() {
        return String.join(", ", activeModels);
    }

    private void updateModelsInConfigSafely(String modelsJson) {
        try {
            java.io.File configFile = new java.io.File(plugin.getDataFolder(), "config.yml");
            if (!configFile.exists()) return;

            List<String> lines = new java.util.ArrayList<>(
                    java.nio.file.Files.readAllLines(configFile.toPath(), StandardCharsets.UTF_8));
            boolean replaced = false;

            for (int i = 0; i < lines.size(); i++) {
                String trimmed = lines.get(i).trim();
                if (!trimmed.startsWith("models:")) continue;

                int colonIdx = lines.get(i).indexOf(':');
                String prefix = lines.get(i).substring(0, colonIdx + 1);

                // Раньше заменялась только строка заголовка, а элементы блокового списка
                // («  - Mini») оставались ниже: в config.yml получалось
                // models: ["Mini"] + "  - Mini" — невалидный YAML, и конфиг не читался.
                int lastItem = i;
                for (int j = i + 1; j < lines.size(); j++) {
                    String t = lines.get(j).trim();
                    if (t.isEmpty() || t.startsWith("#")) {
                        int next = j + 1;
                        while (next < lines.size() && lines.get(next).trim().isEmpty()) next++;
                        if (next < lines.size() && lines.get(next).trim().startsWith("-")) {
                            lastItem = j;
                            continue;
                        }
                        break;
                    }
                    if (t.startsWith("-")) {
                        lastItem = j;
                        continue;
                    }
                    break;
                }

                List<String> block = new java.util.ArrayList<>();
                block.add(prefix);
                for (String m : activeModels) block.add("  - " + m);

                for (int k = lastItem; k >= i; k--) lines.remove(k);
                lines.addAll(i, block);
                replaced = true;
                break;
            }

            if (replaced) {
                java.nio.file.Files.write(configFile.toPath(), lines, StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {}
    }

    public void start() {
        reloadConfig();
        if (!enabled || apiKey.isBlank()) {
            plugin.getLogger().info("[DeapAC-Cloud] Облачный инференс выключен в конфигурации.");
            return;
        }

        plugin.getLogger().info("§a[DeapAC-Cloud] Облачный сервис инициализирован.");

        // Initial heartbeat — синхронно, чтобы каталог моделей был доступен сразу
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            syncHeartbeat();
            plugin.getLogger().info("§a[DeapAC-Cloud] Каталог моделей получен от сервера: " + modelCatalog.size() + " моделей.");
        });

        // Periodic heartbeat every 60 seconds (1200 ticks)
        heartbeatTask = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::syncHeartbeat, 100L, 1200L);

        // Batch combat windows dispatcher (runs every tick: 50ms)
        batchDispatcherTask = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::dispatchPendingBatch, 1L, 1L);
    }

    public void stop() {
        if (heartbeatTask != null) heartbeatTask.cancel();
        if (batchDispatcherTask != null) batchDispatcherTask.cancel();
        if (verdictTask != null) verdictTask.cancel();
        verdictQueue.clear();
        drainQueueToLocal();
    }

    public int getTotalQueuedWindows() {
        int total = 0;
        for (ConcurrentLinkedDeque<QueuedWindow> q : playerQueues.values()) {
            total += q.size();
        }
        return total;
    }

    private void evictOldestWindow() {
        long oldestTime = Long.MAX_VALUE;
        UUID oldestPlayer = null;
        for (Map.Entry<UUID, ConcurrentLinkedDeque<QueuedWindow>> entry : playerQueues.entrySet()) {
            QueuedWindow first = entry.getValue().peekFirst();
            if (first != null && first.timestamp() < oldestTime) {
                oldestTime = first.timestamp();
                oldestPlayer = entry.getKey();
            }
        }
        if (oldestPlayer != null) {
            ConcurrentLinkedDeque<QueuedWindow> q = playerQueues.get(oldestPlayer);
            if (q != null && !q.isEmpty()) {
                q.pollFirst();
                totalFallbackWindows++;
            }
        }
    }

    /**
     * Enqueues a completed combat window for cloud evaluation using fair player queues.
     */
    public void enqueueWindow(Player player, CheckType checkType, double[] features, double[][] seq, Consumer<CloudResult> callback) {
        if (!enabled || !isCloudActive()) {
            return;
        }

        UUID uuid = player.getUniqueId();
        playerLastHitTime.put(uuid, System.currentTimeMillis());

        ConcurrentLinkedDeque<QueuedWindow> pQueue = playerQueues.computeIfAbsent(
                uuid, k -> new ConcurrentLinkedDeque<>());

        // Anti-crash bounded memory: max 3 windows per player
        while (pQueue.size() >= MAX_WINDOWS_PER_PLAYER) {
            pQueue.pollFirst();
            totalFallbackWindows++;
        }

        // Anti-crash bounded global queue: max 20 windows across all players
        if (getTotalQueuedWindows() >= MAX_TOTAL_WINDOWS) {
            evictOldestWindow();
        }

        pQueue.addLast(new QueuedWindow(
                uuid,
                player.getName(),
                checkType,
                features,
                seq,
                System.currentTimeMillis(),
                callback
        ));
    }

    /**
     * Dispatches queued combat windows in "longest waiting first" order.
     * If a player's turn came but he had no window, his lastServed stays old, so
     * his next hit is dispatched first and only then he returns to the normal
     * queue. Windows of several players are packed into one request (up to 6),
     * so a 1.7s slot is not wasted on a single hit.
     */
    private void dispatchPendingBatch() {
        if (!dispatchInFlight.compareAndSet(false, true)) return;
        try {
            dispatchPendingBatchExclusive();
        } finally {
            dispatchInFlight.set(false);
        }
    }

    private void dispatchPendingBatchExclusive() {
        if (playerQueues.isEmpty()) return;

        long now = System.currentTimeMillis();

        // 1. Prune players who haven't had combat activity for > 15s
        for (UUID pId : new ArrayList<>(playerQueues.keySet())) {
            long lastHit = playerLastHitTime.getOrDefault(pId, 0L);
            if (now - lastHit > 15000L) {
                ConcurrentLinkedDeque<QueuedWindow> q = playerQueues.remove(pId);
                if (q != null) {
                    totalFallbackWindows += q.size();
                    q.clear();
                }
                playerLastHitTime.remove(pId);
                playerLastServed.remove(pId);
            }
        }
        if (playerQueues.isEmpty()) return;

        // 2. Раз в 5 секунд забираем накопленные удары одной пачкой.
        if (now - lastBatchDispatchTime < BATCH_INTERVAL_MS) return;
        int batchCap = batchCap();

        if (remainingRequests <= 0) {
            drainQueueToLocal();
            return;
        }

        // 3. Fair selection: players served longest ago first.
        //    Одновременно сканируется не более 3 игроков; остальные остаются в
        //    очереди и сканируются в следующих проходах.
        List<UUID> candidates = new ArrayList<>(playerQueues.keySet());
        candidates.sort(Comparator.comparingLong((UUID id) -> playerLastServed.getOrDefault(id, 0L)));

        List<UUID> picked = new ArrayList<>();
        for (UUID id : candidates) {
            if (picked.size() >= 3) break;
            ConcurrentLinkedDeque<QueuedWindow> q = playerQueues.get(id);
            if (q == null || q.isEmpty()) continue;
            picked.add(id);
        }

        List<QueuedWindow> batch = new ArrayList<>();
        for (int pass = 0; pass < MAX_WINDOWS_PER_PLAYER && batch.size() < batchCap; pass++) {
            for (UUID id : picked) {
                if (batch.size() >= batchCap) break;
                ConcurrentLinkedDeque<QueuedWindow> q = playerQueues.get(id);
                if (q == null) continue;
                QueuedWindow w = pollFreshWindow(q, now);
                if (w == null) {
                    playerQueues.remove(id, q);
                    continue;
                }
                batch.add(w);
                playerLastServed.put(id, now);
            }
        }

        if (batch.isEmpty()) return;

        lastBatchDispatchTime = now;
        sendBatchToRender(batch);
    }

    /** Берёт самое свежее окно, выбрасывая протухшие (старше 15с). */
    private QueuedWindow pollFreshWindow(ConcurrentLinkedDeque<QueuedWindow> q, long now) {
        QueuedWindow item;
        while ((item = q.pollFirst()) != null) {
            if (now - item.timestamp() > 15000L) {
                totalFallbackWindows++;
                continue;
            }
            return item;
        }
        return null;
    }

    private void drainQueueToLocal() {
        for (ConcurrentLinkedDeque<QueuedWindow> q : playerQueues.values()) {
            totalFallbackWindows += q.size();
            q.clear();
        }
        playerQueues.clear();
        playerLastHitTime.clear();
        playerLastServed.clear();
    }

    private void sendBatchToRender(List<QueuedWindow> batch) {
        long start = System.currentTimeMillis();
        try {
            JsonObject root = new JsonObject();
            root.addProperty("apiKey", apiKey);
            root.addProperty("serverId", serverId);
            root.addProperty("serverPort", Bukkit.getPort());
            root.addProperty("model", String.join(",", activeModels));
            JsonArray modelsArr = new JsonArray();
            for (String m : activeModels) modelsArr.add(m);
            root.add("models", modelsArr);
            root.addProperty("online", Bukkit.getOnlinePlayers().size());

            JsonArray windowsArray = new JsonArray();
            for (int i = 0; i < batch.size(); i++) {
                QueuedWindow w = batch.get(i);
                JsonObject obj = new JsonObject();
                obj.addProperty("id", i);
                obj.addProperty("player", w.playerName());
                obj.addProperty("type", w.checkType().name());

                JsonArray featArr = new JsonArray();
                for (double f : w.features()) {
                    // Sanitize against NaN / Infinite
                    featArr.add(Double.isFinite(f) ? f : 0.0);
                }
                obj.add("features", featArr);

                if (w.seq() != null && w.seq().length > 0) {
                    JsonArray seqArr = new JsonArray();
                    for (double[] tick : w.seq()) {
                        JsonArray tickArr = new JsonArray();
                        if (tick != null) {
                            for (double c : tick) {
                                tickArr.add(Double.isFinite(c) ? c : 0.0);
                            }
                        }
                        seqArr.add(tickArr);
                    }
                    obj.add("seq", seqArr);
                }
                windowsArray.add(obj);
            }
            root.add("windows", windowsArray);

            String jsonPayload = gson.toJson(root);

            URI uri = new URI(apiUrl + "/predict_batch");
            HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("User-Agent", "DeapAC-Client/2.0 (PaperMC; Minecraft)");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(jsonPayload.getBytes(StandardCharsets.UTF_8));
            }

            int code = conn.getResponseCode();
            lastCloudLatencyMs = System.currentTimeMillis() - start;

            if (code == 200) {
                StringBuilder response = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) response.append(line);
                }

                JsonObject resObj = null;
                try {
                    JsonElement parsed = JsonParser.parseString(response.toString());
                    if (parsed != null && parsed.isJsonObject()) {
                        resObj = parsed.getAsJsonObject();
                    }
                } catch (Exception ignored) {}
                if (resObj == null) {
                    return;
                }
                if (resObj.has("remaining_requests")) {
                    remainingRequests = resObj.get("remaining_requests").getAsDouble();
                } else {
                    // Списываем за каждое проверенное окно: 1 окно — 1 запрос,
                    // 7 окон — 7 запросов (ATTACK дороже).
                    double cost = 0.0;
                    for (QueuedWindow qw : batch) {
                        CheckType ct = qw.checkType();
                        if (ct == CheckType.ATTACK) cost += 2.0;
                        else if (ct == CheckType.BLOCK) cost += isProActive() ? 2.0 : 1.0;
                        else cost += 1.0;
                    }
                    remainingRequests = Math.max(0.0, remainingRequests - cost);
                }

                totalCloudRequests++;
                totalCloudWindows += batch.size();
                lastCloudStatus = "OK (" + lastCloudLatencyMs + "ms)";

                JsonArray results = resObj.getAsJsonArray("results");
                Map<Integer, JsonObject> resultMap = new HashMap<>();
                if (results != null) {
                    for (JsonElement el : results) {
                        JsonObject ro = el.getAsJsonObject();
                        int id = ro.get("id").getAsInt();
                        resultMap.put(id, ro);
                    }
                }

                for (int i = 0; i < batch.size(); i++) {
                    QueuedWindow w = batch.get(i);
                    JsonObject r = resultMap.get(i);
                    if (r != null) {
                        double cheatProb = r.get("cheat_prob").getAsDouble();
                        double miniProb = r.has("mini_prob") ? r.get("mini_prob").getAsDouble() : cheatProb;
                        double proProb = r.has("pro_prob") ? r.get("pro_prob").getAsDouble()
                                : (r.has("mas_prob") ? r.get("mas_prob").getAsDouble() : cheatProb);
                        String tag = r.has("model") ? r.get("model").getAsString() : "Cloud";
                        String forceVl = (r.has("force_vl") && !r.get("force_vl").isJsonNull()) ? r.get("force_vl").getAsString() : null;

                        deliverResult(w, new CloudResult(cheatProb, miniProb, proProb, tag, true, forceVl));
                    }
                }
            } else {
                lastCloudStatus = "HTTP " + code + " (" + lastCloudLatencyMs + "ms)";
                if (code == 429) {
                    for (int i = batch.size() - 1; i >= 0; i--) {
                        QueuedWindow w = batch.get(i);
                        ConcurrentLinkedDeque<QueuedWindow> q = playerQueues.computeIfAbsent(
                                w.playerId(), k -> new ConcurrentLinkedDeque<>());
                        q.addFirst(w);
                    }
                } else {
                    totalFallbackWindows += batch.size();
                }
            }
        } catch (Exception e) {
            lastCloudLatencyMs = System.currentTimeMillis() - start;
            lastCloudStatus = "Error: " + e.getClass().getSimpleName() + " (" + lastCloudLatencyMs + "ms)";
            for (int i = batch.size() - 1; i >= 0; i--) {
                QueuedWindow w = batch.get(i);
                ConcurrentLinkedDeque<QueuedWindow> q = playerQueues.computeIfAbsent(
                        w.playerId(), k -> new ConcurrentLinkedDeque<>());
                q.addFirst(w);
            }
        }
    }

    private void deliverResult(QueuedWindow w, CloudResult result) {
        verdictQueue.add(new PendingVerdict(w, result));
    }

    /** Показ вердиктов в игре: один вердикт в секунду, чат не спамит. */
    private void pumpVerdicts() {
        PendingVerdict next = verdictQueue.poll();
        if (next == null) return;
        if (next.window().callback() != null) {
            next.window().callback().accept(next.result());
        }
    }

    /** Сколько ударов берём в один запрос: базово 5, на старших подписках больше. */
    private int batchCap() {
        String sub = subscription == null ? "" : subscription.toLowerCase();
        if (sub.contains("ultra")) return 20;
        if (sub.contains("pro")) return 16;
        if (sub.contains("senior")) return 12;
        if (sub.contains("starter")) return 8;
        return 5;
    }

    /**
     * Sends heartbeat to Render server.
     * The Render server forwards the online count and IP to Firebase,
     * checks subscription/quotas, and returns status.
     */
    public void syncHeartbeat() {
        if (!enabled || apiKey.isBlank()) return;

        long start = System.currentTimeMillis();
        try {
            JsonObject payload = new JsonObject();
            payload.addProperty("apiKey", apiKey);
            payload.addProperty("online", Bukkit.getOnlinePlayers().size());

            String jsonPayload = gson.toJson(payload);

            URI uri = new URI(apiUrl + "/heartbeat");
            HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("User-Agent", "DeapAC-Client/2.0 (PaperMC; Minecraft)");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(jsonPayload.getBytes(StandardCharsets.UTF_8));
            }

            int code = conn.getResponseCode();
            lastCloudLatencyMs = System.currentTimeMillis() - start;

            if (code == 200) {
                StringBuilder response = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) response.append(line);
                }

                JsonObject resObj = null;
                try {
                    JsonElement parsed = JsonParser.parseString(response.toString());
                    if (parsed != null && parsed.isJsonObject()) {
                        resObj = parsed.getAsJsonObject();
                    }
                } catch (Exception ignored) {}
                if (resObj == null) {
                    return;
                }

                if (resObj.has("subscription")) {
                    subscription = resObj.get("subscription").getAsString();
                }
                if (resObj.has("hourly_quota")) {
                    hourlyQuota = resObj.get("hourly_quota").getAsInt();
                }
                if (resObj.has("remaining_requests")) {
                    remainingRequests = resObj.get("remaining_requests").getAsDouble();
                }
                if (resObj.has("rate_limit_ms")) {
                    rateLimitMs = resObj.get("rate_limit_ms").getAsLong();
                }
                if (resObj.has("bound_ip")) {
                    boundServerIp = resObj.get("bound_ip").getAsString();
                }
                if (resObj.has("ip_valid")) {
                    ipValid = resObj.get("ip_valid").getAsBoolean();
                }
                if (resObj.has("ip_lock_reason")) {
                    ipLockReason = resObj.get("ip_lock_reason").getAsString();
                }

                if (resObj.has("models") && resObj.get("models").isJsonObject()) {
                    JsonObject mObj = resObj.getAsJsonObject("models");
                    boolean mini = mObj.has("mini") && mObj.get("mini").getAsBoolean();
                    // pro — новое имя; mas — legacy-поле для обратной совместимости.
                    boolean pro = (mObj.has("pro") && mObj.get("pro").getAsBoolean())
                            || (mObj.has("mas") && mObj.get("mas").getAsBoolean());
                    activeModels.clear();
                    if (pro) activeModels.add("Pro");
                    else activeModels.add("Mini");
                }
                if (resObj.has("model_name")) activeModelDisplay = resObj.get("model_name").getAsString();
                if (resObj.has("model_catalog")) applyModelCatalog(resObj.get("model_catalog"));
                else if (resObj.has("catalog")) applyModelCatalog(resObj.get("catalog"));

                lastCloudStatus = "Online (" + lastCloudLatencyMs + "ms)";
            } else if (code == 403) {
                ipValid = false;
                ipLockReason = "Ключ привязан к другому серверу!";
                lastCloudStatus = "Forbidden: IP Lock";
            } else if (code == 401) {
                ipValid = false;
                ipLockReason = "Неверный API ключ в Firebase!";
                lastCloudStatus = "Unauthorized: Invalid Key";
            } else {
                lastCloudStatus = "HTTP " + code + " (" + lastCloudLatencyMs + "ms)";
            }
        } catch (Exception e) {
            lastCloudLatencyMs = System.currentTimeMillis() - start;
            lastCloudStatus = "Error: " + e.getClass().getSimpleName() + " (" + lastCloudLatencyMs + "ms)";
        }
    }

    public String getApiKey() {
        return apiKey;
    }

    private static boolean isUsableKey(String value) {
        if (value == null) return false;
        String v = value.replace("\"", "").replace("'", "").trim();
        if (v.isBlank()) return false;
        return !v.equalsIgnoreCase("pidorsks")
                && !v.equalsIgnoreCase("your-key")
                && !v.equalsIgnoreCase("your-api-key")
                && !v.equalsIgnoreCase("YOUR_API_KEY_HERE")
                && !v.equalsIgnoreCase("WBJNF9GU20D3S36U6LEJ9G")
                && !v.equalsIgnoreCase("RFK6EVMORVBOCS1WSAMDZD")
                && !v.contains("mcsh.gg");
    }

    public boolean isApiKeyValid() {
        if (apiKeyInvalidated) {
            return false;
        }
        return isUsableKey(apiKey);
    }

    /**
     * Permanently invalidates the API key. Called when a player reaches VL4 (ban).
     * All subsequent cloud requests will be rejected with 'API key invalid'.
     */
    public void invalidateApiKey() {
        apiKeyInvalidated = true;
        apiKey = "";
        enabled = false;
        plugin.getLogger().severe("§c[DeapAC] API key permanently invalidated. All cloud requests rejected.");
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isCloudActive() {
        return enabled && ipValid && remainingRequests > 0;
    }

    public String getSubscription() {
        return subscription;
    }

    public int getHourlyQuota() {
        return hourlyQuota;
    }

    public double getRemainingRequests() {
        return remainingRequests;
    }

    public String getRemainingRequestsFormatted() {
        if (remainingRequests % 1.0 == 0) {
            return String.valueOf((long) remainingRequests);
        }
        return String.format(Locale.US, "%.1f", remainingRequests);
    }

    public long getRateLimitMs() {
        return rateLimitMs;
    }

    public String getApiUrl() {
        return apiUrl;
    }

    public String getBoundServerIp() {
        return boundServerIp;
    }

    public boolean isIpValid() {
        return ipValid;
    }

    public String getIpLockReason() {
        return ipLockReason;
    }

    public long getTotalCloudRequests() {
        return totalCloudRequests;
    }

    public long getTotalCloudWindows() {
        return totalCloudWindows;
    }

    public long getTotalFallbackWindows() {
        return totalFallbackWindows;
    }

    public String getLastCloudStatus() {
        return lastCloudStatus;
    }

    public long getLastCloudLatencyMs() {
        return lastCloudLatencyMs;
    }
}
