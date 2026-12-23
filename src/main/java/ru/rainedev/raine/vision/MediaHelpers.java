package ru.rainedev.raine.vision;

import it.tdlight.jni.TdApi;
import java.util.Optional;
import java.util.function.Supplier;

/** Общие чистые помощники для разбора вложений и историй без состояния. */
final class MediaHelpers {

    /**
     * Пустота в разметке выглядит так, будто вложения не было вовсе, поэтому
     * пропущенное молча не оставляют.
     */
    static final String NOT_SUPPORTED =
            "<video description>\nThis media type is not supported\n</video>\n";

    private MediaHelpers() {}

    /**
     * @param onlyGlance смотреть лишь на заставку, не трогая сам ролик
     */
    static String watchOrGlance(boolean onlyGlance, Supplier<String> watch, Supplier<String> glance) {
        return watchOrGlance(onlyGlance, watch, glance, NOT_SUPPORTED);
    }

    /**
     * @param whenNothing чем заменить пустоту: для ролика это жалоба на формат,
     *                    а для кружка молчание — его всё равно услышали
     */
    static String watchOrGlance(boolean onlyGlance, Supplier<String> watch, Supplier<String> glance,
                                String whenNothing) {
        if (onlyGlance) {
            return atLeast(glance.get(), whenNothing);
        }
        String seen = watch.get();
        if (!seen.isBlank()) {
            return seen;
        }
        // формат не поддался разбору — хотя бы заставка
        return atLeast(glance.get(), whenNothing);
    }

    private static String atLeast(String seen, String whenNothing) {
        return seen.isBlank() ? whenNothing : seen;
    }

    static Optional<Integer> thumbnailOf(TdApi.Thumbnail thumbnail) {
        return thumbnail == null ? Optional.empty() : fileOf(thumbnail.file);
    }

    /** Берём самый крупный вариант: мелкий превью модель толком не разглядит. */
    static Optional<Integer> largest(TdApi.Photo photo) {
        if (photo == null || photo.sizes == null || photo.sizes.length == 0) {
            return Optional.empty();
        }
        return fileOf(photo.sizes[photo.sizes.length - 1].photo);
    }

    static Optional<Integer> fileOf(TdApi.File file) {
        return file == null ? Optional.empty() : Optional.of(file.id);
    }
}
