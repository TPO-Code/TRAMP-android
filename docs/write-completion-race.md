# Write completion handoff repair

A real P45 managed session encountered a terminal receipt timeout. The client had a two-map race: a completion could observe no pending receipt, registration could install the future and finish its second early-result check, then completion could store an early result that nobody would consume.

The user authorised the focused library change and independent AAR rebuild. Registration and completion now hand off under one private lock; futures complete outside the lock so callbacks never run under internal state locks. No MIDI retry, ownership or protocol change is introduced.

The new `WriteCompletionRaceTest` deterministically pauses completion after its pending lookup and runs registration in the window. It failed before the fix with `TimeoutException` and passes after the fix. The complete JVM suite passed: 36 tests. `:lib:assembleDebug` also passed. The P45 application consumes a copied AAR built by this repository alone; no sibling-source dependency was added. GitHub release publication remains outstanding.
