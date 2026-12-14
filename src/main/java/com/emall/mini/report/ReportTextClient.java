package com.emall.mini.report;

import java.net.SocketTimeoutException;
import java.time.Duration;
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

    /** 报告文本 → 一次解读。文案末尾固定带上免责说明。 */
    public String interpret(String reportText) {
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
        String text = callText(source).trim();
        if (text.isBlank()) {
            throw new ApiException(502, "解读没有生成，请稍后再试");
        }
        if (!text.contains("不能替代医生")) {
            text = text + "\n\n" + DISCLAIMER;
        }
        return text;
    }

    /** 文本模型只解读这一份报告，不回答别的问题，也不邀请继续对话。 */
    private String callText(String reportText) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", 0.2);
        body.put("max_tokens", 1200);
        body.put("messages", List.of(
                Map.of("role", "system", "content", """
                        你是健康科普助手。只根据用户给出的这一份报告文本做一次解读。
                        不要提问，不要建议继续发送消息，不要写成对话。
                        不下诊断，不开药，不给剂量，不编造文本里没有的数字。
                        """),
                Map.of("role", "user", "content", """
                        请解读下面这份报告，按这个顺序写：
                        1. 用一两句话说明报告主要在看什么。
                        2. 标出异常或需要留意的指标。每一项写出项目、结果、参考范围（文本里有才写），并注明偏高、偏低或需留意。没有明确超出参考范围的项目时，直接说明未看到明确异常项。
                        3. 用通俗的话解释这些结果可能在说什么。
                        4. 给出日常生活上的参考说明。
                        文本不像检验或检查报告时，说明无法据此解读。
                        忽略水印、广告和扫码说明。
                        最后单独一行写：%s

                        报告文本：
                        %s
                        """.formatted(DISCLAIMER, reportText))
        ));
        JsonNode root = post(body);
        return root.path("choices").path(0).path("message").path("content").asText("");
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
