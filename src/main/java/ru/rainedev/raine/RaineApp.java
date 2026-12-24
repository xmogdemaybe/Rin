package ru.rainedev.raine;

import it.tdlight.client.SimpleAuthenticationSupplier;
import it.tdlight.client.SimpleTelegramClient;
import it.tdlight.client.SimpleTelegramClientBuilder;
import it.tdlight.jni.TdApi;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.Goodnights;
import ru.rainedev.raine.core.Notification;
import ru.rainedev.raine.core.NotificationLoop;
import ru.rainedev.raine.core.NoticeWindow;
import ru.rainedev.raine.core.Rest;
import ru.rainedev.raine.core.ChannelImpulse;
import ru.rainedev.raine.core.OwnChannel;
import ru.rainedev.raine.core.Spontaneity;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.OpenAiCompatibleClient;
import ru.rainedev.raine.memory.CharacterGrowth;
import ru.rainedev.raine.memory.Diary;
import ru.rainedev.raine.memory.DiaryMemory;
import ru.rainedev.raine.memory.DiaryWriter;
import ru.rainedev.raine.memory.Origin;
import ru.rainedev.raine.memory.Recall;
import ru.rainedev.raine.memory.Source;
import ru.rainedev.raine.memory.TrustLedger;
import ru.rainedev.raine.memory.WorkingMemory;
import ru.rainedev.raine.phone.ChatKind;
import ru.rainedev.raine.phone.ChatScreen;
import ru.rainedev.raine.phone.MediaDescriber;
import ru.rainedev.raine.phone.MessageEdits;
import ru.rainedev.raine.phone.MessageFormatter;
import ru.rainedev.raine.prompt.Prompts;
import ru.rainedev.raine.storage.Retention;
import ru.rainedev.raine.telegram.Lockdown;
import ru.rainedev.raine.telegram.Stories;
import ru.rainedev.raine.telegram.StoryAudience;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;
import ru.rainedev.raine.telegram.TelegramProxy;
import ru.rainedev.raine.telegram.TmeLinks;
import ru.rainedev.raine.tools.AntiRepeat;
import ru.rainedev.raine.tools.TelegramTools;
import ru.rainedev.raine.tools.WebSearch;
import ru.rainedev.raine.vision.TelegramMedia;
import ru.rainedev.raine.vision.Vision;

/** Связывает Telegram, промпты и цикл обработки в одно живое целое. */
public final class RaineApp implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RaineApp.class);

    private final Config config;
    private final SimpleTelegramClient client;

    /**
     * Лента историй заводится сразу: Telegram присылает её обновлениями,
     * и начать он может раньше, чем мы дойдём до сборки инструментов.
     */
    private final Stories stories = new Stories();

    /** Правки в config.properties подхватываются на ходу — как и промпты. */
    private volatile ru.rainedev.raine.config.LiveConfig settings;

    /** Перенести разговор в память. Зовётся при переполнении и при остановке. */
    private java.util.function.Consumer<String> rememberConversation = why -> { };

    /** Разговоры, которые не удалось пересказать: сеть отвалилась не вовремя. */
    private ru.rainedev.raine.memory.PendingConversations pending;

    private final CloseGate closeGate = new CloseGate();
    private final AtomicBoolean fatalStopTriggered = new AtomicBoolean();

    /**
     * Всё это создаётся в {@link #start()}, а читается потоком обновлений
     * Telegram, который запускается раньше. Без volatile такой поток вправе
     * не увидеть присваивание и провалиться в пустоту посреди разговора.
     */
    private volatile Telegram telegram;
    private volatile TelegramTools tools;
    private volatile NotificationLoop loop;
    private volatile Thread brain;
    private Rest rest;
    private Goodnights goodnights;
    private CharacterGrowth growth;
    private TelegramMedia telegramMedia;
    private Vision vision;
    private volatile Lockdown lockdown;
    private volatile TelegramActions actions;
    private ru.rainedev.raine.core.Surroundings around;
    private final java.util.Random random = new java.util.Random();

    /** Сколько ждём, пока начатый ход договорит. Дольше — уже не остановка, а зависание. */
    private static final java.time.Duration SHUTDOWN_GRACE = java.time.Duration.ofMinutes(2);

    private volatile Spontaneity spontaneity;
    /** Публикации в свой канал по собственному желанию, вне разговора. */
    private volatile ChannelImpulse channelImpulse;
    /** Разбирается один раз при старте: номер нужен промпту, порыву и фильтру уведомлений. */
    private volatile OwnChannel ownChannel = OwnChannel.NONE;

    private final IncomingRouter router;

    /** Просроченное временное убирается по ходу дня: процесс живёт неделями без перезапуска. */
    private volatile ScheduledExecutorService sweeper;

    public RaineApp(SimpleTelegramClientBuilder builder,
                    SimpleAuthenticationSupplier<?> authentication,
                    Config config) {
        this.config = config;
        this.router = new IncomingRouter(config, random, new NoticeWindow(), this::newToolbox);
        // после заморозки аккаунта продолжать нельзя: каждая следующая попытка
        // только копит отказы
        ru.rainedev.raine.core.Fatal.handler(error -> {
            if (closeGate.isClosing()) {
                return;
            }
            triggerFatalStop(fatalStopTriggered, () -> {
                log.error("Останавливаюсь: учётная запись недоступна");
                stopEverything();
            });
        });
        builder.addUpdateHandler(TdApi.UpdateAuthorizationState.class, router::onAuthorizationState);
        builder.addUpdateHandler(TdApi.UpdateConnectionState.class, router::onConnectionState);
        builder.addUpdateHandler(TdApi.UpdateNewMessage.class, router::onNewMessage);
        // Telegram подтверждает отправку отдельным событием и только там называет
        // настоящий номер сообщения
        builder.addUpdateHandler(TdApi.UpdateMessageSendSucceeded.class,
                update -> onMessageSendSucceeded(this.telegram, update));
        builder.addUpdateHandler(TdApi.UpdateMessageSendFailed.class,
                update -> onMessageSendFailed(this.telegram, update));
        // собеседник поправил сообщение: кэш сообщений протух, иначе ещё несколько
        // секунд читали бы старую версию вместо новой
        builder.addUpdateHandler(TdApi.UpdateMessageEdited.class,
                update -> onMessageEdited(this.telegram, update));
        // реакцию поставили или сняли: отдельного уведомления модели про неё нет
        // намеренно — реакции сыплются пачками, и каждое обернулось бы лишним
        // пробуждением; но список отреагировавших в кэше протух
        builder.addUpdateHandler(TdApi.UpdateMessageInteractionInfo.class,
                update -> onMessageInteractionInfo(this.telegram, update));
        // непрочитанные реакции TDLib обновляет своим событием — без него кэш
        // ещё несколько секунд отдавал бы устаревшие имена отреагировавших
        builder.addUpdateHandler(TdApi.UpdateMessageUnreadReactions.class,
                update -> onMessageUnreadReactions(this.telegram, update));
        // лента историй приходит только так: запроса «покажи все истории» у Telegram нет
        builder.addUpdateHandler(TdApi.UpdateChatActiveStories.class,
                update -> stories.onChanged(update.activeStories));
        this.client = builder.build(authentication);
        // как только клиент есть, первым делом ставим прокси: в сети, где
        // Telegram заблокирован, без него не дойти даже до кода подтверждения
        TelegramProxy.setup(client, config.telegramProxy());
    }

    static void onMessageSendSucceeded(Telegram telegram, TdApi.UpdateMessageSendSucceeded update) {
        if (telegram == null || update == null || update.message == null) return;
        telegram.onSendSucceeded(update.message.chatId, update.oldMessageId, update.message.id);
    }

    static void onMessageSendFailed(Telegram telegram, TdApi.UpdateMessageSendFailed update) {
        if (telegram == null || update == null) return;
        telegram.onSendFailed(update.oldMessageId,
                update.error == null ? "причина неизвестна" : update.error.message);
    }

    static void onMessageEdited(Telegram telegram, TdApi.UpdateMessageEdited update) {
        if (telegram == null || update == null) return;
        telegram.forgetMessage(update.chatId, update.messageId);
    }

    static void onMessageInteractionInfo(Telegram telegram, TdApi.UpdateMessageInteractionInfo update) {
        if (telegram == null || update == null) return;
        telegram.forgetMessage(update.chatId, update.messageId);
    }

    static void onMessageUnreadReactions(Telegram telegram, TdApi.UpdateMessageUnreadReactions update) {
        if (telegram == null || update == null) return;
        telegram.forgetMessage(update.chatId, update.messageId);
    }

    public SimpleTelegramClient client() {
        return client;
    }

    private record MediaAndTools(AntiRepeat antiRepeat, ChatScreen screen) {}

    private record MemoryBundle(Diary diary, Toolbox always, Recall recall,
                                ru.rainedev.raine.memory.TraitSignals traitSignals,
                                TrustLedger trust, WorkingMemory workingMemory) {}

    private record LoopMemory(DiaryMemory diaryMemory, DiaryWriter writer) {}

    /** Поднимает всё остальное. Вызывается после того, как клиент авторизовался. */
    public void start() {
        telegram = new Telegram(client, config.character().name());
        lockdown = new Lockdown(Lockdown.Mode.of(config.lockdown()), config.ownerId(),
                config.lockdownAllowChannels());
        log.info("Круг общения: {}", describe(lockdown.mode()));
        // без этого поиск по своим чатам возвращает пустоту: TDLib ищет
        // только по тому, что уже загружено с сервера
        telegram.loadChats(200);

        ru.rainedev.raine.llm.Transcript.enabled(config.llmTranscript());
        Prompts prompts = new Prompts(config.promptsDir(), config.character());
        LlmClient llm = new OpenAiCompatibleClient(config);

        MediaAndTools media = initMediaAndTools(prompts, llm);
        OwnerReports reports = new OwnerReports(
                config, this::newToolbox, tools, vision, () -> loop, () -> goodnights);
        MemoryBundle mem = buildToolboxAndMemory(prompts, llm, reports);
        LoopMemory loopMem = wireLoopAndMemory(prompts, llm, media, mem);
        configureLiveAndNight(prompts, llm, reports, media, mem, loopMem);
        startImpulsesAndWorkers(prompts, llm, media, mem, loopMem);
    }

    private MediaAndTools initMediaAndTools(Prompts prompts, LlmClient llm) {
        // слух — не зрение: голосовое и кружок слушают ушами, и без картинок они
        // остаются слышимыми. Telegram распознаёт речь только за премиум, остальное
        // добирает сама модель — отдельный распознаватель для этого не нужен.
        // Дорожка обычного ролика идёт тем же путём: картинку смотрит зрение, а
        // слова берёт та же модель, что говорит
        ru.rainedev.raine.speech.ModelHearing hearing = new ru.rainedev.raine.speech.ModelHearing(
                llm, prompts,
                config.hearing().model().isBlank() ? config.llm().model() : config.hearing().model(),
                config.hearing().cacheDir(), config.hearing());

        // зрение подключается к разметке: описание встаёт прямо под вложением
        if (config.vision().enabled()) {
            vision = new Vision(llm, prompts, config.vision().cacheDir(), config.stickerCacheDir(),
                    config.vision().model(), config.vision().cheapModel(), config.character().name());
            vision.hearing(hearing);
            // прежнее лежит под сроком: без переноса уборка снесла бы описания
            // стикеров, а разглядеть их заново — снова деньги и минуты
            Vision.moveStickerCache(config.vision().cacheDir(), config.stickerCacheDir());
        } else {
            log.info("Зрение выключено: вложения видны только по типу, из истории — только текст");
        }
        // разбор вложений подключён и без зрения: подпись истории и её плашки —
        // текст, а не картинка, а голосовое и кружок слушают ушами. Остальные
        // вложения при выключенном зрении остаются пометкой о типе
        telegramMedia = new TelegramMedia(telegram, vision, () -> loop == null ? List.of() : loop.context());
        telegramMedia.videoInChannels(config.vision().videoInChannels());
        MediaDescriber media = telegramMedia;

        TmeLinks links = new TmeLinks(telegram);
        MessageFormatter formatter = new MessageFormatter(
                telegram::nameOf,
                (chatId, messageId) -> telegram.message(chatId, messageId),
                media,
                new MessageEdits(),
                links);

        actions = config.readOnly()
                ? new TelegramActions.ReadOnly()
                : new TelegramActions.Live(client, telegram);
        if (config.readOnly()) {
            log.warn("Режим только чтения: она думает, но ничего не отправляет и не открывает чаты");
        }

        telegramMedia.hearing(hearing);
        telegramMedia.markHeard(actions, config.hearing().markListened());
        // в режиме только чтения отметка до Telegram не доходит, и ждать её незачем
        telegramMedia.markHeardDelay(config.readOnly() ? 0 : config.hearing().markHeardDelaySeconds());

        AntiRepeat antiRepeat = new AntiRepeat(llm, prompts.lazy("anti_repeat.md"), config.repeat());
        ChatScreen screen = new ChatScreen(formatter, prompts).recentDepth(config.vision().recentDepth());
        tools = new TelegramTools(telegram, actions, screen, lockdown, antiRepeat);
        tools.media(telegramMedia);
        tools.storyFeed(stories);
        // галерея — папка из настроек, а не часть генератора: снимки, которые в
        // ней уже лежат, можно выкладывать и тогда, когда рисовать нечем
        tools.gallery(config.camera().gallery());
        tools.channelsPosting(config.channelsPostingEnabled());
        tools.channelPostCooldown(java.time.Duration.ofSeconds(config.channelPostCooldownSeconds()));
        tools.onChannelPublished(chatId -> {
            if (chatId == ownChannel.chatId() && channelImpulse != null) {
                channelImpulse.notePublished();
            }
        });
        ownChannel = resolveOwnChannel();
        // карточка, раскрытая из сообщения владельца, — его наводка: решение
        // «да, напиши» приходит следующим сообщением, а ссылка уже прочитана
        links.leads(tools.leads());
        return new MediaAndTools(antiRepeat, screen);
    }

    private MemoryBundle buildToolboxAndMemory(Prompts prompts, LlmClient llm, OwnerReports reports) {
        var horde = new ru.rainedev.raine.image.HordeClient(
                config.camera().baseUrl(), config.camera().apiKey(), config.camera().models(),
                java.time.Duration.ofMinutes(config.camera().queueMinutes()));
        if (config.camera().enabled() && horde.isAvailable()) {
            tools.camera(new ru.rainedev.raine.image.ImageGenerator(horde, llm, prompts,
                    config.camera().gallery(), config.character().name(),
                    config.vision().model(), config.camera().maxTrials()), reports::onPhotoOutcome);
        } else {
            log.info("Генерация снимков не настроена: сфотографироваться нечем");
        }

        var voiceGenerator = new ru.rainedev.raine.speech.VoiceGenerator(config.voice(), config.voice().directory());
        if (voiceGenerator.isAvailable()) {
            tools.voice(voiceGenerator, config.voice().directory(), prompts.lazy("record_audio_speech.md"));
        } else {
            log.info("Синтез речи не настроен: голосовые записывать нечем");
        }

        Diary diary = new Diary(config.diaryDir());
        diary.embedder(llm::embedding);

        // права в набор ложатся сразу: в режиме только чтения действий в нём нет
        // вовсе — не «попробуй и получишь отказ», а чего нет, того и не попросишь
        Toolbox always = newToolbox();
        WebSearch web = new WebSearch(config.webSearchUrl(), config.webSearchKey());
        Recall recall = new Recall(diary, llm, web, config.diaryMinRelatedness());
        // ask доступен всегда: заглянуть в память можно в любой момент хода
        always.add(recall.asTool(this::currentSituation, () -> loop.audience()));
        if (config.behaviour().stickers()) {
            always.add(tools.stickers().list());
            // пак открывают не в чате, а «у себя»: ссылка могла прийти когда угодно
            always.add(tools.stickers().pack());
        }
        always.add(tools.chatList());
        always.add(tools.contactList());
        always.add(tools.saveContact());
        always.add(tools.searchChats());
        always.add(tools.openById());
        // подписка и отписка — по chat_id, без обязательного открытия канала:
        // открыть его поиском значит сменить writingChatId, а ход всё равно владельца
        always.add(tools.joinChannel());
        always.add(tools.leaveChannel());
        tools.leads().ownerTurn(() -> loop.startedBy(config.ownerId()));
        // истории живут за своим тумблером: снял — и лента, и просмотр исчезают из набора
        if (config.storiesEnabled()) {
            always.add(tools.viewStories());
            always.add(tools.watchStory());
        } else {
            log.info("Истории выключены: ни ленту, ни отдельные она не смотрит");
        }
        // выкладывание — тумблер отдельный: историю видят люди, и решать это владельцу
        if (config.storiesPosting()) {
            StoryAudience audience = StoryAudience.of(config.storiesAudience());
            log.info("Истории выкладываю — они будут видны: {}", describe(audience));
            always.add(tools.postStory(audience));
        }

        // рост личности: заметки о себе принимает эта же связка. Тумблер снял —
        // инструмент из набора исчезает, вместо просьбы «не пользуйся»
        // копилка на диске: заметка ждёт пересказа, а перезапуск случается чаще
        ru.rainedev.raine.memory.TraitSignals traitSignals = new ru.rainedev.raine.memory.TraitSignals(
                config.diaryDir().resolveSibling("trait_signals.json"));
        tools.traitSignals(traitSignals);
        tools.traitDiary(diary);
        if (config.characterGrowthEnabled()) {
            always.add(tools.recordTraitSignal());
        }
        // один экземпляр на всю жизнь: о переполнении файла владелец должен
        // услышать один раз, а не каждую ночь заново
        growth = new CharacterGrowth(diary, traitSignals, llm, prompts.lazy("character_growth_pass.md"),
                config.promptsDir().resolve("character_growth.md"),
                config.diaryDir().resolveSibling("character_growth.json"));
        growth.onOverflow(reports::tellOwnerAboutGrowth);

        // доверие к людям: единственная бухгалтерия в data/trust.md, по строке на
        // человека. Сама она решает только «заслужено или нет» — файл правит код
        var trust = new TrustLedger(
                config.diaryDir().resolveSibling("trust.md"),
                config.ownerId(), config.character().papikName());
        if (config.trustLedgerEnabled()) {
            always.add(trust.tool());
        }
        // файл доверия тоже уходит в системный промпт: об обрезке слышит владелец
        trust.onOverflow(reports::tellOwnerAboutTrustLedger);

        WorkingMemory workingMemory = new WorkingMemory(config.workingMemoryFile(), llm, config.character().name());
        // файл уходит в каждый системный промпт: об обрезке владелец должен слышать
        workingMemory.onOverflow(reports::tellOwnerAboutWorkingMemory);
        around = new ru.rainedev.raine.core.Surroundings(
                config.around().enabled(), config.around().latitude(), config.around().longitude());
        return new MemoryBundle(diary, always, recall, traitSignals, trust, workingMemory);
    }

    private String surroundingsFor(Notification notification) {
        String base = around.asPromptSuffix();
        if (notification.trigger() == Notification.Trigger.INCOMING
                && notification.personId() == config.ownerId()
                && rest != null
                && rest.consumeWokenFromNightSleep()) {
            String note = "[сейчас ночь, тебя разбудил создатель — ты только что спала]";
            return base == null || base.isBlank() ? note : base.strip() + "\n" + note;
        }
        return base;
    }

    private LoopMemory wireLoopAndMemory(Prompts prompts, LlmClient llm,
                                         MediaAndTools media, MemoryBundle mem) {
        loop = new NotificationLoop(
                llm,
                () -> prompts.system(mem.workingMemory().asPromptSuffix(loop.audience())
                        + (settings.current().trustLedgerEnabled() ? mem.trust().asPromptSuffix() : "")
                        + ownChannel.asPromptSuffix(config.channelsPostingEnabled())),
                mem.always(), config.contextTokenLimit());
        // окружение меняется каждый час, а системный промпт обязан оставаться
        // неизменным префиксом запроса: оно едет в хвосте нового сообщения хода
        loop.surroundings(this::surroundingsFor);
        // доверие смягчает поведение: на ходу разговора она знает, кому отвечает,
        // и строка об этом человеке стоит в промпте, а не в контексте
        loop.aboutPerson(id -> settings.current().trustLedgerEnabled() ? mem.trust().aboutPerson(id) : "");
        // разговор помнит, откуда в него попали сообщения: дневник получает
        // строжайшую метку из затронутых чатов, и чужая личка не становится общей
        loop.chatOrigin(this::originOfChat);
        tools.onChatEntered(chat -> loop.noteOrigin(originOf(chat)));
        // память режет выдачу по тому, кому она отвечает сейчас, — в коде, а не в
        // промпте: просить чужой секрет у модели можно теми же словами, что и свой
        loop.trustOf(mem.trust()::levelOf);
        loop.onGreetingDelivered(notification -> {
            if (notification.greetingKind() != null && goodnights != null) {
                goodnights.markSent(notification.greetingKind(), notification.personId());
            }
        });
        DiaryMemory diaryMemory = new DiaryMemory(mem.diary(), llm,
                config.diaryInjectionMaxLength(), config.diaryMinRelatedness());
        loop.memory(diaryMemory);
        DiaryWriter writer = new DiaryWriter(
                mem.diary(), llm, prompts.lazy("diary_save.md"), config.diaryPlagiarismThreshold());
        pending = new ru.rainedev.raine.memory.PendingConversations(config.diaryDir().resolveSibling("pending"));
        // разговор не выбрасываем, а переносим в долгую память
        rememberConversation = why -> {
            if (loop.context().isEmpty()) {
                return;
            }
            log.info("{} — переношу разговор в дневник", why);
            // заметки о себе дожили до переноса: записываются вместе с дневником
            var taken = mem.traitSignals().drain();
            try {
                // сначала средняя память: ей нужен ещё не урезанный разговор
                mem.workingMemory().update(prompts.system(""), loop.context());
                var saved = writer.saveStrict(prompts.system(""), loop.context(), taken, loop.contextOrigin());
                if (saved.isEmpty() && !taken.isEmpty()) {
                    mem.traitSignals().requeue(taken);
                }
            } catch (RuntimeException e) {
                if (!taken.isEmpty()) {
                    mem.traitSignals().requeue(taken);
                }
                // чаще всего это оборванная сеть на остановке: пересказ делает
                // модель, а её нет. Разговор откладывается сырым и разбирается
                // при следующем запуске — потерять целый день из-за связи нельзя
                log.error("Не удалось сохранить память — откладываю разговор", e);
                pending.keep(loop.context(), loop.contextOrigin());
            }
            loop.clearContext();
            diaryMemory.forget();
            mem.diary().reload();
        };
        loop.onContextOverflow(() -> rememberConversation.accept("Контекст переполнен"));
        // и при остановке: историю мутирует поток цикла, и сохранять её должен
        // он же, а не тот, кто торопит закрытие
        loop.onLoopStopped(() -> rememberConversation.accept("Останавливаюсь"));
        // контекст выброшен — снимки чатов начинают печатать историю заново,
        // иначе новые уведомления приходят в пустой разговор без старых сообщений
        loop.onContextCleared(() -> {
            media.screen().forgetShown();
            // наводки владельца живут ровно сколько разговор: с новым контекстом
            // старые ссылки права писать первой больше не дают
            tools.leads().clear();
            // полка догоняет то, что она сохранила и открыла за разговор.
            // В сторонней нити и без зрения: сброс контекста не имеет права
            // ждать, пока перебирают паки
            if (config.behaviour().stickers()) {
                Thread.ofVirtual().name("rin-shelf").start(tools.stickers()::refresh);
            }
        });

        // ход закончен — выходим из чатов, в которые заходили
        loop.onNotificationDone(done -> tools.closeOpened());
        loop.onNotificationFailed((notification, failure) ->
                pending.keepFailure(notification.text(), loop.context(), String.valueOf(failure.getMessage())));
        // потерянное уведомление не должно оставлять чат прочитанным: без отметки
        // догон при следующем запуске его не найдёт
        loop.backToUnread(router::backToUnread);

        rest = new Rest(random);
        loop.rest(rest);
        return new LoopMemory(diaryMemory, writer);
    }

    private void configureLiveAndNight(Prompts prompts, LlmClient llm, OwnerReports reports,
                                       MediaAndTools media, MemoryBundle mem, LoopMemory loopMem) {
        var lastChannelPostCooldown = new java.util.concurrent.atomic.AtomicInteger(
                config.channelPostCooldownSeconds());
        // всё, что можно поменять, не перезапуская бота
        settings = new ru.rainedev.raine.config.LiveConfig(Config.defaultFile(), config)
                .onChange(fresh -> {
                    var circle = Lockdown.Mode.of(fresh.lockdown());
                    if (circle != lockdown.mode() || fresh.lockdownAllowChannels() != lockdown.allowsChannels()) {
                        log.info("Круг общения теперь: {}{}", describe(circle),
                                fresh.lockdownAllowChannels() ? ", каналы читаю" : ", каналы не читаю");
                    }
                    tools.behaviour(fresh.behaviour());
                    int channelCooldown = fresh.channelPostCooldownSeconds();
                    tools.channelPostCooldown(java.time.Duration.ofSeconds(channelCooldown));
                    if (lastChannelPostCooldown.getAndSet(channelCooldown) != channelCooldown) {
                        log.info("Пауза между постами в канал теперь: {} с", channelCooldown);
                    }
                    rest.dayNaps(fresh.behaviour().dayNaps());
                    lockdown.mode(circle);
                    lockdown.allowChannels(fresh.lockdownAllowChannels());
                    media.antiRepeat().limits(fresh.repeat());
                    loopMem.diaryMemory().limits(fresh.diaryInjectionMaxLength(), fresh.diaryMinRelatedness());
                    mem.recall().limits(fresh.diaryMinRelatedness());
                    ru.rainedev.raine.llm.Transcript.enabled(fresh.llmTranscript());
                    // тумблеры снимаются на ходу: инструмент появляется в наборе
                    // или исчезает из него, вместо просьбы «не пользуйся»
                    switchTool(mem.always(), fresh.characterGrowthEnabled(), "record_trait_signal",
                            tools::recordTraitSignal, "Рост личности");
                    switchTool(mem.always(), fresh.trustLedgerEnabled(), "note_trust", mem.trust()::tool,
                            "Счёт доверия");
                });

        router.attach(new IncomingRouter.Wiring(
                telegram, lockdown, actions, tools, ownChannel, loop, rest, settings));

        if (config.night().enabled()) {
            var night = new ru.rainedev.raine.core.NightSleep(
                    config.night().bedtimeFrom(), config.night().bedtimeTo(),
                    config.night().wakeFrom(), config.night().wakeTo(),
                    java.time.Clock.systemDefaultZone(), random);
            rest.night(night);
            log.info("Сегодня ложится около {}, встаёт около {}",
                    night.bedtime().toLocalTime().withSecond(0), night.wakeTime().toLocalTime().withSecond(0));

            // сон по-человечески: живой разговор откладывает ночь, а отбой и подъём
            // отмечаются парой слов тем, кто особенно близок
            goodnights = new ru.rainedev.raine.core.Goodnights(
                    mem.trust(), config.ownerId(), config.character().papikName(), random);
            rest.aliveTalk(loop::talkAlive);
            rest.leavingForNight(reports::goodnightsAtBedtime);
            rest.seenMorning(reports::goodnightsAtMorning);
        }

        rest.duringNight((duration, wokeUp) -> {
            Config fresh = settings.current();
            if (fresh.sleepConsolidation()) {
                var limits = fresh.consolidation();
                var bounded = new ru.rainedev.raine.memory.SleepConsolidation(
                        mem.diary(), llm, prompts.lazy("sleep_consolidator.md"),
                        config.diaryDir().resolve("archive"), fresh.diaryConsolidationBudget(), random,
                        limits.maxRequests(), limits.maxTokens());
                bounded.run(duration.compareTo(java.time.Duration.ofMinutes(limits.minutes())) < 0
                        ? duration : java.time.Duration.ofMinutes(limits.minutes()),
                        () -> wokeUp.getAsBoolean() || !settings.current().sleepConsolidation());
            }
            // рост личности — отдельная ветка рядом с пересмотром, но не внутри
            // него: у неё свой проход и свой тумблер, ни от чего другого не зависит
            if (fresh.characterGrowthEnabled()) {
                growth.pass(() -> wokeUp.getAsBoolean() || !settings.current().characterGrowthEnabled());
            }
            // стикеры досматривают той же ночью: днём на это нет времени,
            // а ночью тот же просмотр ничего не срывает
            if (fresh.behaviour().stickers() && fresh.stickerWarmup().enabled()) {
                tools.stickers().warmPacks(fresh.stickerWarmup().limit(),
                        () -> wokeUp.getAsBoolean() || !settings.current().stickerWarmup().enabled());
            }
        });
        log.info("Пересмотр памяти во сне: {}", config.sleepConsolidation() ? "включён" : "выключен");
        log.info("Рост личности: {}", config.characterGrowthEnabled() ? "включён" : "выключен");
        log.info("Ночной досмотр стикеров: {}", config.stickerWarmup().enabled()
                ? "до %d стикеров за ночь".formatted(config.stickerWarmup().limit())
                : "выключен");
        log.info("Счёт доверия: {}", config.trustLedgerEnabled() ? "ведётся" : "не ведётся");
    }

    private void startImpulsesAndWorkers(Prompts prompts, LlmClient llm,
                                         MediaAndTools media, MemoryBundle mem, LoopMemory loopMem) {
        // порыв адресован владельцу, поэтому его личка открывается на шаге 0:
        // отправка и реакция доступны сразу, как и молчание. Набор собирается
        // заново на каждый порыв — цикл раскрывает его инструментами чата, и
        // один общий набор на весь день закрыл бы автооткрытие после первого раза
        var createdSpontaneity = new Spontaneity(
                loop, mem.diary(), this::ownerChatTools, config.ownerId(), random);
        createdSpontaneity.asleepWhen(rest::isResting);
        spontaneity = createdSpontaneity;
        settings.onChange(fresh -> createdSpontaneity.chance(fresh.spontaneityChance()));
        tools.actingOnImpulse(createdSpontaneity::isActing);
        createdSpontaneity.start();
        // порыв публикации живёт отдельным запросом: он не читает переписку
        // с владельцем и не пишет в неё, поэтому контекст разговора остаётся целым
        var createdChannel = new ChannelImpulse(llm,
                () -> prompts.system(around.asPromptSuffix()
                        + mem.workingMemory().asPromptSuffix(new ru.rainedev.raine.memory.Audience(
                                ownChannel.chatId(), 0, false))),
                random);
        createdChannel.channel(ownChannel.chatId());
        channelImpulse = createdChannel;
        settings.onChange(fresh -> createdChannel.frequency(fresh.channelPost()));
        // переписка жива — пост в канал подождёт: он не ответ, а отдельный голос
        createdChannel.blockedWhen(() -> rest.isResting()
                || !config.channelsPostingEnabled()
                || loop.talkedRecently());
        createdChannel.recentPosts(this::herRecentPosts);
        // лента, показанная модели, заодно попадает в память повторов: канал
        // могли с запуска ни разу не открыть, а сравнение с пустой памятью не спасает
        createdChannel.seeding(posts -> tools.seedChannelMemory(ownChannel.chatId(), posts));
        createdChannel.publishWith((chatId, post) -> tools.publishToOwnChannel(chatId, post));
        createdChannel.start();
        settings.watch();
        // холостой порыв не должен ни тратить воспоминания, ни помечать снимки
        // чатов как показанные
        loop.idleImpulseSnapshot(() -> {
            var injected = loopMem.diaryMemory().markInjected();
            var shown = media.screen().markShown();
            return () -> {
                loopMem.diaryMemory().restoreInjected(injected);
                media.screen().restoreShown(shown);
            };
        });

        // «в сети» держится только пока она занята перепиской: остальное время
        // и весь сон её видно офлайн, как любого человека
        loop.onIdle(() -> actions.setOnline(false));
        rest.onStateChange(resting -> actions.setOnline(false));

        brain = Thread.ofVirtual().name("rin-brain").start(loop::run);
        Thread.ofVirtual().name("rin-catchup").start(router::catchUpOnUnread);
        Thread.ofVirtual().name("rin-pending").start(() -> rememberPending(pending, loopMem.writer(), prompts.system("")));
        // избранное прогревается в фоне: без этого первый стикер в разговоре
        // стоит ей трёх обращений к модели, а после рестарта — отказа реестра
        if (config.behaviour().stickers()) {
            Thread.ofVirtual().name("rin-stickers").start(this::warmUpStickers);
        }
        // недельное лежит для глаз, но папка не должна расти вечно
        pending.pruneFailures(java.time.Duration.ofDays(7));
        // то же про дампы ответов, описания картинок и расшифровки: они нужны для
        // разбора вчерашнего ответа, дальше — только место занимают
        sweeper = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().name("rin-sweep").factory());
        sweeper.scheduleAtFixedRate(this::sweepTempFiles, 0, 1, TimeUnit.DAYS);
        // отказ сам не переигрывается: эти файлы нужны для контекста разговора.
        // Чат, оставленный без ответа, при этом снова числится непрочитанным, и
        // его найдёт догон при запуске
        int owed = pending.unanswered().size();
        if (owed > 0) {
            log.warn("С прошлого сбоя без ответа осталось {} уведомл. — data/pending/failed-notifications", owed);
        }
        log.info("Запущена от имени {} (id {})", config.character().name(), telegram.myId());
    }

    /**
     * Один проход по папкам со сроком. Исключение глушится намеренно:
     * планировщик больше не зовёт задачу, которой однажды не повезло, и уборка
     * пропала бы до самого перезапуска — молча, ровно тогда, когда она нужнее.
     */
    private void sweepTempFiles() {
        try {
            Retention.pruneAll(Retention.targets(settings == null ? config : settings.current()),
                    Retention.AGE);
        } catch (RuntimeException e) {
            log.warn("Уборка временных файлов не удалась: {}", e.getMessage());
        }
    }

    /**
     * Реестр своих стикеров и их описания — один раз на запуск и в фоне. Смысл
     * платить зрением заранее: без прогревки первый стикер в разговоре стоит
     * трёх обращений к модели, а после рестарта — ещё и отказа «ты такого не
     * видела».
     */
    private void warmUpStickers() {
        try {
            log.info("Избранных стикеров прогрето: {}", tools.stickers().warmUp());
        } catch (RuntimeException e) {
            log.warn("Стикеры не прогреты: {} — разговор разберётся без них", e.getMessage());
        }
    }

    /**
     * Отложенное сетью досказывается при первой возможности — не мешая запуску
     * и не задерживая ответ. Сети нет и сейчас — пусть лежит дальше: лучше
     * пересказать завтра, чем выбросить сегодня.
     * <p>
     * Отказ же фильтр-политики к «завтра» не относится: тот же текст даёт тот
     * же вердикт. Такой разговор убирается в карантин, а очередь идёт дальше,
     * иначе один невозвратимый файл стоит и памяти остальных, и полного
     * контекста токенов при каждом запуске.
     * <p>
     * Виден для проверок: чем заканчивается каждый файл очереди, надо уметь
     * увидеть без запуска Telegram.
     */
    static void rememberPending(ru.rainedev.raine.memory.PendingConversations pending,
                                DiaryWriter writer, String systemPrompt) {
        for (java.nio.file.Path file : pending.waiting()) {
            var restored = pending.read(file);
            if (restored.conversation().isEmpty()) {
                log.warn("Отложенный разговор {} пуст или повреждён — оставляю для проверки", file.getFileName());
                continue;
            }
            try {
                // метка источника лежит в самом дампе: без неё дневник,
                // дозаписанный после обрыва, стал бы общим
                int saved = writer.saveStrict(systemPrompt, restored.conversation(),
                        List.of(), restored.origin()).size();
                pending.done(file);
                log.info("Отложенный разговор {} пересказан, записей: {}", file.getFileName(), saved);
            } catch (DiaryWriter.NotRetellable e) {
                pending.quarantine(file);
                log.warn("Отложенный разговор {} не пересказывается ({}) — убран из очереди",
                        file.getFileName(), e.getMessage());
            } catch (RuntimeException e) {
                log.warn("Отложенный разговор {} пока не пересказать: {}", file.getFileName(), e.getMessage());
                return;   // связи по-прежнему нет, остальные ждут своей очереди
            }
        }
    }

    /**
     * Откуда и насколько закрыто событие из переписки. Личка владельца
     * определяется по идентификатору, без запроса к Telegram: самая строгая
     * метка не должна зависеть от того, ответил ли клиент. Остальное не
     * определилось — считаем чужой личкой: так запись не достанется случайным
     * людям, а владелец видит всё.
     */
    private Origin originOfChat(long chatId) {
        if (lockdown.isOwner(chatId)) {
            return new Origin(chatId, Source.OWNER_DM);
        }
        try {
            return originOf(telegram.chatCached(chatId));
        } catch (RuntimeException e) {
            log.debug("Чат {} для метки источника не определился: {}", chatId, e.getMessage());
            return new Origin(chatId, Source.PRIVATE_DM);
        }
    }

    /** То, что владелец написал в общий чат, секретом его лички не является. */
    private Origin originOf(TdApi.Chat chat) {
        return new Origin(chat.id, Source.of(ChatKind.of(chat), lockdown.isOwner(chat)));
    }

    /**
     * Набор инструментов с текущими правами на действия.
     * <p>
     * Права в набор кладут сразу, одним и тем же выражением: иначе в режиме только
     * чтения mutating-инструмент успевает в набор попасть, и запрет держится
     * только на слиянии с постоянным набором — на шаг позже, чем должен.
     */
    private Toolbox newToolbox() {
        return new Toolbox().actionsAllowed(!config.readOnly());
    }

    /**
     * Набор порыва: один только инструмент открытия лички владельца. Открытие
     * цикл выполняет сам и приносит с собой снимок чата и инструменты переписки
     * — поэтому на каждый порыв он должен быть новый.
     */
    private Toolbox ownerChatTools() {
        Toolbox chat = newToolbox();
        if (config.ownerId() > 0) {
            chat.add(tools.open(config.ownerId()));
        }
        return chat;
    }

    /**
     * Свой канал из настройки: либо номер чата, либо имя — «@name» или «t.me/name».
     * Пустая строка и неразрешимое имя означают «канала нет»: молчание честнее,
     * чем пост в чужой чат по опечатке в настройке.
     */
    private OwnChannel resolveOwnChannel() {
        String raw = config.ownChannel() == null ? "" : config.ownChannel().strip();
        if (raw.isEmpty()) {
            return OwnChannel.NONE;
        }
        String username = ru.rainedev.raine.phone.TmeLink.username(raw).orElse("");
        try {
            if (username.isEmpty() && raw.matches("-?\\d+")) {
                long chatId = Long.parseLong(raw);
                TdApi.Chat chat = telegram.chatCached(chatId);
                return channelOf(chat, chatId, "");
            }
            if (username.isEmpty()) {
                log.warn("Настройка own_channel не разобрана: «{}» — канала нет", raw);
                return OwnChannel.NONE;
            }
            return telegram.publicObject(username)
                    .map(object -> channelOf(object.chat(), object.chat().id, username))
                    .orElseGet(() -> {
                        log.warn("Канал «{}» из own_channel не найден — канала нет", username);
                        return OwnChannel.NONE;
                    });
        } catch (RuntimeException e) {
            log.warn("Свой канал «{}» не разобрался: {}", raw, ru.rainedev.raine.core.ErrorNote.of(e.getMessage()));
            return OwnChannel.NONE;
        }
    }

    /** Настройка обещает канал; группа или личка под этим номером — ошибка в настройке. */
    private OwnChannel channelOf(TdApi.Chat chat, long chatId, String username) {
        if (chat == null || chat.id != chatId
                || ru.rainedev.raine.phone.ChatKind.of(chat) != ru.rainedev.raine.phone.ChatKind.CHANNEL) {
            log.warn("Чат {} не канал — own_channel игнорируется", chatId);
            return OwnChannel.NONE;
        }
        if (config.channelsPostingEnabled() && !telegram.canPostInChannel(chatId)) {
            log.warn("В своём канале {} нет права canPostMessages — публикация будет недоступна до выдачи прав", chatId);
        }
        return new OwnChannel(chatId, chat.title == null ? "" : chat.title, username);
    }

    /** Последние посты своего канала словами: список чистит и режет сам порыв. */
    private List<String> herRecentPosts() {
        if (!ownChannel.isSet()) {
            return List.of();
        }
        try {
            return telegram.history(ownChannel.chatId(), 4).stream()
                    .map(message -> ru.rainedev.raine.phone.MessageContent.describe(message.content).strip())
                    .filter(text -> !text.isBlank())
                    .toList();
        } catch (RuntimeException e) {
            // лента недоступна — порыв всё равно состоится: пост в канал не из
            // списка складывается
            log.debug("Прежние посты своего канала не прочитались: {}", e.getMessage());
            return List.of();
        }
    }



    /** Последняя реплика в контексте — чтобы подагент искал по делу, а не вообще. */
    private String currentSituation() {
        var context = loop.context();
        return context.isEmpty() ? "" : String.valueOf(context.getLast().content());
    }

    static long noticeDelayMillis(IncomingRouter.NoticeLane lane, int ownerSeconds, int otherMin, int otherMax,
                                  java.util.random.RandomGenerator random) {
        return IncomingRouter.noticeDelayMillis(lane, ownerSeconds, otherMin, otherMax, random);
    }

    static boolean stillUnanswered(TdApi.Chat chat) {
        return IncomingRouter.stillUnanswered(chat);
    }

    static boolean awaitsAnswer(TdApi.Chat chat) {
        return IncomingRouter.awaitsAnswer(chat);
    }

    /**
     * Тумблер снимается на ходу: инструмент появляется в наборе или исчезает
     * из него. Просьба «не пользуйся» в промпте стоит токенов и не держит.
     */
    private void switchTool(Toolbox available, boolean on, String name,
                            java.util.function.Supplier<ru.rainedev.raine.core.Tool> tool, String label) {
        boolean there = available.names().contains(name);
        if (on == there) {
            return;
        }
        log.info("{} теперь: {}", label, on ? "включён" : "выключен");
        if (on) {
            available.add(tool.get());
        } else {
            available.remove(name);
        }
    }

    private static String describe(Lockdown.Mode mode) {
        return switch (mode) {
            case NONE -> "все";
            case CONTACTS_ONLY -> "только контакты";
            case OWNER_ONLY -> "только владелец";
        };
    }

    private static String describe(StoryAudience audience) {
        return switch (audience) {
            case EVERYONE -> "всем";
            case CLOSE_FRIENDS -> "ближнему кругу";
            case CONTACTS -> "только контактам";
        };
    }

    /** Выполняет закрытие ровно один раз; параллельные вызывающие ждут его завершения. */
    static final class CloseGate {
        private final AtomicBoolean closing = new AtomicBoolean();
        private final CountDownLatch closed = new CountDownLatch(1);
        private volatile Thread closer;

        boolean isClosing() {
            return closing.get();
        }

        void runOnce(Runnable action) {
            if (!closing.compareAndSet(false, true)) {
                if (Thread.currentThread() == closer) {
                    return;   // повторный вход того же потока не должен блокировать сам себя
                }
                try {
                    closed.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            closer = Thread.currentThread();
            try {
                action.run();
            } finally {
                closed.countDown();
            }
        }
    }

    static void triggerFatalStop(AtomicBoolean triggered, Runnable stopAction) {
        if (!triggered.compareAndSet(false, true)) {
            return;
        }
        // остановка не должна ждать саму себя в потоке rin-brain
        Thread.ofVirtual().name("rin-fatal-stop").start(stopAction);
    }

    /** Остановка по непоправимой причине: разбудить main, чтобы процесс завершился. */
    private void stopEverything() {
        try {
            close();
        } catch (Exception e) {
            log.warn("При остановке что-то пошло не так", e);
        }
    }

    /**
     * Остановка по-человечески: начатый ход доводится до конца, а всё сказанное
     * за сеанс уходит в память. Оборвать посреди хода — значит потерять разговор
     * целиком: он живёт в оперативной памяти до самой записи в дневник.
     */
    @Override
    public void close() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Exception> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        closeGate.runOnce(() -> {
            log.info("Останавливаюсь. Дайте время сохранить разговор");

            if (settings != null) {
                settings.close();
            }
            if (sweeper != null) {
                sweeper.shutdownNow();
            }
            if (spontaneity != null) {
                spontaneity.close();   // новых порывов не заводим
            }
            if (channelImpulse != null) {
                channelImpulse.close();
            }
            // недоданные уведомления не догоняем: чат остаётся непрочитанным, и его
            // найдёт догон при следующем запуске
            router.closeNotices();
            if (loop != null) {
                loop.stop();
                if (!loop.awaitStopped(SHUTDOWN_GRACE)) {
                    // поток цикла ещё доделывает ход: лезть в его историю из этого
                    // потока нельзя, и разговор подождёт столько, сколько ему нужно
                    log.warn("Ход не успел закончиться за {} — память перенесёт сам цикл", SHUTDOWN_GRACE);
                }
            }
            // прощаемся с Telegram, только если он ещё слушает: он закрывается сам
            // и своим чередом, а вызов в закрывающийся клиент повисает надолго
            if (!router.isTelegramClosing()) {
                if (tools != null) {
                    tools.closeOpened();   // выходим из чатов, а не бросаем их открытыми
                }
                if (actions != null) {
                    actions.setOnline(false);
                }
            } else {
                log.debug("Telegram уже закрывается — прощаться через него не буду");
            }
            if (brain != null) {
                brain.interrupt();
            }
            // если Telegram закрывается сам, ждать от него подтверждения бессмысленно:
            // ответа не будет, а ожидание длится полторы минуты на пустом месте
            if (router.isTelegramClosing()) {
                log.debug("Telegram закрывается сам — подтверждения не жду");
            } else {
                try {
                    client.close();
                } catch (RuntimeException e) {
                    log.debug("Telegram закрылся не попрощавшись: {}", e.getClass().getSimpleName());
                } catch (Exception e) {
                    failure.set(e);
                    return;
                }
            }
            log.info("Всё сохранено, до встречи");
        });
        if (failure.get() != null) {
            throw failure.get();
        }
    }
}
