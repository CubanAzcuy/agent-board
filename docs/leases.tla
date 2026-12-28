------------------------------ MODULE leases ------------------------------
(* File leases on the agent board: what must always hold, stated small enough to check by hand or with TLC.
   The code is Store.lease / Store.release / Store.leases. LeaseTest takes random steps and checks the same two promises.
   This model was written to think with. TLC is not installed on this computer, so it has not been run. *)
EXTENDS Naturals, FiniteSets

CONSTANTS Sessions,     \* who may ask
          Files,        \* plain files
          Folders,      \* folders
          Inside,       \* Inside[f] is the set of folders file f lies in
          MaxTime, Length

Paths == Files \cup Folders

VARIABLES held,         \* held[p] is the session that has path p, or "nobody"
          until,        \* until[p] is when that ends
          now

Nobody == "nobody"

\* Two paths get in each other's way when they are the same, or one is a folder the other lies in.
Clash(p, q) == \/ p = q
               \/ p \in Files /\ q \in Inside[p]
               \/ q \in Files /\ p \in Inside[q]

Live(p) == held[p] # Nobody /\ until[p] > now

Init == /\ held = [p \in Paths |-> Nobody]
        /\ until = [p \in Paths |-> 0]
        /\ now = 0

\* A session asks for a set of paths. It gets all of them or none.
Ask(s, ps) ==
    /\ ps # {}
    /\ \A p \in ps : \A q \in Paths : (Live(q) /\ held[q] # s) => ~Clash(p, q)
    /\ held' = [p \in Paths |-> IF p \in ps THEN s ELSE IF Live(p) THEN held[p] ELSE Nobody]
    /\ until' = [p \in Paths |-> IF p \in ps THEN now + Length ELSE until[p]]
    /\ UNCHANGED now

Release(s, ps) ==
    /\ held' = [p \in Paths |-> IF p \in ps /\ held[p] = s THEN Nobody ELSE held[p]]
    /\ UNCHANGED <<until, now>>

Tick == /\ now < MaxTime
        /\ now' = now + 1
        /\ UNCHANGED <<held, until>>

Next == \/ \E s \in Sessions, ps \in SUBSET Paths : Ask(s, ps) \/ Release(s, ps)
        \/ Tick

\* The promise: nothing is ever in the hands of two sessions.
NoTwoHolders == \A p, q \in Paths : (Live(p) /\ Live(q) /\ Clash(p, q)) => held[p] = held[q]

\* Nobody waits for ever: once time passes Length without a renewal, everything is free again.
EventuallyFree == \A p \in Paths : until[p] <= now => ~Live(p)

Spec == Init /\ [][Next]_<<held, until, now>>
THEOREM Spec => [](NoTwoHolders /\ EventuallyFree)
=============================================================================
