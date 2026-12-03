package vn.rikkei.helpdesk.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Field;
import java.util.List;
import org.junit.jupiter.api.Test;
import vn.rikkei.helpdesk.ai.LlmClient.InvalidModelOutputException;
import vn.rikkei.helpdesk.article.Article;

class TriageOutputParserTest {

    private final TriageOutputParser parser = new TriageOutputParser(new ObjectMapper());

    private List<Article> sampleArticles() {
        return List.of(
                article(1L, "Đổi mật khẩu tài khoản", "ACCOUNT"),
                article(2L, "Khôi phục tài khoản bị khoá", "ACCOUNT"),
                article(3L, "Hoàn tiền khi bị trừ tiền hai lần", "BILLING"),
                article(4L, "Ứng dụng bị treo khi mở", "TECHNICAL"),
                article(5L, "Theo dõi đơn hàng", "SHIPPING")
        );
    }

    private static Article article(Long id, String title, String category) {
        Article a = new Article();
        setField(a, "id", id);
        setField(a, "title", title);
        setField(a, "category", category);
        setField(a, "content", "Nội dung mẫu");
        return a;
    }

    private static void setField(Object target, String name, Object value) {
        try {
            Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void validJsonAndNormalization_sanitizesFieldsCorrectly() {
        JsonNode node = parser.parseJsonObject(
                "{\"category\":\"billing\",\"priority\":\"urgent\",\"articleIds\":[3,5],\"replyDraft\":\"  Chào bạn  \"}");
        TriageResponse res = parser.sanitize(node, sampleArticles(), "gemini-2.5-flash");
        assertEquals("BILLING", res.category());
        assertEquals("URGENT", res.priority());
        assertFalse(res.needsReview());
        assertEquals(2, res.articles().size());
        assertEquals("Hoàn tiền khi bị trừ tiền hai lần", res.articles().get(0).title());
        assertEquals("Chào bạn", res.replyDraft());
        assertEquals("gemini-2.5-flash", res.model());
    }

    @Test
    void markdownFenceAndProseAndBracesInsideString_parsesCorrectly() {
        String raw = """
                Giải thích {tham khảo} trước:
                ```text
                Không phải json
                ```
                ```json
                {"category":"TECHNICAL","priority":"HIGH","articleIds":[4],"replyDraft":"Thử mã {RETRY-1} nhé."}
                ```
                Lưu ý {ngoài JSON} phía sau.""";
        JsonNode node = parser.parseJsonObject(raw);
        TriageResponse res = parser.sanitize(node, sampleArticles(), "mock-model");
        assertEquals("TECHNICAL", res.category());
        assertEquals("HIGH", res.priority());
        assertEquals("Thử mã {RETRY-1} nhé.", res.replyDraft());
        assertEquals(List.of(new TriageResponse.ArticleItem(4L, "Ứng dụng bị treo khi mở")), res.articles());
    }

    @Test
    void malformedOrNonObjectOutput_throwsInvalidModelOutput() {
        assertThrows(InvalidModelOutputException.class, () -> parser.parseJsonObject(null));
        assertThrows(InvalidModelOutputException.class, () -> parser.parseJsonObject("   "));
        assertThrows(InvalidModelOutputException.class, () -> parser.parseJsonObject("Không có JSON"));
        assertThrows(InvalidModelOutputException.class, () -> parser.parseJsonObject("{\"category\":\"BILLING\""));
        assertThrows(InvalidModelOutputException.class, () -> parser.parseJsonObject("{\"category\":\"BILLING\",}"));
        assertThrows(InvalidModelOutputException.class, () -> parser.parseJsonObject("[1, 2, 3]"));
        assertThrows(InvalidModelOutputException.class, () -> parser.parseJsonObject("[{\"category\":\"BILLING\"}]"));
        assertThrows(InvalidModelOutputException.class, () -> parser.parseJsonObject("\"string\""));
    }

    @Test
    void missingFieldsNullsWrongTypesAndInvalidEnums_handledSafely() {
        JsonNode emptyObj = parser.parseJsonObject("{}");
        TriageResponse emptyRes = parser.sanitize(emptyObj, sampleArticles(), "m");
        assertNull(emptyRes.category());
        assertNull(emptyRes.priority());
        assertTrue(emptyRes.needsReview());
        assertTrue(emptyRes.articles().isEmpty());
        assertEquals("", emptyRes.replyDraft());

        JsonNode weirdObj = parser.parseJsonObject("""
                {
                  "category": 123,
                  "priority": "CRITICAL_FAKE",
                  "articleIds": "3",
                  "replyDraft": null
                }""");
        TriageResponse weirdRes = parser.sanitize(weirdObj, sampleArticles(), "m");
        assertNull(weirdRes.category());
        assertNull(weirdRes.priority());
        assertTrue(weirdRes.needsReview());
        assertTrue(weirdRes.articles().isEmpty());
        assertEquals("", weirdRes.replyDraft());

        JsonNode nullCategory = parser.parseJsonObject(
                "{\"category\":null,\"priority\":\"low\",\"articleIds\":[],\"replyDraft\":[\"not-text\"]}");
        TriageResponse nullCatRes = parser.sanitize(nullCategory, sampleArticles(), "m");
        assertNull(nullCatRes.category());
        assertEquals("LOW", nullCatRes.priority());
        assertTrue(nullCatRes.needsReview());
        assertEquals("", nullCatRes.replyDraft());
    }

    @Test
    void articleIds_filtersFakeNonIntegerDuplicatesAndCapsAtThreeAndTruncatesDraft() {
        String draft = "  " + "a".repeat(1205) + "  ";
        JsonNode node = parser.parseJsonObject(
                "{\"category\":\"ACCOUNT\",\"priority\":\"MEDIUM\",\"articleIds\":[9999,-1,0,\"3\",3.5,true,5,2,5,1,4],\"replyDraft\":\"" + draft + "\"}");
        TriageResponse res = parser.sanitize(node, sampleArticles(), "m");
        assertEquals(List.of(5L, 2L, 1L), res.articles().stream().map(TriageResponse.ArticleItem::id).toList());
        assertEquals(1000, res.replyDraft().length());
        assertEquals("a".repeat(1000), res.replyDraft());
    }
}

