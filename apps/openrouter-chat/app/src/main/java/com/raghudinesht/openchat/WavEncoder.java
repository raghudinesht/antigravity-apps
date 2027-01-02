package com.raghudinesht.openchat;

import java.io.ByteArrayOutputStream;

/**
 * Pure Java PCM16 -> WAV (RIFF/WAVE) encoder operating purely in memory.
 * Zero disk writes so voice audio stays private and transient.
 */
public final class WavEncoder {

    private WavEncoder() {}

    public static byte[] encodePcm16Mono(short[] samples, int sampleCount, int sampleRateHz) {
        int count = Math.max(0, Math.min(sampleCount, samples.length));
        int dataSize = count * 2;
        int channels = 1;
        int bitsPerSample = 16;
        int byteRate = sampleRateHz * channels * bitsPerSample / 8;
        int blockAlign = channels * bitsPerSample / 8;

        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + dataSize);
        // RIFF header
        writeAscii(out, "RIFF");
        writeIntLE(out, 36 + dataSize);
        writeAscii(out, "WAVE");

        // fmt subchunk
        writeAscii(out, "fmt ");
        writeIntLE(out, 16);            // Subchunk1Size (PCM)
        writeShortLE(out, (short) 1);   // AudioFormat (1 = PCM)
        writeShortLE(out, (short) channels);
        writeIntLE(out, sampleRateHz);
        writeIntLE(out, byteRate);
        writeShortLE(out, (short) blockAlign);
        writeShortLE(out, (short) bitsPerSample);

        // data subchunk
        writeAscii(out, "data");
        writeIntLE(out, dataSize);
        for (int i = 0; i < count; i++) {
            writeShortLE(out, samples[i]);
        }
        return out.toByteArray();
    }

    public static double computeRms(short[] buf, int count) {
        if (buf == null || count <= 0) return 0.0;
        double sum = 0.0;
        int n = Math.min(count, buf.length);
        for (int i = 0; i < n; i++) {
            double s = buf[i];
            sum += s * s;
        }
        return Math.sqrt(sum / n);
    }

    private static void writeAscii(ByteArrayOutputStream out, String s) {
        for (int i = 0; i < s.length(); i++) {
            out.write((byte) s.charAt(i));
        }
    }

    private static void writeIntLE(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 24) & 0xFF);
    }

    private static void writeShortLE(ByteArrayOutputStream out, short v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }
}
