package vn.rikkei.helpdesk.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import vn.rikkei.helpdesk.article.ArticleRepository;
import vn.rikkei.helpdesk.common.BusinessException;

class AiCacheTtlTest {

    static class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceSeconds(long seconds) {
            this.current = this.current.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    @Test
    void cacheExpiresAfterExactTenMinutes() {
        ArticleRepository articleRepository = mock(ArticleRepository.class);
        when(articleRepository.findAllByOrderByIdAsc()).thenReturn(List.of());

        LlmClient llmClient = mock(LlmClient.class);
        when(llmClient.getModel()).thenReturn("mock-model");
        when(llmClient.chatCompletion(anyString(), anyString()))
                .thenReturn("{\"category\":\"ACCOUNT\",\"priority\":\"LOW\",\"articleIds\":[],\"replyDraft\":\"Lần 1\"}")
                .thenReturn("{\"category\":\"ACCOUNT\",\"priority\":\"MEDIUM\",\"articleIds\":[],\"replyDraft\":\"Lần 2\"}");

        MutableClock clock = new MutableClock(Instant.parse("2026-12-03T01:00:00Z"));
        AiTriageService service = new AiTriageService(
                articleRepository,
                llmClient,
                new TriageOutputParser(new ObjectMapper()),
                clock);

        TriageResponse res1 = service.triage(new TriageRequest("  Hỏi Tài Khoản  ", "  Nội dung  "));
        assertEquals("Lần 1", res1.replyDraft());

        // Tại 9 phút 59 giây (599s) vẫn còn hiệu lực cache -> không gọi LLM
        clock.advanceSeconds(599);
        TriageResponse res2 = service.triage(new TriageRequest("hỏi tài khoản", "nội dung"));
        assertEquals("Lần 1", res2.replyDraft());
        verify(llmClient, times(1)).chatCompletion(anyString(), anyString());

        // Đúng mốc 10 phút (600s) -> hết hạn cache, gọi LLM lại
        clock.advanceSeconds(1);
        TriageResponse res3 = service.triage(new TriageRequest("hỏi tài khoản", "nội dung"));
        assertEquals("Lần 2", res3.replyDraft());
        verify(llmClient, times(2)).chatCompletion(anyString(), anyString());
    }

    @Test
    void cacheDoesNotStoreErrorsAndIsolatesDistinctKeys() {
        ArticleRepository articleRepository = mock(ArticleRepository.class);
        when(articleRepository.findAllByOrderByIdAsc()).thenReturn(List.of());

        LlmClient llmClient = mock(LlmClient.class);
        when(llmClient.getModel()).thenReturn("mock-model");
        when(llmClient.chatCompletion(anyString(), anyString()))
                .thenThrow(new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE", "Lỗi tạm thời"))
                .thenReturn("bad-json-1")
                .thenReturn("bad-json-2")
                .thenReturn("{\"category\":\"BILLING\",\"priority\":\"HIGH\",\"articleIds\":[],\"replyDraft\":\"Thành công\"}")
                .thenReturn("{\"category\":\"SHIPPING\",\"priority\":\"LOW\",\"articleIds\":[],\"replyDraft\":\"Khác khóa\"}");

        MutableClock clock = new MutableClock(Instant.parse("2026-12-03T01:00:00Z"));
        AiTriageService service = new AiTriageService(
                articleRepository,
                llmClient,
                new TriageOutputParser(new ObjectMapper()),
                clock);

        // Lỗi 503 không được cache
        assertThrows(BusinessException.class, () -> service.triage(new TriageRequest("ab", "c")));
        // Lỗi 502 (2 lần bad json) cũng không được cache
        assertThrows(BusinessException.class, () -> service.triage(new TriageRequest("ab", "c")));
        // Lần gọi hợp lệ tiếp theo vẫn gọi LLM và lúc này mới được cache
        TriageResponse ok = service.triage(new TriageRequest("ab", "c"));
        assertEquals("Thành công", ok.replyDraft());
        assertEquals("Thành công", service.triage(new TriageRequest("AB", "C")).replyDraft());

        // ("a", "bc") có cùng chuỗi ghép "abc" nhưng khác (subject, body) -> không trúng nhầm cache của ("ab", "c")
        TriageResponse distinct = service.triage(new TriageRequest("a", "bc"));
        assertEquals("Khác khóa", distinct.replyDraft());
        verify(llmClient, times(5)).chatCompletion(anyString(), anyString());
    }

    @Test
    void cacheHandlesConcurrentRequestsSafely() throws Exception {
        ArticleRepository articleRepository = mock(ArticleRepository.class);
        when(articleRepository.findAllByOrderByIdAsc()).thenReturn(List.of());

        AtomicInteger calls = new AtomicInteger(0);
        LlmClient llmClient = mock(LlmClient.class);
        when(llmClient.getModel()).thenReturn("mock-model");
        when(llmClient.chatCompletion(anyString(), anyString())).thenAnswer(inv -> {
            calls.incrementAndGet();
            return "{\"category\":\"TECHNICAL\",\"priority\":\"MEDIUM\",\"articleIds\":[],\"replyDraft\":\"OK\"}";
        });

        AiTriageService service = new AiTriageService(
                articleRepository,
                llmClient,
                new TriageOutputParser(new ObjectMapper()),
                Clock.systemUTC());

        // Làm ấm trước 1 khóa để các luồng đồng thời đọc từ cache + tạo thêm khóa khác
        service.triage(new TriageRequest("Shared", "Body"));

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<TriageResponse>> tasks = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                final int idx = i;
                tasks.add(() -> idx % 2 == 0
                        ? service.triage(new TriageRequest(" shared ", " body "))
                        : service.triage(new TriageRequest("Unique-" + idx, "Body-" + idx)));
            }
            List<Future<TriageResponse>> futures = pool.invokeAll(tasks);
            for (Future<TriageResponse> f : futures) {
                assertEquals("TECHNICAL", f.get().category());
                assertEquals("OK", f.get().replyDraft());
            }
        } finally {
            pool.shutdownNow();
        }
        // 1 lần làm ấm + 8 khóa unique lẻ = 9 lần gọi (8 khóa chẵn đều trúng cache)
        assertEquals(9, calls.get());
    }
}
