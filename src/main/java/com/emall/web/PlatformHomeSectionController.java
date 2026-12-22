package com.emall.web;

import java.util.List;
import java.util.Map;

import com.emall.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PlatformHomeSectionController {

    private final HomeSectionService sections;

    public PlatformHomeSectionController(HomeSectionService sections) {
        this.sections = sections;
    }

    @GetMapping("/api/platform/home-sections")
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(sections.all());
    }

    @PutMapping("/api/platform/home-sections")
    public ApiResponse<List<Map<String, Object>>> save(@RequestBody SaveBody body) {
        return ApiResponse.ok(sections.save(body == null ? null : body.sections()));
    }

    public record SaveBody(List<HomeSectionService.SectionBody> sections) {
    }
}
