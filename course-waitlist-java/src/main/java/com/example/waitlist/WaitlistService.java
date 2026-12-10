package com.example.waitlist;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Enrollment, drop, and FIFO waitlist promotion for one course offering.
 *
 * <p>Concurrency: every public method holds one {@link ReentrantLock} for its whole
 * state transition, so a drop and the promotions it triggers are never observed
 * half-done. This protects a single process only.
 *
 * <p>Waitlist policy (skip-and-retain): when a seat is free, the queue is walked in
 * join order and the first learner who is eligible at that moment is promoted.
 * Ineligible learners are passed over and keep their position.
 */
public class WaitlistService {

    private final int capacity;
    private final Set<String> prerequisites;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Set<String>> completed = new HashMap<>();
    private final Set<String> enrolled = new HashSet<>();
    private final List<String> waitlist = new ArrayList<>(); // list index == join order (FIFO)

    public WaitlistService(int capacity, Collection<String> prerequisites) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be at least 1");
        }
        this.capacity = capacity;
        this.prerequisites = Set.copyOf(prerequisites);
    }

    // ------------------------------------------------------------------
    // Administration. Misuse throws IllegalArgumentException.
    // ------------------------------------------------------------------

    public void registerLearner(String learnerId, Collection<String> completedCourses) {
        requireValidId(learnerId);
        lock.lock();
        try {
            if (completed.containsKey(learnerId)) {
                throw new IllegalArgumentException("learner already registered: " + learnerId);
            }
            completed.put(learnerId, Set.copyOf(completedCourses));
        } finally {
            lock.unlock();
        }
    }

    /** Adds a completed course. May promote waiters if a seat is free. */
    public List<String> recordCompletion(String learnerId, String courseId) {
        Objects.requireNonNull(courseId, "courseId");
        lock.lock();
        try {
            requireRegistered(learnerId);
            Set<String> courses = new HashSet<>(completed.get(learnerId));
            courses.add(courseId);
            completed.put(learnerId, Set.copyOf(courses));
            return fillSeats();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes a completed course, for example after a grade correction. Does not
     * remove an already-enrolled learner. A waitlisted learner who becomes ineligible
     * is skipped at promotion time and keeps their place.
     */
    public void revokeCompletion(String learnerId, String courseId) {
        Objects.requireNonNull(courseId, "courseId");
        lock.lock();
        try {
            requireRegistered(learnerId);
            Set<String> courses = new HashSet<>(completed.get(learnerId));
            courses.remove(courseId);
            completed.put(learnerId, Set.copyOf(courses));
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------
    // Learner requests. Outcomes are returned as Result values.
    // ------------------------------------------------------------------

    public Result enroll(String learnerId) {
        if (!isValidId(learnerId)) {
            return new Result(Status.INVALID_REQUEST, learnerId);
        }
        lock.lock();
        try {
            if (!completed.containsKey(learnerId)) {
                return new Result(Status.INVALID_REQUEST, learnerId);
            }
            if (enrolled.contains(learnerId)) {
                return new Result(Status.ALREADY_ENROLLED, learnerId);
            }
            if (waitlist.contains(learnerId)) {
                return new Result(Status.ALREADY_WAITLISTED, learnerId);
            }
            if (!eligible(learnerId)) {
                return new Result(Status.NOT_ELIGIBLE, learnerId);
            }
            // Fill free seats from the queue first, so a newcomer never takes a seat
            // ahead of an eligible waiter. Under the invariant this is a no-op.
            List<String> promoted = fillSeats();
            if (freeSeats() > 0) {
                enrolled.add(learnerId);
                return new Result(Status.ENROLLED, learnerId, promoted);
            }
            waitlist.add(learnerId);
            return new Result(Status.WAITLISTED, learnerId, promoted);
        } finally {
            lock.unlock();
        }
    }

    public Result drop(String learnerId) {
        if (!isValidId(learnerId)) {
            return new Result(Status.INVALID_REQUEST, learnerId);
        }
        lock.lock();
        try {
            if (enrolled.remove(learnerId)) {
                return new Result(Status.DROPPED, learnerId, fillSeats());
            }
            if (waitlist.remove(learnerId)) { // String overload: removes by value, not index
                return new Result(Status.LEFT_WAITLIST, learnerId);
            }
            return new Result(Status.NOT_ENROLLED, learnerId);
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------
    // Queries. Return immutable copies, so callers cannot change internal state.
    // ------------------------------------------------------------------

    public Set<String> enrolled() {
        lock.lock();
        try {
            return Set.copyOf(enrolled);
        } finally {
            lock.unlock();
        }
    }

    public List<String> waitlist() {
        lock.lock();
        try {
            return List.copyOf(waitlist);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Package-private so tests can override it to widen race windows. Production code
     * never overrides it.
     */
    int freeSeats() {
        lock.lock();
        try {
            return capacity - enrolled.size();
        } finally {
            lock.unlock();
        }
    }

    /** Throws IllegalStateException if any state invariant is violated. */
    public void checkInvariants() {
        lock.lock();
        try {
            check(enrolled.size() <= capacity, "enrollment exceeds capacity");
            check(new HashSet<>(waitlist).size() == waitlist.size(), "duplicate waitlist entry");
            check(Collections.disjoint(enrolled, waitlist),
                    "learner is both enrolled and waitlisted");
            Set<String> registered = completed.keySet();
            check(registered.containsAll(enrolled) && registered.containsAll(waitlist),
                    "unregistered learner in state");
            if (freeSeats() > 0) {
                check(waitlist.stream().noneMatch(this::eligible),
                        "free seat while an eligible learner waits");
            }
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------
    // Internals. Callers must hold the lock.
    // ------------------------------------------------------------------

    private boolean eligible(String learnerId) {
        return completed.get(learnerId).containsAll(prerequisites);
    }

    /** Promotes eligible waiters in FIFO order while seats are free. */
    private List<String> fillSeats() {
        List<String> promoted = new ArrayList<>();
        while (freeSeats() > 0) {
            int index = firstEligibleIndex();
            if (index < 0) {
                break; // no eligible waiter; the rest keep their place
            }
            String learnerId = waitlist.remove(index); // int index: removes by position
            enrolled.add(learnerId);
            promoted.add(learnerId);
        }
        return List.copyOf(promoted);
    }

    private int firstEligibleIndex() {
        for (int i = 0; i < waitlist.size(); i++) {
            if (eligible(waitlist.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private void requireRegistered(String learnerId) {
        if (!completed.containsKey(learnerId)) {
            throw new IllegalArgumentException("unknown learner: " + learnerId);
        }
    }

    private static boolean isValidId(String learnerId) {
        return learnerId != null && !learnerId.isBlank();
    }

    private static void requireValidId(String learnerId) {
        if (!isValidId(learnerId)) {
            throw new IllegalArgumentException("learnerId must be a non-blank string");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
