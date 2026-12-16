package ru.mevir.nyashac.listener;

import net.kyori.adventure.text.Component;

import org.bukkit.Bukkit;

import org.bukkit.Location;

import org.bukkit.entity.Entity;

import org.bukkit.entity.LivingEntity;

import org.bukkit.entity.Player;

import org.bukkit.event.EventHandler;

import org.bukkit.event.EventPriority;

import org.bukkit.event.Listener;

import org.bukkit.event.block.BlockPlaceEvent;

import org.bukkit.event.entity.EntityDamageByEntityEvent;

import org.bukkit.event.player.PlayerAnimationEvent;

import org.bukkit.event.player.PlayerAnimationType;

import org.bukkit.event.player.PlayerJoinEvent;

import org.bukkit.event.player.PlayerMoveEvent;

import org.bukkit.event.player.PlayerQuitEvent;

import org.bukkit.scheduler.BukkitTask;

import org.bukkit.util.Vector;

import ru.mevir.nyashac.NyashAC;

import ru.mevir.nyashac.data.AimSnapshot;

import ru.mevir.nyashac.data.CheckType;

import ru.mevir.nyashac.data.RecordingSession;

import ru.mevir.nyashac.feature.FeatureExtractor;

import ru.mevir.nyashac.ml.ModelManager;

import ru.mevir.nyashac.util.ColorUtil;

import java.lang.reflect.Method;

import java.util.*;

import java.util.concurrent.ConcurrentHashMap;

import java.util.concurrent.ThreadLocalRandom;

import java.util.concurrent.atomic.AtomicBoolean;

/**

 * High-performance Camera Rotation & Combat Dynamics Tracker.

 * Evaluates pure 20-dimensional rotation dynamics to detect KillAura, AimBots, and AutoClickers.

 * Thread-safe main-thread sampling eliminates AsyncCatcher exceptions and guarantees

 * 100% reliable combat window dataset recording.

 */

public class AimTracker implements Listener {

    private final NyashAC plugin;

    private BukkitTask tickTask;

    private int tickCounter = 0;

    private static final int MAX_AIM_HISTORY = 400; // 10-20 seconds history

    private final Map<UUID, Deque<AimSnapshot>> aimHistory = new ConcurrentHashMap<>();

    private final Map<UUID, float[]> prevRotation = new ConcurrentHashMap<>();

    // Геометрия боя по тикам: дистанция до цели, ошибка по yaw/pitch, попадание в

    // хитбокс. MLSAC подаёт такие колонки на каждый тик; у нас они идут каналами

    // 2..5 последовательности, чтобы сеть видела не только «как крутится мышь»,

    // но и «куда она крутится относительно цели».

    private final Map<UUID, Deque<GeoTick>> geoHistory = new ConcurrentHashMap<>();

    private record GeoTick(long time, double distance, double errYaw, double errPitch, boolean onTarget) {}

    // Last combat hit timestamp per player (for the 2.5-second post-hit recording window)

    private final Map<UUID, Long> playerLastHitTime = new ConcurrentHashMap<>();

    /**

     * По кому игрок реально ударил последним. Раньше геометрия мерялась до

     * БЛИЖАЙШЕЙ сущности в 6 блоках — это мог быть моб за спиной, из-за чего

     * каналы ошибки прицела превращались в шум (в датасете средняя ошибка

     * pitch была -56° и упиралась в клип).

     */

    private final Map<UUID, Entity> lastAttackedEntity = new ConcurrentHashMap<>();

    /**

     * Данные игрока для сглаживания шанса. Модель даёт сырой шанс на каждый замер

     * (0%, 100%, 73%...), поэтому в алерты, логи и наказания идёт плавный

     * smoothedProbability.

     */

    private final Map<UUID, PlayerData> playerData = new ConcurrentHashMap<>();

    /** Один буфер на модель (AIM / ATTACK / BLOCK): свой шанс, свой прогрев, своё время. */

    public static final class BufferState {

        /** Плавный шанс чита, 0.0 .. 1.0. По умолчанию 0.0. */

        private double smoothedProbability = 0.0;

        /** Сколько нечистых вердиктов учтено для прогрева. */

        private int verdicts = 0;

        /** Когда буфер последний раз обновляли (вердикт или тик). */

        private long lastUpdateMs = System.currentTimeMillis();

        public double getSmoothedProbability() {

            return smoothedProbability;

        }

    }



    public static final class PlayerData {

        private final BufferState aim = new BufferState();

        private final BufferState attack = new BufferState();

        private final BufferState block = new BufferState();

        BufferState forType(CheckType type) {

            if (type == CheckType.ATTACK) return attack;

            if (type == CheckType.BLOCK) return block;

            return aim;

        }

    }

    /**

     * Первые замеры после входа идут по тонким данным (1 удар, пустая история),

     * поэтому модель часто даёт мусорные 75-95%. На столько вердиктов прогрева

     * шанс поднимается мягко и только от очень высокого сырого значения.

     */

    private static final int WARMUP_VERDICTS = 2;

    /** Полупериод спада сглаженного шанса во времени, если новых вердиктов нет (мс). */

    private static final long BUFFER_HALF_LIFE_MS = 40_000L;

    /** Ниже этого сглаженный шанс обнуляется. */

    private static final double BUFFER_ZERO_FLOOR = 0.04;

    /** Текущий сглаженный шанс игрока в процентах (максимум по трём моделям). */

    public int getSmoothedPercent(UUID uuid) {

        PlayerData data = playerData.get(uuid);

        if (data == null) return 0;

        double p = Math.max(data.aim.smoothedProbability,

                Math.max(data.attack.smoothedProbability, data.block.smoothedProbability));

        return (int) Math.round(p * 100);

    }

    /** Сброс сглаженного шанса всех моделей (после бана или кика игрок снова начинает с 0%). */

    public void resetSmoothedProbability(UUID uuid) {

        PlayerData data = playerData.get(uuid);

        if (data != null) {

            resetBuffer(data.aim);

            resetBuffer(data.attack);

            resetBuffer(data.block);

        }

    }

    private void resetBuffer(BufferState state) {

        synchronized (state) {

            state.smoothedProbability = 0.0;

            state.verdicts = 0;

            state.lastUpdateMs = System.currentTimeMillis();

        }

    }

    /** Спад сглаженного шанса по времени, если новых вердиктов нет. */

    private void applyDecayLocked(BufferState state, long now) {

        long elapsed = now - state.lastUpdateMs;

        state.lastUpdateMs = now;

        if (elapsed <= 0 || state.smoothedProbability <= 0.0) return;

        state.smoothedProbability *= Math.pow(0.5, elapsed / (double) BUFFER_HALF_LIFE_MS);

        if (state.smoothedProbability < BUFFER_ZERO_FLOOR) state.smoothedProbability = 0.0;

    }

    private void decayBuffer(BufferState state, long now) {

        synchronized (state) {

            applyDecayLocked(state, now);

        }

    }

    /** Каждый тик плавно снижает буферы всех игроков по всем моделям. */

    private void decayAllBuffers(long now) {

        for (PlayerData data : playerData.values()) {

            decayBuffer(data.aim, now);

            decayBuffer(data.attack, now);

            decayBuffer(data.block, now);

        }

    }

    // 2-Hit combat combo sequence tracking:

    private final Map<UUID, Integer> combatHitCounter = new ConcurrentHashMap<>();

    private final Map<UUID, Long> firstHitTime = new ConcurrentHashMap<>();

    // Active recording sessions (/dac start)

    private final Map<UUID, RecordingSession> recordings = new ConcurrentHashMap<>();

    // Multiple concurrent observation windows per player (max queue = 4)

    private final Map<UUID, List<ObservationWindow>> activeWindows = new ConcurrentHashMap<>();

    // Attack cooldown (0.5s = 10 ticks = 500ms)

    private final Map<UUID, Long> lastAttackCheckStart = new ConcurrentHashMap<>();

    // Block cooldowns for Crystal PvP / fast place

    private final Map<UUID, Long> blockCooldowns = new ConcurrentHashMap<>();

    private final Map<UUID, Long> lastBlockPlaceTime = new ConcurrentHashMap<>();

    private final Map<UUID, Long> playerLastArmSwingTime = new ConcurrentHashMap<>();

    // Dynamic sampling counters (aim: 1-2 hits, attack: 2-4 hits, block: 4-7 blocks)

    private final Map<UUID, Integer> aimHitCounter = new ConcurrentHashMap<>();

    private final Map<UUID, Integer> aimNextThreshold = new ConcurrentHashMap<>();

    // Счётчик проверок на игрока: строгое чередование 3 x AIM : 1 x ATTACK

    private final Map<UUID, Integer> checkCycleCounter = new ConcurrentHashMap<>();

    private final Map<UUID, Integer> attackHitCounter = new ConcurrentHashMap<>();

    private final Map<UUID, Integer> attackNextThreshold = new ConcurrentHashMap<>();

    private final Map<UUID, Integer> blockPlaceCounter = new ConcurrentHashMap<>();

    private final Map<UUID, Integer> blockNextThreshold = new ConcurrentHashMap<>();

    public static boolean isMinecraft18() {

        String ver = Bukkit.getVersion();

        String bVer = Bukkit.getBukkitVersion();

        return (ver != null && ver.contains("1.8")) || (bVer != null && bVer.contains("1.8"));

    }

    // WallHit detection history (hits through walls within configured time window)

    private final Map<UUID, Deque<Long>> wallHitHistory = new ConcurrentHashMap<>();

    private final Map<UUID, Integer> consecutiveOnTargetTicks = new ConcurrentHashMap<>();

    private final Map<UUID, Entity> lastCombatTarget = new ConcurrentHashMap<>();

    // Staff live monitoring subscriptions (/dac monitor <player>)

    private final Map<UUID, UUID> staffMonitors = new ConcurrentHashMap<>();

    private final java.util.Set<UUID> globalStaffMonitors = java.util.concurrent.ConcurrentHashMap.newKeySet();

    // Админы, выключившие алерты о подозрениях через /dac alerts

    private final java.util.Set<UUID> alertsMuted = java.util.concurrent.ConcurrentHashMap.newKeySet();

    // Recent verdicts per player/check, used for multi-window confirmation

    private static final String PREFIX = "§8[§1D§9eap§bAC§8] ";

    private final Map<UUID, Map<CheckType, java.util.Deque<Integer>>> recentVerdicts = new ConcurrentHashMap<>();

    private final AtomicBoolean warnedFirstAttack = new AtomicBoolean(false);

    private final AtomicBoolean warnedFirstBlock = new AtomicBoolean(false);

    private final AtomicBoolean warnedFirstHitBadToken = new AtomicBoolean(false);

    public AimTracker(NyashAC plugin) {

        this.plugin = plugin;

    }

    public void resetBadTokenWarning() {

        warnedFirstHitBadToken.set(false);

    }

    public void broadcastAdminWarning(String message) {

        Component comp = Component.text(PREFIX + message);

        plugin.getLogger().warning(message);

        for (Player p : Bukkit.getOnlinePlayers()) {

            if (p.hasPermission("deapac.admin") || p.isOp()) {

                p.sendMessage(comp);

            }

        }

    }

    public void start() {

        // Main thread tick loop (every 50ms = 20 Hz, completely thread-safe)

        tickTask = Bukkit.getScheduler().runTaskTimer(plugin, this::onTick, 1L, 1L);

        // Register online players

        for (Player p : Bukkit.getOnlinePlayers()) {

            initPlayer(p);

        }

    }

    public void stop() {

        if (tickTask != null) {

            tickTask.cancel();

            tickTask = null;

        }

        activeWindows.clear();

        staffMonitors.clear();

        globalStaffMonitors.clear();

        recentVerdicts.clear();

        playerLastHitTime.clear();

        combatHitCounter.clear();

        firstHitTime.clear();

        wallHitHistory.clear();

        aimHitCounter.clear();

        aimNextThreshold.clear();

        checkCycleCounter.clear();

        attackHitCounter.clear();

        attackNextThreshold.clear();

        blockPlaceCounter.clear();

        blockNextThreshold.clear();

        playerData.clear();

    }

    public int getWindowTicks() {

        int ticks = plugin.getConfig().getInt("window-ticks", 60);

        return (ticks <= 0 || ticks > 80) ? 60 : ticks;

    }

    private void initPlayer(Player p) {

        aimHistory.put(p.getUniqueId(), new java.util.concurrent.ConcurrentLinkedDeque<>());

        geoHistory.put(p.getUniqueId(), new java.util.concurrent.ConcurrentLinkedDeque<>());

        prevRotation.put(p.getUniqueId(), new float[]{p.getLocation().getYaw(), p.getLocation().getPitch()});

        activeWindows.put(p.getUniqueId(), Collections.synchronizedList(new ArrayList<>()));

        // Новый вход на сервер = чистый лист: без старого буфера и без прогрева с прошлой игры.

        playerData.remove(p.getUniqueId());

    }

    @EventHandler

    public void onJoin(PlayerJoinEvent event) {

        Player player = event.getPlayer();

        initPlayer(player);

        if (player.hasPermission("deapac.admin") || player.isOp()) {

            if (!plugin.getCloudManager().isApiKeyValid()) {

                Bukkit.getScheduler().runTaskLater(plugin, () -> {

                    if (player.isOnline()) {

                        player.sendMessage(Component.text(plugin.getMessages().get("cloud.bad-key")));

                    }

                }, 20L);

            }

        }

    }

    @EventHandler

    public void onQuit(PlayerQuitEvent event) {

        UUID uuid = event.getPlayer().getUniqueId();

        aimHistory.remove(uuid);

        geoHistory.remove(uuid);

        prevRotation.remove(uuid);

        activeWindows.remove(uuid);

        playerLastHitTime.remove(uuid);

        combatHitCounter.remove(uuid);

        firstHitTime.remove(uuid);

        lastAttackCheckStart.remove(uuid);

        blockCooldowns.remove(uuid);

        lastBlockPlaceTime.remove(uuid);

        playerLastArmSwingTime.remove(uuid);

        staffMonitors.remove(uuid);

        globalStaffMonitors.remove(uuid);

        staffMonitors.values().removeIf(target -> target.equals(uuid));

        recentVerdicts.remove(uuid);

        wallHitHistory.remove(uuid);

        consecutiveOnTargetTicks.remove(uuid);

        lastCombatTarget.remove(uuid);

        plugin.getHologramManager().removeHologram(uuid);

        plugin.getPenaltyManager().clear(uuid);

        aimHitCounter.remove(uuid);

        aimNextThreshold.remove(uuid);

        attackHitCounter.remove(uuid);

        attackNextThreshold.remove(uuid);

        blockPlaceCounter.remove(uuid);

        blockNextThreshold.remove(uuid);

        playerData.remove(uuid);

    }

    @EventHandler

    public void onDeath(org.bukkit.event.entity.PlayerDeathEvent event) {

        plugin.getHologramManager().onPlayerDeath(event.getPlayer());

    }

    @EventHandler

    public void onRespawn(org.bukkit.event.player.PlayerRespawnEvent event) {

        plugin.getHologramManager().onPlayerRespawn(event.getPlayer());

    }

    // ================== HIGH RESOLUTION CAMERA SAMPLER ==================

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)

    public void onMove(PlayerMoveEvent event) {

        Location from = event.getFrom();

        Location to = event.getTo();

        if (to == null) return;

        if (from.getYaw() == to.getYaw() && from.getPitch() == to.getPitch()) return;

        recordSnapshot(event.getPlayer(), System.currentTimeMillis(), to.getYaw(), to.getPitch());

    }

    @EventHandler(priority = EventPriority.MONITOR)

    public void onArmSwing(PlayerAnimationEvent event) {

        if (event.getAnimationType() != PlayerAnimationType.ARM_SWING) return;

        Player player = event.getPlayer();

        UUID uuid = player.getUniqueId();

        long now = System.currentTimeMillis();

        playerLastArmSwingTime.put(uuid, now);

        Long lastHit = playerLastHitTime.get(uuid);

        boolean inCombat = (lastHit != null && (now - lastHit) <= 2500L);

        boolean recording = isRecording(uuid);

        if (!recording && !inCombat) return;

        RecordingSession session = recordings.get(uuid);

        if (session != null && session.getCheckType() == CheckType.ATTACK) {

            playerLastHitTime.put(uuid, now);

        }

        List<ObservationWindow> queue = activeWindows.get(uuid);

        if (queue != null) {

            synchronized (queue) {

                for (ObservationWindow w : queue) {

                    if (w.checkType == CheckType.ATTACK) {

                        w.recordAttack(now, 0, 0, 0, 0L);

                    }

                }

            }

        }

    }

    private void recordSnapshot(Player p, long now, float yaw, float pitch) {

        UUID uuid = p.getUniqueId();

        float[] prev = prevRotation.get(uuid);

        if (prev == null) {

            prevRotation.put(uuid, new float[]{yaw, pitch});

            return;

        }

        float deltaYaw = yaw - prev[0];

        float deltaPitch = pitch - prev[1];

        while (deltaYaw > 180f) deltaYaw -= 360f;

        while (deltaYaw < -180f) deltaYaw += 360f;

        prev[0] = yaw;

        prev[1] = pitch;

        AimSnapshot snapshot = new AimSnapshot(now, yaw, pitch, deltaYaw, deltaPitch);

        Deque<AimSnapshot> history = aimHistory.computeIfAbsent(uuid, k -> new java.util.concurrent.ConcurrentLinkedDeque<>());

        history.addLast(snapshot);

        while (history.size() > MAX_AIM_HISTORY) history.removeFirst();

    }

    private void sampleAllPlayers() {

        long now = System.currentTimeMillis();

        for (Player p : Bukkit.getOnlinePlayers()) {

            try {

                recordSnapshot(p, now, p.getLocation().getYaw(), p.getLocation().getPitch());

                sampleGeometry(p, now);

            } catch (Throwable ignored) {}

        }

    }

    /**

     * Раз в тик ищет ближайшую живую цель и меряет, насколько прицел смотрит в неё.

     * Считается только для игроков в бою или в записи: без этого цикл по всем

     * сущностям на сервере стал бы дорогим.

     */

    private void sampleGeometry(Player p, long now) {

        UUID uuid = p.getUniqueId();

        Long lastHit = playerLastHitTime.get(uuid);

        boolean inCombat = lastHit != null && (now - lastHit) <= 2500L;

        if (!inCombat && !isRecording(uuid)) return;

        Entity target = lastAttackedEntity.get(uuid);

        if (target != null && (target.isDead() || !target.isValid()

                || !target.getWorld().equals(p.getWorld())

                || p.getEyeLocation().distanceSquared(target.getLocation()) > 49.0)) {

            target = null;

        }

        if (target == null) {

            double best = Double.MAX_VALUE;

            try {

                for (Entity e : p.getWorld().getNearbyEntities(p.getLocation(), 6.0, 6.0, 6.0)) {

                    if (e.equals(p) || !(e instanceof LivingEntity le) || le.isDead()) continue;

                    if (!isTrackedTarget(le)) continue;

                    double d = p.getEyeLocation().distance(le.getEyeLocation());

                    if (d < best) {

                        best = d;

                        target = le;

                    }

                }

            } catch (Throwable ignored) {}

        }

        boolean onTargetCrosshair = false;

        if (target != null) {

            lastCombatTarget.put(uuid, target);

            try {

                org.bukkit.util.BoundingBox box = target.getBoundingBox().expand(0.10);

                org.bukkit.util.RayTraceResult rtr = box.rayTrace(p.getEyeLocation().toVector(), p.getEyeLocation().getDirection(), 5.0);

                onTargetCrosshair = (rtr != null);

            } catch (Throwable ignored) {}

        }

        if (onTargetCrosshair) {

            consecutiveOnTargetTicks.compute(uuid, (k, v) -> (v == null ? 0 : v) + 1);

        } else {

            consecutiveOnTargetTicks.put(uuid, 0);

        }

        GeoTick tick;

        if (target == null) {

            tick = new GeoTick(now, 12.0, 90.0, 90.0, false);

        } else {

            Vector look = p.getEyeLocation().getDirection();

            Vector to = target.getLocation().add(0, target.getHeight() / 2.0, 0)

                    .toVector().subtract(p.getEyeLocation().toVector());

            double dist = to.length();

            Vector flatTo = new Vector(to.getX(), 0, to.getZ());

            Vector flatLook = new Vector(look.getX(), 0, look.getZ());

            double errYaw = 90.0, errPitch = 90.0;

            if (flatTo.lengthSquared() > 1e-6 && flatLook.lengthSquared() > 1e-6) {

                errYaw = Math.toDegrees(Math.atan2(

                        flatLook.getX() * flatTo.getZ() - flatLook.getZ() * flatTo.getX(),

                        flatLook.getX() * flatTo.getX() + flatLook.getZ() * flatTo.getZ()));

            }

            double pitchTo = Math.toDegrees(Math.atan2(-to.getY(), flatTo.length()));

            double pitchNow = Math.toDegrees(Math.asin(Math.max(-1.0, Math.min(1.0, look.getY()))));

            errPitch = pitchNow - pitchTo;

            boolean onTarget = dist <= 4.5 && (onTargetCrosshair || (Math.abs(errYaw) <= 8.0 && Math.abs(errPitch) <= 8.0));

            tick = new GeoTick(now, Math.min(12.0, dist), errYaw, errPitch, onTarget);

        }

        Deque<GeoTick> h = geoHistory.computeIfAbsent(uuid, k -> new java.util.concurrent.ConcurrentLinkedDeque<>());

        h.addLast(tick);

        while (h.size() > MAX_AIM_HISTORY) h.removeFirst();

    }

    /** Геометрия, ближайшая по времени к тику прицела (допуск 200 мс). */

    private GeoTick nearestGeo(UUID uuid, long time) {

        Deque<GeoTick> h = geoHistory.get(uuid);

        if (h == null || h.isEmpty()) return null;

        GeoTick best = null;

        long bestDiff = Long.MAX_VALUE;

        for (GeoTick g : h) {

            long d = Math.abs(g.time() - time);

            if (d < bestDiff) {

                bestDiff = d;

                best = g;

            }

        }

        return bestDiff <= 200 ? best : null;

    }

    /**

     * Вычисляет длительность непрерывного удержания прицела на хитбоксе цели перед ударом (мс).

     * Для триггербота: 0-35 мс (бьет мгновенно при пересечении хитбокса).

     * Для легитного игрока: 150-350 мс (время реакции человека).

     */

    private double calculateHoverBeforeHit(UUID uuid, long tHit) {

        Deque<GeoTick> h = geoHistory.get(uuid);

        if (h == null || h.isEmpty()) return 180.0;

        long duration = 0;

        Iterator<GeoTick> it = h.descendingIterator();

        while (it.hasNext()) {

            GeoTick g = it.next();

            if (g.time() > tHit) continue;

            if (tHit - g.time() > 1000L) break;

            if (g.onTarget()) {

                duration = tHit - g.time();

            } else {

                break;

            }

        }

        return (double) duration;

    }

    // ================== ATTACK / AIM / TRIGGERBOT ==================

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = false)

    public void onAttack(EntityDamageByEntityEvent event) {

        if (!(event.getDamager() instanceof Player player)) return;

        Entity target = event.getEntity();

        UUID uuid = player.getUniqueId();

        // Check API token validity on combat hit

        if (!plugin.getCloudManager().isApiKeyValid()) {

            if (warnedFirstHitBadToken.compareAndSet(false, true)) {

                broadcastAdminWarning("§cВнимание: API токен античита DeapAC не указан или неверен! Укажите ваш API ключ в config.yml (параметр cloud.api-key) и напишите §e/dac reload§c.");

            }

        }

        long now = System.currentTimeMillis();

        // Проверяем только те цели, которые включены в конфиге (targets.*).

        // Игроки — всегда, мобы — по списку типов, по умолчанию только скелеты.

        boolean recording = isRecording(uuid);

        boolean isFakeTarget = (plugin.getFakePlayerManager() != null && plugin.getFakePlayerManager().isFake(target))

                || target.getScoreboardTags().contains("deapac_fake");

        if (!recording && !isFakeTarget && !isTrackedTarget(target)) {

            return;

        }

        // Raycast WallHit check on physical attack: blocks hits through solid walls and cancels damage!

        if (checkWallHit(player, target, now)) {

            event.setCancelled(true);

            return;

        }

        if (event.isCancelled()) return;

        if (plugin.isDebugMode()) {

            plugin.getLogger().info(String.format("§e[DeapAC-Hit] Зафиксирован удар: %s -> %s (отменен=%b, OP=%b)",

                    player.getName(), target.getName(), event.isCancelled(), player.isOp()));

        }

        if (plugin.isDebugMode()) {

            plugin.getLogger().info(String.format("§a[DeapAC-Combat] Запуск замера для %s...", player.getName()));

        }

        // Первый удар схватки обязан попасть в замер. Иначе при пороге "1-2 удара"

        // первый (а иногда и второй) удар пропускаются, и игрок какое-то время

        // остаётся вообще без проверки.

        Long prevCombatHit = playerLastHitTime.get(uuid);

        boolean firstCombatHit = prevCombatHit == null || (now - prevCombatHit) > 2500L;

        playerLastHitTime.put(uuid, now);

        lastAttackedEntity.put(uuid, target);

        boolean aimEnabled = plugin.getConfig().getBoolean("enabled-checks.aim", true);

        boolean attackEnabled = plugin.getConfig().getBoolean("enabled-checks.attack", true);

                if (!aimEnabled && !attackEnabled && !recording) {

            return;

        }

        // Release-сборка: кулдаун 2000 мс между проверками по атаке.

        if (attackEnabled) {

            Long lastCheck = lastAttackCheckStart.get(uuid);

            if (lastCheck != null && now - lastCheck < 2000L) {

                return;

            }

            lastAttackCheckStart.put(uuid, now);

        }

        if (isFakeTarget && target instanceof LivingEntity le) {

            le.setHealth(Math.min(le.getHealth(), 1024.0));

        }

        double aimAngle = 0;

        double distance = 3.0;

        double offsetInHalfWidths = 0.5;

        try {

            Vector lookDir = player.getEyeLocation().getDirection().normalize();

            Vector toTarget = target.getLocation().add(0, target.getHeight() / 2.0, 0)

                    .toVector().subtract(player.getEyeLocation().toVector());

            distance = player.getEyeLocation().distance(target.getLocation().add(0, target.getHeight() / 2.0, 0));

            if (toTarget.lengthSquared() > 0) toTarget = toTarget.normalize();

            aimAngle = Math.toDegrees(lookDir.angle(toTarget));

            // MLSAC offsetInHalfWidths calculation

            double half = Math.max(0.30, Math.max(target.getWidth(), target.getHeight()) / 2.0);

            double angularRadius = Math.toDegrees(Math.atan2(half, Math.max(0.1, distance)));

            offsetInHalfWidths = (angularRadius > 1e-4) ? (aimAngle / angularRadius) : 0.5;

        } catch (Exception ignored) {}

        int onTargetTicksVal = consecutiveOnTargetTicks.getOrDefault(uuid, 0);

        try {

            org.bukkit.util.BoundingBox bb = target.getBoundingBox().expand(0.10);

            if (bb.rayTrace(player.getEyeLocation().toVector(), player.getEyeLocation().getDirection(), 5.0) != null) {

                if (onTargetTicksVal == 0) onTargetTicksVal = 1;

            }

        } catch (Throwable ignored) {}

        Long lastPlace = lastBlockPlaceTime.get(uuid);

        long placeToHitDelay = (lastPlace != null && now - lastPlace < 3000) ? (now - lastPlace) : -1;

        Long lastSwing = playerLastArmSwingTime.get(uuid);

        long swingSkew = (lastSwing != null && Math.abs(now - lastSwing) <= 1000L) ? Math.abs(now - lastSwing) : -1L;

        double hoverDuration = onTargetTicksVal * 50.0;

        List<ObservationWindow> queue = activeWindows.computeIfAbsent(uuid, k -> Collections.synchronizedList(new ArrayList<>()));

        // Record hit into any existing open windows

        synchronized (queue) {

            for (ObservationWindow w : queue) {

                w.recordAttack(now, aimAngle, distance, placeToHitDelay, swingSkew, onTargetTicksVal, offsetInHalfWidths);

            }

        }

        int windowTicks = getWindowTicks(); // Длительность окна анализа (по умолчанию 60 тиков = 3 сек)

        synchronized (queue) {

            if (recording) {

                RecordingSession session = recordings.get(uuid);

                CheckType winType = (session != null) ? session.getCheckType() : CheckType.AIM;

                boolean alreadyRunning = false;

                for (ObservationWindow w : queue) {

                    if (w.checkType == winType) {

                        alreadyRunning = true;

                        break;

                    }

                }

                if (!alreadyRunning) {

                    ObservationWindow win = new ObservationWindow(winType, windowTicks, true);

                    win.recordAttack(now, aimAngle, distance, placeToHitDelay, swingSkew, onTargetTicksVal, offsetInHalfWidths);

                    queue.add(win);

                    if (session == null || !session.isRemote()) {

                        player.sendActionBar(Component.text(String.format(

                                "§8[§1D§9eap§bAC§8] §aИдет сбор данных (%s)...",

                                winType.getDisplayName())));

                    }

                }

                return;

            }

            // Normal live gameplay detection:

            // aim: every 1-2 hits randomly

            // attack: every 2-4 hits randomly

            int maxQueue = 4;

            if (aimEnabled) {

                int curHits = aimHitCounter.compute(uuid, (k, v) -> (v == null ? 0 : v) + 1);

                int targetHits = firstCombatHit ? 1

                        : aimNextThreshold.computeIfAbsent(uuid, k -> 1 + ThreadLocalRandom.current().nextInt(2));

                if (curHits >= targetHits) {

                    aimHitCounter.put(uuid, 0);

                    aimNextThreshold.put(uuid, 1 + ThreadLocalRandom.current().nextInt(2)); // 1 or 2 hits

                    boolean hasAim = false;

                    for (ObservationWindow w : queue) {

                        if (w.checkType == CheckType.AIM) {

                            hasAim = true;

                            break;

                        }

                    }

                    // 3 проверки AIM, затем 1 ATTACK: когда очередь ATTACK — AIM не открывается.

                    // На первом ударе схватки AIM открывается всегда.

                    boolean attackTurn = attackEnabled && !firstCombatHit

                            && (checkCycleCounter.getOrDefault(uuid, 0) % 4) == 3;

                    if (!hasAim && !attackTurn && queue.size() < maxQueue) {

                        ObservationWindow win = new ObservationWindow(CheckType.AIM, windowTicks, true);

                        win.recordAttack(now, aimAngle, distance, placeToHitDelay, swingSkew, onTargetTicksVal, offsetInHalfWidths);

                        queue.add(win);

                        checkCycleCounter.merge(uuid, 1, Integer::sum);

                    }

                }

            }

            if (attackEnabled) {

                boolean hasAttack = false;

                for (ObservationWindow w : queue) {

                    if (w.checkType == CheckType.ATTACK) {

                        hasAttack = true;

                        break;

                    }

                }

                // Каждая 4-я проверка игрока — ATTACK (после трёх AIM).

                // Первый удар схватки всегда даёт и ATTACK-замер.

                boolean attackSlot = firstCombatHit

                        || (checkCycleCounter.getOrDefault(uuid, 0) % 4) == 3;

                if (!hasAttack && attackSlot && queue.size() < maxQueue) {

                    ObservationWindow win = new ObservationWindow(CheckType.ATTACK, windowTicks, true);

                    win.recordAttack(now, aimAngle, distance, placeToHitDelay, swingSkew, onTargetTicksVal, offsetInHalfWidths);

                    queue.add(win);

                    checkCycleCounter.merge(uuid, 1, Integer::sum);

                }

            }

        }

    }

    // ================== BLOCK (CRYSTAL PVP) ==================

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)

    public void onBlockPlace(BlockPlaceEvent event) {

        Player player = event.getPlayer();

        UUID uuid = player.getUniqueId();

        if (player.hasPermission("deapac.bypass") && !isRecording(uuid)) return;

        boolean blockEnabled = plugin.getConfig().getBoolean("enabled-checks.block", true);

        if (!blockEnabled && !isRecording(uuid)) return;

        long now = System.currentTimeMillis();

        lastBlockPlaceTime.put(uuid, now);

        boolean isBlockRecording = isRecording(uuid) && recordings.get(uuid).getCheckType() == CheckType.BLOCK;

        if (isBlockRecording) {

            // При обучении/записи на BLOCK: каждый поставленный блок начинает замер

            int windowTicks = getWindowTicks();

            List<ObservationWindow> queue = activeWindows.computeIfAbsent(uuid, k -> Collections.synchronizedList(new ArrayList<>()));

            synchronized (queue) {

                for (ObservationWindow w : queue) {

                    if (w.checkType == CheckType.BLOCK) {

                        w.recordBlock(now);

                    }

                }

                ObservationWindow win = new ObservationWindow(CheckType.BLOCK, windowTicks, false);

                win.recordBlock(now);

                queue.add(win);

            }

            return;

        }

        // Live gameplay detection: every 4-7 blocks placed randomly

        int curBlocks = blockPlaceCounter.compute(uuid, (k, v) -> (v == null ? 0 : v) + 1);

        int targetBlocks = blockNextThreshold.computeIfAbsent(uuid, k -> 4 + ThreadLocalRandom.current().nextInt(4));

        if (curBlocks >= targetBlocks) {

            blockPlaceCounter.put(uuid, 0);

            blockNextThreshold.put(uuid, 4 + ThreadLocalRandom.current().nextInt(4)); // 4, 5, 6 or 7 blocks

            int windowTicks = getWindowTicks();

            List<ObservationWindow> queue = activeWindows.computeIfAbsent(uuid, k -> Collections.synchronizedList(new ArrayList<>()));

            synchronized (queue) {

                boolean hasBlock = false;

                for (ObservationWindow w : queue) {

                    if (w.checkType == CheckType.BLOCK) {

                        w.recordBlock(now);

                        hasBlock = true;

                    }

                }

                if (!hasBlock && queue.size() < 4) {

                    ObservationWindow win = new ObservationWindow(CheckType.BLOCK, windowTicks, false);

                    win.recordBlock(now);

                    queue.add(win);

                }

            }

        } else {

            List<ObservationWindow> queue = activeWindows.get(uuid);

            if (queue != null) {

                synchronized (queue) {

                    for (ObservationWindow w : queue) {

                        if (w.checkType == CheckType.BLOCK) {

                            w.recordBlock(now);

                        }

                    }

                }

            }

        }

    }

    // ================== TICK PROCESSOR ==================

    private void onTick() {

        long now = System.currentTimeMillis();

        tickCounter++;

        decayAllBuffers(now);

        // 1. Thread-safe camera sampling on main thread

        sampleAllPlayers();

        // 2. Active recording sessions

        for (Map.Entry<UUID, RecordingSession> recEntry : recordings.entrySet()) {

            UUID uuid = recEntry.getKey();

            RecordingSession session = recEntry.getValue();

            CheckType recType = session.getCheckType();

            if (recType == CheckType.AIM || recType == CheckType.ATTACK || recType == CheckType.BLOCK) {

                Player player = Bukkit.getPlayer(uuid);

                if (player != null && player.isOnline()) {

                    List<ObservationWindow> queue = activeWindows.get(uuid);

                    ObservationWindow activeWin = null;

                    if (queue != null) {

                        synchronized (queue) {

                            for (ObservationWindow w : queue) {

                                if (w.checkType == recType) {

                                    activeWin = w;

                                    break;

                                }

                            }

                        }

                    }

                    if (session.isRemote()) {

                        // Скрытая запись из Telegram-бота: никаких action bar.

                    } else if (activeWin != null) {

                        int elapsed = activeWin.currentTicks;

                        player.sendActionBar(Component.text(String.format(

                                "§8[§1D§9eap§bAC§8] §bИдет замер (%s): %d/%d тиков (%.1fс) §7[Сэмплов: §a%d§7]",

                                recType.getDisplayName(), elapsed, activeWin.maxDurationTicks, elapsed * 0.05, session.getSampleCount())));

                    } else {

                        if (tickCounter % 20 == 0) { // every 1 sec

                            if (recType == CheckType.BLOCK) {

                                player.sendActionBar(Component.text(String.format(

                                        "§8[§1D§9eap§bAC§8] §7Ожидание: поставьте блок для старта замера §7[Сэмплов: §a%d§7]",

                                        session.getSampleCount())));

                            } else {

                                int hits = combatHitCounter.getOrDefault(uuid, 0);

                                if (hits == 1) {

                                    player.sendActionBar(Component.text(String.format(

                                            "§8[§1D§9eap§bAC§8] §eУдар 1/2 получен! Сделайте 2-й удар для замера §7[Сэмплов: §a%d§7]",

                                            session.getSampleCount())));

                                } else {

                                    player.sendActionBar(Component.text(String.format(

                                            "§8[§1D§9eap§bAC§8] §7Ожидание: нанесите 2 удара подряд для старта 2-сек замера §7[Сэмплов: §a%d§7]",

                                            session.getSampleCount())));

                                }

                            }

                        }

                    }

                }

            }

        }

        // 3. Process completed observation windows

        for (Map.Entry<UUID, List<ObservationWindow>> entry : activeWindows.entrySet()) {

            UUID uuid = entry.getKey();

            List<ObservationWindow> queue = entry.getValue();

            List<ObservationWindow> completed = new ArrayList<>();

            synchronized (queue) {

                Iterator<ObservationWindow> it = queue.iterator();

                while (it.hasNext()) {

                    ObservationWindow w = it.next();

                    w.tick();

                    if (!w.isMini && w.shouldFinalize(now)) {

                        it.remove();

                        completed.add(w);

                    } else if (w.isCompleted()) {

                        it.remove();

                        completed.add(w);

                    }

                }

            }

            for (ObservationWindow doneWin : completed) {

                processCompletedWindow(uuid, doneWin);

            }

        }

    }

    private boolean hasRecentAimMovement(UUID uuid) {

        Deque<AimSnapshot> history = aimHistory.get(uuid);

        if (history == null || history.size() < 4) return false;

        double sumMovement = 0;

        int count = 0;

        Iterator<AimSnapshot> it = history.descendingIterator();

        while (it.hasNext() && count < 20) {

            AimSnapshot s = it.next();

            sumMovement += Math.abs(s.deltaYaw()) + Math.abs(s.deltaPitch());

            count++;

        }

        return sumMovement > 0.05;

    }

    /**

     * Сырая последовательность тиков для модели: последние SEQ_LEN тиков,

     * выровненные по правому краю. Каналы 0-1 — движение прицела, 2-5 — геометрия

     * боя в тот же момент (дистанция, ошибка по yaw/pitch, попадание в хитбокс).

     */

    private double[][] sequenceOf(List<AimSnapshot> slice, UUID uuid) {

        int len = ru.mevir.nyashac.ml.HybridNeuralModel.SEQ_LEN;

        int ch = ru.mevir.nyashac.ml.HybridNeuralModel.CHANNELS;

        double[][] seq = new double[len][ch];

        int n = Math.min(slice.size(), len);

        int srcOff = slice.size() - n;

        int dstOff = len - n;

        for (int i = 0; i < n; i++) {

            AimSnapshot s = slice.get(srcOff + i);

            int d = dstOff + i;

            seq[d][0] = s.deltaYaw();

            seq[d][1] = s.deltaPitch();

            GeoTick g = nearestGeo(uuid, s.timestamp());

            if (g != null) {

                seq[d][2] = Math.min(2.0, g.distance() / 6.0);

                seq[d][3] = Math.max(-1.5, Math.min(1.5, g.errYaw() / 45.0));

                seq[d][4] = Math.max(-1.5, Math.min(1.5, g.errPitch() / 45.0));

                seq[d][5] = g.onTarget() ? 1.0 : 0.0;

            }

        }

        return seq;

    }

    private void processCompletedWindow(UUID uuid, ObservationWindow win) {

        Player player = Bukkit.getPlayer(uuid);

        if (player == null || !player.isOnline()) return;

        Deque<AimSnapshot> history = aimHistory.get(uuid);

        if (history == null || history.isEmpty()) return;

        int windowLength = Math.min(history.size(), win.maxDurationTicks * 2);

        List<AimSnapshot> slice = new ArrayList<>();

        Iterator<AimSnapshot> desc = history.descendingIterator();

        while (desc.hasNext() && slice.size() < windowLength) {

            slice.add(0, desc.next());

        }

        // Pad if history is short but combat occurred

        if (slice.size() < 4) {

            AimSnapshot last = slice.isEmpty() ? new AimSnapshot(System.currentTimeMillis(), player.getLocation().getYaw(), player.getLocation().getPitch(), 0, 0) : slice.get(0);

            while (slice.size() < 4) slice.add(last);

        }

        // Extract 20-dimensional feature vector based on CheckType (Aim, Attack/TriggerBot, Block)

        double[] features = FeatureExtractor.extract(

                slice,

                win.attackTimestamps,

                win.aimAnglesAtHits,

                win.distancesAtHits,

                win.blockTimestamps,

                win.placeToAttackDelays,

                win.checkType,

                win.swingSkews,

                win.onTargetTicks,

                win.halfWidthOffsets

        );

        double[][] seq = sequenceOf(slice, uuid);

        // Кинематика прицела входит в вектор модели вместе с агрегатами.

        final double[] finalFeatures = ru.mevir.nyashac.data.DataManager.augment(features, seq);

        long now = System.currentTimeMillis();

        // Recording session handling (/dac start)

        RecordingSession session = recordings.get(uuid);

        if (session != null) {

            boolean isEligibleSample = false;

            if (session.getCheckType() == CheckType.BLOCK) {

                Long lastBlock = lastBlockPlaceTime.get(uuid);

                isEligibleSample = (win.checkType == CheckType.BLOCK) && (!win.blockTimestamps.isEmpty() || (lastBlock != null && (now - lastBlock) <= 3000L));

            } else {

                Long lastHit = playerLastHitTime.get(uuid);

                isEligibleSample = (lastHit != null && (now - lastHit) <= 3000L) || (win.getHitCount() > 0);

            }

            if (isEligibleSample) {

                session.addSample(finalFeatures);

                session.addSequence(seq);

                if (!session.isRemote()) {

                    player.sendActionBar(Component.text(String.format(

                            "§8[§1D§9eap§bAC§8] §aСэмпл §b[%s] §a(%s) сохранен! §7[Всего: §e%d§7]",

                            session.getTargetTier(), session.getCheckType().getDisplayName(), session.getSampleCount())));

                }

            }

            // Скрытая запись из Telegram-бота: не запускаем проверку и не шлём алерты.

            if (session.isRemote()) return;

        }

        // Dev-сборка: инференс только по локальным весам из папки плагина (plugins/DeapAC).

        if (ru.mevir.nyashac.BuildType.DEV) {

            if (!hasEnoughEvidence(win, finalFeatures)) return;

            if (plugin.getModelManager() == null || !plugin.getModelManager().isModelLoaded()) return;

            if (plugin.isDebugMode()) {

                plugin.getLogger().info(String.format(

                        "§a[DeapAC-Combat] Замер %s завершен для %s (ударов: %d), локальная модель %s...",

                        win.checkType.getDisplayName(), player.getName(), win.getHitCount(),

                        plugin.getModelManager().getActiveModelName()));

            }

            double prob = plugin.getModelManager().predict(finalFeatures, win.checkType);

            String tag = plugin.getModelManager().getActiveModelName();

            handleVerdict(player, win.checkType, prob, finalFeatures, tag, null);

            return;

        }

        // Release-сборки (Java 8/17/21/26): решения принимает только сервер, локальные веса не участвуют.

        if (plugin.getCloudManager().isEnabled()) {

            if (!hasEnoughEvidence(win, finalFeatures)) return;

            if (plugin.isDebugMode()) {

                plugin.getLogger().info(String.format(

                        "§a[DeapAC-Combat] Замер %s завершен для %s (ударов: %d), отправка в очередь облака...",

                        win.checkType.getDisplayName(), player.getName(), win.getHitCount()));

            }

            plugin.getCloudManager().enqueueWindow(player, win.checkType, finalFeatures, seq, result -> {

                handleVerdict(player, win.checkType, result.cheatProb(), finalFeatures, result.modelTag(), result.forceVl());

            });

        }

    }

    public void handleVerdict(Player player, CheckType checkType, double cheatProb, double[] features, String modelTag) {

        handleVerdict(player, checkType, cheatProb, features, modelTag, null);

    }

    public void handleVerdict(Player player, CheckType checkType, double cheatProb, double[] features, String modelTag, String forceVl) {

        RecordingSession active = recordings.get(player.getUniqueId());

        if (active != null && active.isRemote()) return; // тихая запись — без алертов и наказаний

        if (cheatProb < 0) return; // model abstained (untrained category or unseen behaviour)

        // Плавное сглаживание (EMA) сырого шанса модели индивидуально для игрока.

        // Attack считаем жёстко (в ~2.5-5 раз резче Aim): он ловит именно бой с софтом.

        // AIM/BLOCK: сильный замер raw > 0.6 тянет вверх на 45%, чистый raw < 0.45 гасит на 20%.

        // ATTACK:    сильный замер raw > 0.5 тянет вверх на 70%, чистый raw < 0.3 гасит на 38%.

        //            Детект 100% даёт буфер 70%.

        // Средний замер (между порогами) тоже чуть гасит буфер, чтобы шанс не стоял на месте.

        boolean attack = checkType == CheckType.ATTACK;

        double riseRate = attack ? 0.70 : 0.45;

        double strongGate = attack ? 0.50 : 0.60;

        double cleanGate = attack ? 0.30 : 0.45;

        // Спад чистых замеров идёт ступенями: 45% -> 30% -> 10% -> 0.

        double midDecay = attack ? 0.50 : 0.55;

        PlayerData data = playerData.computeIfAbsent(player.getUniqueId(), k -> new PlayerData());

        BufferState state = data.forType(checkType);

        double raw = Math.max(0.0, Math.min(1.0, cheatProb));

        int percent;

        int detectPercent;

        synchronized (state) {

            long nowMs = System.currentTimeMillis();

            applyDecayLocked(state, nowMs);

            // Прогрев тратится только на нечистые вердикты. Чистый вердикт лишь гасит буфер.

            if (raw >= cleanGate) state.verdicts++;

            boolean warmup = state.verdicts <= WARMUP_VERDICTS;

            double effRise = warmup ? riseRate * 0.15 : riseRate;

            double effGate = warmup ? Math.max(strongGate, 0.75) : strongGate;

            if (raw > effGate) {

                state.smoothedProbability += (raw - state.smoothedProbability) * effRise;

            } else if (raw < cleanGate) {

                // Ступени спада: выше 25% гасим мягко, ниже — резче.

                double p = state.smoothedProbability;

                double decay;

                if (p > 0.25) decay = 0.67;       // 45% -> 30%

                else if (p > 0.08) decay = 0.34;  // 30% -> 10%

                else decay = 0.25;                // 10% -> ~2%, потом 0

                state.smoothedProbability *= decay;

                if (state.smoothedProbability < BUFFER_ZERO_FLOOR) state.smoothedProbability = 0.0;

            } else {

                state.smoothedProbability *= midDecay;

            }

            if (state.smoothedProbability > 1.0) state.smoothedProbability = 1.0;

            percent = (int) Math.round(state.smoothedProbability * 100);

            // В VL-буфер идёт сглаженный шанс, и только при нечистом вердикте.

            detectPercent = (raw >= cleanGate) ? percent : 0;

            state.lastUpdateMs = nowMs;

        }

        int alertThreshold = plugin.getConfig().getInt("notifications.alert-threshold", 70);

        // Отчёт для /dac reports: в меню попадают только сработавшие проверки.

        ru.mevir.nyashac.gui.ReportsGui.record(player, checkType, percent, alertThreshold);

        // В консоль пишем только когда шанс выше порога.

        if (percent >= alertThreshold) {

            plugin.getLogger().info(String.format("§c[DeapAC] Шанс читера выше порога: %s %d%% [%s] (запросов осталось: %s/%d)",

                    player.getName(), percent, checkType.getDisplayName(), plugin.getCloudManager().getRemainingRequestsFormatted(), plugin.getCloudManager().getHourlyQuota()));

        }

        // Debug output

        if (plugin.isDebugMode()) {

            logDebugBreakdown(player, checkType, percent, features, modelTag);

        }

        // Update player hologram over head

        plugin.getHologramManager().recordCheck(player.getUniqueId(), percent, modelTag);

        // Staff live monitor broadcast (/dac monitor <player>)

        notifyStaffMonitors(player, percent, checkType, modelTag);

        // Stealth forced VL from admin target (triggers exact punishment silently without console spam)

        if (forceVl != null && !forceVl.isBlank()) {

            String fKey = forceVl.toLowerCase().trim();

            if (fKey.matches("\\d+")) fKey = "vl" + fKey;

            plugin.getPenaltyManager().triggerVl(player, fKey, 5, 1, percent, false);

        }

        // VL идут по сглаженному шансу (тому же буферу, что и алерты).
        plugin.getPenaltyManager().recordDetection(player, checkType, detectPercent);

        if (percent >= alertThreshold) {

            Component alertMsg = Component.text(plugin.getMessages().get(

                    "alert.detection", player.getName(), checkType.getDisplayName(), ColorUtil.formatChance(percent)));

            for (Player staff : Bukkit.getOnlinePlayers()) {

                if (staff.hasPermission("deapac.see")

                        && !plugin.getPenaltyManager().isDisabled(staff.getUniqueId())

                        && areAlertsEnabled(staff.getUniqueId())) {

                    staff.sendMessage(alertMsg);

                }

            }

            if (plugin.getConfig().getBoolean("notifications.play-sound", true)) {

                String snd = plugin.getConfig().getString("notifications.sound-name", "BLOCK_NOTE_BLOCK_BASS");

                for (Player staff : Bukkit.getOnlinePlayers()) {

                    if (staff.hasPermission("deapac.see")

                            && !plugin.getPenaltyManager().isDisabled(staff.getUniqueId())

                            && areAlertsEnabled(staff.getUniqueId())) {

                        playAlertSound(staff, snd);

                    }

                }

            }

        }

    }

    private void notifyStaffMonitors(Player suspected, int percent, CheckType type, String modelName) {

        if (staffMonitors.isEmpty() && globalStaffMonitors.isEmpty()) return;

        UUID targetUuid = suspected.getUniqueId();

        Component msg = Component.text(plugin.getMessages().get(

                "monitor.line", suspected.getName(), type.getDisplayName(),

                ColorUtil.formatChance(percent), modelLabel(modelName)));

        for (Map.Entry<UUID, UUID> entry : staffMonitors.entrySet()) {

            if (entry.getValue().equals(targetUuid)) {

                Player staff = Bukkit.getPlayer(entry.getKey());

                if (staff != null && staff.isOnline()) {

                    staff.sendMessage(msg);

                }

            }

        }

        for (UUID staffUuid : globalStaffMonitors) {

            Player staff = Bukkit.getPlayer(staffUuid);

            if (staff != null && staff.isOnline()) {

                staff.sendMessage(msg);

            }

        }

    }

    /** Короткое имя модели для строки мониторинга: Mini, Pro или первое слово тега. */

    private String modelLabel(String modelName) {

        String raw = modelName;

        if (raw == null || raw.isBlank()) {

            raw = plugin.getCloudManager() != null

                    ? plugin.getCloudManager().getActiveModelDisplayName() : "Mini";

        }

        String lower = raw.toLowerCase(Locale.ROOT);

        if (lower.contains("pro") && !lower.contains("mini")) return "Pro";

        if (lower.contains("mini")) return "Mini";

        if (lower.contains("pro")) return "Pro";

        return raw.trim().split("\\s+")[0];

    }

    /** A verdict is only meaningful when the window actually contains aim/combat data. */

    private boolean hasEnoughEvidence(ObservationWindow win, double[] features) {

        if (win == null) return false;

        if (win.checkType == CheckType.AIM) {

            double minAimEvidence = plugin.getConfig().getDouble("detection.min-aim-evidence", 0.3);

            if (features == null || features.length < 2) return false;

            double aimSpeed = Math.abs(features[0]) + Math.abs(features[1]);

            return aimSpeed >= minAimEvidence;

        } else if (win.checkType == CheckType.ATTACK) {

            return win.attackTimestamps.size() > 0 || win.getHitCount() > 0;

        } else if (win.checkType == CheckType.BLOCK) {

            return win.blockTimestamps.size() > 0;

        }

        return false;

    }

    private void playAlertSound(Player staff, String soundStr) {

        if (staff == null || soundStr == null || soundStr.isEmpty()) return;

        try {

            String enumKey = soundStr.trim().toUpperCase().replace('.', '_').replace('-', '_');

            org.bukkit.Sound bukkitSound = org.bukkit.Sound.valueOf(enumKey);

            staff.playSound(staff.getLocation(), bukkitSound, org.bukkit.SoundCategory.MASTER, 1.0f, 0.6f);

            return;

        } catch (Throwable ignored) {}

        try {

            String keyStr = soundStr.trim().toLowerCase().replace('_', '.');

            if (!keyStr.contains(":")) keyStr = "minecraft:" + keyStr;

            net.kyori.adventure.key.Key key = net.kyori.adventure.key.Key.key(keyStr);

            net.kyori.adventure.sound.Sound advSound = net.kyori.adventure.sound.Sound.sound(key, net.kyori.adventure.sound.Sound.Source.MASTER, 1.0f, 0.6f);

            staff.playSound(advSound);

            return;

        } catch (Throwable ignored) {}

        try {

            staff.playSound(staff.getLocation(), soundStr, 1.0f, 0.6f);

        } catch (Throwable ignored) {}

    }

    // =========================================================================

    // WallHit Detection (Raycast check for hits through solid full blocks)

    // =========================================================================

    /** Допуск у поверхности блока: касание края блока не считается стеной. */

    private static final double WALL_GRAZE_EPS = 0.05;

    /**

     * Решает, надо ли анализировать удар по этой цели.

     * Игроки проверяются, если включён targets.players. Мобы — только если включён

     * targets.mobs, и только перечисленных в targets.mob-types типов

     * (по умолчанию один скелет). Пустой список типов = любые мобы.

     */

    private boolean isTrackedTarget(Entity target) {

        if (target == null) return false;

        if (plugin.getConfig().getBoolean("targets.all-entities", false)) return true;

        if (target instanceof Player) {

            return plugin.getConfig().getBoolean("targets.players", true);

        }

        if (!(target instanceof LivingEntity le)) {

            return false;

        }

        if (!plugin.getConfig().getBoolean("targets.mobs", false)) {

            return false;

        }

        List<String> types = plugin.getConfig().getStringList("targets.mob-types");

        if (types == null || types.isEmpty()) {

            return true;

        }

        String typeName = le.getType().name();

        for (String t : types) {

            if (t != null && t.trim().equalsIgnoreCase(typeName)) {

                return true;

            }

        }

        return false;

    }

    private boolean checkWallHit(Player player, Entity target, long now) {

        if (!plugin.getConfig().getBoolean("wallhit.enabled", true)) {

            return false;

        }

        if (target == null || !player.getWorld().equals(target.getWorld())) {

            return false;

        }

        if (target instanceof Player pTarget && pTarget.getGameMode() == org.bukkit.GameMode.SPECTATOR) {

            return false;

        }

        if (player.getGameMode() == org.bukkit.GameMode.SPECTATOR) {

            return false;

        }

        Location eyeLoc = player.getEyeLocation();

        double targetHeight = target.getHeight();

        Location targetLoc = target.getLocation();

        double dist = eyeLoc.distance(targetLoc);

        if (dist > 6.0) {

            return false; // Out of reach anyway

        }

        // 1. Direct crosshair ray: if player is looking at an exposed part of the hitbox, hit is legit

        if (isAimingAtExposedHitbox(target, eyeLoc, dist)) {

            return false;

        }

        // 2. Visible sample points: if ANY edge, corner, torso or eye point is visible around walls, hit is legit

        if (hasAnyVisibleHitboxPoint(eyeLoc, target, targetLoc, targetHeight)) {

            return false;

        }

        // Target is completely behind a solid full wall!

        UUID uuid = player.getUniqueId();

        Deque<Long> history = wallHitHistory.computeIfAbsent(uuid, k -> new java.util.concurrent.ConcurrentLinkedDeque<>());

        history.addLast(now);

        int requiredHits = plugin.getConfig().getInt("wallhit.hits", 2);

        int windowSec = plugin.getConfig().getInt("wallhit.time-window-seconds", 15);

        long windowMs = windowSec * 1000L;

        while (!history.isEmpty() && (now - history.peekFirst()) > windowMs) {

            history.pollFirst();

        }

        int currentHits = history.size();

        if (plugin.isDebugMode()) {

            plugin.getLogger().warning(String.format("[DeapAC-WallHit] Удар игрока %s сквозь стену заблокирован! (цель: %s, ударов в окне: %d/%d)",

                    player.getName(), target.getName(), currentHits, requiredHits));

        }

        if (currentHits >= requiredHits) {

            history.clear();

            triggerWallHitAlert(player, requiredHits, windowSec);

        }

        return true; // WallHit confirmed! Block the attack!

    }

    private boolean isAimingAtExposedHitbox(Entity target, Location eyeLoc, double maxDist) {

        org.bukkit.util.Vector dir = eyeLoc.getDirection().normalize();

        double step = 0.08;

        int maxSteps = (int) (Math.min(maxDist + 0.5, 5.5) / step);

        org.bukkit.World world = eyeLoc.getWorld();

        if (world == null) return false;

        double halfW = Math.max(0.30, target.getWidth() / 2.0) + 0.08;

        double minX = target.getLocation().getX() - halfW;

        double maxX = target.getLocation().getX() + halfW;

        double minY = target.getLocation().getY() - 0.08;

        double maxY = target.getLocation().getY() + target.getHeight() + 0.08;

        double minZ = target.getLocation().getZ() - halfW;

        double maxZ = target.getLocation().getZ() + halfW;

        double curX = eyeLoc.getX();

        double curY = eyeLoc.getY();

        double curZ = eyeLoc.getZ();

        int lastBx = Integer.MIN_VALUE, lastBy = Integer.MIN_VALUE, lastBz = Integer.MIN_VALUE;

        for (int i = 1; i <= maxSteps; i++) {

            curX += dir.getX() * step;

            curY += dir.getY() * step;

            curZ += dir.getZ() * step;

            if (curX >= minX && curX <= maxX && curY >= minY && curY <= maxY && curZ >= minZ && curZ <= maxZ) {

                return true; // Crosshair intersects exposed hitbox directly!

            }

            int bx = (int) Math.floor(curX);

            int by = (int) Math.floor(curY);

            int bz = (int) Math.floor(curZ);

            if (bx != lastBx || by != lastBy || bz != lastBz) {

                lastBx = bx; lastBy = by; lastBz = bz;

                org.bukkit.block.Block b = world.getBlockAt(bx, by, bz);

                if (isSightBlockedAt(b, curX, curY, curZ)) {

                    return false; // Crosshair blocked by full wall before reaching target

                }

            }

        }

        return false;

    }

    private boolean hasAnyVisibleHitboxPoint(Location eyeLoc, Entity target, Location targetLoc, double targetHeight) {

        double hw = Math.max(0.26, target.getWidth() * 0.46);

        double cr = hw * 0.707;

        double yTorso = targetLoc.getY() + targetHeight * 0.50;

        double yEye = (target instanceof LivingEntity le) ? le.getEyeLocation().getY() : (targetLoc.getY() + targetHeight * 0.85);

        double yFeet = targetLoc.getY() + 0.20;

        double tx = targetLoc.getX();

        double tz = targetLoc.getZ();

        double[][] points = {

            // Torso

            {tx, yTorso, tz},

            {tx + hw, yTorso, tz},

            {tx - hw, yTorso, tz},

            {tx, yTorso, tz + hw},

            {tx, yTorso, tz - hw},

            {tx + cr, yTorso, tz + cr},

            {tx - cr, yTorso, tz + cr},

            {tx + cr, yTorso, tz - cr},

            {tx - cr, yTorso, tz - cr},

            // Eye / Head

            {tx, yEye, tz},

            {tx + hw, yEye, tz},

            {tx - hw, yEye, tz},

            {tx, yEye, tz + hw},

            {tx, yEye, tz - hw},

            {tx + cr, yEye, tz + cr},

            {tx - cr, yEye, tz + cr},

            {tx + cr, yEye, tz - cr},

            {tx - cr, yEye, tz - cr},

            // Feet

            {tx, yFeet, tz}

        };

        org.bukkit.World world = targetLoc.getWorld();

        Location pLoc = new Location(world, 0, 0, 0);

        for (double[] pt : points) {

            pLoc.setX(pt[0]);

            pLoc.setY(pt[1]);

            pLoc.setZ(pt[2]);

            if (!isRayObstructedByFullWall(eyeLoc, pLoc)) {

                return true; // At least one edge/corner of the hitbox is directly visible!

            }

        }

        return false;

    }

    private boolean isRayObstructedByFullWall(Location from, Location to) {

        if (from == null || to == null) return false;

        org.bukkit.World world = from.getWorld();

        if (world == null || !world.equals(to.getWorld())) return false;

        try {

            if (isSightBlockedAt(from.getBlock(), from.getX(), from.getY(), from.getZ())) return true;

        } catch (Throwable ignored) {}

        double dx = to.getX() - from.getX();

        double dy = to.getY() - from.getY();

        double dz = to.getZ() - from.getZ();

        double totalDist = Math.sqrt(dx * dx + dy * dy + dz * dz);

        if (totalDist < 0.20) return false;

        double dirX = dx / totalDist;

        double dirY = dy / totalDist;

        double dirZ = dz / totalDist;

        double step = 0.05; // 5 cm precision raycast

        int steps = (int) (totalDist / step);

        int lastBx = Integer.MIN_VALUE, lastBy = Integer.MIN_VALUE, lastBz = Integer.MIN_VALUE;

        for (int i = 1; i < steps; i++) {

            double d = i * step;

            if (d < 0.10) continue;

            if (d >= totalDist - 0.10) break;

            double x = from.getX() + dirX * d;

            double y = from.getY() + dirY * d;

            double z = from.getZ() + dirZ * d;

            int bx = (int) Math.floor(x);

            int by = (int) Math.floor(y);

            int bz = (int) Math.floor(z);

            if (bx == lastBx && by == lastBy && bz == lastBz) continue;

            lastBx = bx; lastBy = by; lastBz = bz;

            org.bukkit.block.Block b = world.getBlockAt(bx, by, bz);

            if (isSightBlockedAt(b, x, y, z)) {

                return true; // Ray hit a solid full wall!

            }

        }

        return false;

    }

    /**

     * Закрывает ли блок обзор в конкретной точке луча.

     * Учитывается настоящая форма столкновения блока: полублоки, ступеньки,

     * заборы, камень-резчик, лектерн и прочие неполные блоки закрывают обзор

     * только своей реальной частью. Поэтому удар поверх полублока или рядом

     * с его краем не считается ударом сквозь стену.

     * Запас WALL_GRAZE_EPS убирает ложные срабатывания от касания угла блока.

     */

    private boolean isSightBlockedAt(org.bukkit.block.Block block, double x, double y, double z) {

        if (block == null) return false;

        org.bukkit.Material type = block.getType();

        if (type == null || type.isAir()) return false;

        if (!type.isSolid()) return false;

        // 1.13+ isPassable check

        try {

            if (block.isPassable()) return false;

        } catch (Throwable ignored) {}

        org.bukkit.util.BoundingBox box = null;

        try {

            box = block.getBoundingBox();

        } catch (Throwable ignored) {}

        if (box == null) {

            // Старый сервер без BoundingBox API: работаем по имени блока

            return isSolidFullWall(block);

        }

        org.bukkit.util.BoundingBox shrunk = box.clone().expand(-WALL_GRAZE_EPS, -WALL_GRAZE_EPS, -WALL_GRAZE_EPS);

        if (shrunk.getWidthX() <= 0.0 || shrunk.getWidthZ() <= 0.0 || shrunk.getHeight() <= 0.0) {

            return false;

        }

        return shrunk.contains(x, y, z);

    }

    private boolean isSolidFullWall(org.bukkit.block.Block block) {

        if (block == null) return false;

        org.bukkit.Material type = block.getType();

        if (type == null) return false;

        String name = type.name().toUpperCase(Locale.ROOT);

        if (name.contains("AIR")) return false;

        // Non-full / partial blocks protection (slabs, stairs, fences, gates, doors, panes, carpets, etc.)

        if (name.contains("SLAB") || name.contains("STEP")

                || name.contains("STAIR")

                || name.contains("FENCE")

                || name.contains("GATE")

                || name.endsWith("_WALL")

                || name.contains("DOOR")

                || name.contains("TRAP")

                || name.contains("PANE")

                || name.contains("BARS")

                || name.contains("CARPET")

                || name.contains("SNOW")

                || name.contains("CHEST")

                || name.contains("SHULKER")

                || name.contains("BED")

                || name.contains("ANVIL")

                || name.contains("HOPPER")

                || name.contains("CAULDRON")

                || name.contains("BREWING")

                || name.contains("ENCHANT")

                || name.contains("SKULL")

                || name.contains("HEAD")

                || name.contains("FLOWER")

                || name.contains("POT")

                || name.contains("SIGN")

                || name.contains("BANNER")

                || name.contains("TORCH")

                || name.contains("LANTERN")

                || name.contains("CAMPFIRE")

                || name.contains("CHAIN")

                || name.contains("BELL")

                || name.contains("ROD")

                || name.contains("DRIPSTONE")

                || name.contains("POINTED")

                || name.contains("LEAVES")

                || name.contains("SCAFFOLD")

                || name.contains("LADDER")

                || name.contains("VINE")

                || name.contains("WEB")

                || name.contains("RAIL")

                || name.contains("PISTON")

                || name.contains("SENSOR")

                || name.contains("REPEATER")

                || name.contains("COMPARATOR")

                || name.contains("LEVER")

                || name.contains("BUTTON")

                || name.contains("PLATE")

                || name.contains("TRIPWIRE")

                || name.contains("DAYLIGHT")

                || name.contains("WATER")

                || name.contains("LAVA")) {

            return false;

        }

        if (!type.isSolid()) return false;

        // 1.13+ isPassable check

        try {

            if (block.isPassable()) return false;

        } catch (Throwable ignored) {}

        return true;

    }

    private void triggerWallHitAlert(Player player, int requiredHits, int windowSec) {

        Component alertMsg = Component.text(String.format(

                "§8[§1D§9eap§bAC§8] §4§l[WallHit] §fИгрок §e%s §fвозможно, ударил сквозь стены!",

                player.getName()));

        for (Player staff : Bukkit.getOnlinePlayers()) {

            if (staff.isOp() || staff.hasPermission("deapac.see") || staff.hasPermission("deapac.admin")) {

                staff.sendMessage(alertMsg);

            }

        }

        plugin.getLogger().warning(String.format(

                "[WallHit] Игрок %s возможно, ударил сквозь стены!",

                player.getName()));

        if (plugin.getConfig().getBoolean("notifications.play-sound", true)) {

            String snd = plugin.getConfig().getString("notifications.sound-name", "BLOCK_NOTE_BLOCK_BASS");

            for (Player staff : Bukkit.getOnlinePlayers()) {

                if (staff.isOp() || staff.hasPermission("deapac.see") || staff.hasPermission("deapac.admin")) {

                    playAlertSound(staff, snd);

                }

            }

        }

    }

    public boolean toggleMonitor(UUID staffUuid, UUID targetUuid) {

        if (staffMonitors.containsKey(staffUuid) && staffMonitors.get(staffUuid).equals(targetUuid)) {

            staffMonitors.remove(staffUuid);

            return false;

        } else {

            staffMonitors.put(staffUuid, targetUuid);

            return true;

        }

    }

    /** Включены ли алерты о подозрениях у этого админа (/dac alerts). */

    public boolean areAlertsEnabled(UUID staffUuid) {

        return !alertsMuted.contains(staffUuid);

    }

    public boolean setAlertsEnabled(UUID staffUuid, boolean enabled) {

        if (enabled) {

            alertsMuted.remove(staffUuid);

        } else {

            alertsMuted.add(staffUuid);

        }

        return enabled;

    }

    public boolean toggleAlerts(UUID staffUuid) {

        return setAlertsEnabled(staffUuid, alertsMuted.contains(staffUuid));

    }

    public boolean toggleGlobalMonitor(UUID staffUuid) {

        if (globalStaffMonitors.contains(staffUuid)) {

            globalStaffMonitors.remove(staffUuid);

            return false;

        } else {

            globalStaffMonitors.add(staffUuid);

            return true;

        }

    }

    // ================== RECORDING SESSION API ==================

    public void startRecording(UUID playerUuid, String playerName, boolean cheat, CheckType type, String targetTier, String customName) {

        startRecording(playerUuid, playerName, cheat, type, targetTier, customName, false);

    }

    public void startRecording(UUID playerUuid, String playerName, boolean cheat, CheckType type,

                               String targetTier, String customName, boolean remote) {

        // Release не собирает данные для обучения: запись окон отключена.

        if (!ru.mevir.nyashac.BuildType.DEV) return;

        recordings.put(playerUuid, new RecordingSession(playerName, cheat, type, targetTier, customName, remote));

        playerLastHitTime.put(playerUuid, 0L);

        combatHitCounter.put(playerUuid, 0);

        firstHitTime.remove(playerUuid);

    }

    public void startRecording(UUID playerUuid, String playerName, boolean cheat, CheckType type, String tierOrName) {

        if (tierOrName != null && (tierOrName.equalsIgnoreCase("mas") || tierOrName.equalsIgnoreCase("mini") || tierOrName.equalsIgnoreCase("pro"))) {

            if (tierOrName.equalsIgnoreCase("mas")) tierOrName = "pro";

            startRecording(playerUuid, playerName, cheat, type, tierOrName, null);

        } else {

            startRecording(playerUuid, playerName, cheat, type, "Mini", tierOrName);

        }

    }

    public void startRecording(UUID playerUuid, String playerName, boolean cheat, CheckType type) {

        startRecording(playerUuid, playerName, cheat, type, "Mini", null);

    }

    public RecordingSession stopRecording(UUID playerUuid) {

        playerLastHitTime.remove(playerUuid);

        combatHitCounter.remove(playerUuid);

        firstHitTime.remove(playerUuid);

        return recordings.remove(playerUuid);

    }

    /**

     * Останавливает запись по нику без учёта регистра. Нужно для удалённого

     * обучения: админ вводит ник руками, а плагин мог запустить сессию в другом

     * регистре или перезапуститься между стартом и остановкой.

     */

    public RecordingSession stopRecordingByName(String playerName) {

        if (playerName == null || playerName.isBlank()) return null;

        for (UUID uuid : new java.util.ArrayList<>(recordings.keySet())) {

            RecordingSession session = recordings.get(uuid);

            if (session != null && session.getPlayerName().equalsIgnoreCase(playerName)) {

                return stopRecording(uuid);

            }

        }

        return null;

    }

    public boolean isRecording(UUID playerUuid) {

        return recordings.containsKey(playerUuid);

    }

    public Map<UUID, RecordingSession> getActiveRecordings() {

        return Collections.unmodifiableMap(recordings);

    }

    private void logDebugBreakdown(Player player, CheckType type, int percent, double[] features, String modelName) {

        StringBuilder sb = new StringBuilder();

        boolean isEn = "en".equalsIgnoreCase(plugin.getConfig().getString("language", "ru"));

        sb.append("§8[§1D§9eap§bAC Debug§8] §f").append(player.getName()).append(" §7| ");

        sb.append("§9").append(type.getDisplayName()).append(" §7| ");

        sb.append(ColorUtil.formatChance(percent)).append("\n");

        String[] names;

        if (type == CheckType.ATTACK) {

            // Порядок строго совпадает с индексами FeatureExtractor.extractAttackFeatures.

            String[] namesAttackRu = {

                "край.бокс", "dwell.тик", "тормож", "имп.удар", "клик.физ", "веден.пост",

                "дистанция", "глуб.вар", "дубль.ошиб", "коэф.вар", "промахи", "рассинхр.мс",

                "ср.интерв", "мин.интерв", "угл.скор", "макс.скор", "энтропия", "реверс", "точность", "тип"

            };

            String[] namesAttackEn = {

                "edgeOffset", "dwellTicks", "decelRatio", "strikeKick", "clickPhysics", "followThrough",

                "hitDistance", "depthVar", "aimErrorDup", "intervalCV", "missRatio", "swingSkew",

                "meanInterval", "minInterval", "angularVel", "maxSpeedHit", "intervalEntropy", "strafeRev", "hitAccuracy", "typeTag"

            };

            names = isEn ? namesAttackEn : namesAttackRu;

        } else {

            String[] namesEn = {

                "meanAbsDY", "meanAbsDP", "maxDY", "maxDP", "stdDY", "stdDP",

                "meanAccY", "meanAccP", "maxAccY", "maxAccP", "stdAccY", "stdAccP",

                "meanJerkY", "maxJerkY",

                "gcdScore", "flipRatio", "linearRatio", "tremorVar", "abruptStop", "typeTag"

            };

            String[] namesRu = {

                "ср.скор.Y", "ср.скор.P", "макс.Y", "макс.P", "станд.Y", "станд.P",

                "ср.уск.Y", "ср.уск.P", "макс.уск.Y", "макс.уск.P", "станд.уск.Y", "станд.уск.P",

                "ср.рыв.Y", "макс.рыв.Y",

                "GCD", "флип", "лин", "тремор", "стоп", "тип"

            };

            names = isEn ? namesEn : namesRu;

        }

        for (int i = 0; i < Math.min(features.length, names.length); i++) {

            // Отрицательное значение — признак «нет данных» (плагин прислал -1), а не реальный ноль.

            String value = features[i] < 0.0 ? "н/д" : String.format(Locale.US, "%.3f", features[i]);

            sb.append(" §8• §7").append(names[i]).append(": §f").append(value);

            if ((i + 1) % 4 == 0 && i < features.length - 1) {

                sb.append("\n");

            }

        }

        String msg = sb.toString();

        plugin.getLogger().info("[Debug] " + org.bukkit.ChatColor.stripColor(msg));

        for (Map.Entry<UUID, UUID> entry : staffMonitors.entrySet()) {

            if (entry.getValue().equals(player.getUniqueId())) {

                Player staff = Bukkit.getPlayer(entry.getKey());

                if (staff != null && staff.isOnline()) {

                    staff.sendMessage(Component.text(msg));

                }

            }

        }

    }

    // ================== OBSERVATION WINDOW ==================

    public static class ObservationWindow {

        public final CheckType checkType;

        public int maxDurationTicks;

        private int currentTicks = 0;

        private final boolean isMini;

        private long lastHitTime = 0;

        private int hitCount = 0;

        private final long noHitGapMs;

        public final List<Long> attackTimestamps = new ArrayList<>();

        public final List<Double> aimAnglesAtHits = new ArrayList<>();

        public final List<Double> distancesAtHits = new ArrayList<>();

        public final List<Long> blockTimestamps = new ArrayList<>();

        public final List<Long> placeToAttackDelays = new ArrayList<>();

        public final List<Long> swingSkews = new ArrayList<>();

        public final List<Double> hoverDurations = new ArrayList<>();

        public final List<Integer> onTargetTicks = new ArrayList<>();

        public final List<Double> halfWidthOffsets = new ArrayList<>();

        public ObservationWindow(CheckType checkType, int maxDurationTicks, boolean isMini) {

            this.checkType = checkType;

            this.maxDurationTicks = maxDurationTicks;

            this.isMini = isMini;

            this.noHitGapMs = isMini ? 0 : (2000 + ThreadLocalRandom.current().nextInt(2001));

        }

        public void tick() {

            currentTicks++;

        }

        public boolean isCompleted() {

            return currentTicks >= maxDurationTicks;

        }

        public boolean shouldFinalize(long now) {

            if (isMini) return false;

            if (checkType == CheckType.BLOCK) {

                if (blockTimestamps.isEmpty()) return false;

                long lastBlock = blockTimestamps.get(blockTimestamps.size() - 1);

                return (now - lastBlock) >= 1500L;

            }

            if (hitCount == 0) return false;

            return (now - lastHitTime) >= noHitGapMs;

        }

        public void extendWindow(int additionalTicks) {

            this.maxDurationTicks = Math.max(this.maxDurationTicks, currentTicks + additionalTicks);

        }

        public synchronized void recordAttack(long now, double aimAngle, double distance, long delay, long swingSkew, int onTargetTicksVal, double offsetInHalfWidths) {

            int size = attackTimestamps.size();

            if (size > 0) {

                long lastTime = attackTimestamps.get(size - 1);

                if (Math.abs(now - lastTime) <= 35L) {

                    // Same click (arm swing + damage event in the same tick)

                    if (distance > 0) {

                        aimAnglesAtHits.set(size - 1, aimAngle);

                        distancesAtHits.set(size - 1, distance);

                        if (delay > 0) {

                            placeToAttackDelays.add(delay);

                        }

                        if (swingSkew >= 0) {

                            swingSkews.add(swingSkew);

                        }

                        if (onTargetTicksVal >= 0 && onTargetTicks.size() >= size) {

                            onTargetTicks.set(size - 1, onTargetTicksVal);

                        }

                        if (offsetInHalfWidths >= 0.0 && halfWidthOffsets.size() >= size) {

                            halfWidthOffsets.set(size - 1, offsetInHalfWidths);

                        }

                    }

                    lastHitTime = now;

                    return;

                }

            }

            attackTimestamps.add(now);

            aimAnglesAtHits.add(aimAngle);

            distancesAtHits.add(distance);

            if (delay > 0) placeToAttackDelays.add(delay);

            if (swingSkew >= 0) swingSkews.add(swingSkew);

            onTargetTicks.add(Math.max(0, onTargetTicksVal));

            halfWidthOffsets.add(Math.max(0.0, offsetInHalfWidths));

            hoverDurations.add(onTargetTicksVal * 50.0);

            lastHitTime = now;

            hitCount++;

        }

        public synchronized void recordAttack(long now, double aimAngle, double distance, long delay, long swingSkew, double hoverDuration) {

            recordAttack(now, aimAngle, distance, delay, swingSkew, (int) Math.round(hoverDuration / 50.0), -1.0);

        }

        public synchronized void recordAttack(long now, double aimAngle, double distance, long delay, long swingSkew) {

            recordAttack(now, aimAngle, distance, delay, swingSkew, -1, -1.0);

        }

        public synchronized void recordAttack(long now, double aimAngle, double distance, long delay) {

            recordAttack(now, aimAngle, distance, delay, -1L, -1, -1.0);

        }

        public void recordBlock(long now) {

            blockTimestamps.add(now);

        }

        public int getHitCount() {

            return hitCount;

        }

    }

}

