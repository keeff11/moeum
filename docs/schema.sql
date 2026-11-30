-- =====================================================================
-- 공동구매 · 단독 판매 플랫폼 스키마 v3 (MySQL 8.0)
--
-- v2 대비 변경점 (프론트 API 계약 반영)
--   · 금액 구조 변경 — 옵션이 deposit1/deposit2 를 절대값으로 갖는다
--     (기존 base_price + extra_price 방식 폐기)
--   · 배송비를 셀러 단위로 이동 — 한 셀러 주문은 배송비 1회
--   · sale_form.max_per_user 추가 (1인당 구매 상한)
--   · buyer_address 분리 — /me/address 로 재사용되는 단일 배송지
--   · order_group.status 에 CONFIRMING 추가 (프론트 계약)
--   · checkout_session = order_group (CREATED 상태). 별도 테이블 아님
-- =====================================================================

SET NAMES utf8mb4;

-- ---------------------------------------------------------------------
-- 셀러 — 배송비의 주체
-- ---------------------------------------------------------------------
CREATE TABLE seller (
    id                  BIGINT       NOT NULL AUTO_INCREMENT,
    kakao_id            VARCHAR(64)  NOT NULL,
    store_slug          VARCHAR(64)  NOT NULL COMMENT '판매공간 URL 식별자',
    review_status       VARCHAR(20)  NOT NULL DEFAULT 'PENDING'
                        COMMENT 'PENDING, APPROVED, REJECTED',

    shipping_fee        INT          NOT NULL DEFAULT 0 COMMENT '주문 묶음당 1회 부과',
    free_shipping_over  INT              NULL COMMENT '이 금액 이상 무료. NULL이면 미적용',

    business_no_enc     VARBINARY(255)   NULL COMMENT '사업자번호(암호화)',
    settlement_acct_enc VARBINARY(255)   NULL COMMENT '정산계좌(암호화)',
    representative_name VARCHAR(50)      NULL,
    phone               VARCHAR(20)      NULL,
    email               VARCHAR(120)     NULL,
    approved_at         DATETIME(6)      NULL,
    created_at          DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at          DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
                        ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_seller_kakao (kakao_id),
    UNIQUE KEY uk_seller_slug  (store_slug)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 판매 폼 — 재고 확보의 단위
-- ---------------------------------------------------------------------
CREATE TABLE sale_form (
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    seller_id        BIGINT       NOT NULL,
    title            VARCHAR(200) NOT NULL,
    slug             VARCHAR(120) NOT NULL,
    sale_type        VARCHAR(10)  NOT NULL COMMENT 'GROUP, SOLO',
    status           VARCHAR(20)  NOT NULL DEFAULT 'DRAFT'
                     COMMENT 'DRAFT, SELLING, PAUSED, CLOSED, ENDED',

    stock_max        INT          NOT NULL,
    held             INT          NOT NULL DEFAULT 0 COMMENT '결제 확정 전 선점 수량',
    sold             INT          NOT NULL DEFAULT 0,
    target_qty       INT              NULL COMMENT '목표수량(최소). SOLO 는 NULL',
    max_per_user     INT              NULL COMMENT '1인당 구매 상한. NULL이면 무제한',

    opens_at         DATETIME(6)      NULL,
    closes_at        DATETIME(6)      NULL,
    extended_count   INT          NOT NULL DEFAULT 0,
    shortfall_policy VARCHAR(10)      NULL COMMENT 'CANCEL, EXTEND, PROCEED',

    ship_start_text  VARCHAR(100)     NULL COMMENT '8월 20일(월) 순차발송 — 서버가 포맷',
    min_order_amount INT          NOT NULL DEFAULT 0,
    shipping_fee     INT              NULL COMMENT '폼별 배송비 (V13 · D-053). NULL 이면 seller.shipping_fee',
    description_json JSON             NULL COMMENT 'Lexical JSON (ADR 0001)',
    progress_public  TINYINT(1)   NOT NULL DEFAULT 1,

    created_at       DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at       DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
                     ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_sale_form_slug (seller_id, slug),
    KEY idx_sale_form_status (status, closes_at),
    CONSTRAINT fk_sale_form_seller FOREIGN KEY (seller_id) REFERENCES seller (id),
    CONSTRAINT ck_sale_form_qty CHECK (held >= 0 AND sold >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


CREATE TABLE sale_form_history (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    sale_form_id BIGINT       NOT NULL,
    field        VARCHAR(50)  NOT NULL,
    old_value    VARCHAR(500)     NULL,
    new_value    VARCHAR(500)     NULL,
    changed_by   BIGINT           NULL COMMENT 'seller.id',
    created_at   DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    KEY idx_history_form (sale_form_id, created_at),
    CONSTRAINT fk_history_form FOREIGN KEY (sale_form_id) REFERENCES sale_form (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 상품 — 가격은 옵션이 갖는다
-- ---------------------------------------------------------------------
CREATE TABLE product (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    sale_form_id BIGINT       NOT NULL,
    name         VARCHAR(200) NOT NULL,
    sort_order   INT          NOT NULL DEFAULT 0,
    created_at   DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    KEY idx_product_form (sale_form_id, sort_order),
    CONSTRAINT fk_product_form FOREIGN KEY (sale_form_id) REFERENCES sale_form (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 옵션 — 금액을 절대값으로 갖는다 (기준가 + 추가금 방식 아님)
-- 옵션 재고는 선택이다 (V14 · D-054). stock_max 가 NULL 이면 폼 재고만 따른다.
-- 한 폼 안에서는 전부 NULL 이거나 전부 값이 있어야 하고, 값이 있으면
-- sale_form.stock_max 는 옵션 합계로 서버가 계산한다.
-- 확보는 sale_form 조건부 UPDATE 뒤에 옵션 조건부 UPDATE 를 id 오름차순으로 한 번 더 건다.
-- 배송비는 없다 (폼 · 셀러 단위)
-- ---------------------------------------------------------------------
CREATE TABLE product_option (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    product_id      BIGINT       NOT NULL,
    name            VARCHAR(100) NOT NULL,
    deposit1_amount INT          NOT NULL COMMENT '1차금 절대값 — 주문 시 결제',
    deposit2_amount INT          NOT NULL DEFAULT 0 COMMENT '2차금 상품 잔금. 1차금이 전액이면 0',
    stock_max       INT              NULL COMMENT '옵션 재고 상한. NULL 이면 폼 재고만 따른다',
    held            INT          NOT NULL DEFAULT 0 COMMENT '결제 확정 전 선점 수량. 조건부 UPDATE 전용',
    sold            INT          NOT NULL DEFAULT 0 COMMENT '판매 확정 수량. 조건부 UPDATE 전용',
    sort_order      INT          NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    KEY idx_option_product (product_id, sort_order),
    CONSTRAINT fk_option_product FOREIGN KEY (product_id) REFERENCES product (id),
    CONSTRAINT ck_option_amount CHECK (deposit1_amount >= 0 AND deposit2_amount >= 0),
    CONSTRAINT ck_option_qty CHECK (held >= 0 AND sold >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 구매자
-- ---------------------------------------------------------------------
CREATE TABLE buyer (
    id         BIGINT      NOT NULL AUTO_INCREMENT,
    kakao_id   VARCHAR(64) NOT NULL,
    nickname   VARCHAR(50)     NULL COMMENT '카카오 프로필. 수령인 이름과는 별개',
    payer_id   VARCHAR(64)     NULL COMMENT 'point3 결제자 식별값. 받은 문자열 그대로',
    notify_phone             VARCHAR(20) NULL COMMENT '알림 받을 번호. 문자 인증을 마친 값만 (V18 · D-064)',
    notify_phone_verified_at DATETIME(6) NULL COMMENT 'notify_phone 을 인증한 시각',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_buyer_kakao (kakao_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 문자 인증번호 — /me/phone/verification (V18 · D-064)
--
-- 발송 간격(1분) · 하루 한도(구매자 · 번호 각 5회) · 시도 횟수(5회)를 여기서 센다.
-- 세션에 두지 않는다 — 세션을 새로 열면 한도가 초기화된다.
-- 유효한 것은 구매자별 마지막 한 건뿐이다. 인증번호는 해시로만 둔다.
-- ---------------------------------------------------------------------
CREATE TABLE phone_verification (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    buyer_id     BIGINT       NOT NULL,
    phone        VARCHAR(20)  NOT NULL COMMENT '인증할 번호 (숫자만)',
    code_hash    CHAR(64)     NOT NULL COMMENT 'SHA-256(번호:인증번호) hex',
    attempts     INT          NOT NULL DEFAULT 0 COMMENT '틀린 횟수',
    expires_at   DATETIME(6)  NOT NULL,
    verified_at  DATETIME(6)  NULL COMMENT '맞힌 시각. 찬 행은 다시 쓰지 않는다',
    created_at   DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    KEY idx_phone_verification_buyer (buyer_id, created_at),
    KEY idx_phone_verification_phone (phone, created_at),
    CONSTRAINT fk_phone_verification_buyer FOREIGN KEY (buyer_id) REFERENCES buyer (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 배송지 — /me/address. 구매자당 1건, 주문 시 스냅샷으로 복사
-- ---------------------------------------------------------------------
CREATE TABLE buyer_address (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    buyer_id       BIGINT       NOT NULL,
    recipient_name VARCHAR(50)  NOT NULL,
    phone          VARCHAR(20)  NOT NULL,
    postal_code    VARCHAR(10)      NULL,
    address1       VARCHAR(255) NOT NULL,
    address2       VARCHAR(255)     NULL,
    memo           VARCHAR(200)     NULL,
    updated_at     DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
                   ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_address_buyer (buyer_id),
    CONSTRAINT fk_address_buyer FOREIGN KEY (buyer_id) REFERENCES buyer (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 환불 계좌 — /me/refund-account. 구매자당 1건 (V15 · D-057)
--
-- 1차금 결제(/pay)의 선행 조건이다. 판매 유형을 가리지 않는다 — 단독(재고) 판매도
-- 같이 받는다. 정산이 끝난 뒤의 환불(S14 · B8-C3)은 결제 수단으로 되돌릴 수 없어
-- 돈을 보낼 곳이 여기밖에 없다.
--
-- 배송지와 달리 스냅샷을 뜨지 않는다. 환불은 몇 주 뒤에 일어나고, 그때 살아 있는
-- 계좌로 보내야 한다 — 주문 시점 값을 굳히면 해지된 계좌로 보내게 된다.
-- ---------------------------------------------------------------------
CREATE TABLE buyer_refund_account (
    id             BIGINT         NOT NULL AUTO_INCREMENT,
    buyer_id       BIGINT         NOT NULL,
    bank           VARCHAR(30)    NOT NULL COMMENT '은행명. 화면의 선택지를 그대로 받는다',
    account_no_enc VARBINARY(255) NOT NULL COMMENT '계좌번호(암호화)',
    holder_name    VARCHAR(50)    NOT NULL COMMENT '예금주',
    updated_at     DATETIME(6)    NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
                   ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_refund_account_buyer (buyer_id),
    CONSTRAINT fk_refund_account_buyer FOREIGN KEY (buyer_id) REFERENCES buyer (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 장바구니 — 셀러당 1개. 재고를 잡지 않는다
-- ---------------------------------------------------------------------
CREATE TABLE cart (
    id         BIGINT      NOT NULL AUTO_INCREMENT,
    buyer_id   BIGINT      NOT NULL,
    seller_id  BIGINT      NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
               ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_cart_buyer_seller (buyer_id, seller_id),
    CONSTRAINT fk_cart_buyer  FOREIGN KEY (buyer_id)  REFERENCES buyer (id),
    CONSTRAINT fk_cart_seller FOREIGN KEY (seller_id) REFERENCES seller (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


CREATE TABLE cart_item (
    id           BIGINT      NOT NULL AUTO_INCREMENT,
    cart_id      BIGINT      NOT NULL,
    sale_form_id BIGINT      NOT NULL COMMENT '담을 때 cart.seller_id 와 일치 검증',
    product_id   BIGINT      NOT NULL,
    option_id    BIGINT      NOT NULL,
    qty          INT         NOT NULL,
    created_at   DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_cart_item (cart_id, option_id),
    KEY idx_cart_item_form (sale_form_id),
    CONSTRAINT fk_cart_item_cart    FOREIGN KEY (cart_id)      REFERENCES cart (id),
    CONSTRAINT fk_cart_item_form    FOREIGN KEY (sale_form_id) REFERENCES sale_form (id),
    CONSTRAINT fk_cart_item_product FOREIGN KEY (product_id)   REFERENCES product (id),
    CONSTRAINT fk_cart_item_option  FOREIGN KEY (option_id)    REFERENCES product_option (id),
    CONSTRAINT ck_cart_item_qty CHECK (qty > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 주문 묶음 = checkout_session
--   결제 1회 · 배송지 1개 · 배송비 1회
--   바로구매는 orders 1건, 장바구니는 orders N건인 묶음일 뿐이다
-- ---------------------------------------------------------------------
CREATE TABLE order_group (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    session_token  VARCHAR(40)  NOT NULL COMMENT 'cs_xxx — B2 옵션·수량 확정 시 발급',
    order_token    VARCHAR(40)      NULL COMMENT 'ord_xxx — /pay 시점에 발급',
    buyer_id       BIGINT       NOT NULL,
    seller_id      BIGINT       NOT NULL COMMENT '한 묶음은 한 셀러로 제한',

    deposit1_total INT          NOT NULL COMMENT '1차금 합계 — B5 청구액',
    deposit2_total INT          NOT NULL DEFAULT 0 COMMENT '2차금 상품 잔금 합계',
    shipping_fee   INT          NOT NULL DEFAULT 0 COMMENT '셀러 배송비 1회분 스냅샷',

    status         VARCHAR(20)  NOT NULL DEFAULT 'CREATED'
                   COMMENT 'CREATED, PAY_PENDING, CONFIRMING, PAID, SECOND_PENDING, SECOND_PAID, SHIPPED, CANCELED, EXPIRED, FAILED',
    fail_reason    VARCHAR(100)     NULL,
    canceled_at    DATETIME(6)      NULL,
    created_at     DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at     DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
                   ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_group_session (session_token),
    UNIQUE KEY uk_group_order   (order_token),
    KEY idx_group_buyer  (buyer_id, created_at),
    KEY idx_group_seller (seller_id, status),
    KEY idx_group_status_updated (status, updated_at),
    CONSTRAINT fk_group_buyer  FOREIGN KEY (buyer_id)  REFERENCES buyer (id),
    CONSTRAINT fk_group_seller FOREIGN KEY (seller_id) REFERENCES seller (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 2차 결제 청구액 = deposit2_total + shipping_fee


-- ---------------------------------------------------------------------
-- 주문 — 판매 폼별. 진행 상태 머신이 여기서 돈다
-- ---------------------------------------------------------------------
CREATE TABLE orders (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    order_group_id BIGINT       NOT NULL,
    sale_form_id   BIGINT       NOT NULL,
    qty            INT          NOT NULL COMMENT '이 폼에서 확보한 총 수량',
    deposit1_sum   INT          NOT NULL,
    deposit2_sum   INT          NOT NULL DEFAULT 0,
    status         VARCHAR(20)  NOT NULL DEFAULT 'CREATED'
                   COMMENT 'CREATED, PAID, RECRUITING, CLOSED, PRODUCING, ARRIVED, SHIPPED, CANCELED, EXPIRED',
    canceled_at    DATETIME(6)      NULL,
    created_at     DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at     DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
                   ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_orders_group_form (order_group_id, sale_form_id),
    KEY idx_orders_form (sale_form_id, status),
    CONSTRAINT fk_orders_group FOREIGN KEY (order_group_id) REFERENCES order_group (id),
    CONSTRAINT fk_orders_form  FOREIGN KEY (sale_form_id)   REFERENCES sale_form (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


CREATE TABLE order_item (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    order_id        BIGINT       NOT NULL,
    product_id      BIGINT       NOT NULL,
    option_id       BIGINT       NOT NULL,
    qty             INT          NOT NULL,
    deposit1_amount INT          NOT NULL COMMENT '주문 시점 스냅샷',
    deposit2_amount INT          NOT NULL DEFAULT 0 COMMENT '주문 시점 스냅샷',
    product_name    VARCHAR(200) NOT NULL COMMENT '표시용 스냅샷',
    option_name     VARCHAR(100) NOT NULL COMMENT '표시용 스냅샷',
    PRIMARY KEY (id),
    KEY idx_item_order (order_id),
    KEY idx_item_option (product_id, option_id),
    CONSTRAINT fk_item_order   FOREIGN KEY (order_id)   REFERENCES orders (id),
    CONSTRAINT fk_item_product FOREIGN KEY (product_id) REFERENCES product (id),
    CONSTRAINT fk_item_option  FOREIGN KEY (option_id)  REFERENCES product_option (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 재고 홀드 — 판매 폼 단위이므로 orders 에 붙는다
-- ---------------------------------------------------------------------
CREATE TABLE stock_hold (
    id           BIGINT      NOT NULL AUTO_INCREMENT,
    order_id     BIGINT      NOT NULL,
    sale_form_id BIGINT      NOT NULL,
    qty          INT         NOT NULL,
    status       VARCHAR(20) NOT NULL DEFAULT 'HELD'
                 COMMENT 'HELD, COMMITTED, RELEASED',
    expires_at   DATETIME(6) NOT NULL COMMENT '기본 15분',
    created_at   DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_hold_order (order_id),
    KEY idx_hold_expire (status, expires_at),
    CONSTRAINT fk_hold_order FOREIGN KEY (order_id)     REFERENCES orders (id),
    CONSTRAINT fk_hold_form  FOREIGN KEY (sale_form_id) REFERENCES sale_form (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 결제 — 묶음당 최대 2행
-- ---------------------------------------------------------------------
CREATE TABLE payment (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    order_group_id  BIGINT      NOT NULL,
    phase           VARCHAR(10) NOT NULL COMMENT 'FIRST, SECOND',
    session_id      VARCHAR(128)    NULL COMMENT 'point3 sessionId',
    amount          INT         NOT NULL,
    supply_amount   INT             NULL,
    vat             INT             NULL,
    tax_free_amount INT         NOT NULL DEFAULT 0,
    status          VARCHAR(20) NOT NULL DEFAULT 'CREATED'
                    COMMENT 'CREATED, CAPTURE_PENDING, CAPTURED, FAILED',
    fail_reason     VARCHAR(100)    NULL,
    captured_at     DATETIME(6)     NULL,
    created_at      DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at      DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
                    ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_payment_group_phase (order_group_id, phase),
    UNIQUE KEY uk_payment_session (session_id),
    KEY idx_payment_pending (status, updated_at),
    CONSTRAINT fk_payment_group FOREIGN KEY (order_group_id) REFERENCES order_group (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


CREATE TABLE payment_event (
    id          BIGINT      NOT NULL AUTO_INCREMENT,
    payment_id  BIGINT      NOT NULL,
    from_status VARCHAR(20)     NULL,
    to_status   VARCHAR(20) NOT NULL,
    reason      VARCHAR(200)    NULL,
    actor       VARCHAR(10) NOT NULL COMMENT 'USER, BATCH, SELLER, SYSTEM',
    created_at  DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    KEY idx_event_payment (payment_id, created_at),
    CONSTRAINT fk_event_payment FOREIGN KEY (payment_id) REFERENCES payment (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 취소 · 환불
-- ---------------------------------------------------------------------
CREATE TABLE refund (
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    payment_id       BIGINT       NOT NULL,
    order_id         BIGINT           NULL COMMENT '특정 폼만 취소한 경우. 전액이면 NULL',
    point3_refund_id VARCHAR(128)     NULL,
    idempotency_key  VARCHAR(300)     NULL COMMENT '중복 차단용. 재시도용 아님',
    amount           INT          NOT NULL,
    tax_free_amount  INT          NOT NULL DEFAULT 0,
    vat              INT          NOT NULL DEFAULT 0,
    reason           VARCHAR(200)     NULL COMMENT '최대 200자',
    requested_by     VARCHAR(10)  NOT NULL COMMENT 'BUYER, SELLER, SYSTEM',
    status           VARCHAR(20)  NOT NULL DEFAULT 'PROCESSING'
                     COMMENT 'PROCESSING, COMPLETED, FAILED',
    settled_manual   TINYINT(1)   NOT NULL DEFAULT 0
                     COMMENT '정산 완료 후 셀러 직접 환불 접수건',
    manual_refunded_at DATETIME(6)    NULL
                     COMMENT '정산 후 셀러가 직접 이체를 마쳤다고 표시한 시각 (S14). 비어 있으면 환불 대기',
    created_at       DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at       DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
                     ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_refund_idem (idempotency_key),
    KEY idx_refund_payment (payment_id, created_at),
    KEY idx_refund_pending (status, updated_at),
    KEY idx_refund_manual (settled_manual, manual_refunded_at),
    CONSTRAINT fk_refund_payment FOREIGN KEY (payment_id) REFERENCES payment (id),
    CONSTRAINT fk_refund_order   FOREIGN KEY (order_id)   REFERENCES orders (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- 배송 — 묶음당 1건. 주문 시 buyer_address 를 스냅샷으로 복사
-- ---------------------------------------------------------------------
CREATE TABLE shipping (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    order_group_id BIGINT       NOT NULL,
    recipient_name VARCHAR(50)  NOT NULL,
    phone          VARCHAR(20)  NOT NULL,
    postal_code    VARCHAR(10)      NULL,
    address1       VARCHAR(255) NOT NULL,
    address2       VARCHAR(255)     NULL,
    memo           VARCHAR(200)     NULL,
    carrier        VARCHAR(50)      NULL,
    tracking_no    VARCHAR(50)      NULL,
    shipped_at     DATETIME(6)      NULL,
    updated_at     DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
                   ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_shipping_group (order_group_id),
    CONSTRAINT fk_shipping_group FOREIGN KEY (order_group_id) REFERENCES order_group (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- ---------------------------------------------------------------------
-- Outbox
-- ---------------------------------------------------------------------
CREATE TABLE outbox (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    aggregate_type VARCHAR(30)  NOT NULL COMMENT 'ORDER_GROUP, ORDER, SALE_FORM, PAYMENT',
    aggregate_id   BIGINT       NOT NULL,
    event_type     VARCHAR(50)  NOT NULL,
    payload        JSON         NOT NULL,
    status         VARCHAR(20)  NOT NULL DEFAULT 'PENDING'
                   COMMENT 'PENDING, SENT, DEAD',
    retry_count    INT          NOT NULL DEFAULT 0,
    last_error     VARCHAR(500)     NULL,
    created_at     DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    sent_at        DATETIME(6)      NULL,
    PRIMARY KEY (id),
    KEY idx_outbox_pending (status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;


-- =====================================================================
-- 핵심 쿼리
-- =====================================================================

-- 1) 재고 확보 — 조건부 UPDATE. 영향 행 0이면 품절 또는 마감
-- UPDATE sale_form
--    SET held = held + :qty
--  WHERE id = :formId
--    AND status = 'SELLING'
--    AND stock_max - held - sold >= :qty
--    AND (closes_at IS NULL OR closes_at > :now);   -- :now 는 앱 시각 (D-095)

-- 2) 홀드 확정 / 해제
-- UPDATE sale_form SET held = held - :qty, sold = sold + :qty WHERE id = :formId;
-- UPDATE sale_form SET held = held - :qty                     WHERE id = :formId;

-- 3) 1인당 구매 상한 검사
-- SELECT COALESCE(SUM(o.qty), 0) FROM orders o
--   JOIN order_group g ON g.id = o.order_group_id
--  WHERE g.buyer_id = :buyerId AND o.sale_form_id = :formId
--    AND o.status NOT IN ('CANCELED','EXPIRED');

-- 4) 승인 대사 배치
-- SELECT * FROM payment
--  WHERE status = 'CAPTURE_PENDING'
--    AND updated_at < NOW(6) - INTERVAL 30 SECOND
--  ORDER BY created_at LIMIT 50 FOR UPDATE SKIP LOCKED;

-- 5) 홀드 만료 배치 — CAPTURE_PENDING 묶음은 제외
-- SELECT h.* FROM stock_hold h
--   JOIN orders o       ON o.id = h.order_id
--   JOIN order_group g  ON g.id = o.order_group_id
--   LEFT JOIN payment p ON p.order_group_id = g.id AND p.status = 'CAPTURE_PENDING'
--  WHERE h.status = 'HELD' AND h.expires_at < :now AND p.id IS NULL   -- :now 는 앱 시각 (D-095)
--  LIMIT 100 FOR UPDATE SKIP LOCKED;

-- 6) 2차금 청구 대상 — 묶음의 모든 주문이 ARRIVED
-- SELECT g.id FROM order_group g
--   JOIN orders o ON o.order_group_id = g.id
--  WHERE g.status = 'PAID'
--  GROUP BY g.id
-- HAVING SUM(o.status NOT IN ('ARRIVED','CANCELED')) = 0
--    AND SUM(o.status = 'ARRIVED') > 0;

-- 7) 발주서 — 폼별 · 옵션별 수량 집계
-- SELECT i.product_name, i.option_name, SUM(i.qty) AS total_qty
--   FROM order_item i JOIN orders o ON o.id = i.order_id
--  WHERE o.sale_form_id = :formId AND o.status NOT IN ('CANCELED','EXPIRED')
--  GROUP BY i.product_id, i.option_id;


-- =====================================================================
-- 확정된 정책
-- =====================================================================
-- (1) 배송비는 셀러 단위. 한 셀러의 여러 상품을 주문해도 1회만 부과
-- (2) 장바구니는 셀러당 1개. 다른 셀러 상품은 별도 장바구니
-- (3) 장바구니에 담긴 물건은 한 번에 배송된다
-- (4) 바로구매와 장바구니는 같은 order_group 구조 (orders 1건 vs N건)
-- (5) 옵션 가격은 절대값. deposit1 + deposit2 로 나뉜다
-- (6) 옵션별 재고는 관리하지 않는다. 재고는 sale_form 단위
-- (7) 장바구니는 재고를 잡지 않는다. 검증은 주문 생성 시점
-- (8) 배송지는 단일. buyer_address 를 주문 시 shipping 으로 스냅샷 복사
