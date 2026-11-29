package store.moeum.moeum.payment.domain;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * 결과값이 안 온 결제를 point3 에 언제 물을지 (D-091 · D-093).
 *
 * <b>처음은 세션을 붙이고 30초 뒤다.</b> point3 승인은 구매자가 확정한 당일 자정(KST)까지만 된다.
 * 그래서 첫 조회를 늦출수록 자정 직전 확정 건이 기한을 넘길 수 있다. 30초 전에 정상 confirm 이 오면
 * {@code CAPTURE_PENDING} 이 되어 대상에서 빠지므로, 정상 결제에는 point3 호출이 늘지 않는다.
 *
 * <b>세션을 붙이고 30분 동안은 30초마다 묻는다 (D-093).</b> 간격을 벌리면 결제창에서 늦게 확정한 구매자가
 * 다음 조회까지 몇 분을 로딩 화면에서 기다린다. 30분은 1차금 홀드 시간이다 — 결제창에 머무는 구매자 대부분이
 * 이 안에 끝내고, 1차금은 홀드가 회수되면 대상에서 빠진다. 30분은 횟수로 센다(30초 × 60번).
 * 세션을 붙인 시각을 따로 저장하지 않으려는 것이다.
 *
 * <b>그 뒤로는 10분마다 묻는다.</b> 남는 건 주로 2차금(홀드가 없다)과 결제창을 떠난 구매자다.
 * 10분보다 벌리지 않는 이유는 승인 기한이 있어서다. 더 벌리면 자정 직전 건을 놓친다.
 *
 * <b>200번 물으면 그만둔다.</b> 대략 하루다. 그때까지 point3 가 확정도 만료도 알려 주지 않은 세션이면,
 * 확정됐더라도 이미 승인 기한이 지났다.
 */
public final class SessionCheckSchedule {

	public static final Duration FIRST_DELAY = Duration.ofSeconds(30);

	/** 처음 30분의 간격. 배치 주기와 같다 */
	static final Duration FAST_INTERVAL = Duration.ofSeconds(30);

	/** 30초 간격으로 묻는 횟수. 첫 조회를 포함해 세션을 붙이고 30분까지다 */
	static final int FAST_CHECKS = 60;

	static final Duration SLOW_INTERVAL = Duration.ofMinutes(10);

	public static final int MAX_CHECKS = 200;

	private SessionCheckSchedule() {
	}

	/** 세션을 붙인 직후의 첫 조회 시각 */
	public static LocalDateTime first(LocalDateTime now) {
		return now.plus(FIRST_DELAY);
	}

	/**
	 * 이번에 묻고 난 뒤의 다음 조회 시각.
	 *
	 * @param checksBefore 이번 조회 전까지 물어본 횟수
	 * @return 더 묻지 않으면 null
	 */
	public static LocalDateTime next(LocalDateTime now, int checksBefore) {
		if (checksBefore + 1 >= MAX_CHECKS) {
			return null;
		}
		return now.plus(interval(checksBefore));
	}

	/** 이번이 30초 간격 구간의 마지막 조회(60번째)가 아니면 30초, 그 뒤로는 10분 */
	static Duration interval(int checksBefore) {
		return checksBefore + 1 < FAST_CHECKS ? FAST_INTERVAL : SLOW_INTERVAL;
	}
}
