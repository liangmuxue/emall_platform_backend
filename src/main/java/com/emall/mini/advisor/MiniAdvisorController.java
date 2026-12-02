package com.emall.mini.advisor;

import java.util.List;
import java.util.Map;

import com.emall.api.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MiniAdvisorController {

    private final MiniAdvisorService advisor;

    public MiniAdvisorController(MiniAdvisorService advisor) {
        this.advisor = advisor;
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

    public record ExtractBody(String message) {
    }

    public record AskBody(String message, List<Map<String, String>> history, Boolean advise) {
    }
}
