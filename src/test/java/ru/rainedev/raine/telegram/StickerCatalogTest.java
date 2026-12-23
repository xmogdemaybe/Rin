package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.tdlight.jni.TdApi;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StickerCatalogTest {

    @Test
    void stickerFilesEvictsLeastRecentlyUsed() {
        StickerCatalog catalog = new StickerCatalog(noRequests(), 2, 2);

        catalog.rememberSticker(sticker(101L));
        catalog.rememberSticker(sticker(102L));
        // Обновляем давность A, чтобы при добавлении C вытеснился именно B
        assertTrue(catalog.sticker(101L).isPresent());

        catalog.rememberSticker(sticker(103L));

        assertTrue(catalog.sticker(102L).isEmpty(), "менее свежий стикер B должен быть вытеснен");
        assertTrue(catalog.sticker(101L).isPresent(), "стикер A должен остаться после обращения");
        assertTrue(catalog.sticker(103L).isPresent(), "новый стикер C должен быть в кэше");
    }

    @Test
    void packNamesEvictsLeastRecentlyUsed() {
        Map<Long, AtomicInteger> calls = new ConcurrentHashMap<>();
        StickerCatalog catalog = new StickerCatalog(packRequester(calls, id -> "pack-" + id), 2, 2);

        assertEquals("pack-1", catalog.packName(1L));
        assertEquals("pack-2", catalog.packName(2L));
        // Повторное чтение пака 1 обновляет его позицию в LRU без запроса к TDLib
        assertEquals("pack-1", catalog.packName(1L));
        assertEquals(1, calls.get(1L).get());

        assertEquals("pack-3", catalog.packName(3L));

        assertEquals("pack-1", catalog.packName(1L));
        assertEquals(1, calls.get(1L).get(), "пак 1 должен остаться в кэше без повторного запроса");

        assertEquals("pack-2", catalog.packName(2L));
        assertEquals(2, calls.get(2L).get(), "вытесненный пак 2 должен запрашиваться заново");
    }

    @Test
    void negativePackNameCacheIsPreservedAndEvictable() {
        Map<Long, AtomicInteger> calls = new ConcurrentHashMap<>();
        StickerCatalog catalog = new StickerCatalog(packRequester(calls, id -> {
            if (id == 1L) {
                throw new IllegalStateException("стикерсет недоступен");
            }
            return "pack-" + id;
        }), 2, 2);

        assertEquals("", catalog.packName(1L));
        assertEquals("", catalog.packName(1L));
        assertEquals(1, calls.get(1L).get(), "негативный результат должен кэшироваться");

        assertEquals("pack-2", catalog.packName(2L));
        assertEquals("pack-3", catalog.packName(3L));

        assertEquals("", catalog.packName(1L));
        assertEquals(2, calls.get(1L).get(), "негативная запись должна вытесняться по LRU");
    }

    @Test
    void packNameRequestDoesNotBlockOtherCacheAccess() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Map<Long, AtomicInteger> calls = new ConcurrentHashMap<>();

        StickerCatalog.Requester requester = new StickerCatalog.Requester() {
            @Override
            @SuppressWarnings("unchecked")
            public <T extends TdApi.Object> T ask(TdApi.Function<T> request) {
                TdApi.GetStickerSet get = (TdApi.GetStickerSet) request;
                calls.computeIfAbsent(get.setId, k -> new AtomicInteger()).incrementAndGet();
                if (get.setId == 99L) {
                    entered.countDown();
                    try {
                        assertTrue(release.await(5, TimeUnit.SECONDS), "ожидание снятия блокировки");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                }
                TdApi.StickerSet set = new TdApi.StickerSet();
                set.id = get.setId;
                set.name = "pack-" + get.setId;
                return (T) set;
            }
        };

        StickerCatalog catalog = new StickerCatalog(requester, 16, 16);
        catalog.rememberSticker(sticker(10L));
        assertEquals("pack-1", catalog.packName(1L));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> blockedLookup = pool.submit(() -> catalog.packName(99L));
            assertTrue(entered.await(5, TimeUnit.SECONDS), "запрос пака 99 должен войти в Requester");

            assertTrue(catalog.sticker(10L).isPresent());
            catalog.rememberSticker(sticker(20L));
            assertTrue(catalog.sticker(20L).isPresent());
            assertEquals("pack-1", catalog.packName(1L));
            assertEquals(1, calls.get(1L).get());

            release.countDown();
            assertEquals("pack-99", blockedLookup.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentAccessUnderSmallCapsThrowsNoExceptions() throws Exception {
        int threads = 4;
        int iterations = 250;
        StickerCatalog catalog = new StickerCatalog(new StickerCatalog.Requester() {
            @Override
            @SuppressWarnings("unchecked")
            public <T extends TdApi.Object> T ask(TdApi.Function<T> request) {
                TdApi.GetStickerSet get = (TdApi.GetStickerSet) request;
                if (get.setId % 7 == 0) {
                    throw new RuntimeException("нет пака");
                }
                TdApi.StickerSet set = new TdApi.StickerSet();
                set.id = get.setId;
                set.name = "p-" + get.setId;
                return (T) set;
            }
        }, 16, 16);

        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int worker = t;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    for (int i = 0; i < iterations; i++) {
                        long stickerId = 1L + ((worker * 31L + i) % 64);
                        long packId = 1L + ((worker * 17L + i) % 64);
                        catalog.rememberSticker(sticker(stickerId));
                        catalog.sticker(stickerId);
                        assertNotNull(catalog.packName(packId));
                    }
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void failedPackLookupDoesNotOverwriteConcurrentlyCachedName() {
        Map<Long, String> emptyResultMemo = Collections.synchronizedMap(new LinkedHashMap<>());
        String fromEmpty = StickerCatalog.packName(emptyResultMemo, 42L, id -> {
            emptyResultMemo.put(id, "real_pack");
            return Optional.empty();
        });
        assertEquals("real_pack", fromEmpty);
        assertEquals("real_pack", emptyResultMemo.get(42L));

        Map<Long, String> throwingMemo = Collections.synchronizedMap(new LinkedHashMap<>());
        String fromError = StickerCatalog.packName(throwingMemo, 42L, id -> {
            throwingMemo.put(id, "real_pack");
            throw new RuntimeException("временный сбой");
        });
        assertEquals("real_pack", fromError);
        assertEquals("real_pack", throwingMemo.get(42L));
    }

    @Test
    void constructorRejectsNonPositiveCaps() {
        assertThrows(IllegalArgumentException.class, () -> new StickerCatalog(noRequests(), 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new StickerCatalog(noRequests(), 1, 0));
        assertThrows(IllegalArgumentException.class, () -> new StickerCatalog(noRequests(), -1, 1));
    }

    private static StickerCatalog.Requester noRequests() {
        return new StickerCatalog.Requester() {
            @Override
            public <T extends TdApi.Object> T ask(TdApi.Function<T> request) {
                throw new AssertionError("не ожидалось обращений к Requester: " + request);
            }
        };
    }

    private static StickerCatalog.Requester packRequester(
            Map<Long, AtomicInteger> calls,
            java.util.function.LongFunction<String> resolver) {
        return new StickerCatalog.Requester() {
            @Override
            @SuppressWarnings("unchecked")
            public <T extends TdApi.Object> T ask(TdApi.Function<T> request) {
                TdApi.GetStickerSet get = (TdApi.GetStickerSet) request;
                calls.computeIfAbsent(get.setId, k -> new AtomicInteger()).incrementAndGet();
                TdApi.StickerSet set = new TdApi.StickerSet();
                set.id = get.setId;
                set.name = resolver.apply(get.setId);
                return (T) set;
            }
        };
    }

    private static TdApi.Sticker sticker(long id) {
        TdApi.RemoteFile remote = new TdApi.RemoteFile();
        remote.id = "remote-" + id;
        TdApi.File file = new TdApi.File();
        file.id = (int) id;
        file.remote = remote;
        TdApi.Sticker sticker = new TdApi.Sticker();
        sticker.id = id;
        sticker.sticker = file;
        sticker.emoji = "🙂";
        sticker.width = 512;
        sticker.height = 512;
        return sticker;
    }
}
