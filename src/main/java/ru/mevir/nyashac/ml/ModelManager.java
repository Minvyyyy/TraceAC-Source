package ru.mevir.nyashac.ml;

import ru.mevir.nyashac.NyashAC;
import ru.mevir.nyashac.data.CheckType;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ModelManager загружает готовые веса Mini (компактная гибридная свёрточная сеть)
 * и Pro (та же архитектура HybridNeuralModel, что и Mini) для всех категорий
 * (AIM, ATTACK, BLOCK) и выполняет инференс.
 *
 * В Release-сборке локального обучения нет: веса приходят только готовыми файлами
 * (model_*.dat) — обучение выполняется вне сервера.
 */
public class ModelManager {

    private final NyashAC plugin;

    private final Map<CheckType, BaseNeuralModel> miniCategoryModels = new ConcurrentHashMap<>();
    private final Map<CheckType, BaseNeuralModel> proCategoryModels = new ConcurrentHashMap<>();
    // Версия модели из имени файла (opus-1.1 -> "Opus 1.1"), tier -> суффикс.
    private final Map<String, String> tierVersionTags = new ConcurrentHashMap<>();

    private volatile String activeTier = "Mini";

    public ModelManager(NyashAC plugin) {
        this.plugin = plugin;
    }

    public void loadModels() {
        File dataFolder = plugin.getDataFolder();
        if (!dataFolder.exists()) {
            dataFolder.mkdirs();
        }

        for (CheckType ct : CheckType.values()) {
            loadCategoryModel(ct, "mini", dataFolder);
            loadCategoryModel(ct, "pro", dataFolder);
        }

        // Перенос обучения: Pro без своих весов работает на весах Mini.
        for (CheckType ct : CheckType.values()) {
            BaseNeuralModel miniModel = miniCategoryModels.get(ct);
            if (miniModel != null) {
                proCategoryModels.putIfAbsent(ct, miniModel);
            }
        }

        String configuredModel = plugin.getConfig().getString("active-model", "Mini");
        setActiveModel(configuredModel);
    }

    private static final java.util.regex.Pattern MODEL_FILE_PATTERN =
            java.util.regex.Pattern.compile("^model[_-](?<tier>[a-z]+)(?:[_-](?<cat>aim|attack|block))?(?:[_-](?<tag>[a-z0-9._-]+))?\\.dat$",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    /** "opus-1.1" -> "Opus 1.1" — версия из имени файла добавляется к имени модели. */
    private static String prettyTag(String tag) {
        if (tag == null || tag.isBlank()) return "";
        StringBuilder sb = new StringBuilder();
        for (String w : tag.split("[-_.\\s]+")) {
            if (w.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        }
        return sb.toString();
    }

    /**
     * Ищет файл модели по похожему имени: model_mini_attack_opus-1.1.dat,
     * model_mini_opus-1.1.dat, model_mas_attack.dat, Mini-ATTACK.dat.
     * Свежий файл с версионным суффиксом важнее безымянного.
     */
    private File findTierFile(File dir, String tier, CheckType type) {
        File[] files = dir.listFiles();
        if (files == null) return null;
        String cat = type.name().toLowerCase();
        String[] aliases = "pro".equals(tier) ? new String[]{"pro", "mas"} : new String[]{tier};

        File best = null;
        String bestTag = "";
        long bestTime = Long.MIN_VALUE;
        boolean bestTagged = false;

        for (File file : files) {
            if (!file.isFile() || !file.getName().toLowerCase().endsWith(".dat")) continue;
            java.util.regex.Matcher m = MODEL_FILE_PATTERN.matcher(file.getName());
            String candidateTier;
            String candidateCat;
            String candidateTag;
            if (m.matches()) {
                candidateTier = m.group("tier") == null ? "" : m.group("tier").toLowerCase();
                candidateCat = m.group("cat") == null ? "aim" : m.group("cat").toLowerCase();
                candidateTag = prettyTag(m.group("tag"));
            } else {
                // Legacy: Mini-ATTACK.dat
                String lower = file.getName().toLowerCase();
                int dash = lower.indexOf('-');
                int dot = lower.lastIndexOf('.');
                if (dash <= 0 || dot <= dash) continue;
                candidateTier = lower.substring(0, dash);
                candidateCat = lower.substring(dash + 1, dot);
                candidateTag = "";
            }
            boolean tierMatch = false;
            for (String alias : aliases) {
                if (alias.equals(candidateTier)) {
                    tierMatch = true;
                    break;
                }
            }
            if (!tierMatch) continue;
            if (!candidateCat.equals(cat)) continue;

            boolean tagged = !candidateTag.isBlank();
            long modified = file.lastModified();
            if (best == null || (tagged && !bestTagged) || (tagged == bestTagged && modified > bestTime)) {
                best = file;
                bestTag = candidateTag;
                bestTime = modified;
                bestTagged = tagged;
            }
        }
        if (best != null && !bestTag.isBlank()) {
            tierVersionTags.put(tier, bestTag);
        }
        return best;
    }

    private Map<CheckType, BaseNeuralModel> tierMap(String tier) {
        if ("pro".equalsIgnoreCase(tier)) return proCategoryModels;
        return miniCategoryModels;
    }

    private void loadCategoryModel(CheckType type, String tier, File dataFolder) {
        boolean isPro = "pro".equalsIgnoreCase(tier);
        String tierTitle = isPro ? "Pro" : "Mini";
        File file = findTierFile(dataFolder, tier, type);
        if (file == null) {
            return;
        }
        try {
            BaseNeuralModel m = MiniModel.load(file);
            if (!m.isTrained()) {
                plugin.getLogger().warning(String.format(
                        "%s %s model in %s is not trained — файл весов пустой или повреждён",
                        tierTitle, type.getDisplayName(), file.getName()));
                return;
            }
            tierMap(tier).put(type, m);
            plugin.getLogger().info(String.format("Loaded %s model for %s from %s",
                    tierTitle, type.getDisplayName(), file.getName()));
        } catch (Exception e) {
            plugin.getLogger().warning(String.format(
                    "Could not load %s %s model from %s (%s). Файл от старой версии — замените веса model_*.dat",
                    tierTitle, type.getDisplayName(), file.getName(), e.getMessage()));
        }
    }

    public boolean setActiveModel(String modelName) {
        if ("Both".equalsIgnoreCase(modelName) || "Dual".equalsIgnoreCase(modelName)) {
            if (!ru.mevir.nyashac.security.LicenseGuard.isProAllowed()) {
                plugin.getLogger().warning("Subscription tier 'Mini' does not allow 'Both' models! Reverting to Mini.");
                activeTier = "Mini";
                return false;
            }
            activeTier = "Both";
            return true;
        }
        if ("Pro".equalsIgnoreCase(modelName) || "MaS".equalsIgnoreCase(modelName)) {
            if (!ru.mevir.nyashac.security.LicenseGuard.isProAllowed()) {
                plugin.getLogger().warning("Subscription tier 'Mini' does not allow 'Pro' model! Reverting to Mini.");
                activeTier = "Mini";
                return false;
            }
            activeTier = "Pro";
            return true;
        }
        activeTier = "Mini";
        return true;
    }

    public String getActiveModelName() {
        String tag = tierVersionTags.get(activeTier.toLowerCase(java.util.Locale.ROOT));
        return (tag == null || tag.isBlank()) ? activeTier : activeTier + " " + tag;
    }

    public BaseNeuralModel getActiveModel() {
        return getModel(activeTier, CheckType.AIM);
    }

    public BaseNeuralModel getModel(boolean isPro, CheckType type) {
        return getModel(isPro ? "pro" : "mini", type);
    }

    public BaseNeuralModel getModel(String tier, CheckType type) {
        if (type == null) type = CheckType.AIM;
        return tierMap(tier == null ? "mini" : tier).get(type);
    }

    public MiniModel getMiniModel() {
        BaseNeuralModel m = miniCategoryModels.get(CheckType.AIM);
        return (m instanceof MiniModel mm) ? mm : new MiniModel();
    }

    public ProModel getProModel() {
        BaseNeuralModel m = proCategoryModels.get(CheckType.AIM);
        return (m instanceof ProModel pm) ? pm : new ProModel();
    }

    public boolean isModelLoaded() {
        if ("Both".equalsIgnoreCase(activeTier) || "Dual".equalsIgnoreCase(activeTier)) {
            for (Map<CheckType, BaseNeuralModel> map : java.util.List.of(miniCategoryModels, proCategoryModels)) {
                for (BaseNeuralModel m : map.values()) {
                    if (m != null && m.isTrained()) return true;
                }
            }
            return false;
        }
        Map<CheckType, BaseNeuralModel> map = tierMap(activeTier);
        for (BaseNeuralModel m : map.values()) {
            if (m != null && m.isTrained()) return true;
        }
        return false;
    }

    public boolean isCategoryTrained(CheckType type) {
        if (type == null) type = CheckType.AIM;
        if ("Both".equalsIgnoreCase(activeTier) || "Dual".equalsIgnoreCase(activeTier)) {
            boolean miniT = miniCategoryModels.get(type) != null && miniCategoryModels.get(type).isTrained();
            boolean proT = proCategoryModels.get(type) != null && proCategoryModels.get(type).isTrained();
            return miniT || proT;
        }
        BaseNeuralModel m = tierMap(activeTier).get(type);
        return m != null && m.isTrained();
    }

    public boolean isCategoryTrained(boolean isPro, CheckType type) {
        BaseNeuralModel m = isPro ? proCategoryModels.get(type) : miniCategoryModels.get(type);
        return m != null && m.isTrained();
    }

    public double predict(double[] features) {
        return predict(features, CheckType.AIM);
    }

    public double predict(double[] features, CheckType type) {
        return predict(features, null, type);
    }

    public record DualPrediction(double miniProb, double proProb, double ensembleProb, String modelTag) {}

    /**
     * Оценка окна двумя моделями одновременно (Mini и Pro).
     */
    public DualPrediction predictDetailed(double[] features, double[][] seq, CheckType type) {
        if (features == null || type == null) return new DualPrediction(-1, -1, -1, activeTier);

        BaseNeuralModel miniM = miniCategoryModels.get(type);
        BaseNeuralModel proM = proCategoryModels.get(type);

        double pMini = (miniM != null && miniM.isTrained()) ? miniM.predictSequence(seq, features) : -1;
        double pPro = (proM != null && proM.isTrained()) ? proM.predictSequence(seq, features) : -1;

        if ("Both".equalsIgnoreCase(activeTier) || "Dual".equalsIgnoreCase(activeTier)) {
            if (pMini < 0 && pPro < 0) return new DualPrediction(-1, -1, -1, "Both");
            if (pMini < 0) return new DualPrediction(-1, pPro, pPro, "Pro");
            if (pPro < 0) return new DualPrediction(pMini, -1, pMini, "Mini");

            // Ансамбль двух моделей: максимум уверенности
            double ensemble = Math.max(pMini, pPro);
            String tag = String.format("Dual [Mini:%.0f%%|Pro:%.0f%%]", pMini * 100, pPro * 100);
            return new DualPrediction(pMini, pPro, ensemble, tag);
        } else if ("Pro".equalsIgnoreCase(activeTier)) {
            return new DualPrediction(-1, pPro, pPro, "Pro");
        } else {
            return new DualPrediction(pMini, -1, pMini, "Mini");
        }
    }

    /**
     * Оценка окна: агрегаты + сырая последовательность тиков.
     * -1 означает, что модель воздержалась (нет модели, невиданное поведение).
     */
    public double predict(double[] features, double[][] seq, CheckType type) {
        return predictDetailed(features, seq, type).ensembleProb();
    }
}
