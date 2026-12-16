package ru.mevir.nyashac.ml;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Токенизатор тиков — слой, который превращает пару (deltaYaw, deltaPitch)
 * в дискретный символ из выученного словаря плюс небольшой остаток.
 *
 * Зачем это нужно (идея взята из пайплайна MLSAC, где поворот делится на шаг
 * сенсы игрока — yawSensStep/pitchSensStep — и отдельно считается остаток
 * деления yawDivisorResidue/pitchDivisorResidue):
 *
 *  1. Сенс-инвариантность. Абсолютные градусы ничего не говорят: игрок с высокой
 *     сенсой за тик крутит в 5 раз больше, чем с низкой, при одинаковой физике
 *     руки. Поэтому дельты сначала делятся на устойчивый масштаб окна/датасета
 *     (MAD, а не среднее квадратичное — выбросы вроде разворота на 180° его не
 *     раздувают), и только потом попадают в сеть.
 *  2. Общий словарь. Один и тот же токен означает одно и то же во всех окнах,
 *     поэтому свёртка учит фильтр по токену, а не по конкретному значению
 *     градусов. Это резко снижает объём данных, нужный для обобщения: словарь
 *     V символов вместо непрерывной плоскости.
 *  3. Квантование видно. Остаток (residual) — расстояние от реальной дельты до
 *     центра токена — это прямая замена mlsac-овскому yawDivisorResidue. У
 *     человека остаток «дышит», у аимбота с шагом мыши он либо почти нулевой,
 *     либо строго повторяется. Сеть получает и символ, и остаток.
 *
 * Словарь строится k-means (k-means++ инициализация) по нормированным дельтам
 * обучающего набора, поэтому коды ложатся плотнее там, где плотнее данные.
 */
final class TickTokenizer {

    static final int MAX_FIT_POINTS = 6000;
    private static final int KMEANS_ITERS = 15;

    private final int V;
    private double[][] centroids;
    private boolean fitted = false;

    TickTokenizer(int vocab) {
        this.V = vocab;
        this.centroids = new double[vocab][HybridNeuralModel.CHANNELS];
    }

    int vocabSize() {
        return V;
    }

    boolean isFitted() {
        return fitted;
    }

    /** Ближайший код для уже нормированной (u) точки. */
    int nearest(double x, double y) {
        int best = 0;
        double bestD = Double.MAX_VALUE;
        for (int v = 0; v < V; v++) {
            double dx = x - centroids[v][0];
            double dy = y - centroids[v][1];
            double d = dx * dx + dy * dy;
            if (d < bestD) {
                bestD = d;
                best = v;
            }
        }
        return best;
    }

    double centroid(int v, int c) {
        return centroids[v][c];
    }

    /**
     * Строит словарь по нормированным тикам обучающего набора.
     *
     * @param seqs  окна (сырые дельты)
     * @param n     сколько окон использовать
     * @param mean  средние каналов (для нормировки)
     * @param scale устойчивый масштаб каналов (MAD)
     */
    void fit(double[][][] seqs, int n, double[] mean, double[] scale) {
        int[] idx = new int[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        fit(seqs, idx, mean, scale);
    }

    /** Словарь строится только по обучающим окнам: holdout не должен влиять на код. */
    void fit(double[][][] seqs, int[] idx, double[] mean, double[] scale) {
        List<double[]> pts = new ArrayList<>();
        int total = 0;
        for (int i : idx) total += seqs[i] == null ? 0 : seqs[i].length;
        int stride = Math.max(1, total / MAX_FIT_POINTS);
        int seen = 0;
        for (int i : idx) {
            double[][] s = seqs[i];
            if (s == null) continue;
            for (double[] tick : s) {
                if (seen++ % stride != 0) continue;
                if (pts.size() >= MAX_FIT_POINTS) break;
                double uy = clamp((tick[0] - mean[0]) / safe(scale[0]));
                double up = clamp((tick[1] - mean[1]) / safe(scale[1]));
                pts.add(new double[]{uy, up});
            }
        }
        if (pts.size() < V) {
            // Данных мало (или тиков нет вовсе) — строим регулярную сетку,
            // чтобы словарь всё равно был валидным и детерминированным.
            grid(scale);
            return;
        }
        kmeans(pts);
    }

    /** Регулярная сетка на [-3.5, 3.5]: запасной словарь без данных. */
    void grid(double[] scale) {
        int g = Math.max(2, (int) Math.round(Math.sqrt(V)));
        double lo = -3.5, hi = 3.5, stepv = (hi - lo) / Math.max(1, g - 1);
        int k = 0;
        for (int a = 0; a < g && k < V; a++) {
            for (int b = 0; b < g && k < V; b++) {
                centroids[k][0] = lo + a * stepv;
                centroids[k][1] = lo + b * stepv;
                k++;
            }
        }
        // если сетка не заполнила словарь целиком — остальные коды ставим в ноль
        while (k < V) {
            centroids[k][0] = 0;
            centroids[k][1] = 0;
            k++;
        }
        fitted = true;
    }

    private void kmeans(List<double[]> pts) {
        int np = pts.size();
        Random rng = new Random(20261101L);

        // k-means++ : первый центр случайный, каждый следующий — с вероятностью,
        // пропорциональной квадрату расстояния до ближайшего выбранного центра.
        centroids[0][0] = pts.get(rng.nextInt(np))[0];
        centroids[0][1] = pts.get(rng.nextInt(np))[1];
        double[] d2 = new double[np];
        for (int v = 1; v < V; v++) {
            double sum = 0;
            for (int i = 0; i < np; i++) {
                double best = Double.MAX_VALUE;
                for (int c = 0; c < v; c++) {
                    double dx = pts.get(i)[0] - centroids[c][0];
                    double dy = pts.get(i)[1] - centroids[c][1];
                    best = Math.min(best, dx * dx + dy * dy);
                }
                d2[i] = best;
                sum += best;
            }
            if (sum <= 0) {
                centroids[v][0] = pts.get(rng.nextInt(np))[0];
                centroids[v][1] = pts.get(rng.nextInt(np))[1];
                continue;
            }
            double r = rng.nextDouble() * sum;
            int pick = 0;
            double acc = 0;
            for (int i = 0; i < np; i++) {
                acc += d2[i];
                if (acc >= r) {
                    pick = i;
                    break;
                }
            }
            centroids[v][0] = pts.get(pick)[0];
            centroids[v][1] = pts.get(pick)[1];
        }

        // Lloyd
        int[] assign = new int[np];
        double[][] sum = new double[V][2];
        int[] count = new int[V];
        for (int it = 0; it < KMEANS_ITERS; it++) {
            for (double[] s : sum) {
                s[0] = 0;
                s[1] = 0;
            }
            java.util.Arrays.fill(count, 0);
            for (int i = 0; i < np; i++) {
                double[] p = pts.get(i);
                int best = 0;
                double bestD = Double.MAX_VALUE;
                for (int v = 0; v < V; v++) {
                    double dx = p[0] - centroids[v][0];
                    double dy = p[1] - centroids[v][1];
                    double d = dx * dx + dy * dy;
                    if (d < bestD) {
                        bestD = d;
                        best = v;
                    }
                }
                assign[i] = best;
                sum[best][0] += p[0];
                sum[best][1] += p[1];
                count[best]++;
            }
            for (int v = 0; v < V; v++) {
                if (count[v] == 0) {
                    // пустой кластер забирает самую дальнюю точку — без мёртвых кодов
                    int far = 0;
                    double farD = -1;
                    for (int i = 0; i < np; i++) {
                        double dx = pts.get(i)[0] - centroids[assign[i]][0];
                        double dy = pts.get(i)[1] - centroids[assign[i]][1];
                        double d = dx * dx + dy * dy;
                        if (d > farD) {
                            farD = d;
                            far = i;
                        }
                    }
                    centroids[v][0] = pts.get(far)[0];
                    centroids[v][1] = pts.get(far)[1];
                } else {
                    centroids[v][0] = sum[v][0] / count[v];
                    centroids[v][1] = sum[v][1] / count[v];
                }
            }
        }
        fitted = true;
    }

    void save(DataOutputStream out) throws IOException {
        out.writeBoolean(fitted);
        for (double[] c : centroids) {
            out.writeDouble(c[0]);
            out.writeDouble(c[1]);
        }
    }

    void load(DataInputStream in) throws IOException {
        fitted = in.readBoolean();
        for (double[] c : centroids) {
            c[0] = in.readDouble();
            c[1] = in.readDouble();
        }
    }

    void copyFrom(TickTokenizer other) {
        for (int v = 0; v < V; v++) {
            centroids[v][0] = other.centroids[v][0];
            centroids[v][1] = other.centroids[v][1];
        }
        fitted = other.fitted;
    }

    private static double clamp(double v) {
        return Math.max(-4.0, Math.min(4.0, v));
    }

    private static double safe(double v) {
        return Math.abs(v) < 1e-6 ? 1.0 : v;
    }
}
