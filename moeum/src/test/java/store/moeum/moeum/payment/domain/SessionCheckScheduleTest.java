package store.moeum.moeum.payment.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class SessionCheckScheduleTest {

	private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 28, 23, 50);

	@Test
	@DisplayName("첫_조회는_세션을_붙이고_30초_뒤다")
	void 첫_조회() {
		assertThat(SessionCheckSchedule.first(NOW)).isEqualTo(NOW.plusSeconds(30));
	}

	@Test
	@DisplayName("세션을_붙이고_30분까지는_30초_간격이고_그_뒤는_10분이다")
	void 간격() {
		assertThat(SessionCheckSchedule.interval(0)).isEqualTo(Duration.ofSeconds(30));
		assertThat(SessionCheckSchedule.interval(1)).isEqualTo(Duration.ofSeconds(30));
		assertThat(SessionCheckSchedule.interval(58)).isEqualTo(Duration.ofSeconds(30));
		assertThat(SessionCheckSchedule.interval(59)).isEqualTo(Duration.ofMinutes(10));
		assertThat(SessionCheckSchedule.interval(150)).isEqualTo(Duration.ofMinutes(10));
	}

	@Test
	@DisplayName("30초_간격의_마지막_조회는_세션을_붙이고_정확히_30분_뒤다")
	void 빠른_구간_길이() {
		Duration at = SessionCheckSchedule.FIRST_DELAY;
		int checks = 0;
		while (SessionCheckSchedule.interval(checks).equals(Duration.ofSeconds(30))) {
			at = at.plus(SessionCheckSchedule.interval(checks));
			checks++;
		}
		assertThat(at).isEqualTo(Duration.ofMinutes(30));
		assertThat(checks + 1).isEqualTo(60);
	}

	@Test
	@DisplayName("상한_횟수에_닿으면_다음_차례가_없다")
	void 상한() {
		assertThat(SessionCheckSchedule.next(NOW, SessionCheckSchedule.MAX_CHECKS - 2)).isNotNull();
		assertThat(SessionCheckSchedule.next(NOW, SessionCheckSchedule.MAX_CHECKS - 1)).isNull();
	}

	@Test
	@DisplayName("상한까지_물으면_대략_하루다")
	void 상한_기간() {
		Duration total = SessionCheckSchedule.FIRST_DELAY;
		for (int checks = 0; checks < SessionCheckSchedule.MAX_CHECKS - 1; checks++) {
			total = total.plus(SessionCheckSchedule.interval(checks));
		}
		assertThat(total).isBetween(Duration.ofHours(23), Duration.ofHours(26));
	}
}
