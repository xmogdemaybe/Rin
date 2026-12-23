package ru.rainedev.raine.speech;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class WavTest {

    private static byte[] chunk(String id, byte[] payload) {
        int pad = payload.length & 1;
        ByteBuffer buf = ByteBuffer.allocate(8 + payload.length + pad).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(id.getBytes(StandardCharsets.US_ASCII));
        buf.putInt(payload.length);
        buf.put(payload);
        if (pad == 1) {
            buf.put((byte) 0);
        }
        return buf.array();
    }

    private static byte[] wavOf(byte[]... chunks) {
        int total = 4;
        for (byte[] c : chunks) {
            total += c.length;
        }
        ByteBuffer buf = ByteBuffer.allocate(8 + total).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(total);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        for (byte[] c : chunks) {
            buf.put(c);
        }
        return buf.array();
    }

    private static byte[] fmtChunk(int audioFormat, int channels, int sampleRate, int bitsPerSample) {
        ByteBuffer buf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) audioFormat);
        buf.putShort((short) channels);
        buf.putInt(sampleRate);
        int byteRate = sampleRate * channels * (bitsPerSample / 8);
        buf.putInt(byteRate);
        buf.putShort((short) (channels * (bitsPerSample / 8)));
        buf.putShort((short) bitsPerSample);
        return chunk("fmt ", buf.array());
    }

    private static byte[] pcmBytes(short... samples) {
        ByteBuffer buf = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : samples) {
            buf.putShort(s);
        }
        return buf.array();
    }

    @Test
    void roundtripPreservesSamplesAndRate() {
        short[] samples = {0, 1200, -1200, 32767, -32768};
        byte[] wav = Wav.of(samples, 24_000);

        assertTrue(Wav.isWav(wav));
        Wav.Decoded decoded = Wav.parse(wav);
        assertEquals(24_000, decoded.sampleRate());
        assertArrayEquals(samples, decoded.samples());
    }

    @Test
    void skipsUnknownChunksWithOddLengthAlignment() {
        short[] samples = {100, -200, 300, -400};
        byte[] wav = wavOf(
                chunk("JUNK", new byte[] {1, 2, 3}), // нечётная длина: проверка выравнивания по 2 байта
                fmtChunk(1, 1, 16_000, 16),
                chunk("LIST", new byte[] {'I', 'N', 'F', 'O', 42}),
                chunk("data", pcmBytes(samples)));

        Wav.Decoded decoded = Wav.parse(wav);
        assertEquals(16_000, decoded.sampleRate());
        assertArrayEquals(samples, decoded.samples());
    }

    @Test
    void stereoWavIsDownmixedToMono() {
        short[] interleaved = {100, 300, -50, -150, 1000, -1000};
        byte[] wav = wavOf(
                fmtChunk(1, 2, 22_050, 16),
                chunk("data", pcmBytes(interleaved)));

        Wav.Decoded decoded = Wav.parse(wav);
        assertEquals(22_050, decoded.sampleRate());
        assertArrayEquals(new short[] {200, -100, 0}, decoded.samples());
    }

    @Test
    void isWavChecksMagicAndLength() {
        assertFalse(Wav.isWav(null));
        assertFalse(Wav.isWav(new byte[11]));
        assertFalse(Wav.isWav("NOT_A_WAV_FILE".getBytes(StandardCharsets.US_ASCII)));
        assertTrue(Wav.isWav(wavOf(fmtChunk(1, 1, 24_000, 16), chunk("data", pcmBytes((short) 1)))));
    }

    @Test
    void rejectsMalformedAndUnsupportedWav() {
        assertThrows(IllegalArgumentException.class, () -> Wav.parse(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> Wav.parse("RIFF1234WAVE".getBytes(StandardCharsets.US_ASCII)));

        // формат не PCM (3 = IEEE float)
        byte[] floatWav = wavOf(fmtChunk(3, 1, 24_000, 16), chunk("data", pcmBytes((short) 1)));
        assertThrows(IllegalArgumentException.class, () -> Wav.parse(floatWav));

        // неподдерживаемые частоты
        byte[] zeroRate = wavOf(fmtChunk(1, 1, 0, 16), chunk("data", pcmBytes((short) 1)));
        assertThrows(IllegalArgumentException.class, () -> Wav.parse(zeroRate));

        byte[] hugeRate = wavOf(fmtChunk(1, 1, 500_000, 16), chunk("data", pcmBytes((short) 1)));
        assertThrows(IllegalArgumentException.class, () -> Wav.parse(hugeRate));

        // не 16 бит
        byte[] bits24 = wavOf(fmtChunk(1, 1, 24_000, 24), chunk("data", new byte[6]));
        assertThrows(IllegalArgumentException.class, () -> Wav.parse(bits24));

        // data до fmt
        byte[] dataFirst = wavOf(chunk("data", pcmBytes((short) 1)), fmtChunk(1, 1, 24_000, 16));
        assertThrows(IllegalArgumentException.class, () -> Wav.parse(dataFirst));

        // завышенный размер чанка data
        ByteBuffer badSize = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        badSize.put(Wav.of(new short[] {1, 2}, 24_000), 0, 44);
        badSize.putInt(40, 0xFFFF_FFF0); // беззнаковое переполнение не должно пройти проверку границ
        assertThrows(IllegalArgumentException.class, () -> Wav.parse(badSize.array()));
    }
}
