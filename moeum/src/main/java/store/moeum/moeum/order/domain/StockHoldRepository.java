package store.moeum.moeum.order.domain;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface StockHoldRepository extends JpaRepository<StockHold, Long> {

	/**
	 * <b>판매 폼 id 순이다</b> (D-086). 호출자가 이 순서대로 재고 행(판매 폼 → 옵션)을 고친다.
	 * 주문 생성이 판매 폼을 id 오름차순으로 잠그므로, 홀드 id 순으로 고치면 두 홀드의 순서가 엇갈릴 때 교착이 난다.
	 */
	@Query("select h from StockHold h where h.order.id in :orderIds order by h.saleForm.id, h.id")
	List<StockHold> findByOrderIdIn(@Param("orderIds") List<Long> orderIds);

	/**
	 * 만료 배치와 겨루는 자리에서 쓴다 (D-063). 배치는 SKIP LOCKED 라 이쪽이 먼저 잡으면 건너뛰고,
	 * 배치가 먼저 잡았으면 기다렸다가 RELEASED 를 본다.
	 * 순서는 {@link #findByOrderIdIn} 과 같은 판매 폼 id 순이다 (D-086).
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select h from StockHold h where h.order.id in :orderIds order by h.saleForm.id, h.id")
	List<StockHold> findByOrderIdInForUpdate(@Param("orderIds") List<Long> orderIds);

	/**
	 * 이탈 해제용 (D-088). 묶음을 잠근 뒤에 부른다.
	 *
	 * <b>남이 쥔 홀드는 기다리지 않고 건너뛴다.</b> 예전 만료 배치는 홀드를 먼저 잡고 커밋하면서 묶음 행을
	 * 고치러 와서, 여기서 기다리면 서로 상대를 기다렸다. 지금은 배치도 묶음부터 잡아(D-096) 그런 상대가 없지만,
	 * 홀드를 묶음 없이 잡는 경로가 다시 생겨도 교착이 나지 않도록 남겨 둔다.
	 * 순서는 {@link #findByOrderIdIn} 과 같은 판매 폼 id 순이다 (D-086).
	 */
	@Query(value = """
			SELECT * FROM stock_hold
			 WHERE order_id IN (:orderIds)
			 ORDER BY sale_form_id, id
			 FOR UPDATE SKIP LOCKED
			""", nativeQuery = true)
	List<StockHold> findByOrderIdInForUpdateSkipLocked(@Param("orderIds") List<Long> orderIds);

	/**
	 * 만료 홀드를 가진 묶음 — 만료 배치의 후보 (D-096). 오래된 홀드를 가진 묶음부터다.
	 *
	 * <b>잠그지 않는다.</b> 잠금은 배치가 묶음마다 트랜잭션을 열어 묶음 → 홀드 순으로 잡고,
	 * 잡은 다음 상태를 다시 본다. 여기서 홀드를 잠그면 회차 전체가 한 트랜잭션이 되어 재고 행 잠금을 오래 쥔다.
	 *
	 * CAPTURE_PENDING 인 묶음은 후보에서 뺀다. 풀 수 없는 건이 앞자리를 차지하지 않게 하려는 것이고,
	 * 풀지 않는다는 판단 자체는 배치가 묶음을 잠근 뒤에 다시 한다.
	 *
	 * {@code :now} 는 앱 시각(KST)이다 (D-095). expires_at 을 쓴 주문 생성 · 결제 검증과 같은 시계다.
	 */
	@Query(value = """
			SELECT o.order_group_id FROM stock_hold h
			  JOIN orders o ON o.id = h.order_id
			  LEFT JOIN payment p ON p.order_group_id = o.order_group_id AND p.status = 'CAPTURE_PENDING'
			 WHERE h.status = 'HELD'
			   AND h.expires_at < :now
			   AND p.id IS NULL
			 GROUP BY o.order_group_id
			 ORDER BY MIN(h.id)
			 LIMIT :limit
			""", nativeQuery = true)
	List<Long> findExpiredGroupIds(@Param("now") LocalDateTime now, @Param("limit") int limit);

	/**
	 * 만료 배치가 묶음을 잠근 뒤 그 묶음의 만료 홀드를 잠근다 (D-096).
	 *
	 * 만료 여부를 여기서 다시 본다. 후보를 읽은 뒤 교체로 홀드가 새로 잡혔으면 풀면 안 된다.
	 * 순서는 {@link #findByOrderIdIn} 과 같은 판매 폼 id 순이다 (D-086).
	 */
	@Query(value = """
			SELECT * FROM stock_hold
			 WHERE order_id IN (:orderIds)
			   AND status = 'HELD'
			   AND expires_at < :now
			 ORDER BY sale_form_id, id
			 FOR UPDATE
			""", nativeQuery = true)
	List<StockHold> findExpiredByOrderIdInForUpdate(@Param("orderIds") List<Long> orderIds,
			@Param("now") LocalDateTime now);

	long countByStatus(HoldStatus status);

	List<StockHold> findByStatusAndExpiresAtBefore(HoldStatus status, LocalDateTime time);
}
