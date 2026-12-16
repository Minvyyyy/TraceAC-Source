package ru.mevir.nyashac.punish;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import ru.mevir.nyashac.NyashAC;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * /banWA <игрок> <дни> [причина] [anim1|anim2|anim3]
 * /kickWA <игрок> [причина] [anim1|anim2|anim3]
 *
 * anim1 — плавный подъём вверх, anim2 — отброс и удар о землю,
 * anim3 — варден (или скелет) выходит из земли и пинает игрока,
 * Без animN выбирается случайная анимация.
 */
public final class WaCommand implements CommandExecutor, TabCompleter {

    private final NyashAC plugin;

    public WaCommand(NyashAC plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("deapac.admin")) {
            sender.sendMessage(Component.text("§cНет прав."));
            return true;
        }

        boolean kick = label.toLowerCase(Locale.ROOT).contains("kick");

        int minArgs = kick ? 1 : 2;
        if (args.length < minArgs) {
            sender.sendMessage(Component.text(kick
                    ? "§cИспользование: /kickWA <игрок> [причина] [anim1|anim2|anim3]"
                    : "§cИспользование: /banWA <игрок> <дни> [причина] [anim1|anim2|anim3]"));
            return true;
        }

        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            sender.sendMessage(Component.text("§cИгрок §e" + args[0] + " §cне найден в сети."));
            return true;
        }

        int animation = 0;
        int days = 0;
        List<String> words = new ArrayList<>();

        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            String low = arg.toLowerCase(Locale.ROOT);

            if (low.equals("anim1") || low.equals("1")) {
                animation = 1;
                continue;
            }
            if (low.equals("anim2") || low.equals("2")) {
                animation = 2;
                continue;
            }
            if (low.equals("anim3") || low.equals("3")) {
                animation = 3;
                continue;
            }
            if (!kick && days == 0) {
                try {
                    days = Math.max(0, Integer.parseInt(arg));
                    continue;
                } catch (NumberFormatException ignored) {
                    // не число — это часть причины
                }
            }
            words.add(arg);
        }

        String reason = words.isEmpty() ? "Подозрительное поведение" : String.join(" ", words);

        plugin.getWaPunisher().start(target, animation, kick ? WaPunisher.Mode.KICK : WaPunisher.Mode.BAN, days, reason);

        String what = kick ? "Кик" : "Бан";
        String term = kick ? "" : (days > 0 ? " на §e" + days + " дн." : " §4навсегда");
        sender.sendMessage(Component.text("§8[§1D§9eap§bAC§8] §a" + what + term + " §aдля §e" + target.getName()
                + "§a. Анимация: §e" + (animation == 0 ? "случайная" : animation)));
        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    out.add(p.getName());
                }
            }
        } else if (args.length >= 2 && args.length <= 6) {
            if (!out.contains("anim1")) out.add("anim1");
            out.add("anim2");
            out.add("anim3");
        }
        return out;
    }
}
