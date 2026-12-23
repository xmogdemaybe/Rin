package ru.rainedev.raine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.tdlight.jni.TdApi;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.NoticeWindow;
import ru.rainedev.raine.core.Toolbox;

/** Команда /version не должна будить её ночью как обычное сообщение владельца. */
class IncomingRouterCommandTest {

    private static final long OWNER_ID = 42L;

    @TempDir
    Path tempDir;

    private IncomingRouter router() throws IOException {
        Path file = tempDir.resolve("config.properties");
        Files.writeString(file, """
                api_id=1
                api_hash=test-hash
                phone=+70000000000
                owner_id=42
                llm_base_url=http://primary.invalid/v1
                llm_model=primary
                llm_api_key=test-primary-key
                """);
        return new IncomingRouter(Config.load(file), new Random(1), new NoticeWindow(), Toolbox::new);
    }

    private static TdApi.Message textMessage(String body) {
        TdApi.Message message = new TdApi.Message();
        message.content = new TdApi.MessageText(new TdApi.FormattedText(body, new TdApi.TextEntity[0]), null, null);
        return message;
    }

    @Test
    void detectsVersionCommandOnlyFromOwner() throws IOException {
        IncomingRouter router = router();

        assertTrue(router.isOwnerCommand(textMessage("/version"), OWNER_ID));
        assertTrue(router.isOwnerCommand(textMessage("  /VERSION \n"), OWNER_ID));
        assertFalse(router.isOwnerCommand(textMessage("/version"), OWNER_ID + 1));
        assertFalse(router.isOwnerCommand(textMessage("привет"), OWNER_ID));

        TdApi.Message nonText = new TdApi.Message();
        nonText.content = new TdApi.MessageSticker();
        assertFalse(router.isOwnerCommand(nonText, OWNER_ID));
    }
}
