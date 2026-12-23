package ru.rainedev.raine.config;

import java.nio.file.Path;
import java.util.List;
import ru.rainedev.raine.speech.VoiceGenerator;

/**
 * Настройки бота. Читаются из config.properties рядом с проектом,
 * любое значение перекрывается переменной окружения (RAINE_API_ID и т.д.).
 * <p>
 * Каждая настройка объявляется вместе с пояснением: недостающие дописываются
 * в файл при запуске, так что после обновления видно, что появилось нового.
 */
public record Config(
        int apiId,
        String apiHash,
        String phone,
        long ownerId,
        Path sessionDir,
        Path promptsDir,
        Path diaryDir,
        Path workingMemoryFile,
        int diaryInjectionMaxLength,
        double diaryPlagiarismThreshold,
        double diaryMinRelatedness,
        int diaryConsolidationBudget,
        Vision vision,
        Voice voice,
        Hearing hearing,
        Camera camera,
        String webSearchUrl,
        String webSearchKey,
        Llm llm,
        String embeddingModel,
        String embeddingBaseUrl,
        String embeddingApiKey,
        Character character,
        long contextTokenLimit,
        String lockdown,
        boolean lockdownAllowChannels,
        boolean channelsPostingEnabled,
        int channelPostCooldownSeconds,
        String ownChannel,
        ChannelPost channelPost,
        double spontaneityChance,
        StickerWarmup stickerWarmup,
        boolean sleepConsolidation,
        boolean characterGrowthEnabled,
        boolean trustLedgerEnabled,
        boolean storiesEnabled,
        boolean storiesPosting,
        String storiesAudience,
        Consolidation consolidation,
        Night night,
        TelegramProxy telegramProxy,
        Around around,
        int noticeDelaySeconds,
        int noticeDelayOtherMinSeconds,
        int noticeDelayOtherMaxSeconds,
        boolean readOnly,
        boolean llmTranscript,
        Behaviour behaviour,
        Repeat repeat
) {

    /**
     * Папка описаний стикеров. Она рядом с дневником и вне уборки временных
     * файлов: описание любимого стикера не должно исчезать через две недели
     * только потому, что его разглядели однажды.
     */
    public Path stickerCacheDir() {
        return diaryDir().resolveSibling("stickers");
    }

    /** Параметры OpenAI-совместимого эндпоинта. */
    public record Consolidation(int minutes, int maxRequests, long maxTokens) {
        public Consolidation {
            if (minutes < 1 || maxRequests < 1 || maxTokens < 1)
                throw new IllegalArgumentException("Лимиты консолидации должны быть положительными");
        }
    }

    /**
     * Параметры OpenAI-совместимого эндпоинта.
     *
     * @param proxy HTTP-прокси для запросов к ИИ: host:port; пусто — напрямую
     */
    public record Llm(String baseUrl, String model, String apiKey, double temperature, String proxy,
                      String fallbackModel, String fallbackBaseUrl, String fallbackApiKey,
                      List<String> providerOnly, List<String> providerIgnore, List<String> providerOrder,
                      String providerSort, Boolean providerAllowFallbacks,
                      Double providerMaxPricePrompt, Double providerMaxPriceCompletion) {

        public Llm {
            providerOnly = providerOnly == null ? List.of() : List.copyOf(providerOnly);
            providerIgnore = providerIgnore == null ? List.of() : List.copyOf(providerIgnore);
            providerOrder = providerOrder == null ? List.of() : List.copyOf(providerOrder);
            providerSort = providerSort == null ? "" : providerSort;
        }

        /** Старый набор без провайдер-роутинга: остальные места создают его так. */
        public Llm(String baseUrl, String model, String apiKey, double temperature, String proxy,
                   String fallbackModel, String fallbackBaseUrl, String fallbackApiKey) {
            this(baseUrl, model, apiKey, temperature, proxy, fallbackModel, fallbackBaseUrl, fallbackApiKey,
                    List.of(), List.of(), List.of(), "", null, null, null);
        }
    }

    /**
     * Модели зрения. Дешёвая для потокового — стикеры и аватарки, основная
     * для того, что важно разглядеть.
     */
    /**
     * @param recentDepth у скольких последних сообщений разглядывать вложения:
     *                    разбор десятка картинок стоит минуты молчания, а разговор
     *                    идёт про последние из них
     */
    public record Vision(boolean enabled, String baseUrl, String apiKey, String model, String cheapModel,
                         Path cacheDir, int recentDepth, boolean videoInChannels) {}

    /**
     * Ночной сон. Время выбирается заново каждую ночь в пределах окна:
     * подъём ровно в 7:00 каждый день — это будильник, а не живой человек.
     */
    public record Night(boolean enabled, java.time.LocalTime bedtimeFrom, java.time.LocalTime bedtimeTo,
                        java.time.LocalTime wakeFrom, java.time.LocalTime wakeTo) {}

    /**
     * Прокси для Telegram: mtproto — прямая запаска там, где Telegram
     * заблокирован, socks5 — любой локальный туннель. Пустой тип — ходим
     * напрямую, как раньше.
     */
    public record TelegramProxy(String type, String server, int port, String secret,
                                String username, String password) {
        public TelegramProxy {
            type = type.strip().toLowerCase();
            server = server.strip();
            secret = secret.strip();
            username = username.strip();
            password = password.strip();
            if (!type.isEmpty() && !type.equals("mtproto") && !type.equals("socks5")) {
                throw new IllegalArgumentException(
                        "telegram_proxy_type: ожидалось mtproto или socks5, а задано \"" + type + '"');
            }
            if (!type.isEmpty() && server.isEmpty()) {
                throw new IllegalArgumentException("telegram_proxy_type задан, а telegram_proxy_server пуст");
            }
            if (type.equals("mtproto") && secret.isEmpty()) {
                throw new IllegalArgumentException(
                        "для mtproto нужен telegram_proxy_secret — строка из ссылки t.me/proxy");
            }
            if (!type.isEmpty() && (port <= 0 || port > 65535)) {
                throw new IllegalArgumentException("telegram_proxy_port должен быть от 1 до 65535");
            }
        }

        /** Прокси настроен: весь трафик Telegram пойдёт через него. */
        public boolean enabled() {
            return !type.isEmpty();
        }
    }

    /** Знание об окружающем: время суток и погода. */
    public record Around(boolean enabled, double latitude, double longitude) {}

    /** Синтез речи для голосовых сообщений. */
    public record Voice(boolean enabled, String baseUrl, String apiKey, String model, String voice,
                        String language, double speed, int sampleRate, int bitrate, Path directory) {}

    /**
     * Слух.
     * <p>
     * Голосовые и кружки слушает сама разговорная модель — отдельный
     * распознаватель ей не нужен, а Telegram распознаёт их только за премиум.
     * {@code enabled} же про звуковую дорожку обычных видео: там модель
     * картинки и звук вместе не получает, и дорожку сначала вытаскивают.
     *
     * @param markListened помечать ли услышанное прослушанным: галочку увидит
     *                     автор сообщения, и решать это должен владелец
     * @param markHeardDelaySeconds до скольких секунд дотягивать эту отметку:
     *                              человек слушает запись столько, сколько она
     *                              звучит, и мгновенная галочка выдала бы, что
     *                              её не слушали вовсе
     */
    public record Hearing(boolean enabled, boolean voiceNotes, boolean videoNotes,
                          boolean markListened, int markHeardDelaySeconds, Path cacheDir, String model) {

        public Hearing {
            model = model == null ? "" : model.trim();
        }

        public Hearing(boolean enabled, boolean voiceNotes, boolean videoNotes,
                       boolean markListened, int markHeardDelaySeconds, Path cacheDir) {
            this(enabled, voiceNotes, videoNotes, markListened, markHeardDelaySeconds, cacheDir, "");
        }
    }

    /** Генерация снимков. */
    /**
     * @param queueMinutes сколько ждать своей очереди в сети добровольцев:
     *                     в загруженный час до картинки бывает три четверти часа
     */
    public record Camera(boolean enabled, String baseUrl, String apiKey, java.util.List<String> models,
                         Path gallery, int maxTrials, int queueMinutes) {}

    /** Значения, подставляемые в промпты вместо ${CHARACTER_NAME} и прочих. */
    public record Character(String name, String nickname, String papikName) {}

    /**
     * Повадки, которые хочется менять, не пересобирая проект.
     *
     * @param chatHistoryLength история чата ограничивается объёмом текста,
     *                          а не числом сообщений: тридцать постов из канала —
     *                          это перебор контекста, а тридцать «ок» — наоборот мало
     * @param wakeOnPinnedChat будят ли ночью сообщения из закреплённых чатов
     * @param dayNaps          отлучается ли она изредка среди дня
     * @param writeToNewPeople может ли писать первой тем, с кем переписки ещё не было
     * @param stickers         пользуется ли стикерами
     * @param toolReminder     как часто напоминать, что переписка — не только текст
     * @param kaomojiEvery     через сколько реплик этого чата текстовое лицо уместно снова
     */
    public record Behaviour(int chatHistoryLength, boolean wakeOnPinnedChat, boolean dayNaps,
                            boolean writeToNewPeople, boolean stickers, double toolReminder,
                            int kaomojiEvery) {}

    /**
     * Насколько строго ловить повторы за собой.
     *
     * @param triggerMax  совпадение с одним прошлым сообщением
     * @param triggerAvg  средняя похожесть на всё сказанное — хождение по кругу
     * @param maxHistory  сколько своих реплик держать для сравнения
     */
    public record Repeat(double triggerMax, double triggerAvg, int maxHistory) {}

    /**
     * Как часто она постит в свой канал по собственному желанию.
     * <p>
     * Для молчаливого характера редкие значения по умолчанию — то, что нужно, но
     * болтливый персонаж в чужом форке обязан жить с болтливой лентой, поэтому
     * срок и вероятность читаются из настроек, а не зашиты.
     *
     * @param minHours минимальный срок между попытками
     * @param maxHours максимальный срок; каждый раз новый, чтобы не читалось как расписание
     * @param chance   доля попыток, в которых порыв действительно случается
     */
    public record ChannelPost(int minHours, int maxHours, double chance) {
        public ChannelPost {
            if (minHours < 1 || maxHours < minHours) {
                throw new IllegalArgumentException(
                        "Срок между порывами в канал должен расти: " + minHours + "–" + maxHours + " часов");
            }
            if (!Double.isFinite(chance) || chance <= 0 || chance > 1) {
                throw new IllegalArgumentException("Шанс порыва в канал — доля от 0 до 1, а не " + chance);
            }
        }
    }

    private static double spontaneityChance(double value) {
        if (!Double.isFinite(value) || value < 0.0 || value > 1.0) {
            throw new IllegalArgumentException(
                    "spontaneity_chance: ожидается число от 0.0 до 1.0, получено " + value);
        }
        return value == 0.0 ? 0.0 : value;
    }

    private static int channelPostCooldownSeconds(int value) {
        if (value < 0) {
            throw new IllegalStateException(
                    "channel_post_cooldown_seconds: ожидается число не меньше 0, получено " + value);
        }
        return value;
    }

    /**
     * Ночной досмотр установленных стикерпаков во время сна.
     * <p>
     * Паки пополняются когда угодно, а разглядывать их в разговоре дорого:
     * ночью тот же просмотр ничего не срывает. Лимит держит потолок свежих
     * просмотров за ночь, чтобы жадный до новых паков персонаж не выжег квоту
     * до утра.
     *
     * @param enabled досматривать ли паки ночью
     * @param limit   сколько стикеров за ночь разглядеть заново
     */
    public record StickerWarmup(boolean enabled, int limit) {
        public StickerWarmup {
            if (enabled && limit < 1) {
                throw new IllegalArgumentException(
                        "sticker_night_warmup_limit: за ночь стоит досматривать хотя бы один стикер, а не " + limit);
            }
        }
    }

    private static final Path DEFAULT_FILE = Path.of("config.properties");

    public static Path defaultFile() {
        return DEFAULT_FILE;
    }

    public static Config load() {
        return load(DEFAULT_FILE);
    }

    public static Config load(Path file) {
        Settings s = Settings.read(file);
        Config config = new Config(
                Integer.parseInt(s.require("api_id", "идентификатор приложения с my.telegram.org")),
                s.require("api_hash", "ключ приложения с my.telegram.org"),
                s.require("phone", "номер телефона учётной записи в международном формате"),
                s.number("owner_id", 0, "идентификатор владельца: его сообщения важнее всех прочих"),
                s.path("session_dir", "session", "где хранится сессия Telegram"),
                s.path("prompts_dir", "prompts", "папка с промптами"),
                s.path("diary_dir", "data/diary", "папка дневника — долгой памяти"),
                s.path("working_memory_file", "data/working_memory.md", "файл средней памяти"),
                s.integer("diary_injection_max_length", 4000,
                        "сколько букв воспоминаний подмешивать в разговор за раз"),
                s.fraction("diary_plagiarism_threshold", 0.97,
                        "выше этой близости новая запись дневника считается повтором старой"),
                s.fraction("diary_min_relatedness", 0.80,
                        "ниже этой близости запись не вспоминается: ни сама в разговоре, ни по запросу #ask"),
                s.integer("diary_consolidation_length", 8000,
                        "сколько букв записей сводится за один заход пересмотра во сне; "
                                + "больше — сильнее сжимается память, меньше — бережнее"),
                readVision(s),
                readVoice(s),
                readHearing(s),
                readCamera(s),
                s.get("web_search_url", "https://ollama.com/api/web_search", "адрес поиска в сети"),
                s.get("web_search_key", "", "ключ поиска в сети; пустой — поиска не будет"),
                readLlm(s),
                s.get("embedding_model", "openai/text-embedding-3-large", "модель для векторов памяти"),
                s.inherit("embedding_base_url", s.require("llm_base_url", "адрес модели"),
                        "адрес эмбеддингов; пусто — основной адрес"),
                s.inherit("embedding_api_key", s.require("llm_api_key", "ключ модели"),
                        "ключ эмбеддингов; пусто — основной ключ"),
                new Character(
                        s.get("character_name", "Rin", "имя"),
                        s.get("character_nickname", "@rin", "ник в Telegram"),
                        s.get("papik_name", "Папик", "как она зовёт владельца")),
                s.number("context_token_limit", 40000, "после какого объёма разговор сбрасывается в дневник"),
                s.get("lockdown", "owner_only", "круг общения: owner_only, contacts, none"),
                s.flag("lockdown_allow_channels", true, "читать ли каналы при суженном круге общения"),
                s.flag("channels_posting_enabled", false,
                        "разрешить ли текстовые публикации в открытом канале при наличии прав Telegram"),
                channelPostCooldownSeconds(s.integer("channel_post_cooldown_seconds", 300,
                        "минимальная пауза между реактивными постами в канал в секундах; 0 — без паузы")),
                s.get("own_channel", "",
                        "её собственный канал: chat_id или @username — строка в промпте и порывы публикаций"),
                new ChannelPost(
                        s.integer("channel_impulse_min_hours", 6,
                                "не чаще какого срока в часах она не пытается написать в свой канал"),
                        s.integer("channel_impulse_max_hours", 8,
                                "до какого срока в часах разбегается ожидание; ровный срок читается как расписание"),
                        s.fraction("channel_impulse_chance", 0.25,
                                "какая доля попыток кончается постом; остальное — молчание")),
                spontaneityChance(s.fraction("spontaneity_chance", 0.5,
                        "шанс спонтанного порыва после тишины: от 0.0 до 1.0; 0 — выключено")),
                new StickerWarmup(
                        s.flag("sticker_night_warmup_enabled", true,
                                "досматривать ли во сне стикеры из установленных паков, до которых не дошло зрение"),
                        s.integer("sticker_night_warmup_limit", 20,
                                "сколько таких стикеров разглядеть за одну ночь")),
                s.flag("sleep_consolidation", false, "пересматривать ли память во сне"),
                s.flag("character_growth_enabled", false,
                        "расти ли характером: днём она оставляет о себе заметки, ночью заметки закрепляются"),
                s.flag("trust_ledger_enabled", true,
                        "вести ли счёт доверия к людям: инструмент note_trust и её список в системном промпте"),
                s.flag("stories_enabled", true,
                        "смотреть ли истории: лента тех, кто их выложил, и просмотр по одной"),
                s.flag("stories_posting", false,
                        "выкладывать ли свои истории: без спроса владельца она этого не делает"),
                s.get("stories_audience", "contacts",
                        "кому видна её история: contacts, everyone, close_friends"),
                new Consolidation(
                        s.integer("sleep_consolidation_minutes", 30, "предел минут на пересмотр за ночь"),
                        s.integer("sleep_consolidation_max_requests", 20, "предел запросов: ответы и эмбеддинги за ночь"),
                        s.number("sleep_consolidation_max_tokens", 100000, "предел токенов ответов и подсказок за ночь")),
                new Night(
                        s.flag("night_sleep", true, "спит ли она ночью"),
                        s.time("night_bedtime_from", "23:00", "не раньше этого времени ложится"),
                        s.time("night_bedtime_to", "01:00", "не позже этого времени ложится"),
                        s.time("night_wake_from", "06:00", "не раньше этого времени встаёт"),
                        s.time("night_wake_to", "09:00", "не позже этого времени встаёт")),
                new TelegramProxy(
                        s.get("telegram_proxy_type", "",
                                "тип прокси для Telegram: mtproto или socks5; пусто — напрямую"),
                        s.get("telegram_proxy_server", "",
                                "адрес прокси из ссылки t.me/proxy?server=...&port=...&secret=..."),
                        s.integer("telegram_proxy_port", 443, "порт прокси"),
                        s.get("telegram_proxy_secret", "",
                                "секрет mtproto из ссылки t.me/proxy; для socks5 не нужен"),
                        s.get("telegram_proxy_username", "", "имя пользователя socks5; обычно пусто"),
                        s.get("telegram_proxy_password", "", "пароль socks5; обычно пусто")),
                new Around(
                        s.flag("around_enabled", true, "знает ли она время суток и погоду за окном"),
                        s.fraction("around_latitude", 55.75, "широта места, где она «живёт»"),
                        s.fraction("around_longitude", 37.62, "долгота места, где она «живёт»")),
                s.integer("notice_delay_seconds", 30, "до скольких секунд тянуть с ответом владельцу"),
                s.integer("notice_delay_other_min_seconds", 10,
                        "от скольких секунд чужое сообщение «смотрится на экране блокировки»"),
                s.integer("notice_delay_other_max_seconds", 40,
                        "до скольких секунд тянется этот разброс; ноль — отвечать чужим без паузы"),
                s.flag("read_only", true, "только смотреть и ничего не отправлять"),
                s.flag("llm_transcript", true,
                        "записывать ли каждый запрос к модели и ответ в logs/llm — этим разбирают, "
                                + "почему она ответила именно так"),
                new Behaviour(
                        s.integer("chat_max_history_length", 2000,
                                "сколько букв истории чата показывать при открытии"),
                        s.flag("wake_up_on_pinned_chat", false, "будят ли ночью закреплённые чаты"),
                        s.flag("randomly_go_sleep", true, "отлучается ли она изредка среди дня"),
                        s.flag("can_write_to_a_new_person", false,
                                "может ли писать первой тем, с кем переписки ещё не было"),
                        s.flag("use_stickers", true, "пользуется ли стикерами"),
                        s.fraction("tool_reminder_probability", 0.02,
                                "как часто напоминать, что переписка — не только текст"),
                        s.integer("kaomoji_every", 4,
                                "через сколько реплик этого чата текстовое лицо (\":3\", \">_<\", \"<3\") уместно "
                                        + "снова; 0 — не ограничивать")),
                new Repeat(
                        s.fraction("anti_repeat_trigger_max", 0.95,
                                "выше этой близости к одной прошлой реплике — повтор"),
                        s.fraction("anti_repeat_trigger_avg", 0.85,
                                "выше этой средней близости ко всем — хождение по кругу"),
                        s.integer("anti_repeat_max_history", 32,
                                "сколько своих реплик держать для сравнения")));
        s.sync();
        return config;
    }

    private static Vision readVision(Settings s) {
        return new Vision(
                s.flag("vision_enabled", true, "видит ли она картинки и видео"),
                s.inherit("vision_base_url", s.require("llm_base_url", "адрес модели"),
                        "адрес зрения; пусто — основной адрес"),
                s.inherit("vision_api_key", s.require("llm_api_key", "ключ модели"),
                        "ключ зрения; пусто — основной ключ"),
                // глаза живут на том же адресе, что и разговор: та же
                // модель умеет и смотреть. Своё имя оставляют только тогда,
                // когда для картинок хотят другую модель — чужое имя адрес
                // не знает и отвечает сорок первым
                s.inherit("vision_model", s.require("llm_model", "название модели"),
                        "модель зрения для важного; пусто — та же, что говорит"),
                s.inherit("vision_model_cheap", s.require("llm_model", "название модели"),
                        "дешёвая модель зрения: стикеры, аватарки; пусто — та же, что говорит"),
                s.path("vision_cache_dir", "cache/images", "кэш описаний картинок"),
                s.integer("vision_recent_messages", 8,
                        "у скольких последних сообщений разглядывать вложения"),
                s.flag("vision_video_in_channels", false,
                        "разбирать ли ролики в каналах покадрово; обычно хватает заставки"));
    }

    private static Voice readVoice(Settings s) {
        String llmBaseUrl = s.require("llm_base_url", "адрес модели");
        String llmApiKey = s.require("llm_api_key", "ключ модели");
        String explicitBaseUrl = s.inherit("voice_base_url", "", "адрес синтеза речи");
        boolean explicitLoopback = !explicitBaseUrl.isBlank() && VoiceGenerator.isLoopbackUrl(explicitBaseUrl);
        String voiceBaseUrl = explicitBaseUrl.isBlank() ? llmBaseUrl : explicitBaseUrl;
        // Явный loopback-адрес с пустым ключом не наследует облачный llm_api_key
        String voiceApiKey = s.inherit("voice_api_key", explicitLoopback ? "" : llmApiKey, "ключ синтеза речи");
        return new Voice(
                s.flag("voice_enabled", true, "может ли записывать голосовые"),
                voiceBaseUrl,
                voiceApiKey,
                s.get("voice_model", "google/gemini-3.1-flash-tts-preview", "модель синтеза речи"),
                s.get("voice_name", "Leda", "голос"),
                s.get("voice_language", "ru", "язык речи: без него синтез угадывает его по тексту"),
                s.fraction("voice_speed", 1.2, "скорость речи"),
                s.integer("voice_sample_rate", 24000, "частота дискретизации синтеза"),
                s.integer("voice_bitrate", 24000, "битрейт голосового сообщения"),
                s.path("voice_dir", "data/voice_messages", "куда складывать записанные голосовые"));
    }

    private static Hearing readHearing(Settings s) {
        return new Hearing(
                s.flag("hearing_enabled", true,
                        "расшифровывать ли звук из присланных видео: роль слушает та же модель, что говорит"),
                s.flag("hearing_voice_notes", true,
                        "слушать ли голосовые самой модели: без премиума это единственный способ узнать, что в них сказали"),
                s.flag("hearing_video_notes", true,
                        "слушать ли видеокружки самой модели"),
                s.flag("hearing_mark_listened", true,
                        "помечать ли услышанное прослушанным: автор сообщения увидит галочку"),
                s.integer("mark_heard_delay_seconds", 4,
                        "до скольких секунд дотягивать отметку о прослушивании: ноль — отмечать сразу"),
                s.path("hearing_cache_dir", "cache/hearing", "кэш услышанного"),
                s.get("hearing_model", "", "модель слуха; пусто — основная llm_model"));
    }

    private static Camera readCamera(Settings s) {
        return new Camera(
                s.flag("camera_enabled", true, "может ли делать снимки"),
                s.get("camera_base_url", "https://aihorde.net/api/v2/", "адрес очереди рисования"),
                s.get("camera_api_key", "", "ключ очереди рисования"),
                java.util.List.of(s.get("camera_models",
                        "WAI-NSFW-illustrious-SDXL,AMPonyXL,AlbedoBase XL (SDXL),Nova Anime XL",
                        "модели рисования через запятую").split(",")),
                s.path("camera_gallery", "data/gallery", "галерея снимков"),
                s.integer("camera_max_trials", 3, "сколько раз переснимать, пока снимок не удастся"),
                s.integer("camera_queue_minutes", 60,
                        "сколько минут ждать своей очереди в сети добровольцев"));
    }

    private static Llm readLlm(Settings s) {
        return new Llm(
                s.require("llm_base_url", "адрес модели"),
                s.require("llm_model", "название модели"),
                s.require("llm_api_key", "ключ модели"),
                s.fraction("llm_temperature", 0.2, "температура модели"),
                s.get("llm_proxy", "",
                        "HTTP-прокси для запросов к ИИ: host:port; пусто — напрямую"),
                s.get("fallback_model", "", "резерв разговорной модели при квоте; пусто — без резерва").strip(),
                s.inherit("fallback_base_url", s.require("llm_base_url", "адрес модели"),
                        "адрес резервной модели; пусто — основной адрес"),
                s.inherit("fallback_api_key", s.require("llm_api_key", "ключ модели"),
                        "ключ резервной модели; пусто — основной ключ"),
                providerSlugs(s.get("llm_provider_only", "",
                        "белый список провайдеров через запятую; пусто — любой")),
                providerSlugs(s.get("llm_provider_ignore", "",
                        "чёрный список провайдеров через запятую")),
                providerSlugs(s.get("llm_provider_order", "",
                        "приоритетный порядок провайдеров через запятую")),
                providerSort(s.get("llm_provider_sort", "",
                        "сортировка провайдеров: price, throughput или latency")),
                providerAllowFallbacks(s.get("llm_provider_allow_fallbacks", "",
                        "разрешать ли переход к другому провайдеру: true или false")),
                providerMaxPrice(s.get("llm_provider_max_price_prompt", "",
                        "потолок цены входа за миллион токенов"), "llm_provider_max_price_prompt"),
                providerMaxPrice(s.get("llm_provider_max_price_completion", "",
                        "потолок цены выхода за миллион токенов"), "llm_provider_max_price_completion"));
    }

    /** Слаги провайдеров: пробелы и пустые элементы по краям списка не считаются. */
    private static List<String> providerSlugs(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return List.copyOf(java.util.Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(slug -> !slug.isEmpty())
                .toList());
    }

    private static String providerSort(String raw) {
        String sort = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (sort.isEmpty() || sort.equals("price") || sort.equals("throughput") || sort.equals("latency")) {
            return sort;
        }
        throw new IllegalArgumentException(
                "llm_provider_sort: \"" + raw + "\" — допустимо price, throughput или latency");
    }

    private static Boolean providerAllowFallbacks(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.equalsIgnoreCase("true")) {
            return true;
        }
        if (value.equalsIgnoreCase("false")) {
            return false;
        }
        throw new IllegalArgumentException(
                "llm_provider_allow_fallbacks: \"" + raw + "\" — допустимо true или false");
    }

    private static Double providerMaxPrice(String raw, String key) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        double price;
        try {
            price = Double.parseDouble(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + ": \"" + raw + "\" — не число", e);
        }
        if (!Double.isFinite(price) || price <= 0) {
            throw new IllegalArgumentException(key + ": \"" + raw + "\" — цена должна быть положительной");
        }
        return price;
    }
}
