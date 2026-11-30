package store.moeum.moeum.payment.domain;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface PaymentRepository extends JpaRepository<Payment, Long> {

	Optional<Payment> findByOrderGroupIdAndPhase(Long orderGroupId, PaymentPhase phase);

	/**
	 * confirm 이 승인을 부를지 정하는 잠금 조회 (D-075).
	 *
	 * 잠그지 않으면 거의 동시에 들어온 confirm 둘이 모두 CREATED 를 읽고 각자 CAPTURE_PENDING 으로
	 * 바꿨다고 믿어 승인을 두 번 부른다. 잠그면 뒤에 온 쪽은 앞쪽 커밋을 기다렸다가
	 * CAPTURE_PENDING 을 보고 승인을 부르지 않는다.
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select p from Payment p where p.orderGroup.id = :orderGroupId and p.phase = :phase")
	Optional<Payment> findByOrderGroupIdAndPhaseForUpdate(@Param("orderGroupId") Long orderGroupId,
	                                                      @Param("phase") PaymentPhase phase);

	Optional<Payment> findBySessionId(String sessionId);

	/**
	 * 셀러 주문 목록이 쓴다. 카드마다 "1차금 완료 · 2차금 미납" 을 찍어야 하는데
	 * 묶음당 최대 2행(차수)이라, 한 건씩 부르면 목록 크기의 두 배만큼 조회가 나간다.
	 */
	List<Payment> findByOrderGroupIdIn(List<Long> orderGroupIds);

	/**
	 * 구매자 구매 목록(B13)이 쓴다 — 묶음별로 <b>실제로 출금된 금액</b> 합계다.
	 *
	 * <b>{@code CAPTURED} 만 센다.</b> {@code CAPTURE_PENDING} 은 승인 결과를 모르는
	 * 상태이지 돈이 들어온 상태가 아니다 (D-006). 그걸 "낸 금액" 에 올리면 실제로는
	 * 실패한 결제를 구매자가 낸 것으로 보게 되고, 2차금 청구를 받고도 이미 낸 줄 안다.
	 * {@code PaymentSummary.isSettled} 와 같은 기준이다.
	 *
	 * 환불은 여기서 빼지 않는다 — 기준이 refund 행 합계라 부르는 쪽이 따로 뺀다.
	 * payment 에 누적 컬럼을 두는 길은 D-060 에서 닫았다.
	 */
	@Query("""
			select new store.moeum.moeum.payment.domain.GroupAmount(
			         p.orderGroup.id, coalesce(sum(p.amount), 0L))
			  from Payment p
			 where p.orderGroup.id in :orderGroupIds
			   and p.status = store.moeum.moeum.payment.domain.PaymentStatus.CAPTURED
			 group by p.orderGroup.id
			""")
	List<GroupAmount> sumCapturedByOrderGroupIdIn(@Param("orderGroupIds") List<Long> orderGroupIds);

	/**
	 * 진행 중인 결제 (D-042).
	 *
	 * <b>구매자가 orderToken 을 잃어버렸을 때 되찾는 유일한 경로다.</b> 토큰은 {@code /pay}
	 * 응답으로만 내려가므로, 새로고침하거나 브라우저를 닫으면 결제 중인 주문을 가리킬 방법이
	 * 사라진다 — 폴링도 confirm 도 못 한다.
	 *
	 * <b>끝난 묶음은 뺀다.</b> 만료 · 취소 · 실패한 건을 "진행 중" 으로 주면 이어서 결제하라는
	 * 화면이 뜨는데 그 세션은 이미 죽어 있다.
	 *
	 * 차수를 가리지 않는다 — 1차금이든 2차금이든 구매자 입장에서는 똑같이 "내다 만 결제" 다.
	 * 최근 것이 위에 온다.
	 */
	@Query("""
			select p from Payment p
			  join fetch p.orderGroup g
			 where g.buyer.kakaoId = :kakaoId
			   and p.status in (store.moeum.moeum.payment.domain.PaymentStatus.CREATED,
			                    store.moeum.moeum.payment.domain.PaymentStatus.CAPTURE_PENDING)
			   and g.status not in (store.moeum.moeum.order.domain.OrderGroupStatus.EXPIRED,
			                        store.moeum.moeum.order.domain.OrderGroupStatus.CANCELED,
			                        store.moeum.moeum.order.domain.OrderGroupStatus.FAILED)
			 order by p.updatedAt desc, p.id desc
			""")
	List<Payment> findInProgressByBuyer(@Param("kakaoId") String kakaoId);

	/**
	 * 셀러 결제 내역 (와이어프레임 G10 · D-059). 결제한 시각 기준 최신순이다.
	 *
	 * <b>줄 하나가 결제 한 건</b>이다 — 묶음 × 차수. 1차금과 2차금은 세션도 금액도
	 * 취소 경로도 달라서 묶음으로 접으면 화면의 '구분 · 1차금' 칸을 채울 수 없다.
	 *
	 * 네이티브로 쓴 이유는 <b>상태 판정을 목록·건수·칩 숫자 셋이 나눠 쓰기</b> 위해서다.
	 * 판정문은 {@link SellerPaymentSql#STATUS_CASE} 하나뿐이고 세 쿼리가 그것을 이어 붙인다.
	 *
	 * @param status {@code SellerPaymentStatus} 의 이름. null 이면 '전체' 다
	 */
	@Query(value = SellerPaymentSql.LIST, countQuery = SellerPaymentSql.LIST_COUNT,
			nativeQuery = true)
	Page<Payment> findSellerPayments(@Param("sellerId") Long sellerId,
	                                 @Param("status") String status,
	                                 @Param("saleFormId") Long saleFormId,
	                                 @Param("keyword") String keyword,
	                                 Pageable pageable);

	/**
	 * 결제번호로 한 건 찾기 (G10 상세 · S14 · D-059).
	 *
	 * <b>묶음과 셀러까지 같이 끌어온다.</b> 소유권 확인과 응답 조립에 어차피 필요한 값이라
	 * 지연 로딩으로 두면 조회가 세 번 나가고, 트랜잭션 밖에서 부르면 아예 터진다.
	 */
	@Query("""
			select p from Payment p
			  join fetch p.orderGroup g
			  join fetch g.seller
			 where g.orderNo = :orderNo
			   and p.phase = :phase
			""")
	Optional<Payment> findByOrderNoAndPhase(@Param("orderNo") String orderNo,
	                                        @Param("phase") PaymentPhase phase);

	/**
	 * 칩 숫자. {@code (상태, 건수)} 줄로 돌아온다 — {@code SellerPaymentCounts.of} 가 편다.
	 *
	 * <b>칩 조건만 빼고 목록과 같은 필터를 건다.</b> 갈라지면 칩에는 3건이라 적혀 있는데
	 * 눌러서 열면 2건인 화면이 나온다.
	 */
	@Query(value = SellerPaymentSql.TALLY, nativeQuery = true)
	List<Object[]> tallySellerPayments(@Param("sellerId") Long sellerId,
	                                   @Param("saleFormId") Long saleFormId,
	                                   @Param("keyword") String keyword);

	/**
	 * 확정 처리용 잠금 조회.
	 *
	 * 실시간 승인과 대사 배치가 같은 결제를 동시에 확정하려 할 수 있다.
	 * 잠그지 않으면 둘 다 "아직 CAPTURED 가 아니다" 를 읽고 각자 재고를 차감한다.
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select p from Payment p where p.id = :id")
	Optional<Payment> findByIdForUpdate(@Param("id") Long id);

	/** 결제의 구매자 id 만 읽는다. 엔티티를 올리지 않아 뒤따르는 잠금 조회가 옛 값을 보지 않는다 */
	@Query("select p.orderGroup.buyer.id from Payment p where p.id = :id")
	Optional<Long> findBuyerIdById(@Param("id") Long id);

	/**
	 * 대사 배치가 집어갈 미확정 건 (D-005).
	 *
	 * <b>이 배치가 가장 중요한 배치다.</b> 승인 마감이 커밋 다음 날 00:00 KST 라
	 * 그 전에 확정하지 못하면 복구할 수 없다.
	 *
	 * SKIP LOCKED 로 인스턴스 간 분산하고, 방금 만들어진 건은 제외한다 —
	 * 실시간 처리가 아직 진행 중일 수 있어 곧바로 끼어들면 승인을 두 번 부른다.
	 *
	 * <b>오래 안 본 순으로 집는다 (D-074).</b> {@code updated_at} 순이면 아직 모르는 건이
	 * 그대로 앞에 남아, 미확정 건이 {@code limit} 을 넘을 때 뒤쪽 건은 차례가 오지 않는다.
	 * MySQL 은 오름차순에서 NULL 을 먼저 놓으므로 한 번도 안 본 건이 맨 앞이다.
	 */
	@Query(value = """
			SELECT * FROM payment
			 WHERE status = 'CAPTURE_PENDING'
			   AND updated_at <= :threshold
			 ORDER BY reconcile_checked_at, updated_at, id
			 LIMIT :limit
			 FOR UPDATE SKIP LOCKED
			""", nativeQuery = true)
	List<Payment> findPendingForUpdate(@Param("threshold") LocalDateTime threshold,
	                                   @Param("limit") int limit);

	/**
	 * 대사 배치가 집어간 시각을 찍는다 (D-074).
	 *
	 * <b>{@code updated_at = updated_at} 을 빼면 안 된다.</b> 컬럼에 {@code ON UPDATE CURRENT_TIMESTAMP}
	 * 가 걸려 있어 다른 컬럼만 바꿔도 갱신된다. 그러면 멈춤 알림이 이 건을 방금 바뀐 건으로 보고
	 * 울리지 않는다 — {@code updated_at} 은 상태가 바뀐 시각으로만 남아야 한다.
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query(value = """
			UPDATE payment
			   SET reconcile_checked_at = :now,
			       updated_at = updated_at
			 WHERE id IN (:ids)
			""", nativeQuery = true)
	int markReconcileChecked(@Param("ids") List<Long> ids, @Param("now") LocalDateTime now);

	/**
	 * 홀드가 만료됐는데 결제창까지 간 1차금 (D-063).
	 *
	 * 만료 배치가 재고를 풀기 전에 point3 에 "구매자가 확정했는가" 를 물어볼 대상이다.
	 * 잠그지 않는다 — 이 목록을 들고 트랜잭션 밖에서 point3 를 부른다.
	 *
	 * <b>오래 안 물어본 순으로 집는다 (D-079).</b> id 순이면 결론이 안 나는 건이 계속 앞자리를 차지해
	 * {@code limit} 을 넘게 쌓였을 때 뒤쪽 건은 차례가 오지 않는다. NULL(한 번도 안 본 건)이 맨 앞이다.
	 * DISTINCT 라 정렬 컬럼을 SELECT 에도 둔다.
	 *
	 * {@code :now} 는 앱 시각(KST)이다 (D-095). 회수 쿼리와 같은 값을 받는다.
	 */
	@Query(value = """
			SELECT DISTINCT p.id AS paymentId, p.order_group_id AS orderGroupId, p.session_id AS sessionId,
			       p.hold_checked_at AS holdCheckedAt
			  FROM stock_hold h
			  JOIN orders o  ON o.id = h.order_id
			  JOIN payment p ON p.order_group_id = o.order_group_id
			 WHERE h.status = 'HELD'
			   AND h.expires_at < :now
			   AND p.phase = 'FIRST'
			   AND p.status = 'CREATED'
			   AND p.session_id IS NOT NULL
			 ORDER BY p.hold_checked_at, p.id
			 LIMIT :limit
			""", nativeQuery = true)
	List<ExpiredSession> findExpiredWithSession(@Param("now") LocalDateTime now, @Param("limit") int limit);

	/**
	 * 만료 배치가 물어본 시각을 찍고, 결론이 안 났으면 횟수를 올린다 (D-079).
	 *
	 * {@code updated_at = updated_at} 은 D-074 와 같은 이유다 — 이 행이 나중에 CAPTURE_PENDING 이 되면
	 * 멈춤 알림이 {@code updated_at} 으로 멈춘 시간을 잰다.
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query(value = """
			UPDATE payment
			   SET hold_checked_at = :now,
			       hold_check_misses = hold_check_misses + :miss,
			       updated_at = updated_at
			 WHERE id = :id
			""", nativeQuery = true)
	int markHoldChecked(@Param("id") Long id, @Param("now") LocalDateTime now, @Param("miss") int miss);

	@Query(value = "SELECT hold_check_misses FROM payment WHERE id = :id", nativeQuery = true)
	int findHoldCheckMisses(@Param("id") Long id);

	interface ExpiredSession {
		Long getPaymentId();
		Long getOrderGroupId();
		String getSessionId();
	}

	// ---------------------------------------------------------------- 선제 조회 (D-091)

	/**
	 * 세션을 붙였을 때 첫 선제 조회를 예약한다. 재결제로 세션이 바뀌면 횟수도 처음부터 센다.
	 *
	 * <b>{@code clearAutomatically} 를 켜지 않는다.</b> 세션을 붙이는 트랜잭션 한가운데서 부르므로,
	 * 영속성 컨텍스트를 비우면 뒤이어 바꾸는 묶음 상태가 저장되지 않는다.
	 */
	@Modifying(flushAutomatically = true)
	@Query(value = """
			UPDATE payment
			   SET session_check_due_at = :dueAt,
			       session_checks = 0
			 WHERE id = :id
			""", nativeQuery = true)
	int scheduleSessionCheck(@Param("id") Long id, @Param("dueAt") LocalDateTime dueAt);

	/**
	 * 물어볼 차례가 된 결제를 잠가 집는다 (D-091).
	 *
	 * <b>결제창을 연 상태로 멈춘 묶음만 본다.</b> 1차금은 {@code PAY_PENDING}, 2차금은 {@code SECOND_PENDING} 이다.
	 * 만료 배치가 걷은 묶음(EXPIRED)이나 취소된 묶음은 구매자가 확정했어도 승인하지 않으므로 물을 이유가 없다.
	 *
	 * {@code SKIP LOCKED} 로 인스턴스끼리 나눠 가진다. 실시간 confirm 이 잡고 있는 행도 건너뛴다 —
	 * 그쪽이 곧 {@code CAPTURE_PENDING} 으로 바꾼다. {@code OF p} 라 묶음 행은 잠그지 않는다.
	 */
	@Query(value = """
			SELECT p.id AS paymentId, p.session_id AS sessionId, p.session_checks AS checks
			  FROM payment p
			  JOIN order_group g ON g.id = p.order_group_id
			 WHERE p.status = 'CREATED'
			   AND p.session_check_due_at <= :now
			   AND p.session_id IS NOT NULL
			   AND ((p.phase = 'FIRST' AND g.status = 'PAY_PENDING')
			     OR (p.phase = 'SECOND' AND g.status = 'SECOND_PENDING'))
			 ORDER BY p.session_check_due_at, p.id
			 LIMIT :limit
			 FOR UPDATE OF p SKIP LOCKED
			""", nativeQuery = true)
	List<SessionCheck> findSessionChecksDueForUpdate(@Param("now") LocalDateTime now, @Param("limit") int limit);

	/**
	 * 물어본 횟수를 올리고 다음 차례를 잡는다. {@code dueAt} 이 null 이면 더 묻지 않는다.
	 *
	 * {@code updated_at = updated_at} 은 D-074 와 같은 이유다 — 이 행이 나중에 CAPTURE_PENDING 이 되면
	 * 멈춤 알림이 {@code updated_at} 으로 멈춘 시간을 잰다.
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query(value = """
			UPDATE payment
			   SET session_checks = session_checks + 1,
			       session_check_due_at = :dueAt,
			       updated_at = updated_at
			 WHERE id = :id
			""", nativeQuery = true)
	int markSessionChecked(@Param("id") Long id, @Param("dueAt") LocalDateTime dueAt);

	/** 결론이 난 건은 더 묻지 않는다 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query(value = """
			UPDATE payment
			   SET session_check_due_at = NULL,
			       updated_at = updated_at
			 WHERE id = :id
			""", nativeQuery = true)
	int closeSessionCheck(@Param("id") Long id);

	interface SessionCheck {
		Long getPaymentId();
		String getSessionId();
		int getChecks();
	}
}
