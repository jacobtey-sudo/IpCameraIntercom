package uk.co.speedfox.intercomtest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class G711Test {

    @Test
    public void ulawSilence() {
        assertEquals((byte) 0xFF, G711.encodeU((short) 0));
        assertEquals(0, G711.decodeU((byte) 0xFF));
    }

    @Test
    public void alawSilence() {
        assertEquals((byte) 0xD5, G711.encodeA((short) 0));
        assertEquals(8, G711.decodeA((byte) 0xD5));
    }

    @Test
    public void alawExtremes() {
        assertEquals(32256, G711.decodeA((byte) 0xAA));
        assertEquals(-32256, G711.decodeA((byte) 0x2A));
        assertEquals((byte) 0xAA, G711.encodeA((short) 32767));
        assertEquals((byte) 0x2A, G711.encodeA((short) -32768));
    }

    @Test
    public void ulawRoundTrip() {
        int[] samples = {-32768, -20000, -10000, -3000, -1000, -100, 0, 100, 1000, 3000, 10000, 20000, 32767};
        for (int sample : samples) {
            short decoded = G711.decodeU(G711.encodeU((short) sample));
            int tolerance = Math.max(64, Math.abs(sample) / 8);
            assertTrue("sample=" + sample + " decoded=" + decoded,
                    Math.abs(decoded - sample) <= tolerance);
        }
    }

    @Test
    public void alawRoundTrip() {
        int[] samples = {-32000, -20000, -10000, -3000, -1000, -100, 0, 100, 1000, 3000, 10000, 20000, 32000};
        for (int sample : samples) {
            short decoded = G711.decodeA(G711.encodeA((short) sample));
            int tolerance = Math.max(64, Math.abs(sample) / 8);
            assertTrue("sample=" + sample + " decoded=" + decoded,
                    Math.abs(decoded - sample) <= tolerance);
        }
    }

    @Test
    public void encodeArrayUsesLittleEndianPcm() {
        byte[] pcm = new byte[]{(byte) 0xE8, 0x03}; // 1000
        byte[] out = new byte[1];
        int length = G711.encode(AudioCodec.G711U, pcm, pcm.length, out);
        assertEquals(1, length);
        assertEquals(G711.encodeU((short) 1000), out[0]);
    }

    @Test
    public void decodeArray() {
        byte[] encoded = new byte[]{(byte) 0xFF, (byte) 0xFF};
        short[] out = new short[2];
        int samples = G711.decode(AudioCodec.G711U, encoded, encoded.length, out);
        assertEquals(2, samples);
        assertEquals(0, out[0]);
        assertEquals(0, out[1]);
    }

    @Test
    public void pcmPassthrough() {
        byte[] pcm = new byte[]{1, 2, 3, 4};
        byte[] out = new byte[4];
        int length = G711.encode(AudioCodec.PCM16, pcm, pcm.length, out);
        assertEquals(4, length);
        assertEquals(1, out[0]);
        assertEquals(4, out[3]);
    }
}
