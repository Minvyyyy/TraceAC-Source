package ru.mevir.nyashac.data;

import ru.mevir.nyashac.NyashAC;
import ru.mevir.nyashac.ml.HybridNeuralModel;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class DataManager {

    private final Path dataDir;
    private final Path seqDir;
    private final NyashAC plugin;

    public DataManager(NyashAC plugin) {
        this.plugin = plugin;
        this.dataDir = plugin.getDataFolder().toPath().resolve("data");
        this.seqDir = dataDir.resolve("seq");
        try {
            Files.createDirectories(dataDir);
            Files.createDirectories(seqDir);
        } catch (IOException e) {
            plugin.getLogger().severe("Failed to create data directory: " + e.getMessage());
        }
    }

    /** Агрегаты окна + кинематика прицела в один вектор модели. */
    public static double[] augment(double[] base, double[][] seq) {
        double[] out = new double[HybridNeuralModel.FEATURE_COUNT];
        for (int i = 0; i < HybridNeuralModel.BASE_FEATURE_COUNT; i++) {
            out[i] = base != null && i < base.length ? base[i] : 0.0;
        }
        double[][] zeros = new double[HybridNeuralModel.SEQ_LEN][HybridNeuralModel.CHANNELS];
        double[] extra = ru.mevir.nyashac.ml.AimForensics.extract(seq != null ? seq : zeros);
        int n = Math.min(extra.length, HybridNeuralModel.FEATURE_COUNT - HybridNeuralModel.BASE_FEATURE_COUNT);
        System.arraycopy(extra, 0, out, HybridNeuralModel.BASE_FEATURE_COUNT, n);
        return out;
    }

    /** CSV + бинарные последовательности в одном zip-архиве для удалённого обучения. */
    public byte[] exportSessionZip(RecordingSession session) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
            zip.putNextEntry(new ZipEntry("session.csv"));
            zip.write(buildCsv(session).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();

            if (session.hasSequences()) {
                zip.putNextEntry(new ZipEntry("session_seq.bin"));
                zip.write(buildSequences(session));
                zip.closeEntry();
            }
        }
        return buffer.toByteArray();
    }

    /** Резервный вариант, если zip с последовательностями превысил 1 МБ. */
    public byte[] exportSessionCsv(RecordingSession session) throws IOException {
        return buildCsv(session).getBytes(StandardCharsets.UTF_8);
    }

    /** Отдельный .bin с последовательностями (формат session_seq.bin из zip). */
    public byte[] exportSessionBin(RecordingSession session) throws IOException {
        return buildSequences(session);
    }

    private String buildCsv(RecordingSession session) {
        StringBuilder sb = new StringBuilder();
        sb.append("LABEL:").append(session.isCheat() ? "CHEAT" : "LEGIT")
                .append(",TYPE:").append(session.getCheckType().name()).append('\n');
        for (double[] features : session.getSamples()) {
            for (int i = 0; i < features.length; i++) {
                if (i > 0) sb.append(',');
                sb.append(Double.toString(features[i]));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private byte[] buildSequences(RecordingSession session) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeInt(0x53455133); // SEQ3
            out.writeUTF(session.getCheckType().name());
            out.writeInt(session.getSequences().size());
            out.writeInt(HybridNeuralModel.SEQ_LEN);
            out.writeInt(HybridNeuralModel.CHANNELS);
            out.writeInt(HybridNeuralModel.FEATURE_COUNT);
            java.util.List<double[]> feats = session.getSamples();
            for (int idx = 0; idx < session.getSequences().size(); idx++) {
                double[][] seq = session.getSequences().get(idx);
                double[] feat = augment(idx < feats.size() ? feats.get(idx) : null, seq);
                for (int j = 0; j < HybridNeuralModel.FEATURE_COUNT; j++) {
                    out.writeDouble(feat[j]);
                }
                for (int t = 0; t < HybridNeuralModel.SEQ_LEN; t++) {
                    double[] tick = (seq != null && t < seq.length) ? seq[t] : null;
                    for (int c = 0; c < HybridNeuralModel.CHANNELS; c++) {
                        out.writeDouble(tick == null || c >= tick.length ? 0.0 : tick[c]);
                    }
                }
            }
        }
        return buffer.toByteArray();
    }

    /** Pro-файл: новый префикс pro_ или унаследованный от MaS префикс mas_. */
    public static boolean isProFile(String name) {
        String n = name.toLowerCase();
        return n.startsWith("pro_") || n.startsWith("mas_");
    }
}