package ru.mevir.nyashac.util;

/**
 * Utility for formatting percentages with a single staff-facing color scale.
 *
 * <p>Шкала одна на весь плагин: голограмма, живой монитор, алерты, debug-вывод.
 * Малый процент — это хорошо (игрок чистый), поэтому он зелёный, а не красный.
 */
public final class ColorUtil {

    private ColorUtil() {}

    /**
     * Цвет по проценту подозрительности (0 - 100):
     * 0 - 25: зелёный — норма, 26 - 50: жёлтый — стоит присмотреться,
     * 51 - 75: золотой — подозрительно, 76 - 100: красный — детект.
     */
    public static String getGradientColor(int percent) {
        percent = Math.max(0, Math.min(100, percent));

        if (percent <= 25) {
            return "§a"; // зелёный
        } else if (percent <= 50) {
            return "§e"; // жёлтый
        } else if (percent <= 75) {
            return "§6"; // золотой/оранжевый
        } else {
            return "§c"; // красный
        }
    }

    /**
     * Форматирует процент вместе с его цветом (например, {@code §a12%}).
     */
    public static String formatChance(int percent) {
        return getGradientColor(percent) + percent + "%";
    }
}
