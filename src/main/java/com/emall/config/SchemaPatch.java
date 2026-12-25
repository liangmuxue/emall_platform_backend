package com.emall.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Order(1)
public class SchemaPatch implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SchemaPatch.class);

    private final JdbcTemplate jdbc;

    public SchemaPatch(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        addColumn(
                "point_ledger",
                "point_bucket",
                "ALTER TABLE point_ledger ADD COLUMN point_bucket VARCHAR(20) NOT NULL DEFAULT 'BEHAVIOR' COMMENT 'CONSUMPTION消费/CATEGORY品类加码/BEHAVIOR行为' AFTER change_type"
        );
        addColumn(
                "point_ledger",
                "expire_at",
                "ALTER TABLE point_ledger ADD COLUMN expire_at DATETIME NULL COMMENT '获得积分一年后到期，扣减流水为空' AFTER points_after"
        );
        addColumn(
                "sales_order",
                "full_reduction_amount",
                "ALTER TABLE sales_order ADD COLUMN full_reduction_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00 COMMENT '满减金额' AFTER goods_amount"
        );
        addColumn(
                "sales_order",
                "coupon_amount",
                "ALTER TABLE sales_order ADD COLUMN coupon_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00 COMMENT '优惠券金额' AFTER full_reduction_amount"
        );
        addColumn(
                "product_spu",
                "fake_sold_count",
                "ALTER TABLE product_spu ADD COLUMN fake_sold_count INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '展示附加已售，顾客看到的已售等于真实销量加这个数' AFTER sold_count"
        );
        addColumn(
                "product_review",
                "product_score",
                "ALTER TABLE product_review ADD COLUMN product_score TINYINT UNSIGNED NULL COMMENT '商品评价，1到5星' AFTER review_content"
        );
        addColumn(
                "product_review",
                "delivery_score",
                "ALTER TABLE product_review ADD COLUMN delivery_score TINYINT UNSIGNED NULL COMMENT '配送服务，1到5星' AFTER product_score"
        );
        addColumn(
                "product_review",
                "speed_score",
                "ALTER TABLE product_review ADD COLUMN speed_score TINYINT UNSIGNED NULL COMMENT '送货速度，1到5星' AFTER delivery_score"
        );
        addColumn(
                "family_procurement",
                "fulfillment_mode",
                "ALTER TABLE family_procurement ADD COLUMN fulfillment_mode VARCHAR(20) NULL COMMENT 'EXPRESS 送货上门 / SELF_PICKUP 到店自提，空则由家人填写' AFTER note"
        );
        addColumn(
                "family_procurement",
                "pickup_point_id",
                "ALTER TABLE family_procurement ADD COLUMN pickup_point_id BIGINT UNSIGNED NULL AFTER fulfillment_mode"
        );
        addColumn(
                "family_procurement",
                "consignee_snapshot_json",
                "ALTER TABLE family_procurement ADD COLUMN consignee_snapshot_json JSON NULL COMMENT '发起人已填的收货信息，家人可以改' AFTER pickup_point_id"
        );
        addColumn(
                "family_procurement",
                "remark",
                "ALTER TABLE family_procurement ADD COLUMN remark VARCHAR(500) NULL AFTER consignee_snapshot_json"
        );
        addColumn(
                "sales_order",
                "recipient_member_id",
                "ALTER TABLE sales_order ADD COLUMN recipient_member_id BIGINT UNSIGNED NULL COMMENT '代购时的收货会员' AFTER member_id"
        );
        addColumn(
                "sales_order",
                "proxy_order",
                "ALTER TABLE sales_order ADD COLUMN proxy_order TINYINT(1) NOT NULL DEFAULT 0 COMMENT '1 表示家人代购' AFTER recipient_member_id"
        );
        addColumn(
                "family_invitation",
                "expires_at",
                "ALTER TABLE family_invitation ADD COLUMN expires_at DATETIME NULL COMMENT '超过这个时间未接受则失效' AFTER accepted_at"
        );
        addColumn(
                "product_review",
                "anonymous",
                "ALTER TABLE product_review ADD COLUMN anonymous TINYINT(1) NOT NULL DEFAULT 0 COMMENT '1 表示匿名，商品页不显示昵称' AFTER speed_score"
        );
        reviewReplies();
        shareOfferTables();
        addColumn(
                "sales_order_item",
                "sharer_member_id",
                "ALTER TABLE sales_order_item ADD COLUMN sharer_member_id BIGINT UNSIGNED NULL COMMENT '带来这件商品成交的分享人' AFTER in_points_zone"
        );
        addColumn(
                "sales_order_item",
                "share_offer_id",
                "ALTER TABLE sales_order_item ADD COLUMN share_offer_id BIGINT UNSIGNED NULL COMMENT '成交时使用的分享优惠' AFTER sharer_member_id"
        );
        addColumn(
                "sales_order_item",
                "share_discount_amount",
                "ALTER TABLE sales_order_item ADD COLUMN share_discount_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00 COMMENT '该行因分享优惠少收的金额' AFTER share_offer_id"
        );
        if (columnRequired("product_sku", "unit_name")) {
            jdbc.update(
                    "ALTER TABLE product_sku MODIFY unit_name VARCHAR(20) NULL COMMENT '可售规格的单位，分组规格为空'"
            );
            log.info("product_sku.unit_name now nullable");
        }
        if (columnRequired("product_sku", "sale_price")) {
            jdbc.update(
                    "ALTER TABLE product_sku MODIFY sale_price DECIMAL(12,2) NULL COMMENT '可售规格售价，分组规格为空'"
            );
            log.info("product_sku.sale_price now nullable");
        }
        jdbc.update("""
                DELETE st FROM inventory_stock st
                INNER JOIN product_sku parent ON parent.id = st.sku_id
                WHERE EXISTS (SELECT 1 FROM product_sku child WHERE child.parent_sku_id = parent.id)
                """);
        jdbc.update("""
                UPDATE product_sku parent
                JOIN (
                    SELECT DISTINCT parent_sku_id AS id FROM product_sku WHERE parent_sku_id IS NOT NULL
                ) grouped ON grouped.id = parent.id
                SET parent.unit_name = NULL,
                    parent.sale_price = NULL,
                    parent.market_price = NULL,
                    parent.member_price = NULL
                """);
        if (!indexExists("point_ledger", "idx_point_bucket_expire")) {
            jdbc.update(
                    "ALTER TABLE point_ledger ADD INDEX idx_point_bucket_expire (member_id, point_bucket, expire_at)"
            );
            log.info("added index point_ledger.idx_point_bucket_expire");
        }
        homeSections();
        homeBanners();
        afterSaleReasons();
    }

    private void afterSaleReasons() {
        if (!tableExists("after_sale_reason")) {
            jdbc.update("""
                    CREATE TABLE after_sale_reason (
                      id BIGINT UNSIGNED PRIMARY KEY AUTO_INCREMENT,
                      apply_type VARCHAR(20) NOT NULL DEFAULT 'RETURN_REFUND' COMMENT 'RETURN_REFUND退货 / EXCHANGE换货',
                      reason_text VARCHAR(40) NOT NULL,
                      sort_no INT NOT NULL,
                      enabled TINYINT(1) NOT NULL DEFAULT 1,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                      INDEX idx_after_sale_reason_sort (apply_type, enabled, sort_no, id)
                    ) ENGINE=InnoDB COMMENT='平台维护的售后申请原因'
                    """);
            log.info("created table after_sale_reason");
        }
        addColumn(
                "after_sale_reason",
                "apply_type",
                "ALTER TABLE after_sale_reason ADD COLUMN apply_type VARCHAR(20) NOT NULL DEFAULT 'RETURN_REFUND' COMMENT 'RETURN_REFUND退货 / EXCHANGE换货' AFTER id"
        );
        seedReasons("RETURN_REFUND", new String[]{"不想要了", "商品有质量问题", "发错货或少件", "商品与描述不符", "其他"});
        seedReasons("EXCHANGE", new String[]{"质量问题", "发错货", "尺码/规格不合适", "商品破损", "其他"});
    }

    private void seedReasons(String applyType, String[] defaults) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM after_sale_reason WHERE apply_type = ?",
                Integer.class,
                applyType
        );
        if (count != null && count > 0) {
            return;
        }
        for (int index = 0; index < defaults.length; index++) {
            jdbc.update(
                    "INSERT INTO after_sale_reason (apply_type, reason_text, sort_no, enabled) VALUES (?, ?, ?, 1)",
                    applyType,
                    defaults[index],
                    index + 1
            );
        }
        log.info("seeded default after_sale_reason rows for {}", applyType);
    }

    private void homeBanners() {
        if (tableExists("home_banner")) {
            return;
        }
        jdbc.update("""
                CREATE TABLE home_banner (
                  banner_key VARCHAR(32) PRIMARY KEY,
                  title VARCHAR(40) NOT NULL,
                  subtitle VARCHAR(80) NOT NULL,
                  action_text VARCHAR(20) NOT NULL,
                  image_url VARCHAR(255) NOT NULL,
                  visual VARCHAR(20) NOT NULL,
                  link_type VARCHAR(10) NOT NULL,
                  link_url VARCHAR(500) NOT NULL,
                  sort_no INT NOT NULL,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                ) ENGINE=InnoDB COMMENT='小程序首页横幅'
                """);
        log.info("created table home_banner");
        String[][] defaults = {
                {"welcome", "今天也要\n好好照顾自己", "先看看今天的健康建议和待办。", "查看建议", "/assets/advice-leaf.jpg", "welcome", "MINI", "/pages/consultant/consultant", "1"},
                {"advisor", "先让健康顾问认识您", "补充血压、血糖等信息，建议会更贴心。", "完善健康数据", "/assets/advice-advisor.jpg", "advisor", "MINI", "/pages/consultant/consultant", "2"},
                {"health", "把健康变化记下来", "记录血压等指标，方便以后回看。", "记录健康数据", "/assets/advice-health.jpg", "health", "MINI", "/pages/health/health", "3"}
        };
        for (String[] row : defaults) {
            jdbc.update("""
                    INSERT INTO home_banner (banner_key, title, subtitle, action_text, image_url, visual, link_type, link_url, sort_no)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, row[0], row[1], row[2], row[3], row[4], row[5], row[6], row[7], Integer.parseInt(row[8]));
        }
    }

    private void homeSections() {
        if (!tableExists("home_section")) {
            jdbc.update("""
                    CREATE TABLE home_section (
                      section_key VARCHAR(32) PRIMARY KEY,
                      title VARCHAR(40) NOT NULL,
                      sort_no INT NOT NULL,
                      hidden TINYINT(1) NOT NULL DEFAULT 0,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                    ) ENGINE=InnoDB COMMENT='小程序首页板块。第一块健康建议固定，这里只排其余板块'
                    """);
            log.info("created table home_section");
        }
        String[][] defaults = {
                {"tasks", "今日健康任务", "1"},
                {"featured", "新品与爆品", "2"},
                {"recommended", "营养好物推荐", "3"},
                {"science", "科普视频", "4"},
                {"hot", "热卖榜单", "5"},
                {"advisor", "健康顾问", "6"},
                {"topic", "本周选购专题", "7"},
                {"notices", "健康咨询", "8"}
        };
        for (String[] row : defaults) {
            jdbc.update("""
                    INSERT INTO home_section (section_key, title, sort_no, hidden)
                    SELECT ?, ?, ?, 0 FROM DUAL
                    WHERE NOT EXISTS (SELECT 1 FROM home_section WHERE section_key = ?)
                    """, row[0], row[1], Integer.parseInt(row[2]), row[0]);
        }
    }

    private void reviewReplies() {
        if (!tableExists("review_reply")) {
            jdbc.update("""
                    CREATE TABLE review_reply (
                      id BIGINT UNSIGNED PRIMARY KEY AUTO_INCREMENT,
                      review_id BIGINT UNSIGNED NOT NULL,
                      parent_id BIGINT UNSIGNED NULL COMMENT '空：直接回这条评价；有值：回某一条回复',
                      author_type VARCHAR(20) NOT NULL COMMENT 'MERCHANT 商家 / MEMBER 会员',
                      member_id BIGINT UNSIGNED NULL,
                      merchant_account_id BIGINT UNSIGNED NULL,
                      content VARCHAR(500) NOT NULL,
                      status VARCHAR(20) NOT NULL DEFAULT 'VISIBLE' COMMENT '会员回复先 PENDING，商家审核通过后 VISIBLE，驳回 REJECTED，屏蔽 HIDDEN',
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      INDEX idx_reply_review (review_id, id),
                      INDEX idx_reply_parent (parent_id),
                      CONSTRAINT fk_reply_review FOREIGN KEY (review_id) REFERENCES product_review(id),
                      CONSTRAINT fk_reply_parent FOREIGN KEY (parent_id) REFERENCES review_reply(id),
                      CONSTRAINT fk_reply_member FOREIGN KEY (member_id) REFERENCES member_account(id),
                      CONSTRAINT fk_reply_merchant FOREIGN KEY (merchant_account_id) REFERENCES merchant_account(id),
                      CONSTRAINT ck_review_reply_author CHECK (
                        (author_type = 'MERCHANT' AND member_id IS NULL)
                        OR (author_type = 'MEMBER' AND member_id IS NOT NULL AND merchant_account_id IS NULL)
                      )
                    ) ENGINE=InnoDB COMMENT '评价下的多轮回复。商家、购买用户、其他用户都写在这里'
                    """);
            log.info("created table review_reply");
        }
        if (!columnExists("product_review", "reply_content")) {
            return;
        }
        jdbc.update("""
                INSERT INTO review_reply (review_id, parent_id, author_type, content, status, created_at)
                SELECT r.id, NULL, 'MERCHANT', TRIM(r.reply_content), 'VISIBLE', r.created_at
                FROM product_review r
                WHERE r.reply_content IS NOT NULL AND TRIM(r.reply_content) <> ''
                  AND NOT EXISTS (
                    SELECT 1 FROM review_reply x
                    WHERE x.review_id = r.id AND x.author_type = 'MERCHANT' AND x.parent_id IS NULL
                      AND x.content = TRIM(r.reply_content)
                  )
                """);
        jdbc.update("ALTER TABLE product_review DROP COLUMN reply_content");
        log.info("moved product_review.reply_content into review_reply");
    }

    private void shareOfferTables() {
        if (!tableExists("product_share_offer")) {
            jdbc.update("""
                    CREATE TABLE product_share_offer (
                      id BIGINT UNSIGNED PRIMARY KEY AUTO_INCREMENT,
                      shop_id BIGINT UNSIGNED NOT NULL,
                      spu_id BIGINT UNSIGNED NOT NULL,
                      offer_type VARCHAR(20) NOT NULL COMMENT 'RATE折扣 / AMOUNT每件减免',
                      offer_value DECIMAL(12,2) NOT NULL COMMENT 'RATE时为折扣，如 8.50 表示 8.5 折；AMOUNT时为每件减免金额',
                      status VARCHAR(20) NOT NULL DEFAULT 'ENABLED',
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                      UNIQUE KEY uk_share_offer_spu (spu_id),
                      INDEX idx_share_offer_shop (shop_id, status),
                      CONSTRAINT fk_share_offer_shop FOREIGN KEY (shop_id) REFERENCES shop(id),
                      CONSTRAINT fk_share_offer_spu FOREIGN KEY (spu_id) REFERENCES product_spu(id)
                    ) ENGINE=InnoDB COMMENT='商品分享优惠。被选中的人自己买、以及别人从他的分享进来买，都按这个优惠计价'
                    """);
            log.info("created table product_share_offer");
        }
        if (!tableExists("product_share_offer_member")) {
            jdbc.update("""
                    CREATE TABLE product_share_offer_member (
                      offer_id BIGINT UNSIGNED NOT NULL,
                      member_id BIGINT UNSIGNED NOT NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      PRIMARY KEY (offer_id, member_id),
                      INDEX idx_share_offer_member (member_id),
                      CONSTRAINT fk_share_offer_member_offer FOREIGN KEY (offer_id) REFERENCES product_share_offer(id),
                      CONSTRAINT fk_share_offer_member_member FOREIGN KEY (member_id) REFERENCES member_account(id)
                    ) ENGINE=InnoDB COMMENT='商品分享优惠指定的分享人'
                    """);
            log.info("created table product_share_offer_member");
        }
        if (!tableExists("member_share_offer")) {
            jdbc.update("""
                    CREATE TABLE member_share_offer (
                      member_id BIGINT UNSIGNED NOT NULL,
                      spu_id BIGINT UNSIGNED NOT NULL,
                      sharer_member_id BIGINT UNSIGNED NOT NULL,
                      offer_id BIGINT UNSIGNED NOT NULL,
                      captured_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      PRIMARY KEY (member_id, spu_id),
                      INDEX idx_member_share_sharer (sharer_member_id, spu_id),
                      CONSTRAINT fk_member_share_member FOREIGN KEY (member_id) REFERENCES member_account(id),
                      CONSTRAINT fk_member_share_spu FOREIGN KEY (spu_id) REFERENCES product_spu(id),
                      CONSTRAINT fk_member_share_sharer FOREIGN KEY (sharer_member_id) REFERENCES member_account(id),
                      CONSTRAINT fk_member_share_offer FOREIGN KEY (offer_id) REFERENCES product_share_offer(id),
                      CONSTRAINT chk_member_share_not_self CHECK (member_id <> sharer_member_id)
                    ) ENGINE=InnoDB COMMENT='会员从分享进入后记下的商品优惠来源。同一商品以最后一次有效分享为准'
                    """);
            log.info("created table member_share_offer");
        }
    }

    private boolean tableExists(String table) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                Integer.class,
                table
        );
        return count != null && count > 0;
    }

    private boolean columnExists(String table, String column) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                Integer.class,
                table,
                column
        );
        return count != null && count > 0;
    }

    private void addColumn(String table, String column, String sql) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                Integer.class,
                table,
                column
        );
        if (count != null && count > 0) {
            return;
        }
        jdbc.update(sql);
        log.info("added column {}.{}", table, column);
    }

    private boolean columnRequired(String table, String column) {
        String nullable = jdbc.queryForObject(
                "SELECT IS_NULLABLE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                String.class,
                table,
                column
        );
        return nullable != null && !"YES".equalsIgnoreCase(nullable);
    }

    private boolean indexExists(String table, String index) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ?",
                Integer.class,
                table,
                index
        );
        return count != null && count > 0;
    }
}
