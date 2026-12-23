package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class StrandedQueueTest {

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-01T00:00:00Z");

        void advance(Duration step) {
            now = now.plus(step);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static StrandedQueue<String> newQueue(MutableClock clock) {
        StrandedQueue<String> queue = new StrandedQueue<>();
        queue.clock(clock);
        queue.strandedProbePause(Duration.ofMinutes(5));
        queue.strandedTtl(Duration.ofHours(2));
        return queue;
    }

    @Test
    void discardMatchingPreservesBackoffWhenUnrelatedProbeIsActiveAndAdvancesLadder() {
        MutableClock clock = new MutableClock();
        Instant t0 = clock.instant();
        StrandedQueue<String> queue = newQueue(clock);

        queue.strand(new Notification("чат А").from(1), "turnA");
        queue.strand(new Notification("чат Б").from(2), "turnB");
        Instant firstDue = t0.plus(Duration.ofMinutes(5));
        assertEquals(firstDue, queue.nextStrandedProbeAt());

        clock.advance(Duration.ofMinutes(5));
        StrandedQueue.Stranded<String> probeA = queue.takeDueStranded();
        assertNotNull(probeA);

        // удаляем чат Б — очередь опустела, но проба чата А ещё в полёте
        queue.discardMatching("чат Б", () -> {});
        assertEquals(0, queue.strandedCount());
        assertEquals(firstDue, queue.nextStrandedProbeAt(),
                "удаление несвязанного элемента не должно сбрасывать nextStrandedProbeAt");

        StrandedQueue.ProbeFailureOutcome outcome = queue.handleProbeFailure(probeA, "turnA", true);
        assertEquals(Duration.ofMinutes(10), outcome.nextPause(),
                "повторный сбой активной пробы должен перейти к шагу 10m, а не сброситься на 5m");
        assertEquals(clock.instant().plus(Duration.ofMinutes(10)), queue.nextStrandedProbeAt());
    }

    @Test
    void requeueProbeOnInterruptKeepsNextProbeTimestampAfterUnrelatedDiscard() {
        MutableClock clock = new MutableClock();
        Instant t0 = clock.instant();
        StrandedQueue<String> queue = newQueue(clock);

        queue.strand(new Notification("чат А").from(1), "turnA");
        queue.strand(new Notification("чат Б").from(2), "turnB");
        Instant firstDue = t0.plus(Duration.ofMinutes(5));

        clock.advance(Duration.ofMinutes(5));
        StrandedQueue.Stranded<String> probeA = queue.takeDueStranded();
        assertNotNull(probeA);

        queue.discardMatching("чат Б", () -> {});
        queue.requeueProbeOnInterrupt(probeA);

        assertEquals(1, queue.strandedCount());
        assertEquals(firstDue, queue.nextStrandedProbeAt(),
                "возврат прерванной пробы должен сохранять ненулевой nextStrandedProbeAt");
    }

    @Test
    void discardMatchingResetsBackoffWhenItAlsoDiscardsActiveProbe() {
        MutableClock clock = new MutableClock();
        StrandedQueue<String> queue = newQueue(clock);

        queue.strand(new Notification("чат А").from(1), "turnA");
        clock.advance(Duration.ofMinutes(5));
        assertNotNull(queue.takeDueStranded());

        queue.discardMatching("чат А", () -> {});
        assertEquals(0, queue.strandedCount());
        assertNull(queue.nextStrandedProbeAt());
    }

    @Test
    void discardMatchingResetsBackoffWhenNoProbeIsActive() {
        MutableClock clock = new MutableClock();
        StrandedQueue<String> queue = newQueue(clock);

        queue.strand(new Notification("чат А").from(1), "turnA");
        assertNotNull(queue.nextStrandedProbeAt());

        queue.discardMatching("чат А", () -> {});
        assertEquals(0, queue.strandedCount());
        assertNull(queue.nextStrandedProbeAt());
    }

    @Test
    void nonRetryableProbeFailureWhenStrandedEmptyClearsNextProbeAt() {
        MutableClock clock = new MutableClock();
        StrandedQueue<String> queue = newQueue(clock);

        queue.strand(new Notification("чат А").from(1), "turnA");
        clock.advance(Duration.ofMinutes(5));
        StrandedQueue.Stranded<String> probeA = queue.takeDueStranded();
        assertNotNull(probeA);
        assertNotNull(queue.nextStrandedProbeAt());

        queue.handleProbeFailure(probeA, "turnA", false);
        assertEquals(0, queue.strandedCount());
        assertNull(queue.nextStrandedProbeAt());
    }

    @Test
    void pollTimeoutMillisReturnsIdleCheckWhenStrandedEmptyAndProbePreservesPastTarget() {
        MutableClock clock = new MutableClock();
        StrandedQueue<String> queue = newQueue(clock);

        queue.strand(new Notification("чат А").from(1), "turnA");
        clock.advance(Duration.ofMinutes(6));
        assertNotNull(queue.takeDueStranded());
        assertEquals(0, queue.strandedCount());
        assertNotNull(queue.nextStrandedProbeAt());

        Duration idleCheck = Duration.ofMillis(250);
        assertEquals(idleCheck.toMillis(), queue.pollTimeoutMillis(idleCheck),
                "при пустой очереди и активной пробе нельзя крутиться с таймаутом 0");
    }

    @Test
    void strandWhileActiveProbeInFlightDoesNotResetAttempt() {
        MutableClock clock = new MutableClock();
        StrandedQueue<String> queue = newQueue(clock);

        queue.strand(new Notification("чат А").from(1), "turnA");
        clock.advance(Duration.ofMinutes(5));
        StrandedQueue.Stranded<String> firstProbe = queue.takeDueStranded();
        assertNotNull(firstProbe);
        assertEquals(Duration.ofMinutes(10), queue.handleProbeFailure(firstProbe, "turnA", true).nextPause());

        clock.advance(Duration.ofMinutes(10));
        StrandedQueue.Stranded<String> secondProbe = queue.takeDueStranded();
        assertNotNull(secondProbe);

        // пока вторая проба чата А в полёте, приходит чат Б — счётчик попыток не должен сбрасываться на 1
        queue.strand(new Notification("чат Б").from(2), "turnB");
        StrandedQueue.ProbeFailureOutcome outcome = queue.handleProbeFailure(secondProbe, "turnA", true);
        assertEquals(Duration.ofMinutes(15), outcome.nextPause());
    }

    @Test
    void expireStrandedPreservesBackoffWhenActiveProbeIsInFlight() {
        MutableClock clock = new MutableClock();
        StrandedQueue<String> queue = newQueue(clock);

        queue.strand(new Notification("чат А").from(1), "turnA");
        clock.advance(Duration.ofMinutes(5));
        StrandedQueue.Stranded<String> probeA = queue.takeDueStranded();
        assertNotNull(probeA);

        // чат Б с коротким TTL протухает, но проба чата А ещё активна и не истекла
        queue.strandedTtl(Duration.ofMinutes(10));
        queue.strand(new Notification("чат Б").from(2), "turnB");

        clock.advance(Duration.ofMinutes(11));
        assertEquals(1, queue.expireStranded().size());
        assertEquals(0, queue.strandedCount());
        assertNotNull(queue.nextStrandedProbeAt());

        StrandedQueue.ProbeFailureOutcome outcome = queue.handleProbeFailure(probeA, "turnA", true);
        assertEquals(Duration.ofMinutes(10), outcome.nextPause());
    }
}
