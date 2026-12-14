package com.emall.mini.report;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.imageio.ImageIO;

import com.emall.api.ApiException;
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
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.multipart.MultipartFile;

/**
 * 报告解读的第一次模型调用：只把图片里的报告文字识别出来。
 * 用健康顾问已经接好的视觉模型，不另下模型。
 */
@Service
public class ReportVisionClient {

    private static final Logger log = LoggerFactory.getLogger(ReportVisionClient.class);
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    static final String BLURRY = "图片有点模糊，没有看清报告上的文字，请换一张清晰、完整的照片再试。";

    private final ObjectMapper json;
    private final RestClient client;
    private final String apiKey;
    private final String model;

    public ReportVisionClient(
            ObjectMapper json,
            @Value("${emall.siliconflow-api-key:}") String apiKey,
            @Value("${emall.siliconflow-base-url:https://api.siliconflow.cn/v1}") String baseUrl,
            @Value("${emall.advisor-vision-model:deepseek-ai/DeepSeek-OCR}") String model
    ) {
        this.json = json;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        String chosen = model == null || model.isBlank() ? "deepseek-ai/DeepSeek-OCR" : model.trim();
        // 健康顾问已改用现有 OCR 模型，这里保持同一个，避免再去拉别的视觉模型。
        if ("Qwen/Qwen2.5-VL-7B-Instruct".equals(chosen)) {
            chosen = "deepseek-ai/DeepSeek-OCR";
        }
        this.model = chosen;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(8));
        factory.setReadTimeout(Duration.ofSeconds(90));
        this.client = RestClient.builder().baseUrl(baseUrl.trim()).requestFactory(factory).build();
    }

    /** 上传的报告照片或 PDF → 规整后的报告文本。失败时抛出给页面展示的说明。 */
    public String extract(MultipartFile file) {
        byte[] bytes = readUpload(file);
        if (pdf(bytes)) {
            return extractPdf(bytes);
        }
        if (!image(bytes)) {
            throw new ApiException(400, "请选择照片或 PDF");
        }
        if (apiKey.isBlank()) {
            throw new ApiException(503, "报告解读还没有配置");
        }
        Prepared prepared = prepare(bytes);
        String text = tidy(callVision(prepared));
        if (unreadable(text)) {
            throw new ApiException(400, BLURRY);
        }
        return text;
    }

    /** 文件没读到或过大，都算上传失败。 */
    private byte[] readUpload(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new ApiException(400, "文件没有上传成功，请重新选择");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new ApiException(400, "文件请小于 8MB");
        }
        try {
            return file.getBytes();
        } catch (Exception exception) {
            log.warn("Report file upload unreadable");
            throw new ApiException(400, "文件没有上传成功，请重新选择");
        }
    }

    /** 文字版 PDF 直接取文字；扫描版用现有视觉模型识别前两页。 */
    private String extractPdf(byte[] bytes) {
        try (var document = Loader.loadPDF(bytes)) {
            String written = tidy(new PDFTextStripper().getText(document));
            if (!unreadable(written)) {
                return written;
            }
            if (apiKey.isBlank()) {
                throw new ApiException(503, "报告解读还没有配置");
            }
            PDFRenderer renderer = new PDFRenderer(document);
            int pages = Math.min(document.getNumberOfPages(), 2);
            StringBuilder seen = new StringBuilder();
            for (int i = 0; i < pages; i++) {
                BufferedImage image = renderer.renderImageWithDPI(i, 110, ImageType.RGB);
                String page = tidy(callVision(new Prepared(jpeg(image, 1280), "image/jpeg")));
                if (page.isBlank()) {
                    continue;
                }
                if (!seen.isEmpty()) {
                    seen.append('\n');
                }
                seen.append(page);
            }
            String text = seen.toString().trim();
            if (unreadable(text)) {
                throw new ApiException(400, "这份 PDF 没有看清文字，请换清晰照片或文字版 PDF");
            }
            return text;
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            log.warn("Report PDF read failed");
            throw new ApiException(502, "这份 PDF 暂时读不了，请改用照片");
        }
    }

    /**
     * 视觉模型只做转写：去掉水印和噪点，不写解读。
     * OCR 专用模型走它自己的转写指令，普通视觉模型走中文整理指令。
     */
    private String callVision(Prepared prepared) {
        String prompt = ocrModel()
                ? "<image>\nFree OCR."
                : """
                请识别这张健康检查或检验报告图片中的全部文字。
                去掉噪点、模糊残字、页眉页脚水印，以及与报告无关的广告、二维码说明。
                按原报告结构输出纯文本，保留项目名称、结果、单位、参考范围和偏高偏低标记。
                不要解读，不要补充图片里没有的数字。
                如果图片模糊、不是报告、或看不清文字，只回复 UNREADABLE。
                """;
        List<Map<String, Object>> content = new ArrayList<>();
        content.add(Map.of(
                "type", "image_url",
                "image_url", Map.of("url", "data:" + prepared.mime + ";base64," + Base64.getEncoder().encodeToString(prepared.bytes))
        ));
        content.add(Map.of("type", "text", "text", prompt));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", List.of(Map.of("role", "user", "content", content)));
        body.put("max_tokens", 2048);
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
            log.warn("Report vision timed out or unreachable");
            if (timedOut(exception)) {
                throw new ApiException(504, "报告识别超时，请换一张更清晰的图片再试");
            }
            throw new ApiException(502, "报告识别失败，请稍后再试");
        } catch (RestClientResponseException exception) {
            log.warn("Report vision failed: status {}", exception.getStatusCode().value());
            throw new ApiException(502, "报告识别失败，请稍后再试");
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            log.warn("Report vision failed");
            throw new ApiException(502, "报告识别失败，请稍后再试");
        }
    }

    /** 去掉模型控制符、空行和明显的扫码水印，得到可交给文本模型的报告。 */
    private String tidy(String raw) {
        String cleaned = raw == null ? "" : raw;
        cleaned = cleaned.replaceAll("(?s)<\\|det\\|>.*?<\\|/det\\|>", "");
        cleaned = cleaned.replaceAll("<\\|/?ref\\|>", "");
        cleaned = cleaned.replaceAll("<\\|[^|>]*\\|>", "");
        StringBuilder out = new StringBuilder();
        boolean blank = false;
        for (String line : cleaned.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                if (!blank && !out.isEmpty()) {
                    out.append('\n');
                }
                blank = true;
                continue;
            }
            if (watermark(trimmed)) {
                continue;
            }
            if (!out.isEmpty() && !blank) {
                out.append('\n');
            }
            out.append(trimmed);
            blank = false;
        }
        return out.toString().trim();
    }

    private static boolean watermark(String line) {
        if (line.length() > 30) {
            return false;
        }
        String compact = line.replaceAll("\\s+", "");
        return compact.matches("https?://\\S+")
                || compact.startsWith("扫码关注")
                || compact.startsWith("微信扫码")
                || compact.contains("长按识别二维码");
    }

    private static boolean unreadable(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        String compact = text.replaceAll("\\s+", "");
        if (compact.equalsIgnoreCase("UNREADABLE")) {
            return true;
        }
        if (compact.length() < 40 && (compact.contains("无法识别") || compact.contains("看不清") || compact.contains("不是报告"))) {
            return true;
        }
        int readable = 0;
        for (int i = 0; i < compact.length(); i++) {
            char c = compact.charAt(i);
            if (Character.isLetterOrDigit(c) || Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) {
                readable++;
            }
        }
        return readable < 8;
    }

    private Prepared prepare(byte[] bytes) {
        try {
            BufferedImage source = ImageIO.read(new ByteArrayInputStream(bytes));
            if (source != null) {
                int edge = Math.min(source.getWidth(), source.getHeight());
                if (edge > 0 && edge < 80) {
                    throw new ApiException(400, BLURRY);
                }
                // 这个视觉模型按 1024 识别，先缩小再送，避免大图一直等到超时。
                byte[] image = jpeg(source, 1280);
                if (image.length <= 4 * 1024 * 1024) {
                    return new Prepared(image, "image/jpeg");
                }
            }
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            log.warn("Report image scale skipped");
        }
        if (bytes.length > 4 * 1024 * 1024) {
            throw new ApiException(400, "图片太大，请换一张小一些的");
        }
        return new Prepared(bytes, sniff(bytes));
    }

    private static byte[] jpeg(BufferedImage source, int maxEdge) throws Exception {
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
        ImageIO.write(image, "jpg", out);
        return out.toByteArray();
    }

    private boolean ocrModel() {
        return model.toLowerCase(Locale.ROOT).contains("ocr");
    }

    private static boolean pdf(byte[] bytes) {
        return bytes.length >= 5 && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F';
    }

    private static boolean image(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8) {
            return true;
        }
        if (bytes.length >= 8 && bytes[0] == (byte) 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            return true;
        }
        return bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P';
    }

    private static String sniff(byte[] bytes) {
        if (bytes.length >= 8 && bytes[0] == (byte) 0x89 && bytes[1] == 'P') {
            return "image/png";
        }
        if (bytes.length >= 12 && bytes[0] == 'R' && bytes[8] == 'W') {
            return "image/webp";
        }
        return "image/jpeg";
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

    private record Prepared(byte[] bytes, String mime) {
    }
}
