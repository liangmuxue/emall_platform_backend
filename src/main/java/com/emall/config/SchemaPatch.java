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
