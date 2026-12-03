package vn.rikkei.helpdesk.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import vn.rikkei.helpdesk.common.BusinessException;

/** Client gọi API Chat Completions kiểu OpenAI với timeout cấu hình và không làm lộ API key. */
@Component
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);
    private static final long MAX_RETRY_AFTER_MILLIS = 3000L;
    private static final long DEFAULT_429_WAIT_MILLIS = 500L;

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int timeoutSeconds;

    public LlmClient(
            ObjectMapper objectMapper,
            @Value("${llm.base-url}") String baseUrl,
            @Value("${llm.api-key:}") String apiKey,
            @Value("${llm.model}") String model,
            @Value("${llm.timeout-seconds:20}") int timeoutSeconds) {
        this.objectMapper = objectMapper;
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey;
        this.model = model;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(this.timeoutSeconds))
                .build();
    }

    public String getModel() {
        return model;
    }

    /** Gửi system + user prompt tới LLM và trích xuất nội dung text ở choices[0].message.content. */
    public String chatCompletion(String systemPrompt, String userPrompt) {
        String requestBody = serializeRequest(systemPrompt, userPrompt);
        URI endpoint = buildEndpointUri();

        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = sendWithSingle429Retry(request);
        int statusCode = response.statusCode();
        if (statusCode < 200 || statusCode >= 300) {
            log.warn("LLM trả về mã HTTP {}", statusCode);
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE",
                    "Dịch vụ AI tạm thời không khả dụng (HTTP " + statusCode + ")");
        }

        return extractAssistantContent(response.body());
    }

    private HttpResponse<String> sendWithSingle429Retry(HttpRequest request) {
        HttpResponse<String> response = sendRequest(request);
        if (response.statusCode() != 429) {
            return response;
        }
        long waitMillis = resolveRetryAfterMillis(response.headers().firstValue("Retry-After"));
        log.warn("LLM trả về 429, chờ {} ms rồi thử lại một lần", waitMillis);
        sleepQuietly(waitMillis);
        return sendRequest(request);
    }

    static long resolveRetryAfterMillis(Optional<String> retryAfterHeader) {
        if (retryAfterHeader.isEmpty()) {
            return DEFAULT_429_WAIT_MILLIS;
        }
        String raw = retryAfterHeader.get().trim();
        if (raw.isEmpty()) {
            return DEFAULT_429_WAIT_MILLIS;
        }
        try {
            long seconds = Long.parseLong(raw);
            return Math.min(Math.max(seconds, 0L) * 1000L, MAX_RETRY_AFTER_MILLIS);
        } catch (NumberFormatException ignored) {
            try {
                Instant retryAt = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                long diff = Duration.between(Instant.now(), retryAt).toMillis();
                return Math.min(Math.max(diff, 0L), MAX_RETRY_AFTER_MILLIS);
            } catch (DateTimeParseException ignoredDate) {
                return DEFAULT_429_WAIT_MILLIS;
            }
        }
    }

    private static void sleepQuietly(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE",
                    "Yêu cầu tới dịch vụ AI bị gián đoạn");
        }
    }

    private HttpResponse<String> sendRequest(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException ex) {
            log.warn("LLM quá thời gian chờ {} giây", timeoutSeconds);
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE",
                    "Dịch vụ AI phản hồi quá thời gian");
        } catch (IOException ex) {
            log.warn("Không thể kết nối dịch vụ LLM: {}", ex.getClass().getSimpleName());
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE",
                    "Không thể kết nối tới dịch vụ AI");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE",
                    "Yêu cầu tới dịch vụ AI bị gián đoạn");
        }
    }

    private String serializeRequest(String systemPrompt, String userPrompt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", 0.2);
        body.put("response_format", Map.of("type", "json_object"));
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt)));
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE",
                    "Không tạo được dữ liệu gửi tới dịch vụ AI");
        }
    }

    private URI buildEndpointUri() {
        try {
            return URI.create(baseUrl + "/chat/completions");
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE",
                    "Cấu hình địa chỉ dịch vụ AI không hợp lệ");
        }
    }

    private String extractAssistantContent(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new InvalidModelOutputException("Phản hồi từ LLM rỗng");
        }
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new InvalidModelOutputException("Thiếu choices trong phản hồi LLM");
            }
            JsonNode contentNode = choices.get(0).path("message").path("content");
            if (!contentNode.isTextual()) {
                throw new InvalidModelOutputException("Thiếu message.content trong phản hồi LLM");
            }
            return contentNode.asText();
        } catch (JsonProcessingException ex) {
            throw new InvalidModelOutputException("Phản hồi Chat Completions không phải JSON hợp lệ");
        }
    }

    private static String normalizeBaseUrl(String rawUrl) {
        if (rawUrl == null) {
            return "";
        }
        String trimmed = rawUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /** Ngoại lệ nội bộ báo hiệu đầu ra từ LLM không phân tích được JSON, để tầng service thử lại 1 lần. */
    public static class InvalidModelOutputException extends RuntimeException {
        public InvalidModelOutputException(String message) {
            super(message);
        }
    }
}

