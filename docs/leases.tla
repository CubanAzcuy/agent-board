---- MODULE leases ----
(* File leases on the agent board, stated small enough for a model checker to try every order of events.
   The code is Store.lease / Store.release / Store.leases, in Kotlin and in Swift.
   `swift/build.sh` runs this through tla-rs when Rust is installed; `board check-leases` tries every order on the code itself. *)
EXTENDS Naturals, FiniteSets

CONSTANTS Sessions,     \* who may ask
          MaxTime,      \* how far the clock runs
          Length        \* how long a lease lasts

\* A folder p with two files in it, and one file outside.
Files == {"p/a", "p/b", "q"}
Folders == {"p/"}
Paths == Files \cup Folders
Inside(f) == IF f \in {"p/a", "p/b"} THEN {"p/"} ELSE {}

Nobody == "nobody"

VARIABLES held,         \* held[p] is the session that has path p, or nobody
          until,        \* until[p] is when that ends
          now

\* Two paths get in each other's way when they are the same, or one is a folder the other lies in.
Clash(p, q) == \/ p = q
               \/ (p \in Files /\ q \in Inside(p))
               \/ (q \in Files /\ p \in Inside(q))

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

GiveBack(s, ps) ==
    /\ held' = [p \in Paths |-> IF p \in ps /\ held[p] = s THEN Nobody ELSE held[p]]
    /\ UNCHANGED <<until, now>>

Tick == /\ now < MaxTime
        /\ now' = now + 1
        /\ UNCHANGED <<held, until>>

Next == \/ \E s \in Sessions : \E ps \in SUBSET Paths : (Ask(s, ps) \/ GiveBack(s, ps))
        \/ Tick

TypeOK == /\ held \in [Paths -> Sessions \cup {Nobody}]
          /\ now \in 0..MaxTime

\* The promise: nothing is ever in the hands of two sessions.
InvNoTwoHolders == \A p \in Paths : \A q \in Paths : (Live(p) /\ Live(q) /\ Clash(p, q)) => held[p] = held[q]

\* Nobody holds for ever: a lease whose time has passed counts for nothing.
InvRunsOut == \A p \in Paths : until[p] <= now => ~Live(p)
====
