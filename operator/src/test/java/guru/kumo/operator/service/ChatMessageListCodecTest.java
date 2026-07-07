package guru.kumo.operator.service;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ChatMessageListCodecTest {

    private final ChatMessageListCodec codec = new ChatMessageListCodec();

    @Test
    void assistantToolCallKeepsThoughtSignature() {
        OpaquePayload signature = new OpaquePayload("google", "thought_signature", "c2lnbmF0dXJl");
        AssistantMessage.ToolCall toolCall = new AssistantMessage.ToolCall("id-1", "function", "Task", "{\"a\":1}");
        AssistantMessage assistant = AssistantMessage.builder()
                .part(new ToolCallPart(toolCall, signature, Map.of()))
                .part(new TextPart("", null, Map.of()))
                .build();
        ToolResponseMessage tool = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("id-1", "Task", "ok")))
                .build();

        List<Message> restored = codec.deserialize(codec.serialize(List.of(
                new UserMessage("hi"), assistant, tool)));

        assertThat(restored).hasSize(3);
        AssistantMessage restoredAssistant = (AssistantMessage) restored.get(1);
        List<MessagePart> parts = restoredAssistant.getParts();
        assertThat(parts).isEqualTo(assistant.getParts());
        assertThat(parts.get(0).payload()).isEqualTo(signature);
        assertThat(restoredAssistant.getToolCalls()).containsExactly(toolCall);
        assertThat(((ToolResponseMessage) restored.get(2)).getResponses()).isEqualTo(tool.getResponses());
    }

    @Test
    void legacyFileWithoutPartsStillLoads() {
        String json = """
                [ {"messageType":"ASSISTANT","text":"x",
                   "toolCalls":[{"id":"1","type":"function","name":"Task","arguments":"{}"}]} ]
                """;
        AssistantMessage restored = (AssistantMessage) codec.deserialize(json).get(0);
        assertThat(restored.getToolCalls()).hasSize(1);
        assertThat(restored.getText()).isEqualTo("x");
    }
}
