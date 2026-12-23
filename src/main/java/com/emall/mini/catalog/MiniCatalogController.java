package com.emall.mini.catalog;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import com.emall.api.ApiResponse;
import com.emall.mini.auth.MemberContext;
import com.emall.web.HomeBannerService;
import com.emall.web.HomeSectionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MiniCatalogController {

    private final MiniCatalogService catalog;
    private final HomeSectionService sections;
    private final HomeBannerService banners;
    private final JdbcTemplate jdbc;

    public MiniCatalogController(MiniCatalogService catalog, HomeSectionService sections, HomeBannerService banners, JdbcTemplate jdbc) {
        this.catalog = catalog;
        this.sections = sections;
        this.banners = banners;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/c/home")
    public ApiResponse<Map<String, Object>> home() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("featured", catalog.featured());
        data.put("recommended", catalog.recommended());
        data.put("hot", catalog.hot());
        data.put("sections", sections.visible());
        data.put("banners", banners.all());
        data.put("pendingMedicine", pendingMedicine());
        data.put("profileSaved", profileSaved());
        return ApiResponse.ok(data);
    }

    @GetMapping("/api/c/categories")
    public ApiResponse<List<Map<String, Object>>> categories() {
        return ApiResponse.ok(catalog.categories());
    }

    @GetMapping("/api/c/products")
    public ApiResponse<List<Map<String, Object>>> products(@RequestParam(required = false) String tab) {
        return ApiResponse.ok(catalog.products(tab));
    }

    @GetMapping("/api/c/products/{id}")
    public ApiResponse<Map<String, Object>> product(
            @PathVariable long id,
            @RequestParam(required = false) Long inviter
    ) {
        return ApiResponse.ok(catalog.product(id, inviter));
    }

    @PostMapping("/api/c/reviews/{id}/replies")
    public ApiResponse<Map<String, Object>> reply(@PathVariable long id, @RequestBody ReplyBody body) {
        if (body == null) {
            throw new ApiException(400, "请填写回复");
        }
        return ApiResponse.ok(catalog.reply(MemberContext.id(), id, body.content()));
    }

    public record ReplyBody(String content) {
    }

    private int pendingMedicine() {
        Long memberId = MemberContext.optional();
        if (memberId == null) {
            return 0;
        }
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM medication_plan p
                LEFT JOIN medication_intake i ON i.plan_id = p.id AND i.plan_date = CURDATE()
                WHERE p.member_id = ? AND p.status = 'ENABLED' AND (i.status IS NULL OR i.status <> 'TAKEN')
                """, Integer.class, memberId);
        return count == null ? 0 : count;
    }

    private boolean profileSaved() {
        Long memberId = MemberContext.optional();
        if (memberId == null) {
            return false;
        }
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM member_health_profile WHERE member_id = ?",
                Integer.class,
                memberId
        );
        return count != null && count > 0;
    }
}
