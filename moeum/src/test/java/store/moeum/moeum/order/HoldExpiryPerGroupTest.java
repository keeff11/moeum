package store.moeum.moeum.order;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import store.moeum.moeum.global.auth.SessionUser;
import store.moeum.moeum.order.dto.OrderCreateRequest;
import store.moeum.moeum.order.dto.OrderGroupResponse;
import store.moeum.moeum.support.IntegrationTest;
import store.moeum.moeum.support.OrderFixture;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 만료 배치는 묶음 하나를 트랜잭션 하나로 푼다 (D-096).
 *
 * 회차 전체를 한 트랜잭션으로 묶으면 앞에서 고친 인기 상품의 재고 행 잠금을 마지막 묶음까지 쥐고,
 * 그동안 그 상품 주문이 전부 기다린다. 로컬 측정으로 홀드 100개면 쿼리가 1,000번 오가 왕복 0.7ms 에서 1초를 넘겼다.
 */
class HoldExpiryPerGroupTest extends IntegrationTest {

	@Autowired
	private OrderService orderService;

	@Autowired
	private HoldExpiryBatch batch;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private OrderFixture fixture;

	private OrderFixture.Setup formA;
	private OrderFixture.Setup formB;
	private OrderGroupResponse first;
	private OrderGroupResponse second;

	@BeforeEach
	void setUp() {
		fixture.clean();
		formA = fixture.saleForm(10, null);
		formB = fixture.saleForm(10, null);
		// 먼저 만료된 묶음이 A, 다음이 B 다. 배치는 오래된 홀드를 가진 묶음부터 본다
		first = orderService.place(buyer("kakao-first"), order(formA.optionId(), 2));
		second = orderService.place(buyer("kakao-second"), order(formB.optionId(), 3));
		jdbcTemplate.update("UPDATE stock_hold SET expires_at = NOW(6) - INTERVAL 1 MINUTE");
	}

	@Test
	@DisplayName("앞_묶음을_커밋해_재고_행_잠금을_내려놓은_뒤_다음_묶음으로_간다")
	void 묶음마다_커밋() throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(2);
		CountDownLatch releaseB = new CountDownLatch(1);
		try {
			// 다음 묶음의 재고 행(B)을 쥐고 있는다. 배치는 A 묶음을 푼 뒤 여기서 막힌다
			CountDownLatch lockedB = new CountDownLatch(1);
			pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
				jdbcTemplate.queryForList("SELECT id FROM sale_form WHERE id = ? FOR UPDATE", formB.saleFormId());
				lockedB.countDown();
				await(releaseB);
			}));
			assertThat(lockedB.await(5, TimeUnit.SECONDS)).isTrue();

			Future<Integer> expiring = pool.submit(batch::expireOnce);

			// 한 트랜잭션이었다면 B 를 기다리는 동안 A 묶음은 커밋되지 않는다
			awaitHoldStatus(first, "RELEASED");
			// A 재고 행 잠금도 이미 내려놓았다 — A 상품 주문은 기다리지 않는다
			assertThatCode(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status ->
					jdbcTemplate.queryForList("SELECT id FROM sale_form WHERE id = ? FOR UPDATE NOWAIT",
							formA.saleFormId())))
					.doesNotThrowAnyException();
			assertThat(expiring.isDone()).isFalse();

			releaseB.countDown();
			assertThat(expiring.get(10, TimeUnit.SECONDS)).isEqualTo(2);
		} finally {
			releaseB.countDown();
			pool.shutdownNow();
		}

		assertThat(held(formA)).isZero();
		assertThat(held(formB)).isZero();
		assertThat(groupStatus(first)).isEqualTo("EXPIRED");
		assertThat(groupStatus(second)).isEqualTo("EXPIRED");
	}

	@Test
	@DisplayName("남이_쥔_묶음은_기다리지_않고_다음_회차로_미룬다")
	void 남이_쥔_묶음() throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(2);
		CountDownLatch releaseGroup = new CountDownLatch(1);
		try {
			// 결제 확정처럼 앞 묶음을 쥐고 있는다
			CountDownLatch locked = new CountDownLatch(1);
			pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
				jdbcTemplate.queryForList("SELECT id FROM order_group WHERE session_token = ? FOR UPDATE",
						first.sessionToken());
				locked.countDown();
				await(releaseGroup);
			}));
			assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

			// 쥔 묶음을 기다리지 않으므로 바로 끝난다. 뒤 묶음은 풀린다
			assertThat(pool.submit(batch::expireOnce).get(5, TimeUnit.SECONDS)).isEqualTo(1);
			assertThat(holdStatus(first)).containsExactly("HELD");
			assertThat(holdStatus(second)).containsExactly("RELEASED");
			assertThat(held(formA)).isEqualTo(2);
			assertThat(held(formB)).isZero();
		} finally {
			releaseGroup.countDown();
			pool.shutdownNow();
		}

		// 놓아주면 다음 회차에 풀린다
		assertThat(batch.expireOnce()).isEqualTo(1);
		assertThat(holdStatus(first)).containsExactly("RELEASED");
		assertThat(held(formA)).isZero();
	}

	private void awaitHoldStatus(OrderGroupResponse group, String expected) throws InterruptedException {
		for (int i = 0; i < 100; i++) {
			if (holdStatus(group).equals(List.of(expected))) {
				return;
			}
			Thread.sleep(50);
		}
		throw new AssertionError("홀드가 " + expected + " 로 커밋되지 않았다: " + holdStatus(group));
	}

	private List<String> holdStatus(OrderGroupResponse group) {
		return jdbcTemplate.queryForList("""
				SELECT h.status FROM stock_hold h
				  JOIN orders o ON o.id = h.order_id
				  JOIN order_group g ON g.id = o.order_group_id
				 WHERE g.session_token = ?
				""", String.class, group.sessionToken());
	}

	private String groupStatus(OrderGroupResponse group) {
		return jdbcTemplate.queryForObject("SELECT status FROM order_group WHERE session_token = ?",
				String.class, group.sessionToken());
	}

	private int held(OrderFixture.Setup form) {
		return jdbcTemplate.queryForObject("SELECT held FROM sale_form WHERE id = ?", Integer.class,
				form.saleFormId());
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(20, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private SessionUser buyer(String kakaoId) {
		return new SessionUser(kakaoId, "구매자");
	}

	private OrderCreateRequest order(Long optionId, int qty) {
		return new OrderCreateRequest(List.of(new OrderCreateRequest.Item(optionId, qty)));
	}
}
