package com.emall.web;

import java.util.List;
import java.util.Map;

import com.emall.api.ApiResponse;
import com.emall.trade.AfterSaleReasonService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PlatformAfterSaleReasonController {

    private final AfterSaleReasonService reasons;

    public PlatformAfterSaleReasonController(AfterSaleReasonService reasons) {
        this.reasons = reasons;
    }

    @GetMapping("/api/platform/after-sale-reasons")
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(reasons.platformList());
    }

    @PutMapping("/api/platform/after-sale-reasons")
    public ApiResponse<List<Map<String, Object>>> save(@RequestBody SaveBody body) {
        return ApiResponse.ok(reasons.save(
                body == null ? null : body.type(),
                body == null ? null : body.reasons()
        ));
    }

    public record SaveBody(String type, List<AfterSaleReasonService.ReasonBody> reasons) {
    }
}
