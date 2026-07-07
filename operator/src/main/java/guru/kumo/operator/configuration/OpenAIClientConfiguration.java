package guru.kumo.operator.configuration;

import guru.kumo.operator.model.ChatCompletionRequest;
import guru.kumo.operator.model.ChatCompletionResponse;
import guru.kumo.operator.util.Utils;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import okio.Buffer;
import okio.BufferedSource;
import org.jspecify.annotations.NonNull;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.util.StreamUtils;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

@Slf4j
@Configuration
@Profile("operator")
@RegisterReflectionForBinding({ChatCompletionRequest.class, ChatCompletionResponse.class})
public class OpenAIClientConfiguration {
    private final static JsonMapper jsonMapper = new JsonMapper();
    private final static DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    @Bean
    public OpenAiHttpClientBuilderCustomizer openAiHttpClientBuilderCustomizer(@Value("${agent.path.memory}") String sessionMemoryPathName) {
        return new OpenAiHttpClientBuilderCustomizer() {
            @Override
            public void customize(SpringAiOpenAiHttpClient.Builder builder) {
                if (Files.notExists(Path.of(sessionMemoryPathName))) return;
                File sessionMemoryPath = new File(Utils.getAbsoluteFilePathName(sessionMemoryPathName));

                builder.interceptor(new Interceptor() {
                    @Override
                    public @NonNull Response intercept(Interceptor.@NonNull Chain chain) throws IOException {
                        if (!log.isDebugEnabled()) return chain.proceed(chain.request());

                        Path fileName = Path.of(sessionMemoryPath.getAbsolutePath() + "/" + LocalDateTime.now().format(formatter) + ".json");
                        Request request = chain.request();
                        if (request.body() != null) {
                            Buffer buffer = new Buffer();
                            request.body().writeTo(buffer);
                            String requestBodyString = buffer.readUtf8();
                            try {
                                ChatCompletionRequest chatCompletionRequest = jsonMapper.readValue(requestBodyString, ChatCompletionRequest.class);
                                try (OutputStream out = Files.newOutputStream(fileName, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                                    StreamUtils.copy(jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(chatCompletionRequest).replace("\\\"", "\"").replace("\\t", "\t").replace("\\n", "\n") + "\n", StandardCharsets.UTF_8, out);
                                }
                            } catch (Exception e) {
                                log.error("Failed to deserialize ChatCompletionRequest payload: {}", e.getMessage(), e);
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
                                    ChatCompletionResponse chatCompletionResponse = jsonMapper.readValue(responseBodyString, ChatCompletionResponse.class);
                                    try (OutputStream out = Files.newOutputStream(fileName, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                                        StreamUtils.copy(jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(chatCompletionResponse).replace("\\\"", "\"").replace("\\t", "\t").replace("\\n", "\n") + "\n", StandardCharsets.UTF_8, out);
                                    }
                                } else if (contentType != null && contentType.type().equals("text") && contentType.subtype().equals("event-stream")) {
                                    for (String token : responseBodyString.split("\n")) {
                                        if (!StringUtils.hasLength(token.trim())) continue;
                                        if (token.trim().startsWith("data: [DONE]")) break;
                                        if (!token.trim().startsWith("data:")) continue;
                                        ChatCompletionResponse chatCompletionResponse = jsonMapper.readValue(token.substring("data:".length()), ChatCompletionResponse.class);
                                        try (OutputStream out = Files.newOutputStream(fileName, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                                            StreamUtils.copy(jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(chatCompletionResponse).replace("\\\"", "\"").replace("\\t", "\t").replace("\\n", "\n") + "\n", StandardCharsets.UTF_8, out);
                                        }
                                    }
                                }
                            } catch (Exception e) {
                                log.error("Failed to deserialize ChatCompletionResponse payload: {}", e.getMessage(), e);
                            }
                        }
                        return response;
                    }
                });
            }
        };
    }
}
