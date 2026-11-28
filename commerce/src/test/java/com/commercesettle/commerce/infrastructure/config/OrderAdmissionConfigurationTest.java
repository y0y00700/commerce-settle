package com.commercesettle.commerce.infrastructure.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.commercesettle.commerce.domain.model.OrderAdmissionState;
import com.commercesettle.commerce.domain.model.OrderAdmissionState.Key;
import com.commercesettle.commerce.domain.model.OrderAdmissionState.Sample;
import com.commercesettle.commerce.domain.model.OrderAdmissionState.Signal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OrderAdmissionConfigurationTest {
  private static final Instant NOW = Instant.parse("2026-11-29T01:00:00Z");
  private static final Key PAYOUT_DUE_AGE = new Key(Signal.DUE_AGE, "settlement.payout_jobs");
  private static final Key PAYOUT_QUEUE_SIZE = new Key(Signal.QUEUE_SIZE, "settlement.payout_jobs");

  @Test
  @DisplayName("필수 관측에서 지급 작업을 빼고 Settlement의 Outbox·Inbox·lag는 남긴다")
  void excludesPayoutJobsFromRequiredSignals() {
    var required = OrderAdmissionConfiguration.requiredSignals();

    assertThat(required).doesNotContain(PAYOUT_DUE_AGE, PAYOUT_QUEUE_SIZE);
    assertThat(required)
        .containsExactlyInAnyOrder(
            new Key(Signal.LAG, "commerce.v1"),
            new Key(Signal.LAG, "payment.v1"),
            new Key(Signal.LAG, "settlement.v1"),
            new Key(Signal.QUEUE_SIZE, "commerce.outbox"),
            new Key(Signal.DUE_AGE, "commerce.outbox"),
            new Key(Signal.QUEUE_SIZE, "commerce.inbox"),
            new Key(Signal.DUE_AGE, "commerce.inbox"),
            new Key(Signal.QUEUE_SIZE, "payment.outbox"),
            new Key(Signal.DUE_AGE, "payment.outbox"),
            new Key(Signal.QUEUE_SIZE, "payment.inbox"),
            new Key(Signal.DUE_AGE, "payment.inbox"),
            new Key(Signal.QUEUE_SIZE, "payment.payment_jobs"),
            new Key(Signal.DUE_AGE, "payment.payment_jobs"),
            new Key(Signal.QUEUE_SIZE, "settlement.outbox"),
            new Key(Signal.DUE_AGE, "settlement.outbox"),
            new Key(Signal.QUEUE_SIZE, "settlement.inbox"),
            new Key(Signal.DUE_AGE, "settlement.inbox"),
            new Key(Signal.STORAGE, "kafka"),
            new Key(Signal.STORAGE, "postgres"));
  }

  @Test
  @DisplayName("지급 작업 건수·도래 지연이 중단 경계를 넘어도 접수를 열고 열린 접수를 닫지 않는다")
  void payoutBacklogDoesNotCloseOrBlockAdmission() {
    var state = new OrderAdmissionState(OrderAdmissionConfiguration.requiredSignals());

    for (int second : new int[] {0, 30, 60})
      state.observe(healthyWithPayoutDueAge(65, second), at(second));
    assertThat(state.evaluate(at(60)).open()).isTrue();

    var change = state.observe(healthyWithPayoutDueAge(3_600, 75), at(75));
    assertThat(change).isNull();
    assertThat(state.evaluate(at(75)).open()).isTrue();
  }

  @Test
  @DisplayName("남은 Settlement Inbox 도래 지연은 여전히 접수를 닫는다")
  void settlementInboxStillClosesAdmission() {
    var state = new OrderAdmissionState(OrderAdmissionConfiguration.requiredSignals());
    for (int second : new int[] {0, 30, 60})
      state.observe(healthyWithPayoutDueAge(0, second), at(second));
    assertThat(state.evaluate(at(60)).open()).isTrue();

    var samples = new ArrayList<>(healthyWithPayoutDueAge(0, 75));
    samples.add(new Sample(new Key(Signal.DUE_AGE, "settlement.inbox"), 60, at(75)));
    var change = state.observe(samples, at(75));

    assertThat(change.reason()).isEqualTo(OrderAdmissionState.Reason.THRESHOLD_EXCEEDED);
    assertThat(change.key()).isEqualTo(new Key(Signal.DUE_AGE, "settlement.inbox"));
    assertThat(state.evaluate(at(75)).open()).isFalse();
  }

  private static List<Sample> healthyWithPayoutDueAge(double payoutDueAge, int second) {
    var samples = new ArrayList<Sample>();
    for (Key key : OrderAdmissionConfiguration.requiredSignals())
      samples.add(new Sample(key, 0, at(second)));
    samples.add(new Sample(PAYOUT_DUE_AGE, payoutDueAge, at(second)));
    samples.add(new Sample(PAYOUT_QUEUE_SIZE, 200_000, at(second)));
    return samples;
  }

  private static Instant at(int second) {
    return NOW.plusSeconds(second);
  }
}
