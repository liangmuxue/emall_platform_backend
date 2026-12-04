package com.emall.mini.pickup;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MiniPickupController {

    private final JdbcTemplate jdbc;

    public MiniPickupController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/c/pickup-points")
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(jdbc.query("""
                SELECT id, point_name, address, pickup_hours, manager_mobile
                FROM pickup_point
                WHERE status = 'ENABLED'
                ORDER BY id
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("name", rs.getString("point_name"));
            item.put("address", rs.getString("address"));
            String hours = rs.getString("pickup_hours");
            item.put("hours", hours == null ? "" : hours);
            item.put("mobile", rs.getString("manager_mobile"));
            String detail = rs.getString("address");
            if (hours != null && !hours.isBlank()) {
                detail = detail + " · " + hours;
            }
            item.put("text", detail);
            return item;
        }));
    }
}