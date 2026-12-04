package com.emall.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Order(4)
public class PickupPointSeed implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PickupPointSeed.class);

    private final JdbcTemplate jdbc;

    public PickupPointSeed(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        seed(
                "PP0001",
                "颐健优选自提点",
                "林慧",
                "13800003001",
                "北京市朝阳区健康路 88 号",
                "09:00-21:00",
                116.443108,
                39.921470
        );
        seed(
                "PP0002",
                "颐健优选·中关村自提点",
                "王磊",
                "13800003002",
                "北京市海淀区中关村大街 1 号海龙大厦 1 层",
                "09:00-20:00",
                116.316833,
                39.983424
        );
        seed(
                "PP0003",
                "颐健优选·金融街自提点",
                "张敏",
                "13800003003",
                "北京市西城区金融大街 9 号金融街中心 B1",
                "10:00-20:00",
                116.358391,
                39.913318
        );
        seed(
                "PP0004",
                "颐健优选·安定门自提点",
                "刘洋",
                "13800003004",
                "北京市东城区安定门外大街 138 号皇城国际中心",
                "09:00-21:00",
                116.408867,
                39.949456
        );
        seed(
                "PP0005",
                "颐健优选·方庄自提点",
                "赵婷",
                "13800003005",
                "北京市丰台区方庄路 18 号紫芳园一区南门便利店旁",
                "09:00-20:30",
                116.434592,
                39.865214
        );
    }

    private void seed(
            String pointNo,
            String name,
            String manager,
            String mobile,
            String address,
            String hours,
            double longitude,
            double latitude
    ) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pickup_point WHERE point_no = ? OR point_name = ?",
                Integer.class,
                pointNo,
                name
        );
        if (count != null && count > 0) {
            return;
        }
        jdbc.update("""
                INSERT INTO pickup_point
                (point_no, point_name, manager_name, manager_mobile, address, longitude, latitude, pickup_hours, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'ENABLED')
                """, pointNo, name, manager, mobile, address, longitude, latitude, hours);
        log.info("seeded pickup point {}", pointNo);
    }
}