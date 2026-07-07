package guru.kumo.operator.command;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import guru.kumo.operator.channel.ConsoleChannel;
import guru.kumo.operator.configuration.GoogleGenAiConfiguration;
import guru.kumo.operator.configuration.OpenAIClientConfiguration;
import guru.kumo.operator.service.AgentOperatorService;
import guru.kumo.operator.service.ChatMessageListCodec;
import guru.kumo.operator.service.InterruptController;
import guru.kumo.operator.service.OperatorToolCallingManager;
import guru.kumo.operator.util.EnvFileLoader;
import guru.kumo.operator.util.Utils;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.FileSystemResource;
import org.springframework.shell.core.command.annotation.Arguments;
import org.springframework.shell.core.command.annotation.Command;
import org.springframework.shell.core.command.annotation.Option;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;

@Slf4j
@Component
@Profile("operator")
public class OperatorShellCommand {
    private static final ChatMessageListCodec chatMessageListCodec = new ChatMessageListCodec();

    private final String sessionMemoryPathName;
    private final ConsoleChannel consoleChannel;
    private final AgentOperatorService agentOperatorService;
    private final InterruptController interruptController;

    OperatorShellCommand(AgentOperatorService agentOperatorService, ConsoleChannel consoleChannel, InterruptController interruptController,
                         @Value("${agent.path.memory}") String sessionMemoryPathName) {
        this.interruptController = interruptController;
        this.consoleChannel = consoleChannel;
        this.sessionMemoryPathName = sessionMemoryPathName;
        this.agentOperatorService = agentOperatorService;
    }

    @Command(name = {"operator"})
    public void run(
            @Option(longName = "always-run", shortName = 'a', required = false, description = "Skill bash command check")
            boolean alwaysRun,
            @Option(longName = "one-shot", shortName = '1', required = false, description = "One shot execution")
            boolean oneShot,
            @Option(longName = "debug-mode", shortName = 'd', required = false, description = "Turn on debug log level")
            boolean isDebugMode,
            @Option(longName = "system-prompt-file", shortName = 's', required = false, description = "To preload a system prompt file")
            String systemPromptFileName,
            @Option(longName = "user-prompt-file", shortName = 'u', required = false, description = "To preload a user prompt file")
            String userPromptFileName,
            @Option(longName = "session-memory-file", shortName = 'm', required = false, description = "The history of chat memory file")
            String savedSessionMemoryFileName,
            @Option(longName = "user-prompt", shortName = 'i', required = false, description = "To preload a user prompt")
            String userPrompt,
            // env-file and workspace are consumed by EnvFileLoader.prepare() in OperatorApplication.main, because the
            // variables must be in place before the Spring context creates its beans. They are declared here so the
            // shell accepts them and lists them in "help operator".
            @Option(longName = EnvFileLoader.ENV_FILE_LONG_OPTION, shortName = EnvFileLoader.ENV_FILE_SHORT_OPTION, required = false,
                    description = "Env file to load (default: .env in the launch directory). A leading '~' in a value is replaced with the user home")
            String envFileName,
            @Option(longName = EnvFileLoader.WORKSPACE_LONG_OPTION, shortName = EnvFileLoader.WORKSPACE_SHORT_OPTION, required = false,
                    description = "Working directory of the operator (default: the launch directory)")
            String workspaceName,
            @Arguments List<String> userPromptTokens) {
        log.info("Workspace: {}, env file variables loaded: {}", System.getProperty("user.dir"), EnvFileLoader.variables().keySet());
        if (alwaysRun) OperatorToolCallingManager.alwaysRun.set(true);
        if (isDebugMode) debugMode();
        ArrayList<Message> messageArrayList = new ArrayList<>();
        Optional.ofNullable(loadSystemPrompt(systemPromptFileName)).ifPresent(messageArrayList::add);
        Optional.ofNullable(loadSavedSessionMemoryFile(savedSessionMemoryFileName)).ifPresent(messageArrayList::addAll);
        Optional.ofNullable(loadPromptFile(userPromptFileName)).ifPresent(messageArrayList::add);
        if (userPrompt != null || !userPromptTokens.isEmpty()) {
            StringBuilder builder = new StringBuilder();
            Optional.ofNullable(userPrompt).map(u -> u + " ").ifPresent(builder::append);
            Optional.ofNullable(userPromptTokens).map(s -> String.join(" ", s)).ifPresent(builder::append);
            if (!builder.isEmpty()) {
                messageArrayList.add(UserMessage.builder().text(builder.toString().trim()).build());
            }
            // Ctrl-C while the initial prompt runs cancels it; the console then still starts and waits for input.
            String conversationId = agentOperatorService.processConsoleInitMessage(messageArrayList);
            consoleChannel.setConversationId(conversationId);
        } else {
            consoleChannel.setMessages(messageArrayList);
        }

        if (oneShot) {
            // Nothing to go back to in one-shot mode: a cancelled run ends the program.
            if (interruptController.lastTurnCancelled()) interruptController.requestExit();
        } else {
            consoleChannel.start();
        }
    }

    private void debugMode() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        context.resetTurboFilterList();
        context.getLoggerList().forEach(logger -> {
            if (logger.getLevel() != null && !logger.getName().equals("ROOT")) {
                logger.setLevel(null);
            }
        });
        context.getLogger(AgentOperatorService.class).setLevel(Level.DEBUG);
        context.getLogger("ROOT").setLevel(Level.WARN);
        context.getLogger(AgentOperatorService.class.getPackageName().substring(0, AgentOperatorService.class.getPackageName().lastIndexOf("."))).setLevel(Level.INFO);
        context.getLogger(GoogleGenAiConfiguration.class.getPackageName().substring(0, GoogleGenAiConfiguration.class.getPackageName().lastIndexOf("."))).setLevel(Level.DEBUG);
        context.getLogger(OpenAIClientConfiguration.class.getPackageName().substring(0, OpenAIClientConfiguration.class.getPackageName().lastIndexOf("."))).setLevel(Level.DEBUG);
    }

    private List<Message> loadSavedSessionMemoryFile(String savedSessionMemoryFileName) {
        try {
            if (savedSessionMemoryFileName == null) return null;
            File savedSessionMemoryFile = new File(Utils.getAbsoluteFilePathName(savedSessionMemoryFileName));
            if (savedSessionMemoryFile.exists()) {
                try (FileInputStream fileInputStream = new FileInputStream(savedSessionMemoryFile)) {
                    List<Message> messageList = chatMessageListCodec.deserialize(StreamUtils.copyToString(fileInputStream, StandardCharsets.UTF_8));
                    log.info("Session memory loaded successfully.");
                    switch (messageList.getLast()) {
                        case SystemMessage m -> log.info("SystemMessage:{}", m.getText());
                        case UserMessage m -> log.info("UserMessage:{}", m.getText());
                        case AssistantMessage m -> log.info("AssistantMessage:{}", m.getText());
                        case ToolResponseMessage m -> log.info("ToolResponseMessage:{}", m.getResponses().getLast());
                        default -> log.info("{}", messageList.getLast().getText());
                    }
                    return messageList;
                }
            } else {
                log.error("Session memory doesn't exist. {}", savedSessionMemoryFileName);
                return null;
            }
        } catch (IOException e) {
            log.error("Error reading session memory file", e);
            throw new RuntimeException(e);
        }
    }

    private SystemMessage loadSystemPrompt(String systemPromptFileName) {
        try {
            if (systemPromptFileName == null) return null;
            FileSystemResource operatorSystemPrompt = new FileSystemResource(Utils.getAbsoluteFilePathName(systemPromptFileName));
            if (operatorSystemPrompt.exists() && operatorSystemPrompt.isFile()) {
                String workingDirectory = System.getProperty("user.dir");
                String platform = System.getProperty("os.name").toLowerCase();
                String osVersion = System.getProperty("os.name") + " " + System.getProperty("os.version");
                String todayDate = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);

                HashMap<String, Object> systemPromptEnvMap = new HashMap<>();
                systemPromptEnvMap.put("WORKING_DIRECTORY", workingDirectory);
                systemPromptEnvMap.put("PLATFORM", platform);
                systemPromptEnvMap.put("OS_VERSION", osVersion);
                systemPromptEnvMap.put("TODAY", todayDate);
                systemPromptEnvMap.put("OS_SHELL", System.getenv("SHELL") == null ? "UNKNOWN" : System.getenv("SHELL"));
                systemPromptEnvMap.put("MEMORIES_ROOT_DIERCTORY", sessionMemoryPathName == null ? "NONE" : Utils.getAbsolutePath(sessionMemoryPathName));

                PromptTemplate systemTemplate = new PromptTemplate(operatorSystemPrompt);
                log.info("System Message Environment Variables: {}", systemPromptEnvMap);
                SystemMessage systemMessage = SystemMessage.builder().text(systemTemplate.render(systemPromptEnvMap).trim()).build();
                log.info("System Message loaded successfully");
                return systemMessage;
            } else {
                log.error("System prompt file doesn't exist. {}", systemPromptFileName);
                return null;
            }
        } catch (Exception e) {
            log.error("Error reading system prompt file", e);
            throw new RuntimeException(e);
        }
    }

    private UserMessage loadPromptFile(String userPromptFileName) {
        try {
            if (userPromptFileName == null) return null;
            File promptFile = new File(Utils.getAbsoluteFilePathName(userPromptFileName));
            if (promptFile.exists()) {
                try (FileInputStream fileInputStream = new FileInputStream(promptFile)) {
                    log.info("Prompt file loaded successfully. {}", promptFile.getAbsolutePath());
                    return UserMessage.builder().text(StreamUtils.copyToString(fileInputStream, StandardCharsets.UTF_8).trim()).build();
                }
            } else {
                log.error("User prompt file doesn't exist. {}", userPromptFileName);
                return null;
            }
        } catch (IOException e) {
            log.error("Error reading user prompt file", e);
            throw new RuntimeException(e);
        }
    }
}
