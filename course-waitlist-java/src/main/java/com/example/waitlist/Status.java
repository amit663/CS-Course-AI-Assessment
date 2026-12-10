package com.example.waitlist;

/** Outcome of a learner request. Returned, never thrown, so callers branch on it. */
public enum Status {
    ENROLLED,
    WAITLISTED,
    ALREADY_ENROLLED,
    ALREADY_WAITLISTED,
    NOT_ELIGIBLE,
    DROPPED,
    LEFT_WAITLIST,
    NOT_ENROLLED,
    INVALID_REQUEST
}
