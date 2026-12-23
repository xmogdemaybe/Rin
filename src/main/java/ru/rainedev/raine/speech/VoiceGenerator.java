package ru.rainedev.raine.speech;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.OptionalLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;

/**
 * Записывает голосовое сообщение: синтезирует речь и упаковывает её в тот
 * формат, который Telegram принимает как голосовое, а не как файл.
 */
public final class VoiceGenerator {

    private static final Logger log = LoggerFactory.getLogger(VoiceGenerator.class);

    static final int MAX_TEXT_LENGTH = 1_000;
    static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    private static final int DEFAULT_OPUS_RATE = 24_000;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();

    private final Config.Voice config;
    private final Path directory;
    private final int maxResponseBytes;

    public VoiceGenerator(Config.Voice config, Path directory) {
        this(config, directory, MAX_RESPONSE_BYTES);
    }

    VoiceGenerator(Config.Voice config, Path directory, int maxResponseBytes) {
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes должен быть положительным: " + maxResponseBytes);
        }
        this.config = config;
        this.directory = directory;
        this.maxResponseBytes = maxResponseBytes;
    }

    public static boolean isLoopbackUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return false;
        }
        URI uri;
        try {
            uri = URI.create(baseUrl.trim());
        } catch (IllegalArgumentException e) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            return false;
        }
        String host = uri.getHost();
        if (host == null) {
            return false;
        }
        return switch (host.toLowerCase(Locale.ROOT)) {
            case "localhost", "127.0.0.1", "::1", "[::1]" -> true;
            default -> false;
        };
    }

    public boolean isAvailable() {
        return config.enabled()
                && config.baseUrl() != null
                && !config.baseUrl().isBlank()
                && (hasApiKey() || isLoopbackUrl(config.baseUrl()));
    }

    private boolean hasApiKey() {
        return config.apiKey() != null && !config.apiKey().isBlank();
    }

    /** Готовое голосовое: файл и длительность, которую надо показать в Telegram. */
    public record Voice(Path file, int seconds) {}

    public Voice speak(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Текст для синтеза речи пуст");
        }
        if (text.length() > MAX_TEXT_LENGTH) {
            throw new IllegalArgumentException(
                    "Текст для синтеза речи слишком длинный (%d > %d)".formatted(text.length(), MAX_TEXT_LENGTH));
        }

        byte[] body = synthesize(text);
        short[] samples;
        int sourceRate;
        if (Wav.isWav(body)) {
            try {
                Wav.Decoded decoded = Wav.parse(body);
                samples = decoded.samples();
                sourceRate = decoded.sampleRate();
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("Синтез вернул некорректный WAV: " + e.getMessage(), e);
            }
        } else {
            if (body.length < 2) {
                throw new IllegalStateException("Синтез вернул пустой звук");
            }
            samples = Pcm.fromBytes(body, ByteOrder.LITTLE_ENDIAN);
            sourceRate = config.sampleRate();
        }

        samples = Pcm.trimTrailingSilence(samples, sourceRate);
        int targetRate = sourceRate;
        if (!isOpusRate(sourceRate)) {
            targetRate = isOpusRate(config.sampleRate()) ? config.sampleRate() : DEFAULT_OPUS_RATE;
            samples = Pcm.resample(samples, sourceRate, targetRate);
        }

        byte[] ogg = OggOpus.encode(samples, targetRate, config.bitrate());

        try {
            Files.createDirectories(directory);
            Path file = directory.resolve(System.currentTimeMillis() + ".ogg");
            Files.write(file, ogg);
            int seconds = Math.max(1, samples.length / targetRate);
            log.info("Записано голосовое на {} с: {}", seconds, file.getFileName());
            return new Voice(file, seconds);
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось сохранить голосовое", e);
        }
    }

    private byte[] synthesize(String text) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", config.model());
        body.put("voice", config.voice());
        body.put("input", text);
        body.put("response_format", "pcm");
        // язык называется явно: иначе синтез угадывает его по тексту и на
        // коротких репликах вроде «ага» может заговорить по-английски
        if (config.language() != null && !config.language().isBlank()) {
            body.put("language", config.language());
        }
        body.put("speed", config.speed());

        try {
            String url = config.baseUrl().endsWith("/") ? config.baseUrl() : config.baseUrl() + "/";
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(URI.create(url + "audio/speech"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMinutes(2))
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
            if (hasApiKey()) {
                requestBuilder.header("Authorization", "Bearer " + config.apiKey());
            }

            HttpResponse<InputStream> response = http.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                if (response.statusCode() / 100 != 2) {
                    throw new IllegalStateException("Синтез речи отказал (%d)".formatted(response.statusCode()));
                }
                OptionalLong contentLength = response.headers().firstValueAsLong("Content-Length");
                if (contentLength.isPresent() && contentLength.getAsLong() > maxResponseBytes) {
                    throw new IllegalStateException("Ответ синтеза речи слишком большой");
                }
                byte[] audio = readBounded(in, maxResponseBytes);
                if (audio.length < 2) {
                    throw new IllegalStateException("Синтез вернул пустой звук");
                }
                return audio;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Синтез прерван", e);
        } catch (IOException e) {
            throw new IllegalStateException("Синтез недоступен: " + e.getMessage(), e);
        }
    }

    private static byte[] readBounded(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > limit) {
                throw new IllegalStateException("Ответ синтеза речи слишком большой");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static boolean isOpusRate(int rate) {
        return rate == 8_000 || rate == 12_000 || rate == 16_000 || rate == 24_000 || rate == 48_000;
    }
}
