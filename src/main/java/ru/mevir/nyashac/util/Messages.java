package ru.mevir.nyashac.util;

import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import ru.mevir.nyashac.NyashAC;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Все настраиваемые сообщения плагина живут в plugins/DeapAC/messages.yml.
 * Файл создаётся рядом с config.yml при первом запуске и дополняется новыми
 * ключами при обновлении плагина, не затирая уже изменённые значения.
 */
public final class Messages {

    private final NyashAC plugin;
    private final File file;
    private final Map<String, String> defaults = new LinkedHashMap<>();
    private YamlConfiguration config;

    public Messages(NyashAC plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "messages.yml");
        registerDefaults();
        if (!file.exists()) {
            plugin.saveResource("messages.yml", false);
        }
        load();
    }

    /** Короткая строка мониторинга: (DeapAC) [Mini] Ник / Aim 45% */
    public static final String MONITOR_LINE = "§8(§9DeapAC§8) §7[{3}] §e{0} §8/ §7{1} {2}";
    /** Старый вид строки: заменяем его на новый, чтобы не оставлять уродливый формат. */
    private static final String LEGACY_MONITOR_LINE =
            "§8[§1D§9eap§bAC Monitor§8] §e{0} §7| Модуль: §9{1} §7| Вердикт: {2}";

    private void registerDefaults() {
        defaults.put("prefix", "§8[§1D§9eap§bAC§8] ");
        defaults.put("no-permission", "{prefix}§cУ вас нет прав на использование команд DeapAC!");
        defaults.put("unknown-command", "{prefix}§cНеизвестная команда! Используйте §e/{0} help");

        defaults.put("help.header", "§8======== [§1D§9eap§bAC — Machine Learning Anti-Cheat§8] ========");
        defaults.put("help.model", "§9/{0} model [Mini|Pro] §7— переключить активную модель (цены и статус показываются при смене)");
        defaults.put("help.status", "§9/{0} status §7— статус моделей и подключения");
        defaults.put("help.monitor", "§9/{0} monitor <Игрок> §7— включить/выключить живой мониторинг");
        defaults.put("help.offset", "§9/{0} offset <число> §7— настроить высоту голограммы над головой");
        defaults.put("help.reload", "§9/{0} reload §7— перезагрузить config.yml и messages.yml");
        defaults.put("help.testvl", "§9/{0} testvl <Игрок> [vl1|vl2|vl3|vl4] §7— проверить выдачу VL и выполнение наказания");
        defaults.put("help.disablepun", "§9/{0} disablePun <Игрок> [true|false] §7— скрыть/показать обнаружения и наказания");
        defaults.put("help.alerts", "§9/{0} alerts [on|off] §7— включить/выключить алерты о подозрениях в чат");
        defaults.put("help.help", "§9/{0} help §7— список команд");
        defaults.put("help.footer", "§8==========================================================");

        defaults.put("model.current", "{prefix}§fТекущая модель: §b{0}");
        defaults.put("model.catalog-empty", "§7Каталог моделей ещё не получен от облака. Доступно: §eMini§7, §ePro");
        defaults.put("model.available-header", "§7Доступные модели:");
        defaults.put("model.entry", " §8• {0} §8[{1}§8]");
        defaults.put("model.switch-hint", "§7Сменить: §e/dac model Mini §7| §e/dac model Pro");
        defaults.put("model.cooldown", "§7Кулдаун между сменами: §e15 сек.");
        defaults.put("model.only-one", "{prefix}§cМожно включить только одну модель: §e/dac model Mini §c| §e/dac model Pro§c.");
        defaults.put("model.switched", "{prefix}§a{0} Активная: §b{1}");
        defaults.put("model.switch-failed", "{prefix}§c{0}");
        defaults.put("model.pro-warning", "{prefix}§e§lВНИМАНИЕ: §fмодель §bPro §fвключена. §7Тарификация: §c4 токена §7за AIM-проверку и §c5 токенов §7за Pro-Attack.");

        defaults.put("monitor.not-found", "§cИгрок §e{0} §cне найден!");
        defaults.put("monitor.personal-on", "{prefix}§aВключен персональный мониторинг игрока §e{0}§a! Проверки будут выводиться в чат.");
        defaults.put("monitor.personal-off", "{prefix}§eМониторинг игрока §f{0} §eотключен.");
        defaults.put("monitor.global-on", "{prefix}§aВключен мониторинг §eвсех игроков§a! Все проверки будут выводиться в чат.");
        defaults.put("monitor.global-off", "{prefix}§eМониторинг всех игроков §cотключен§e.");
        defaults.put("monitor.only-player", "§cТолько игрок-администратор может использовать мониторинг!");

        defaults.put("offset.current", "{prefix}§fТекущее смещение высоты голограммы: §e{0} §fблоков.");
        defaults.put("offset.hint", "§7Изменить высоту: §e/dac offset <число> §7(например: 0.7, 1.2, 1.85)");
        defaults.put("offset.set", "{prefix}§aВысота голограммы над игроком установлена на §e{0} §aблоков! (Сохранено в config.yml)");
        defaults.put("offset.invalid", "{prefix}§cНеверное число! Пример: §e/dac offset 0.7");

        defaults.put("reload.success", "{prefix}§aКонфигурация, наказания, сообщения и модели перезагружены!");

        defaults.put("status.header", "§8======== [§1D§9eap§bAC AI Status§8] ========");
        defaults.put("status.model", "§fАктивная модель: §b{0} {1}");
        defaults.put("status.model-ready", "§a(Готова)");
        defaults.put("status.model-not-loaded", "§c(Нет загруженной модели)");
        defaults.put("status.cloud-model", "§fМодель в облаке: §b{0}");
        defaults.put("status.threshold", "§fПорог чата: §c{0}%");
        defaults.put("status.holograms", "§fГолограммы над головами: §e{0}");
        defaults.put("status.on", "Включены");
        defaults.put("status.off", "Выключены");
        defaults.put("status.offset", "§fСмещение высоты: §e{0} блоков");
        defaults.put("status.footer", "§8==========================================");

        defaults.put("testvl.usage", "{prefix}§cИспользование: §e/{0} testvl <Игрок> [vl1|vl2|vl3|vl4]");
        defaults.put("testvl.not-found", "{prefix}§cИгрок §e{0} §cне найден в сети!");

        defaults.put("disablepun.usage", "{prefix}§cИспользование: §e/{0} disablePun <Игрок> [true|false]");
        defaults.put("disablepun.not-found", "{prefix}§cИгрок §e{0} §cне найден в сети!");
        defaults.put("disablepun.disabled", "{prefix}§fДля игрока §e{0} §cОТКЛЮЧЕНЫ §fобнаружения и наказания §7(алерты в чате скрыты).");
        defaults.put("disablepun.enabled", "{prefix}§fДля игрока §e{0} §aВКЛЮЧЕНЫ §fобнаружения и наказания §7(алерты в чате показываются).");
        defaults.put("disablepun.target-disabled", "{prefix}§7Отображение обнаружений и получение наказаний для вас §cотключено§7.");
        defaults.put("disablepun.target-enabled", "{prefix}§7Отображение обнаружений и получение наказаний для вас §aвключено§7.");

        defaults.put("alerts.enabled", "{prefix}§aАлерты о подозрениях в чат §aВКЛЮЧЕНЫ§7.");
        defaults.put("alerts.disabled", "{prefix}§cАлерты о подозрениях в чат §cВЫКЛЮЧЕНЫ§7 (мониторинг и наказания работают как обычно).");
        defaults.put("alerts.usage", "{prefix}§cИспользование: §e/{0} alerts [on|off]");
        defaults.put("alerts.only-player", "{prefix}§cКоманда доступна только игроку-администратору.");

        defaults.put("startup.model-status", "§a[DeapAC] Model status: {0}");
        defaults.put("startup.model-active", "Active ({0})");
        defaults.put("startup.model-remote", "Cloud (remote)");

        defaults.put("cloud.bad-key", "{prefix}§cВнимание: ваш API токен DeapAC не указан или неверен! Пожалуйста, укажите валидный API ключ в config.yml (параметр cloud.api-key) и напишите §e/dac reload§c.");

        defaults.put("alert.detection", "{prefix}§fИгрок §e{0} §fподозревается в §c{1} §7(Вероятность: {2}§7)");
        defaults.put("monitor.line", MONITOR_LINE);
    }

    private void load() {
        config = YamlConfiguration.loadConfiguration(file);
        boolean changed = false;
        for (Map.Entry<String, String> entry : defaults.entrySet()) {
            if (!config.contains(entry.getKey())) {
                config.set(entry.getKey(), entry.getValue());
                changed = true;
            }
        }
        // Старый формат строки мониторинга меняем сами: цветной мусор в чате больше не нужен.
        if (LEGACY_MONITOR_LINE.equals(config.getString("monitor.line"))) {
            config.set("monitor.line", MONITOR_LINE);
            changed = true;
        }
        if (changed) {
            try {
                config.save(file);
            } catch (IOException e) {
                plugin.getLogger().warning("Не удалось сохранить messages.yml: " + e.getMessage());
            }
        }
    }

    public void reload() {
        load();
    }

    public String get(String key, Object... placeholders) {
        String raw = config.getString(key);
        if (raw == null) {
            raw = defaults.getOrDefault(key, key);
        }
        raw = raw.replace("{prefix}", config.getString("prefix", defaults.get("prefix")));
        for (int i = 0; i < placeholders.length; i++) {
            raw = raw.replace("{" + i + "}", placeholders[i] == null ? "" : String.valueOf(placeholders[i]));
        }
        return ChatColor.translateAlternateColorCodes('&', raw);
    }

    public void send(CommandSender sender, String key, Object... placeholders) {
        sender.sendMessage(net.kyori.adventure.text.Component.text(get(key, placeholders)));
    }
}
