package vn.rikkei.helpdesk.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;
import vn.rikkei.helpdesk.article.ArticleRepository;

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
    void cacheExpiresAfterTenMinutes() {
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

        TriageRequest req1 = new TriageRequest("  Hỏi Tài Khoản  ", "  Nội dung  ");
        TriageResponse res1 = service.triage(req1);
        assertEquals("Lần 1", res1.replyDraft());

        // Sau 9 phút vẫn còn hiệu lực cache -> không gọi LLM
        clock.advanceSeconds(9 * 60);
        TriageResponse res2 = service.triage(new TriageRequest("hỏi tài khoản", "nội dung"));
        assertEquals("Lần 1", res2.replyDraft());
        verify(llmClient, times(1)).chatCompletion(anyString(), anyString());

        // Quá 10 phút -> hết hạn cache, gọi LLM lại
        clock.advanceSeconds(61);
        TriageResponse res3 = service.triage(new TriageRequest("hỏi tài khoản", "nội dung"));
        assertEquals("Lần 2", res3.replyDraft());
        verify(llmClient, times(2)).chatCompletion(anyString(), anyString());
    }
}

