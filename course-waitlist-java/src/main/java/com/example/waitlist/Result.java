package com.example.waitlist;

import java.util.List;

/**
 * Outcome of one request.
 *
 * @param status    what happened
 * @param learnerId the learner the request was about (may be null for invalid input)
 * @param promoted  learners moved from the waitlist into enrollment during this request, in order
 */
public record Result(Status status, String learnerId, List<String> promoted) {

    public Result {
        // Compact constructor: runs on every construction. Copy the list so the
        // record is immutable even if the caller keeps a reference to its list.
        promoted = List.copyOf(promoted);
    }

    /** Convenience constructor for outcomes with no promotions. */
    public Result(Status status, String learnerId) {
        this(status, learnerId, List.of());
    }
}
