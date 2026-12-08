package com.emall.mini.advisor;

import java.util.List;
import java.util.Map;

import com.emall.api.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
public class MiniAdvisorController {

    private final MiniAdvisorService advisor;
    private final MiniAdvisorReadService reader;

    public MiniAdvisorController(MiniAdvisorService advisor, MiniAdvisorReadService reader) {
        this.advisor = advisor;
        this.reader = reader;
    }

    @GetMapping("/api/c/advisor/profile")
    public ApiResponse<Map<String, Object>> profile() {
        return ApiResponse.ok(advisor.profileForm());
    }

    @PostMapping("/api/c/advisor/profile")
    public ApiResponse<Map<String, Object>> saveProfile(@RequestBody JsonNode body) {
        return ApiResponse.ok(advisor.saveProfile(body));
    }

    @PostMapping("/api/c/advisor/profile/extract")
    public ApiResponse<Map<String, Object>> extractProfile(@RequestBody ExtractBody body) {
        String message = body == null ? "" : body.message();
        return ApiResponse.ok(advisor.extractProfile(message));
    }

    @PostMapping("/api/c/advisor/ask")
    public ApiResponse<Map<String, Object>> ask(@RequestBody AskBody body) {
        String message = body == null ? "" : body.message();
        List<Map<String, String>> history = body == null || body.history() == null ? List.of() : body.history();
        boolean advise = body != null && Boolean.TRUE.equals(body.advise());
        return ApiResponse.ok(advisor.ask(message, history, advise));
    }

    @PostMapping(value = "/api/c/advisor/read", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<Map<String, Object>> read(
            @RequestParam(value = "message", required = false) String message,
            @RequestParam(value = "history", required = false) String history,
            @RequestPart("file") MultipartFile file
    ) {
        return ApiResponse.ok(reader.ask(message, history, file));
    }

    public record ExtractBody(String message) {
    }

    public record AskBody(String message, List<Map<String, String>> history, Boolean advise) {
    }
}
