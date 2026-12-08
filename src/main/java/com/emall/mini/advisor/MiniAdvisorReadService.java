package com.emall.mini.advisor;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.imageio.ImageIO;

import com.emall.api.ApiException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.multipart.MultipartFile;

@Service
public class MiniAdvisorReadService {

    private static final Logger log = LoggerFactory.getLogger(MiniAdvisorReadService.class);
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int PDF_PAGES = 2;

    private final ObjectMapper json;
    private final MiniAdvisorService advisor;
    private final RestClient siliconflow;
    private final String siliconflowKey;
    private final String visionModel;

    public MiniAdvisorReadService(
            ObjectMapper json,
            MiniAdvisorService advisor,
            @Value("${emall.siliconflow-api-key:}") String siliconflowKey,
            @Value("${emall.siliconflow-base-url:https://api.siliconflow.cn/v1}") String siliconflowBaseUrl,
            @Value("${emall.advisor-vision-model:deepseek-ai/DeepSeek-OCR}") String visionModel
    ) {
        this.json = json;
        this.advisor = advisor;
        this.siliconflowKey = siliconflowKey == null ? "" : siliconflowKey.trim();
        String chosen = visionModel == null || visionModel.isBlank()
                ? "deepseek-ai/DeepSeek-OCR" : visionModel.trim();
        if ("Qwen/Qwen2.5-VL-7B-Instruct".equals(chosen)) {
            chosen = "deepseek-ai/DeepSeek-OCR";
        }
        this.visionModel = chosen;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(8));
        factory.setReadTimeout(Duration.ofSeconds(60));
        this.siliconflow = RestClient.builder().baseUrl(siliconflowBaseUrl).requestFactory(factory).build();
    }

    public Map<String, Object> ask(String message, String historyJson, MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new ApiException(400, "请上传图片或 PDF");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new ApiException(400, "附件请小于 8MB");
        }
        if (siliconflowKey.isBlank()) {
            throw new ApiException(503, "健康顾问还没有配置");
        }
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (Exception exception) {
            throw new ApiException(400, "附件没有读出来");
        }
        String seen = read(name, bytes);
        if (seen.isBlank()) {
            throw new ApiException(502, "附件里没有看清可以说明的内容");
        }
        String question = message == null || message.isBlank() ? "请根据附件内容说明" : message.trim();
        String combined = question + "\n\n附件里看到的内容：\n" + clip(seen, 3000);
        return advisor.ask(combined, history(historyJson), false);
    }

    private String read(String name, byte[] bytes) {
        String ext = extension(name);
        if (".pdf".equals(ext)) {
            return readPdf(bytes);
        }
        if (".jpg".equals(ext) || ".jpeg".equals(ext) || ".png".equals(ext) || ".webp".equals(ext)) {
            return see(bytes, mime(ext), false);
        }
        throw new ApiException(400, "只支持图片和 PDF");
    }

    private String readPdf(byte[] bytes) {
        try (var document = Loader.loadPDF(bytes)) {
            String text = new PDFTextStripper().getText(document);
            if (text != null && text.trim().length() >= 80) {
                return text.trim();
            }
            PDFRenderer renderer = new PDFRenderer(document);
            int pages = Math.min(document.getNumberOfPages(), PDF_PAGES);
            StringBuilder seen = new StringBuilder();
            for (int i = 0; i < pages; i++) {
                BufferedImage image = renderer.renderImageWithDPI(i, 110, ImageType.RGB);
                String page = see(png(image, 1920), "image/png", true);
                if (!page.isBlank()) {
                    if (!seen.isEmpty()) {
                        seen.append('\n');
                    }
                    seen.append(page);
                }
            }
            if (!seen.isEmpty()) {
                return seen.toString();
            }
            return text == null ? "" : text.trim();
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            log.warn("Advisor PDF read failed: {}", exception.toString());
            throw new ApiException(502, "这份 PDF 暂时读不了，请改发照片");
        }
    }

    private String see(byte[] bytes, String mime, boolean document) {
        Prepared prepared = prepare(bytes, mime);
        if (document || !ocrModel()) {
            return require(transcribe(prepared, visionPrompt(document), document ? 1500 : 700));
        }
        String written = transcribe(prepared, "<image>\n<|grounding|>\nOCR this image.", 1500);
        if (written.length() >= 24) {
            return written;
        }
        String described = transcribe(prepared, "<image>\nDescribe this image in detail.", 700);
        if (written.isBlank()) {
            return require(described);
        }
        if (described.isBlank()) {
            return written;
        }
        return "包装文字：\n" + written + "\n\n画面：\n" + described;
    }

    private Prepared prepare(byte[] bytes, String mime) {
        try {
            BufferedImage source = ImageIO.read(new ByteArrayInputStream(bytes));
            if (source != null) {
                byte[] image = png(source, 1920);
                if (image.length > 4 * 1024 * 1024) {
                    image = png(source, 1280);
                }
                if (image.length <= 4 * 1024 * 1024) {
                    return new Prepared(image, "image/png");
                }
            }
        } catch (Exception exception) {
            log.warn("Advisor image scale skipped");
        }
        if (bytes.length > 4 * 1024 * 1024) {
            throw new ApiException(400, "图片太大，请换一张小一些的");
        }
        return new Prepared(bytes, mime);
    }

    private String transcribe(Prepared prepared, String prompt, int maxTokens) {
        List<Map<String, Object>> content = new ArrayList<>();
        content.add(Map.of(
                "type", "image_url",
                "image_url", Map.of("url", "data:" + prepared.mime + ";base64," + Base64.getEncoder().encodeToString(prepared.bytes))
        ));
        content.add(Map.of("type", "text", "text", prompt));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", visionModel);
        body.put("messages", List.of(Map.of("role", "user", "content", content)));
        body.put("max_tokens", maxTokens);
        JsonNode root = post(body);
        return cleanVision(root.path("choices").path(0).path("message").path("content").asText(""));
    }

    private String visionPrompt(boolean document) {
        if (ocrModel()) {
            return "<image>\n<|grounding|>\nOCR this image.";
        }
        return """
                请用中文转写这张图里看得见的文字、数值、食物、药品或检查项目。
                只写看见的内容，不要下诊断，不要编造看不清的数字。
                """;
    }

    private boolean ocrModel() {
        return visionModel.toLowerCase(Locale.ROOT).contains("ocr");
    }

    private static String require(String text) {
        if (text == null || text.isBlank()) {
            throw new ApiException(502, "这张图暂时看不清");
        }
        return text;
    }

    private static String cleanVision(String text) {
        String cleaned = text == null ? "" : text;
        cleaned = cleaned.replaceAll("(?s)<\\|det\\|>.*?<\\|/det\\|>", "");
        cleaned = cleaned.replaceAll("<\\|/?ref\\|>", "");
        cleaned = cleaned.replaceAll("<\\|[^|>]*\\|>", "");
        return cleaned.trim();
    }

    private static byte[] png(BufferedImage source, int maxEdge) throws Exception {
        int width = source.getWidth();
        int height = source.getHeight();
        int longEdge = Math.max(width, height);
        BufferedImage image = source;
        if (longEdge > maxEdge && longEdge > 0) {
            int targetWidth = Math.max(1, width * maxEdge / longEdge);
            int targetHeight = Math.max(1, height * maxEdge / longEdge);
            image = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = image.createGraphics();
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(source, 0, 0, targetWidth, targetHeight, null);
            graphics.dispose();
        } else if (source.getType() != BufferedImage.TYPE_INT_RGB) {
            image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = image.createGraphics();
            graphics.drawImage(source, 0, 0, null);
            graphics.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private record Prepared(byte[] bytes, String mime) {
    }

    private JsonNode post(Map<String, Object> body) {
        try {
            String response = siliconflow.post()
                    .uri("/chat/completions")
                    .header("Authorization", "Bearer " + siliconflowKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);
            return json.readTree(response == null || response.isBlank() ? "{}" : response);
        } catch (RestClientResponseException exception) {
            log.warn("Advisor vision failed: status {} body {}", exception.getStatusCode().value(), clip(exception.getResponseBodyAsString(), 300));
            throw new ApiException(502, "附件暂时看不清");
        } catch (Exception exception) {
            log.warn("Advisor vision failed: {}", exception.toString());
            throw new ApiException(502, "附件暂时看不清");
        }
    }

    private List<Map<String, String>> history(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = json.readTree(raw);
            if (!node.isArray()) {
                return List.of();
            }
            return json.convertValue(node, new TypeReference<>() {
            });
        } catch (Exception exception) {
            return List.of();
        }
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            return "";
        }
        return name.substring(dot).toLowerCase(Locale.ROOT);
    }

    private static String mime(String ext) {
        return switch (ext) {
            case ".png" -> "image/png";
            case ".webp" -> "image/webp";
            default -> "image/jpeg";
        };
    }

    private static String clip(String value, int limit) {
        String text = value == null ? "" : value.trim();
        return text.length() <= limit ? text : text.substring(0, limit);
    }
}
