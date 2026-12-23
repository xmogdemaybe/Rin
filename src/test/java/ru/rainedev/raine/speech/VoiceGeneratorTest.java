package ru.rainedev.raine.speech;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;

class VoiceGeneratorTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private static Config.Voice voiceConfig(boolean enabled, String baseUrl, String apiKey, int sampleRate, Path dir) {
        return new Config.Voice(enabled, baseUrl, apiKey, "test-tts", "voice", "ru", 1.0, sampleRate, 24_000, dir);
    }

    private static short[] tone(int rate, int hertz, double seconds) {
        short[] samples = new short[(int) (rate * seconds)];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short) (Math.sin(2 * Math.PI * hertz * i / rate) * 10_000);
        }
        return samples;
    }

    private static byte[] toLeBytes(short[] samples) {
        ByteBuffer buf = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : samples) {
            buf.putShort(s);
        }
        return buf.array();
    }

    private static byte[] stereoWav(int rate, int hertz, double seconds) {
        short[] mono = tone(rate, hertz, seconds);
        ByteBuffer data = ByteBuffer.allocate(mono.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : mono) {
            data.putShort(s);
            data.putShort(s);
        }
        byte[] dataBytes = data.array();
        ByteBuffer wav = ByteBuffer.allocate(44 + dataBytes.length).order(ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        wav.putInt(36 + dataBytes.length);
        wav.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        wav.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        wav.putInt(16);
        wav.putShort((short) 1);
        wav.putShort((short) 2);
        wav.putInt(rate);
        wav.putInt(rate * 4);
        wav.putShort((short) 4);
        wav.putShort((short) 16);
        wav.put("data".getBytes(StandardCharsets.US_ASCII));
        wav.putInt(dataBytes.length);
        wav.put(dataBytes);
        return wav.array();
    }

    private String startServer(int status, byte[] responseBody, AtomicReference<String> authHeader) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/audio/speech", exchange -> {
            if (authHeader != null) {
                authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            }
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(status, responseBody.length);
            exchange.getResponseBody().write(responseBody);
            exchange.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    @Test
    void availabilityAllowsLoopbackWithoutKey(@TempDir Path dir) {
        assertTrue(VoiceGenerator.isLoopbackUrl("http://127.0.0.1:8080/v1/"));
        assertTrue(VoiceGenerator.isLoopbackUrl("http://localhost:8000"));
        assertTrue(VoiceGenerator.isLoopbackUrl("https://[::1]:8443/"));
        assertFalse(VoiceGenerator.isLoopbackUrl("https://example.com/v1/"));
        assertFalse(VoiceGenerator.isLoopbackUrl("not a url"));
        assertFalse(VoiceGenerator.isLoopbackUrl("ftp://127.0.0.1:21/"));

        assertTrue(new VoiceGenerator(voiceConfig(true, "http://127.0.0.1:8080/", "", 24_000, dir), dir).isAvailable());
        assertFalse(new VoiceGenerator(voiceConfig(true, "https://example.com/v1/", "", 24_000, dir), dir).isAvailable());
        assertFalse(new VoiceGenerator(voiceConfig(false, "http://127.0.0.1:8080/", "", 24_000, dir), dir).isAvailable());
        assertFalse(new VoiceGenerator(voiceConfig(true, "   ", "key", 24_000, dir), dir).isAvailable());
    }

    @Test
    void authorizationHeaderSentOnlyWhenKeyPresent(@TempDir Path dir) throws IOException {
        byte[] pcm = toLeBytes(tone(24_000, 440, 0.5));
        AtomicReference<String> auth = new AtomicReference<>("unset");
        String url = startServer(200, pcm, auth);

        new VoiceGenerator(voiceConfig(true, url, "", 24_000, dir), dir).speak("привет");
        assertNull(auth.get(), "без ключа заголовок Authorization не отправляется");

        new VoiceGenerator(voiceConfig(true, url, "secret-token", 24_000, dir), dir).speak("привет");
        assertEquals("Bearer secret-token", auth.get());
    }

    @Test
    void decodesPcmWavNonOpusRateAndStereoWav(@TempDir Path dir) throws IOException {
        byte[] rawPcm = toLeBytes(tone(24_000, 440, 1.2));
        String url = startServer(200, rawPcm, null);
        VoiceGenerator.Voice v1 = new VoiceGenerator(voiceConfig(true, url, "", 24_000, dir), dir).speak("тест");
        Optional<Sound> r1 = OggOpusReader.decode(Files.readAllBytes(v1.file()), 10);
        assertTrue(r1.isPresent());
        assertEquals(1, v1.seconds());
        server.stop(0);

        byte[] wav24 = Wav.of(tone(24_000, 440, 1.2), 24_000);
        url = startServer(200, wav24, null);
        VoiceGenerator.Voice v2 = new VoiceGenerator(voiceConfig(true, url, "", 24_000, dir), dir).speak("тест");
        Optional<Sound> r2 = OggOpusReader.decode(Files.readAllBytes(v2.file()), 10);
        assertTrue(r2.isPresent());
        assertEquals(1, v2.seconds());
        server.stop(0);

        // 22050 Гц не входит в допустимые частоты Opus — должен пройти ресемплинг
        byte[] wav22 = stereoWav(22_050, 440, 1.5);
        url = startServer(200, wav22, null);
        VoiceGenerator.Voice v3 = new VoiceGenerator(voiceConfig(true, url, "", 24_000, dir), dir).speak("тест");
        Optional<Sound> r3 = OggOpusReader.decode(Files.readAllBytes(v3.file()), 10);
        assertTrue(r3.isPresent());
        assertEquals(1, v3.seconds());
    }

    @Test
    void rejectsOversizedResponse(@TempDir Path dir) throws IOException {
        byte[] oversized = new byte[256];
        String url = startServer(200, oversized, null);
        VoiceGenerator gen = new VoiceGenerator(voiceConfig(true, url, "", 24_000, dir), dir, 128);

        IllegalStateException err = assertThrows(IllegalStateException.class, () -> gen.speak("привет"));
        assertTrue(err.getMessage().contains("слишком большой"), err.getMessage());
    }

    @Test
    void rejectsHttpErrorCorruptWavAndBadText(@TempDir Path dir) throws IOException {
        String url = startServer(500, "err".getBytes(StandardCharsets.UTF_8), null);
        VoiceGenerator gen = new VoiceGenerator(voiceConfig(true, url, "", 24_000, dir), dir);

        assertThrows(IllegalArgumentException.class, () -> gen.speak("   "));
        assertThrows(IllegalArgumentException.class, () -> gen.speak("а".repeat(VoiceGenerator.MAX_TEXT_LENGTH + 1)));
        assertThrows(IllegalStateException.class, () -> gen.speak("привет"));
        server.stop(0);

        byte[] corruptWav = "RIFF1234WAVEfmt ".getBytes(StandardCharsets.US_ASCII);
        url = startServer(200, corruptWav, null);
        VoiceGenerator genCorrupt = new VoiceGenerator(voiceConfig(true, url, "", 24_000, dir), dir);
        assertThrows(IllegalStateException.class, () -> genCorrupt.speak("привет"));
    }
}
