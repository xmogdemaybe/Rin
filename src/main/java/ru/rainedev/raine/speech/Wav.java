package ru.rainedev.raine.speech;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Укладывает сырой звук в WAV и безопасно разбирает входящий WAV.
 * <p>
 * Никакого сжатия здесь нет: отсчёты лежат как есть, а шапка говорит, сколько
 * их и с какой частоты. Платой — размер: минута речи втрое тяжелее той же
 * минуты в Opus, поэтому длину записи считают до отправки.
 * <p>
 * Выбор не прихоть: разговорные эндпоинты принимают в запросе только wav и mp3,
 * а голосовые Telegram приходит как OGG/Opus. Из wav в mp3 без своего кодека не
 * свернуть, зато wav понимают все.
 */
public final class Wav {

    private static final byte[] RIFF = "RIFF".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] WAVE = "WAVE".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] FORMAT = "fmt ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] DATA = "data".getBytes(StandardCharsets.US_ASCII);

    /** Сколько байт занимает сама шапка. */
    private static final int HEADER = 44;

    private static final int MIN_SAMPLE_RATE = 8_000;
    private static final int MAX_SAMPLE_RATE = 96_000;

    private Wav() {}

    /** Разобранный WAV: моно-отсчёты 16 бит и исходная частота дискретизации. */
    public record Decoded(short[] samples, int sampleRate) {}

    /** Проверяет, что массив начинается с заголовка RIFF/WAVE. */
    public static boolean isWav(byte[] bytes) {
        return bytes != null
                && bytes.length >= 12
                && matches(bytes, 0, RIFF)
                && matches(bytes, 8, WAVE);
    }

    /** Безопасно разбирает несжатый 16-битный PCM WAV (моно или стерео) в моно-отсчёты. */
    public static Decoded parse(byte[] bytes) {
        if (!isWav(bytes)) {
            throw new IllegalArgumentException("Файл не является корректным WAV (ожидается RIFF/WAVE)");
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        boolean hasFmt = false;
        int channels = 0;
        int sampleRate = 0;
        long offset = 12L;

        while (offset + 8L <= bytes.length) {
            int headerOffset = (int) offset;
            long size = Integer.toUnsignedLong(buffer.getInt(headerOffset + 4));
            long dataStart = offset + 8L;
            long dataEnd = dataStart + size;
            if (dataEnd > bytes.length) {
                throw new IllegalArgumentException("Повреждённый WAV: чанк выходит за пределы буфера");
            }

            if (matches(bytes, headerOffset, FORMAT)) {
                if (size < 16L) {
                    throw new IllegalArgumentException("Повреждённый WAV: чанк fmt слишком короткий (" + size + ")");
                }
                int fmtOffset = (int) dataStart;
                int audioFormat = Short.toUnsignedInt(buffer.getShort(fmtOffset));
                if (audioFormat != 1) {
                    throw new IllegalArgumentException("Неподдерживаемый формат WAV: ожидается PCM (1), получено " + audioFormat);
                }
                channels = Short.toUnsignedInt(buffer.getShort(fmtOffset + 2));
                if (channels < 1 || channels > 2) {
                    throw new IllegalArgumentException("Неподдерживаемое число каналов WAV: " + channels);
                }
                long rate = Integer.toUnsignedLong(buffer.getInt(fmtOffset + 4));
                if (rate < MIN_SAMPLE_RATE || rate > MAX_SAMPLE_RATE) {
                    throw new IllegalArgumentException("Неподдерживаемая частота дискретизации WAV: " + rate);
                }
                int bitsPerSample = Short.toUnsignedInt(buffer.getShort(fmtOffset + 14));
                if (bitsPerSample != 16) {
                    throw new IllegalArgumentException("Неподдерживаемая разрядность WAV: ожидается 16 бит, получено " + bitsPerSample);
                }
                sampleRate = (int) rate;
                hasFmt = true;
            } else if (matches(bytes, headerOffset, DATA)) {
                if (!hasFmt) {
                    throw new IllegalArgumentException("Повреждённый WAV: чанк data встретился раньше fmt");
                }
                long frameBytes = 2L * channels;
                if (size < frameBytes || size % frameBytes != 0) {
                    throw new IllegalArgumentException("Повреждённый WAV: некорректный размер чанка data (" + size + ")");
                }
                byte[] pcm = Arrays.copyOfRange(bytes, (int) dataStart, (int) dataEnd);
                short[] samples = Pcm.fromBytes(pcm, ByteOrder.LITTLE_ENDIAN);
                if (channels == 2) {
                    samples = Pcm.mono(samples, 2);
                }
                return new Decoded(samples, sampleRate);
            }

            // Нечётные чанки в RIFF дополняются нулевым байтом для выравнивания по 2 байта
            offset = dataEnd + (size & 1L);
        }

        throw new IllegalArgumentException("Повреждённый WAV: отсутствуют обязательные чанки fmt или data");
    }

    private static boolean matches(byte[] bytes, int offset, byte[] magic) {
        for (int i = 0; i < magic.length; i++) {
            if (bytes[offset + i] != magic[i]) {
                return false;
            }
        }
        return true;
    }

    /** @param samples отсчёты 16 бит, один канал */
    public static byte[] of(short[] samples, int rate) {
        int body = samples.length * 2;
        ByteBuffer buffer = ByteBuffer.allocate(HEADER + body).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put(RIFF);
        buffer.putInt(HEADER - 8 + body);
        buffer.put(WAVE);
        buffer.put(FORMAT);
        buffer.putInt(16);              // столько весит описание формата
        buffer.putShort((short) 1);     // 1 — звук без сжатия
        buffer.putShort((short) 1);     // канал один: на речи второго не на чем экономить
        buffer.putInt(rate);
        buffer.putInt(rate * 2);        // байт в секунду
        buffer.putShort((short) 2);     // шаг между одноимёнными отсчётами соседних кадров
        buffer.putShort((short) 16);    // бит в отсчёте
        buffer.put(DATA);
        buffer.putInt(body);
        for (short sample : samples) {
            buffer.putShort(sample);
        }
        return buffer.array();
    }
}
