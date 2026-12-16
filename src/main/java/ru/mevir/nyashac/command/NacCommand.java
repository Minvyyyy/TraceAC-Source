package ru.mevir.nyashac.command;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import ru.mevir.nyashac.NyashAC;
import ru.mevir.nyashac.cloud.CloudManager;
import ru.mevir.nyashac.util.ConfigUpdater;

public class NacCommand implements CommandExecutor, TabCompleter {
   private final NyashAC plugin;
   private static final String PREFIX = "§8[§1D§9eap§bAC§8] ";

   public NacCommand(NyashAC plugin) {
      this.plugin = plugin;
   }

   private String m(String key, Object... args) {
      return this.plugin.getMessages().get(key, args);
   }

   private void send(CommandSender sender, String key, Object... args) {
      sender.sendMessage(Component.text(this.m(key, args)));
   }

   public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
      if (!sender.hasPermission("deapac.admin")) {
         this.send(sender, "no-permission");
         return true;
      } else if (args.length != 0 && !args[0].equalsIgnoreCase("help")) {
         String sub = args[0].toLowerCase();
         switch (sub) {
            case "model":
               this.handleModel(sender, args);
               break;
            case "offset":
            case "yoffset":
            case "height":
               this.handleOffset(sender, args);
               break;
            case "monitor":
               this.handleMonitor(sender, args);
               break;
            case "reports":
            case "report":
            case "otchet":
               this.handleReports(sender, args);
               break;
            case "reload":
               this.handleReload(sender);
               break;
            case "status":
               this.handleStatus(sender);
               break;
            case "testvl":
               this.handleTestVl(sender, args, label);
               break;
            case "disablepun":
               this.handleDisablePun(sender, args, label);
               break;
            case "alerts":
               this.handleAlerts(sender, args);
               break;
            default:
               this.send(sender, "unknown-command", label);
         }

         return true;
      } else {
         this.sendHelp(sender, label);
         return true;
      }
   }

   private void handleModel(CommandSender sender, String[] args) {
      CloudManager cloud = this.plugin.getCloudManager();
      if (args.length < 2) {
         this.send(sender, "model.current", cloud.getActiveModelDisplayName());
         sender.sendMessage(Component.text("§7" + cloud.getActiveModelSummary()));
         List<CloudManager.ModelInfo> models = cloud.getVisibleModels();
         if (models.isEmpty()) {
            this.send(sender, "model.catalog-empty");
         } else {
            this.send(sender, "model.available-header");
            for (CloudManager.ModelInfo info : models) {
               String state = info.enabled() ? "§aвкл" : "§cвыкл";
               this.send(sender, "model.entry", info.summary(), state);
            }
         }
         this.send(sender, "model.switch-hint");
         this.send(sender, "model.cooldown");
      } else {
         StringBuilder sb = new StringBuilder();

         for (int i = 1; i < args.length; i++) {
            if (i > 1) {
               sb.append(" ");
            }

            sb.append(args[i]);
         }

         String input = sb.toString();
         String low = input.toLowerCase(Locale.ROOT);
         boolean wantsMini = low.contains("mini");
         boolean wantsPro = low.contains("pro") || low.contains("mas");
         boolean wantsAll = low.contains("both") || low.contains("dual") || low.contains("all");
         int chosen = (wantsMini ? 1 : 0) + (wantsPro ? 1 : 0);
         if (wantsAll || chosen != 1) {
            this.send(sender, "model.only-one");
            return;
         }

         this.plugin.getCloudManager().requestModelChangeAsync(input, result -> {
            if (result.success()) {
               if (this.plugin.getModelManager() != null) {
                  this.plugin.getModelManager().setActiveModel(result.activeModels());
                  if (this.plugin.getHologramManager() != null) {
                     this.plugin.getHologramManager().refreshModelTags(this.plugin.getModelManager().getActiveModelName());
                  }
               }
               this.send(sender, "model.switched", result.message(), cloud.getActiveModelDisplayName());
               sender.sendMessage(Component.text("§7" + cloud.getActiveModelSummary()));
               CloudManager.ModelInfo active = cloud.getActiveModelInfo();
               if (active != null && active.key().equalsIgnoreCase("pro")) {
                  notifyProCost(Bukkit.getConsoleSender());
                  for (Player admin : Bukkit.getOnlinePlayers()) {
                     if (admin.hasPermission("deapac.admin")) notifyProCost(admin);
                  }
               }
            } else {
               this.send(sender, "model.switch-failed", result.message());
            }
         });
      }
   }

   /**
    * Уведомление админов о тарификации Pro: сервер списывает 4 токена за AIM-проверку
    * и 5 токенов за Pro-Attack, пока модель включена.
    */
   public void notifyProCost(CommandSender sender) {
      this.send(sender, "model.pro-warning");
   }

   /** /dac reports — меню отчётов: головы игроков с детектами выше порога. */
   private void handleReports(CommandSender sender, String[] args) {
      if (!(sender instanceof Player player)) {
         sender.sendMessage(Component.text(PREFIX + "§cМеню отчётов можно открыть только из игры."));
         return;
      }
      int page = 0;
      if (args.length >= 2) {
         try {
            page = Math.max(0, Integer.parseInt(args[1]) - 1);
         } catch (NumberFormatException ignored) {
            page = 0;
         }
      }
      this.plugin.getReportsGui().open(player, page);
   }

   private void handleMonitor(CommandSender sender, String[] args) {
      if (sender instanceof Player staff) {
         if (args.length >= 2 && !args[1].equalsIgnoreCase("all")) {
            Player target = Bukkit.getPlayer(args[1]);
            if (target == null) {
               this.send(sender, "monitor.not-found", args[1]);
            } else {
               boolean enabled = this.plugin.getAimTracker().toggleMonitor(staff.getUniqueId(), target.getUniqueId());
               if (enabled) {
                  this.send(staff, "monitor.personal-on", target.getName());
               } else {
                  this.send(staff, "monitor.personal-off", target.getName());
               }
            }
         } else {
            boolean enabled = this.plugin.getAimTracker().toggleGlobalMonitor(staff.getUniqueId());
            if (enabled) {
               this.send(staff, "monitor.global-on");
            } else {
               this.send(staff, "monitor.global-off");
            }
         }
      } else {
         this.send(sender, "monitor.only-player");
      }
   }

   private void setConfigValueSafely(String keyLeaf, String rawValue) {
      try {
         File configFile = new File(this.plugin.getDataFolder(), "config.yml");
         if (configFile.exists()) {
            List<String> lines = Files.readAllLines(configFile.toPath(), StandardCharsets.UTF_8);
            boolean replaced = false;

            for (int i = 0; i < lines.size(); i++) {
               String line = lines.get(i);
               String trimmed = line.trim();
               if (trimmed.startsWith(keyLeaf + ":")) {
                  int colonIdx = line.indexOf(58);
                  String prefix = line.substring(0, colonIdx + 1);
                  lines.set(i, prefix + " " + rawValue);
                  replaced = true;
                  break;
               }
            }

            if (replaced) {
               Files.write(configFile.toPath(), lines, StandardCharsets.UTF_8);
            }
         }
      } catch (Exception var11) {
         this.plugin.getLogger().warning("Could not safely update " + keyLeaf + " in config.yml: " + var11.getMessage());
      }
   }

   private void handleOffset(CommandSender sender, String[] args) {
      if (args.length < 2) {
         double current = this.plugin.getConfig().getDouble("hologram.y-offset", 0.7);
         this.send(sender, "offset.current", current);
         this.send(sender, "offset.hint");
      } else {
         try {
            double val = Double.parseDouble(args[1].replace(",", "."));
            this.plugin.getConfig().set("hologram.y-offset", val);
            this.setConfigValueSafely("y-offset", String.valueOf(val));
            this.plugin.getHologramManager().setGlobalOffset(val);
            this.send(sender, "offset.set", val);
         } catch (NumberFormatException var5) {
            this.send(sender, "offset.invalid");
         }
      }
   }

   private void handleReload(CommandSender sender) {
      ConfigUpdater.update(this.plugin);
      this.plugin.reloadConfig();
      this.plugin.getMessages().reload();
      this.plugin.getCloudManager().reloadConfig();
      this.plugin.getModelManager().loadModels();
      this.send(sender, "reload.success");
   }

   private void handleStatus(CommandSender sender) {
      this.send(sender, "status.header");
      String modelState = this.plugin.getModelManager().isModelLoaded()
              ? this.m("status.model-ready")
              : this.m("status.model-not-loaded");
      this.send(sender, "status.model", this.plugin.getModelManager().getActiveModelName(), modelState);
      String cloudModel = this.plugin.getCloudManager().getActiveModelDisplayName();
      if (cloudModel != null && !cloudModel.isBlank()) {
         this.send(sender, "status.cloud-model", cloudModel);
      }
      this.send(sender, "status.threshold", this.plugin.getConfig().getInt("notifications.alert-threshold", 70));
      this.send(sender, "status.holograms", this.plugin.getConfig().getBoolean("hologram.enabled", true)
              ? this.m("status.on") : this.m("status.off"));
      this.send(sender, "status.offset", this.plugin.getConfig().getDouble("hologram.y-offset", 1.85));
      this.send(sender, "status.footer");
   }

   private void handleTestVl(CommandSender sender, String[] args, String label) {
      if (args.length < 2) {
         this.send(sender, "testvl.usage", label);
      } else {
         String targetName = args[1];
         Player target = Bukkit.getPlayer(targetName);
         if (target != null && target.isOnline()) {
            String vlLevel = args.length >= 3 ? args[2] : "vl1";
            this.plugin.getPenaltyManager().triggerVlManually(target, vlLevel, sender);
         } else {
            this.send(sender, "testvl.not-found", targetName);
         }
      }
   }

   private void handleDisablePun(CommandSender sender, String[] args, String label) {
      Player target;
      Boolean explicitState = null;
      if (args.length < 2) {
         if (!(sender instanceof Player)) {
            this.send(sender, "disablepun.usage", label);
            return;
         }
         target = (Player)sender;
      } else {
         target = Bukkit.getPlayer(args[1]);
         if (target == null) {
            this.send(sender, "disablepun.not-found", args[1]);
            return;
         }

         if (args.length >= 3) {
            if (args[2].equalsIgnoreCase("true") || args[2].equalsIgnoreCase("on") || args[2].equalsIgnoreCase("1")) {
               explicitState = true;
            } else if (args[2].equalsIgnoreCase("false") || args[2].equalsIgnoreCase("off") || args[2].equalsIgnoreCase("0")) {
               explicitState = false;
            }
         }
      }

      boolean disabled;
      if (explicitState != null) {
         this.plugin.getPenaltyManager().setDisabled(target.getUniqueId(), explicitState);
         disabled = explicitState;
      } else {
         disabled = this.plugin.getPenaltyManager().toggleDisabled(target.getUniqueId());
      }

      if (disabled) {
         this.send(sender, "disablepun.disabled", target.getName());
         if (sender != target) {
            this.send(target, "disablepun.target-disabled");
         }
      } else {
         this.send(sender, "disablepun.enabled", target.getName());
         if (sender != target) {
            this.send(target, "disablepun.target-enabled");
         }
      }
   }

   private void handleAlerts(CommandSender sender, String[] args) {
      if (!(sender instanceof Player player)) {
         this.send(sender, "alerts.only-player");
         return;
      }

      Boolean explicit = null;
      if (args.length >= 2) {
         String value = args[1].toLowerCase(Locale.ROOT);
         if (value.equals("on") || value.equals("true") || value.equals("1") || value.equals("enable")) {
            explicit = true;
         } else if (value.equals("off") || value.equals("false") || value.equals("0") || value.equals("disable")) {
            explicit = false;
         } else {
            this.send(sender, "alerts.usage", "alerts");
            return;
         }
      }

      boolean enabled = explicit != null
              ? this.plugin.getAimTracker().setAlertsEnabled(player.getUniqueId(), explicit)
              : this.plugin.getAimTracker().toggleAlerts(player.getUniqueId());
      this.send(sender, enabled ? "alerts.enabled" : "alerts.disabled");
   }

   private void sendHelp(CommandSender sender, String label) {
      this.send(sender, "help.header");
      this.send(sender, "help.model", label);
      this.send(sender, "help.status", label);
      this.send(sender, "help.monitor", label);
      this.send(sender, "help.reports", label);
      this.send(sender, "help.offset", label);
      this.send(sender, "help.reload", label);
      this.send(sender, "help.testvl", label);
      this.send(sender, "help.disablepun", label);
      this.send(sender, "help.alerts", label);
      this.send(sender, "help.help", label);
      this.send(sender, "help.footer");
   }

   @Nullable
   public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
      if (args.length == 1) {
         return this.filter(
            List.of(
               "model",
               "monitor",
               "reports",
               "offset",
               "reload",
               "score",
               "status",
               "testvl",
               "disablepun",
               "alerts",
               "help"
            ),
            args[0]
         );
      } else {
         if (args.length == 2) {
            if (args[0].equalsIgnoreCase("monitor") || args[0].equalsIgnoreCase("testvl") || args[0].equalsIgnoreCase("disablepun")) {
               List<String> names = new ArrayList<>();
               if (args[0].equalsIgnoreCase("monitor")) {
                  names.add("all");
               }

               for (Player p : Bukkit.getOnlinePlayers()) {
                  names.add(p.getName());
               }

               return this.filter(names, args[1]);
            }

            if (args[0].equalsIgnoreCase("model")) {
               return this.filter(List.of("Mini", "Pro"), args[1]);
            }

            if (args[0].equalsIgnoreCase("alerts")) {
               return this.filter(List.of("on", "off"), args[1]);
            }
         }

         if (args.length == 3) {
            if (args[0].equalsIgnoreCase("testvl")) {
               return this.filter(List.of("vl1", "vl2", "vl3", "vl4", "1", "2", "3", "4"), args[2]);
            }

            if (args[0].equalsIgnoreCase("disablepun")) {
               return this.filter(List.of("true", "false"), args[2]);
            }
         }

         return List.of();
      }
   }

   private List<String> filter(List<String> list, String prefix) {
      List<String> res = new ArrayList<>();

      for (String s : list) {
         if (s.toLowerCase().startsWith(prefix.toLowerCase())) {
            res.add(s);
         }
      }

      return res;
   }
}
