package com.emall.mini.trade;

import java.util.List;
import java.util.Map;

import com.emall.api.ApiResponse;
import com.emall.mini.auth.MemberContext;
import com.emall.trade.MarketingService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MiniCouponController {

    private final MarketingService marketing;

    public MiniCouponController(MarketingService marketing) {
        this.marketing = marketing;
    }

    @GetMapping("/api/c/products/{id}/coupons")
    public ApiResponse<List<Map<String, Object>>> coupons(@PathVariable long id) {
        return ApiResponse.ok(marketing.productCoupons(MemberContext.optional(), id));
    }

    @PostMapping("/api/c/me/coupons/{templateId}")
    public ApiResponse<Map<String, Boolean>> claim(@PathVariable long templateId) {
        marketing.claimProductCoupon(MemberContext.id(), templateId);
        return ApiResponse.ok(Map.of("claimed", true));
    }
}
