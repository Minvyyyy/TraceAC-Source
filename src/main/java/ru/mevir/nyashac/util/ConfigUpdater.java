package ru.mevir.nyashac.util;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/**
 * Intelligent automatic config updater.
 * Uses the default config.yml as the master template for comments, structure,
 * and new keys, while flawlessly preserving all user customized values.
 * Automatically cleans up any corrupted or misplaced entries from older versions.
 */
public final class ConfigUpdater {

    private ConfigUpdater() {}

    public static void update(JavaPlugin plugin) {
        File configFile = new File(plugin.getDataFolder(), "config.yml");
        if (!configFile.exists()) {
            plugin.saveDefaultConfig();
            return;
        }

        try {
            InputStream defaultStream = plugin.getResource("config.yml");
            if (defaultStream == null) return;

            List<String> defaultLines = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(defaultStream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    defaultLines.add(line);
                }
            }

            YamlConfiguration defaultConfig = new YamlConfiguration();
            defaultConfig.loadFromString(String.join("\n", defaultLines));

            // Set in-memory defaults
            try {
                plugin.getConfig().setDefaults(defaultConfig);
                plugin.getConfig().options().copyDefaults(true);
            } catch (Throwable ignored) {}

            byte[] diskBytes = Files.readAllBytes(configFile.toPath());
            String diskContent = new String(diskBytes, StandardCharsets.UTF_8);
            // Старые ключи VL (minutes/detects/min-chance) больше не работают — убираем их с диска.
            diskContent = stripLegacyVlKeys(diskContent);
            YamlConfiguration diskConfig = new YamlConfiguration();
            diskConfig.loadFromString(diskContent);

            // Merge template lines with user values on disk
            List<String> mergedLines = mergeTemplateWithDisk(defaultLines, defaultConfig, diskConfig);
            // Старые пороги буфера 25/35/45/50 меняем на новые 85/110/130/150.
            mergedLines = migrateVlBuffers(mergedLines);
            // Кики и баны в наказаниях по умолчанию идут с анимацией.
            mergedLines = migrateVlPunishments(mergedLines);

            String mergedText = String.join("\n", mergedLines) + "\n";
            // Only rewrite file if content actually changed
            if (!mergedText.trim().equals(diskContent.trim())) {
                Files.write(configFile.toPath(), mergedText.getBytes(StandardCharsets.UTF_8));
                plugin.reloadConfig();
                plugin.getLogger().info("§a[DeapAC Config] Конфигурация успешно синхронизирована (все ваши настройки сохранены).");
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Could not auto-update config.yml: " + e.getMessage());
        }
    }

    /** Старые пороги буфера (25/35/45/50) заменяет на 85/110/130/150. */
    private static List<String> migrateVlBuffers(List<String> lines) {
        // Старые пороги для каждого VL (оба набора) -> новые.
        Map<String, Integer> fresh = new LinkedHashMap<>();
        fresh.put("vl1", 55);
        fresh.put("vl2", 65);
        fresh.put("vl3", 75);
        fresh.put("vl4", 100);
        Map<String, Map<Integer, Integer>> legacy = new LinkedHashMap<>();
        legacy.put("vl1", Map.of(25, 55, 85, 55));
        legacy.put("vl2", Map.of(35, 65, 110, 65));
        legacy.put("vl3", Map.of(45, 75, 130, 75));
        legacy.put("vl4", Map.of(50, 100, 150, 100));

        List<String> out = new ArrayList<>();
        boolean inVls = false;
        int vlsIndent = -1;
        String currentVl = null;

        for (String line : lines) {
            String trimmed = line.trim();
            int indent = getIndentation(line);
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                if (trimmed.startsWith("vls:")) {
                    inVls = indent == 0;
                    vlsIndent = indent;
                    currentVl = null;
                } else if (inVls && indent > vlsIndent && indent <= vlsIndent + 4) {
                    String k = trimmed.split(":", 2)[0].trim().toLowerCase();
                    currentVl = fresh.containsKey(k) ? k : null;
                } else if (inVls && currentVl != null && trimmed.startsWith("buffer:")) {
                    String raw = trimmed.substring("buffer:".length()).trim();
                    try {
                        int value = Integer.parseInt(raw);
                        Map<Integer, Integer> olds = legacy.get(currentVl);
                        if (olds != null && olds.containsKey(value)) {
                            out.add(line.substring(0, indent) + "buffer: " + fresh.get(currentVl));
                            continue;
                        }
                    } catch (NumberFormatException ignored) {}
                }
            }
            out.add(line);
        }
        return out;
    }

    /**
     * Старые типы наказаний заменяем на анимации:
     * VL2 DROP_ITEM -> KICK_ANIMATION, VL3 COMMAND (kick) -> KICK_ANIMATION,
     * VL4 COMMAND (ban) -> BAN_ANIMATION.
     */
    private static List<String> migrateVlPunishments(List<String> lines) {
        List<String> out = new ArrayList<>();
        String currentVl = null;
        boolean inPunishment = false;
        int punishIndent = -1;

        for (String line : lines) {
            String trimmed = line.trim();
            int indent = getIndentation(line);
            boolean data = !trimmed.isEmpty() && !trimmed.startsWith("#");

            if (data) {
                if (trimmed.matches("(?i)vl[1-4]:")) {
                    currentVl = trimmed.substring(0, trimmed.length() - 1).toLowerCase(Locale.ROOT);
                    inPunishment = false;
                } else if (currentVl != null && trimmed.equalsIgnoreCase("punishment:")) {
                    inPunishment = true;
                    punishIndent = indent;
                } else if (inPunishment && indent <= punishIndent) {
                    inPunishment = false;
                }

                if (inPunishment && trimmed.startsWith("type:")) {
                    String value = trimmed.substring("type:".length()).replace("\"", "").trim().toUpperCase(Locale.ROOT);
                    String replacement = null;
                    if (currentVl.equals("vl2") && (value.equals("DROP_ITEM") || value.equals("DROP"))) {
                        replacement = "KICK_ANIMATION";
                    } else if (currentVl.equals("vl3") && value.equals("COMMAND")) {
                        replacement = "KICK_ANIMATION";
                    } else if (currentVl.equals("vl4") && value.equals("COMMAND")) {
                        replacement = "BAN_ANIMATION";
                    }
                    if (replacement != null) {
                        out.add(line.substring(0, indent) + "type: \"" + replacement + "\"");
                        continue;
                    }
                }
            }
            out.add(line);
        }
        return out;
    }

    private static List<String> mergeTemplateWithDisk(List<String> defaultLines,
                                                      YamlConfiguration defaultConfig,
                                                      YamlConfiguration diskConfig) {
        List<String> out = new ArrayList<>();
        Deque<KeyInfo> stack = new ArrayDeque<>();
        Set<String> processedRootKeys = new HashSet<>();

        boolean skippingDefaultList = false;
        int listIndent = -1;

        for (String line : defaultLines) {
            String trimmed = line.trim();

            // Handle skipping default template list items when disk provided custom list
            if (skippingDefaultList) {
                int currentIndent = getIndentation(line);
                if (trimmed.startsWith("-") || (trimmed.startsWith("#") && currentIndent > listIndent)) {
                    continue; // Skip this template list item or comment inside the list
                } else if (trimmed.isEmpty()) {
                    continue;
                } else if (currentIndent <= listIndent) {
                    skippingDefaultList = false;
                }
            }

            // Pure comments or blank lines: output directly from template
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                out.add(line);
                continue;
            }

            int colonIdx = line.indexOf(':');
            if (colonIdx == -1 || trimmed.startsWith("-")) {
                out.add(line);
                continue;
            }

            int indent = getIndentation(line);
            String key = line.substring(indent, colonIdx).trim();

            while (!stack.isEmpty() && stack.peek().indent >= indent) {
                stack.pop();
            }

            String fullPath = stack.isEmpty() ? key : stack.peek().fullPath + "." + key;
            stack.push(new KeyInfo(indent, key, fullPath));

            if (stack.size() == 1) {
                processedRootKeys.add(key);
            }

            // Check if this path represents a ConfigurationSection in default config
            if (defaultConfig.isConfigurationSection(fullPath)) {
                // Section header (e.g. "vls:", "vl1:", "punishment:")
                out.add(line);
                continue;
            }

            // Leaf value or list key
            if (!diskConfig.contains(fullPath)) {
                // Disk doesn't have this key yet (new setting) -> use template's default line
                out.add(line);
                continue;
            }

            // Disk HAS this key! We substitute the disk's value
            String inlineComment = "";
            String afterColon = line.substring(colonIdx + 1);
            int hashIdx = afterColon.indexOf('#');
            if (hashIdx != -1) {
                inlineComment = "  " + afterColon.substring(hashIdx).trim();
            }

            if (diskConfig.isList(fullPath)) {
                List<?> list = diskConfig.getList(fullPath);
                if (list == null || list.isEmpty()) {
                    out.add(makeIndent(indent) + key + ": []" + (inlineComment.isEmpty() ? "" : " " + inlineComment));
                } else {
                    out.add(makeIndent(indent) + key + ":" + (inlineComment.isEmpty() ? "" : " " + inlineComment));
                    for (Object item : list) {
                        out.add(makeIndent(indent + 2) + "- " + formatYamlValue(item));
                    }
                }
                skippingDefaultList = true;
                listIndent = indent;
            } else if (diskConfig.isBoolean(fullPath)) {
                boolean b = diskConfig.getBoolean(fullPath);
                out.add(makeIndent(indent) + key + ": " + b + (inlineComment.isEmpty() ? "" : " " + inlineComment));
            } else if (diskConfig.isInt(fullPath) || diskConfig.isLong(fullPath)) {
                long val = diskConfig.getLong(fullPath);
                out.add(makeIndent(indent) + key + ": " + val + (inlineComment.isEmpty() ? "" : " " + inlineComment));
            } else if (diskConfig.isDouble(fullPath)) {
                double val = diskConfig.getDouble(fullPath);
                out.add(makeIndent(indent) + key + ": " + val + (inlineComment.isEmpty() ? "" : " " + inlineComment));
            } else {
                Object val = diskConfig.get(fullPath);
                out.add(makeIndent(indent) + key + ": " + formatYamlValue(val) + (inlineComment.isEmpty() ? "" : " " + inlineComment));
            }
        }

        // Preserve any custom root sections/keys present on disk that were not in default template
        for (String rootKey : diskConfig.getKeys(false)) {
            if (!processedRootKeys.contains(rootKey)) {
                out.add("");
                out.add("# Пользовательская настройка / Custom setting: " + rootKey);
                YamlConfiguration temp = new YamlConfiguration();
                temp.set(rootKey, diskConfig.get(rootKey));
                String secYaml = temp.saveToString();
                for (String sLine : secYaml.split("\r?\n")) {
                    if (!sLine.trim().isEmpty()) {
                        out.add(sLine);
                    }
                }
            }
        }

        return out;
    }

    /** Удаляет устаревшие ключи minutes/detects/min-chance внутри раздела vls. */
    private static String stripLegacyVlKeys(String content) {
        List<String> out = new ArrayList<>();
        boolean inVls = false;
        for (String line : content.split("\r?\n", -1)) {
            String trimmed = line.trim();
            int indent = getIndentation(line);
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                if (indent == 0) {
                    inVls = trimmed.startsWith("vls:");
                } else if (inVls) {
                    int colon = trimmed.indexOf(':');
                    if (colon > 0) {
                        String key = trimmed.substring(0, colon).trim();
                        if (key.equals("minutes") || key.equals("detects") || key.equals("min-chance")) {
                            continue;
                        }
                    }
                }
            }
            out.add(line);
        }
        return String.join("\n", out);
    }

    private static String formatYamlValue(Object obj) {
        if (obj == null) return "null";
        if (obj instanceof Boolean || obj instanceof Number) {
            return String.valueOf(obj);
        }
        String s = String.valueOf(obj);
        if (s.isEmpty()) return "\"\"";
        if (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false") || s.equalsIgnoreCase("null")
                || s.contains(":") || s.contains("#") || s.contains("\"") || s.contains("'")
                || s.contains("[") || s.contains("]") || s.contains("{") || s.contains("}")
                || s.startsWith("%") || s.startsWith("@") || s.startsWith("&") || s.startsWith("*")
                || s.startsWith("-") || s.startsWith("?") || s.contains("\n") || s.startsWith(" ") || s.endsWith(" ")) {
            return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return s;
    }

    private static String makeIndent(int count) {
        return " ".repeat(Math.max(0, count));
    }

    private static int getIndentation(String line) {
        int count = 0;
        while (count < line.length() && line.charAt(count) == ' ') {
            count++;
        }
        return count;
    }

    private static class KeyInfo {
        final int indent;
        final String key;
        final String fullPath;

        KeyInfo(int indent, String key, String fullPath) {
            this.indent = indent;
            this.key = key;
            this.fullPath = fullPath;
        }
    }
}
