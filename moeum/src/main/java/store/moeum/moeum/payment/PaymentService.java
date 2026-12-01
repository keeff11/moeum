package store.moeum.moeum.payment;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import store.moeum.moeum.global.auth.SessionUser;
import store.moeum.moeum.global.error.BusinessException;
import store.moeum.moeum.global.error.ErrorCode;
import store.moeum.moeum.payment.domain.CapturedAfterFailureException;
import store.moeum.moeum.payment.domain.PaymentActor;
import store.moeum.moeum.payment.domain.PaymentPhase;
import store.moeum.moeum.payment.dto.PaymentResultResponse;
import store.moeum.moeum.payment.dto.InProgressOrderResponse;
import store.moeum.moeum.payment.dto.PaySessionResponse;
import store.moeum.moeum.payment.exception.Point3Exception;
import store.moeum.moeum.payment.exception.Point3FailedException;
import store.moeum.moeum.payment.exception.Point3UncertainException;
import store.moeum.moeum.payment.infra.Point3Capture;
import store.moeum.moeum.payment.infra.Point3Client;
import store.moeum.moeum.payment.infra.Point3Properties;
import store.moeum.moeum.payment.infra.Point3Session;
import store.moeum.moeum.payment.infra.Point3SessionRequest;
import store.moeum.moeum.payment.infra.Point3SessionStatus;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.function.Supplier;

/**
 * 1차금 결제 오케스트레이션.
 *
 * <b>이 클래스에는 {@code @Transactional} 이 없다.</b> point3 호출을 트랜잭션 밖에 두기 위해서다
 * (CLAUDE.md 규칙 1). DB 쓰기는 전부 {@link PaymentWriter} 의 짧은 트랜잭션으로 나간다.
 *
 * <pre>
 *   TX1  재고 홀드 + 주문 생성                    ← OrderCreator. 이 클래스 앞 단계다
 *   TX2  홀드 유효성 · 마감 확인 + payment 준비
 *   ---  point3 세션 생성                       ← 트랜잭션 밖
 *   TX3  sessionId 저장 + PAY_PENDING
 *        ... 구매자가 결제창에서 확정 ...
 *   TX4  검증 4종 + CAPTURE_PENDING 커밋          ← 승인 전에 반드시 커밋 (D-004)
 *   ---  승인 호출                               ← 트랜잭션 밖
 *   TX5  확정 또는 확인된 실패
 * </pre>
 *
 * <b>승인 결과를 모르면 아무것도 하지 않는다.</b> 타임아웃·5xx·processing 은 CAPTURE_PENDING 을
 * 그대로 두고 끝낸다. 대사 배치가 point3 에 물어 확정한다 (D-005).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

	private static final SecureRandom RANDOM = new SecureRandom();
	private static final String ORDER_TOKEN_PREFIX = "ord_";
	/** 동시 결제하기로 행 만들기가 겹쳤을 때 준비를 몇 번까지 해 보는가 (D-099) */
	private static final int PREPARE_ATTEMPTS = 3;

	private final PaymentWriter writer;
	private final Point3Client point3Client;
	private final Point3Properties point3Properties;
	private final PaymentPendingAlerter alerter;

	/**
	 * 홀드 만료 시 point3 에 구매자 확정을 물어볼지 (D-063). 만료 배치와 같은 스위치다.
	 * 끄면 이전 동작 — 만료 시각이 지나면 무조건 거절한다.
	 */
	@Value("${moeum.batch.hold-expiry-point3-check:true}")
	private boolean payerCommittedCheck;

	/**
	 * 결제창을 띄울 세션을 만든다 (payment-flow 8~13번).
	 *
	 * 세션 생성이 실패하면 홀드는 그대로 살아 있다 — 사용자가 다시 시도할 수 있어야 하고,
	 * 여기서 재고를 풀면 30분 타이머의 의미가 없어진다.
	 */
	public PaySessionResponse pay(SessionUser user, String sessionToken) {
		PaymentWriter.Prepared prepared = prepare(() -> writer.prepareFirst(user.kakaoId(), sessionToken));

		// 트랜잭션 밖이다. point3 가 느려도 DB 락을 잡지 않는다
		Point3Session session = createSession(prepared);
		// 붙이기 바로 앞에서 본다 — 앞 창이 확정할 틈을 세션 생성 시간만큼 줄인다 (D-094)
		requirePreviousSessionNotCommitted(prepared);

		// 재결제(창을 닫고 다시 누른 경우)면 처음 발급한 토큰이 돌아온다.
		// 동시에 온 다른 요청이 먼저 붙였으면 그 세션이 돌아온다 (D-099)
		PaymentWriter.AttachedSession attached = writer.attachSession(prepared, session, newOrderToken());

		return new PaySessionResponse(attached.sessionId(), attached.orderToken(), attached.amount(),
				point3Properties.clientId(), prepared.payerId());
	}

	/**
	 * 결제창에서 돌아온 뒤 승인을 확정한다 (payment-flow 17~23번).
	 *
	 * <b>브라우저가 successUrl 에 도달했다는 사실은 결제 성공이 아니다</b> (CLAUDE.md 규칙 6).
	 * 그건 "승인을 요청해도 된다" 는 신호일 뿐이고, 성공 판정은 승인 응답의 captured 로만 한다.
	 *
	 * 금액은 여기서 다시 받지 않는다 — 프론트가 보낸 값을 검증 기준으로 쓰지 않는다 (규칙 5).
	 */
	public PaymentResultResponse confirm(SessionUser user, String orderToken, String sessionId, String payerId) {
		return confirm(user, orderToken, sessionId, payerId, PaymentPhase.FIRST);
	}

	/**
	 * 1차금·2차금이 같은 코드를 탄다. phase 만 다르다 (payment-flow 0절).
	 *
	 * 2차금은 홀드 검증과 홀드 확정이 빠질 뿐, 승인 결과를 다루는 규칙은 완전히 같다.
	 */
	public PaymentResultResponse confirm(SessionUser user, String orderToken, String sessionId,
	                                     String payerId, PaymentPhase phase) {
		PaymentWriter.Pending pending;
		try {
			pending = writer.markCapturePending(user.kakaoId(), orderToken, sessionId, phase);
		} catch (BusinessException e) {
			if (e.errorCode() != ErrorCode.HOLD_EXPIRED || phase != PaymentPhase.FIRST || !payerCommittedCheck) {
				throw e;
			}
			pending = retryIfPayerCommitted(user, orderToken, sessionId, e);
		}

		if (pending.alreadyPaid()) {
			// 복귀 페이지를 새로고침했거나 confirm 이 두 번 들어왔다. 승인을 또 부르지 않는다
			return PaymentResultResponse.paid(orderToken);
		}

		if (pending.inProgress()) {
			// 앞선 승인 요청의 결과를 아직 모른다 (D-075). 여기서 또 부르면 앞선 호출과 겹칠 수 있어
			// 대사 배치에 맡긴다. 결과 모름 뒤의 재시도는 배치 주기만큼 늦게 확정된다
			log.info("승인 진행 중이라 다시 부르지 않는다: paymentId={}", pending.paymentId());
			return PaymentResultResponse.pending(orderToken);
		}

		// 여기서부터 CAPTURE_PENDING 이 커밋돼 있다. 서버가 죽어도 대사 배치가 이어받는다
		try {
			Point3Capture capture = point3Client.capture(pending.sessionId());

			if (capture.isCaptured()) {
				try {
					writer.finalizeCapture(pending.paymentId(), PaymentActor.USER);
				} catch (CapturedAfterFailureException e) {
					// 승인 호출 사이에 실패로 내려간 결제다. 돈은 나갔으니 실패라고 답하지 않는다
					alerter.capturedAfterFailure(e.paymentId(), e.sessionId(), PaymentActor.USER);
					return PaymentResultResponse.pending(orderToken);
				} catch (PessimisticLockingFailureException e) {
					// 확정 트랜잭션만 롤백됐다 — 돈은 나갔고 CAPTURE_PENDING 은 커밋돼 있다 (D-083).
					// 확정이 재고 행 · 주문서를 고쳐 쓰다 다른 주문과 부딪히면 교착 · 락 대기 초과로 여기 온다.
					// 실패라고 답하면 안 된다. 결과 모름과 같이 다루고 대사 배치가 PG 에 물어 확정한다
					log.warn("결제 확정 중 잠금 충돌 — 대사 배치에 맡긴다: paymentId={}, cause={}",
							pending.paymentId(), e.getMostSpecificCause().getMessage());
					return PaymentResultResponse.pending(orderToken);
				} catch (CannotCreateTransactionException | DataAccessResourceFailureException e) {
					// 확정 트랜잭션이 DB 커넥션을 얻지 못했거나 도중에 잃었다 (D-092). 몰릴 때 풀 대기(3초)가
					// 넘으면 온다. 잠금 충돌과 같다 — 돈은 나갔고 CAPTURE_PENDING 은 커밋돼 있으니 500 이 아니라
					// 결과 모름으로 답하고 대사 배치가 확정한다
					log.warn("결제 확정 중 DB 커넥션 실패 — 대사 배치에 맡긴다: paymentId={}, cause={}",
							pending.paymentId(), e.getMostSpecificCause().getMessage());
					return PaymentResultResponse.pending(orderToken);
				}
				if (phase == PaymentPhase.FIRST) {
					rememberPayerIdQuietly(pending.paymentId(), payerId);
				}
				return PaymentResultResponse.paid(orderToken);
			}

			if (capture.status().isTerminalFailure()) {
				// point3 가 실패를 확정했다. 되돌려도 안전하다
				return failConfirmed(pending.paymentId(), "승인 실패: " + capture.status(), orderToken);
			}

			// processing. 결과를 모른다 — 되돌리지 않는다
			log.info("승인 진행 중: paymentId={}, status={}", pending.paymentId(), capture.status());
			return PaymentResultResponse.pending(orderToken);

		} catch (Point3FailedException e) {
			if (e.isCredentialRejected()) {
				// 401 · 403. 우리 토큰 · 설정 문제다 (D-082). 승인은 일어나지 않았지만 여기서 실패로
				// 확정하면 구매자가 확정까지 마친 결제를 우리 설정 때문에 죽이고 재고도 넘긴다.
				// CAPTURE_PENDING 을 두면 고친 뒤 대사 배치가 committed 를 보고 승인을 다시 부른다
				log.error("승인 자격증명 거부: paymentId={}, status={} — CAPTURE_PENDING 유지",
						pending.paymentId(), e.status());
				alerter.point3Rejected(pending.paymentId(), e.status());
				return PaymentResultResponse.pending(orderToken);
			}
			// 4xx. point3 가 요청을 받아들이지 않았으므로 승인이 일어났을 가능성이 없다
			log.warn("승인 거부(4xx): paymentId={}, status={}", pending.paymentId(), e.status());
			return failConfirmed(pending.paymentId(), "승인 거부(" + e.status() + ")", orderToken);

		} catch (Point3UncertainException e) {
			// 5xx · 타임아웃. 출금됐을 수 있다 — 홀드도 상태도 건드리지 않는다
			log.error("승인 결과 불명: paymentId={} — 되돌리지 않는다", pending.paymentId());
			return PaymentResultResponse.pending(orderToken);
		}
	}

	/**
	 * 승인이 일어나지 않은 것이 확인된 결제를 실패로 내린다.
	 *
	 * 실패 기록이 DB 커넥션을 얻지 못하면 (D-092) 결제는 CAPTURE_PENDING 으로 남는다. 실패라고 답하면
	 * 기록과 응답이 어긋나고, 500 이면 프론트가 무엇을 보여줄지 모른다. 결과 모름으로 답하면 대사 배치가
	 * point3 에 다시 물어 실패로 내린다 — 복귀 페이지는 그때 실패를 본다.
	 */
	private PaymentResultResponse failConfirmed(Long paymentId, String reason, String orderToken) {
		try {
			writer.failConfirmed(paymentId, reason, PaymentActor.USER);
		} catch (CannotCreateTransactionException | DataAccessResourceFailureException e) {
			log.warn("결제 실패 기록 중 DB 커넥션 실패 — 대사 배치에 맡긴다: paymentId={}, cause={}",
					paymentId, e.getMostSpecificCause().getMessage());
			return PaymentResultResponse.pending(orderToken);
		}
		return PaymentResultResponse.failed(orderToken, "결제가 완료되지 않았습니다.");
	}

	/**
	 * 홀드 만료 시각이 지났어도 구매자가 제때 확정을 마쳤으면 받아 준다 (D-063).
	 *
	 * 결과값이 우리에게 늦게 닿은 것은 구매자 탓이 아니다. point3 가 확정을 보여주고
	 * 홀드가 아직 회수되지 않았을 때만 통과한다 — 이미 풀린 재고로는 승인하지 않는다.
	 *
	 * 여기 오기 전에 소유권과 sessionId 대조는 이미 통과했다 (검증 순서상 홀드가 마지막이다).
	 * point3 를 못 물어보면 원래 거절을 그대로 던진다.
	 */
	private PaymentWriter.Pending retryIfPayerCommitted(SessionUser user, String orderToken, String sessionId,
	                                                    BusinessException holdExpired) {
		Point3SessionStatus status;
		try {
			status = point3Client.getSession(sessionId).status();
		} catch (Point3Exception e) {
			throw holdExpired;
		}
		if (!status.isPayerCommitted()) {
			throw holdExpired;
		}
		log.warn("홀드 만료 후 도착한 확정 — point3 확정 확인, 회수 전이면 승인한다: orderToken={}, status={}",
				orderToken, status);
		return writer.markCapturePending(user.kakaoId(), orderToken, sessionId, PaymentPhase.FIRST, true);
	}

	/**
	 * 확정이 커밋된 뒤 payerId 를 저장한다 (D-084). <b>실패해도 결제 응답은 그대로 PAID 다.</b>
	 *
	 * 같은 구매자의 다른 탭 주문이 회원 행을 쥐고 있으면 기다리지 않고 실패한다.
	 * 값이 비면 2차금에서 본인인증을 한 번 더 할 뿐이라, 결제 응답을 늦추거나 막을 이유가 없다.
	 * payerId 는 로그에 남기지 않는다.
	 */
	private void rememberPayerIdQuietly(Long paymentId, String payerId) {
		try {
			writer.rememberPayerId(paymentId, payerId);
		} catch (RuntimeException e) {
			log.warn("payerId 저장 실패(결제는 확정됐다): paymentId={}, cause={}", paymentId, e.getClass().getSimpleName());
		}
	}

	/** 복귀 페이지가 반복 조회한다. <b>부작용이 없다</b> (D-014) */
	public PaymentResultResponse status(SessionUser user, String orderToken) {
		return writer.readStatus(user.kakaoId(), orderToken, PaymentPhase.FIRST);
	}

	/** 2차금 상태 조회 */
	public PaymentResultResponse secondStatus(SessionUser user, String orderToken) {
		return writer.readStatus(user.kakaoId(), orderToken, PaymentPhase.SECOND);
	}

	/**
	 * 진행 중인 결제 목록 (D-042).
	 *
	 * 새로고침하거나 브라우저를 닫아 orderToken 을 잃은 구매자가 되찾는 경로다.
	 */
	public InProgressOrderResponse inProgress(SessionUser user) {
		return writer.readInProgress(user.kakaoId());
	}

	/**
	 * 2차금 결제 세션을 만든다 (payment-flow 2절).
	 *
	 * 1차금과 달리 홀드 · 배송지 · 환불 계좌를 보지 않고, 대신 <b>모든 주문이 입고됐는지</b>를 본다
	 * ({@link PaymentWriter#prepareSecond}). 주문을 찾는 키도 sessionToken 이 아니라 orderToken 이다.
	 *
	 * 응답의 payerId 는 1차금 확정 때 저장해 둔 값이다. 세션 생성 요청에 넣는 값이 아니라
	 * SDK 의 customerKey 로 쓰이는 값이고(point3-api 6절), 있으면 인증 단계가 준다.
	 */
	public PaySessionResponse paySecond(SessionUser user, String orderToken) {
		PaymentWriter.Prepared prepared = prepare(() -> writer.prepareSecond(user.kakaoId(), orderToken));

		Point3Session session = createSession(prepared);
		requirePreviousSessionNotCommitted(prepared);

		PaymentWriter.AttachedSession attached = writer.attachSession(prepared, session, orderToken);

		return new PaySessionResponse(attached.sessionId(), attached.orderToken(), attached.amount(),
				point3Properties.clientId(), prepared.payerId());
	}

	/** 2차금 승인 확정 */
	public PaymentResultResponse confirmSecond(SessionUser user, String orderToken, String sessionId) {
		return confirm(user, orderToken, sessionId, null, PaymentPhase.SECOND);
	}

	/**
	 * 결제하기가 동시에 두 번 들어오면 둘 다 "payment 행 없음" 을 보고 만들다가 한쪽이
	 * {@code uk_payment_group_phase} 에 걸린다 (D-077). 다른 요청이 행을 만들었다는 뜻이라 <b>다시 준비한다</b> (D-099).
	 * 다시 준비하면 그 행을 찾아 그대로 쓰고, 붙이기 단계에서 먼저 붙은 세션을 같이 받는다.
	 * 셋 이상이 겹치면 유니크 인덱스 대기가 데드락으로 끝날 수도 있어 잠금 실패도 같이 받는다.
	 * 정해 둔 횟수 안에 안 되면 500 이 아니라 {@link ErrorCode#PAYMENT_IN_PROGRESS} 로 알린다.
	 */
	private static PaymentWriter.Prepared prepare(Supplier<PaymentWriter.Prepared> preparing) {
		for (int attempt = 1; ; attempt++) {
			try {
				return preparing.get();
			} catch (DataIntegrityViolationException | PessimisticLockingFailureException e) {
				if (attempt >= PREPARE_ATTEMPTS) {
					log.info("결제하기가 동시에 들어와 늦은 쪽을 막는다: {}", e.getMostSpecificCause().getMessage());
					throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
				}
				log.info("결제하기가 동시에 들어와 다시 준비한다: attempt={}", attempt);
			}
		}
	}

	/**
	 * 붙어 있던 세션을 구매자가 이미 확정했으면 새 세션으로 바꾸지 않는다 (D-094).
	 *
	 * 결제창을 연 채 다른 탭에서 결제하기를 또 누르면, payment 는 아직 CREATED 라 재결제와 구분되지 않는다.
	 * 그대로 바꾸면 구매자가 앞 창에서 확정까지 마쳤어도 그 창의 confirm 이 SESSION_MISMATCH 로 거절되고,
	 * 선제 조회 · 만료 배치도 새 세션만 물어 앞 확정을 놓친다. 돈은 안 나가지만 구매자는 결제를 끝내고 실패를 본다.
	 * 확정된 세션은 앞 창의 confirm 이나 선제 조회(D-091)가 이어서 승인하므로 진행 중으로 답한다.
	 *
	 * identified · initiated 는 막지 않는다. 결제창을 닫고 떠난 사람이 다시 결제할 수 없게 된다.
	 * point3 에 없는 세션(404)이면 확정됐을 수 없으니 바꾼다. 그 밖의 조회 실패는 확정 여부를 모르는 채 바꾸지 않고
	 * 세션 생성 실패와 같이 재시도 가능한 오류로 답한다 — point3 가 안 되면 어차피 세션 생성도 안 된다.
	 *
	 * 새 세션을 만든 <b>뒤</b>, 붙이기 바로 앞에서 부른다. 만들기 전에 보면 세션 생성 호출(수백 ms) 동안 앞 창이
	 * 확정해도 놓친다. 뒤에서 보면 틈이 "조회가 끝나고 붙이기 잠금을 잡을 때까지"(몇 ms)로 준다.
	 * 대가로 앞 창이 이미 확정됐으면 방금 만든 세션은 쓰이지 않고 버려진다 — 결제창을 연 적 없는 세션이라 돈과 무관하고,
	 * 동시 요청에서 진 쪽(D-077)도 이미 그렇게 버린다. 조회를 앞뒤로 두 번 하지 않는 건 재결제마다 point3 호출이 하나 더 붙기 때문이다.
	 *
	 * 그 몇 ms 사이에 앞 창이 확정하는 틈은 남는다. 그때는 이전과 같다(confirm 이 먼저 오면 D-076 이 막는다).
	 */
	private void requirePreviousSessionNotCommitted(PaymentWriter.Prepared prepared) {
		String previous = prepared.sessionIdAtPrepare();
		if (previous == null) {
			return;
		}
		Point3SessionStatus status;
		try {
			status = point3Client.getSession(previous).status();
		} catch (Point3FailedException e) {
			if (e.status() == 404) {
				return;
			}
			log.error("이전 세션 조회 실패 — 새 세션으로 바꾸지 않는다: paymentId={}, status={}",
					prepared.paymentId(), e.status());
			throw new BusinessException(ErrorCode.TEMPORARY_ERROR);
		} catch (Point3Exception e) {
			log.error("이전 세션 조회 실패 — 새 세션으로 바꾸지 않는다: paymentId={}", prepared.paymentId(), e);
			throw new BusinessException(ErrorCode.TEMPORARY_ERROR);
		}
		if (status.isPayerCommitted()) {
			log.info("이전 세션을 구매자가 이미 확정해 새 세션으로 바꾸지 않는다: paymentId={}, status={}",
					prepared.paymentId(), status);
			throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
		}
	}

	/**
	 * 세션 생성 실패는 재시도 가능한 오류로 알린다 (payment-flow 3절 A).
	 *
	 * 구매자는 결제창을 보지 못했으니 돈이 나갔을 수 없다. 홀드도 그대로라 같은 버튼을
	 * 다시 누르면 된다 — 500 으로 내보내면 프론트가 재시도해도 되는지 알 수 없다.
	 */
	private Point3Session createSession(PaymentWriter.Prepared prepared) {
		try {
			return point3Client.createSession(Point3SessionRequest.general(prepared.amount(), prepared.productName(), null));
		} catch (Point3Exception e) {
			log.error("point3 세션 생성 실패: paymentId={}", prepared.paymentId(), e);
			throw new BusinessException(ErrorCode.TEMPORARY_ERROR);
		}
	}

	private static String newOrderToken() {
		byte[] bytes = new byte[18];
		RANDOM.nextBytes(bytes);
		return ORDER_TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}
}
