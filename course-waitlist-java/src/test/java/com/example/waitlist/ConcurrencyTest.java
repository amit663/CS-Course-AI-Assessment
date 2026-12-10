package com.example.waitlist;

import static com.example.waitlist.WaitlistServiceTest.ELIGIBLE;
import static com.example.waitlist.WaitlistServiceTest.PREREQ;
import static com.example.waitlist.WaitlistServiceTest.add;
import static com.example.waitlist.WaitlistServiceTest.make;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** AC6: concurrent requests must never break capacity or queue invariants. */
class ConcurrencyTest {

    /**
     * Runs {@code threads} tasks released at the same instant and returns their results.
     * A start latch makes them race rather than run one after another.
     */
    static <T> List<T> runConcurrently(int threads, IntFunction<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int index = i;
                Callable<T> work = () -> {
                    start.await();
                    return task.apply(index);
                };
                futures.add(pool.submit(work));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(10, TimeUnit.SECONDS)); // rethrows worker exceptions
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("many threads competing for the last seat produce exactly one winner")
    void concurrentRequestsForLastSeatHaveOneWinner() throws Exception {
        WaitlistService svc = make(1);
        List<String> learners = IntStream.range(0, 30).mapToObj(i -> "l" + i).toList();
        for (String learner : learners) {
            svc.registerLearner(learner, ELIGIBLE);
        }
        List<Status> results = runConcurrently(30, i -> svc.enroll(learners.get(i)).status());
        assertEquals(1, Collections.frequency(results, Status.ENROLLED));
        assertEquals(29, Collections.frequency(results, Status.WAITLISTED));
        assertEquals(1, svc.enrolled().size());
        assertEquals(29, svc.waitlist().size());
        svc.checkInvariants();
    }

    @Test
    @DisplayName("concurrent enrollment never exceeds capacity")
    void concurrentEnrollmentNeverExceedsCapacity() throws Exception {
        WaitlistService svc = make(10);
        List<String> learners = IntStream.range(0, 60).mapToObj(i -> "l" + i).toList();
        for (String learner : learners) {
            svc.registerLearner(learner, ELIGIBLE);
        }
        List<Status> results = runConcurrently(60, i -> svc.enroll(learners.get(i)).status());
        assertEquals(10, Collections.frequency(results, Status.ENROLLED));
        assertEquals(50, Collections.frequency(results, Status.WAITLISTED));
        svc.checkInvariants();
    }

    @Test
    @DisplayName("mixed concurrent enroll, drop, revoke, and complete preserve invariants")
    void mixedOperationsPreserveInvariants() throws Exception {
        WaitlistService svc = make(5);
        List<String> learners = IntStream.range(0, 40).mapToObj(i -> "l" + i).toList();
        for (String learner : learners) {
            svc.registerLearner(learner, ELIGIBLE);
        }
        List<Integer> opCounts = runConcurrently(8, index -> {
            Random rng = new Random(index); // deterministic per thread
            int ops = 0;
            for (int step = 0; step < 300; step++) {
                String learner = learners.get(rng.nextInt(learners.size()));
                double choice = rng.nextDouble();
                if (choice < 0.45) {
                    svc.enroll(learner);
                } else if (choice < 0.85) {
                    svc.drop(learner);
                } else if (choice < 0.93) {
                    svc.revokeCompletion(learner, PREREQ);
                } else {
                    svc.recordCompletion(learner, PREREQ);
                }
                ops++;
            }
            return ops;
        });
        assertTrue(opCounts.stream().allMatch(n -> n == 300));
        svc.checkInvariants();
        assertTrue(svc.enrolled().size() <= 5);
    }

    /**
     * Deterministic race. Thread A is paused between its seat check and its write.
     * Thread B tries to enroll during the pause. With the lock, B waits and only one
     * learner enrolls. Without it, both would take the last seat.
     */
    @Test
    @DisplayName("last-seat race is serialized (thread B cannot slip into A's window)")
    void lastSeatRaceIsSerializedDeterministically() throws Exception {
        CountDownLatch aChecked = new CountDownLatch(1);
        CountDownLatch bFinished = new CountDownLatch(1);
        AtomicInteger aSeatChecks = new AtomicInteger();

        WaitlistService svc = new WaitlistService(1, List.of(PREREQ)) {
            @Override
            int freeSeats() {
                int value = super.freeSeats(); // read first, then pause: the race window
                if ("A".equals(Thread.currentThread().getName())
                        && aSeatChecks.incrementAndGet() == 2) {
                    // Call 2 is the check inside enroll(), after fillSeats() has run.
                    aChecked.countDown();
                    pauseUpTo(bFinished, 500);
                }
                return value;
            }
        };
        add(svc, "a", "b");

        AtomicReference<Status> outcomeA = new AtomicReference<>();
        AtomicReference<Status> outcomeB = new AtomicReference<>();
        Thread threadA = new Thread(() -> outcomeA.set(svc.enroll("a").status()), "A");
        Thread threadB = new Thread(() -> {
            awaitQuietly(aChecked);
            outcomeB.set(svc.enroll("b").status());
            bFinished.countDown();
        }, "B");

        threadA.start();
        threadB.start();
        threadA.join(5_000);
        threadB.join(5_000);

        assertEquals(1, List.of(outcomeA.get(), outcomeB.get()).stream()
                .filter(s -> s == Status.ENROLLED).count());
        assertEquals(1, List.of(outcomeA.get(), outcomeB.get()).stream()
                .filter(s -> s == Status.WAITLISTED).count());
        assertEquals(1, svc.enrolled().size());
        svc.checkInvariants();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        pauseUpTo(latch, 2_000);
    }

    private static void pauseUpTo(CountDownLatch latch, long millis) {
        try {
            latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
