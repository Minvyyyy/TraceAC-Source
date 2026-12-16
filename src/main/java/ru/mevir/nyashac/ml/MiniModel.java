package ru.mevir.nyashac.ml;

import java.io.File;
import java.io.IOException;

/**
 * Mini — самая компактная гибридная модель (токены + свёртка + гистограмма + агрегаты).
 *
 *   словарь: 64 символа (k-means по нормированным дельтам)
 *   ветка A: 80 тиков x 6 каналов (движение + геометрия боя) -> conv 6->C1
 *            (k5,s2) -> conv C1->C2 (k5,s2) -> mean+max => 2*C2
 *   ветка H: 64 счётчика символов -> dense HT
 *   ветка G: 64 хеш-бина пар символов -> dense HB
 *   ветка B: 20 агрегатов -> dense FH
 *   объединение: 2*C2 + HT + HB + FH -> dense DH -> 1
 *
 * Ширины больше не фиксированы: {@link ArchitecturePlanner} подбирает их под
 * объём датасета. Базовый профиль {@link ModelShape#MINI} (12/24/12/10/16/16)
 * даёт 5011 параметров — столько модель получает на маленьком наборе или при
 * выключенном автоподборе.
 */
public class MiniModel extends HybridNeuralModel {

    private static final int MAGIC = 0x4D494E48; // "MINH"

    public MiniModel() {
        this(ModelShape.MINI);
    }

    public MiniModel(ModelShape shape) {
        super("Mini", MAGIC, shape);
    }

    @Override
    protected boolean isAcceptedKind(int fileKind) {
        return fileKind == MAGIC || fileKind == 0x4D615348 || fileKind == 0x50524F48;
    }

    public static MiniModel load(File file) throws IOException {
        MiniModel m = new MiniModel(peekShape(file, MAGIC));
        m.readFrom(file);
        return m;
    }
}
