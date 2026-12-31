-------------------- MODULE LanEphemeralServerLifecycle --------------------
(*
 * TLA+ Formal Specification of LibraryTransferServer & PhoneSearchServer
 * One-Shot LAN Ephemeral HTTP Server Lifecycle.
 *
 * Models purely operational state (NO synthetic bug-flag booleans):
 * - Concurrent HTTP POST handler thread vs TTL expiry timer vs TV UI close()
 * - Atomic stopped.compareAndSet(false, true) single-winner linearizability point
 * - Active client socket tracking & immediate interruption on server close()
 *)
EXTENDS Integers

CONSTANT Patched

VARIABLES
    stopped,            \* Shared AtomicBoolean gate (FALSE -> TRUE)
    dialogClosed,       \* TRUE iff TV UI called server.close()
    handlerStage,       \* "IDLE" | "ACCEPTED" | "VALIDATED" | "DONE"
    winner,             \* First actor to reach terminal decision: "NONE" | "DELIVERED" | "EXPIRED" | "CLOSED"
    deliveries,         \* Number of onImport / onQuery callbacks invoked (0..2)
    expiries,           \* Number of onExpired callbacks invoked (0..2)
    http200Sent,        \* TRUE iff HTTP 200 success response was written to phone client
    clientSocketOpen    \* TRUE iff accepted client TCP socket is still open

vars == <<
    stopped, dialogClosed, handlerStage, winner,
    deliveries, expiries, http200Sent, clientSocketOpen
>>

TypeOK ==
    /\ stopped \in BOOLEAN
    /\ dialogClosed \in BOOLEAN
    /\ handlerStage \in {"IDLE", "ACCEPTED", "VALIDATED", "DONE"}
    /\ winner \in {"NONE", "DELIVERED", "EXPIRED", "CLOSED"}
    /\ deliveries \in 0..2
    /\ expiries \in 0..2
    /\ http200Sent \in BOOLEAN
    /\ clientSocketOpen \in BOOLEAN

Init ==
    /\ stopped = FALSE
    /\ dialogClosed = FALSE
    /\ handlerStage = "IDLE"
    /\ winner = "NONE"
    /\ deliveries = 0
    /\ expiries = 0
    /\ http200Sent = FALSE
    /\ clientSocketOpen = FALSE

\* Action 1: ServerSocket.accept() accepts a LAN phone client while server is open
AcceptClient ==
    /\ ~stopped
    /\ handlerStage = "IDLE"
    /\ ~clientSocketOpen
    /\ handlerStage' = "ACCEPTED"
    /\ clientSocketOpen' = TRUE
    /\ UNCHANGED <<stopped, dialogClosed, winner, deliveries, expiries, http200Sent>>

\* Action 2: Handler parses and validates payload while checking stopped.get() == FALSE
HandlerValidate ==
    /\ handlerStage = "ACCEPTED"
    /\ clientSocketOpen
    /\ ~stopped
    /\ handlerStage' = "VALIDATED"
    /\ UNCHANGED <<stopped, dialogClosed, winner, deliveries, expiries, http200Sent, clientSocketOpen>>

\* Action 3: Handler aborts if socket was closed or server already stopped prior to validation
HandlerAbort ==
    /\ handlerStage = "ACCEPTED"
    /\ (~clientSocketOpen \/ stopped)
    /\ handlerStage' = "DONE"
    /\ clientSocketOpen' = FALSE
    /\ UNCHANGED <<stopped, dialogClosed, winner, deliveries, expiries, http200Sent>>

\* Action 4: Handler commits delivery, sends HTTP 200, closes server, and fires callback
HandlerCommitAndDeliver ==
    /\ handlerStage = "VALIDATED"
    /\ deliveries < 2
    /\ IF Patched THEN
           \* Patched: atomic stopped.compareAndSet(false, true) BEFORE HTTP 200 & callback
           IF ~stopped THEN
               /\ stopped' = TRUE
               /\ winner' = IF winner = "NONE" THEN "DELIVERED" ELSE winner
               /\ http200Sent' = TRUE
               /\ deliveries' = deliveries + 1
               /\ handlerStage' = "DONE"
               /\ clientSocketOpen' = FALSE
           ELSE
               \* Lost CAS to close() or expire(): reply 410 and NEVER fire callback
               /\ handlerStage' = "DONE"
               /\ clientSocketOpen' = FALSE
               /\ UNCHANGED <<stopped, winner, http200Sent, deliveries>>
       ELSE
           \* Unpatched TOCTOU: already checked stopped.get() in HandlerValidate,
           \* so responds HTTP 200 and fires callback even if expire() or close() won in between!
           /\ stopped' = TRUE
           /\ winner' = IF winner = "NONE" THEN "DELIVERED" ELSE winner
           /\ http200Sent' = TRUE
           /\ deliveries' = deliveries + 1
           /\ handlerStage' = "DONE"
           /\ clientSocketOpen' = FALSE
    /\ UNCHANGED <<dialogClosed, expiries>>

\* Action 5: TTL deadline expires (Timer / serve() finally) and fires onExpired() if CAS succeeds
TimerExpire ==
    /\ ~stopped
    /\ expiries < 2
    /\ stopped' = TRUE
    /\ winner' = IF winner = "NONE" THEN "EXPIRED" ELSE winner
    /\ expiries' = expiries + 1
    /\ clientSocketOpen' = IF Patched THEN FALSE ELSE clientSocketOpen
    /\ UNCHANGED <<dialogClosed, handlerStage, deliveries, http200Sent>>

\* Action 6: TV UI closes the dialog -> server.close()
CloseDialog ==
    /\ ~dialogClosed
    /\ dialogClosed' = TRUE
    /\ stopped' = TRUE
    /\ winner' = IF winner = "NONE" THEN "CLOSED" ELSE winner
    /\ clientSocketOpen' = IF Patched THEN FALSE ELSE clientSocketOpen
    /\ UNCHANGED <<handlerStage, deliveries, expiries, http200Sent>>

\* Action 7: Terminal idle stuttering step
TerminalIdle ==
    /\ stopped
    /\ handlerStage \in {"IDLE", "DONE"}
    /\ UNCHANGED vars

Next ==
    \/ AcceptClient
    \/ HandlerValidate
    \/ HandlerAbort
    \/ HandlerCommitAndDeliver
    \/ TimerExpire
    \/ CloseDialog
    \/ TerminalIdle

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* GENUINE OPERATIONAL SAFETY INVARIANTS (ZERO SYNTHETIC BUG FLAGS)
\* =========================================================================

\* INV-1: At most one terminal callback (onImport/onQuery OR onExpired) ever fires
AtMostOneTerminalCallback ==
    deliveries + expiries <= 1

\* INV-2: Once TV UI closes the dialog first, neither HTTP 200 nor delivery callback can fire
NoDeliveryAfterClose ==
    (winner = "CLOSED") => (deliveries = 0 /\ ~http200Sent)

\* INV-3: Closing the server immediately closes any open client socket (no 2s hang in PhoneSearchServer)
ClosedServerInterruptsSocket ==
    dialogClosed => ~clientSocketOpen

AllSafetyInvariants ==
    /\ TypeOK
    /\ AtMostOneTerminalCallback
    /\ NoDeliveryAfterClose
    /\ ClosedServerInterruptsSocket

=============================================================================
