package store.moeum.moeum.order;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import store.moeum.moeum.global.auth.SessionUser;
import store.moeum.moeum.global.jpa.JpaAuditingConfig;
import store.moeum.moeum.order.dto.OrderCreateRequest;
import store.moeum.moeum.order.exception.OutOfStockException;
import store.moeum.moeum.saleform.SaleFormCloseBatch;
import store.moeum.moeum.support.IntegrationTest;
import store.moeum.moeum.support.OrderFixture;

import java.time.LocalDateTime;
import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 앱 JVM 이 UTC 이고 MySQL 이 KST 인 상황 (D-095).
 *
 * Hibernate 는 {@code hibernate.jdbc.time_zone: Asia/Seoul} 때문에 LocalDateTime 을 저장할 때
 * <b>JVM 기본 타임존 → KST</b> 로 바꾼다. JVM 이 UTC 면 저장값이 9시간 늦어진다 (D-028).
 * 그 값을 DB 의 NOW(6) 와 비교하면 만료 · 마감이 9시간 늦게 판정된다.
 * 비교 시각을 앱에서 재서 파라미터로 넘기면 저장할 때와 같은 변환을 타서 어긋나지 않는다.
 *
 * 시각은 운영 코드처럼 Hibernate 경로로 쓴다. JdbcTemplate 으로 쓰면 변환을 타지 않아 이 상황이 재현되지 않는다.
 */
class ClockMismatchTest extends IntegrationTest {

	@Autowired
	private OrderService orderService;

	@Autowired
	private HoldExpiryBatch holdExpiryBatch;

	@Autowired
	private SaleFormCloseBatch saleFormCloseBatch;

	@Autowired
	private EntityManager entityManager;

	@Autowired
	private TransactionTemplate transactionTemplate;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private OrderFixture fixture;

	private TimeZone original;

	@BeforeEach
	void setUp() {
		fixture.clean();
		original = TimeZone.getDefault();
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
	}

	@AfterEach
	void restore() {
		TimeZone.setDefault(original);
	}

	@Test
	@DisplayName("JVM이_UTC여도_앱_시계로_만료된_홀드를_배치가_바로_회수한다")
	void 만료된_홀드를_바로_회수한다() {
		OrderFixture.Setup setup = fixture.saleForm(10, null);
		orderService.place(buyer("kakao-utc-hold"), order(setup.optionId(), 3));

		updateViaHibernate("update StockHold h set h.expiresAt = :t", minuteAgo());

		// DB 의 NOW(6) 로 비교하면 저장값이 9시간 늦어 아직 안 만료된 것으로 본다
		assertThat(holdExpiryBatch.expireOnce()).isEqualTo(1);
		assertThat(heldOf(setup)).isZero();
	}

	@Test
	@DisplayName("JVM이_UTC여도_아직_만료_전인_홀드는_풀지_않는다")
	void 만료_전_홀드는_두고_간다() {
		OrderFixture.Setup setup = fixture.saleForm(10, null);
		orderService.place(buyer("kakao-utc-alive"), order(setup.optionId(), 2));

		// 반대 방향도 본다 — 파라미터가 저장값과 다른 변환을 타면 15분 남은 홀드를 일찍 푼다
		assertThat(holdExpiryBatch.expireOnce()).isZero();
		assertThat(heldOf(setup)).isEqualTo(2);
	}

	@Test
	@DisplayName("JVM이_UTC여도_마감_시각이_지난_폼에는_재고를_잡지_않는다")
	void 마감된_폼에는_주문이_안_들어간다() {
		OrderFixture.Setup setup = fixture.saleForm(10, null);
		updateViaHibernate("update SaleForm f set f.closesAt = :t", minuteAgo());

		// DB 의 NOW(6) 로 비교하면 마감 뒤 9시간 동안 주문이 들어간다
		assertThatThrownBy(() -> orderService.place(buyer("kakao-utc-late"), order(setup.optionId(), 1)))
				.isInstanceOf(OutOfStockException.class);
		assertThat(heldOf(setup)).isZero();

		assertThat(saleFormCloseBatch.closeOnce()).isEqualTo(1);
	}

	private LocalDateTime minuteAgo() {
		return LocalDateTime.now(JpaAuditingConfig.KST).minusMinutes(1);
	}

	private void updateViaHibernate(String jpql, LocalDateTime value) {
		transactionTemplate.executeWithoutResult(status ->
				entityManager.createQuery(jpql).setParameter("t", value).executeUpdate());
	}

	private int heldOf(OrderFixture.Setup setup) {
		Integer value = jdbcTemplate.queryForObject(
				"SELECT held FROM sale_form WHERE id = ?", Integer.class, setup.saleFormId());
		return value == null ? 0 : value;
	}

	private SessionUser buyer(String kakaoId) {
		return new SessionUser(kakaoId, "구매자");
	}

	private OrderCreateRequest order(Long optionId, int qty) {
		return new OrderCreateRequest(List.of(new OrderCreateRequest.Item(optionId, qty)));
	}
}
