package ru.mevir.nyashac.penalty;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import ru.mevir.nyashac.NyashAC;
import ru.mevir.nyashac.data.CheckType;

import java.io.File;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Manages automated Violation Levels (VL) and multi-type punishments:
 * 1. DAMAGE_REDUCTION — Cuts attacker's outgoing damage by X% for Y seconds.
 * 2. DROP_ITEM — Randomly drops X items from armor or hotbar onto the ground.
 * 3. FLAG — Freezes player periodically every 0.5-1.1s for 0.1-0.6s and disables all crits.
 * 4. COMMAND — Executes custom console commands (kick, ban, warn, etc.).
 */
public class PenaltyManager implements Listener {

    private final NyashAC plugin;

    // Track detections per player: timestamp -> chance
    private final Map<UUID, List<DetectionEntry>> playerDetections = new ConcurrentHashMap<>();
    // Track reached VL levels and the last trigger timestamp: UUID -> (vlKey -> lastTriggerMillis)
    private final Map<UUID, Map<String, Long>> playerVlTriggerTimes = new ConcurrentHashMap<>();
    // Эскалация VL: текущая ступень лестницы (vl1 -> vl2 -> vl3 -> ...), прогресс до неё и время последнего детекта.
    private final Map<UUID, Integer> vlLadderIndex = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> vlLadderProgress = new ConcurrentHashMap<>();
    private final Map<UUID, Long> vlLadderLastDetection = new ConcurrentHashMap<>();
    // Накопленный буфер игрока: сумма шансов детектов. Растёт от детектов и тает со временем.
    private final Map<UUID, Double> bufferAccum = new ConcurrentHashMap<>();
    private final Map<UUID, Long> bufferAccumTime = new ConcurrentHashMap<>();

    // Active punishment states
    private final Map<UUID, FlagState> activeFlags = new ConcurrentHashMap<>();
    private final Map<UUID, DamageReductionState> activeDamageReductions = new ConcurrentHashMap<>();

    // Players/staff with alerts & punishments disabled via /dac disablePun
    private final Set<UUID> disabledPlayers = ConcurrentHashMap.newKeySet();
    // Players who have reached the maximum configured VL level
    private final Set<UUID> reachedMaxVlPlayers = ConcurrentHashMap.newKeySet();
    // Игроки, которых кикнул античит: при следующем заходе VL не сбрасывается.
    private final Set<UUID> anticheatKicked = ConcurrentHashMap.newKeySet();

    private BukkitTask tickTask;

    // Состояние VL и буфер хранятся на диске: не сбрасываются при перезаходе и рестарте.
    private final File stateFile;

    public PenaltyManager(NyashAC plugin) {
        this.plugin = plugin;
        this.stateFile = new File(plugin.getDataFolder(), "data/vl-state.yml");
        loadState();
        startTask();
    }

    private void startTask() {
        this.tickTask = Bukkit.getScheduler().runTaskTimer(plugin, this::onTick, 1L, 1L);
    }

    public void stop() {
        saveState();
        if (tickTask != null) {
            tickTask.cancel();
            tickTask = null;
        }
        activeFlags.clear();
        activeDamageReductions.clear();
        playerDetections.clear();
        playerVlTriggerTimes.clear();
        vlLadderIndex.clear();
        vlLadderProgress.clear();
        vlLadderLastDetection.clear();
        reachedMaxVlPlayers.clear();
    }

    private void onTick() {
        long now = System.currentTimeMillis();

        // 1. Process active FLAG states
        for (Map.Entry<UUID, FlagState> entry : activeFlags.entrySet()) {
            UUID uuid = entry.getKey();
            FlagState state = entry.getValue();

            Player player = Bukkit.getPlayer(uuid);
            if (player == null || !player.isOnline() || now >= state.expireTime) {
                activeFlags.remove(uuid);
                continue;
            }

            if (now >= state.nextToggleTime) {
                state.isFrozen = !state.isFrozen;
                if (state.isFrozen) {
                    // Freeze duration: 0.1 - 0.6 sec (100 - 600 ms)
                    state.nextToggleTime = now + randomRange(100, 600);
                    state.frozenLocation = player.getLocation().clone();
                    player.setVelocity(new Vector(0, 0, 0));
                } else {
                    // Unfreeze / movement window: 0.5 - 1.1 sec (500 - 1100 ms)
                    state.nextToggleTime = now + randomRange(500, 1100);
                    state.frozenLocation = null;
                }
            }

            if (state.isFrozen && state.frozenLocation != null) {
                // Keep player suspended in place / in the air
                player.setVelocity(new Vector(0, 0, 0));
                player.setFallDistance(0.0f);
            }
        }

        // 2. Process active DAMAGE_REDUCTION expiration
        activeDamageReductions.entrySet().removeIf(entry -> {
            Player player = Bukkit.getPlayer(entry.getKey());
            return player == null || !player.isOnline() || now >= entry.getValue().expireTime;
        });
    }

    // ================== EVENT LISTENERS ==================

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        FlagState flag = activeFlags.get(uuid);
        if (flag != null && flag.isFrozen && flag.frozenLocation != null) {
            Location from = event.getFrom();
            Location to = event.getTo();
            if (to != null && (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ())) {
                Location loc = flag.frozenLocation.clone();
                loc.setYaw(to.getYaw());
                loc.setPitch(to.getPitch());
                event.setTo(loc);
                event.getPlayer().setVelocity(new Vector(0, 0, 0));
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityDamageByEntity(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player damager)) {
            return;
        }

        UUID uuid = damager.getUniqueId();

        // Check Flag penalty
        FlagState flag = activeFlags.get(uuid);
        if (flag != null) {
            if (flag.isFrozen) {
                // While frozen in the air, player cannot hit anyone
                event.setCancelled(true);
                return;
            }
            // Throughout the entire flag duration: no critical hits pass!
            stripCriticalHit(event, damager);
        }

        // Check Damage Reduction penalty
        DamageReductionState red = activeDamageReductions.get(uuid);
        if (red != null) {
            if (System.currentTimeMillis() < red.expireTime) {
                double mult = Math.max(0.0, 1.0 - (red.percent / 100.0));
                if (mult <= 0.0) {
                    event.setCancelled(true);
                    return;
                } else {
                    event.setDamage(event.getDamage() * mult);
                }
            } else {
                activeDamageReductions.remove(uuid);
            }
        }
    }

    private void stripCriticalHit(EntityDamageByEntityEvent event, Player damager) {
        if (damager == null) return;

        boolean wasFalling = damager.getFallDistance() > 0.0f && !damager.isOnGround() && !damager.isInsideVehicle() && !damager.isInWater();
        if (damager.getFallDistance() > 0.0f) {
            damager.setFallDistance(0.0f);
        }

        try {
            java.lang.reflect.Method m = event.getClass().getMethod("setCritical", boolean.class);
            m.invoke(event, false);
        } catch (Throwable ignored) {}

        if (wasFalling) {
            double currentDmg = event.getDamage();
            event.setDamage(Math.max(0.0, currentDmg / 1.5));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerInteract(PlayerInteractEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        FlagState flag = activeFlags.get(uuid);
        if (flag != null && flag.isFrozen) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerAnimation(PlayerAnimationEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        FlagState flag = activeFlags.get(uuid);
        if (flag != null && flag.isFrozen) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        FlagState flag = activeFlags.get(uuid);
        if (flag != null && flag.isFrozen) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        FlagState flag = activeFlags.get(uuid);
        if (flag != null && flag.isFrozen) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        // После кика античитом VL и лестница остаются: наказание продолжается
        // с того же места, когда игрок вернётся.
        if (anticheatKicked.remove(uuid)) {
            return;
        }
        // Новый заход: VL-буфер и лестница начинаются с нуля.
        // Иначе старые данные сразу выдают высокий VL на первых ударах.
        resetVlState(uuid);
    }

    /** Отметить, что игрока кикнул античит: VL не сбрасываем на следующем входе. */
    public void markAnticheatKick(UUID uuid) {
        if (uuid != null) anticheatKicked.add(uuid);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        clear(event.getPlayer().getUniqueId());
    }

    /** Полный сброс VL-состояния игрока: буфер, лестница, счётчики, время выдач. */
    private void resetVlState(UUID uuid) {
        vlLadderIndex.remove(uuid);
        vlLadderProgress.remove(uuid);
        vlLadderLastDetection.remove(uuid);
        playerVlTriggerTimes.remove(uuid);
        reachedMaxVlPlayers.remove(uuid);
        bufferAccum.remove(uuid);
        bufferAccumTime.remove(uuid);
        playerDetections.remove(uuid);
        saveState();
    }

    // ================== DETECTION & VL ENGINE ==================

    public boolean isDisabled(UUID uuid) {
        return disabledPlayers.contains(uuid);
    }

    public boolean setDisabled(UUID uuid, boolean disabled) {
        if (disabled) {
            return disabledPlayers.add(uuid);
        } else {
            return disabledPlayers.remove(uuid);
        }
    }

    public boolean toggleDisabled(UUID uuid) {
        if (disabledPlayers.contains(uuid)) {
            disabledPlayers.remove(uuid);
            return false;
        } else {
            disabledPlayers.add(uuid);
            return true;
        }
    }

    public void recordDetection(Player player, CheckType type, int chance) {
        if (isDisabled(player.getUniqueId())) {
            return;
        }

        String catKey = type.name().toLowerCase();
        boolean allowPunish = plugin.getConfig().getBoolean("penalties.punish-categories." + catKey, true);
        if (!allowPunish) {
            return;
        }

        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();

        List<DetectionEntry> list = playerDetections.computeIfAbsent(uuid, k -> Collections.synchronizedList(new ArrayList<>()));
        list.add(new DetectionEntry(now, chance));

        // Буфер копится целым числом и всегда растёт: каждый детект добавляет свой
        // процент. Потолка в 100 нет — буфер может быть и 150.
        double buffer = bufferAccum.getOrDefault(uuid, 0.0) + Math.max(0.0, Math.min(100.0, chance));
        if (buffer > 10000.0) buffer = 10000.0;
        bufferAccum.put(uuid, buffer);
        bufferAccumTime.put(uuid, now);

        advanceVlLadder(player, (int) Math.round(buffer));
    }

    public ConfigurationSection getVlsSection() {
        ConfigurationSection sec = plugin.getConfig().getConfigurationSection("vls");
        if (sec != null && !sec.getKeys(false).isEmpty()) {
            return sec;
        }
        sec = plugin.getConfig().getConfigurationSection("penalties.vls");
        if (sec != null && !sec.getKeys(false).isEmpty()) {
            return sec;
        }
        return null;
    }

    public String getMaxVlKey() {
        ConfigurationSection vlsSec = getVlsSection();
        if (vlsSec == null) return "vl4";

        String maxKey = null;
        int maxNum = -1;
        int maxDetects = -1;

        for (String k : vlsSec.getKeys(false)) {
            if (k.equalsIgnoreCase("ps") || k.equalsIgnoreCase("commands")) continue;
            if (!vlsSec.isConfigurationSection(k)) continue;

            int num = extractVlNumber(k);
            int req = getBufferThreshold(vlsSec, k);

            if (num > maxNum || (num == maxNum && req > maxDetects)) {
                maxNum = num;
                maxDetects = req;
                maxKey = k;
            } else if (maxKey == null) {
                maxKey = k;
            }
        }

        return maxKey != null ? maxKey : "vl4";
    }

    private int extractVlNumber(String key) {
        if (key == null) return -1;
        try {
            String clean = key.toLowerCase().trim();
            if (clean.startsWith("vl")) {
                clean = clean.substring(2);
            }
            return Integer.parseInt(clean.trim());
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Порог буфера для VL. Буфер — сумма шансов детектов, поэтому порог может
     * быть больше 100 (например 130). Дробь от 0 до 1 трактуется как доля.
     * Если ключа buffer нет — берётся старый min-chance.
     */
    private int getBufferThreshold(ConfigurationSection vlsSec, String vlKey) {
        if (vlsSec == null) return 70;
        if (vlsSec.contains(vlKey + ".buffer")) {
            double raw = vlsSec.getDouble(vlKey + ".buffer", 0.0);
            if (raw > 0 && raw <= 1.0) raw = raw * 100.0;
            return (int) Math.max(0, Math.min(1000, Math.round(raw)));
        }
        return vlsSec.getInt(vlKey + ".min-chance", 70);
    }

    /** Пауза перед повторной выдачей того же VL, в миллисекундах. */
    private long getVlCooldownMs(ConfigurationSection vlsSec, String vlKey) {
        if (vlsSec != null && vlsSec.contains(vlKey + ".cooldown-seconds")) {
            return Math.max(0L, vlsSec.getLong(vlKey + ".cooldown-seconds", 30L)) * 1000L;
        }
        long minutes = vlsSec != null ? vlsSec.getLong(vlKey + ".minutes", 1L) : 1L;
        return Math.max(0L, minutes) * 60_000L;
    }

    /**
     * Эскалация наказаний по буферу: каждая следующая выдача VL идёт на уровень выше
     * (vl1 -> vl2 -> vl3 -> vl4) и не откатывается назад.
     * Наказание выдаётся, когда сглаженный шанс (буфер) дошёл до порога buffer своего VL.
     */
    private void advanceVlLadder(Player player, int chance) {
        ConfigurationSection vlsSec = getVlsSection();
        if (vlsSec == null) return;

        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();

        List<String> keys = new ArrayList<>();
        for (String k : vlsSec.getKeys(false)) {
            if (!vlsSec.isConfigurationSection(k)) continue;
            if (extractVlNumber(k) < 0) continue;
            keys.add(k);
        }
        if (keys.isEmpty()) return;
        keys.sort(Comparator.comparingInt(this::extractVlNumber));

        int index = Math.min(Math.max(0, vlLadderIndex.getOrDefault(uuid, 0)), keys.size() - 1);
        String vlKey = keys.get(index);
        int threshold = getBufferThreshold(vlsSec, vlKey);

        // Буфер ниже порога этого VL — наказания нет.
        if (chance < threshold) return;

        // Один и тот же уровень не выдаётся чаще, чем раз в cooldown-seconds.
        Map<String, Long> triggerTimes = playerVlTriggerTimes.computeIfAbsent(uuid, k -> new ConcurrentHashMap<>());
        Long lastTriggered = triggerTimes.get(vlKey);
        if (lastTriggered != null && (now - lastTriggered) < getVlCooldownMs(vlsSec, vlKey)) return;

        triggerTimes.put(vlKey, now);

        if (index < keys.size() - 1) {
            vlLadderIndex.put(uuid, index + 1);
        } else {
            reachedMaxVlPlayers.add(uuid);
        }
        vlLadderProgress.put(uuid, 1);
        vlLadderLastDetection.put(uuid, now);
        saveState();

        triggerVl(player, vlKey, (int) (getVlCooldownMs(vlsSec, vlKey) / 60_000L), 1, threshold, false);
    }

    public void triggerVl(Player player, String vlKey, int minutes, int hits, int minChance, boolean isManual) {
        String key = (vlKey == null || vlKey.isBlank()) ? "vl1" : vlKey.toLowerCase().trim();

        // Буфер — накопленная сумма шансов детектов. Наказания идут по нему,
        // поэтому показываем его в самом конце строки VL.
        int bufferPercent = (int) Math.round(bufferAccum.getOrDefault(player.getUniqueId(), (double) minChance));

        // 1. Notify staff
        if (plugin.getConfig().getBoolean("penalties.notify-staff-on-vl", true)) {
            String defaultFormat = "§8[§1D§9eap§bAC§8] §4§l[VL-ALERT] §fИгрок §e\"%player%\" §fдостиг §c%vl%! §7(порог буфера: §e%min_chance%§7)";
            String format = plugin.getConfig().getString("penalties.notify-format", defaultFormat);

            String msg = format
                    .replace("%player%", player.getName())
                    .replace("%vl%", key.toUpperCase())
                    .replace("%minutes%", String.valueOf(minutes))
                    .replace("%hits%", String.valueOf(hits))
                    .replace("%min_chance%", String.valueOf(minChance))
                    .replace("%buffer%", String.valueOf(bufferPercent));

            msg += " §7(буфер: §e" + bufferPercent + "§7)";
            if (isManual) {
                msg += " §e[Тестовая выдача /dac testvl]";
            }

            Component comp = Component.text(msg);
            for (Player staff : Bukkit.getOnlinePlayers()) {
                if (staff.hasPermission("deapac.see")) {
                    staff.sendMessage(comp);
                }
            }
            plugin.getLogger().warning("[VL-ALERT] " + player.getName() + " reached " + key.toUpperCase()
                    + "! (" + hits + " detects in " + minutes + " min, буфер: " + bufferPercent + "%)");
        }

        // 2. Execute configured punishment actions
        List<PunishmentAction> actions = getPunishmentActions(key);
        for (PunishmentAction action : actions) {
            executeAction(player, key, action);
        }
    }

    private void executeAction(Player player, String vlKey, PunishmentAction action) {
        UUID uuid = player.getUniqueId();
        switch (action.getType()) {
            case DAMAGE_REDUCTION -> {
                activeDamageReductions.put(uuid, new DamageReductionState(action.getDuration(), action.getPercent()));
                plugin.getLogger().info(String.format(
                        "[PenaltyManager] Игроку %s назначено снижение урона на %d%% на %d сек (%s).",
                        player.getName(), action.getPercent(), action.getDuration(), vlKey.toUpperCase()));
            }
            case DROP_ITEM -> {
                int dropped = applyDropItem(player, action.getCount());
                plugin.getLogger().info(String.format(
                        "[PenaltyManager] У игрока %s выброшено предметов: %d шт. (%s).",
                        player.getName(), dropped, vlKey.toUpperCase()));
            }
            case KICK_ANIMATION -> {
                markAnticheatKick(uuid);
                if (plugin.getWaPunisher() != null) {
                    plugin.getWaPunisher().start(player, action.getAnimation(),
                            ru.mevir.nyashac.punish.WaPunisher.Mode.KICK, 0, action.getReason());
                }
                plugin.getLogger().info(String.format(
                        "[PenaltyManager] Игроку %s назначен кик с анимацией %d (%s).",
                        player.getName(), action.getAnimation(), vlKey.toUpperCase()));
            }
            case FLAG -> {
                activeFlags.put(uuid, new FlagState(action.getDuration()));
                plugin.getLogger().info(String.format(
                        "[PenaltyManager] Игроку %s назначен флаг/зависание в воздухе на %d сек (%s).",
                        player.getName(), action.getDuration(), vlKey.toUpperCase()));
            }
            case BAN_ANIMATION -> {
                if (plugin.getWaPunisher() != null) {
                    plugin.getWaPunisher().start(player, action.getAnimation(),
                            ru.mevir.nyashac.punish.WaPunisher.Mode.BAN, action.getDuration(), action.getReason());
                }
                plugin.getLogger().info(String.format(
                        "[PenaltyManager] Игроку %s назначен бан с анимацией %d на %d дн. (%s).",
                        player.getName(), action.getAnimation(), action.getDuration(), vlKey.toUpperCase()));
            }
            case COMMAND -> {
                for (String cmd : action.getCommands()) {
                    String executable = cmd
                            .replace("%PLAYER%", player.getName())
                            .replace("%player%", player.getName())
                            .replace("%VL%", vlKey.toUpperCase())
                            .replace("%vl%", vlKey.toLowerCase());

                    // Кик через консольную команду — тоже кик античита.
                    String first = executable.trim().toLowerCase(java.util.Locale.ROOT).split("\\s+")[0];
                    if (first.endsWith("kick")) {
                        markAnticheatKick(uuid);
                    }
                    plugin.getLogger().info("[PenaltyManager] Выполнение консольной команды наказания: " + executable);
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), executable);
                    });
                }
            }
        }
    }

    private int applyDropItem(Player player, int count) {
        count = Math.max(1, Math.min(9, count));
        PlayerInventory inv = player.getInventory();

        List<SlotItem> chosenToDrop = new ArrayList<>();

        // 1. Mandatory check: player's currently held item slot must be dropped
        int heldSlot = inv.getHeldItemSlot();
        ItemStack heldItem = inv.getItem(heldSlot);
        if (heldItem != null && heldItem.getType() != Material.AIR) {
            chosenToDrop.add(new SlotItem(false, heldSlot, heldItem));
        }

        // 2. Collect other available candidates from armor and hotbar
        List<SlotItem> otherCandidates = new ArrayList<>();

        // Armor slots (0 to 3: boots, leggings, chestplate, helmet)
        ItemStack[] armor = inv.getArmorContents();
        for (int i = 0; i < armor.length; i++) {
            if (armor[i] != null && armor[i].getType() != Material.AIR) {
                otherCandidates.add(new SlotItem(true, i, armor[i]));
            }
        }

        // Hotbar slots (0 to 8), excluding the already chosen heldSlot
        for (int i = 0; i < 9; i++) {
            if (i == heldSlot) continue;
            ItemStack item = inv.getItem(i);
            if (item != null && item.getType() != Material.AIR) {
                otherCandidates.add(new SlotItem(false, i, item));
            }
        }

        // Fallback: inventory 9..35 and offhand if not enough items
        if (chosenToDrop.size() + otherCandidates.size() < count) {
            for (int i = 9; i < 36; i++) {
                ItemStack item = inv.getItem(i);
                if (item != null && item.getType() != Material.AIR) {
                    otherCandidates.add(new SlotItem(false, i, item));
                }
            }
            try {
                ItemStack offhand = inv.getItemInOffHand();
                if (offhand != null && offhand.getType() != Material.AIR) {
                    otherCandidates.add(new SlotItem(false, 40, offhand));
                }
            } catch (Throwable ignored) {}
        }

        Collections.shuffle(otherCandidates);

        // Pick up to count items
        int needed = count - chosenToDrop.size();
        for (int k = 0; k < needed && k < otherCandidates.size(); k++) {
            chosenToDrop.add(otherCandidates.get(k));
        }

        if (chosenToDrop.isEmpty()) return 0;

        for (SlotItem picked : chosenToDrop) {
            ItemStack itemStack = picked.item.clone();

            if (picked.isArmor) {
                ItemStack[] updatedArmor = inv.getArmorContents();
                updatedArmor[picked.index] = null;
                inv.setArmorContents(updatedArmor);
            } else if (picked.index == 40) {
                try {
                    inv.setItemInOffHand(null);
                } catch (Throwable ignored) {}
            } else {
                inv.setItem(picked.index, null);
            }

            // Задержка подбора: выброшенный предмет нельзя взять сразу (40 тиков = 2 сек).
            org.bukkit.entity.Item dropped = player.getWorld().dropItemNaturally(player.getLocation(), itemStack);
            if (dropped != null) {
                dropped.setPickupDelay(40);
            }
        }

        // No sound played as requested ("не делать звук")
        return chosenToDrop.size();
    }

    public List<PunishmentAction> getPunishmentActions(String rawVlKey) {
        String vlKey = rawVlKey.toLowerCase().trim();
        ConfigurationSection vlsSec = getVlsSection();

        List<PunishmentAction> actions = new ArrayList<>();

        if (vlsSec != null) {
            // Check direct vls.<vlKey>.punishment
            ConfigurationSection punishSec = vlsSec.getConfigurationSection(vlKey + ".punishment");
            if (punishSec != null) {
                PunishmentAction action = parseActionFromSection(punishSec, vlKey);
                if (action != null) {
                    actions.add(action);
                    return actions;
                }
            }

            // Check ps.<vlKey>
            ConfigurationSection psSec = plugin.getConfig().getConfigurationSection("vls.ps." + vlKey);
            if (psSec == null) {
                psSec = plugin.getConfig().getConfigurationSection("ps." + vlKey);
            }
            if (psSec == null) {
                psSec = plugin.getConfig().getConfigurationSection("penalties.ps." + vlKey);
            }
            if (psSec != null) {
                PunishmentAction action = parseActionFromSection(psSec, vlKey);
                if (action != null) {
                    actions.add(action);
                    return actions;
                }
            }
        }

        // Check if commands list is present
        List<String> commands = getPunishmentCommands(vlKey);
        if (!commands.isEmpty()) {
            actions.add(new PunishmentAction(PunishmentAction.Type.COMMAND, 0, 0, 0, commands));
            return actions;
        }

        // Default fallbacks according to requested VL level
        if (vlKey.endsWith("1") || vlKey.equals("vl1")) {
            actions.add(new PunishmentAction(PunishmentAction.Type.DAMAGE_REDUCTION, 50, 5, 0, Collections.emptyList()));
        } else if (vlKey.endsWith("2") || vlKey.equals("vl2")) {
            actions.add(new PunishmentAction(PunishmentAction.Type.DROP_ITEM, 0, 0, 1, Collections.emptyList()));
        } else if (vlKey.endsWith("3") || vlKey.equals("vl3")) {
            actions.add(new PunishmentAction(PunishmentAction.Type.KICK_ANIMATION, 0, 0, 0,
                    Collections.emptyList(), 0, "Подозрительное поведение (" + vlKey.toUpperCase() + ")"));
        } else {
            actions.add(new PunishmentAction(PunishmentAction.Type.BAN_ANIMATION, 0, 1, 0,
                    Collections.emptyList(), 0, "Подозрительное поведение (" + vlKey.toUpperCase() + ")"));
        }

        return actions;
    }

    private PunishmentAction parseActionFromSection(ConfigurationSection sec, String vlKey) {
        String typeStr = sec.getString("type", "");
        if (typeStr.isBlank()) {
            if (sec.contains("commands")) {
                typeStr = "COMMAND";
            } else if (sec.contains("percent")) {
                typeStr = "DAMAGE_REDUCTION";
            } else if (sec.contains("count")) {
                typeStr = "DROP_ITEM";
            } else if (sec.contains("duration")) {
                typeStr = "FLAG";
            }
        }

        String normalized = typeStr.trim().toUpperCase().replace("-", "_");
        return switch (normalized) {
            case "DAMAGE_REDUCTION", "REDUCE_DAMAGE", "DAMAGE" -> {
                int percent = Math.max(1, Math.min(100, sec.getInt("percent", 50)));
                int duration = Math.max(1, Math.min(60, sec.getInt("duration", 5)));
                yield new PunishmentAction(PunishmentAction.Type.DAMAGE_REDUCTION, percent, duration, 0, Collections.emptyList());
            }
            case "DROP_ITEM", "DROP", "ITEMS" -> {
                int count = Math.max(1, Math.min(9, sec.getInt("count", 1)));
                yield new PunishmentAction(PunishmentAction.Type.DROP_ITEM, 0, 0, count, Collections.emptyList());
            }
            case "FLAG", "FREEZE", "LAG" -> {
                int duration = Math.max(1, Math.min(60, sec.getInt("duration", 10)));
                yield new PunishmentAction(PunishmentAction.Type.FLAG, 0, duration, 0, Collections.emptyList());
            }
            case "KICK_ANIMATION", "KICK_ANIM", "ANIMATED_KICK" -> {
                int animation = Math.max(0, Math.min(3, sec.getInt("animation", 0)));
                String reason = sec.getString("reason", "Подозрительное поведение (" + vlKey.toUpperCase() + ")");
                yield new PunishmentAction(PunishmentAction.Type.KICK_ANIMATION, 0, 0, 0,
                        Collections.emptyList(), animation, reason);
            }
            case "BAN_ANIMATION", "BAN_ANIM", "ANIMATED_BAN" -> {
                int animation = Math.max(0, Math.min(3, sec.getInt("animation", 0)));
                int days = Math.max(0, sec.getInt("days", 1));
                String reason = sec.getString("reason", "Подозрительное поведение (" + vlKey.toUpperCase() + ")");
                yield new PunishmentAction(PunishmentAction.Type.BAN_ANIMATION, 0, days, 0,
                        Collections.emptyList(), animation, reason);
            }
            case "COMMAND", "COMMANDS", "CMD" -> {
                List<String> cmds = sec.getStringList("commands");
                if (cmds.isEmpty() && sec.isString("command")) {
                    cmds = List.of(sec.getString("command"));
                }
                if (cmds.isEmpty()) {
                    cmds = List.of("kick %PLAYER% §8[§1Deap§9AC§8] §cПодозрительное поведение (" + vlKey.toUpperCase() + ")");
                }
                yield new PunishmentAction(PunishmentAction.Type.COMMAND, 0, 0, 0, cmds);
            }
            default -> null;
        };
    }

    public List<String> getPunishmentCommands(String rawVlKey) {
        String key = rawVlKey.toLowerCase();
        String upperKey = rawVlKey.toUpperCase();

        List<String> pathsToCheck = new ArrayList<>();
        for (String k : List.of(key, upperKey, rawVlKey)) {
            pathsToCheck.add("vls." + k + ".punishment.commands");
            pathsToCheck.add("penalties.ps." + k + ".commands");
            pathsToCheck.add("vls.ps." + k + ".commands");
            pathsToCheck.add("ps." + k + ".commands");
            pathsToCheck.add("penalties.vls." + k + ".commands");
            pathsToCheck.add("vls." + k + ".commands");
            pathsToCheck.add("penalties." + k + ".commands");
            pathsToCheck.add("penalties.ps." + k);
            pathsToCheck.add("vls.ps." + k);
            pathsToCheck.add("ps." + k);
            pathsToCheck.add("penalties.vls." + k);
            pathsToCheck.add("vls." + k);
            pathsToCheck.add("penalties.commands." + k);
        }

        for (String path : pathsToCheck) {
            if (plugin.getConfig().isList(path)) {
                List<String> list = plugin.getConfig().getStringList(path);
                if (!list.isEmpty()) {
                    return list;
                }
            } else if (plugin.getConfig().isString(path)) {
                String single = plugin.getConfig().getString(path);
                if (single != null && !single.isBlank()) {
                    return List.of(single);
                }
            }
        }
        return Collections.emptyList();
    }

    public boolean triggerVlManually(Player player, String rawVlKey, CommandSender sender) {
        boolean en = "en".equalsIgnoreCase(plugin.getConfig().getString("language", "ru"));
        return triggerVlManually(player, rawVlKey, sender, en);
    }

    public boolean triggerVlManually(Player player, String rawVlKey, CommandSender sender, boolean en) {
        String vlKey = (rawVlKey == null || rawVlKey.isBlank()) ? "vl1" : rawVlKey.toLowerCase().trim();
        if (vlKey.matches("\\d+")) {
            vlKey = "vl" + vlKey;
        }

        ConfigurationSection vlsSec = getVlsSection();
        int minChance = 75;
        if (vlsSec != null && vlsSec.contains(vlKey)) {
            minChance = getBufferThreshold(vlsSec, vlKey);
        }

        Map<String, Long> triggerTimes = playerVlTriggerTimes.computeIfAbsent(player.getUniqueId(), k -> new ConcurrentHashMap<>());
        triggerTimes.put(vlKey, System.currentTimeMillis());

        triggerVl(player, vlKey, 1, 1, minChance, true);

        if (sender != null) {
            List<PunishmentAction> actions = getPunishmentActions(vlKey);
            String successMsg = en ?
                    String.format("§8[§1D§9eap§bAC§8] §aTest §c%s §asuccessfully applied to player §e%s§a!",
                            vlKey.toUpperCase(), player.getName()) :
                    String.format("§8[§1D§9eap§bAC§8] §aТестовый §c%s §aуспешно выдан игроку §e%s§a!",
                            vlKey.toUpperCase(), player.getName());
            sender.sendMessage(Component.text(successMsg));

            for (PunishmentAction act : actions) {
                String desc = switch (act.getType()) {
                    case DAMAGE_REDUCTION -> en ?
                            String.format("§7  • Damage reduction: §e%d%% §7for §e%ds", act.getPercent(), act.getDuration()) :
                            String.format("§7  • Снижение урона: §e%d%% §7на §e%d сек", act.getPercent(), act.getDuration());
                    case DROP_ITEM -> en ?
                            String.format("§7  • Drop item: §e%d §7items from armor/hotbar", act.getCount()) :
                            String.format("§7  • Выброс предметов: §e%d §7шт. из брони/хотбара", act.getCount());
                    case FLAG -> en ?
                            String.format("§7  • Flag/freeze in air: §e%ds §7(no crits, periodic freeze)", act.getDuration()) :
                            String.format("§7  • Флаг/зависание в воздухе: §e%d сек §7(без критов, циклическое зависание)", act.getDuration());
                    case KICK_ANIMATION -> en ?
                            String.format("§7  • Kick with animation: §e%d", act.getAnimation()) :
                            String.format("§7  • Кик с анимацией: §e%d", act.getAnimation());
                    case BAN_ANIMATION -> en ?
                            String.format("§7  • Ban with animation: §e%d §7for §e%d day(s)", act.getAnimation(), act.getDuration()) :
                            String.format("§7  • Бан с анимацией: §e%d §7на §e%d дн.", act.getAnimation(), act.getDuration());
                    case COMMAND -> en ?
                            String.format("§7  • Console commands executed: §e%d", act.getCommands().size()) :
                            String.format("§7  • Консольных команд выполнено: §e%d", act.getCommands().size());
                };
                sender.sendMessage(Component.text(desc));
                if (act.getType() == PunishmentAction.Type.COMMAND) {
                    for (String cmd : act.getCommands()) {
                        sender.sendMessage(Component.text("§8    - " + cmd.replace("%PLAYER%", player.getName()).replace("%player%", player.getName())));
                    }
                }
            }
        }

        return true;
    }

    public void clear(UUID uuid) {
        // Лестница VL и буфер остаются: наказания не сбрасываются при перезаходе.
        playerDetections.remove(uuid);
        activeFlags.remove(uuid);
        activeDamageReductions.remove(uuid);
        saveState();
    }

    private void loadState() {
        if (!stateFile.exists()) return;
        try {
            YamlConfiguration cfg = YamlConfiguration.loadConfiguration(stateFile);
            ConfigurationSection players = cfg.getConfigurationSection("players");
            if (players == null) return;
            for (String raw : players.getKeys(false)) {
                UUID uuid;
                try {
                    uuid = UUID.fromString(raw);
                } catch (IllegalArgumentException bad) {
                    continue;
                }
                if (players.contains(raw + ".buffer")) {
                    bufferAccum.put(uuid, Math.max(0.0, players.getDouble(raw + ".buffer", 0.0)));
                }
                vlLadderIndex.put(uuid, Math.max(0, players.getInt(raw + ".ladder-index", 0)));
                vlLadderProgress.put(uuid, Math.max(0, players.getInt(raw + ".ladder-progress", 0)));
                long last = players.getLong(raw + ".last-detection", 0L);
                if (last > 0) vlLadderLastDetection.put(uuid, last);
                ConfigurationSection triggers = players.getConfigurationSection(raw + ".triggers");
                if (triggers != null) {
                    Map<String, Long> times = new ConcurrentHashMap<>();
                    for (String vl : triggers.getKeys(false)) times.put(vl, triggers.getLong(vl));
                    if (!times.isEmpty()) playerVlTriggerTimes.put(uuid, times);
                }
                if (players.getBoolean(raw + ".reached-max", false)) reachedMaxVlPlayers.add(uuid);
            }
        } catch (Exception e) {
            plugin.getLogger().warning("[PenaltyManager] Не удалось загрузить состояние VL: " + e.getMessage());
        }
    }

    private void saveState() {
        try {
            File dir = stateFile.getParentFile();
            if (dir != null && !dir.exists() && !dir.mkdirs()) return;
            YamlConfiguration cfg = new YamlConfiguration();
            Set<UUID> known = new HashSet<>(vlLadderIndex.keySet());
            known.addAll(reachedMaxVlPlayers);
            for (UUID uuid : known) {
                String base = "players." + uuid + ".";
                cfg.set(base + "buffer", Math.round(bufferAccum.getOrDefault(uuid, 0.0)));
                cfg.set(base + "ladder-index", vlLadderIndex.getOrDefault(uuid, 0));
                cfg.set(base + "ladder-progress", vlLadderProgress.getOrDefault(uuid, 0));
                Long last = vlLadderLastDetection.get(uuid);
                if (last != null) cfg.set(base + "last-detection", last);
                Map<String, Long> times = playerVlTriggerTimes.get(uuid);
                if (times != null) {
                    for (Map.Entry<String, Long> t : times.entrySet()) cfg.set(base + "triggers." + t.getKey(), t.getValue());
                }
                if (reachedMaxVlPlayers.contains(uuid)) cfg.set(base + "reached-max", true);
            }
            cfg.save(stateFile);
        } catch (Exception e) {
            plugin.getLogger().warning("[PenaltyManager] Не удалось сохранить состояние VL: " + e.getMessage());
        }
    }

    private static long randomRange(long min, long max) {
        return ThreadLocalRandom.current().nextLong(min, max + 1);
    }

    private record DetectionEntry(long timestamp, int chance) {}
    private record SlotItem(boolean isArmor, int index, ItemStack item) {}

    public static class FlagState {
        final long expireTime;
        long nextToggleTime;
        boolean isFrozen;
        Location frozenLocation;

        public FlagState(int durationSeconds) {
            long now = System.currentTimeMillis();
            this.expireTime = now + (durationSeconds * 1000L);
            this.isFrozen = false;
            this.nextToggleTime = now + randomRange(500, 1100);
        }
    }

    public static class DamageReductionState {
        final long expireTime;
        final int percent;

        public DamageReductionState(int durationSeconds, int percent) {
            this.expireTime = System.currentTimeMillis() + (durationSeconds * 1000L);
            this.percent = Math.max(1, Math.min(100, percent));
        }
    }

    public static class PunishmentAction {
        public enum Type {
            DAMAGE_REDUCTION,
            DROP_ITEM,
            FLAG,
            COMMAND,
            KICK_ANIMATION,
            BAN_ANIMATION
        }

        private final Type type;
        private final int percent;
        private final int duration;
        private final int count;
        private final List<String> commands;
        private final int animation;
        private final String reason;

        public PunishmentAction(Type type, int percent, int duration, int count, List<String> commands) {
            this(type, percent, duration, count, commands, 0, "Подозрительное поведение");
        }

        public PunishmentAction(Type type, int percent, int duration, int count, List<String> commands,
                                int animation, String reason) {
            this.type = type;
            this.percent = percent;
            this.duration = duration;
            this.count = count;
            this.commands = commands != null ? commands : Collections.emptyList();
            this.animation = animation;
            this.reason = reason != null ? reason : "Подозрительное поведение";
        }

        public int getAnimation() {
            return animation;
        }

        public String getReason() {
            return reason;
        }

        public Type getType() {
            return type;
        }

        public int getPercent() {
            return percent;
        }

        public int getDuration() {
            return duration;
        }

        public int getCount() {
            return count;
        }

        public List<String> getCommands() {
            return commands;
        }
    }
}
