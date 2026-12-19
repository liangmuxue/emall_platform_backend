package com.emall.mini.advisor;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.Period;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.emall.api.ApiException;
import com.emall.mini.auth.MemberContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Service
public class MiniAdvisorService {

    private static final Logger log = LoggerFactory.getLogger(MiniAdvisorService.class);
    private static final int VECTOR_SIZE = 1024;
    private static final List<Knowledge> KNOWLEDGE = List.of(
            new Knowledge(1, "睡眠", "睡眠不太好时，尽量固定起床时间，下午少喝浓茶和咖啡，睡前一小时少看手机。连续两周都睡不好，或者白天非常困，要去看医生，不要自己加服助眠药。"),
            new Knowledge(2, "记录血压", "量血压前先坐下休息几分钟，把高压、低压和测量时间记下来。尽量在同一时间段测量，方便以后比较。头晕、胸闷时不要只做记录，要及时就医。"),
            new Knowledge(3, "营养补充", "营养保健食品不能代替药物，也不能代替正餐。选购时看清适宜人群和食用方法。正在吃药或有慢性病时，先问医生或药师。"),
            new Knowledge(4, "记录血糖", "记录血糖时写上数值、是否空腹和测量时间。饮食、运动和用药都会让读数变化。数值突然很高或很低，或者有明显不适，要联系医生。"),
            new Knowledge(5, "服药提醒", "按包装说明和医嘱服药，不要自行加量或停药。漏服时不要一次补吃双倍，按说明书或药师的说法处理。")
    );

    private final ObjectMapper json;
    private final JdbcTemplate jdbc;
    private final RestClient qdrant;
    private final RestClient ollama;
    private final RestClient deepseek;
    private final RestClient siliconflow;
    private final String qdrantKey;
    private final String deepseekKey;
    private final String siliconflowKey;
    private final String advisorModel;
    private final String embedModel;
    private final String collection;
    private final String productCollection;
    private final Object seedLock = new Object();
    private volatile boolean seeded;

    public MiniAdvisorService(
            ObjectMapper json,
            JdbcTemplate jdbc,
            @Value("${emall.qdrant-url}") String qdrantUrl,
            @Value("${emall.qdrant-api-key:}") String qdrantKey,
            @Value("${emall.ollama-url}") String ollamaUrl,
            @Value("${emall.deepseek-api-key:}") String deepseekKey,
            @Value("${emall.siliconflow-api-key:}") String siliconflowKey,
            @Value("${emall.siliconflow-base-url:https://api.siliconflow.cn/v1}") String siliconflowBaseUrl,
            @Value("${emall.advisor-chat-model:XingChenAGI/Xing4.1-Preview}") String advisorModel,
            @Value("${emall.advisor-embed-model:bge-m3}") String embedModel,
            @Value("${emall.advisor-collection:health_knowledge}") String collection,
            @Value("${emall.advisor-product-collection:product_advice}") String productCollection
    ) {
        this.json = json;
        this.jdbc = jdbc;
        this.qdrantKey = qdrantKey == null ? "" : qdrantKey.trim();
        this.deepseekKey = deepseekKey == null ? "" : deepseekKey.trim();
        this.siliconflowKey = siliconflowKey == null ? "" : siliconflowKey.trim();
        this.advisorModel = advisorModel == null || advisorModel.isBlank()
                ? "XingChenAGI/Xing4.1-Preview" : advisorModel.trim();
        this.embedModel = embedModel;
        this.collection = collection;
        this.productCollection = productCollection;
        this.qdrant = client(qdrantUrl, 20);
        this.ollama = client(ollamaUrl, 60);
        this.deepseek = client("https://api.deepseek.com", 60);
        this.siliconflow = client(siliconflowBaseUrl, 90);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warm() {
        Thread thread = new Thread(() -> {
            try {
                ensureKnowledge();
            } catch (Exception exception) {
                log.warn("Advisor knowledge warm skipped");
            }
            syncOnSale();
        }, "advisor-seed");
        thread.setDaemon(true);
        thread.start();
    }

    public void syncProduct(long spuId) {
        try {
            ensureProductCollection();
            ProductText product = loadProduct(spuId);
            if (product == null) {
                deletePoint(productCollection, spuId);
                return;
            }
            upsertProduct(product, embed(product.embedText()));
        } catch (Exception exception) {
            log.warn("Product advice sync skipped for {}", spuId);
        }
    }

    public Map<String, Object> ask(String message, List<Map<String, String>> history, boolean advise) {
        String text = message == null ? "" : message.trim();
        if (text.isBlank()) {
            throw new ApiException(400, "请输入想咨询的问题");
        }
        if (qdrantKey.isBlank() || siliconflowKey.isBlank()) {
            throw new ApiException(503, "健康顾问还没有配置");
        }
        try {
            ensureKnowledge();
        } catch (RuntimeException exception) {
            log.warn("Advisor knowledge skipped: {}", exception.toString());
        }
        try {
            ensureProductCollection();
        } catch (RuntimeException exception) {
            log.warn("Advisor product collection skipped: {}", exception.toString());
        }
        boolean health = advise || healthRelated(text);
        String profile = health ? profile() : "";
        List<String> snippets = List.of();
        Map<Long, Map<String, Object>> candidates = Map.of();
        if (health) {
            try {
                String query = profile.isBlank() ? text : text + "。" + profile.replace('\n', '，');
                List<Double> vector = embed(clip(query, 1000));
                snippets = search(collection, vector, 4, 0.40);
                candidates = topTwo(sellable(searchIds(productCollection, vector, 8, 0.4)));
                if (candidates.size() < 2) {
                    candidates = topTwo(sellable(searchIds(productCollection, vector, 8, 0)));
                }
            } catch (ApiException exception) {
                log.warn("Advisor search skipped: {}", exception.getMessage());
            }
        }
        Answer answer = complete(text, history, snippets, profile, candidates, advise);
        List<Map<String, Object>> products = new ArrayList<>();
        if (health) {
            for (Long id : answer.productIds()) {
                if (products.size() >= 2) {
                    break;
                }
                if (candidates.containsKey(id)) {
                    products.add(candidates.get(id));
                }
            }
            for (Map<String, Object> card : candidates.values()) {
                if (products.size() >= 2) {
                    break;
                }
                boolean already = products.stream().anyMatch(item -> item.get("id").equals(card.get("id")));
                if (!already) {
                    products.add(card);
                }
            }
        }
        String reply = answer.reply();
        if (advise && !reply.contains("不能替代医院诊断")) {
            reply = "本内容仅健康科普参考，不能替代医院诊断和医生处方。\n" + reply;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reply", reply);
        data.put("products", products);
        return data;
    }

    private void ensureKnowledge() {
        if (seeded) {
            return;
        }
        synchronized (seedLock) {
            if (seeded) {
                return;
            }
            if (!collectionExists(collection)) {
                createCollection(collection);
            }
            if (countPoints(collection) == 0) {
                for (Knowledge item : KNOWLEDGE) {
                    upsert(item, embed(item.text()));
                }
            }
            seeded = true;
        }
    }

    private boolean collectionExists(String name) {
        try {
            qdrant.get()
                    .uri("/collections/{name}", name)
                    .header("api-key", qdrantKey)
                    .retrieve()
                    .toBodilessEntity();
            return true;
        } catch (RestClientResponseException exception) {
            if (exception.getStatusCode().value() == 404) {
                return false;
            }
            log.warn("Qdrant collection check failed: {}", exception.getStatusCode().value());
            throw new ApiException(502, "健康顾问暂时连不上知识库");
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            log.warn("Qdrant collection check failed");
            throw new ApiException(502, "健康顾问暂时连不上知识库");
        }
    }

    private void createCollection(String name) {
        Map<String, Object> body = Map.of("vectors", Map.of("size", VECTOR_SIZE, "distance", "Cosine"));
        try {
            qdrant.put()
                    .uri("/collections/{name}", name)
                    .header("api-key", qdrantKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientResponseException exception) {
            if (exception.getStatusCode().value() == 409) {
                return;
            }
            log.warn("Qdrant create collection failed: {}", exception.getStatusCode().value());
            throw new ApiException(502, "健康顾问暂时连不上知识库");
        } catch (Exception exception) {
            log.warn("Qdrant create collection failed");
            throw new ApiException(502, "健康顾问暂时连不上知识库");
        }
    }

    private int countPoints(String name) {
        JsonNode root = qdrantPost("/collections/" + name + "/points/count", Map.of("exact", true));
        return root.path("result").path("count").asInt(0);
    }

    private void upsert(Knowledge item, List<Double> vector) {
        Map<String, Object> point = new LinkedHashMap<>();
        point.put("id", item.id());
        point.put("vector", vector);
        point.put("payload", Map.of("title", item.title(), "text", item.text()));
        qdrantPut("/collections/" + collection + "/points?wait=true", Map.of("points", List.of(point)));
    }

    private static Map<Long, Map<String, Object>> topTwo(Map<Long, Map<String, Object>> cards) {
        Map<Long, Map<String, Object>> top = new LinkedHashMap<>();
        for (Map.Entry<Long, Map<String, Object>> entry : cards.entrySet()) {
            if (top.size() >= 2) {
                break;
            }
            top.put(entry.getKey(), entry.getValue());
        }
        return top;
    }

    private List<String> search(String name, List<Double> vector, int limit, double threshold) {
        JsonNode root = searchRaw(name, vector, limit, threshold);
        List<String> snippets = new ArrayList<>();
        for (JsonNode hit : root.path("result")) {
            String title = hit.path("payload").path("title").asText("");
            String text = hit.path("payload").path("text").asText("");
            if (!text.isBlank()) {
                snippets.add(title.isBlank() ? text : title + "：" + text);
            }
        }
        return snippets;
    }

    private List<Long> searchIds(String name, List<Double> vector, int limit, double threshold) {
        JsonNode root = searchRaw(name, vector, limit, threshold);
        List<Long> ids = new ArrayList<>();
        for (JsonNode hit : root.path("result")) {
            long id = hit.path("id").asLong(0);
            if (id > 0) {
                ids.add(id);
            }
        }
        return ids;
    }

    private JsonNode searchRaw(String name, List<Double> vector, int limit, double threshold) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("vector", vector);
        body.put("limit", limit);
        body.put("with_payload", true);
        body.put("score_threshold", threshold);
        return qdrantPost("/collections/" + name + "/points/search", body);
    }

    private List<Double> embed(String text) {
        JsonNode root = ollamaPost("/api/embed", Map.of("model", embedModel, "input", text));
        JsonNode vector = root.path("embeddings").path(0);
        List<Double> values = new ArrayList<>();
        vector.forEach(node -> values.add(node.asDouble()));
        if (values.size() != VECTOR_SIZE) {
            log.warn("Unexpected embedding size: {}", values.size());
            throw new ApiException(502, "健康顾问暂时不能回答");
        }
        return values;
    }

    private Answer complete(
            String message,
            List<Map<String, String>> history,
            List<String> snippets,
            String profile,
            Map<Long, Map<String, Object>> candidates,
            boolean advise
    ) {
        List<Map<String, Object>> messages = new ArrayList<>();
        String system = """
                你是颐健优选的健康顾问，回答要专业、准确、可核对。
                只提供日常饮食、作息和健康管理参考。不能诊断疾病，不能开药，不能给出用药剂量，不能建议停药或换药，不能替代医生或药师。
                先直接回答用户的问题，再说明依据、适用条件和需要注意的边界。把原因、做法和例外讲完整，不要为了简短省略关键内容。
                结论必须能从用户问题、档案、知识库片段或附件文字里核对。没有依据的病名、数值、疗效、指南条文和文献不要写。
                档案里没写的结论不要编。没填的项目如实说明还没填，不要改判，不要写患有高血压、糖尿病、肥胖症这类诊断。
                知识库有相关片段时，以片段为准，不要和片段矛盾。知识库没有时，只给稳妥的日常参考，并说明这是一般性建议。
                不要提药品，不要说用户正在吃某种药或保健品。
                推荐商品只能说成可以考虑，不能说能治疗。可以提商品名称，不要写价格。
                只能从候选商品里挑选。健康相关时 productIds 必须正好两件，两件都写进回答。与健康无关时 productIds 为空数组。
                用规范、清楚的书面说明。只返回 JSON：{"reply":"回答","productIds":[1,2]}
                今天是%s。问日期时用这一天回答。
                """.formatted(todayText());
        if (advise) {
            system += """

                    第一句必须是：本内容仅健康科普参考，不能替代医院诊断和医生处方。
                    按【身体情况】【饮食建议】【作息与生活方式】分段写完整。
                    【身体情况】只用档案里写好的结论，不要改判，没填的说还没填。禁止写患有高血压、糖尿病、肥胖症。
                    每一段都写清依据、具体做法和需要留意的情况。
                    商品正好两件，写进饮食或作息建议里，不要单独成段。
                    """;
        } else {
            system += """

                    先回答用户这句话。问饮食、睡眠、作息、烟酒、血压、血糖或日常保养时，结合档案结论和知识库片段，不要复述整份档案。
                    这类问题 productIds 必须正好两件，两件都说成可以考虑。与健康无关时 productIds 必须是空数组，不要写免责声明。
                    健康相关的回答要写清判断依据、可执行的日常做法，以及什么情况下应该就医或咨询医生、药师。
                    """;
        }
        boolean attachment = message != null && message.contains("附件里看到的内容");
        if (attachment) {
            system += """

                    这条消息带了用户上传的图片或报告，看得见的文字在「附件里看到的内容」。
                    这一条不受「不要提药品」限制：文字里有药品、保健品或食物名称时，第一句就写出名称和规格，不要说看不清，也不要说无法确认具体是什么药。
                    接着说明它一般用于什么、常见注意事项、哪些情况需要问医生或药师。依据只用来自附件和知识库的内容。
                    名称只能用附件里写明的，没有出现的药名不要编。不要建议剂量、停药或换药。
                    """;
        }
        messages.add(Map.of("role", "system", "content", system));
        messages.addAll(historyMessages(history));
        messages.add(Map.of("role", "user", "content", userContent(message, snippets, profile, candidates, advise || healthRelated(message))));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", advisorModel);
        body.put("messages", messages);
        body.put("response_format", Map.of("type", "json_object"));
        body.put("enable_thinking", false);
        body.put("max_tokens", 2400);
        JsonNode root = siliconflowPost("/chat/completions", body);
        String content = messageText(root);
        if (content.isBlank()) {
            log.warn("Advisor model returned empty content, finish={}, message={}",
                    root.path("choices").path(0).path("finish_reason").asText(""),
                    clip(root.path("choices").path(0).path("message").toString(), 240));
            List<Map<String, Object>> retry = new ArrayList<>();
            retry.add(Map.of("role", "system", "content", """
                    你是健康顾问。回答要专业、准确、可核对。只谈日常怎么吃、怎么安排作息，不能诊断，不能说能治疗疾病，不能给出用药剂量，不能建议停药或换药。
                    先回答问题，再写清依据、做法和需要注意的边界。没有依据的结论不要写。
                    从候选商品里选两件，写进回答，说成可以考虑，编号放进 productIds。不要写价格。
                    只返回 JSON：{"reply":"回答","productIds":[1,2]}
                    """));
            retry.add(Map.of("role", "user", "content", userContent(message, snippets, profile, candidates, true)));
            body.put("messages", retry);
            body.put("max_tokens", 2400);
            root = siliconflowPost("/chat/completions", body);
            content = messageText(root);
        }
        if (content.isBlank()) {
            if (advise || !candidates.isEmpty()) {
                return everydayFallback(candidates);
            }
            throw new ApiException(502, "健康顾问暂时不能回答");
        }
        return parseAnswer(content);
    }

    private Answer everydayFallback(Map<Long, Map<String, Object>> candidates) {
        List<Long> ids = new ArrayList<>();
        StringBuilder names = new StringBuilder();
        for (Map<String, Object> card : candidates.values()) {
            if (ids.size() >= 2) {
                break;
            }
            Object id = card.get("id");
            if (id instanceof Number number) {
                ids.add(number.longValue());
            }
            if (!names.isEmpty()) {
                names.append("、");
            }
            names.append(card.get("name"));
        }
        String reply = names.isEmpty()
                ? "日常可以吃得清淡一些，少油少盐，蔬菜和粗粮多安排一些。这只是日常参考，不是诊断，也不能代替医生。"
                : "日常可以吃得清淡一些，少油少盐，蔬菜、粗粮和鱼可以多安排。可以考虑" + names + "。这只是日常参考，不是诊断，也不能代替医生。";
        return new Answer(reply, ids);
    }

    private static String messageText(JsonNode root) {
        JsonNode content = root.path("choices").path(0).path("message").path("content");
        if (content.isArray()) {
            StringBuilder text = new StringBuilder();
            for (JsonNode part : content) {
                if (part.isTextual()) {
                    text.append(part.asText());
                } else {
                    text.append(part.path("text").asText(""));
                }
            }
            return text.toString().trim();
        }
        return content.asText("").trim();
    }

    private Answer parseAnswer(String content) {
        String raw = content;
        if (raw.startsWith("```")) {
            int start = raw.indexOf('\n');
            int end = raw.lastIndexOf("```");
            if (start >= 0 && end > start) {
                raw = raw.substring(start + 1, end).trim();
            }
        }
        try {
            JsonNode node = json.readTree(raw);
            String reply = node.path("reply").asText("").trim();
            List<Long> ids = new ArrayList<>();
            for (JsonNode id : node.path("productIds")) {
                long value = id.asLong(0);
                if (value > 0 && !ids.contains(value)) {
                    ids.add(value);
                }
            }
            if (!reply.isBlank()) {
                return new Answer(reply, ids);
            }
        } catch (Exception exception) {
            log.warn("Advisor reply was not json");
        }
        if (content.isBlank()) {
            throw new ApiException(502, "健康顾问暂时不能回答");
        }
        return new Answer(content, List.of());
    }

    private static boolean healthRelated(String text) {
        return text != null && HEALTH_QUESTION.matcher(text).find();
    }

    private static String todayText() {
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        String week = switch (today.getDayOfWeek()) {
            case MONDAY -> "星期一";
            case TUESDAY -> "星期二";
            case WEDNESDAY -> "星期三";
            case THURSDAY -> "星期四";
            case FRIDAY -> "星期五";
            case SATURDAY -> "星期六";
            case SUNDAY -> "星期日";
        };
        return today.getYear() + "年" + today.getMonthValue() + "月" + today.getDayOfMonth() + "日，" + week;
    }

    private static final Pattern HEALTH_QUESTION = Pattern.compile(
            "吃|食|饭|菜|睡|觉|作息|烟|酒|血压|血糖|体重|营养|保养|运动|锻炼|失眠|头晕|胸闷|养生|习惯|盐|甜|体质|补充|不舒服|难受|健康|心脏|血管|血脂|胆固醇|肠胃|骨骼|报告|化验|检查|附件");

    private String userContent(
            String message,
            List<String> snippets,
            String profile,
            Map<Long, Map<String, Object>> candidates,
            boolean includeContext
    ) {
        StringBuilder content = new StringBuilder();
        int limit = message != null && message.contains("附件里看到的内容") ? 2200 : 1200;
        content.append("问题：").append(clip(message, limit));
        if (!includeContext) {
            return content.toString();
        }
        if (!profile.isBlank()) {
            content.append("\n\n这位会员本次可用的档案：\n").append(profile);
        }
        if (snippets.isEmpty()) {
            content.append("\n\n知识库没有检索到相关片段。");
        } else {
            content.append("\n\n知识库片段：");
            for (String snippet : snippets) {
                content.append("\n- ").append(snippet);
            }
        }
        if (candidates.isEmpty()) {
            content.append("\n\n没有可推荐的在售商品。");
        } else {
            content.append("\n\n候选商品：");
            for (Map<String, Object> product : candidates.values()) {
                content.append("\n- 编号 ").append(product.get("id"))
                        .append("：").append(product.get("name"));
                String note = clip(String.valueOf(product.get("note")), 120);
                if (!note.isBlank() && !"null".equals(note)) {
                    content.append("，").append(note);
                }
            }
        }
        return content.toString();
    }

    private List<Map<String, Object>> historyMessages(List<Map<String, String>> history) {
        List<Map<String, Object>> messages = new ArrayList<>();
        if (history == null || history.isEmpty()) {
            return messages;
        }
        int start = Math.max(0, history.size() - 8);
        for (int i = start; i < history.size(); i++) {
            Map<String, String> turn = history.get(i);
            if (turn == null) {
                continue;
            }
            boolean assistant = "assistant".equals(turn.get("role"));
            String text = clip(turn.get("text"), assistant ? 800 : 400);
            if (text.isBlank() || text.startsWith("正在")) {
                continue;
            }
            String role = "assistant".equals(turn.get("role")) ? "assistant" : "user";
            messages.add(Map.of("role", role, "content", text));
        }
        return messages;
    }

    private void syncOnSale() {
        try {
            ensureProductCollection();
            List<ProductText> products = loadProducts(null);
            java.util.Set<Long> live = new java.util.HashSet<>();
            for (ProductText product : products) {
                upsertProduct(product, embed(product.embedText()));
                live.add(product.id());
            }
            for (long id : scrollIds(productCollection)) {
                if (!live.contains(id)) {
                    deletePoint(productCollection, id);
                }
            }
            log.info("Product advice synced: {}", live.size());
        } catch (Exception exception) {
            log.warn("Product advice sync skipped: {}", exception.toString());
        }
    }

    private void ensureProductCollection() {
        if (!collectionExists(productCollection)) {
            createCollection(productCollection);
        }
    }

    private ProductText loadProduct(long spuId) {
        List<ProductText> rows = loadProducts(spuId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private List<ProductText> loadProducts(Long spuId) {
        String sql = """
                SELECT s.id, s.category_id, s.product_name, s.subtitle, s.detail_html, s.sales_status, c.category_name
                FROM product_spu s
                JOIN product_category c ON c.id = s.category_id
                WHERE s.sales_status = 'ON_SALE'
                """;
        if (spuId != null) {
            sql += " AND s.id = ?";
            return jdbc.query(sql, (rs, row) -> productText(rs), spuId);
        }
        return jdbc.query(sql, (rs, row) -> productText(rs));
    }

    private static ProductText productText(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ProductText(
                rs.getLong("id"),
                rs.getLong("category_id"),
                rs.getString("product_name"),
                rs.getString("category_name"),
                rs.getString("subtitle") == null ? "" : rs.getString("subtitle"),
                plain(rs.getString("detail_html")),
                rs.getString("sales_status")
        );
    }

    private void upsertProduct(ProductText product, List<Double> vector) {
        Map<String, Object> point = new LinkedHashMap<>();
        point.put("id", product.id());
        point.put("vector", vector);
        point.put("payload", Map.of(
                "spuId", product.id(),
                "name", product.name(),
                "categoryId", product.categoryId()
        ));
        qdrantPut("/collections/" + productCollection + "/points?wait=true", Map.of("points", List.of(point)));
    }

    private void deletePoint(String name, long id) {
        try {
            qdrantPost("/collections/" + name + "/points/delete", Map.of("points", List.of(id)));
        } catch (ApiException exception) {
            log.warn("Product advice delete skipped for {}", id);
        }
    }

    private List<Long> scrollIds(String name) {
        List<Long> ids = new ArrayList<>();
        Object offset = null;
        for (int page = 0; page < 20; page++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("limit", 64);
            body.put("with_payload", false);
            body.put("with_vector", false);
            if (offset != null) {
                body.put("offset", offset);
            }
            JsonNode root = qdrantPost("/collections/" + name + "/points/scroll", body);
            JsonNode points = root.path("result").path("points");
            if (!points.isArray() || points.isEmpty()) {
                break;
            }
            for (JsonNode point : points) {
                long id = point.path("id").asLong(0);
                if (id > 0) {
                    ids.add(id);
                }
            }
            JsonNode next = root.path("result").path("next_page_offset");
            if (next.isMissingNode() || next.isNull()) {
                break;
            }
            offset = next.isNumber() ? next.asLong() : next.asText();
        }
        return ids;
    }

    private Map<Long, Map<String, Object>> sellable(List<Long> ids) {
        Map<Long, Map<String, Object>> cards = new LinkedHashMap<>();
        if (ids == null || ids.isEmpty()) {
            return cards;
        }
        String marks = String.join(",", ids.stream().map(id -> "?").toList());
        boolean member = MemberContext.optional() != null;
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT s.id, s.product_name, s.subtitle, c.category_name,
                       k.id sku_id, k.sale_price, k.member_price, IFNULL(st.available_qty, 0) stock
                FROM product_spu s
                JOIN product_category c ON c.id = s.category_id
                JOIN product_sku k ON k.spu_id = s.id AND k.status = 'ENABLED' AND k.sale_price IS NOT NULL
                LEFT JOIN inventory_stock st ON st.sku_id = k.id
                WHERE s.sales_status = 'ON_SALE' AND s.id IN (%s)
                  AND NOT EXISTS (SELECT 1 FROM product_sku child WHERE child.parent_sku_id = k.id)
                ORDER BY s.id, k.sale_price, k.id
                """.formatted(marks), (rs, row) -> {
            if (rs.getInt("stock") <= 0) {
                return null;
            }
            BigDecimal sale = rs.getBigDecimal("sale_price").setScale(2, RoundingMode.HALF_UP);
            BigDecimal memberPrice = rs.getBigDecimal("member_price");
            BigDecimal price = sale;
            if (member && memberPrice != null && memberPrice.signum() > 0 && memberPrice.compareTo(sale) <= 0) {
                price = memberPrice.setScale(2, RoundingMode.HALF_UP);
            }
            Map<String, Object> card = new LinkedHashMap<>();
            card.put("id", rs.getLong("id"));
            card.put("skuId", rs.getLong("sku_id"));
            card.put("name", rs.getString("product_name"));
            card.put("note", rs.getString("subtitle") == null ? "" : rs.getString("subtitle"));
            card.put("categoryName", rs.getString("category_name"));
            card.put("price", price);
            card.put("priceText", "¥" + price.toPlainString());
            return card;
        }, ids.toArray());
        Map<Long, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            if (row != null) {
                byId.putIfAbsent(((Number) row.get("id")).longValue(), row);
            }
        }
        for (Long id : ids) {
            if (byId.containsKey(id)) {
                cards.put(id, byId.get(id));
            }
        }
        return cards;
    }

    private static String plain(String html) {
        if (html == null || html.isBlank()) {
            return "";
        }
        return html.replaceAll("<[^>]+>", " ")
                .replace("&nbsp;", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private String profile() {
        Long memberId = MemberContext.optional();
        if (memberId == null) {
            return "";
        }
        StringBuilder profile = new StringBuilder();
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT gender, height_cm, weight_kg, diet, sleep_habit, smoking, drinking
                    FROM member_health_profile WHERE member_id = ?
                    """, memberId);
            if (!rows.isEmpty()) {
                Map<String, Object> row = rows.get(0);
                append(profile, "性别", row.get("gender"));
                append(profile, "年龄", memberAge(memberId));
                append(profile, "体质指数", bmiText(decimalOrNull(row.get("height_cm")), decimalOrNull(row.get("weight_kg"))));
                append(profile, "饮食", row.get("diet"));
                append(profile, "睡眠", row.get("sleep_habit"));
                append(profile, "吸烟", row.get("smoking"));
                append(profile, "饮酒", row.get("drinking"));
            }
            List<Map<String, Object>> pressure = jdbc.queryForList("""
                    SELECT systolic, diastolic FROM health_measurement
                    WHERE member_id = ? AND measure_type = 'BLOOD_PRESSURE'
                    ORDER BY measured_at DESC LIMIT 1
                    """, memberId);
            if (!pressure.isEmpty()) {
                Map<String, Object> row = pressure.get(0);
                append(profile, "血压", pressureText(intOrNull(row.get("systolic")), intOrNull(row.get("diastolic"))));
            }
            List<Map<String, Object>> glucose = jdbc.queryForList("""
                    SELECT glucose_value, fasting FROM health_measurement
                    WHERE member_id = ? AND measure_type = 'BLOOD_GLUCOSE'
                    ORDER BY measured_at DESC LIMIT 1
                    """, memberId);
            if (!glucose.isEmpty()) {
                Map<String, Object> row = glucose.get(0);
                Object fastingValue = row.get("fasting");
                boolean fasting = Boolean.TRUE.equals(fastingValue)
                        || (fastingValue instanceof Number number && number.intValue() == 1);
                append(profile, "血糖", sugarText(decimalOrNull(row.get("glucose_value")), fasting));
            }
        } catch (Exception exception) {
            log.warn("Advisor profile lookup skipped");
            return "";
        }
        return profile.toString().trim();
    }

    private static String bmiText(BigDecimal heightCm, BigDecimal weightKg) {
        if (heightCm == null || weightKg == null || heightCm.signum() <= 0) {
            return null;
        }
        BigDecimal meters = heightCm.divide(BigDecimal.valueOf(100), 4, RoundingMode.HALF_UP);
        BigDecimal bmi = weightKg.divide(meters.multiply(meters), 1, RoundingMode.HALF_UP);
        if (bmi.compareTo(new BigDecimal("18.5")) < 0) {
            return "偏轻";
        }
        if (bmi.compareTo(new BigDecimal("24")) < 0) {
            return "在常见范围";
        }
        if (bmi.compareTo(new BigDecimal("28")) < 0) {
            return "偏高";
        }
        return "明显偏高";
    }

    private static String pressureText(Integer systolic, Integer diastolic) {
        if (systolic == null || diastolic == null) {
            return null;
        }
        if (systolic < 120 && diastolic < 80) {
            return "在常见范围";
        }
        if (systolic >= 140 || diastolic >= 90) {
            return "读数偏高，建议联系医生";
        }
        return "需要留意";
    }

    private static String sugarText(BigDecimal value, boolean fasting) {
        if (value == null) {
            return null;
        }
        if (!fasting) {
            return "这次不是空腹测量，不能按空腹范围判断";
        }
        if (value.compareTo(new BigDecimal("3.9")) < 0) {
            return "偏低";
        }
        if (value.compareTo(new BigDecimal("6.1")) <= 0) {
            return "在常见范围";
        }
        if (value.compareTo(new BigDecimal("7.0")) < 0) {
            return "偏高";
        }
        return "读数明显偏高，建议尽快联系医生";
    }

    private static Integer intOrNull(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        return null;
    }

    private static void append(StringBuilder profile, String label, Object value) {
        if (value == null || value.toString().isBlank()) {
            return;
        }
        if (!profile.isEmpty()) {
            profile.append('\n');
        }
        profile.append(label).append("：").append(value);
    }

    private JsonNode qdrantPost(String path, Map<String, Object> body) {
        return exchange("知识库", qdrant.post().uri(path).header("api-key", qdrantKey), body);
    }

    private void qdrantPut(String path, Map<String, Object> body) {
        try {
            qdrant.put()
                    .uri(path)
                    .header("api-key", qdrantKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientResponseException exception) {
            log.warn("Qdrant write failed: {}", exception.getStatusCode().value());
            throw new ApiException(502, "健康顾问暂时连不上知识库");
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            log.warn("Qdrant write failed: {}", exception.toString());
            throw new ApiException(502, "健康顾问暂时连不上知识库");
        }
    }

    private JsonNode ollamaPost(String path, Map<String, Object> body) {
        return exchange("向量化", ollama.post().uri(path), body);
    }

    private JsonNode deepseekPost(String path, Map<String, Object> body) {
        return exchange("健康顾问", deepseek.post().uri(path).header("Authorization", "Bearer " + deepseekKey), body);
    }

    private JsonNode siliconflowPost(String path, Map<String, Object> body) {
        return exchange("健康顾问", siliconflow.post().uri(path).header("Authorization", "Bearer " + siliconflowKey), body);
    }

    private JsonNode exchange(String name, RestClient.RequestBodySpec spec, Map<String, Object> body) {
        try {
            String response = spec.contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON, MediaType.ALL)
                    .body(body)
                    .exchange((request, res) -> {
                        byte[] bytes = res.getBody().readAllBytes();
                        String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                        int status = res.getStatusCode().value();
                        if (status >= 400) {
                            log.warn("{} request failed: {} {}", name, status, clip(text, 180));
                            if ("健康顾问".equals(name) && status == 402) {
                                throw new ApiException(502, "健康顾问的对话额度不足");
                            }
                            throw new ApiException(502, "健康顾问暂时不能回答");
                        }
                        return text;
                    });
            return json.readTree(response == null || response.isBlank() ? "{}" : response);
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            Throwable cause = exception.getCause() == null ? exception : exception.getCause();
            if (cause instanceof ApiException apiException) {
                throw apiException;
            }
            log.warn("{} request failed: {}", name, exception.toString());
            throw new ApiException(502, "健康顾问暂时不能回答");
        }
    }

    private static RestClient client(String baseUrl, int readSeconds) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(8));
        factory.setReadTimeout(Duration.ofSeconds(readSeconds));
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    public Map<String, Object> profileForm() {
        return profileForm(MemberContext.id());
    }

    public Map<String, Object> saveProfile(JsonNode body) {
        long memberId = MemberContext.id();
        if (body == null || !body.isObject()) {
            throw new ApiException(400, "请填写健康档案");
        }
        Map<String, Object> current = profileForm(memberId);
        boolean changed = false;
        if (body.has("gender")) {
            current.put("gender", choice(body.get("gender"), GENDERS, "性别"));
            changed = true;
        }
        if (body.has("heightCm")) {
            current.put("heightCm", measure(body.get("heightCm"), "身高", 80, 230));
            changed = true;
        }
        if (body.has("weightKg")) {
            current.put("weightKg", measure(body.get("weightKg"), "体重", 20, 250));
            changed = true;
        }
        if (body.has("diet")) {
            current.put("diet", choice(body.get("diet"), DIETS, "饮食习惯"));
            changed = true;
        }
        if (body.has("sleepHabit")) {
            current.put("sleepHabit", choice(body.get("sleepHabit"), SLEEPS, "睡眠情况"));
            changed = true;
        }
        if (body.has("smoking")) {
            current.put("smoking", choice(body.get("smoking"), SMOKING, "吸烟情况"));
            changed = true;
        }
        if (body.has("drinking")) {
            current.put("drinking", choice(body.get("drinking"), DRINKING, "饮酒情况"));
            changed = true;
        }
        boolean vitals = body.has("age") || body.has("pressure") || body.has("sugar");
        if (!changed && !vitals) {
            throw new ApiException(400, "请填写健康档案");
        }
        if (changed) {
            jdbc.update("""
                    INSERT INTO member_health_profile
                        (member_id, gender, height_cm, weight_kg, diet, sleep_habit, smoking, drinking)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE
                        gender = VALUES(gender),
                        height_cm = VALUES(height_cm),
                        weight_kg = VALUES(weight_kg),
                        diet = VALUES(diet),
                        sleep_habit = VALUES(sleep_habit),
                        smoking = VALUES(smoking),
                        drinking = VALUES(drinking)
                    """, memberId, current.get("gender"), current.get("heightCm"), current.get("weightKg"),
                    current.get("diet"), current.get("sleepHabit"), current.get("smoking"), current.get("drinking"));
        }
        saveVitals(memberId, body);
        return profileForm(memberId);
    }

    public Map<String, Object> extractProfile(String message) {
        String text = message == null ? "" : message.trim();
        if (text.isBlank()) {
            throw new ApiException(400, "请说出要填写的内容");
        }
        if (siliconflowKey.isBlank()) {
            throw new ApiException(503, "健康顾问还没有配置");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", advisorModel);
        body.put("messages", List.of(
                Map.of("role", "system", "content", """
                        从用户的话里提取健康档案，没说到的留空，不要猜测。
                        性别只能是男或女。
                        年龄只在用户说出岁数时填写，范围是 1 到 120 的整数。
                        饮食只能是：清淡饮食、偏咸、爱甜食、常外食。
                        睡眠只能是：睡眠一般、睡眠良好、易醒多梦。
                        吸烟只能是：从不吸烟、已戒烟、偶尔吸烟、每天吸烟。
                        饮酒只能是：从不饮酒、偶尔饮酒、每周饮酒、经常饮酒。
                        身高、体重只在用户说出数字时填写，单位分别是厘米和公斤。
                        只返回 JSON：{"age":null,"gender":"","heightCm":null,"weightKg":null,"diet":"","sleepHabit":"","smoking":"","drinking":""}
                        """),
                Map.of("role", "user", "content", clip(text, 200))
        ));
        body.put("response_format", Map.of("type", "json_object"));
        body.put("enable_thinking", false);
        body.put("max_tokens", 180);
        JsonNode root = siliconflowPost("/chat/completions", body);
        String content = root.path("choices").path(0).path("message").path("content").asText("");
        JsonNode node = parseObject(content);
        Map<String, Object> fields = new LinkedHashMap<>();
        if (node.has("age") && node.get("age").isNumber()) {
            int age = node.get("age").asInt();
            if (age >= 1 && age <= 120) {
                fields.put("age", age);
            }
        }
        putChoice(fields, "gender", node.path("gender").asText(""), GENDERS);
        BigDecimal height = readMeasure(node.get("heightCm"), 80, 230);
        BigDecimal weight = readMeasure(node.get("weightKg"), 20, 250);
        if (height != null) {
            fields.put("heightCm", height);
        }
        if (weight != null) {
            fields.put("weightKg", weight);
        }
        putChoice(fields, "diet", node.path("diet").asText(""), DIETS);
        putChoice(fields, "sleepHabit", node.path("sleepHabit").asText(""), SLEEPS);
        putChoice(fields, "smoking", node.path("smoking").asText(""), SMOKING);
        putChoice(fields, "drinking", node.path("drinking").asText(""), DRINKING);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("fields", fields);
        data.put("summary", profileSummary(fields));
        return data;
    }

    private Map<String, Object> profileForm(long memberId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT gender, height_cm, weight_kg, diet, sleep_habit, smoking, drinking
                FROM member_health_profile WHERE member_id = ?
                """, memberId);
        Map<String, Object> row = rows.isEmpty() ? Map.of() : rows.get(0);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("gender", textOrNull(row.get("gender")));
        data.put("heightCm", decimalOrNull(row.get("height_cm")));
        data.put("weightKg", decimalOrNull(row.get("weight_kg")));
        data.put("diet", habit(row.get("diet")));
        data.put("sleepHabit", habit(row.get("sleep_habit")));
        data.put("smoking", habit(row.get("smoking")));
        data.put("drinking", habit(row.get("drinking")));
        data.put("age", memberAge(memberId));
        data.put("pressure", latestPressure(memberId));
        data.put("sugar", latestSugar(memberId));
        data.put("complete", data.get("age") != null
                && data.get("gender") != null
                && data.get("heightCm") != null
                && data.get("weightKg") != null
                && data.get("diet") != null
                && data.get("sleepHabit") != null
                && data.get("smoking") != null
                && data.get("drinking") != null);
        return data;
    }

    private static final List<String> GENDERS = List.of("男", "女");
    private static final List<String> DIETS = List.of("清淡饮食", "偏咸", "爱甜食", "常外食");
    private static final List<String> SLEEPS = List.of("睡眠一般", "睡眠良好", "易醒多梦");
    private static final List<String> SMOKING = List.of("从不吸烟", "已戒烟", "偶尔吸烟", "每天吸烟");
    private static final List<String> DRINKING = List.of("从不饮酒", "偶尔饮酒", "每周饮酒", "经常饮酒");

    private static String habit(Object value) {
        String text = textOrNull(value);
        if (text == null) {
            return null;
        }
        return switch (text) {
            case "不吸烟" -> "从不吸烟";
            case "无饮酒" -> "从不饮酒";
            case "睡眠较好" -> "睡眠良好";
            case "经常睡不好" -> "易醒多梦";
            default -> text;
        };
    }

    private Integer memberAge(long memberId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT birthday FROM member_account WHERE id = ?", memberId);
        if (rows.isEmpty() || rows.get(0).get("birthday") == null) {
            return null;
        }
        Object birthday = rows.get(0).get("birthday");
        LocalDate born = birthday instanceof java.sql.Date date
                ? date.toLocalDate()
                : LocalDate.parse(birthday.toString().substring(0, 10));
        int age = Period.between(born, LocalDate.now()).getYears();
        return age > 0 && age < 130 ? age : null;
    }

    private String latestPressure(long memberId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT systolic, diastolic FROM health_measurement
                WHERE member_id = ? AND measure_type = 'BLOOD_PRESSURE'
                ORDER BY measured_at DESC, id DESC LIMIT 1
                """, memberId);
        if (rows.isEmpty()) {
            return null;
        }
        return rows.get(0).get("systolic") + " / " + rows.get(0).get("diastolic");
    }

    private String latestSugar(long memberId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT glucose_value FROM health_measurement
                WHERE member_id = ? AND measure_type = 'BLOOD_GLUCOSE'
                ORDER BY measured_at DESC, id DESC LIMIT 1
                """, memberId);
        if (rows.isEmpty() || rows.get(0).get("glucose_value") == null) {
            return null;
        }
        BigDecimal value = decimalOrNull(rows.get(0).get("glucose_value"));
        if (value == null) {
            return null;
        }
        return value.stripTrailingZeros().toPlainString() + " mmol/L";
    }

    private void saveVitals(long memberId, JsonNode body) {
        if (body.has("age") && !body.get("age").isNull()) {
            int age = body.get("age").asInt(0);
            if (age < 1 || age > 120) {
                throw new ApiException(400, "请填写年龄");
            }
            saveAge(memberId, age);
        }
        if (body.has("pressure") && !body.get("pressure").isNull() && !body.get("pressure").asText("").isBlank()) {
            savePressure(memberId, body.get("pressure").asText(""));
        }
        if (body.has("sugar") && !body.get("sugar").isNull() && !body.get("sugar").asText("").isBlank()) {
            saveSugar(memberId, body.get("sugar").asText(""));
        }
    }

    private void saveAge(long memberId, int age) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT birthday FROM member_account WHERE id = ?", memberId);
        LocalDate today = LocalDate.now();
        LocalDate current = null;
        if (!rows.isEmpty() && rows.get(0).get("birthday") != null) {
            Object birthday = rows.get(0).get("birthday");
            current = birthday instanceof java.sql.Date date
                    ? date.toLocalDate()
                    : LocalDate.parse(birthday.toString().substring(0, 10));
        }
        int year = today.getYear() - age;
        LocalDate next;
        try {
            next = current == null ? LocalDate.of(year, 1, 1) : current.withYear(year);
        } catch (RuntimeException exception) {
            next = LocalDate.of(year, 2, 28);
        }
        if (next.isAfter(today)) {
            next = next.minusYears(1);
        }
        jdbc.update("UPDATE member_account SET birthday = ? WHERE id = ?", java.sql.Date.valueOf(next), memberId);
    }

    private void savePressure(long memberId, String text) {
        Matcher matcher = Pattern.compile("(\\d{2,3})\\s*/\\s*(\\d{2,3})").matcher(text);
        if (!matcher.find()) {
            throw new ApiException(400, "请填写血压，例如 128 / 82");
        }
        int systolic = Integer.parseInt(matcher.group(1));
        int diastolic = Integer.parseInt(matcher.group(2));
        if (systolic < 60 || systolic > 250 || diastolic < 30 || diastolic > 180) {
            throw new ApiException(400, "请填写血压，例如 128 / 82");
        }
        String current = latestPressure(memberId);
        if ((systolic + " / " + diastolic).equals(current)) {
            return;
        }
        jdbc.update("""
                INSERT INTO health_measurement
                    (member_id, measure_type, systolic, diastolic, source, measured_at)
                VALUES (?, 'BLOOD_PRESSURE', ?, ?, 'MANUAL', NOW())
                """, memberId, systolic, diastolic);
    }

    private void saveSugar(long memberId, String text) {
        BigDecimal value = readMeasure(json.getNodeFactory().textNode(text.replaceAll("[^0-9.]", "")), 1, 30);
        if (value == null) {
            throw new ApiException(400, "请填写空腹血糖");
        }
        value = value.setScale(2, RoundingMode.HALF_UP);
        String current = latestSugar(memberId);
        if ((value.stripTrailingZeros().toPlainString() + " mmol/L").equals(current)) {
            return;
        }
        jdbc.update("""
                INSERT INTO health_measurement
                    (member_id, measure_type, glucose_value, fasting, source, measured_at)
                VALUES (?, 'BLOOD_GLUCOSE', ?, 1, 'MANUAL', NOW())
                """, memberId, value);
    }

    private static String choice(JsonNode node, List<String> allowed, String label) {
        String text = node == null || node.isNull() ? "" : node.asText("").trim();
        if (!allowed.contains(text)) {
            throw new ApiException(400, "请选择" + label);
        }
        return text;
    }

    private static BigDecimal measure(JsonNode node, String label, int min, int max) {
        BigDecimal value = readMeasure(node, min, max);
        if (value == null) {
            throw new ApiException(400, "请填写" + label + "数字");
        }
        return value;
    }

    private static BigDecimal readMeasure(JsonNode node, int min, int max) {
        if (node == null || node.isNull()) {
            return null;
        }
        String raw = node.isNumber() ? node.asText() : node.asText("").replaceAll("[^0-9.]", "");
        if (raw.isBlank() || ".".equals(raw)) {
            return null;
        }
        try {
            BigDecimal value = new BigDecimal(raw).setScale(1, RoundingMode.HALF_UP);
            if (value.compareTo(BigDecimal.valueOf(min)) < 0 || value.compareTo(BigDecimal.valueOf(max)) > 0) {
                return null;
            }
            return value;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static void putChoice(Map<String, Object> fields, String key, String raw, List<String> allowed) {
        String text = raw == null ? "" : raw.trim();
        if (allowed.contains(text)) {
            fields.put(key, text);
        }
    }

    private static String profileSummary(Map<String, Object> fields) {
        StringBuilder summary = new StringBuilder();
        appendSummary(summary, "年龄", fields.get("age") == null ? null : fields.get("age") + "岁");
        appendSummary(summary, "性别", fields.get("gender"));
        if (fields.get("heightCm") instanceof BigDecimal height) {
            appendSummary(summary, "身高", height.stripTrailingZeros().toPlainString() + "厘米");
        }
        if (fields.get("weightKg") instanceof BigDecimal weight) {
            appendSummary(summary, "体重", weight.stripTrailingZeros().toPlainString() + "公斤");
        }
        appendSummary(summary, "饮食", fields.get("diet"));
        appendSummary(summary, "睡眠", fields.get("sleepHabit"));
        appendSummary(summary, "吸烟", fields.get("smoking"));
        appendSummary(summary, "饮酒", fields.get("drinking"));
        return summary.toString();
    }

    private static void appendSummary(StringBuilder summary, String label, Object value) {
        if (value == null || value.toString().isBlank()) {
            return;
        }
        if (!summary.isEmpty()) {
            summary.append("，");
        }
        summary.append(label).append("：").append(value);
    }

    private JsonNode parseObject(String content) {
        String raw = content == null ? "" : content.trim();
        if (raw.startsWith("```")) {
            int start = raw.indexOf('\n');
            int end = raw.lastIndexOf("```");
            if (start >= 0 && end > start) {
                raw = raw.substring(start + 1, end).trim();
            }
        }
        try {
            JsonNode node = json.readTree(raw.isBlank() ? "{}" : raw);
            return node.isObject() ? node : json.createObjectNode();
        } catch (Exception exception) {
            return json.createObjectNode();
        }
    }

    private static String textOrNull(Object value) {
        if (value == null || value.toString().isBlank()) {
            return null;
        }
        return value.toString().trim();
    }

    private static BigDecimal decimalOrNull(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal.setScale(1, RoundingMode.HALF_UP);
        }
        if (value instanceof Number number) {
            return BigDecimal.valueOf(number.doubleValue()).setScale(1, RoundingMode.HALF_UP);
        }
        return null;
    }

    private static String clip(String value, int limit) {
        if (value == null) {
            return "";
        }
        String text = value.trim();
        return text.length() <= limit ? text : text.substring(0, limit);
    }

    private record Knowledge(int id, String title, String text) {
    }

    private record Answer(String reply, List<Long> productIds) {
    }

    private record ProductText(long id, long categoryId, String name, String categoryName, String note, String detail, String status) {
        String embedText() {
            StringBuilder text = new StringBuilder();
            text.append("名称：").append(name);
            text.append("\n类目：").append(categoryName);
            if (note != null && !note.isBlank()) {
                text.append("\n副标题：").append(note);
            }
            if (detail != null && !detail.isBlank()) {
                text.append("\n介绍：").append(detail);
            }
            String value = text.toString();
            return value.length() <= 800 ? value : value.substring(0, 800);
        }
    }
}
