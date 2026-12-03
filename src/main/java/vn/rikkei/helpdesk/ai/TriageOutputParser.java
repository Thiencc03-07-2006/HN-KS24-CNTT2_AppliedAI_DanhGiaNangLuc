package vn.rikkei.helpdesk.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import vn.rikkei.helpdesk.ai.LlmClient.InvalidModelOutputException;
import vn.rikkei.helpdesk.article.Article;

/** Phân tích và kiểm định an toàn đầu ra JSON từ LLM trước khi trả cho client. */
@Component
public class TriageOutputParser {

    private static final Set<String> ALLOWED_CATEGORIES = Set.of("ACCOUNT", "BILLING", "TECHNICAL", "SHIPPING");
    private static final Set<String> ALLOWED_PRIORITIES = Set.of("LOW", "MEDIUM", "HIGH", "URGENT");
    private static final int MAX_ARTICLES = 3;
    private static final int MAX_REPLY_DRAFT_LENGTH = 1000;
    private static final Pattern MARKDOWN_FENCE = Pattern.compile("```(?:[a-zA-Z0-9_-]+)?\\s*([\\s\\S]*?)```");

    private final ObjectMapper objectMapper;

    public TriageOutputParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** Phân tích nội dung thô từ assistant (hỗ trợ code fence và chữ thừa) thành JsonNode object. */
    public JsonNode parseJsonObject(String content) {
        if (content == null || content.isBlank()) {
            throw new InvalidModelOutputException("Nội dung trả về của LLM rỗng");
        }

        Matcher fenceMatcher = MARKDOWN_FENCE.matcher(content);
        while (fenceMatcher.find()) {
            String insideFence = fenceMatcher.group(1);
            JsonNode fromFence = tryExtractObject(insideFence);
            if (fromFence != null) {
                return fromFence;
            }
        }

        JsonNode fromRaw = tryExtractObject(content);
        if (fromRaw != null) {
            return fromRaw;
        }
        throw new InvalidModelOutputException("Không đọc được đối tượng JSON hợp lệ từ LLM");
    }

    /** Chuẩn hóa enum, đối chiếu article ID với DB và cắt replyDraft theo đúng quy tắc 4.3.3. */
    public TriageResponse sanitize(JsonNode modelJson, List<Article> dbArticles, String modelName) {
        String category = normalizeEnum(modelJson.path("category"), ALLOWED_CATEGORIES);
        String priority = normalizeEnum(modelJson.path("priority"), ALLOWED_PRIORITIES);
        boolean needsReview = (category == null || priority == null);
        List<TriageResponse.ArticleItem> articles = sanitizeArticles(modelJson.path("articleIds"), dbArticles);
        String replyDraft = sanitizeReplyDraft(modelJson.path("replyDraft"));
        return new TriageResponse(category, priority, articles, replyDraft, needsReview, modelName);
    }

    private JsonNode tryExtractObject(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("[")) {
            try {
                JsonNode direct = objectMapper.readTree(trimmed);
                if (direct != null && !direct.isObject()) {
                    return null;
                }
            } catch (JsonProcessingException ignored) {
                // Không phải JSON array hợp lệ trọn vẹn, tiếp tục tìm khối '{...}'.
            }
        }
        int searchFrom = 0;
        while (searchFrom < text.length()) {
            int start = text.indexOf('{', searchFrom);
            if (start < 0) {
                return null;
            }
            int end = findMatchingClosingBrace(text, start);
            if (end > start) {
                String slice = text.substring(start, end + 1);
                try {
                    JsonNode node = objectMapper.readTree(slice);
                    if (node != null && node.isObject()) {
                        return node;
                    }
                } catch (JsonProcessingException ignored) {
                    // Thử vị trí '{' tiếp theo nếu đoạn hiện tại không phải JSON object hợp lệ.
                }
            }
            searchFrom = start + 1;
        }
        return null;
    }

    /** Tìm dấu '}' cân bằng với dấu '{' tại start (bỏ qua ngoặc nằm trong chuỗi JSON). */
    private static int findMatchingClosingBrace(String text, int start) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (ch == '\\') {
                    escaped = true;
                } else if (ch == '"') {
                    inString = false;
                }
            } else {
                if (ch == '"') {
                    inString = true;
                } else if (ch == '{') {
                    depth++;
                } else if (ch == '}') {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    private static String normalizeEnum(JsonNode node, Set<String> allowed) {
        if (!node.isTextual()) {
            return null;
        }
        String normalized = node.asText().trim().toUpperCase(Locale.ROOT);
        return allowed.contains(normalized) ? normalized : null;
    }

    private static List<TriageResponse.ArticleItem> sanitizeArticles(JsonNode idsNode, List<Article> dbArticles) {
        if (!idsNode.isArray()) {
            return List.of();
        }
        Map<Long, Article> byId = new HashMap<>();
        for (Article article : dbArticles) {
            byId.put(article.getId(), article);
        }

        List<TriageResponse.ArticleItem> result = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (JsonNode element : idsNode) {
            if (!element.isIntegralNumber() || !element.canConvertToLong()) {
                continue;
            }
            long id = element.longValue();
            if (!seen.add(id)) {
                continue;
            }
            Article dbArticle = byId.get(id);
            if (dbArticle == null) {
                continue;
            }
            result.add(new TriageResponse.ArticleItem(dbArticle.getId(), dbArticle.getTitle()));
            if (result.size() >= MAX_ARTICLES) {
                break;
            }
        }
        return result;
    }

    private static String sanitizeReplyDraft(JsonNode node) {
        if (!node.isTextual()) {
            return "";
        }
        String trimmed = node.asText().trim();
        if (trimmed.length() > MAX_REPLY_DRAFT_LENGTH) {
            return trimmed.substring(0, MAX_REPLY_DRAFT_LENGTH);
        }
        return trimmed;
    }
}
