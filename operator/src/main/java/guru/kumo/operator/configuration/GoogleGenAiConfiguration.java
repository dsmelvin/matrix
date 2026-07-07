package guru.kumo.operator.configuration;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.genai.Client;
import com.google.genai.types.ClientOptions;
import guru.kumo.operator.util.EnvFileLoader;
import guru.kumo.operator.util.Utils;
import io.micrometer.observation.ObservationRegistry;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import okio.Buffer;
import okio.BufferedSource;
import org.jspecify.annotations.NonNull;
import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.google.genai.image.GoogleGenAiImageConnectionDetails;
import org.springframework.ai.google.genai.image.GoogleGenAiImageModel;
import org.springframework.ai.google.genai.image.GoogleGenAiImageOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Profile;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.util.StreamUtils;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

@Slf4j
@Configuration
@Profile("operator")
public class GoogleGenAiConfiguration {
    public static final String CHAT_MODEL_BEAN_NAME = "customGoogleGenAiChatModel";
    public static final String IMAGE_MODEL_BEAN_NAME = "customGoogleGenAiImageModel";
    private final static JsonMapper jsonMapper = new JsonMapper();
    private final static DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
    private final String sessionMemoryPathName;

    GoogleGenAiConfiguration(@Value("${agent.path.memory}") String sessionMemoryPathName) {
        this.sessionMemoryPathName = sessionMemoryPathName;
    }

    // Why everything here is unconditional + lazy: in a GraalVM native image Spring evaluates @Conditional* at build
    // time, when the --env-file variables don't exist yet. A condition on AI_MODEL_CHAT & co. would therefore be frozen
    // to whatever the build machine had. The beans are always registered instead; AgentOperator picks the provider at
    // runtime and only then instantiates (and validates credentials of) the Google beans.
    @Lazy
    @Bean
    public GoogleCredentials credentials() throws IOException {
        return GoogleCredentials.fromStream(new FileInputStream(EnvFileLoader.getenv("GOOGLE_APPLICATION_CREDENTIALS")))
                .createScoped(EnvFileLoader.getenv("GOOGLE_GENAI_SCOPES"));
    }

    @Lazy
    @Bean
    public Client customGoogleGenAiClient(GoogleCredentials credentials) {
        OkHttpClient.Builder okHttpClientBuilder = new OkHttpClient.Builder().connectTimeout(Duration.ZERO).readTimeout(Duration.ZERO).writeTimeout(Duration.ZERO);

        if (Files.exists(Path.of(sessionMemoryPathName))) {
            okHttpClientBuilder.addInterceptor(new Interceptor() {
                @Override
                public @NonNull Response intercept(Interceptor.@NonNull Chain chain) throws IOException {
                    if (!log.isDebugEnabled()) return chain.proceed(chain.request());

                    File sessionMemoryPath = new File(Utils.getAbsoluteFilePathName(sessionMemoryPathName));
                    Path fileName = Path.of(sessionMemoryPath.getAbsolutePath() + "/" + LocalDateTime.now().format(formatter) + ".json");

                    Request request = chain.request();
                    if (request.body() != null) {
                        Buffer buffer = new Buffer();
                        request.body().writeTo(buffer);
                        String requestBodyString = buffer.readUtf8();
                        try {
                            JsonNode requestPayload = jsonMapper.readTree(requestBodyString);
                            try (OutputStream out = Files.newOutputStream(fileName, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                                StreamUtils.copy(jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(requestPayload).replace("\\\"", "\"").replace("\\t", "\t").replace("\\n", "\n") + "\n", StandardCharsets.UTF_8, out);
                            }
                        } catch (Exception e) {
                            log.error("Failed to deserialize Google GenAI request payload: {}", e.getMessage(), e);
                        }
                    }

                    Response response = chain.proceed(request);

                    ResponseBody responseBody = response.body();
                    if (responseBody != null) {
                        BufferedSource source = responseBody.source();
                        source.request(Long.MAX_VALUE); // Buffer the entire body
                        Buffer buffer = source.getBuffer().clone();
                        String responseBodyString = buffer.readUtf8();

                        try {
                            MediaType contentType = responseBody.contentType();
                            if (contentType != null && contentType.type().equals("application") && contentType.subtype().equals("json")) {
                                JsonNode responsePayload = jsonMapper.readTree(responseBodyString);
                                try (OutputStream out = Files.newOutputStream(fileName, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                                    StreamUtils.copy(jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(responsePayload).replace("\\\"", "\"").replace("\\t", "\t").replace("\\n", "\n") + "\n", StandardCharsets.UTF_8, out);
                                }
                            } else if (contentType != null && contentType.type().equals("text") && contentType.subtype().equals("event-stream")) {
                                for (String token : responseBodyString.split("\n")) {
                                    if (!StringUtils.hasLength(token.trim())) continue;
                                    if (token.trim().startsWith("data: [DONE]")) break;
                                    if (!token.trim().startsWith("data:")) continue;
                                    JsonNode responsePayload = jsonMapper.readTree(token.substring("data:".length()));
                                    try (OutputStream out = Files.newOutputStream(fileName, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                                        StreamUtils.copy(jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(responsePayload).replace("\\\"", "\"").replace("\\t", "\t").replace("\\n", "\n") + "\n", StandardCharsets.UTF_8, out);
                                    }
                                }
                            }
                        } catch (Exception e) {
                            log.error("Failed to deserialize Google GenAI response payload: {}", e.getMessage(), e);
                        }
                    }
                    return response;
                }
            });
        }

        return Client.builder()
                .project(EnvFileLoader.getenv("GOOGLE_CLOUD_PROJECT"))
                .location(EnvFileLoader.getenv("GOOGLE_CLOUD_LOCATION"))
                .vertexAI(true)
                .credentials(credentials)
                .clientOptions(ClientOptions.builder()
                        .customHttpClient(okHttpClientBuilder.build())
                        .build())
                .build();
    }

    @Bean(name = CHAT_MODEL_BEAN_NAME, autowireCandidate = false)
    @Lazy
    public GoogleGenAiChatModel customGoogleGenAiChatModel(
            Client googleGenAiClient,
            ObjectProvider<RetryTemplate> retryTemplateProvider,
            ObjectProvider<ToolCallingManager> toolCallingManagerProvider,
            ObjectProvider<ObservationRegistry> observationRegistryProvider) {

        GoogleGenAiChatOptions options = GoogleGenAiChatOptions.builder().model(EnvFileLoader.getenv("GOOGLE_GENAI_CHAT_MODEL")).build();
        RetryTemplate retryTemplate = retryTemplateProvider.getIfAvailable(RetryTemplate::new);
        ObservationRegistry observationRegistry = observationRegistryProvider.getIfAvailable(() -> ObservationRegistry.NOOP);

        return GoogleGenAiChatModel.builder()
                .genAiClient(googleGenAiClient)
                .options(options)
                .retryTemplate(retryTemplate)
                .observationRegistry(observationRegistry)
                .build();
    }

    @Bean
    @Lazy
    public GoogleGenAiImageConnectionDetails googleGenAiImageConnectionDetails(GoogleCredentials credentials, Client googleGenAiClient) {
        return GoogleGenAiImageConnectionDetails.builder()
                .credentials(credentials)
                .genAiClient(googleGenAiClient)
                .projectId(EnvFileLoader.getenv("GOOGLE_CLOUD_PROJECT"))
                .location(EnvFileLoader.getenv("GOOGLE_CLOUD_LOCATION"))
                .build();
    }

    @Bean(name = IMAGE_MODEL_BEAN_NAME, autowireCandidate = false)
    @Lazy
    public GoogleGenAiImageModel customGoogleGenAiImageModel(GoogleGenAiImageConnectionDetails connectionDetails) {
        GoogleGenAiImageOptions options = GoogleGenAiImageOptions.builder()
                .model(EnvFileLoader.getenv("GOOGLE_GENAI_IMAGE_MODEL"))
                .build();
        return new GoogleGenAiImageModel(connectionDetails, options);
    }
}