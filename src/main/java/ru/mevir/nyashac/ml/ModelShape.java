package ru.mevir.nyashac.ml;

/**
 * Размеры гибридной модели: словарь и ширины всех ветвей.
 *
 * Раньше размеры были зашиты в конструкторы Mini и Pro, поэтому число
 * параметров всегда было одно и то же — 5011 у Mini и 8243 у Pro. На датасете
 * из 300 окон это переобучение (модель запоминает профили), на 150 000 окон —
 * недообучение (на такой объём ёмкости не хватает). Теперь размеры — это
 * данные: их подбирает {@link ArchitecturePlanner} под фактическое число окон,
 * а модель просто строится по ним.
 *
 * Формула {@link #parameterCount()} обязана совпадать с тем, что реально
 * выделяет {@link HybridNeuralModel}: свёртка 6->C1 (ядро 5) и C1->C2 (ядро 5),
 * V->HT на гистограмму, 64->HB на биграммы, FEATURE_COUNT->FH на агрегаты,
 * объединение (2*C2 + HT + HB + FH) -> DH -> 1.
 */
public final class ModelShape {

    /** Словарь токенизатора. Не масштабируется: символы в памяти прототипов должны оставаться валидными. */
    public static final int VOCAB_SIZE = 64;

    /** Базовая (прежняя фиксированная) конфигурация Mini: 5011 параметров. */
    public static final ModelShape MINI = new ModelShape(VOCAB_SIZE, 12, 24, 12, 10, 16, 16);
    /**
     * Базовая конфигурация Pro: те же 80 тиков x 6 каналов и 56 агрегатов, что у Mini,
     * но шире ветки и дополнительно attention/GRU в {@link ProModel}.
     */
    public static final ModelShape PRO = new ModelShape(VOCAB_SIZE, 16, 32, 16, 20, 24, 24);

    public final int vocab, c1, c2, ht, hb, fh, dh;

    public ModelShape(int vocab, int c1, int c2, int ht, int hb, int fh, int dh) {
        this.vocab = vocab;
        this.c1 = c1;
        this.c2 = c2;
        this.ht = ht;
        this.hb = hb;
        this.fh = fh;
        this.dh = dh;
    }

    /** Длина объединённого вектора перед классификатором. */
    public int pooled() {
        return c2 * 2 + ht + hb + fh;
    }

    /** Сколько обучаемых весов даёт такая конфигурация. */
    public long parameterCount() {
        int in = pooled();
        return (long) c1 * HybridNeuralModel.CHANNELS * HybridNeuralModel.K + c1
                + (long) c2 * c1 * HybridNeuralModel.K + c2
                + (long) vocab * ht + ht
                + (long) hb * HybridNeuralModel.HB_BINS + hb
                + (long) HybridNeuralModel.FEATURE_COUNT * fh + fh
                + (long) dh * in + dh + dh + 1;
    }

    @Override
    public String toString() {
        return String.format("V%d C%d→%d H%d G%d F%d D%d", vocab, c1, c2, ht, hb, fh, dh);
    }
}
