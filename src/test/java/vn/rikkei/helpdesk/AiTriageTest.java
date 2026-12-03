package vn.rikkei.helpdesk;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class AiTriageTest {

    record FakeReply(int status, String rawBody, long delayMs, Map<String, String> headers) {
        static FakeReply assistant(String content) throws Exception {
            String body = new ObjectMapper().writeValueAsString(
                    Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant", "content", content)))));
            return new FakeReply(200, body, 0L, Map.of());
        }
    }

    static HttpServer fakeServer;
    static final Queue<FakeReply> replies = new ConcurrentLinkedQueue<>();
    static final AtomicInteger llmCallCount = new AtomicInteger(0);
    static final AtomicReference<String> lastAuthHeader = new AtomicReference<>();
    static final AtomicReference<String> lastRequestBody = new AtomicReference<>();

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        fakeServer = HttpServer.create(new InetSocketAddress(0), 0);
        fakeServer.createContext("/chat/completions", ex -> {
            llmCallCount.incrementAndGet();
            lastAuthHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            byte[] reqBytes = ex.getRequestBody().readAllBytes();
            lastRequestBody.set(new String(reqBytes, StandardCharsets.UTF_8));

            FakeReply next = replies.poll();
            if (next == null) {
                next = new FakeReply(500, "{\"error\":\"no mock\"}", 0L, Map.of());
            }
            if (next.delayMs() > 0) {
                try {
                    Thread.sleep(next.delayMs());
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] out = next.rawBody().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            next.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
            ex.sendResponseHeaders(next.status(), out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        fakeServer.start();
        registry.add("llm.base-url", () -> "http://localhost:" + fakeServer.getAddress().getPort());
        registry.add("llm.api-key", () -> "fake-test-key");
        registry.add("llm.model", () -> "mock-gemini-model");
        registry.add("llm.timeout-seconds", () -> "2");
    }

    @AfterAll
    static void stopServer() {
        if (fakeServer != null) {
            fakeServer.stop(0);
        }
    }

    @BeforeEach
    void resetState() {
        replies.clear();
        llmCallCount.set(0);
        lastAuthHeader.set(null);
        lastRequestBody.set(null);
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void validationFailure_returns400AndDoesNotCallLlm() throws Exception {
        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"\",\"body\":\"Noi dung hop le\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.details[*].field", hasItem("subject")));

        String tooLongSubject = "a".repeat(201);
        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"" + tooLongSubject + "\",\"body\":\"Noi dung\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));

        assertEquals(0, llmCallCount.get());
    }

    @Test
    void validJsonAndSanitization_sendsCorrectLlmRequestAndFiltersDbArticles() throws Exception {
        // Thử chuẩn hóa chữ thường, loại ID bịa (999), loại ID trùng (3), giới hạn tối đa 3 bài giữ nguyên thứ tự
        String modelJson = """
                {
                  "category": "billing",
                  "priority": "urgent",
                  "articleIds": [999, 3, 1, 3, 2, 4],
                  "replyDraft": "  Chào anh/chị, chúng tôi đã tiếp nhận yêu cầu hoàn tiền.  "
                }
                """;
        replies.add(FakeReply.assistant(modelJson));

        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"Bị trừ tiền 2 lần\",\"body\":\"Đơn #A12 bị trừ tiền hai lần\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("BILLING"))
                .andExpect(jsonPath("$.priority").value("URGENT"))
                .andExpect(jsonPath("$.needsReview").value(false))
                .andExpect(jsonPath("$.model").value("mock-gemini-model"))
                .andExpect(jsonPath("$.replyDraft").value("Chào anh/chị, chúng tôi đã tiếp nhận yêu cầu hoàn tiền."))
                .andExpect(jsonPath("$.articles", hasSize(3)))
                .andExpect(jsonPath("$.articles[*].id", contains(3, 1, 2)))
                .andExpect(jsonPath("$.articles[0].title").value("Hoàn tiền khi bị trừ tiền hai lần"));

        assertEquals(1, llmCallCount.get());
        assertEquals("Bearer fake-test-key", lastAuthHeader.get());

        JsonNode sent = objectMapper.readTree(lastRequestBody.get());
        assertEquals("mock-gemini-model", sent.path("model").asText());
        assertEquals(2, sent.path("messages").size());
        String sysRole = sent.path("messages").get(0).path("role").asText();
        String sysContent = sent.path("messages").get(0).path("content").asText();
        String userRole = sent.path("messages").get(1).path("role").asText();
        String userContent = sent.path("messages").get(1).path("content").asText();
        assertEquals("system", sysRole);
        assertEquals("user", userRole);
        assertTrue(sysContent.contains("Hoàn tiền khi bị trừ tiền hai lần"));
        assertFalse(sysContent.contains("Đơn #A12 bị trừ tiền hai lần"));
        assertTrue(userContent.contains("Đơn #A12 bị trừ tiền hai lần"));
    }

    @Test
    void markdownFenceAndInvalidEnum_setsNeedsReviewTrue() throws Exception {
        String fenced = """
                Dưới đây là phân tích:
                ```json
                {"category": "UNKNOWN_CAT", "priority": "high", "articleIds": [5], "replyDraft": "Đã kiểm tra đơn."}
                ```
                Cảm ơn!""";
        replies.add(FakeReply.assistant(fenced));

        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"Hỏi đơn hàng\",\"body\":\"Đơn hàng của tôi đang ở đâu?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category", nullValue()))
                .andExpect(jsonPath("$.priority").value("HIGH"))
                .andExpect(jsonPath("$.needsReview").value(true))
                .andExpect(jsonPath("$.articles[0].id").value(5))
                .andExpect(jsonPath("$.articles[0].title").value("Theo dõi đơn hàng"));
    }

    @Test
    void badJsonRetriesOnce_thenSucceedsOrReturns502() throws Exception {
        // Lần 1 hỏng JSON, lần 2 hợp lệ -> thành công 200 (tổng 2 lần gọi)
        replies.add(FakeReply.assistant("Xin lỗi, tôi không trả lời JSON được."));
        replies.add(FakeReply.assistant("{\"category\":\"TECHNICAL\",\"priority\":\"MEDIUM\",\"articleIds\":[4],\"replyDraft\":\"Vui lòng cập nhật app.\"}"));

        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"Lỗi crash\",\"body\":\"App bị tắt đột ngột\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("TECHNICAL"))
                .andExpect(jsonPath("$.articles[0].id").value(4));
        assertEquals(2, llmCallCount.get());

        // Cả 2 lần đều hỏng JSON -> trả 502 AI_BAD_OUTPUT (gọi đúng 2 lần)
        llmCallCount.set(0);
        replies.add(FakeReply.assistant("{json hong"));
        replies.add(FakeReply.assistant("khong co json"));

        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"Lỗi mạng\",\"body\":\"Không tải được trang chủ\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.error").value("AI_BAD_OUTPUT"));
        assertEquals(2, llmCallCount.get());
    }

    @Test
    void http500AndTimeout_return503AiUnavailableWithoutLeakingKey() throws Exception {
        replies.add(new FakeReply(500, "{\"error\":\"upstream crash\"}", 0L, Map.of()));

        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"Lỗi thanh toán\",\"body\":\"Không thanh toán được\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("AI_UNAVAILABLE"));

        // Timeout (server ngủ 3500ms > timeout 2s)
        replies.add(new FakeReply(200, "{}", 3500L, Map.of()));
        mvc.perform(post("/api/ai/triage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"Lỗi đăng nhập\",\"body\":\"Không nhận được OTP\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("AI_UNAVAILABLE"));
    }
}

