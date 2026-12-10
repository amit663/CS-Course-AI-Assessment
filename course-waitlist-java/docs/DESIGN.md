# Design Specification: Course Offering Waitlist (Java 17)

This specification is shared with the Python prototype. The behaviour, invariants,
and policy are identical. Language-specific mapping is in `IMPLEMENTATION_WALKTHROUGH.md`.

Java-specific changes: `Result` is a record; the lock is a `ReentrantLock`; invalid
learner IDs are rejected at compile time when they are not strings; invariant
violations throw `IllegalStateException`, not `AssertionError`.

## 1. Scope and service boundary

The service manages one course offering. It owns three things: the enrolled set,
the FIFO waitlist, and a capacity limit. It also holds a per-learner record of
completed courses, which it needs to evaluate the prerequisite rule. It does not
own course catalogs, learner identity, payments, or term logic. Those are assumed
to be handled upstream; this service receives a learner ID and trusts it.

The boundary is a plain Python class, `WaitlistService`, with no I/O. Persistence
is in memory. That is sufficient for the exercise and is stated as a limitation.

## 2. Data model

| Element | Representation | Notes |
|---|---|---|
| Capacity | `int >= 1`, fixed at construction | Zero or negative rejected |
| Prerequisites | `frozenset[str]` of course IDs | Same for every learner in this offering |
| Completed courses | `dict[learner_id, frozenset[course_id]]` | Source for eligibility |
| Enrolled | `set[learner_id]` | Size never exceeds capacity |
| Waitlist | `list[learner_id]` | List position is join order (FIFO) |

Waitlist order uses list position, not timestamps or a counter. Appends happen
under the lock, so position is a total order. A learner who leaves and rejoins
is appended again and goes to the back.

## 3. Requests and results

Every request returns a `Result(status, learner_id, promoted)`. Outcomes are
returned, not raised, so callers can branch on them without catching exceptions.
Programmer and operator errors (bad capacity, duplicate registration, unknown
learner in an administrative call) raise `ValueError`.

| Operation | Possible statuses |
|---|---|
| `enroll` | `ENROLLED`, `WAITLISTED`, `ALREADY_ENROLLED`, `ALREADY_WAITLISTED`, `NOT_ELIGIBLE`, `INVALID_REQUEST` |
| `drop` | `DROPPED`, `LEFT_WAITLIST`, `NOT_ENROLLED`, `INVALID_REQUEST` |

`promoted` is non-empty only when a seat was filled from the queue as part of
the request. `DROPPED` can carry promotions; `ENROLLED` and `WAITLISTED` can too
when the request first fills seats that were free but unclaimed (see section 5).

## 4. Prerequisite and waitlist policy

**Prerequisite rule.** A learner is eligible when every prerequisite course is in
their completed set. There is no policy engine; the rule is fixed.

**Eligibility at join.** An ineligible learner is rejected with `NOT_ELIGIBLE` and
is never added to the waitlist. They cannot queue for a course they cannot take.

**Eligibility at promotion.** Eligibility is checked again every time a seat
opens. Completion records can change through `record_completion` and
`revoke_completion` (for example, a grade correction). A waitlisted learner can
therefore become ineligible while waiting.

**Skip-and-retain.** When a seat is free, the queue is walked in order. The first
currently eligible learner is promoted. Ineligible learners encountered on the
way are passed over and keep their exact position. The policy never silently
removes anyone from the queue.

**Consequence.** Walking past a blocked learner means a later eligible learner can
be promoted ahead of them. This is a deliberate tradeoff: head-of-line blocking
would let one stale entry hold a seat empty indefinitely. The skipped learner is
promoted as soon as they become eligible and a seat is free.

**Enrolled learners are not removed** when their eligibility is revoked. Only the
waitlist is re-evaluated. Removing enrolled learners would be a registration
policy decision outside this slice.

## 5. Invariants

These are checked by `check_invariants()` and exercised by the tests.

1. `|enrolled| <= capacity`.
2. The waitlist contains no duplicates.
3. No learner is both enrolled and waitlisted.
4. Every enrolled or waitlisted learner is registered.
5. If any seat is free, no waitlisted learner is currently eligible.

Invariant 5 is the one that matters most for fairness. It is maintained by
`_fill_seats`, which runs at every point where capacity or eligibility can
change: `enroll`, `drop`, and `record_completion`. `enroll` also calls it first,
so a newcomer never takes a seat ahead of an eligible waiter. Under invariant 5
this call is a no-op. It is kept as a defensive guard rather than relying on the
invariant alone.

`revoke_completion` cannot break invariant 5, because it can only make waiters
less eligible.

## 6. Promotion rule

On each seat opening, while a seat is free:
1. Scan the waitlist from the front.
2. Promote the first learner who is currently eligible.
3. If none is eligible, stop and leave the rest of the queue unchanged.

Promotion is one atomic step with the drop that caused it.

## 7. Concurrency approach

Each public method holds one re-entrant lock for its whole state transition. This
gives three guarantees within one process:

- A drop and its promotions are never observed half-done.
- Two enrollments can never both take the last seat.
- Reads (`enrolled`, `waitlist`, `free_seats`) return consistent snapshots.

The lock is coarse. Throughput is limited to one operation at a time, which is
acceptable for a single offering in a prototype. The tests cover this with
concurrent threads, including a deterministic test that pauses one thread between
its seat check and its write.

**Multi-process deployment is out of scope.** A real system would need
persistence and either a database transaction with a row lock on the offering,
or optimistic concurrency with a version check and retry.

## 8. Tradeoffs and assumptions

- **Waitlist removal (`LEFT_WAITLIST`) is an extension.** The brief covers drops of
  enrolled learners. Letting a waitlisted learner withdraw is a natural
  requirement, so it is included; it changes nothing else.
- **Capacity fixed at construction.** Changing capacity mid-term, which would
  require promoting into newly opened seats, is not supported.
- **Re-joining goes to the back.** This prevents gaming by leave-and-rejoin.
- **List-based waitlist.** `in` checks and removals are O(n). Fine at prototype
  scale; a real queue would index by learner.
- **No persistence.** A restart loses all state.

## 9. Limitations and follow-up risks

- Stale waitlist entries (learners who are ineligible for a long time) accumulate
  and are re-scanned on every promotion. No aging or expiry policy exists.
- Revoking a completion for an enrolled learner leaves them enrolled. Whether to
  unenroll them is a policy decision that is not modelled.
- No audit trail. Only the current state is kept.
- Single process only, as noted in section 7.
- Learner registration is a separate concern. This service assumes the caller
  supplies a trusted, deduplicated learner ID and completion history.
