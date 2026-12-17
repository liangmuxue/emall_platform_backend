package com.emall.mini.family;

import java.util.List;
import java.util.Map;

import com.emall.api.ApiResponse;
import com.emall.mini.auth.MemberContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class FamilyController {

    private final FamilyService family;
    private final FamilyProcurementService procurement;

    public FamilyController(FamilyService family, FamilyProcurementService procurement) {
        this.family = family;
        this.procurement = procurement;
    }

    @GetMapping("/api/c/family/members")
    public ApiResponse<List<Map<String, Object>>> members() {
        return ApiResponse.ok(family.members(MemberContext.id()));
    }

    @PostMapping("/api/c/family/invitations")
    public ApiResponse<Map<String, Object>> create() {
        return ApiResponse.ok(family.create(MemberContext.id()));
    }

    @GetMapping("/api/c/family/invitations/{code}")
    public ApiResponse<Map<String, Object>> invitation(@PathVariable String code) {
        return ApiResponse.ok(family.invitation(MemberContext.id(), code));
    }

    @PostMapping("/api/c/family/invitations/{code}/accept")
    public ApiResponse<Map<String, Object>> accept(@PathVariable String code) {
        return ApiResponse.ok(family.accept(MemberContext.id(), code));
    }

    @PostMapping("/api/c/family/procurements")
    public ApiResponse<Map<String, Object>> createProcurement(@RequestBody(required = false) FamilyProcurementService.Request body) {
        return ApiResponse.ok(procurement.create(MemberContext.id(), body));
    }

    @GetMapping("/api/c/family/procurements")
    public ApiResponse<Map<String, Object>> procurements() {
        return ApiResponse.ok(procurement.list(MemberContext.id()));
    }

    @GetMapping("/api/c/family/procurements/{id}")
    public ApiResponse<Map<String, Object>> procurement(@PathVariable long id) {
        return ApiResponse.ok(procurement.detail(MemberContext.id(), id));
    }

    @PostMapping("/api/c/family/procurements/{id}/cancel")
    public ApiResponse<Map<String, Object>> cancelProcurement(@PathVariable long id) {
        return ApiResponse.ok(procurement.cancel(MemberContext.id(), id));
    }

    @PostMapping("/api/c/family/procurements/{id}/order")
    public ApiResponse<Map<String, Object>> orderProcurement(
            @PathVariable long id,
            @RequestBody(required = false) FamilyProcurementService.Request body
    ) {
        return ApiResponse.ok(procurement.place(MemberContext.id(), id, body));
    }
}
