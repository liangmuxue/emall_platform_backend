package com.emall.mini.report;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.emall.api.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * 报告解读的第二次模型调用：只根据已经识别出的报告文本写一次解读。
 * 用健康顾问已经接好的对话模型，不另下模型，也不接收追问。
 */
@Service
public class ReportTextClient {

    private static final Logger log = LoggerFactory.getLogger(ReportTextClient.class);
    static final String DISCLAIMER = "内容仅科普参考，不能替代医生专业诊断。";

    private final ObjectMapper json;
    private final RestClient client;
    private final String apiKey;
    private final String model;

    public ReportTextClient(
            ObjectMapper json,
            @Value("${emall.siliconflow-api-key:}") String apiKey,
            @Value("${emall.siliconflow-base-url:https://api.siliconflow.cn/v1}") String baseUrl,
            @Value("${emall.advisor-chat-model:XingChenAGI/Xing4.1-Preview}") String model
    ) {
        this.json = json;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model == null || model.isBlank() ? "XingChenAGI/Xing4.1-Preview" : model.trim();
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(8));
        factory.setReadTimeout(Duration.ofSeconds(60));
        this.client = RestClient.builder().baseUrl(baseUrl.trim()).requestFactory(factory).build();
    }

    /** 报告文本 → 一次解读。页面按摘要、异常项、解释和日常参考分块展示。 */
    public Map<String, Object> interpret(String reportText) {
        String source = reportText == null ? "" : reportText.trim();
        if (source.isBlank()) {
            throw new ApiException(400, ReportVisionClient.BLURRY);
        }
        if (source.length() > 8000) {
            source = source.substring(0, 8000);
        }
        if (apiKey.isBlank()) {
            throw new ApiException(503, "报告解读还没有配置");
        }
        String raw = callText(source).trim();
        if (raw.isBlank()) {
            throw new ApiException(502, "解读没有生成，请稍后再试");
        }
        Map<String, Object> reading = parse(raw);
        reading.put("disclaimer", DISCLAIMER);
        return reading;
    }

    /** 文本模型只输出固定 JSON，方便页面分成卡片，而不是一整段 Markdown。 */
    private String callText(String reportText) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", 0.2);
        body.put("max_tokens", 1600);
        body.put("messages", List.of(
                Map.of("role", "system", "content", """
                        你是健康科普助手。只根据用户给出的这一份报告文本做一次解读。
                        不要提问，不要建议继续发送消息，不要写成对话。
                        不下诊断，不开药，不给剂量，不编造文本里没有的数字。
                        只输出一个 JSON 对象，不要 Markdown，不要代码块。
                        """),
                Map.of("role", "user", "content", """
                        请解读下面这份报告，只输出 JSON，字段如下：
                        summary：一两句话，说明报告主要在看什么。
                        flags：数组，只放超出参考范围或报告已标明异常的项目。没有则是空数组。
                        每一项包含 name、value、unit、range、level、note。
                        level 只能是“偏高”“偏低”“需留意”之一。
                        note 只用一句通俗话，不要诊断。
                        explain：两三句通俗解释，不要再把每个数字罗列一遍。
                        advice：两三句日常生活参考。
                        文本不像检验或检查报告时，summary 说明无法据此解读，flags 为空数组，explain 和 advice 为空字符串。
                        忽略水印、广告和扫码说明。

                        报告文本：
                        %s
                        """.formatted(reportText))
        ));
        JsonNode root = post(body);
        return root.path("choices").path(0).path("message").path("content").asText("");
    }

    private Map<String, Object> parse(String raw) {
        Map<String, Object> reading = new LinkedHashMap<>();
        String body = unwrap(raw);
        try {
            JsonNode node = json.readTree(body);
            if (node.isObject() && (node.has("summary") || node.has("flags") || node.has("explain"))) {
                reading.put("structured", true);
                reading.put("summary", clean(node.path("summary").asText("")));
                reading.put("flags", flags(node.path("flags")));
                reading.put("explain", clean(node.path("explain").asText("")));
                reading.put("advice", clean(node.path("advice").asText("")));
                return reading;
            }
        } catch (Exception exception) {
            log.warn("Report reading was not JSON");
        }
        reading.put("structured", false);
        reading.put("summary", "");
        reading.put("flags", List.of());
        reading.put("explain", clean(raw));
        reading.put("advice", "");
        return reading;
    }

    private List<Map<String, String>> flags(JsonNode array) {
        List<Map<String, String>> list = new ArrayList<>();
        if (!array.isArray()) {
            return list;
        }
        for (JsonNode item : array) {
            String name = clean(item.path("name").asText(""));
            if (name.isBlank()) {
                continue;
            }
            Map<String, String> flag = new LinkedHashMap<>();
            flag.put("name", name);
            flag.put("value", clean(item.path("value").asText("")));
            flag.put("unit", clean(item.path("unit").asText("")));
            flag.put("range", clean(item.path("range").asText("")));
            flag.put("level", level(clean(item.path("level").asText(""))));
            flag.put("note", clean(item.path("note").asText("")));
            list.add(flag);
            if (list.size() == 8) {
                break;
            }
        }
        return list;
    }

    private static String unwrap(String raw) {
        String text = raw == null ? "" : raw.trim();
        text = text.replaceAll("(?s)^```(?:json)?\\s*", "").replaceAll("\\s*```$", "").trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    private static String clean(String raw) {
        String text = raw == null ? "" : raw;
        text = text.replaceAll("\\*+", "");
        text = text.replaceAll("(?m)^#+\\s*", "");
        text = text.replace("内容仅科普参考，不能替代医生专业诊断。", "");
        return text.trim();
    }

    private static String level(String raw) {
        if (raw.contains("低")) {
            return "偏低";
        }
        if (raw.isBlank() || raw.contains("留意") || raw.contains("注意")) {
            return "需留意";
        }
        return "偏高";
    }

    private JsonNode post(Map<String, Object> body) {
        try {
            String response = client.post()
                    .uri("/chat/completions")
                    .header("Authorization", "Bearer " + apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);
            return json.readTree(response == null || response.isBlank() ? "{}" : response);
        } catch (ResourceAccessException exception) {
            log.warn("Report text model timed out or unreachable");
            if (timedOut(exception)) {
                throw new ApiException(504, "解读生成超时，请稍后再试");
            }
            throw new ApiException(502, "解读生成失败，请稍后再试");
        } catch (RestClientResponseException exception) {
            log.warn("Report text model failed: status {}", exception.getStatusCode().value());
            throw new ApiException(502, "解读生成失败，请稍后再试");
        } catch (Exception exception) {
            log.warn("Report text model failed");
            throw new ApiException(502, "解读生成失败，请稍后再试");
        }
    }

    private static boolean timedOut(Throwable exception) {
        Throwable current = exception;
        while (current != null) {
            if (current instanceof SocketTimeoutException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains("timed out")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
