package store.moeum.moeum.payment;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import store.moeum.moeum.global.error.BusinessException;
import store.moeum.moeum.global.error.ErrorCode;
import store.moeum.moeum.buyer.domain.Buyer;
import store.moeum.moeum.buyer.domain.BuyerAddress;
import store.moeum.moeum.buyer.domain.BuyerRepository;
import store.moeum.moeum.cart.CartCleaner;
import store.moeum.moeum.buyer.domain.BuyerAddressRepository;
import store.moeum.moeum.buyer.domain.BuyerRefundAccountRepository;
import store.moeum.moeum.global.jpa.JpaAuditingConfig;
import store.moeum.moeum.order.domain.Order;
import store.moeum.moeum.order.domain.OrderGroup;
import store.moeum.moeum.order.domain.Shipping;
import store.moeum.moeum.order.domain.ShippingRepository;
import store.moeum.moeum.outbox.OutboxRecorder;
import store.moeum.moeum.outbox.domain.OutboxAggregate;
import store.moeum.moeum.outbox.domain.OutboxEventType;
import store.moeum.moeum.order.domain.OrderGroupRepository;
import store.moeum.moeum.order.domain.OrderGroupStatus;
import store.moeum.moeum.order.domain.StockHold;
import store.moeum.moeum.order.domain.StockHoldRepository;
import store.moeum.moeum.payment.domain.Payment;
import store.moeum.moeum.payment.domain.PaymentActor;
import store.moeum.moeum.payment.domain.PaymentEvent;
import store.moeum.moeum.payment.domain.PaymentEventRepository;
import store.moeum.moeum.payment.domain.PaymentPhase;
import store.moeum.moeum.payment.domain.PaymentRepository;
import store.moeum.moeum.payment.domain.PaymentStatus;
import store.moeum.moeum.payment.domain.SessionCheckSchedule;
import store.moeum.moeum.payment.dto.InProgressOrderResponse;
import store.moeum.moeum.payment.dto.PaymentResultResponse;
import store.moeum.moeum.payment.infra.Point3Session;
import store.moeum.moeum.payment.refund.RefundRepository;
import store.moeum.moeum.payment.refund.RefundRequester;
import store.moeum.moeum.order.StockLedger;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 결제의 DB 쓰기만 맡는다. <b>point3 호출은 한 줄도 들어오지 않는다.</b>
 *
 * {@link PaymentService} 와 나눈 이유가 트랜잭션 경계다 (CLAUDE.md 규칙 1).
 * 외부 호출을 트랜잭션 안에 두면 point3 가 30초 걸릴 때 DB 락을 30초 잡는다.
 * 오케스트레이션은 저쪽이 하고, 여기는 짧은 트랜잭션 여러 개로 끊어 담는다.
 *
 * {@code REQUIRES_NEW} 를 쓰는 이유는 호출자가 트랜잭션 없이 부르기 때문이다 —
 * 각 메서드가 자기 트랜잭션을 열고 닫아야 point3 호출 사이사이에 확실히 커밋된다.
 * 특히 {@code CAPTURE_PENDING} 은 승인 호출 <em>전에</em> 커밋돼야 의미가 있다 (D-004).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentWriter {

	private final PaymentRepository paymentRepository;
	private final PaymentEventRepository paymentEventRepository;
	private final OutboxRecorder outboxRecorder;
	private final OrderGroupRepository orderGroupRepository;
	private final StockHoldRepository stockHoldRepository;
	private final CartCleaner cartCleaner;
	private final StockLedger stockLedger;
	private final RefundRepository refundRepository;
	private final ShippingRepository shippingRepository;
	private final BuyerAddressRepository buyerAddressRepository;
	private final BuyerRepository buyerRepository;
	private final BuyerRefundAccountRepository refundAccountRepository;

	/**
	 * 세션 생성 직전 준비 (payment-flow 9번).
	 *
	 * 홀드가 살아 있고 공구가 안 닫혔는지 확인한 뒤 payment 행을 마련한다.
	 * 이미 실패한 행이 있으면 재사용한다 (D-023) — 유니크 때문에 새로 만들 수 없다.
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Prepared prepareFirst(String kakaoId, String sessionToken) {
		OrderGroup group = orderGroupRepository.findBySessionToken(sessionToken)
				.orElseThrow(() -> new BusinessException(ErrorCode.ORDER_GROUP_NOT_FOUND));

		requireOwner(group, kakaoId);
		if (group.isPaid()) {
			// 중복 진입. 결제창을 또 띄우면 두 번 결제된다
			throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS, "이미 결제가 완료된 주문입니다.");
		}
		requireHoldsAlive(group);
		requireShippingAddress(group);
		requireRefundAccount(group);

		int amount = group.firstPaymentAmount();
		Payment payment = paymentRepository
				.findByOrderGroupIdAndPhase(group.getId(), PaymentPhase.FIRST)
				.orElse(null);

		if (payment == null) {
			payment = paymentRepository.saveAndFlush(
					Payment.create(group, PaymentPhase.FIRST, amount));
			record(payment, null, PaymentStatus.CREATED, "결제 세션 준비", PaymentActor.USER);
		} else if (payment.getStatus().isPending()) {
			// 승인 결과를 모르는 건이 있다. 새 세션을 열면 이중 결제가 된다
			throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
		} else if (payment.getStatus() == PaymentStatus.CAPTURED) {
			throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS, "이미 결제가 완료된 주문입니다.");
		} else if (payment.getStatus().isReusable()) {
			PaymentStatus before = payment.getStatus();
			payment.resetForRetry(amount);
			record(payment, before, PaymentStatus.CREATED, "재결제 시도", PaymentActor.USER);
		}

		return new Prepared(payment.getId(), group.getId(), amount,
				productNameOf(group), group.getBuyer().getPayerId(), payment.getSessionId());
	}

	/**
	 * 2차금 세션 생성 준비 (payment-flow 2절).
	 *
	 * 1차금과 다른 점은 홀드 검증이 없고 <b>모든 주문이 입고됐는지</b>를 본다는 것이다.
	 * 배송비가 묶음당 1회라 일부만 입고됐다고 청구하면 배송비를 나눌 방법이 없다.
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Prepared prepareSecond(String kakaoId, String orderToken) {
		OrderGroup group = orderGroupRepository.findByOrderToken(orderToken)
				.orElseThrow(() -> new BusinessException(ErrorCode.ORDER_GROUP_NOT_FOUND));

		requireOwner(group, kakaoId);
		if (group.isSecondPaid()) {
			throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS, "이미 2차금 결제가 완료되었습니다.");
		}
		if (!group.isSecondPaymentDue() && group.getStatus() != OrderGroupStatus.SECOND_PENDING) {
			throw new BusinessException(ErrorCode.SECOND_PAYMENT_NOT_DUE);
		}

		int amount = group.secondPaymentAmount();
		if (amount <= 0) {
			// 2차금이 0원인 구성이다. 청구할 것이 없다. 조회 쪽 조건(isSecondPaymentOpen)과 같이 맞춘다
			throw new BusinessException(ErrorCode.SECOND_PAYMENT_NOT_DUE, "청구할 2차금이 없습니다.");
		}

		Payment payment = paymentRepository
				.findByOrderGroupIdAndPhase(group.getId(), PaymentPhase.SECOND)
				.orElse(null);

		if (payment == null) {
			payment = paymentRepository.saveAndFlush(
					Payment.create(group, PaymentPhase.SECOND, amount));
			record(payment, null, PaymentStatus.CREATED, "2차금 세션 준비", PaymentActor.USER);
		} else if (payment.getStatus().isPending()) {
			throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
		} else if (payment.getStatus() == PaymentStatus.CAPTURED) {
			throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS, "이미 2차금 결제가 완료되었습니다.");
		} else if (payment.getStatus().isReusable()) {
			PaymentStatus before = payment.getStatus();
			payment.resetForRetry(amount);
			record(payment, before, PaymentStatus.CREATED, "2차금 재결제 시도", PaymentActor.USER);
		}

		return new Prepared(payment.getId(), group.getId(), amount,
				productNameOf(group) + " 잔금", group.getBuyer().getPayerId(), payment.getSessionId());
	}

	/**
	 * point3 세션을 붙이고 결제창으로 보낼 준비를 마친다 (payment-flow 12번).
	 *
	 * <b>여기서 저장에 실패하면 sessionId 를 잃는다.</b> point3 세션 생성 요청에는
	 * 가맹점 주문번호를 넣을 필드가 없어서, 어느 주문의 세션인지 아는 곳이 이 행뿐이다.
	 *
	 * <b>잠그고 CREATED 인지 다시 본다 (D-076).</b> prepare 와 여기 사이에 point3 세션 생성이 끼어 있어
	 * 수백 ms~수 초가 빈다. 그 사이 다른 탭이 승인을 시작하면(CAPTURE_PENDING) 이 행은 출금 중이다.
	 * 그대로 덮으면 sessionId 가 아무도 확정하지 않은 새 세션으로 바뀌고, 엔티티가 전체 컬럼을 쓰므로
	 * 상태도 prepare 때 읽은 CREATED 로 돌아간다 — 승인이 타임아웃이면 대사 배치는 이 건을 못 집고
	 * 만료 배치는 새 세션을 물어 홀드를 푼다. 실제 출금은 이전 세션으로 일어났는데도.
	 * 그래서 CREATED 가 아니면 붙이지 않는다. 방금 만든 point3 세션은 아무도 열지 않아 버려진다.
	 *
	 * <b>prepare 이후 다른 요청이 먼저 세션을 붙였으면 그 세션을 돌려준다 (D-077 · D-099).</b> 결제하기를 두 번 누르면
	 * 두 요청이 모두 prepare 를 통과하고 각자 세션을 받아 온다. 둘 다 붙이면 나중 것이 이겨서, 프론트가 먼저 받은
	 * 응답으로 결제창을 열었다면 승인이 SESSION_MISMATCH 로 거절된다. 그래서 먼저 붙인 쪽만 남긴다.
	 * 늦은 쪽에는 409 대신 남은 세션을 그대로 돌려준다 — 두 응답이 같아서 프론트가 응답 순서를 따질 필요가 없다.
	 * 방금 만든 point3 세션은 아무도 열지 않아 버려진다.
	 *
	 * @return 이 묶음에 실제로 붙어 있는 세션과 orderToken. 프론트에는 반드시 이 값을 내려준다
	 * @throws BusinessException 그 사이 승인이 시작됐거나 끝났으면 {@link ErrorCode#PAYMENT_IN_PROGRESS}
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public AttachedSession attachSession(Prepared prepared, Point3Session session, String orderToken) {
		Payment payment = paymentRepository.findByIdForUpdate(prepared.paymentId())
				.orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_FOUND));

		if (payment.getStatus() != PaymentStatus.CREATED) {
			log.warn("세션을 만드는 사이 결제가 진행돼 새 세션을 붙이지 않는다: paymentId={}, status={}",
					payment.getId(), payment.getStatus());
			throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
		}
		if (!Objects.equals(payment.getSessionId(), prepared.sessionIdAtPrepare())) {
			if (payment.getSessionId() == null) {
				// 그 사이 실패 → 재결제 준비로 세션이 비워졌다. 붙일 다른 요청이 오는 중이라 돌려줄 세션이 없다
				log.info("다른 요청이 재결제를 준비 중이다. 이 세션은 버린다: paymentId={}", payment.getId());
				throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
			}
			log.info("다른 요청이 먼저 세션을 붙였다. 그 세션을 돌려주고 이 세션은 버린다: paymentId={}", payment.getId());
			return new AttachedSession(payment.getSessionId(), payment.getOrderGroup().getOrderToken(),
					payment.getAmount());
		}

		payment.attachSession(session.id(), session.supplyAmount(), session.vat(), session.taxFreeAmount());
		// 결과값이 안 오면 대사 배치가 이 시각부터 point3 에 묻는다 (D-091)
		paymentRepository.scheduleSessionCheck(payment.getId(),
				SessionCheckSchedule.first(LocalDateTime.now(JpaAuditingConfig.KST)));
		OrderGroup group = payment.getOrderGroup();
		if (payment.isFirst()) {
			group.markPayPending(orderToken);
			snapshotShipping(group);
		} else {
			group.markSecondPending();
		}
		// 재결제면 처음 발급한 토큰이 그대로 남는다. 넘겨받은 값을 돌려주면 DB 에 없는 토큰이 나간다
		return new AttachedSession(payment.getSessionId(), group.getOrderToken(), payment.getAmount());
	}

	/**
	 * 배송지를 스냅샷으로 굳힌다 (D-033). 1차금에서 한 번만 한다 —
	 * 2차금은 같은 묶음의 잔금이라 보낼 곳이 바뀌지 않는다.
	 *
	 * 재결제로 다시 들어오면 이미 있다. 그때 덮어쓰지 않는다 — 스냅샷의 뜻이
	 * "주문이 성립한 시점의 주소" 인데, 덮어쓰면 마지막 시도의 주소가 되어 버린다.
	 */
	private void snapshotShipping(OrderGroup group) {
		if (shippingRepository.findByOrderGroupId(group.getId()).isPresent()) {
			return;
		}
		BuyerAddress address = buyerAddressRepository.findByBuyerId(group.getBuyer().getId())
				.orElseThrow(() -> new BusinessException(ErrorCode.SHIPPING_ADDRESS_REQUIRED));

		shippingRepository.save(Shipping.snapshotOf(group, address));
	}

	/**
	 * 배송지가 없으면 결제 세션을 만들기 전에 막는다.
	 *
	 * <b>{@link #snapshotShipping} 보다 앞이어야 한다.</b> 스냅샷은 point3 세션을 만든
	 * 뒤에 찍히는데, 거기서 처음 없는 것을 알면 이미 만든 세션이 버려진다.
	 */
	private void requireShippingAddress(OrderGroup group) {
		if (!buyerAddressRepository.existsByBuyerId(group.getBuyer().getId())) {
			throw new BusinessException(ErrorCode.SHIPPING_ADDRESS_REQUIRED);
		}
	}

	/**
	 * 환불 계좌가 없으면 결제 세션을 만들기 전에 막는다 (D-057).
	 *
	 * <b>판매 유형을 가리지 않는다.</b> 단독(재고) 판매도 같이 받는다 — 결제 수단으로
	 * 되돌리지 못하는 환불(정산 후 환불 · S14)은 유형과 무관하게 생긴다. 그때 계좌를
	 * 다시 받으려 하면 연락이 닿지 않는 구매자가 남는다.
	 *
	 * 스냅샷은 뜨지 않는다. 배송지와 달리 <b>돈을 보내는 시점의 계좌</b>가 맞는 값이라
	 * 마스터 한 벌만 본다 ({@link store.moeum.moeum.buyer.domain.BuyerRefundAccount}).
	 */
	private void requireRefundAccount(OrderGroup group) {
		if (!refundAccountRepository.existsByBuyerId(group.getBuyer().getId())) {
			throw new BusinessException(ErrorCode.REFUND_ACCOUNT_REQUIRED);
		}
	}

	/**
	 * <b>승인 전 마지막 관문</b> — 검증 4종 + {@code CAPTURE_PENDING} 커밋 (payment-flow 18번, D-004).
	 *
	 * 여기서 걸러야 취소 API 의 시간 제약과 싸우지 않는다. 돈이 나간 뒤에 되돌리는 것보다
	 * 나가기 전에 막는 것이 항상 싸다.
	 *
	 * @return 승인을 호출해야 하면 그 정보, 이미 결제가 끝났으면 {@link Pending#alreadyPaid()}
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Pending markCapturePending(String kakaoId, String orderToken, String sessionId, PaymentPhase phase) {
		return markCapturePending(kakaoId, orderToken, sessionId, phase, false);
	}

	/**
	 * @param payerCommitted point3 가 구매자 확정을 보여줬으면 true (D-063).
	 *                       이때는 만료 시각이 지났어도 <b>아직 회수되지 않은</b> 홀드면 통과시킨다.
	 *                       결과값이 늦게 닿은 것은 구매자 탓이 아니다
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Pending markCapturePending(String kakaoId, String orderToken, String sessionId, PaymentPhase phase,
	                                  boolean payerCommitted) {
		OrderGroup group = orderGroupRepository.findByOrderToken(orderToken)
				.orElseThrow(() -> new BusinessException(ErrorCode.ORDER_GROUP_NOT_FOUND));

		// ① 소유권
		requireOwner(group, kakaoId);

		// ② 중복 진입 — 이미 끝난 결제를 또 승인하지 않는다
		boolean settled = (phase == PaymentPhase.FIRST) ? group.isPaid() : group.isSecondPaid();
		if (settled) {
			return Pending.alreadyPaid(group.getId());
		}

		// 잠근다 (D-075). 동시에 온 confirm 중 CREATED 를 CAPTURE_PENDING 으로 바꾼 한 쪽만 승인을 부른다
		Payment payment = paymentRepository
				.findByOrderGroupIdAndPhaseForUpdate(group.getId(), phase)
				.orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_FOUND));

		// ③ 세션 대조 — sessionId 에 서명이 없어 우리가 저장한 값과 비교하는 것이 유일한 검증이다
		if (payment.getSessionId() == null || !payment.getSessionId().equals(sessionId)) {
			log.warn("세션 불일치: orderToken={}, paymentId={}", orderToken, payment.getId());
			throw new BusinessException(ErrorCode.SESSION_MISMATCH);
		}

		if (payment.getStatus() == PaymentStatus.CAPTURED) {
			return Pending.alreadyPaid(group.getId());
		}

		// 이미 승인 요청이 나간 건이다 (D-075). 다시 부르면 앞선 호출과 겹칠 수 있다 — 겹친 쪽이 4xx 를
		// 받으면 다른 쪽이 출금했는데 실패로 내리게 된다. 확정은 대사 배치 한 곳에서만 한다.
		// 돈을 새로 보내지 않으므로 홀드 검사보다 먼저 돌려준다
		if (payment.getStatus() == PaymentStatus.CAPTURE_PENDING) {
			return Pending.inProgress(payment.getId(), group.getId());
		}

		// 홀드가 회수되며 끝난 결제다 (D-097). 아래 홀드 검사도 같은 답을 내지만, 상태로 먼저 끊어 두면
		// markCapturePending 의 상태 가드(IllegalStateException → 500)까지 갈 일이 없다
		if (payment.getStatus() == PaymentStatus.EXPIRED) {
			throw new BusinessException(ErrorCode.HOLD_EXPIRED);
		}

		// ④ 홀드 유효성 — 돈이 나가기 전에 막는다. 만료된 재고로 결제를 받으면 초과 판매다.
		// 2차금은 재고가 이미 확정돼 홀드 개념이 없다
		if (phase == PaymentPhase.FIRST) {
			if (payerCommitted) {
				requireHoldsNotReleased(group);
			} else {
				requireHoldsAlive(group);
			}
		}

		PaymentStatus before = payment.getStatus();
		payment.markCapturePending();
		record(payment, before, PaymentStatus.CAPTURE_PENDING, "승인 요청", PaymentActor.USER);
		return Pending.ready(payment.getId(), group.getId(), payment.getSessionId());
	}

	/**
	 * 출금 확정 (payment-flow 21번). <b>멱등하다.</b>
	 *
	 * 실시간 승인과 대사 배치가 같은 메서드를 부른다 — 배치는 누락된 21번을 대신 실행하는 것이다.
	 * 멱등 가드가 없으면 재고가 두 번 차감된다.
	 *
	 * @return 이번 호출로 확정됐으면 true
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public boolean finalizeCapture(Long paymentId, PaymentActor actor) {
		Payment payment = paymentRepository.findByIdForUpdate(paymentId)
				.orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_FOUND));

		PaymentStatus before = payment.getStatus();
		if (!payment.markCaptured()) {
			return false;
		}
		record(payment, before, PaymentStatus.CAPTURED, "출금 확정", actor);

		OrderGroup group = orderGroupRepository.findByIdForUpdate(payment.getOrderGroup().getId())
				.orElseThrow(() -> new BusinessException(ErrorCode.ORDER_GROUP_NOT_FOUND));

		if (payment.isFirst()) {
			if (group.markPaid()) {
				commitHolds(group);
				clearOrderedCartItems(group);
			}
			// 회원 행은 여기서 건드리지 않는다 — payerId 는 커밋 뒤 rememberPayerId 가 따로 저장한다 (D-084).
			// 이 트랜잭션이 주문서를 쥔 채 회원 행을 기다리면, 회원 행을 먼저 잡는 같은 구매자의
			// 새 주문(OrderCreator, D-077)과 교착된다
			notify(group, OutboxEventType.ORDER_PAID, payment.getAmount());
		} else {
			// 2차금은 홀드 확정이 없다 — 재고는 1차금에서 이미 확정됐다
			group.markSecondPaid();
			notify(group, OutboxEventType.SECOND_PAID, payment.getAmount());
		}
		return true;
	}

	/**
	 * 1차금 확정이 커밋된 뒤 결제자 식별값을 따로 저장한다 (D-084). 2차금 때 인증 단계를 줄이는 데 쓴다.
	 * 받은 문자열 그대로 저장하고, 이미 값이 있으면 덮어쓰지 않는다 (point3-api 5절).
	 *
	 * 확정 트랜잭션과 나눈 이유는 잠금 순서다. 이 트랜잭션은 회원 행 하나만 잡으므로 교착 고리를 만들 수 없다.
	 * 회원 행을 다른 트랜잭션이 쥐고 있으면 기다리지 않고 바로 실패한다 — 호출자는 로그만 남긴다.
	 * 저장되지 않으면 2차금에서 본인인증을 한 번 더 할 뿐이다.
	 *
	 * @return 이번 호출로 저장됐으면 true
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public boolean rememberPayerId(Long paymentId, String payerId) {
		if (payerId == null || payerId.isBlank()) {
			return false;
		}
		Long buyerId = paymentRepository.findBuyerIdById(paymentId)
				.orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_FOUND));
		buyerRepository.lockNowait(buyerId);
		// 잠근 뒤에 읽는다. 비어 있을 때만 채우는 판단이 잠금 안에서 일어난다
		Buyer buyer = buyerRepository.findById(buyerId)
				.orElseThrow(() -> new IllegalStateException("결제의 구매자가 없다: buyerId=" + buyerId));
		return buyer.rememberPayerId(payerId);
	}

	/**
	 * 알림을 적재한다. <b>이 트랜잭션에서 같이 커밋된다</b> (D-012) —
	 * 결제가 롤백되면 알림도 없던 일이 된다.
	 *
	 * 이 메서드는 {@link #finalizeCapture} 의 멱등 가드 안쪽에서만 불린다.
	 * 밖으로 빼면 대사 배치가 확정된 결제를 다시 훑을 때마다 알림이 쌓인다.
	 */
	private void notify(OrderGroup group, OutboxEventType eventType, int amount) {
		outboxRecorder.record(OutboxAggregate.ORDER_GROUP, group.getId(), eventType,
				java.util.Map.of(
						"orderToken", group.getOrderToken(),
						"buyerId", group.getBuyer().getId(),
						"amount", amount));
	}

	/**
	 * 실패 확정 + 홀드 해제.
	 *
	 * <b>실패가 확인된 경우에만 부른다</b> — 승인 4xx 또는 대사 배치의 세션 조회 결과다.
	 * 타임아웃·5xx 로는 절대 부르지 않는다. 여기서 홀드를 풀면 그 재고가 남에게 팔리고,
	 * 실제로 출금됐다면 구매자는 돈만 나간 상태가 된다.
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void failConfirmed(Long paymentId, String reason, PaymentActor actor) {
		Payment payment = paymentRepository.findByIdForUpdate(paymentId)
				.orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_FOUND));

		PaymentStatus before = payment.getStatus();
		if (!payment.markFailedConfirmed(reason)) {
			return;
		}
		record(payment, before, PaymentStatus.FAILED, reason, actor);

		OrderGroup group = orderGroupRepository.findByIdForUpdate(payment.getOrderGroup().getId())
				.orElseThrow(() -> new BusinessException(ErrorCode.ORDER_GROUP_NOT_FOUND));

		if (payment.isFirst()) {
			if (group.markPaymentFailed(reason)) {
				releaseHolds(group);
			}
		}
		// 2차금 실패는 묶음을 FAILED 로 내리지 않는다 — 1차금은 이미 받았고 상품도 나갔다.
		// 미수로 남겨 두고 재청구한다 (미납 배치)
	}

	/**
	 * 결제창을 열고 마치지 않은 1차금을 EXPIRED 로 끝낸다 (D-097).
	 *
	 * 만료 배치가 묶음을 잠그고 홀드를 회수한 <b>그 트랜잭션 안에서</b> 부른다. 묶음 EXPIRED 와 결제 EXPIRED 가
	 * 따로 커밋되면 "묶음은 걷혔는데 결제는 진행 중" 인 틈이 생긴다. 그래서 새 트랜잭션을 열지 않는다.
	 *
	 * CREATED 가 아니면 아무것도 하지 않는다 — 2차금 · FAILED · CAPTURED 는 이 경로로 끝나지 않는다.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void expireAbandoned(Payment payment) {
		if (!payment.isFirst() || !payment.markExpired()) {
			return;
		}
		record(payment, PaymentStatus.CREATED, PaymentStatus.EXPIRED, "홀드 회수 — 구매자가 결제를 마치지 않음",
				PaymentActor.BATCH);
	}

	/**
	 * 복귀 페이지용 상태 조회. <b>부작용이 없다</b> (D-014).
	 *
	 * 프론트는 결과가 PENDING 인 동안 이 API 만 반복한다. 여기서 승인을 다시 부르거나
	 * 상태를 바꾸면, 조회할 때마다 결제가 일어나는 API 가 된다.
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
	public PaymentResultResponse readStatus(String kakaoId, String orderToken, PaymentPhase phase) {
		OrderGroup group = orderGroupRepository.findByOrderToken(orderToken)
				.orElseThrow(() -> new BusinessException(ErrorCode.ORDER_GROUP_NOT_FOUND));
		requireOwner(group, kakaoId);

		Payment payment = paymentRepository
				.findByOrderGroupIdAndPhase(group.getId(), phase)
				.orElse(null);

		if (payment == null) {
			// 2차금 payment 행은 결제 세션을 만들 때(POST) 처음 생긴다. 청구는 됐는데 아직 결제창을
			// 열지 않은 묶음은 행이 없는 게 정상이라 404 가 아니라 "결제해야 한다" 로 답한다
			if (phase == PaymentPhase.SECOND && isSecondPaymentOpen(group)) {
				// sessionToken 은 넘기지 않는다 — 2차금은 orderToken 으로 POST /second-payment 를 부른다
				return PaymentResultResponse.awaitingPayment(orderToken).withOrderDetail(
						null, false, 0, null, PaymentResultResponse.linesOf(group));
			}
			throw new BusinessException(ErrorCode.PAYMENT_NOT_FOUND);
		}

		// 홀드가 만료돼 묶음이 걷혔으면 결제창을 다시 열 수 없다. AWAITING_PAYMENT 로 두면
		// 프론트가 "이어서 결제" 를 띄우고, 누르면 HOLD_EXPIRED 가 난다
		boolean expired = phase == PaymentPhase.FIRST && group.getStatus() == OrderGroupStatus.EXPIRED;

		PaymentResultResponse result = switch (payment.getStatus()) {
			case CAPTURED -> PaymentResultResponse.paid(orderToken);
			case FAILED -> PaymentResultResponse.failed(orderToken, "결제가 완료되지 않았습니다.");
			// 둘 다 PENDING 이지만 대응이 정반대라 이유를 갈라 준다.
			// CREATED 는 승인 요청이 안 온 것이라 폴링만 해서는 영원히 안 바뀐다
			case CREATED -> expired
					? PaymentResultResponse.failed(orderToken, "주문 시간이 만료되었습니다. 다시 주문해 주세요.")
					: PaymentResultResponse.awaitingPayment(orderToken);
			// 홀드가 회수되며 같이 끝난 결제다 (D-097). 위 CREATED + 묶음 EXPIRED 와 같은 답을 준다
			case EXPIRED -> PaymentResultResponse.failed(orderToken, "주문 시간이 만료되었습니다. 다시 주문해 주세요.");
			case CAPTURE_PENDING -> PaymentResultResponse.pending(orderToken);
		};

		// 취소는 payment.status 를 바꾸지 않는다 — 결제는 실제로 일어났고 그 뒤에 환불된 것이다.
		// 이걸 얹지 않으면 전액 환불된 주문도 영원히 PAID 로 보인다 (D-036)
		//
		// 환불 누적은 COMPLETED 인 refund 행의 합이 유일한 기준이다. 세금 안분도 그걸 쓴다
		// (RefundWriter). payment 에 누적 컬럼을 두었다가 아무도 갱신하지 않아 걷었다 (D-060)
		long refunded = refundRepository.sumCompleted(payment.getId()).amount();

		// 취소 주체는 차수가 아니라 묶음에서 본다. 2차금까지 낸 주문을 취소하면 refund 행이
		// 차수마다 하나씩 생기는데, 어느 쪽을 조회하든 취소한 사람은 같아야 한다
		RefundRequester canceledBy = refundRepository.findCompletedRequesters(group.getId())
				.stream().findFirst().orElse(null);

		return result.withOrderDetail(
				// 결제창을 닫고 나간 구매자가 상세에서 결제를 이어갈 수 있게 한다.
				// 2차금은 orderToken 으로 재결제하므로 필요 없다
				result.pendingReason() == PaymentResultResponse.PendingReason.AWAITING_PAYMENT
						&& phase == PaymentPhase.FIRST
						? group.getSessionToken() : null,
				group.getStatus() == OrderGroupStatus.CANCELED,
				Math.toIntExact(refunded),
				canceledBy,
				// 지연 로딩이다. 이 트랜잭션 안에서 조립을 끝낸다
				PaymentResultResponse.linesOf(group));
	}

	/** prepareSecond 가 세션을 열어 주는 조건과 같다. 둘이 어긋나면 조회와 결제가 서로 다른 말을 한다 */
	private static boolean isSecondPaymentOpen(OrderGroup group) {
		return (group.isSecondPaymentDue() || group.getStatus() == OrderGroupStatus.SECOND_PENDING)
				&& group.secondPaymentAmount() > 0;
	}

	/**
	 * 진행 중인 결제 목록 (D-042).
	 *
	 * <b>부작용이 없다.</b> 상태 조회와 같은 성격이라 아무것도 바꾸지 않는다 (D-014).
	 *
	 * 응답 조립을 이 트랜잭션 안에서 끝낸다 — 제목이 주문·판매 폼을 타고 들어가는
	 * 지연 로딩이라 밖에서 만들면 터진다.
	 */
	@Transactional(readOnly = true)
	public InProgressOrderResponse readInProgress(String kakaoId) {
		return InProgressOrderResponse.of(paymentRepository.findInProgressByBuyer(kakaoId));
	}

	/**
	 * 대사 배치가 처리할 미확정 건을 집는다 (D-005).
	 *
	 * <b>배치가 아니라 여기에 두는 이유는 트랜잭션 때문이다.</b> 같은 빈 안에서 부르면
	 * 프록시를 타지 않아 {@code @Transactional} 이 걸리지 않고, 그러면
	 * {@code FOR UPDATE SKIP LOCKED} 가 트랜잭션 없이 실행돼 잠금이 즉시 풀린다.
	 *
	 * id 만 꺼내고 트랜잭션을 닫는다 — point3 조회 동안 락을 쥐고 있으면 안 된다.
	 *
	 * 집은 건에는 같은 트랜잭션에서 집은 시각을 찍는다 (D-074). 결과를 모르고 끝나도
	 * 다음 회차에는 줄 뒤로 가서, 미확정 건이 {@code limit} 보다 많아도 돌아가며 본다.
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public List<Long> claimPending(LocalDateTime threshold, int limit) {
		List<Long> ids = paymentRepository.findPendingForUpdate(threshold, limit)
				.stream().map(Payment::getId).toList();
		if (!ids.isEmpty()) {
			paymentRepository.markReconcileChecked(ids, LocalDateTime.now(JpaAuditingConfig.KST));
		}
		return ids;
	}

	/**
	 * 만료 배치가 point3 에서 구매자 확정을 확인한 건을 {@code CAPTURE_PENDING} 으로 넘긴다 (D-063).
	 *
	 * 그러면 만료 배치는 원래 규칙대로 이 묶음을 건너뛰고, 승인 대사 배치가 승인까지 마친다.
	 * 재고는 풀리지 않은 채로 확정되므로 초과 판매가 없다.
	 *
	 * @return 이번 호출로 넘겼으면 true. 이미 진행됐거나 홀드가 회수됐으면 false
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public boolean rescuePayerCommitted(Long paymentId, String sessionId) {
		return rescue(paymentId, sessionId, "홀드 만료 시 구매자 확정 확인");
	}

	/**
	 * 선제 조회가 point3 에서 구매자 확정을 확인한 건을 {@code CAPTURE_PENDING} 으로 넘긴다 (D-091).
	 *
	 * 만료 배치의 구조({@link #rescuePayerCommitted})와 같은 관문을 탄다. 다른 점은 2차금도 받는다는 것이다 —
	 * 2차금은 홀드가 없어 만료 배치가 묻지 않으므로, 여기가 아니면 아무도 승인하지 않는다.
	 *
	 * @return 이번 호출로 넘겼으면 true. 이미 진행됐거나, 세션이 바뀌었거나, 홀드가 회수됐으면 false
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public boolean rescueOnSessionCheck(Long paymentId, String sessionId) {
		return rescue(paymentId, sessionId, "선제 조회로 구매자 확정 확인");
	}

	/**
	 * 실시간 confirm 의 관문(②③④)을 배치 쪽에서 다시 본다. 소유권(①)은 배치라 볼 것이 없다.
	 *
	 * 1차금은 홀드가 <b>아직 회수되지 않았는지</b> 잠그고 본다 — 만료 시각이 지났어도 회수 전이면 통과한다
	 * (D-063 의 늦은 confirm 과 같은 기준). 2차금은 재고가 1차금에서 확정돼 홀드를 보지 않는다.
	 */
	private boolean rescue(Long paymentId, String sessionId, String reason) {
		Payment payment = paymentRepository.findByIdForUpdate(paymentId)
				.orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_FOUND));

		// 조회한 사이에 세션이 바뀌었거나(재결제) 실시간 confirm 이 먼저 처리했다
		if (payment.getStatus() != PaymentStatus.CREATED || !sessionId.equals(payment.getSessionId())) {
			return false;
		}
		OrderGroup group = payment.getOrderGroup();
		if (payment.isFirst()) {
			if (group.isPaid() || !holdsNotReleased(group)) {
				return false;
			}
		} else if (group.isSecondPaid()) {
			return false;
		}

		payment.markCapturePending();
		record(payment, PaymentStatus.CREATED, PaymentStatus.CAPTURE_PENDING, reason, PaymentActor.BATCH);
		return true;
	}

	/**
	 * 선제 조회할 차례가 된 결제를 집고, 물어본 횟수와 다음 차례를 먼저 찍어 둔다 (D-091).
	 *
	 * <b>point3 에 묻기 전에 찍는다.</b> 묻는 일은 트랜잭션 밖이라(규칙 1) 이 트랜잭션이 끝나면 잠금이 풀린다.
	 * 다음 차례를 미리 밀어 두지 않으면 다른 인스턴스가 같은 건을 바로 다시 집어 같은 세션을 두 번 묻는다.
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public List<PaymentRepository.SessionCheck> claimSessionChecks(LocalDateTime now, int limit) {
		List<PaymentRepository.SessionCheck> due = paymentRepository.findSessionChecksDueForUpdate(now, limit);
		for (PaymentRepository.SessionCheck row : due) {
			paymentRepository.markSessionChecked(row.getPaymentId(),
					SessionCheckSchedule.next(now, row.getChecks()));
		}
		return due;
	}

	/** point3 가 결론(실패 · 만료 · 없음)을 알려 줬다. 더 묻지 않는다 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public void closeSessionCheck(Long paymentId) {
		paymentRepository.closeSessionCheck(paymentId);
	}

	/**
	 * 만료 배치가 point3 에 물어본 결과를 남긴다 (D-079).
	 *
	 * 올리기와 읽기를 한 트랜잭션에 둔다. UPDATE 가 행을 잠그므로 인스턴스가 여럿이어도
	 * 각자 자기가 올린 뒤의 값을 읽는다.
	 *
	 * @param missed 풀지도 대사로 넘기지도 못했으면 true
	 * @return 지금까지 결론이 안 난 횟수
	 */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public int recordHoldCheck(Long paymentId, boolean missed) {
		paymentRepository.markHoldChecked(paymentId, LocalDateTime.now(JpaAuditingConfig.KST), missed ? 1 : 0);
		return paymentRepository.findHoldCheckMisses(paymentId);
	}

	/** 대사 배치가 point3 에 물어보기 위해 꺼내는 값 */
	@Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
	public String sessionIdOf(Long paymentId) {
		return paymentRepository.findById(paymentId)
				.map(Payment::getSessionId)
				.orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_FOUND));
	}

	// ---------------------------------------------------------------- 내부

	/** 홀드를 확정으로 넘긴다. held -= qty, sold += qty */
	/**
	 * 결제한 항목을 장바구니에서 뺀다.
	 *
	 * <b>{@code markPaid()} 가드 안쪽이다.</b> 대사 배치가 확정된 결제를 다시 훑어도
	 * 한 번만 돈다 — 지우는 일이라 두 번 돌아도 결과는 같지만, 매번 장바구니를
	 * 훑을 이유가 없다.
	 *
	 * <b>실패해도 결제는 확정한다.</b> {@link CartCleaner} 가 자기 트랜잭션을 쓰므로
	 * 여기서 잡으면 이 트랜잭션은 멀쩡하다. 장바구니가 안 비워지는 것은 구매자가
	 * 손으로 지울 수 있지만, 출금된 결제가 CAPTURE_PENDING 으로 남는 것은 그럴 수 없다.
	 */
	private void clearOrderedCartItems(OrderGroup group) {
		Set<Long> optionIds = group.getOrders().stream()
				.flatMap(order -> order.getItems().stream())
				.map(item -> item.getOption().getId())
				.collect(Collectors.toSet());

		try {
			int removed = cartCleaner.removeOrdered(group.getBuyer().getId(), optionIds);
			if (removed > 0) {
				log.info("장바구니 정리: orderGroupId={}, 항목={}건", group.getId(), removed);
			}
		} catch (RuntimeException e) {
			log.error("장바구니 정리 실패(결제는 확정한다): orderGroupId={}", group.getId(), e);
		}
	}

	private void commitHolds(OrderGroup group) {
		for (StockHold hold : holdsOf(group)) {
			if (!hold.commit()) {
				continue;
			}
			int affected = stockLedger.commit(hold);
			if (affected == 0) {
				// held 가 그만큼 없다. 데이터가 어긋난 상태라 조용히 넘기지 않는다
				log.error("홀드 확정 실패: holdId={}, saleFormId={}, qty={}",
						hold.getId(), hold.getSaleForm().getId(), hold.getQty());
			}
		}
	}

	/** 홀드를 되돌린다. 멱등 가드가 release() 안에 있다 */
	private void releaseHolds(OrderGroup group) {
		for (StockHold hold : holdsOf(group)) {
			if (!hold.release()) {
				continue;
			}
			int affected = stockLedger.release(hold);
			if (affected == 0) {
				log.warn("홀드 해제 시 재고 반환 실패: holdId={}, saleFormId={}",
						hold.getId(), hold.getSaleForm().getId());
			}
		}
	}

	private List<StockHold> holdsOf(OrderGroup group) {
		List<Long> orderIds = group.getOrders().stream().map(Order::getId).toList();
		return orderIds.isEmpty() ? List.of() : stockHoldRepository.findByOrderIdIn(orderIds);
	}

	/**
	 * 홀드가 전부 살아 있는지 본다.
	 *
	 * 만료 배치가 아직 안 돌았을 수 있으므로 시각도 직접 비교한다 —
	 * 상태만 보면 "HELD 인데 이미 만료된" 홀드를 통과시킨다.
	 */
	private void requireHoldsAlive(OrderGroup group) {
		List<StockHold> holds = holdsOf(group);
		if (holds.isEmpty()) {
			throw new BusinessException(ErrorCode.HOLD_EXPIRED);
		}
		LocalDateTime now = LocalDateTime.now(JpaAuditingConfig.KST);
		for (StockHold hold : holds) {
			if (!hold.isHeld() || hold.getExpiresAt().isBefore(now)) {
				throw new BusinessException(ErrorCode.HOLD_EXPIRED);
			}
		}
	}

	/**
	 * 만료 시각은 보지 않고 <b>회수됐는지만</b> 본다 (D-063). 구매자 확정이 확인된 뒤에만 쓴다.
	 *
	 * 잠그고 본다. 만료 배치가 같은 홀드를 풀고 있으면 끝날 때까지 기다렸다가 RELEASED 를 본다 —
	 * 잠그지 않고 HELD 를 읽으면 배치가 푼 재고로 승인을 보내 초과 판매가 된다.
	 */
	private void requireHoldsNotReleased(OrderGroup group) {
		if (!holdsNotReleased(group)) {
			throw new BusinessException(ErrorCode.HOLD_EXPIRED);
		}
	}

	private boolean holdsNotReleased(OrderGroup group) {
		List<Long> orderIds = group.getOrders().stream().map(Order::getId).toList();
		if (orderIds.isEmpty()) {
			return false;
		}
		List<StockHold> holds = stockHoldRepository.findByOrderIdInForUpdate(orderIds);
		return !holds.isEmpty() && holds.stream().allMatch(StockHold::isHeld);
	}

	private static void requireOwner(OrderGroup group, String kakaoId) {
		if (!group.getBuyer().getKakaoId().equals(kakaoId)) {
			// 404 가 아니라 403 이다 — 토큰을 안 사람에게 주문의 존재는 이미 알려진 셈이다
			throw new BusinessException(ErrorCode.FORBIDDEN);
		}
	}

	/** point3 결제창에 뜰 상품명. 여러 폼이면 대표 하나 + 외 N건 */
	private static String productNameOf(OrderGroup group) {
		List<Order> orders = group.getOrders();
		if (orders.isEmpty()) {
			return "주문";
		}
		String first = orders.get(0).getSaleForm().getTitle();
		return orders.size() == 1 ? first : first + " 외 " + (orders.size() - 1) + "건";
	}

	private void record(Payment payment, PaymentStatus from, PaymentStatus to,
	                    String reason, PaymentActor actor) {
		paymentEventRepository.save(PaymentEvent.of(payment.getId(), from, to, reason, actor));
	}

	// ---------------------------------------------------------------- 반환 타입

	/**
	 * 세션 생성에 필요한 값. 트랜잭션 밖으로 엔티티를 들고 나가지 않는다.
	 *
	 * @param payerId 저장해 둔 결제자 식별값. 없으면 null 이고 프론트가 ANONYMOUS 로 진행한다
	 * @param sessionIdAtPrepare prepare 때 행에 붙어 있던 sessionId. 첫 결제면 null.
	 *                           attachSession 이 이 값이 그대로일 때만 새 세션을 붙인다 (D-077)
	 */
	public record Prepared(Long paymentId, Long orderGroupId, int amount,
	                       String productName, String payerId, String sessionIdAtPrepare) {
	}

	/**
	 * 결제창을 열 값. 다른 요청이 먼저 붙였으면 그 요청의 세션이다 (D-099).
	 *
	 * @param sessionId  이 결제에 실제로 붙어 있는 point3 세션
	 * @param orderToken 묶음에 저장된 orderToken
	 * @param amount     payment 행의 금액 (규칙 5)
	 */
	public record AttachedSession(String sessionId, String orderToken, int amount) {
	}

	/**
	 * 승인 호출에 필요한 값.
	 *
	 * @param alreadyPaid 이미 확정된 주문이면 true — 승인을 부르지 않고 성공 응답을 준다
	 */
	/**
	 * confirm 이 다음에 할 일. {@code alreadyPaid} · {@code inProgress} 가 둘 다 false 일 때만 승인을 부른다.
	 *
	 * @param inProgress 이미 CAPTURE_PENDING 이다. 승인을 다시 부르지 않고 대사 배치에 맡긴다 (D-075)
	 */
	public record Pending(Long paymentId, Long orderGroupId, String sessionId,
	                      boolean alreadyPaid, boolean inProgress) {

		static Pending ready(Long paymentId, Long orderGroupId, String sessionId) {
			return new Pending(paymentId, orderGroupId, sessionId, false, false);
		}

		static Pending alreadyPaid(Long orderGroupId) {
			return new Pending(null, orderGroupId, null, true, false);
		}

		static Pending inProgress(Long paymentId, Long orderGroupId) {
			return new Pending(paymentId, orderGroupId, null, false, true);
		}
	}
}
