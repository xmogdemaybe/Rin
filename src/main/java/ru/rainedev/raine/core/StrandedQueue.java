package ru.rainedev.raine.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;

/**
 * Уведомления, которым не досталось ответа: попытки кончились раньше, чем
 * закончился сбой. Долбиться в отказавший эндпоинт бессмысленно, поэтому
 * они ждут здесь и возвращаются в очередь, стоит модели ответить хоть чему.
 */
final class StrandedQueue<T> {

    /** Больше стольких не копить: ответить на все нечем, а разговор уже устарел. */
    static final int STRANDED_LIMIT = 20;

    static final Duration STRANDED_PROBE_CEILING = Duration.ofMinutes(15);

    record Stranded<T>(Notification notification, Instant parkedAt, Instant expiresAt, T turn) {}

    record ProbeFailureOutcome(boolean expired, boolean discarded, Duration nextPause) {}

    private final Object strandedLock = new Object();
    private final Deque<Stranded<T>> stranded = new ArrayDeque<>();
    private Duration strandedProbePause = Duration.ofMinutes(5);
    private Duration strandedTtl = Duration.ofHours(2);
    private Clock clock = Clock.systemUTC();
    private int strandedProbeAttempt;
    private Instant nextStrandedProbeAt;
    private Notification inFlightProbe;
    private boolean inFlightProbeDiscarded;

    /** Пауза перед попыткой: с каждой вдвое длиннее, но не больше потолка. */
    static Duration pauseBeforeAttempt(Duration base, int attempt, Duration ceiling) {
        Duration pause = base;
        for (int doubling = 1; doubling < attempt && pause.compareTo(ceiling) < 0;
                doubling++) {
            Duration longer = pause.multipliedBy(2);
            pause = longer.compareTo(ceiling) > 0 ? ceiling : longer;
        }
        return pause;
    }

    void strandedProbePause(Duration pause) {
        this.strandedProbePause = pause;
    }

    void strandedTtl(Duration ttl) {
        this.strandedTtl = ttl;
    }

    void clock(Clock clock) {
        this.clock = clock;
    }

    /** Сколько так и не дождались ответа — но ещё не забыты. */
    int strandedCount() {
        synchronized (strandedLock) {
            return stranded.size();
        }
    }

    boolean hasStrandedOrProbe() {
        synchronized (strandedLock) {
            return !stranded.isEmpty() || inFlightProbe != null;
        }
    }

    Instant nextStrandedProbeAt() {
        synchronized (strandedLock) {
            return nextStrandedProbeAt;
        }
    }

    void discardMatching(String substring, Runnable discardQueued) {
        synchronized (strandedLock) {
            discardQueued.run();
            stranded.removeIf(entry -> entry.notification().text().contains(substring));
            if (inFlightProbe != null && inFlightProbe.text().contains(substring)) {
                inFlightProbeDiscarded = true;
            }
            if (stranded.isEmpty() && !hasActiveProbeLocked()) {
                resetStrandedBackoffLocked();
            }
        }
    }

    /**
     * Отложить без ответа: ждёт, пока модель снова ответит хоть чему-нибудь.
     * В очереди такому не место — там оно сошло бы за новое и удвоило бы
     * реплику в контексте.
     */
    List<Notification> strand(Notification notification, T turn) {
        Instant now = clock.instant();
        Stranded<T> parked = new Stranded<>(notification, now, now.plus(strandedTtl), turn);
        List<Notification> forgotten = new ArrayList<>();
        synchronized (strandedLock) {
            while (stranded.size() >= STRANDED_LIMIT) {
                forgotten.add(stranded.removeFirst().notification());
            }
            if (stranded.isEmpty() && !hasActiveProbeLocked()) {
                strandedProbeAttempt = 1;
                nextStrandedProbeAt = now.plus(strandedProbePause);
            } else {
                Instant floor = now.plus(pauseBeforeAttempt(strandedProbePause,
                        Math.max(1, strandedProbeAttempt), STRANDED_PROBE_CEILING));
                if (nextStrandedProbeAt == null || nextStrandedProbeAt.isBefore(floor)) {
                    nextStrandedProbeAt = floor;
                }
            }
            stranded.addLast(parked);
        }
        return forgotten;
    }

    /** Эндпоинт ожил — возвращаем в очередь всё, что не досказали. */
    int releaseStranded(Consumer<Notification> enqueue) {
        int count;
        synchronized (strandedLock) {
            count = stranded.size();
            while (!stranded.isEmpty()) {
                enqueue.accept(stranded.removeFirst().notification());
            }
            resetStrandedBackoffLocked();
        }
        return count;
    }

    List<Notification> expireStranded() {
        Instant now = clock.instant();
        List<Notification> expired = new ArrayList<>();
        synchronized (strandedLock) {
            stranded.removeIf(entry -> {
                if (now.isBefore(entry.expiresAt())) {
                    return false;
                }
                expired.add(entry.notification());
                return true;
            });
            if (stranded.isEmpty() && !hasActiveProbeLocked()) {
                resetStrandedBackoffLocked();
            }
        }
        return expired;
    }

    Stranded<T> takeDueStranded() {
        synchronized (strandedLock) {
            if (stranded.isEmpty() || inFlightProbe != null
                    || nextStrandedProbeAt == null
                    || clock.instant().isBefore(nextStrandedProbeAt)) {
                return null;
            }
            Stranded<T> next = stranded.removeFirst();
            inFlightProbe = next.notification();
            inFlightProbeDiscarded = false;
            return next;
        }
    }

    long pollTimeoutMillis(Duration idleCheck) {
        synchronized (strandedLock) {
            if (stranded.isEmpty()) {
                return idleCheck.toMillis();
            }
            Instant target = inFlightProbe == null ? nextStrandedProbeAt : null;
            for (Stranded<T> entry : stranded) {
                if (target == null || entry.expiresAt().isBefore(target)) {
                    target = entry.expiresAt();
                }
            }
            if (target == null) {
                return idleCheck.toMillis();
            }
            Instant now = clock.instant();
            if (!target.isAfter(now)) {
                return 0L;
            }
            if (target.isAfter(now.plus(idleCheck))) {
                return idleCheck.toMillis();
            }
            return Math.max(1L, Duration.between(now, target).toMillis());
        }
    }

    private boolean hasActiveProbeLocked() {
        return inFlightProbe != null && !inFlightProbeDiscarded;
    }

    private void resetStrandedBackoffLocked() {
        strandedProbeAttempt = 0;
        nextStrandedProbeAt = null;
    }

    List<Notification> abandonAllStranded() {
        List<Notification> abandoned = new ArrayList<>();
        synchronized (strandedLock) {
            while (!stranded.isEmpty()) {
                abandoned.add(stranded.removeFirst().notification());
            }
            if (inFlightProbe != null && !inFlightProbeDiscarded) {
                abandoned.add(inFlightProbe);
            }
            inFlightProbe = null;
            inFlightProbeDiscarded = false;
            resetStrandedBackoffLocked();
        }
        return abandoned;
    }

    void finishProbeSuccess() {
        synchronized (strandedLock) {
            inFlightProbe = null;
            inFlightProbeDiscarded = false;
            resetStrandedBackoffLocked();
        }
    }

    void requeueProbeOnInterrupt(Stranded<T> probing) {
        synchronized (strandedLock) {
            boolean discarded = inFlightProbeDiscarded;
            inFlightProbe = null;
            inFlightProbeDiscarded = false;
            if (!discarded) {
                stranded.addFirst(probing);
            }
        }
    }

    ProbeFailureOutcome handleProbeFailure(Stranded<T> probing, T savedTurn, boolean retryable) {
        if (retryable) {
            Instant now = clock.instant();
            boolean expired;
            boolean discarded;
            Duration nextPause = null;
            synchronized (strandedLock) {
                discarded = inFlightProbeDiscarded;
                inFlightProbe = null;
                inFlightProbeDiscarded = false;
                expired = !discarded && !now.isBefore(probing.expiresAt());
                if (!discarded && !expired) {
                    stranded.addFirst(new Stranded<>(probing.notification(), probing.parkedAt(),
                            probing.expiresAt(), savedTurn));
                }
                if (!stranded.isEmpty()) {
                    strandedProbeAttempt++;
                    nextPause = pauseBeforeAttempt(strandedProbePause,
                            strandedProbeAttempt, STRANDED_PROBE_CEILING);
                    nextStrandedProbeAt = now.plus(nextPause);
                } else {
                    resetStrandedBackoffLocked();
                }
            }
            return new ProbeFailureOutcome(expired, discarded, nextPause);
        }
        boolean discarded;
        synchronized (strandedLock) {
            discarded = inFlightProbeDiscarded;
            inFlightProbe = null;
            inFlightProbeDiscarded = false;
            if (stranded.isEmpty()) {
                resetStrandedBackoffLocked();
            }
        }
        return new ProbeFailureOutcome(false, discarded, null);
    }
}
