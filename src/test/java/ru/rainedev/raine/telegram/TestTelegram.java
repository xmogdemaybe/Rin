package ru.rainedev.raine.telegram;

/** Фабрика заглушки {@link Telegram} для тестов из соседних пакетов без рефлексии. */
public final class TestTelegram {

    private TestTelegram() {}

    public static Telegram stub(long myId) {
        return new Telegram(null, "Rin", myId);
    }
}
