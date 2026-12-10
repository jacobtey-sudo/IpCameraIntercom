package uk.co.speedfox.intercomtest;

/**
 * G.711 μ-law/A-law. Панели Hikvision обычно отдают G.711 μ-law (8 кГц, моно),
 * но в настройках камеры можно включить PCM 16 бит.
 */
public final class G711 {

    private G711() {
    }

    public static byte encodeU(short sample) {
        int pcm = sample;
        int sign = (pcm >> 8) & 0x80;
        if (sign != 0) {
            pcm = -pcm;
        }
        if (pcm > 32635) {
            pcm = 32635;
        }
        pcm += 0x84;

        int exponent = 7;
        for (int expMask = 0x4000; (pcm & expMask) == 0 && exponent > 0; exponent--, expMask >>= 1) {
            // ищем старший значащий бит
        }
        int mantissa = (pcm >> (exponent + 3)) & 0x0F;
        return (byte) (~(sign | (exponent << 4) | mantissa) & 0xFF);
    }

    public static short decodeU(byte encoded) {
        int u = (~encoded) & 0xFF;
        int sign = u & 0x80;
        int exponent = (u >> 4) & 0x07;
        int mantissa = u & 0x0F;
        int pcm = ((mantissa << 3) + 0x84) << exponent;
        pcm -= 0x84;
        return (short) (sign != 0 ? -pcm : pcm);
    }

    public static byte encodeA(short sample) {
        int pcm = sample;
        int sign = pcm >= 0 ? 0x80 : 0x00;
        if (pcm < 0) {
            pcm = -pcm - 1;
        }
        if (pcm > 32767) {
            pcm = 32767;
        }

        int exponent;
        if (pcm < 256) {
            exponent = 0;
        } else {
            exponent = 7;
            for (int mask = 0x4000; (pcm & mask) == 0 && exponent > 0; mask >>= 1) {
                exponent--;
            }
        }
        int mantissa = exponent == 0
                ? (pcm >> 4) & 0x0F
                : (pcm >> (exponent + 3)) & 0x0F;
        return (byte) ((sign | (exponent << 4) | mantissa) ^ 0x55);
    }

    public static short decodeA(byte encoded) {
        int a = (encoded & 0xFF) ^ 0x55;
        int sign = a & 0x80;
        int exponent = (a >> 4) & 0x07;
        int mantissa = a & 0x0F;
        int pcm;
        if (exponent == 0) {
            pcm = (mantissa << 4) + 8;
        } else {
            pcm = ((mantissa << 4) + 0x108) << (exponent - 1);
        }
        return (short) (sign != 0 ? pcm : -pcm);
    }

    public static byte silence(AudioCodec codec) {
        if (codec == AudioCodec.G711A) {
            return (byte) 0xD5;
        }
        if (codec == AudioCodec.PCM16) {
            return 0;
        }
        return (byte) 0xFF;
    }

    public static int encodedSize(AudioCodec codec, int samples) {
        return codec == AudioCodec.PCM16 ? samples * 2 : samples;
    }

    /**
     * Кодирует PCM16 (little-endian) в выбранный кодек.
     *
     * @return количество байт в out
     */
    public static int encode(AudioCodec codec, byte[] pcm, int pcmBytes, byte[] out) {
        if (codec == AudioCodec.PCM16) {
            System.arraycopy(pcm, 0, out, 0, pcmBytes);
            return pcmBytes;
        }
        int samples = pcmBytes / 2;
        for (int i = 0; i < samples; i++) {
            short sample = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
            out[i] = codec == AudioCodec.G711A ? encodeA(sample) : encodeU(sample);
        }
        return samples;
    }

    /**
     * Декодирует G.711 в PCM16.
     */
    public static int decode(AudioCodec codec, byte[] encoded, int length, short[] out) {
        for (int i = 0; i < length; i++) {
            out[i] = codec == AudioCodec.G711A ? decodeA(encoded[i]) : decodeU(encoded[i]);
        }
        return length;
    }
}
