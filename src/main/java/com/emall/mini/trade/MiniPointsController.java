package com.emall.mini.trade;

import java.util.Map;

import com.emall.api.ApiException;
import com.emall.api.ApiResponse;
import com.emall.mini.auth.MemberContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MiniPointsController {

    private final MiniPointsService points;

    public MiniPointsController(MiniPointsService points) {
        this.points = points;
    }

    @GetMapping("/api/c/points")
    public ApiResponse<Map<String, Object>> overview() {
        return ApiResponse.ok(points.overview(MemberContext.id()));
    }

    @GetMapping("/api/c/points/ledger")
    public ApiResponse<Map<String, Object>> ledger() {
        return ApiResponse.ok(points.ledger(MemberContext.id()));
    }

    @GetMapping("/api/c/points/membership")
    public ApiResponse<Map<String, Object>> membership() {
        return ApiResponse.ok(points.membership(MemberContext.id()));
    }

    @GetMapping("/api/c/points/tasks")
    public ApiResponse<Map<String, Object>> tasks() {
        return ApiResponse.ok(points.tasks(MemberContext.id()));
    }

    @GetMapping("/api/c/points/exchanges")
    public ApiResponse<Map<String, Object>> exchanges() {
        return ApiResponse.ok(points.exchanges(MemberContext.id()));
    }

    @PostMapping("/api/c/points/sign-in")
    public ApiResponse<Map<String, Object>> signIn() {
        return ApiResponse.ok(points.signIn(MemberContext.id()));
    }

    @PostMapping("/api/c/points/video")
    public ApiResponse<Map<String, Object>> video() {
        return ApiResponse.ok(points.watch(MemberContext.id()));
    }

    @PostMapping("/api/c/points/activities")
    public ApiResponse<Map<String, Object>> join(@RequestBody ActivityBody body) {
        if (body == null) {
            throw new ApiException(400, "请选择活动");
        }
        return ApiResponse.ok(points.join(MemberContext.id(), body.id(), body.answer()));
    }

    @GetMapping("/api/c/points/reviews")
    public ApiResponse<java.util.List<Map<String, Object>>> myReviews() {
        return ApiResponse.ok(points.myReviews(MemberContext.id()));
    }

    @PostMapping("/api/c/points/reviews")
    public ApiResponse<Map<String, Object>> review(@RequestBody ReviewBody body) {
        if (body == null || body.orderId() == null) {
            throw new ApiException(400, "请选择订单");
        }
        points.review(
                MemberContext.id(),
                body.orderId(),
                body.text(),
                body.productScore() == null ? 0 : body.productScore(),
                body.deliveryScore() == null ? 0 : body.deliveryScore(),
                body.speedScore() == null ? 0 : body.speedScore(),
                body.images(),
                Boolean.TRUE.equals(body.anonymous())
        );
        return ApiResponse.ok(Map.of("ok", true));
    }

    @PostMapping("/api/c/points/exchanges")
    public ApiResponse<Map<String, Object>> exchange(@RequestBody ExchangeBody body) {
        if (body == null || body.giftId() == null || body.giftId().isBlank()) {
            throw new ApiException(400, "请选择换购商品");
        }
        return ApiResponse.ok(points.exchange(MemberContext.id(), body.giftId()));
    }

    @PostMapping("/api/c/points/exchanges/{no}/cancel")
    public ApiResponse<Map<String, Object>> cancel(@PathVariable String no) {
        return ApiResponse.ok(points.cancelExchange(MemberContext.id(), no));
    }

    @PostMapping("/api/c/points/exchanges/{no}/complete")
    public ApiResponse<Map<String, Object>> complete(@PathVariable String no) {
        return ApiResponse.ok(points.completeExchange(MemberContext.id(), no));
    }

    @PutMapping("/api/c/points/birthday")
    public ApiResponse<Map<String, Object>> birthday(@RequestBody BirthdayBody body) {
        if (body == null || body.month() == null) {
            throw new ApiException(400, "请选择生日月份");
        }
        return ApiResponse.ok(points.birthday(MemberContext.id(), body.month()));
    }

    public record ActivityBody(String id, String answer) {
    }

    public record ReviewBody(
            Long orderId,
            String text,
            Boolean withPhoto,
            Integer productScore,
            Integer deliveryScore,
            Integer speedScore,
            java.util.List<String> images,
            Boolean anonymous
    ) {
    }

    @GetMapping("/api/c/points/reviews/{orderId}")
    public ApiResponse<Map<String, Object>> reviewTarget(@PathVariable long orderId) {
        return ApiResponse.ok(points.reviewTarget(MemberContext.id(), orderId));
    }

    public record ExchangeBody(String giftId) {
    }

    public record BirthdayBody(Integer month) {
    }
}
