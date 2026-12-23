package com.emall.web;

import java.util.List;
import java.util.Map;

import com.emall.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PlatformHomeBannerController {

    private final HomeBannerService banners;

    public PlatformHomeBannerController(HomeBannerService banners) {
        this.banners = banners;
    }

    @GetMapping("/api/platform/home-banners")
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(banners.all());
    }

    @PutMapping("/api/platform/home-banners")
    public ApiResponse<List<Map<String, Object>>> save(@RequestBody SaveBody body) {
        return ApiResponse.ok(banners.save(body == null ? null : body.banners()));
    }

    public record SaveBody(List<HomeBannerService.BannerBody> banners) {
    }
}
