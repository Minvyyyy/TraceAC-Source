package ru.mevir.nyashac.ml;

import ru.mevir.nyashac.data.CheckType;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Common interface for neural network models (Mini, Pro).
 * Unified 20-dimensional feature vector evaluation.
 */
public interface BaseNeuralModel {

    int INPUT_SIZE = 20;

    @FunctionalInterface
    interface TrainingCallback {
        void onProgress(int epoch, int totalEpochs, double loss, double accuracy);
    }

    String getName();

    int getParameterCount();

    double predict(double[] rawFeatures);

    /** Длина временного окна (0 — модель не использует последовательности). */
    default int getSeqLength() {
        return 0;
    }

    /** Предсказание по сырым тикам + агрегатам. По умолчанию последовательность игнорируется. */
    default double predictSequence(double[][] seq, double[] features) {
        return predict(features);
    }

    default TrainResult trainSequences(double[][][] seqs, double[][] features, int[] labels,
                                       int epochs, double lr, double weightDecay,
                                       TrainingCallback callback, BooleanSupplier shouldStop) {
        return train(features, labels, epochs, lr, weightDecay, callback, shouldStop);
    }

    default double predict(double[] rawFeatures, CheckType type) {
        return predict(rawFeatures);
    }

    default TrainResult train(double[][] features, int[] labels, int epochs, double lr) {
        return train(features, labels, epochs, lr, 0.0005, null, null);
    }

    default TrainResult train(double[][] features, int[] labels, int epochs, double lr, double weightDecay) {
        return train(features, labels, epochs, lr, weightDecay, null, null);
    }

    default TrainResult train(double[][] features, int[] labels, int epochs, double lr, double weightDecay, TrainingCallback callback) {
        return train(features, labels, epochs, lr, weightDecay, callback, null);
    }

    TrainResult train(double[][] features, int[] labels, int epochs, double lr, double weightDecay, TrainingCallback callback, BooleanSupplier shouldStop);

    void save(File file) throws IOException;

    boolean isTrained();

    default boolean isCategoryTrained(CheckType type) {
        return isTrained();
    }

    double getLastLoss();

    double getLastAcc();

    record TrainResult(double finalLoss, double finalAccuracy, List<String> log) {}
}
