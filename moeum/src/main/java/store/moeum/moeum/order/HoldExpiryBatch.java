package store.moeum.moeum.order;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import store.moeum.moeum.global.jpa.JpaAuditingConfig;
import store.moeum.moeum.order.domain.Order;
import store.moeum.moeum.order.domain.OrderGroup;
import store.moeum.moeum.order.domain.OrderGroupRepository;
import store.moeum.moeum.order.domain.StockHold;
import store.moeum.moeum.order.domain.StockHoldRepository;
import store.moeum.moeum.payment.PaymentPendingAlerter;
import store.moeum.moeum.payment.PaymentWriter;
import store.moeum.moeum.payment.domain.Payment;
import store.moeum.moeum.payment.domain.PaymentPhase;
import store.moeum.moeum.payment.domain.PaymentRepository;
import store.moeum.moeum.payment.domain.PaymentStatus;
import store.moeum.moeum.payment.exception.Point3FailedException;
import store.moeum.moeum.payment.exception.Point3UncertainException;
import store.moeum.moeum.payment.infra.Point3Client;
import store.moeum.moeum.payment.infra.Point3SessionStatus;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 만료된 홀드를 회수한다. 1분마다 돈다.
 *
 * <b>이게 최종 안전망이다.</b> 프론트의 /release 는 브라우저 강제 종료·앱 전환이면 오지 않는다.
 * 이 배치가 없으면 이탈자들이 물고 있는 재고가 영원히 안 풀린다.
 *
 * 세 가지를 지킨다.
 *  - <b>묶음 하나가 트랜잭션 하나다 (D-096).</b> 회차 전체를 한 트랜잭션으로 묶으면 인기 상품의 재고 행 잠금을
 *    마지막 묶음을 풀 때까지 쥔다. 홀드 100개를 풀면 쿼리가 1,000번 오가고, 그동안 그 상품 주문이 전부 기다린다
 *  - 묶음은 FOR UPDATE SKIP LOCKED 로 잡는다. 다른 인스턴스 · 결제 확정 · 이탈 해제가 쥔 묶음은 기다리지 않고 다음 회차로 미룬다
 *  - 멱등 가드. 같은 홀드를 두 번 처리해도 재고가 두 번 돌아가지 않는다
 *
 * <b>결제창까지 간 묶음은 풀기 전에 point3 에 묻는다 (D-063).</b>
 * 구매자가 제때 확정했는데 결과값이 우리에게 안 닿았다면 그건 우리 쪽 문제다.
 * 그런 건은 풀지 않고 CAPTURE_PENDING 으로 넘겨 승인 대사 배치에 맡긴다.
 *
 * <pre>
 *   committed · processing · captured → 풀지 않는다. CAPTURE_PENDING 으로 넘긴다
 *   created · identified · initiated  → 구매자가 늦은 것이다. 푼다
 *   failed · expired · 404 · 토큰 없음 → 푼다
 *   타임아웃 · 5xx · 401/403 · unknown  → 모른다. 이번 회차엔 풀지 않는다
 * </pre>
 *
 * <b>오래 안 물어본 순으로 돌아가며 묻는다 (D-079).</b> 결론이 안 나는 건이 앞자리를 계속 차지하지 않게
 * 물어본 시각을 찍어 줄 뒤로 보낸다. 결론이 안 난 횟수가 기준을 넘으면 Slack 으로 알린다.
 *
 * <b>만료 판정은 앱 시각으로 한다 (D-095).</b> expires_at 을 쓴 주문 생성과 결제 검증이 앱 시계를 쓴다.
 * DB 의 NOW(6) 와 섞으면 JVM · DB 타임존 설정이 하나만 어긋나도 9시간씩 일찍 또는 늦게 푼다.
 *
 * point3 조회는 트랜잭션 밖에서 한다 (CLAUDE.md 규칙 1). 그래서 이 클래스에는 {@code @Transactional}
 * 이 없고, 회수만 묶음마다 {@link TransactionTemplate} 으로 짧게 묶는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HoldExpiryBatch {

	/** 한 회차에 푸는 묶음 수. 잠금은 묶음마다 커밋해 내려놓으므로 이 값이 잠금 시간을 늘리지 않는다 */
	private static final int BATCH_SIZE = 100;

	/** 한 회차에 point3 에 묻는 건수. 넘치는 건은 다음 회차로 미룬다 — 묻지 않고 풀지 않는다 */
	private static final int CHECK_SIZE = 50;

	private final StockHoldRepository stockHoldRepository;
	private final OrderGroupRepository orderGroupRepository;
	private final StockLedger stockLedger;
	private final PaymentRepository paymentRepository;
	private final PaymentWriter paymentWriter;
	private final Point3Client point3Client;
	private final PaymentPendingAlerter alerter;
	private final TransactionTemplate transactionTemplate;

	/**
	 * 끄면 이전 동작으로 돌아간다 — 만료되면 point3 에 묻지 않고 푼다.
	 * 문제가 생기면 {@code HOLD_EXPIRY_POINT3_CHECK=false} 로 재시작해 되돌린다.
	 */
	@Value("${moeum.batch.hold-expiry-point3-check:true}")
	private boolean point3Check;

	/**
	 * 결론이 안 난 조회가 이만큼 쌓이면 Slack 으로 알린다 (D-079). 세션마다 한 번이다.
	 * 1분마다 돌지만 오래 안 본 순으로 돌아가며 묻기 때문에, 밀린 건이 많으면 횟수가 더 천천히 쌓인다.
	 */
	@Value("${moeum.alert.hold-check.miss-threshold:5}")
	private int missAlertThreshold;

	@Scheduled(fixedDelayString = "${moeum.batch.hold-expiry-delay:60000}")
	public void run() {
		int released = expireOnce();
		if (released > 0) {
			log.info("만료 홀드 회수: {}건", released);
		}
	}

	/**
	 * 한 번의 회수. 테스트가 직접 부를 수 있게 열어 둔다.
	 *
	 * CAPTURE_PENDING 인 묶음은 풀지 않는다 —
	 * 승인 결과를 모르는 상태에서 재고를 남에게 넘기면 초과 판매가 된다.
	 *
	 * 조회와 회수가 같은 기준 시각을 쓴다. 조회 뒤에 만료된 홀드는 이번 회차 회수 대상에도 들지 않는다.
	 *
	 * @return 푼 홀드 수
	 */
	public int expireOnce() {
		LocalDateTime now = LocalDateTime.now(JpaAuditingConfig.KST);
		Set<Long> cleared = point3Check ? checkPayers(now) : Set.of();

		int released = 0;
		// 후보는 잠그지 않고 읽는다. 잠금은 묶음마다 아래 트랜잭션이 잡고, 잡은 뒤에 상태를 다시 본다
		for (Long groupId : stockHoldRepository.findExpiredGroupIds(now, BATCH_SIZE)) {
			try {
				Integer count = transactionTemplate.execute(status -> releaseGroup(groupId, now, cleared));
				released += count == null ? 0 : count;
			} catch (RuntimeException e) {
				// 한 묶음이 터져도 나머지는 계속 푼다. 이 묶음은 롤백돼 다음 회차에 다시 후보가 된다
				log.error("만료 홀드 회수 실패: orderGroupId={} — 다음 회차에 다시 본다", groupId, e);
			}
		}
		return released;
	}

	/**
	 * 결제창까지 간 만료 묶음을 point3 에 묻는다. 트랜잭션 밖이다.
	 *
	 * @return 물어본 결과 풀어도 되는 묶음 id
	 */
	private Set<Long> checkPayers(LocalDateTime now) {
		Set<Long> cleared = new HashSet<>();
		for (PaymentRepository.ExpiredSession row : paymentRepository.findExpiredWithSession(now, CHECK_SIZE)) {
			Check check;
			boolean stop = false;
			try {
				check = check(row);
			} catch (Point3UncertainException e) {
				// point3 가 응답하지 않는다. 남은 건도 타임아웃만 기다릴 것이라 이번 회차는 그만 묻는다 —
				// 묻지 못한 건은 풀리지 않고, 결제창과 무관한 홀드의 회수는 늦어지지 않는다
				log.warn("만료 전 point3 조회 실패: paymentId={} — 이번 회차 조회를 멈춘다", row.getPaymentId());
				check = Check.miss("응답 없음 (타임아웃 · 5xx)");
				stop = true;
			} catch (RuntimeException e) {
				// 한 건이 터져도 나머지는 계속 본다. 이 묶음은 이번 회차에 풀지 않는다
				log.error("만료 전 구매자 확정 확인 실패: paymentId={} — 이번 회차엔 풀지 않는다",
						row.getPaymentId(), e);
				check = Check.miss("처리 중 예외 (" + e.getClass().getSimpleName() + ")");
			}

			if (check.verdict() == Verdict.RELEASE) {
				cleared.add(row.getOrderGroupId());
			}
			record(row, check);
			if (stop) {
				break;
			}
		}
		return cleared;
	}

	private Check check(PaymentRepository.ExpiredSession row) {
		Point3SessionStatus status;
		try {
			status = point3Client.getSession(row.getSessionId()).status();
		} catch (Point3FailedException e) {
			// 404 는 세션이 없다는 뜻, 0 은 토큰이 없다는 뜻이다. 어느 쪽도 결제가 일어났을 수 없다.
			// 401·403 은 우리 설정 문제라 결제 여부를 모른다
			if (e.status() == 404 || e.status() == 0) {
				return Check.RELEASE;
			}
			log.error("만료 전 point3 조회 거부: paymentId={}, status={} — 풀지 않는다",
					row.getPaymentId(), e.status());
			return Check.miss("조회 거부 (" + e.status() + ")");
		}

		if (status.isPayerCommitted()) {
			if (paymentWriter.rescuePayerCommitted(row.getPaymentId(), row.getSessionId())) {
				log.warn("구매자 확정 확인 — 재고를 풀지 않고 승인 대사로 넘긴다: paymentId={}, status={}",
						row.getPaymentId(), status);
			}
			return Check.HANDED_OVER;
		}
		if (status == Point3SessionStatus.UNKNOWN) {
			log.warn("만료 전 point3 조회 결과가 명세에 없는 상태다: paymentId={} — 풀지 않는다", row.getPaymentId());
			return Check.miss("명세에 없는 상태 (unknown)");
		}
		// created · identified · initiated → 구매자가 제때 마치지 않았다. failed · expired → 확정 실패
		return Check.RELEASE;
	}

	/**
	 * 물어본 시각을 찍어 줄 뒤로 보내고, 결론이 안 난 횟수가 기준에 닿으면 알린다 (D-079).
	 *
	 * 기록이 실패해도 이번 회차 판단은 그대로 간다 — 줄 순서와 알림이 한 회차 늦어질 뿐이다.
	 */
	private void record(PaymentRepository.ExpiredSession row, Check check) {
		try {
			int misses = paymentWriter.recordHoldCheck(row.getPaymentId(), check.missed());
			if (check.missed() && misses >= missAlertThreshold) {
				alerter.holdCheckStuck(row.getPaymentId(), row.getSessionId(), misses, check.reason());
			}
		} catch (RuntimeException e) {
			log.error("만료 전 조회 기록 실패: paymentId={}", row.getPaymentId(), e);
		}
	}

	private enum Verdict {
		/** 결제가 일어나지 않았다. 푼다 */
		RELEASE,
		/** 구매자가 확정했다. 승인 대사로 넘겼다 */
		HANDED_OVER,
		/** 모른다. 이번 회차엔 풀지 않는다 */
		MISS
	}

	private record Check(Verdict verdict, String reason) {

		static final Check RELEASE = new Check(Verdict.RELEASE, null);
		static final Check HANDED_OVER = new Check(Verdict.HANDED_OVER, null);

		static Check miss(String reason) {
			return new Check(Verdict.MISS, reason);
		}

		boolean missed() {
			return verdict == Verdict.MISS;
		}
	}

	/**
	 * 묶음 하나를 푼다. 트랜잭션 안이다 (D-096).
	 *
	 * 묶음 → 홀드 → 판매 폼 순서로 잠근다. 결제 확정 · 이탈 해제 · 교체와 같은 순서다 (D-088).
	 * 홀드는 판매 폼 id 순으로 고친다 — 한 묶음이 여러 폼을 가질 때 주문 생성과 엇갈리지 않는다 (D-086).
	 *
	 * @return 푼 홀드 수
	 */
	private int releaseGroup(Long groupId, LocalDateTime now, Set<Long> cleared) {
		// 남이 쥔 묶음은 기다리지 않는다. 결제를 확정하거나 이탈로 풀고 있다 — 끝나면 다음 회차에 다시 본다
		OrderGroup group = orderGroupRepository.findByIdForUpdateSkipLocked(groupId).orElse(null);
		if (group == null) {
			return 0;
		}
		List<Payment> payments = paymentRepository.findByOrderGroupIdIn(List.of(groupId));
		if (mustKeep(groupId, payments, cleared)) {
			return 0;
		}
		List<Long> orderIds = group.getOrders().stream().map(Order::getId).toList();
		if (orderIds.isEmpty()) {
			return 0;
		}

		int released = 0;
		// 후보를 읽은 뒤 교체로 홀드가 새로 잡혔을 수 있다. 잠근 다음 만료 여부를 다시 본다
		for (StockHold hold : stockHoldRepository.findExpiredByOrderIdInForUpdate(orderIds, now)) {
			if (!hold.release()) {
				continue;
			}
			int affected = stockLedger.release(hold);
			if (affected == 0) {
				// held 가 이미 그만큼 없다. 데이터가 어긋난 상태라 조용히 넘기지 않는다
				log.warn("홀드 회수 시 재고 반환 실패: holdId={}, saleFormId={}, qty={}",
						hold.getId(), hold.getSaleForm().getId(), hold.getQty());
				continue;
			}
			released++;
		}
		if (released > 0) {
			group.expire();
			// 결제창을 열고 마치지 않은 1차금도 같이 끝낸다 (D-097). 남겨 두면 CREATED 로 영영 남아
			// 진행 중 결제 조회 · 만료 전 point3 조회가 묶음 상태까지 봐야 이 건을 거를 수 있다
			payments.forEach(paymentWriter::expireAbandoned);
		}
		return released;
	}

	/**
	 * 풀면 안 되는 묶음인가. 묶음을 잠근 뒤에 본다 — 결제 확정도 묶음부터 잠그므로 여기서 본 상태가 커밋까지 유지된다.
	 *
	 *  - CAPTURE_PENDING : 승인 결과를 모른다. 재고를 남에게 넘기면 초과 판매가 된다
	 *  - 세션이 붙은 CREATED 1차금 : 결제창까지 갔는데 이번 회차에 point3 로 확인하지 못했다 (D-063)
	 */
	private boolean mustKeep(Long groupId, List<Payment> payments, Set<Long> cleared) {
		for (Payment payment : payments) {
			if (payment.getStatus() == PaymentStatus.CAPTURE_PENDING) {
				return true;
			}
			boolean awaitingPayer = payment.getPhase() == PaymentPhase.FIRST
					&& payment.getStatus() == PaymentStatus.CREATED
					&& payment.getSessionId() != null;
			if (point3Check && awaitingPayer && !cleared.contains(groupId)) {
				return true;
			}
		}
		return false;
	}
}
