# Implementation Walkthrough (Java 21)

This document explains each step of the implementation in order, with the reason
behind each choice. Read it alongside the code: `src/main/java/com/example/waitlist/`
and `src/test/java/com/example/waitlist/`.

---

## Step 0. Project layout and build

```
build.gradle.kts          build, Java 21 toolchain, JUnit 5
settings.gradle.kts       project name
src/main/java/...         production code (3 files)
src/test/java/...         tests (2 files, 26 tests)
docs/DESIGN.md            design specification
docs/IMPLEMENTATION_WALKTHROUGH.md   this file
```

Gradle expects production code under `src/main/java` and tests under
`src/test/java`. Following that convention means no extra configuration.

**`build.gradle.kts`, line by line:**

- `plugins { java }` adds Java compile, test, and jar tasks.
- `java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }` pins
  the compiler and test runtime to Java 21. If the machine has no JDK 21, Gradle
  can download one. This means the build fails loudly on a wrong JDK instead of
  silently compiling against an incompatible Java level.
- `testImplementation(platform("org.junit:junit-bom:5.10.2"))` imports the JUnit BOM
  (bill of materials), which pins compatible versions of all JUnit modules. Without
  it, mixing JUnit versions causes confusing failures.
- `testRuntimeOnly("org.junit.platform:junit-platform-launcher")` is needed by
  Gradle to discover and run JUnit 5 tests.
- `tasks.test { useJUnitPlatform() }` switches Gradle from the old JUnit 4 runner
  to JUnit Platform. Without this line, no tests run and Gradle reports success.

---

## Step 1. Model the outcomes (`Status`, `Result`)

**`Status`** is an enum listing every outcome a request can have. Using an enum
instead of strings means a typo such as `"ENROLLD"` is a compile error.

**`Result`** is a `record`, a Java 16+ feature. The compiler generates the
constructor, accessors, `equals`, `hashCode`, and `toString`. The record holds the
status, the learner ID, and the list of learners promoted as a side effect.

The **compact constructor**:

```java
public Result {
    promoted = List.copyOf(promoted);
}
```

runs on every construction. It makes a defensive copy of the list. Without it, a
caller who kept a reference to the list it passed in could change the result after
it was returned. `List.copyOf` also produces an unmodifiable list.

**Why results are returned, not thrown.** `ENROLLED`, `NOT_ENROLLED`, and
`NOT_ELIGIBLE` are normal business outcomes. Throwing exceptions for them would
force callers into try/catch blocks for ordinary flow. Exceptions are reserved for
programmer errors (see Step 3).

---

## Step 2. Define the state

```java
private final int capacity;
private final Set<String> prerequisites;
private final ReentrantLock lock = new ReentrantLock();
private final Map<String, Set<String>> completed = new HashMap<>();
private final Set<String> enrolled = new HashSet<>();
private final List<String> waitlist = new ArrayList<>();
```

| Field | Why this type |
|---|---|
| `capacity` | `int`. The brief describes one offering with a fixed limit. |
| `prerequisites` | `Set`. Order does not matter and there are no duplicates. |
| `lock` | `ReentrantLock`. Explicit lock and unlock, which the walkthrough in Step 4 relies on. |
| `completed` | `Map` from learner ID to completed courses. This is the source of eligibility. |
| `enrolled` | `Set`. Membership checks are O(1), and a learner appears at most once. |
| `waitlist` | `List`. Its index is the join order, which gives FIFO for free. |

**Why a list for the waitlist, not a queue.** A `Queue` cannot skip an ineligible
learner and leave them in place. The promotion rule needs to walk the waitlist
and remove one element from the middle, so a `List` is the right structure.

**Why `final` everywhere.** The references never change after construction.
`final` makes that visible to the reader and to the compiler. The collection
contents are still mutable, and the lock is what protects them.

---

## Step 3. Constructor validation

```java
if (capacity < 1) {
    throw new IllegalArgumentException("capacity must be at least 1");
}
this.prerequisites = Set.copyOf(prerequisites);
```

- **Invalid capacity throws** because this is a configuration error that the
  caller must fix. It is not a learner request, so a `Result` is the wrong shape.
- **`Set.copyOf` snapshots the prerequisites.** If the caller later modifies the
  collection it passed in, the service is unaffected.
- **Python difference.** The Python version also checked for `bool` and non-integer
  capacity values, because Python treats `True` as `1`. In Java, `int` is a type,
  so the compiler rejects those values and no runtime check is needed.

---

## Step 4. Administration methods and the lock pattern

Every method that touches state follows the same pattern:

```java
lock.lock();
try {
    // read or change state
} finally {
    lock.unlock();
}
```

**Why `finally`.** If the code inside `try` throws, `finally` still runs and
releases the lock. Without it, one exception would leave the lock held forever,
and every later caller would block.

**Why one lock per object, not per learner.** A drop changes the enrolled set, the
waitlist, and possibly promotes another learner. Those three changes must be
atomic together. Per-learner locks would need careful ordering to avoid deadlock.
One coarse lock is simpler and correct for a single offering. Its cost is that
requests are serialized, which is acceptable at this scale.

**`registerLearner`** rejects blank IDs and duplicate registrations with
`IllegalArgumentException`. Both are caller mistakes.

**`recordCompletion` and `revokeCompletion`** change the completion history.
`recordCompletion` calls `fillSeats()` at the end, because a new completion can
make a waiter eligible while a seat is free (Step 7 explains this).

**Why the sets are rebuilt with `Set.copyOf`.** The completed-course sets are
stored as immutable copies. Each change builds a new set and replaces the map
entry. This avoids returning or exposing a mutable set that another thread could
change.

---

## Step 5. The enrollment decision (`enroll`)

The order of checks is the logic. Each check returns before the next runs:

| Order | Check | Result if it fails | Why this position |
|---|---|---|---|
| 1 | Learner ID is non-blank | `INVALID_REQUEST` | Cheapest check; blocks bad input before touching state |
| 2 | Learner is registered | `INVALID_REQUEST` | An unknown learner cannot be enrolled |
| 3 | Not already enrolled | `ALREADY_ENROLLED` | Duplicate requests create no record (AC2) |
| 4 | Not already waitlisted | `ALREADY_WAITLISTED` | Duplicate requests create no record (AC2) |
| 5 | Eligible | `NOT_ELIGIBLE` | An ineligible learner is never enrolled or queued (AC4) |
| 6 | Fill free seats from the queue | promotions recorded | A newcomer must not overtake eligible waiters |
| 7 | Seat free? | `ENROLLED` | Enrolled only if a seat remains after step 6 |
| 8 | Otherwise | `WAITLISTED` | Eligible learner joins the back of the queue (AC2) |

**Why step 6 runs before step 7.** If a seat were free and an eligible waiter
existed, a newcomer who enrolled directly would jump the queue. Step 6 gives the
waiter the seat first. In practice the invariant (Step 9) means step 6 does
nothing here. It is a defensive guard, and the tests confirm the invariant holds.

**Why the result carries `promoted`.** A caller needs to know who was moved from
the waitlist into the course, so it can send notifications. The result returns
that information directly instead of requiring a second query.

---

## Step 6. Dropping (`drop`)

```java
if (enrolled.remove(learnerId)) {
    return new Result(Status.DROPPED, learnerId, fillSeats());
}
if (waitlist.remove(learnerId)) {
    return new Result(Status.LEFT_WAITLIST, learnerId);
}
return new Result(Status.NOT_ENROLLED, learnerId);
```

- **`enrolled.remove` returns `true` only if the learner was present.** That single
  call answers the question "was this learner enrolled?", so no separate `contains`
  check is needed. The same applies to `waitlist.remove`.
- **A repeated drop falls through to `NOT_ENROLLED`.** The second call finds nothing to
  remove, so the state is unchanged. This satisfies AC5.
- **Dropping from the waitlist** is the documented extension. It returns
  `LEFT_WAITLIST` and promotes nobody, because a waitlisted learner was not
  holding a seat.

**Java gotcha: `remove(int)` versus `remove(Object)`.** `List<String>.remove(...)`
has two overloads. `remove(0)` removes by index and `remove("x")` removes by value.
If the argument is an `Integer`, Java picks `remove(Object)`, which is a common bug.
The code avoids this: `drop` passes a `String`, and `fillSeats` passes an `int`
variable, so each call resolves to the intended overload.

---

## Step 7. Promotion (`fillSeats` and `firstEligibleIndex`)

```java
private List<String> fillSeats() {
    List<String> promoted = new ArrayList<>();
    while (freeSeats() > 0) {
        int index = firstEligibleIndex();
        if (index < 0) {
            break;
        }
        String learnerId = waitlist.remove(index);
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
```

**The skip-and-retain rule, step by step:**

1. While a seat is free, look for the first eligible learner, scanning from the front.
2. Ineligible learners are passed over. The loop does not remove them, so they keep
   their position.
3. Move the eligible learner from the waitlist to the enrolled set and record the
   promotion.
4. If no eligible learner is found, stop. The remaining queue is unchanged.

**Why `while` and not `if`.** One drop frees one seat, but other events can free
more, or leave several free seats with eligible waiters. The loop handles any
count correctly.

**Why the search returns an index.** `waitlist.remove(index)` needs the position to
remove the correct element from the middle of the list. Returning the index keeps
the search and the removal separate.

**Why `fillSeats` returns a copy.** The caller gets an immutable list of promotions,
which cannot change later.

---

## Step 8. Queries return copies

```java
public Set<String> enrolled() {
    lock.lock();
    try {
        return Set.copyOf(enrolled);
    } finally {
        lock.unlock();
    }
}
```

**Why copy instead of returning the live collection.** If `enrolled()` returned
the internal `HashSet`, a caller could call `add` on it and break the capacity
invariant without going through the lock. Returning a copy makes that impossible.
The lock is taken because the copy itself reads shared state and must see a
consistent snapshot.

`freeSeats()` is package-private rather than public. The test suite overrides it
(Step 10). Callers outside the package cannot call it, which keeps the public
surface small.

---

## Step 9. Invariant checker (`checkInvariants`)

The checker runs after every test that changes state. It states the rules the
system must always satisfy:

1. `enrolled.size() <= capacity`
2. No duplicate entries in the waitlist (`new HashSet<>(waitlist).size() == waitlist.size()`)
3. Nobody is both enrolled and waitlisted (`Collections.disjoint`)
4. Every learner in state is registered
5. If a seat is free, no waiter is eligible

**Why `IllegalStateException` and not `assert`.** Java `assert` statements are
disabled by default at runtime. A checker built on `assert` would silently do
nothing in a normal run. The explicit `check` helper always runs.

Rule 5 is the important one for fairness. It is the condition that makes
`fillSeats` and `enroll` correct together.

---

## Step 10. Concurrency tests

### 10a. The test harness (`runConcurrently`)

```java
CountDownLatch start = new CountDownLatch(1);
// each task: start.await(); return task.apply(index);
start.countDown();   // release every task at once
```

A latch is a one-time gate. Every worker waits on it, so they all start at the
same moment rather than one after another. Without this gate, the threads might
run in sequence and never actually race.

`future.get(10, SECONDS)` rethrows any exception from a worker, so a failure
inside a thread fails the test instead of disappearing.

### 10b. The deterministic race test

The stress tests show that the outcome is correct, but a race is timing-dependent,
and a race that doesn't happen in a given run proves nothing. This test forces the
dangerous interleaving:

1. Thread A calls `enroll("a")`. The overridden `freeSeats()` reads the value
   (1 free seat), then pauses.
2. Thread B calls `enroll("b")` during the pause. With the lock, B blocks until A
   releases. Without it, B sees the seat still free and takes it.
3. A resumes and writes. Under the lock, exactly one of the two enrolls.

**The seam.** `freeSeats()` is package-private and not final, so an anonymous
subclass in the test can override it. This is the Java equivalent of the Python
version's instance-attribute patch. The override calls `super.freeSeats()` first,
then pauses, so the value it pauses on is the one already read. That is the race
window.

**Verified against a mutant.** With the lock replaced by a no-op (mutant m4), this
test fails. With the real lock, it passes.

---

## Step 11. Tests mapped to acceptance criteria

| Acceptance criterion | Tests |
|---|---|
| AC1 Capacity available | `enrollsWhenCapacityAvailable`, `lastSeatFillsCourse` |
| AC2 Full capacity, waitlist once, no duplicates | `fullCourseWaitlistsEligibleLearnerOnce`, `duplicateEnrollCreatesNoRecord` |
| AC3 FIFO promotion | `fifoPromotionOnDrop`, `rejoiningLearnerGoesToBackOfQueue` |
| AC4 Prerequisites and skip-and-retain | `ineligibleRejectedOnEnrollAndNotWaitlisted`, `ineligibleFrontOfQueueIsSkippedAndRetained`, `skippedLearnerPromotedOnceEligibleAgain`, `newcomerEnrollsIntoFreeSeatWhenAllWaitersIneligible` |
| AC5 Invalid and repeated drops | `dropNeverEnrolledReturnsNotEnrolled`, `repeatedDropDoesNotChangeCapacityOrQueue`, `unknownLearnerDropReturnsNotEnrolled`, `dropFromWaitlistLeavesQueueWithoutPromotion`, `invalidLearnerIdReturnsInvalidRequest`, `enrollUnregisteredReturnsInvalidRequest` |
| AC6 Concurrency | `concurrentRequestsForLastSeatHaveOneWinner`, `concurrentEnrollmentNeverExceedsCapacity`, `mixedOperationsPreserveInvariants`, `lastSeatRaceIsSerializedDeterministically` |

---

## Step 12. Verification performed

| Check | Result |
|---|---|
| `javac --release 21 -Xlint:all` on main and test code | Compiles with no warnings |
| JUnit 5 suite on JDK 21 (console launcher 1.9.1) | 26 of 26 pass |
| Stability: repeated full-suite runs | 15 of 15 pass |
| Mutant m1: head-of-line blocking | 1 test fails |
| Mutant m2: ineligible waiter discarded | 3 tests fail |
| Mutant m3: duplicate waitlist entry allowed | 2 tests fail |
| Mutant m4: no lock | 1 test fails (deterministic race test) |

**Verification status:** The Gradle build was run successfully with Gradle 8.14.3
and JDK 21.0.12.1, with all 26 tests passing. Run `./gradlew test` on your machine
before submitting (see README).

---

## Step 13. Python-to-Java differences

| Concern | Python | Java |
|---|---|---|
| Learner ID type | Runtime check rejects `42` | Compiler rejects non-`String` |
| Capacity type | Runtime check rejects `True`, `2.5` | Compiler rejects non-`int` |
| Lock | `threading.RLock` (re-entrant) | `ReentrantLock` (re-entrant) |
| Immutable copies | Tuples and `frozenset` | `List.copyOf`, `Set.copyOf` |
| Result type | `@dataclass(frozen=True)` | `record` |
| Invariant failures | `AssertionError` | `IllegalStateException` |
| Remove by index | `del list[i]` | `list.remove(int)` (watch the overload) |
| Race test seam | Instance attribute patch | Anonymous subclass override |

---

## Likely questions at submission, with answers

**Why a single lock instead of finer-grained locking?** A drop changes three things
together: the enrolled set, the waitlist, and a promotion. Fine-grained locks would
need a lock ordering to avoid deadlock. A single lock keeps those changes atomic and is
correct. Its cost is serialized requests, which is acceptable for one offering.

**What happens if the process crashes?** All state is lost, because storage is in
memory. The design spec lists persistence as a limitation. A real system would
persist each transition in a database transaction.

**How do you know the concurrency tests are meaningful?** A test that passes without
the lock proves nothing. I replaced the lock with a no-op and confirmed the
deterministic race test fails. The stress tests alone did not catch this, which is
why the deterministic test exists.

**Why does an ineligible waiter stay on the list?** Removing them silently would be
unfair and hard to explain. Keeping them lets them be promoted once they become eligible.
The tradeoff is that the queue can hold stale entries (see the design spec).

**Why is `freeSeats()` package-private?** So the test suite can override it to force
the race window, and so callers outside the package cannot change the seat count.

**Why records?** A record is immutable by design, generates `equals` and
`toString`, and states its intent in one line. It fits a value that carries an
outcome.
