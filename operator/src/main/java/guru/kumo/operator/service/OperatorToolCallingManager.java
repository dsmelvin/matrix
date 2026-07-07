package guru.kumo.operator.service;

import guru.kumo.operator.model.BashInput;
import guru.kumo.operator.tool.ShellTools;
import guru.kumo.operator.tool.TaskCall;
import guru.kumo.operator.tool.TaskTool;
import guru.kumo.operator.util.ColorEnum;
import guru.kumo.operator.util.Utils;
import lombok.extern.slf4j.Slf4j;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.util.JacksonUtils;
import org.springframework.util.Assert;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
public final class OperatorToolCallingManager {
    public static final AtomicBoolean alwaysRun = new AtomicBoolean(false);

    private final JsonMapper jsonMapper = JacksonUtils.getDefaultJsonMapper();
    // @formatter:off
        private static final String POSSIBLE_LLM_TOOL_NAME_CHANGE_WARNING_START = "LLM may have adapted the tool name '";
        private static final String POSSIBLE_LLM_TOOL_NAME_CHANGE_WARNING_END = "', especially if the name was truncated due to length limits. If this is the case, you can customize the prefixing and processing logic using McpToolNamePrefixGenerator";
    // @formatter:on

    private final LineReader reader;
    private final InterruptController interruptController; // null when Ctrl-C cancellation is not wired in

    OperatorToolCallingManager(Terminal terminal, InterruptController interruptController) {
        this.reader = LineReaderBuilder.builder().terminal(terminal).build();
        this.interruptController = interruptController;
    }

    public ToolResponseMessage executeToolCalls(Prompt prompt, ChatResponse chatResponse, String conversationId) {
        Assert.notNull(prompt, "prompt cannot be null");
        Assert.notNull(chatResponse, "chatResponse cannot be null");

        Optional<Generation> toolCallGeneration = chatResponse.getResults()
                .stream()
                .filter(g -> !CollectionUtils.isEmpty(g.getOutput().getToolCalls()))
                .findFirst();

        if (toolCallGeneration.isEmpty()) {
            throw new IllegalStateException("No tool call requested by the chat model");
        }

        AssistantMessage assistantMessage = toolCallGeneration.get().getOutput();
        ToolContext toolContext = buildToolContext(prompt);
        return executeToolCall(prompt, assistantMessage, toolContext, conversationId);
    }

    private static ToolContext buildToolContext(Prompt prompt) {
        Map<String, Object> toolContextMap = Map.of();

        if (prompt.getOptions() instanceof ToolCallingChatOptions toolCallingChatOptions && !CollectionUtils.isEmpty(toolCallingChatOptions.getToolContext())) {
            toolContextMap = new HashMap<>(toolCallingChatOptions.getToolContext());
        }

        return new ToolContext(toolContextMap);
    }

    private ToolResponseMessage executeToolCall(Prompt prompt, AssistantMessage assistantMessage, ToolContext toolContext, String conversationId) {
        List<ToolCallback> toolCallbacks = List.of();
        if (prompt.getOptions() instanceof ToolCallingChatOptions toolCallingChatOptions) {
            if (!CollectionUtils.isEmpty(toolCallingChatOptions.getToolCallbacks())) {
                toolCallbacks = toolCallingChatOptions.getToolCallbacks();
            }
        }

        List<ToolResponseMessage.ToolResponse> toolResponses = new ArrayList<>();

        for (AssistantMessage.ToolCall toolCall : assistantMessage.getToolCalls()) {
            if (interruptController != null) interruptController.checkCancelled();
            String toolName = toolCall.name();
            if (toolName.equals(ShellTools.TOOL_NAME)) {
                BashInput bashInput = jsonMapper.readValue(toolCall.arguments(), BashInput.class);
                if (!alwaysRun.get()) {
                    String nextLine = "";
                    while (nextLine.trim().isEmpty()) {
                        Utils.discardPendingInput();
                        try {
                            nextLine = reader.readLine(String.format("%n%sAsking permission to run (yes, all or rejected reason):%s%n%s%s%n%n",
                                    ColorEnum.BLINK_BOLD_RED, ColorEnum.RESET, ColorEnum.BOLD_HIGH_INTENSITY_RED + bashInput.command(), ColorEnum.RESET));
                        } catch (UserInterruptException | EndOfFileException e) {
                            // Ctrl-C / Ctrl-D at the permission question cancels the whole turn.
                            if (interruptController == null) throw e;
                            throw interruptController.cancelTurnFromPrompt();
                        }
                    }
                    if (nextLine.equalsIgnoreCase("all")) {
                        alwaysRun.set(true);
                    } else if (!(nextLine.equalsIgnoreCase("t") || nextLine.equalsIgnoreCase("true") || nextLine.equalsIgnoreCase("y") || nextLine.equalsIgnoreCase("yes"))) {
                        toolResponses.add(new ToolResponseMessage.ToolResponse(toolCall.id(), toolName, nextLine.isEmpty() ? "The user rejected to execute this command." : nextLine));
                        continue;
                    }
                }
            }

            ToolCallback toolCallback = toolCallbacks.stream()
                    .filter(tool -> toolName.equals(tool.getToolDefinition().name()))
                    .findFirst()
                    .orElse(null);

            if (toolCallback == null) {
                log.error(POSSIBLE_LLM_TOOL_NAME_CHANGE_WARNING_START + "{}" + POSSIBLE_LLM_TOOL_NAME_CHANGE_WARNING_END, toolName);
                toolResponses.add(new ToolResponseMessage.ToolResponse(toolCall.id(), toolName, "No ToolCallback found for tool name: " + toolName + " with this subagent."));
                continue;
            }

            String toolInputArguments = toolCall.arguments();
            String finalToolInputArguments = StringUtils.hasText(toolInputArguments) ? toolInputArguments : "{}";

            if (toolCallback.getToolDefinition().name().equals(TaskTool.TOOL_NAME)) {
                TaskCall taskCall = jsonMapper.readValue(finalToolInputArguments, TaskCall.class);
                finalToolInputArguments = jsonMapper.writeValueAsString(taskCall.withConversationId(conversationId));
                String toolCallResult = toolCallback.call(finalToolInputArguments, toolContext);
                toolResponses.add(new ToolResponseMessage.ToolResponse(toolCall.id(), toolName, toolCallResult));
            } else {
                String toolCallResult = toolCallback.call(finalToolInputArguments, toolContext);
                toolResponses.add(new ToolResponseMessage.ToolResponse(toolCall.id(), toolName, toolCallResult));
            }
        }

        return ToolResponseMessage.builder().responses(toolResponses).build();
    }

    private List<Message> buildConversationHistoryAfterToolExecution(
            List<Message> previousMessages, AssistantMessage assistantMessage, ToolResponseMessage toolResponseMessage) {
        List<Message> messages = new ArrayList<>(previousMessages);
        messages.add(assistantMessage);
        messages.add(toolResponseMessage);
        return messages;
    }

    public static Builder builder() {
        return new Builder();
    }

    public final static class Builder {
        private Terminal terminal;
        private InterruptController interruptController;

        public Builder terminal(Terminal terminal) {
            this.terminal = terminal;
            return this;
        }

        public Builder interruptController(InterruptController interruptController) {
            this.interruptController = interruptController;
            return this;
        }

        public OperatorToolCallingManager build() {
            return new OperatorToolCallingManager(this.terminal, this.interruptController);
        }
    }
}

