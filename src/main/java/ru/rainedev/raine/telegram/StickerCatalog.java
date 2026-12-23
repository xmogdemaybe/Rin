package ru.rainedev.raine.telegram;

import it.tdlight.jni.TdApi;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class StickerCatalog {

    @FunctionalInterface
    interface Requester {
        <T extends TdApi.Object> T ask(TdApi.Function<T> request);
    }

    record StoredSticker(int fileId, String remoteId, String emoji, int width, int height) {}

    static final int MAX_STICKER_FILES = 4096;
    static final int MAX_PACK_NAMES = 1024;

    private static final Logger log = LoggerFactory.getLogger(StickerCatalog.class);

    private final Requester requester;

    private final Map<Long, StoredSticker> stickerFiles;

    /** Номера паков, уже переведённые в короткие имена. */
    private final Map<Long, String> packNames;

    StickerCatalog(Requester requester) {
        this(requester, MAX_STICKER_FILES, MAX_PACK_NAMES);
    }

    StickerCatalog(Requester requester, int maxStickers, int maxPacks) {
        if (maxStickers <= 0 || maxPacks <= 0) {
            throw new IllegalArgumentException("Лимиты кэша должны быть положительными");
        }
        this.requester = requester;
        this.stickerFiles = boundedLru(maxStickers);
        this.packNames = boundedLru(maxPacks);
    }

    private static <K, V> Map<K, V> boundedLru(int maxEntries) {
        return Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > maxEntries;
            }
        });
    }

    private <T extends TdApi.Object> T ask(TdApi.Function<T> request) {
        return requester.ask(request);
    }

    void rememberSticker(TdApi.Sticker sticker) {
        if (sticker == null || sticker.sticker == null) {
            return;
        }
        String remote = sticker.sticker.remote == null ? "" : sticker.sticker.remote.id;
        stickerFiles.put(sticker.id, new StoredSticker(sticker.sticker.id, remote,
                sticker.emoji == null ? "" : sticker.emoji, sticker.width, sticker.height));
    }

    /** @return что известно про стикер или пусто, если такой не попадался */
    Optional<StoredSticker> sticker(long stickerId) {
        return Optional.ofNullable(stickerFiles.get(stickerId));
    }

    /**
     * Пак целиком по короткому имени — тому, что стоит в ссылке
     * {@code t.me/addstickers/<имя>}. Стикеры пака запоминаются: без этого
     * их нельзя ни отправить, ни забрать себе поштучно.
     */
    Optional<TdApi.StickerSet> stickerSet(String nameOrLink) {
        String name = stickerSetName(nameOrLink);
        if (name.isEmpty()) {
            return Optional.empty();
        }
        try {
            TdApi.SearchStickerSet request = new TdApi.SearchStickerSet();
            request.name = name;
            TdApi.StickerSet set = ask(request);
            for (TdApi.Sticker sticker : set.stickers) {
                rememberSticker(sticker);
            }
            // память об имени наполняется бесплатно: тот, кто открыл пак, уже
            // знает, как зовётся каждый его стикер
            packNames.put(set.id, set.name == null ? "" : set.name);
            return Optional.of(set);
        } catch (RuntimeException e) {
            log.debug("Пак {} не нашёлся: {}", name, e.getMessage());
            return Optional.empty();
        }
    }

    /** Короткое имя пака по его номеру — то, чем зовут {@code sticker_pack}. */
    String packName(long setId) {
        return packName(packNames, setId, id -> {
            TdApi.GetStickerSet request = new TdApi.GetStickerSet();
            request.setId = id;
            String name = ask(request).name;
            return Optional.of(name == null ? "" : name);
        });
    }

    /**
     * Имя пака по его номеру — то, чем открывают {@code sticker_pack}.
     * <p>
     * Пустой результат тоже попадает в память: стикер из удалённого или чужого
     * пака прилетает в историю снова и снова, а повторять один и тот же вопрос
     * Telegram ни к чему.
     */
    static String packName(Map<Long, String> memo, long setId,
                           java.util.function.Function<Long, Optional<String>> ask) {
        if (setId == 0) {
            return "";   // стикер без пака: спрашивать не о чем
        }
        String known = memo.get(setId);
        if (known != null) {
            return known;
        }
        String found = "";
        try {
            found = ask.apply(setId).orElse("");
        } catch (RuntimeException e) {
            log.debug("Пак {} не отозвался: {}", setId, e.getMessage());
        }
        if (found.isEmpty()) {
            String existing = memo.putIfAbsent(setId, "");
            return existing != null ? existing : "";
        }
        memo.put(setId, found);
        return found;
    }

    /**
     * Поставить пак себе. Без этого он живёт только до перезапуска и не виден
     * в самом Telegram — а стикеры из неустановленного пака человек не пришлёт.
     */
    void installStickerSet(long setId) {
        TdApi.ChangeStickerSet request = new TdApi.ChangeStickerSet();
        request.setId = setId;
        request.isInstalled = true;
        ask(request);
    }

    /** Свои паки: по ним видно, из чего вообще есть что выбрать. */
    List<TdApi.StickerSetInfo> stickerSets() {
        try {
            TdApi.GetInstalledStickerSets request = new TdApi.GetInstalledStickerSets();
            request.stickerType = new TdApi.StickerTypeRegular();
            List<TdApi.StickerSetInfo> sets = List.of(ask(request).sets);
            // имена установленных паков известны из этого же ответа: пока они
            // в памяти, стикер из любого из них не стоит ни одного запроса
            for (TdApi.StickerSetInfo set : sets) {
                packNames.put(set.id, set.name == null ? "" : set.name);
            }
            return sets;
        } catch (RuntimeException e) {
            log.debug("Установленные паки недоступны: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Имя пака модель приносит как придётся: ссылкой, ссылкой без схемы,
     * с собачкой или просто именем. Telegram же понимает только короткое имя.
     */
    static String stickerSetName(String nameOrLink) {
        if (nameOrLink == null) {
            return "";
        }
        String name = nameOrLink.strip();
        int addstickers = name.lastIndexOf("addstickers/");
        if (addstickers >= 0) {
            name = name.substring(addstickers + "addstickers/".length());
        }
        // хвост ссылки вроде ?single и обрамление из скобок или кавычек
        int query = name.indexOf('?');
        if (query >= 0) {
            name = name.substring(0, query);
        }
        return name.replace("@", "").replace("/", "").strip();
    }

    /** Сохранённые и недавние стикеры — то, чем она реально пользуется. */
    List<TdApi.Sticker> savedStickers(int limit) {
        List<TdApi.Sticker> result = new ArrayList<>();
        try {
            result.addAll(List.of(ask(new TdApi.GetFavoriteStickers()).stickers));
        } catch (RuntimeException e) {
            log.debug("Избранные стикеры недоступны: {}", e.getMessage());
        }
        try {
            TdApi.GetRecentStickers recent = new TdApi.GetRecentStickers();
            for (TdApi.Sticker sticker : ask(recent).stickers) {
                if (result.stream().noneMatch(known -> known.id == sticker.id)) {
                    result.add(sticker);
                }
            }
        } catch (RuntimeException e) {
            log.debug("Недавние стикеры недоступны: {}", e.getMessage());
        }
        result.forEach(this::rememberSticker);
        return result.size() > limit ? result.subList(0, limit) : result;
    }
}
