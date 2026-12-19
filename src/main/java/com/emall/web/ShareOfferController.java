package com.emall.web;

import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import com.emall.api.ApiResponse;
import com.emall.auth.Session;
import com.emall.mini.auth.MemberContext;
import com.emall.trade.ShareOfferService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ShareOfferController {

    private final ShareOfferService offers;

    public ShareOfferController(ShareOfferService offers) {
        this.offers = offers;
    }

    @GetMapping("/api/merchant/products/{id}/share-members")
    public ApiResponse<List<Map<String, Object>>> members(
            HttpServletRequest request,
            @PathVariable long id,
            @RequestParam(required = false) String keyword
    ) {
        offers.merchantOffer(session(request).accountId(), id);
        return ApiResponse.ok(offers.searchMembers(session(request).accountId(), keyword));
    }

    @GetMapping("/api/merchant/products/{id}/share-offer")
    public ApiResponse<Map<String, Object>> offer(HttpServletRequest request, @PathVariable long id) {
        return ApiResponse.ok(offers.merchantOffer(session(request).accountId(), id));
    }

    @PutMapping("/api/merchant/products/{id}/share-offer")
    public ApiResponse<Map<String, Object>> save(
            HttpServletRequest request,
            @PathVariable long id,
            @RequestBody ShareOfferService.SaveBody body
    ) {
        return ApiResponse.ok(offers.save(session(request).accountId(), id, body));
    }

    @PostMapping("/api/c/share-offers/capture")
    public ApiResponse<Void> capture(@RequestBody CaptureBody body) {
        if (body == null || body.spuId() == null || body.sharerId() == null) {
            throw new ApiException(400, "分享无效");
        }
        offers.capture(MemberContext.id(), body.spuId(), body.sharerId());
        return ApiResponse.ok(null);
    }

    private static Session session(HttpServletRequest request) {
        return (Session) request.getAttribute(Session.ATTR);
    }

    public record CaptureBody(Long spuId, Long sharerId) {
    }
}
