package com.emall.mini.address;

import java.util.List;
import java.util.Map;

import com.emall.api.ApiResponse;
import com.emall.mini.auth.MemberContext;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MiniAddressController {

    private final MiniAddressService addresses;

    public MiniAddressController(MiniAddressService addresses) {
        this.addresses = addresses;
    }

    @GetMapping("/api/c/addresses")
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(addresses.list(MemberContext.id()));
    }

    @GetMapping("/api/c/addresses/{id}")
    public ApiResponse<Map<String, Object>> one(@PathVariable long id) {
        return ApiResponse.ok(addresses.one(MemberContext.id(), id));
    }

    @PostMapping("/api/c/addresses")
    public ApiResponse<Map<String, Object>> create(@RequestBody AddressBody body) {
        return ApiResponse.ok(addresses.create(MemberContext.id(), body));
    }

    @PutMapping("/api/c/addresses/{id}")
    public ApiResponse<Map<String, Object>> update(@PathVariable long id, @RequestBody AddressBody body) {
        return ApiResponse.ok(addresses.update(MemberContext.id(), id, body));
    }

    @PutMapping("/api/c/addresses/{id}/default")
    public ApiResponse<Map<String, Object>> makeDefault(@PathVariable long id) {
        addresses.makeDefault(MemberContext.id(), id);
        return ApiResponse.ok(addresses.one(MemberContext.id(), id));
    }

    @DeleteMapping("/api/c/addresses/{id}")
    public ApiResponse<Map<String, Object>> remove(@PathVariable long id) {
        addresses.remove(MemberContext.id(), id);
        return ApiResponse.ok(Map.of("ok", true));
    }

    public record AddressBody(
            String receiverName,
            String receiverMobile,
            String province,
            String city,
            String district,
            String detailAddress,
            Boolean isDefault
    ) {
    }
}
