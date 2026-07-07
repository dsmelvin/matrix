package guru.kumo.operator.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.*;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChatMemoryServiceTest {

    private final ChatMessageListCodec codec = new ChatMessageListCodec();

    @TempDir
    Path memoryDir;

    private List<Message> readOnlyFile() throws Exception {
        File[] files = memoryDir.toFile().listFiles();
        assertThat(files).hasSize(1);
        return codec.deserialize(Files.readString(files[0].toPath()));
    }

    @Test
    void replyAddedAfterShutdownSaveIsWrittenToTheSameFile() throws Exception {
        ChatMemoryService service = new ChatMemoryService(memoryDir.toString());
        String id = service.createConversationId();
        service.addChatMemory(id, new UserMessage("hi"));

        service.shutdown();
        assertThat(readOnlyFile()).hasSize(1);

        // a turn that was still running when the memory was saved delivers its reply
        service.addChatMemory(id, new AssistantMessage("hello"));

        List<Message> saved = readOnlyFile();
        assertThat(saved).hasSize(2);
        assertThat(saved.get(1).getText()).isEqualTo("hello");
    }

    @Test
    void unansweredToolCallsAreClosedInTheFileButNotInMemory() throws Exception {
        ChatMemoryService service = new ChatMemoryService(memoryDir.toString());
        String id = service.createConversationId();
        AssistantMessage.ToolCall call1 = new AssistantMessage.ToolCall("c1", "function", "Task", "{}");
        AssistantMessage.ToolCall call2 = new AssistantMessage.ToolCall("c2", "function", "Task", "{}");
        service.addChatMemory(id, List.of(
                new UserMessage("go"),
                AssistantMessage.builder().toolCalls(List.of(call1, call2)).build(),
                ToolResponseMessage.builder()
                        .responses(List.of(new ToolResponseMessage.ToolResponse("c1", "Task", "done"))).build()));

        service.shutdown();

        List<Message> saved = readOnlyFile();
        assertThat(saved).hasSize(4);
        ToolResponseMessage closing = (ToolResponseMessage) saved.get(3);
        assertThat(closing.getResponses()).extracting(ToolResponseMessage.ToolResponse::id).containsExactly("c2");
        assertThat(service.getChatMemory(id)).hasSize(3);
    }
}
