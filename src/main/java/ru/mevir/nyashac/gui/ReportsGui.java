package ru.mevir.nyashac.gui;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import ru.mevir.nyashac.NyashAC;
import ru.mevir.nyashac.data.CheckType;

/**
 * /dac reports — меню отчётов (большой сундук, 54 слота).
 *
 * <p>Показывает головы игроков, у которых были детекты выше порога чата. В подсказке
 * к голове — последние 5 проверок, которые сработали. Нижняя строка — перелистывание
 * страниц и закрытие. Взять предметы из меню нельзя.</p>
 *
 * <p>Если игрок выходит с сервера, его голова пропадает из меню, которое открыто
 * у администратора.</p>
 */
public final class ReportsGui implements Listener {

    /** Размер меню: большой сундук (6 строк по 9 слотов). */
    public static final int SIZE = 54;
    /** Слоты под головы (5 строк). */
    private static final int HEADS = 45;
    private static final int SLOT_PREV = 48;
    private static final int SLOT_CLOSE = 49;
    private static final int SLOT_NEXT = 50;
    /** Сколько последних проверок показывать в подсказке. */
    private static final int KEEP = 5;

    private static final Map<UUID, Report> reports = new ConcurrentHashMap<>();
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);

    private static final class Report {
        final UUID uuid;
        String name;
        int max;
        final Deque<String[]> recent = new ArrayDeque<>();

        Report(UUID uuid, String name) {
            this.uuid = uuid;
            this.name = name;
        }
    }

    /** Метка своего меню: по ней ловим клики и перерисовку. */
    private static final class MenuHolder implements InventoryHolder {
        final int page;

        MenuHolder(int page) {
            this.page = page;
        }

        @Override
        public Inventory getInventory() {
            return null;
        }
    }

    private final NyashAC plugin;

    public ReportsGui(NyashAC plugin) {
        this.plugin = plugin;
    }

    /** Добавляет сработавшую проверку в отчёт. */
    public static void record(Player player, CheckType type, int percent, int threshold) {
        if (player == null || type == null) return;
        int limit = Math.max(1, threshold);
        if (percent < limit) return;

        Report report = reports.computeIfAbsent(player.getUniqueId(), k -> new Report(k, player.getName()));
        report.name = player.getName();
        String typeName = type.getDisplayName();
        synchronized (report.recent) {
            report.recent.addFirst(new String[]{TIME.format(new Date()), typeName, Integer.toString(percent)});
            while (report.recent.size() > KEEP) {
                report.recent.removeLast();
            }
        }
        if (percent > report.max) {
            report.max = percent;
        }
    }

    /** Забывает игрока: его голова исчезает из меню. */
    public static void forget(UUID uuid) {
        if (uuid != null) {
            reports.remove(uuid);
        }
    }

    /** Порог из config.yml: какие детекты считать сработавшими. */
    public int threshold() {
        return plugin.getConfig().getInt("notifications.alert-threshold", 70);
    }

    public void open(Player viewer) {
        open(viewer, 0);
    }

    public void open(Player viewer, int page) {
        List<Report> list = new ArrayList<>(reports.values());
        list.sort(Comparator.comparingInt((Report r) -> r.max).reversed());

        int pages = Math.max(1, (list.size() + HEADS - 1) / HEADS);
        int shown = Math.min(Math.max(0, page), pages - 1);

        Inventory inv = Bukkit.createInventory(new MenuHolder(shown), SIZE,
                "§8DeapAC §7· отчёты §8(стр. " + (shown + 1) + "/" + pages + ")");

        int start = shown * HEADS;
        for (int i = 0; i < HEADS && start + i < list.size(); i++) {
            inv.setItem(i, head(list.get(start + i)));
        }

        if (shown > 0) {
            inv.setItem(SLOT_PREV, item(Material.ARROW, "§e◀ Страница " + shown, "§7Клик — назад"));
        }
        if (shown + 1 < pages) {
            inv.setItem(SLOT_NEXT, item(Material.ARROW, "§eСтраница " + (shown + 2) + " ▶", "§7Клик — вперёд"));
        }
        inv.setItem(SLOT_CLOSE, item(Material.BARRIER, "§cЗакрыть", "§7Клик — выйти из меню"));

        viewer.openInventory(inv);
    }

    private ItemStack head(Report report) {
        Material material = headMaterial();
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        if (meta instanceof SkullMeta skull) {
            try {
                skull.setOwningPlayer(Bukkit.getOfflinePlayer(report.uuid));
            } catch (Throwable ignored) {
            }
        }
        if (meta != null) {
            meta.setDisplayName("§e" + report.name);
            List<String> lore = new ArrayList<>();
            lore.add("§7Максимум: §c" + report.max + "%");
            lore.add("§7Последние проверки:");
            synchronized (report.recent) {
                if (report.recent.isEmpty()) {
                    lore.add(" §8— нет");
                }
                for (String[] check : report.recent) {
                    lore.add(" §8• §7" + check[1] + " §e" + check[2] + "% §8— §7" + check[0]);
                }
            }
            lore.add("");
            lore.add("§8Детекты выше порога §7" + threshold() + "%");
            meta.setLore(lore);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    private static Material headMaterial() {
        for (String name : new String[]{"PLAYER_HEAD", "SKULL_ITEM"}) {
            try {
                return Material.valueOf(name);
            } catch (Throwable ignored) {
            }
        }
        return Material.PAPER;
    }

    private static ItemStack item(Material material, String name, String loreLine) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name);
            List<String> lore = new ArrayList<>();
            lore.add(loreLine);
            meta.setLore(lore);
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    /** Из меню нельзя ничего взять. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof MenuHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player viewer)) return;
        if (event.getRawSlot() < 0 || event.getRawSlot() >= SIZE) return;

        int slot = event.getRawSlot();
        if (slot == SLOT_PREV && holder.page > 0) {
            open(viewer, holder.page - 1);
        } else if (slot == SLOT_NEXT) {
            open(viewer, holder.page + 1);
        } else if (slot == SLOT_CLOSE) {
            viewer.closeInventory();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof MenuHolder) {
            event.setCancelled(true);
        }
    }

    /** Вышел игрок — его голова пропадает у всех, кто смотрит меню. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        forget(event.getPlayer().getUniqueId());
        refreshOpen();
    }

    private void refreshOpen() {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            Inventory top = viewer.getOpenInventory().getTopInventory();
            if (top.getHolder() instanceof MenuHolder holder) {
                open(viewer, holder.page);
            }
        }
    }
}
