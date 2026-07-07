package guru.kumo.operator.service;

import guru.kumo.operator.util.Utils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.session.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.util.StreamUtils;
import org.springframework.util.StringUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@Profile("operator")
public class ChatMemoryService {
    private static final ChatMessageListCodec chatMessageListCodec = new ChatMessageListCodec();
    private final SessionService sessionService;
    private final String sessionMemoryPathName;
    private final ConcurrentHashMap<String, Session> concurrentHashMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, File> sessionMemoryFiles = new ConcurrentHashMap<>();
    private volatile boolean shutdownSaved;

    ChatMemoryService(@Value("${agent.path.memory}") String sessionMemoryPathName) {
        this.sessionMemoryPathName = sessionMemoryPathName;
        sessionService = DefaultSessionService.builder()
                .sessionRepository(InMemorySessionRepository.builder().build())
                .defaultTimeToLive(Duration.ofDays(7))
                .allowSystemMessages(true)
                .build();
    }

    public void shutdown() {
        // Set before saving: a message appended from now on triggers its own save, so none falls between the two.
        shutdownSaved = true;
        saveSessionMemoryFile();
    }

    public void addChatMemory(String conversationId, Generation generation) {
        if (generation != null) {
            addChatMemory(conversationId, generation.getOutput());
        }
    }

    public void addChatMemory(String conversationId, Message message) {
        addChatMemory(conversationId, List.of(message));
    }

    public void addChatMemory(String conversationId, List<Message> messageList) {
        if (!concurrentHashMap.containsKey(conversationId)) {
            concurrentHashMap.put(conversationId, sessionService.create(CreateSessionRequest.builder()
                    .id(conversationId)
                    .timeToLive(Duration.ofDays(7))
                    .metadata(SessionAttributes.PRINCIPAL_NAME, "matrix")
                    .metadata(SessionAttributes.AGENT_NAME, "operator")
                    .build()));
        }
        messageList.forEach(message -> {
            sessionService.appendMessage(conversationId, message);
        });
        // A turn that was still running when the memory was saved at shutdown (e.g. a model reply that arrives
        // after the unwind timeout) must not be lost: write the conversation again.
        if (shutdownSaved) {
            saveConversation(conversationId);
        }
    }

    public void removeChatMemory(String conversationId) {
        concurrentHashMap.keySet().forEach(sessionService::delete);
    }

    public List<Message> getChatMemory(String conversationId) {
        return sessionService.getActiveMessages(conversationId);
    }

    public String createConversationId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private void saveSessionMemoryFile() {
        for (String conversationId : concurrentHashMap.keySet()) {
            saveConversation(conversationId);
        }
    }

    /**
     * Writes one conversation to its session file. The file is created on the first save and overwritten by later
     * ones, so a re-save (see {@link #addChatMemory(String, List)}) never leaves a second file behind.
     */
    private synchronized void saveConversation(String conversationId) {
        List<Message> messages = new ArrayList<>(getChatMemory(conversationId));
        if (messages.isEmpty()) return;
        closeUnansweredToolCalls(messages);
        File sessionMemoryFile = sessionMemoryFiles.get(conversationId);
        if (sessionMemoryFile == null) {
            sessionMemoryFile = createSessionMemoryFile(conversationId);
            if (sessionMemoryFile != null) sessionMemoryFiles.put(conversationId, sessionMemoryFile);
        }
        if (sessionMemoryFile != null && sessionMemoryFile.exists()) {
            try (FileOutputStream fileOutputStream = new FileOutputStream(sessionMemoryFile)) {
                StreamUtils.copy(chatMessageListCodec.serialize(messages).getBytes(StandardCharsets.UTF_8), fileOutputStream);
                fileOutputStream.write("\n".getBytes(StandardCharsets.UTF_8));
                fileOutputStream.flush();
                log.info("{} saved.", sessionMemoryFile.getAbsolutePath());
            } catch (IOException e) {
                log.error("Session memory file could not be saved.", e);
            }
        }
    }

    /**
     * If the conversation ends with an assistant message whose tool calls have no response (the turn was interrupted
     * or is still running while the process exits), appends a synthetic response for each of them to the given
     * list, so the saved file can be replayed to the model. The live memory is left untouched: a turn that is still
     * running may yet add the real responses.
     */
    private static void closeUnansweredToolCalls(List<Message> messages) {
        int lastAssistant = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i).getMessageType() == MessageType.ASSISTANT) {
                lastAssistant = i;
                break;
            }
        }
        if (lastAssistant < 0 || !(messages.get(lastAssistant) instanceof AssistantMessage assistantMessage)
                || !assistantMessage.hasToolCalls()) {
            return;
        }
        Set<String> answered = new HashSet<>();
        for (Message message : messages.subList(lastAssistant + 1, messages.size())) {
            if (message instanceof ToolResponseMessage toolResponseMessage) {
                toolResponseMessage.getResponses().forEach(response -> answered.add(response.id()));
            }
        }
        List<ToolResponseMessage.ToolResponse> missing = assistantMessage.getToolCalls().stream()
                .filter(toolCall -> !answered.contains(toolCall.id()))
                .map(toolCall -> new ToolResponseMessage.ToolResponse(toolCall.id(), toolCall.name(),
                        "The user interrupted this tool call before it completed."))
                .toList();
        if (!missing.isEmpty()) {
            messages.add(ToolResponseMessage.builder().responses(missing).build());
        }
    }

    private File createSessionMemoryFile(String conversationId) {
        File sessionMemoryFile = null;
        try {
            if (StringUtils.hasLength(sessionMemoryPathName)) {
                File sessionMemoryPath = new File(Utils.getAbsoluteFilePathName(sessionMemoryPathName));
                if (sessionMemoryPath.exists() && sessionMemoryPath.isDirectory()) {
                    LocalDateTime now = LocalDateTime.now();
                    DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
                    String timestamp = now.format(formatter);
                    String fileName = sessionMemoryPath.getAbsolutePath() + "/" + conversationId + "-" + timestamp + ".json";
                    sessionMemoryFile = new File(fileName);
                    if (sessionMemoryFile.exists() || sessionMemoryFile.createNewFile()) {
                        log.debug("Session memory file opened. {}", fileName);
                    }
                }
            }
        } catch (IOException e) {
            log.error("Session memory file could not be created.", e);
        }
        return sessionMemoryFile;
    }
}
