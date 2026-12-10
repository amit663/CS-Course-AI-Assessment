package com.example.waitlist;

import static com.example.waitlist.Status.ALREADY_ENROLLED;
import static com.example.waitlist.Status.ALREADY_WAITLISTED;
import static com.example.waitlist.Status.DROPPED;
import static com.example.waitlist.Status.ENROLLED;
import static com.example.waitlist.Status.INVALID_REQUEST;
import static com.example.waitlist.Status.LEFT_WAITLIST;
import static com.example.waitlist.Status.NOT_ELIGIBLE;
import static com.example.waitlist.Status.NOT_ENROLLED;
import static com.example.waitlist.Status.WAITLISTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Acceptance-criteria tests for a single offering. Mirrors the Python suite. */
class WaitlistServiceTest {

    static final String PREREQ = "INTRO";
    static final List<String> ELIGIBLE = List.of(PREREQ);

    static WaitlistService make(int capacity) {
        return new WaitlistService(capacity, List.of(PREREQ));
    }

    static void add(WaitlistService svc, String... learners) {
        for (String learner : learners) {
            svc.registerLearner(learner, ELIGIBLE);
        }
    }

    // AC1: available capacity

    @Test
    @DisplayName("enrolls when capacity is available")
    void enrollsWhenCapacityAvailable() {
        WaitlistService svc = make(2);
        add(svc, "a");
        assertEquals(ENROLLED, svc.enroll("a").status());
        assertEquals(Set.of("a"), svc.enrolled());
        assertEquals(1, svc.freeSeats());
        svc.checkInvariants();
    }

    @Test
    @DisplayName("filling the last seat leaves no free seats")
    void lastSeatFillsCourse() {
        WaitlistService svc = make(2);
        add(svc, "a", "b");
        assertEquals(ENROLLED, svc.enroll("a").status());
        assertEquals(ENROLLED, svc.enroll("b").status());
        assertEquals(0, svc.freeSeats());
        svc.checkInvariants();
    }

    // AC2: full capacity, waitlist once, no duplicates

    @Test
    @DisplayName("eligible learner is waitlisted exactly once when the course is full")
    void fullCourseWaitlistsEligibleLearnerOnce() {
        WaitlistService svc = make(2);
        add(svc, "a", "b", "c");
        svc.enroll("a");
        svc.enroll("b");
        assertEquals(WAITLISTED, svc.enroll("c").status());
        assertEquals(ALREADY_WAITLISTED, svc.enroll("c").status());
        assertEquals(List.of("c"), svc.waitlist());
        svc.checkInvariants();
    }

    @Test
    @DisplayName("duplicate enroll creates no extra record")
    void duplicateEnrollCreatesNoRecord() {
        WaitlistService svc = make(2);
        add(svc, "a", "b");
        svc.enroll("a");
        assertEquals(ALREADY_ENROLLED, svc.enroll("a").status());
        assertEquals(Set.of("a"), svc.enrolled());
        assertEquals(1, svc.freeSeats());
        svc.checkInvariants();
    }

    // AC3: FIFO promotion

    @Test
    @DisplayName("drop promotes the earliest waitlisted learner")
    void fifoPromotionOnDrop() {
        WaitlistService svc = make(1);
        add(svc, "a", "b", "c");
        svc.enroll("a");
        svc.enroll("b");
        svc.enroll("c");
        Result result = svc.drop("a");
        assertEquals(DROPPED, result.status());
        assertEquals(List.of("b"), result.promoted());
        assertEquals(Set.of("b"), svc.enrolled());
        assertEquals(List.of("c"), svc.waitlist());
        svc.checkInvariants();
    }

    @Test
    @DisplayName("a learner who rejoins goes to the back of the queue")
    void rejoiningLearnerGoesToBackOfQueue() {
        WaitlistService svc = make(1);
        add(svc, "x", "a", "b");
        svc.enroll("x");
        svc.enroll("a");
        svc.enroll("b");
        svc.drop("a"); // leaves the waitlist
        assertEquals(WAITLISTED, svc.enroll("a").status());
        assertEquals(List.of("b", "a"), svc.waitlist());
    }

    // AC4: prerequisite failure and skip-and-retain policy

    @Test
    @DisplayName("ineligible learner is rejected on enroll and not waitlisted")
    void ineligibleRejectedOnEnrollAndNotWaitlisted() {
        WaitlistService svc = make(1);
        svc.registerLearner("a", List.of());
        assertEquals(NOT_ELIGIBLE, svc.enroll("a").status());
        assertEquals(Set.of(), svc.enrolled());
        assertEquals(List.of(), svc.waitlist());
        svc.checkInvariants();
    }

    @Test
    @DisplayName("ineligible learner at the front is skipped and keeps their place")
    void ineligibleFrontOfQueueIsSkippedAndRetained() {
        WaitlistService svc = make(1);
        add(svc, "x", "a", "b");
        svc.enroll("x");
        svc.enroll("a");                  // eligible at join
        svc.enroll("b");
        svc.revokeCompletion("a", PREREQ); // a becomes ineligible while waiting

        Result result = svc.drop("x");
        assertEquals(DROPPED, result.status());
        assertEquals(List.of("b"), result.promoted()); // a skipped, b promoted
        assertEquals(Set.of("b"), svc.enrolled());
        assertEquals(List.of("a"), svc.waitlist());    // a keeps its place
        svc.checkInvariants();
    }

    @Test
    @DisplayName("skipped learner is promoted once eligible again and a seat is free")
    void skippedLearnerPromotedOnceEligibleAgain() {
        WaitlistService svc = make(1);
        add(svc, "x", "a");
        svc.enroll("x");
        svc.enroll("a");
        svc.revokeCompletion("a", PREREQ);
        assertEquals(List.of(), svc.drop("x").promoted()); // a ineligible: seat stays empty
        assertEquals(1, svc.freeSeats());
        assertEquals(List.of("a"), svc.waitlist());

        List<String> promoted = svc.recordCompletion("a", PREREQ);
        assertEquals(List.of("a"), promoted);
        assertEquals(Set.of("a"), svc.enrolled());
        svc.checkInvariants();
    }

    @Test
    @DisplayName("newcomer takes a free seat when every waiter is ineligible")
    void newcomerEnrollsIntoFreeSeatWhenAllWaitersIneligible() {
        WaitlistService svc = make(1);
        add(svc, "x", "a", "b");
        svc.enroll("x");
        svc.enroll("a");
        svc.revokeCompletion("a", PREREQ);
        svc.drop("x"); // seat free; a skipped
        assertEquals(ENROLLED, svc.enroll("b").status());
        assertEquals(List.of("a"), svc.waitlist());
        svc.checkInvariants();
    }

    // AC5: invalid and repeated drops; invalid requests

    @Test
    @DisplayName("drop of a never-enrolled learner returns NOT_ENROLLED")
    void dropNeverEnrolledReturnsNotEnrolled() {
        WaitlistService svc = make(2);
        add(svc, "a");
        assertEquals(NOT_ENROLLED, svc.drop("a").status());
        assertEquals(2, svc.freeSeats());
        svc.checkInvariants();
    }

    @Test
    @DisplayName("repeated drop changes neither capacity nor queue")
    void repeatedDropDoesNotChangeCapacityOrQueue() {
        WaitlistService svc = make(1);
        add(svc, "a", "b", "c");
        svc.enroll("a");
        svc.enroll("b");
        svc.enroll("c");
        assertEquals(List.of("b"), svc.drop("a").promoted());
        assertEquals(NOT_ENROLLED, svc.drop("a").status());
        assertEquals(Set.of("b"), svc.enrolled());
        assertEquals(List.of("c"), svc.waitlist());
        assertEquals(0, svc.freeSeats());
        svc.checkInvariants();
    }

    @Test
    @DisplayName("drop of an unknown learner returns NOT_ENROLLED")
    void unknownLearnerDropReturnsNotEnrolled() {
        WaitlistService svc = make(1);
        assertEquals(NOT_ENROLLED, svc.drop("ghost").status());
        svc.checkInvariants();
    }

    @Test
    @DisplayName("dropping from the waitlist removes the entry without promoting anyone")
    void dropFromWaitlistLeavesQueueWithoutPromotion() {
        WaitlistService svc = make(1);
        add(svc, "x", "a", "b");
        svc.enroll("x");
        svc.enroll("a");
        svc.enroll("b");
        Result result = svc.drop("a");
        assertEquals(LEFT_WAITLIST, result.status());
        assertEquals(List.of(), result.promoted());
        assertEquals(Set.of("x"), svc.enrolled());
        assertEquals(List.of("b"), svc.waitlist());
        svc.checkInvariants();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    @DisplayName("blank or null learner ID returns INVALID_REQUEST without changing state")
    void invalidLearnerIdReturnsInvalidRequest(String badId) {
        WaitlistService svc = make(1);
        add(svc, "a");
        assertEquals(INVALID_REQUEST, svc.enroll(badId).status());
        assertEquals(INVALID_REQUEST, svc.drop(badId).status());
        assertEquals(Set.of(), svc.enrolled());
        svc.checkInvariants();
    }

    @Test
    @DisplayName("enrolling an unregistered learner returns INVALID_REQUEST")
    void enrollUnregisteredReturnsInvalidRequest() {
        WaitlistService svc = make(1);
        assertEquals(INVALID_REQUEST, svc.enroll("ghost").status());
        assertEquals(List.of(), svc.waitlist());
        svc.checkInvariants();
    }

    // Administration and construction

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    @DisplayName("capacity below 1 is rejected at construction")
    void invalidCapacityRejected(int capacity) {
        assertThrows(IllegalArgumentException.class,
                () -> new WaitlistService(capacity, List.of(PREREQ)));
    }

    @Test
    @DisplayName("registering the same learner twice is rejected")
    void duplicateRegistrationRejected() {
        WaitlistService svc = make(1);
        add(svc, "a");
        assertThrows(IllegalArgumentException.class, () -> svc.registerLearner("a", ELIGIBLE));
    }

    @Test
    @DisplayName("recording a completion for an unknown learner is rejected")
    void completionOnUnknownLearnerRejected() {
        WaitlistService svc = make(1);
        assertThrows(IllegalArgumentException.class,
                () -> svc.recordCompletion("ghost", PREREQ));
    }
}
