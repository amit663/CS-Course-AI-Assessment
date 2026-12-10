# AI Prompt and Use Record

> **Candidate note:** This record documents AI assistance used to build this
> submission. Replace any summarized prompt with the exact text you sent if it
> differs, and remove any suggestion you did not actually receive. No credentials,
> secrets, or personal data appear in any prompt below.

## Summary of AI-assisted activities

| # | Activity | AI contribution | Outcome |
|---|---|---|---|
| 1 | Requirements and scope analysis | Scope boundaries, assumptions list, invariant list, result statuses, test mapping | Mostly accepted; edited (see A1.2 to A1.4) |
| 2 | Waitlist-policy design | Skip-and-retain vs. head-of-line blocking comparison | Accepted, with a rationale added |
| 3 | Service implementation draft | First draft of `service.py` | Accepted in structure; edited substantially (A3.2 to A3.4) |
| 4 | Test suite draft | First draft of 26 tests and a concurrency test | Accepted in structure; two bugs found and fixed; concurrency tests strengthened (A4.2 to A4.4) |
| 5 | Verification planning | Suggestion to mutation-test the suite | Accepted; the first attempt was flawed and was corrected |

## Activity 1: Requirements and scope analysis

**Prompt (summary):** Analyze a take-home assignment specifying a course-waitlist
service with enrollment, drop, and FIFO promotion. Identify scope, assumptions the
brief leaves open, invariants, and a test mapping to acceptance criteria. No
starter project was supplied; the Python in-memory fallback was planned.

**Response (summary):** The assistant proposed a scope statement, a prerequisite
model (completed-course set versus required-course set), skip-and-retain as the
waitlist policy, a set of invariants, typed result statuses, and a table mapping
each acceptance criterion to tests.

| Suggestion | Decision | Reason / verification |
|---|---|---|
| A1.1 Scope as one offering, in-memory, no frontend | Accepted | Matches the brief's fallback clause |
| A1.2 Result status `COURSE_FULL_NO_WAITLIST` | **Rejected** | A full course always accepts eligible waitlist joins, so the status is unreachable |
| A1.3 Monotonic join sequence number for FIFO | **Edited** | Replaced by list position. A lock-protected list append is already a total order, so a separate counter adds state without adding correctness |
| A1.4 Waitlist-removal status (`LEFT_WAITLIST`) | Accepted as an extension | Documented in DESIGN.md section 8 |
| A1.5 Ineligible learners rejected at join, never waitlisted | Accepted | Tested by `test_ineligible_learner_rejected_on_enroll_and_not_waitlisted` |
| A1.6 Eligibility checked again at promotion time | Accepted | Only observable if eligibility can change; see A2.2 |

## Activity 2: Waitlist-policy design

**Prompt (summary):** For an ineligible learner who reaches the front of a FIFO
queue, compare skip-and-retain with skip-and-remove and with head-of-line blocking.
Recommend one and justify it.

**Response (summary):** The assistant compared the three options. Head-of-line
blocking keeps the queue honest but lets one stale entry hold a seat empty.
Skip-and-remove is simplest but silently removes a learner. Skip-and-retain keeps
ordering and never removes anyone, at the cost of later learners sometimes
overtaking a blocked one.

| Suggestion | Decision | Reason / verification |
|---|---|---|
| A2.1 Skip-and-retain | Accepted | Tests `test_ineligible_front_of_queue_is_skipped_and_retained` and `test_skipped_learner_promoted_once_eligible_again` |
| A2.2 Eligibility can change, so it must be re-checked at promotion | Accepted, **and my own addition**: I added `revoke_completion` | Without a way to change eligibility, the skip path could not be exercised. The assistant's suggestion did not include this; I added it so the policy would be testable |

## Activity 3: Service implementation

**Prompt (summary):** Implement `WaitlistService` in Python with a single lock,
typed results, FIFO promotion via `_fill_seats`, and an invariant checker. Use the
statuses and policy from Activities 1 and 2.

**Response (summary):** The assistant returned a complete class with the lock, the
result dataclass, and the promotion loop. It included an invariant method.

| Suggestion | Decision | Reason / verification |
|---|---|---|
| A3.1 Single `RLock` around every public method | Accepted | Required by the concurrency design; verified by the race tests (A4.3) |
| A3.2 `enroll` calls `_fill_seats` before the free-seat check | Accepted, and **I confirmed the reasoning**: it prevents a newcomer from taking a seat ahead of an eligible waiter. Under invariant 5 this is a no-op | Covered by `test_newcomer_enrolls_into_free_seat_when_all_waiters_ineligible` |
| A3.3 Invariant checker using `assert` | **Edited.** Replaced with explicit `AssertionError` raising, because `python -O` strips `assert` statements and the checker must always run | Verified by the mutation tests (A5.2); the checker catches M2/M3 |
| A3.4 Draft `_fill_seats` loop | Accepted after line-by-line review. The `for`/`else` structure is correct: `else` runs only if no eligible waiter was found, which correctly ends the outer loop | Verified by FIFO and skip tests |
| A3.5 Validation of learner ID using `strip()` | Accepted. Whitespace-only IDs rejected | Tested by parametrized invalid-ID test |

## Activity 4: Test suite

**Prompt (summary):** Write pytest tests covering each acceptance criterion:
capacity, full course, duplicates, FIFO promotion, prerequisite failure, invalid
and repeated drops, and concurrency. Use threads for concurrency.

**Response (summary):** The assistant produced 28 tests, including a threaded test
for the last seat and a mixed-operations stress test.

| Suggestion | Decision | Reason / verification |
|---|---|---|
| A4.1 Test structure grouped by acceptance criterion | Accepted | Mirrors the brief's numbering |
| A4.2 `test_repeated_drop...` | **Bug found and fixed.** The test never queued learner `c`, so the asserted queue was empty. Found on first run; fixed by enrolling `c` | Test now passes; the original failure shows the test checked real behavior |
| A4.3 Mixed-operations test returning `len(seen)` as its op count | **Bug found and fixed.** The count only tracked enroll and drop, not revoke or complete. Changed to count every operation | Test now passes |
| A4.4 Concurrency tests as drafted | **Edited.** Found that they did not detect a removed lock: with the lock removed, all 28 tests still passed (mutant M4). Added `fast_switching` and `widen_race_window` to expose races, and a deterministic test that pauses one thread between its check and its write | Deterministic test: 5/5 pass with the lock, 5/5 fail without it |

## Activity 5: Verification planning

**Prompt (summary):** Suggest a way to demonstrate that the test suite detects
real defects rather than only passing on correct code.

**Response (summary):** Mutation testing: inject known faults into a copy of the
service and confirm that the suite fails.

| Suggestion | Decision | Reason / verification |
|---|---|---|
| A5.1 Mutation testing on a copy | Accepted | Original code never modified |
| A5.2 Four mutants: head-of-line blocking (M1), dropping ineligible waiters (M2), allowing duplicate waitlist entries (M3), removing the lock (M4) | Accepted | Results below |
| A5.3 First M1 mutant | **Flawed. It caused an infinite loop, not a test failure.** A `break` inside the `for` skipped the `for`/`else`, so the `while` never exited. Rewritten to `return` from the function | Corrected mutant fails 1 test |

**Mutation results (final):**

| Mutant | Fault injected | Result |
|---|---|---|
| M1 | Head-of-line blocking | 1 test fails |
| M2 | Ineligible waiter removed from queue | 3 tests fail |
| M3 | Duplicate waitlist entries allowed | 2 tests fail |
| M4 | No lock | 1 test fails deterministically (after widening race window) |

## Final verification evidence

- `python3 -m pytest`: 29 passed, run 10 consecutive times, all green.
- Mutation testing (table above): 4 of 4 injected faults detected.
- Concurrency: the deterministic last-seat test ran 5 of 5 times with the correct
  result. Stress tests were run 20 times without failure.
- Invariants were checked after every test that mutates state.

## What I changed or rejected, in short

- Rejected `COURSE_FULL_NO_WAITLIST`: unreachable.
- Replaced the sequence counter with list position.
- Replaced `assert` in the invariant checker with explicit exceptions.
- Added `revoke_completion`, which the AI draft did not include and which is
  needed to exercise the skip policy.
- Fixed two bugs in AI-drafted tests, and fixed a flawed mutant.
- Strengthened the concurrency tests after finding they missed a removed lock.

---

## Activity 6: Java 17 port

**Prompt (summary):** Port the Python service and its tests to Java 17 using Gradle,
keeping the same invariants, policy, and tests. Explain each implementation step so
the candidate can defend it.

**Response (summary):** The assistant proposed a Gradle project with a Java 17
toolchain, JUnit 5 via the BOM, `record` for results, `ReentrantLock` for
concurrency, and a package-private `freeSeats()` as a test seam for the
deterministic race test.

| Suggestion | Decision | Reason / verification |
|---|---|---|
| A6.1 `Result` as a `record` with a defensive `List.copyOf` in a compact constructor | Accepted | Immutability verified by reading the code; the compact constructor runs on every construction |
| A6.2 Package-private, non-final `freeSeats()` as a race-test seam | Accepted with a reservation: it widens the package surface slightly | Deterministic race test passes with the lock and fails when the lock is removed |
| A6.3 `ReentrantLock` with `lock/try/finally` everywhere | Accepted | Every method uses the pattern; m4 mutant confirms the tests depend on the lock |
| A6.4 `Set.copyOf` for completion sets, rebuilt on change | Accepted | Prevents exposing mutable state |
| A6.5 Use `int` index in `fillSeats`, `String` in `drop` | Accepted, after checking the `remove(int)` / `remove(Object)` overload | Verified by the FIFO and drop tests |
| A6.6 Gradle wrapper generation | **Not performed here.** The sandbox cannot reach the Gradle distribution server. Candidate must run `gradle wrapper` locally | Listed in README as a required step |
| A6.7 Test count | Java has 26 tests; Python had 29. Java drops the non-integer and boolean capacity cases and the non-string ID case, which the compiler now rejects | Documented in IMPLEMENTATION_WALKTHROUGH.md, Step 13 |

**Verification evidence (Java):**

- `javac --release 17 -Xlint:all`: no warnings on main or test code.
- JUnit 5 suite on JDK 17: 26 of 26 pass.
- Stability: 15 of 15 full runs pass.
- Mutation testing: m1 (1 failure), m2 (3), m3 (2), m4 (1, deterministic). All four
  faults detected.
- **Gradle build not run in this environment.** Verify with `./gradlew test` before submitting.
