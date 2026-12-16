package ru.mevir.nyashac.hologram;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import ru.mevir.nyashac.NyashAC;
import ru.mevir.nyashac.util.ColorUtil;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages floating 3D statistics text displays over suspected players.
 * Displays overall percentage and history of last 3 checks.
 *
 * <p>Visibility uses only the Paper API: {@code setVisibleByDefault(false)} plus
 * {@code showEntity}/{@code hideEntity}. Reflection is not used, so version
 * differences cannot throw errors. Any problem is reported one time only.</p>
 */
public class HologramManager implements Listener {

    /** Одно предупреждение на весь плагин, даже если менеджер создадут заново. */
    private static final AtomicBoolean WARNED = new AtomicBoolean(false);

    private final NyashAC plugin;
    private final Map<UUID, TextDisplay> holograms = new ConcurrentHashMap<>();
    private final Map<UUID, List<Integer>> playerHistory = new ConcurrentHashMap<>();
    private final Map<UUID, String> playerLastModel = new ConcurrentHashMap<>();

    // Periodic enforcement task
    private BukkitTask enforcementTask;
    private int enforcementCounter = 0;
    // Высота голограммы над глазами игрока
    private double yOffset = 0.6;

    public HologramManager(NyashAC plugin) {
        this.plugin = plugin;
        this.yOffset = plugin.getConfig().getDouble("hologram.y-offset", 0.6);
        startEnforcementTask();
    }

    private void startEnforcementTask() {
        // Раз в тик голограмма летит за игроком, раз в секунду проверяем видимость.
        enforcementTask = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    private void tick() {
        if (holograms.isEmpty()) return;
        boolean enforce = (++enforcementCounter % 20 == 0);
        Collection<Player> staff = enforce ? getStaffViewers() : null;
        for (Map.Entry<UUID, TextDisplay> entry : holograms.entrySet()) {
            TextDisplay display = entry.getValue();
            Player player = Bukkit.getPlayer(entry.getKey());
            if (display == null || display.isDead() || !display.isValid() || player == null || !player.isOnline()) {
                holograms.remove(entry.getKey(), display);
                continue;
            }
            follow(player, display);
            if (enforce && staff != null) {
                enforceDisplayVisibility(display, staff);
            }
        }
    }

    /**
     * Держит голограмму над игроком.
     * ВАЖНО: голограмма НЕ сажается пассажиром на игрока. Bukkit/Paper не
     * телепортирует игрока, у которого есть пассажир (Player#teleport молча
     * ничего не делает и событие не вызывает) — из-за этого /spawn, /tp и
     * телепорты других плагинов не срабатывали.
     */
    private void follow(Player player, TextDisplay display) {
        try {
            Location target = player.getEyeLocation().add(0, yOffset, 0);
            if (!display.getWorld().equals(player.getWorld())) {
                display.teleport(target);
                return;
            }
            if (display.getLocation().distanceSquared(target) > 0.04) {
                display.teleport(target);
            }
        } catch (Throwable t) {
            // Тихая ошибка: голограмма не важнее работы сервера.
            if (plugin.isDebugMode()) {
                plugin.getLogger().fine("[HologramManager] Follow failed: " + t);
            }
        }
    }

    private void scheduleReattach(Player player) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            TextDisplay display = holograms.get(player.getUniqueId());
            if (display != null && !display.isDead() && display.isValid() && player.isOnline()) {
                follow(player, display);
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        scheduleReattach(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        scheduleReattach(event.getPlayer());
    }

    private void enforceDisplayVisibility(TextDisplay display, Collection<Player> staff) {
        try {
            display.setVisibleByDefault(false);
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (staff.contains(p)) {
                    p.showEntity(plugin, display);
                } else {
                    p.hideEntity(plugin, display);
                }
            }
        } catch (Throwable t) {
            warnOnce(t);
        }
    }

    /** Пишет предупреждение о голограмме только один раз, чтобы лог не спамило. */
    private void warnOnce(Throwable t) {
        if (!WARNED.compareAndSet(false, true)) return;
        Throwable cause = t;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String msg = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
        plugin.getLogger().warning("[HologramManager] Visibility error: " + msg
                + " (голограмма скрыта, повторов в логе не будет)");
    }

    private Collection<Player> getStaffViewers() {
        List<Player> viewers = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if ((p.isOp() || p.hasPermission("deapac.see")) && !plugin.getPenaltyManager().isDisabled(p.getUniqueId())) {
                viewers.add(p);
            }
        }
        return viewers;
    }

    /** В голограмме показываем только первое слово названия модели. */
    private static String firstWord(String raw) {
        if (raw == null || raw.isBlank()) return "Mini";
        return raw.trim().split("\\s+")[0];
    }

    public void recordCheck(UUID uuid, int percent) {
        recordCheck(uuid, percent, null);
    }

    public void recordCheck(UUID uuid, int percent, String modelName) {
        if (!plugin.getConfig().getBoolean("hologram.enabled", true)) {
            removeHologram(uuid);
            return;
        }

        if (modelName != null) {
            String clean = modelName;
            if (clean.toLowerCase().contains("attack") || clean.toLowerCase().contains("block") || clean.toLowerCase().contains("trigger")) {
                clean = (plugin.getCloudManager() != null) ? plugin.getCloudManager().getActiveModelDisplayName() : "Mini";
            }
            playerLastModel.put(uuid, firstWord(clean));
        }

        List<Integer> list = playerHistory.computeIfAbsent(uuid, k -> Collections.synchronizedList(new ArrayList<>()));
        synchronized (list) {
            list.add(percent);
            while (list.size() > 3) {
                list.remove(0);
            }
        }

        Player player = Bukkit.getPlayer(uuid);
        if (player != null && player.isOnline()) {
            updateHologram(player, list);
        }
    }

    public void updateHologram(Player player, List<Integer> checks) {
        if (!plugin.getConfig().getBoolean("hologram.enabled", true)) {
            removeHologram(player.getUniqueId());
            return;
        }

        UUID uuid = player.getUniqueId();
        if (checks == null || checks.isEmpty()) {
            return;
        }

        int sum = 0;
        for (int c : checks) sum += c;
        int overall = sum / checks.size();

        String modelName = firstWord(playerLastModel.getOrDefault(uuid, plugin.getCloudManager() != null ? plugin.getCloudManager().getActiveModelDisplayName() : "Mini"));
        StringBuilder sb = new StringBuilder();
        sb.append("§8[§b").append(modelName).append("§8] ");
        sb.append(ColorUtil.formatChance(overall)).append(" §8/ ");
        for (int i = 0; i < checks.size(); i++) {
            if (i > 0) sb.append("§7, ");
            sb.append("§f").append(checks.get(i)).append("%");
        }

        Component text = Component.text(sb.toString());
        this.yOffset = plugin.getConfig().getDouble("hologram.y-offset", 0.6);

        // Смещение задаётся позицией голограммы, а не посадкой на игрока.
        Transformation transform = new Transformation(
                new Vector3f(0f, 0f, 0f),
                new Quaternionf(),
                new Vector3f(1f, 1f, 1f),
                new Quaternionf()
        );
        Location target = player.getEyeLocation().add(0, this.yOffset, 0);

        TextDisplay display = holograms.get(uuid);
        Collection<Player> viewers = getStaffViewers();

        if (display == null || display.isDead()) {
            display = player.getWorld().spawn(target, TextDisplay.class, d -> {
                d.text(text);
                d.setTransformation(transform);
                d.setBillboard(Display.Billboard.CENTER);
                d.setSeeThrough(true);
                d.setDefaultBackground(false);
                d.setShadowed(true);
                d.setPersistent(false);
                d.setVisibleByDefault(false);
            });

            // Плавное движение между тиками (только Paper).
            try {
                display.setTeleportDuration(2);
            } catch (Throwable ignored) {}

            if (plugin.isDebugMode()) {
                plugin.getLogger().info("[HologramManager] Голограмма создана над " + player.getName() + " (видима для " + viewers.size() + " админов)");
            }

            holograms.put(uuid, display);
            applyVisibility(display, viewers);

        } else {
            display.setTransformation(transform);
            display.text(text);
            applyVisibility(display, viewers);

            if (player.isValid() && !player.isDead()) {
                follow(player, display);
            }
        }
    }

    private void applyVisibility(TextDisplay display, Collection<Player> staff) {
        try {
            display.setVisibleByDefault(false);
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (staff.contains(p)) {
                    p.showEntity(plugin, display);
                } else {
                    p.hideEntity(plugin, display);
                }
            }
        } catch (Throwable t) {
            warnOnce(t);
        }
    }

    public void onPlayerDeath(Player player) {
        // Always remove hologram on death immediately
        TextDisplay display = holograms.remove(player.getUniqueId());
        if (display != null && !display.isDead()) {
            display.remove();
        }
    }

    public void onPlayerRespawn(Player player) {
        // Upon respawn, place hologram back above the player if they have recorded checks
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline()) return;
            List<Integer> list = playerHistory.get(player.getUniqueId());
            if (list != null && !list.isEmpty()) {
                updateHologram(player, list);
            }
        }, 2L);
    }

    /**
     * Меняет подпись модели на всех живых голограммах (после /dac model),
     * не дожидаясь следующей проверки игрока.
     */
    public void refreshModelTags(String modelName) {
        if (modelName == null || modelName.isBlank()) return;
        for (Map.Entry<UUID, TextDisplay> entry : holograms.entrySet()) {
            UUID uuid = entry.getKey();
            playerLastModel.put(uuid, modelName);
            Player player = Bukkit.getPlayer(uuid);
            if (player == null || !player.isOnline()) continue;
            List<Integer> history = playerHistory.get(uuid);
            if (history == null) continue;
            List<Integer> snapshot;
            synchronized (history) {
                snapshot = new ArrayList<>(history);
            }
            if (!snapshot.isEmpty()) {
                updateHologram(player, snapshot);
            }
        }
    }

    public void removeHologram(UUID uuid) {
        playerLastModel.remove(uuid);
        TextDisplay display = holograms.remove(uuid);
        if (display != null && !display.isDead()) {
            display.remove();
        }
    }

    public void setGlobalOffset(double offset) {
        this.yOffset = offset;
        Collection<Player> viewers = getStaffViewers();
        for (Map.Entry<UUID, TextDisplay> entry : holograms.entrySet()) {
            TextDisplay display = entry.getValue();
            if (display == null || display.isDead()) continue;
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player != null && player.isOnline()) {
                follow(player, display);
            }
            applyVisibility(display, viewers);
        }
    }

    public void removeAll() {
        if (enforcementTask != null) {
            enforcementTask.cancel();
        }
        for (TextDisplay display : holograms.values()) {
            if (display != null && !display.isDead()) {
                display.remove();
            }
        }
        holograms.clear();
        playerHistory.clear();
    }
}
