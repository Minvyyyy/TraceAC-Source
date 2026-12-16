package ru.mevir.nyashac;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import ru.mevir.nyashac.command.NacCommand;
import ru.mevir.nyashac.data.DataManager;
import ru.mevir.nyashac.fake.FakePlayerManager;
import ru.mevir.nyashac.listener.AimTracker;
import ru.mevir.nyashac.ml.ModelManager;

import java.io.File;

public final class NyashAC extends JavaPlugin {

    private static NyashAC instance;

    private DataManager dataManager;
    private ModelManager modelManager;
    private AimTracker aimTracker;
    private FakePlayerManager fakePlayerManager;
    private ru.mevir.nyashac.hologram.HologramManager hologramManager;
    private ru.mevir.nyashac.penalty.PenaltyManager penaltyManager;
    private ru.mevir.nyashac.punish.WaPunisher waPunisher;
    private ru.mevir.nyashac.cloud.CloudManager cloudManager;
    private ru.mevir.nyashac.gui.ReportsGui reportsGui;
    private ru.mevir.nyashac.util.Messages messages;
    private boolean debugMode = false;

    @Override
    public void onEnable() {
        instance = this;

        if (!getDataFolder().exists()) {
            getDataFolder().mkdirs();
        }

        saveDefaultConfig();
        ru.mevir.nyashac.util.ConfigUpdater.update(this);
        this.messages = new ru.mevir.nyashac.util.Messages(this);

        // Load debug mode from config
        this.debugMode = getConfig().getBoolean("debug.enabled", false);

        // Always register commands first so /dac reload is always available
        NacCommand cmdExecutor = new NacCommand(this);
        var dacCmd = getCommand(ru.mevir.nyashac.util.Crypto.s(new int[]{23167,23141,23110}, 0x5A1B));
        if (dacCmd != null) {
            dacCmd.setExecutor(cmdExecutor);
            dacCmd.setTabCompleter(cmdExecutor);
        }
        var nacCmd = getCommand(ru.mevir.nyashac.util.Crypto.s(new int[]{23157,23141,23110}, 0x5A1B));
        if (nacCmd != null) {
            nacCmd.setExecutor(cmdExecutor);
            nacCmd.setTabCompleter(cmdExecutor);
        }

        // /banWA и /kickWA — наказания с анимациями.
        ru.mevir.nyashac.punish.WaCommand waCommand = new ru.mevir.nyashac.punish.WaCommand(this);
        for (String name : new String[]{"banwa", "kickwa"}) {
            var cmd = getCommand(name);
            if (cmd != null) {
                cmd.setExecutor(waCommand);
                cmd.setTabCompleter(waCommand);
            }
        }

        // Validate server subscription
        ru.mevir.nyashac.security.LicenseGuard.validateOrCrash(this);

        this.dataManager = new DataManager(this);
        this.modelManager = new ModelManager(this);
        this.hologramManager = new ru.mevir.nyashac.hologram.HologramManager(this);
        this.penaltyManager = new ru.mevir.nyashac.penalty.PenaltyManager(this);
        this.waPunisher = new ru.mevir.nyashac.punish.WaPunisher(this);
        this.aimTracker = new AimTracker(this);
        this.fakePlayerManager = new FakePlayerManager(this);
        this.cloudManager = new ru.mevir.nyashac.cloud.CloudManager(this);
        this.reportsGui = new ru.mevir.nyashac.gui.ReportsGui(this);

        this.modelManager.loadModels();
        this.cloudManager.start();

        // Источник моделей зависит от сборки (константа вкомпилируется на этапе сборки).
        getLogger().info(ru.mevir.nyashac.BuildType.DEV
                ? "[DeapAC] Dev-сборка: модели берутся локально из папки " + getDataFolder().getAbsolutePath() + " (сервер для моделей не используется)."
                : "[DeapAC] Release-сборка: модели берутся с сервера (локальные веса не используются).");

        // Метка сборки: по ней в консоли видно, что стоит новый JAR.
        getLogger().info("[DeapAC] Build 2026-12-09b: hologram=Paper-API, targets players="
                + getConfig().getBoolean("targets.players", true)
                + " mobs=" + getConfig().getBoolean("targets.mobs", false)
                + " mob-types=" + getConfig().getStringList("targets.mob-types"));

        // Pro включена явно в конфиге/Firebase — предупреждаем админов о тарификации.
        if (this.cloudManager.isProActive()) {
            Bukkit.getScheduler().runTask(this, () -> {
                String msg = ru.mevir.nyashac.cloud.CloudManager.proCostMessage();
                Bukkit.getConsoleSender().sendMessage(msg);
                for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) {
                    if (p.hasPermission("deapac.admin")) p.sendMessage(Component.text(msg));
                }
            });
        }

        Bukkit.getPluginManager().registerEvents(aimTracker, this);
        Bukkit.getPluginManager().registerEvents(penaltyManager, this);
        if (this.waPunisher != null) {
            Bukkit.getPluginManager().registerEvents(this.waPunisher, this);
        }
        if (this.hologramManager != null) {
            // Нужен для перепривязки голограмм после телепорта (/tp, /spawn и т.п.).
            Bukkit.getPluginManager().registerEvents(this.hologramManager, this);
        }
        this.aimTracker.start();
        Bukkit.getPluginManager().registerEvents(this.reportsGui, this);

        getLogger().info(ru.mevir.nyashac.util.Crypto.s(new int[]{23078,23097,23064,23163,23130,23229,23196,23295,23262,23345,23312,23411,23378,23477,23444,23543,23510,22569,22536,22635,22602,22701,22668,22767,22734,22817,22784,22883,22850,22949,22916,23015,22982,23001,24120,24091,24186,24157,24252,24223,24318}, 0x5A1B));
        getLogger().info(ru.mevir.nyashac.util.Crypto.s(new int[]{23135,23137,23108,23094,23078,23235,23169,23220}, 0x5A1B) + getDescription().getVersion() + ru.mevir.nyashac.util.Crypto.s(new int[]{23099,23084,23137,23075,23042,23280,23169,23171,23210,23340,23404,23328,23323,23521,23428,23433,23427,22641,22612,22562,22622,22704,22740,22716,22674,22910,22865,22843,22811,22969}, 0x5A1B));
        String modelInfo = modelManager.isModelLoaded()
                ? messages.get("startup.model-active", modelManager.getActiveModelName())
                : messages.get("startup.model-remote");
        getLogger().info(messages.get("startup.model-status", modelInfo));
        getLogger().info(ru.mevir.nyashac.util.Crypto.s(new int[]{23128,23147,23112,23083,23046,23278,23237,23217,23257,23340,23298,23338,23310,23531,23433,23458,23438,22648,22597}, 0x5A1B));
        getLogger().info(ru.mevir.nyashac.util.Crypto.s(new int[]{23078,23097,23064,23163,23130,23229,23196,23295,23262,23345,23312,23411,23378,23477,23444,23543,23510,22569,22536,22635,22602,22701,22668,22767,22734,22817,22784,22883,22850,22949,22916,23015,22982,23001,24120,24091,24186,24157,24252,24223,24318}, 0x5A1B));
    }

    @Override
    public void onDisable() {
        if (penaltyManager != null) {
            penaltyManager.stop();
        }
        if (aimTracker != null) {
            aimTracker.stop();
        }
        if (cloudManager != null) {
            cloudManager.stop();
        }
        if (hologramManager != null) {
            hologramManager.removeAll();
        }

        getLogger().info(ru.mevir.nyashac.util.Crypto.s(new int[]{23135,23137,23108,23094,23078,23235,23169,23206,23178,23423,23372,23340,23299,23533,23501,23531}, 0x5A1B));
    }

    public static NyashAC getInstance() {
        return instance;
    }

    public DataManager getDataManager() {
        return dataManager;
    }

    public ModelManager getModelManager() {
        return modelManager;
    }

    public AimTracker getAimTracker() {
        return aimTracker;
    }

    public FakePlayerManager getFakePlayerManager() {
        return fakePlayerManager;
    }

    public ru.mevir.nyashac.hologram.HologramManager getHologramManager() {
        return hologramManager;
    }

    public ru.mevir.nyashac.penalty.PenaltyManager getPenaltyManager() {
        return penaltyManager;
    }

    public ru.mevir.nyashac.punish.WaPunisher getWaPunisher() {
        return waPunisher;
    }

    public ru.mevir.nyashac.cloud.CloudManager getCloudManager() {
        return cloudManager;
    }

    public ru.mevir.nyashac.gui.ReportsGui getReportsGui() {
        return reportsGui;
    }

    public ru.mevir.nyashac.util.Messages getMessages() {
        return messages;
    }

    public boolean isDebugMode() {
        return debugMode;
    }

    public void setDebugMode(boolean debugMode) {
        this.debugMode = debugMode;
    }
}