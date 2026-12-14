package com.emall.mini.report;

import java.util.Map;

import com.emall.api.ApiResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 报告解读是一次性的：先识别图片，再把文本交给另一个模型。没有追问接口。
 * 图片和识别文本都不落库。
 */
@RestController
public class ReportController {

    private final ReportVisionClient vision;
    private final ReportTextClient text;

    public ReportController(ReportVisionClient vision, ReportTextClient text) {
        this.vision = vision;
        this.text = text;
    }

    @PostMapping(value = "/api/c/reports/recognize", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<Map<String, String>> recognize(@RequestPart("file") MultipartFile file) {
        return ApiResponse.ok(Map.of("reportText", vision.extract(file)));
    }

    @PostMapping("/api/c/reports/interpret")
    public ApiResponse<Map<String, String>> interpret(@RequestBody InterpretBody body) {
        String reportText = body == null ? "" : body.reportText();
        return ApiResponse.ok(Map.of(
                "interpretation", text.interpret(reportText),
                "disclaimer", ReportTextClient.DISCLAIMER
        ));
    }

    public record InterpretBody(String reportText) {
    }
}
