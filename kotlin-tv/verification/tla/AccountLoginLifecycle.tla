-------------------- MODULE AccountLoginLifecycle --------------------
(*
 * TLA+ Formal Specification of Cross-Layer Account Authentication Lifecycle:
 * TvTools (QR / Phone SMS modal + childPicker + cooldownTicker + close())
 * <-> OfficialAccountManager (startQr / sendPhoneCode / verifyPhoneCode / cancel)
 * <-> PhoneLoginClient & QrLoginClient (OTP rollback, cookie verification, cleanup).
 *
 * Zero synthetic bug-flag booleans: every invariant asserts direct operational
 * window/worker/UI/OTP/session/token soundness across the full cross-layer seam.
 *)
EXTENDS Naturals

CONSTANT Patched

ActivityStates == {"RESUMED", "STOPPED", "DESTROYED"}
DialogModes == {"NONE", "QR", "PHONE"}
QrWorkers == {"IDLE", "RUNNING"}
PhoneWorkers == {"IDLE", "SENDING", "VERIFYING", "BUILDING"}
VerifyOutcomes == {"NONE", "TRANSPORT_ERR", "BUSINESS_ERR", "POST_AUTH"}

VARIABLES
    activityState,      \* "RESUMED" | "STOPPED" | "DESTROYED"
    dialogMode,         \* "NONE" | "QR" | "PHONE"
    childPickerOpen,    \* TRUE iff country-code AlertDialog childPicker is open
    cooldownActive,     \* TRUE iff TvTools cooldownTicker Runnable is scheduled
    qrWorker,           \* "IDLE" | "RUNNING"
    qrTokenLive,        \* TRUE iff QrLoginClient holds an active uncleaned token
    phoneWorker,        \* "IDLE" | "SENDING" | "VERIFYING" | "BUILDING"
    phoneGen,           \* Monotonic phone login attempt generation (1..3)
    phoneSent,          \* PhoneLoginClient.sent (TRUE => ready to submit OTP)
    codeConsumed,       \* TRUE iff user's current OTP code is recorded in submittedCodes
    verifyOutcome,      \* Last verifyCode outcome ("NONE"|"TRANSPORT_ERR"|"BUSINESS_ERR"|"POST_AUTH")
    cookieHasSession,   \* TRUE iff PhoneLoginClient cookies contain sessionid/sessionid_ss
    emittedCookieValid, \* TRUE iff emitted AccountSession contained valid session cookies
    uiBusy,             \* TRUE iff TvTools phone dialog is locked in sending/verifying state
    sessionSignedIn,    \* TRUE iff OfficialAccountManager.session != null
    closing             \* TRUE iff OfficialAccountManager logout/close is in progress

vars == <<
    activityState, dialogMode, childPickerOpen, cooldownActive,
    qrWorker, qrTokenLive, phoneWorker, phoneGen, phoneSent,
    codeConsumed, verifyOutcome, cookieHasSession, emittedCookieValid,
    uiBusy, sessionSignedIn, closing
>>

TypeOK ==
    /\ activityState \in ActivityStates
    /\ dialogMode \in DialogModes
    /\ childPickerOpen \in BOOLEAN
    /\ cooldownActive \in BOOLEAN
    /\ qrWorker \in QrWorkers
    /\ qrTokenLive \in BOOLEAN
    /\ phoneWorker \in PhoneWorkers
    /\ phoneGen \in 1..3
    /\ phoneSent \in BOOLEAN
    /\ codeConsumed \in BOOLEAN
    /\ verifyOutcome \in VerifyOutcomes
    /\ cookieHasSession \in BOOLEAN
    /\ emittedCookieValid \in BOOLEAN
    /\ uiBusy \in BOOLEAN
    /\ sessionSignedIn \in BOOLEAN
    /\ closing \in BOOLEAN

Init ==
    /\ activityState = "RESUMED"
    /\ dialogMode = "NONE"
    /\ childPickerOpen = FALSE
    /\ cooldownActive = FALSE
    /\ qrWorker = "IDLE"
    /\ qrTokenLive = FALSE
    /\ phoneWorker = "IDLE"
    /\ phoneGen = 1
    /\ phoneSent = FALSE
    /\ codeConsumed = FALSE
    /\ verifyOutcome = "NONE"
    /\ cookieHasSession = FALSE
    /\ emittedCookieValid = FALSE
    /\ uiBusy = FALSE
    /\ sessionSignedIn = FALSE
    /\ closing = FALSE

\* Action 1: Open QR login dialog (or switch Phone -> QR via startQr) (BUG-C3)
OpenQrDialog ==
    /\ activityState = "RESUMED"
    /\ ~sessionSignedIn
    /\ ~closing
    /\ dialogMode # "QR"
    /\ dialogMode' = "QR"
    /\ childPickerOpen' = FALSE
    /\ cooldownActive' = FALSE
    /\ uiBusy' = FALSE
    /\ qrWorker' = "RUNNING"
    /\ qrTokenLive' = TRUE
    /\ IF Patched THEN
           \* Patched: OfficialAccountManager.startQr() calls cancelPhoneLogin() first
           /\ phoneWorker' = "IDLE"
           /\ phoneSent' = FALSE
           /\ codeConsumed' = FALSE
           /\ verifyOutcome' = "NONE"
           /\ cookieHasSession' = FALSE
           /\ phoneGen' = IF phoneGen < 3 THEN phoneGen + 1 ELSE 3
       ELSE
           \* Unpatched BUG-C3: phoneWorker could remain running concurrently with qrWorker
           UNCHANGED <<phoneWorker, phoneSent, codeConsumed, verifyOutcome, cookieHasSession, phoneGen>>
    /\ UNCHANGED <<activityState, emittedCookieValid, sessionSignedIn, closing>>

\* Action 2: QR login complete() fails or poll ends (BUG-QR-1)
QrLoginEndsOrFails ==
    /\ qrWorker = "RUNNING"
    /\ qrWorker' = "IDLE"
    /\ qrTokenLive' = IF Patched THEN FALSE ELSE TRUE
    /\ UNCHANGED <<activityState, dialogMode, childPickerOpen, cooldownActive,
                   phoneWorker, phoneGen, phoneSent, codeConsumed, verifyOutcome, cookieHasSession,
                   emittedCookieValid, uiBusy, sessionSignedIn, closing>>

\* Action 3: Open Phone SMS login dialog (cancels QR cleanly)
OpenPhoneDialog ==
    /\ activityState = "RESUMED"
    /\ ~sessionSignedIn
    /\ dialogMode # "PHONE"
    /\ dialogMode' = "PHONE"
    /\ childPickerOpen' = FALSE
    /\ uiBusy' = FALSE
    /\ qrWorker' = "IDLE"
    /\ qrTokenLive' = FALSE
    /\ UNCHANGED <<activityState, cooldownActive, phoneWorker, phoneGen, phoneSent,
                   codeConsumed, verifyOutcome, cookieHasSession, emittedCookieValid, sessionSignedIn, closing>>

\* Action 4: Open / dismiss child area-code picker inside Phone dialog
OpenChildAreaPicker ==
    /\ activityState = "RESUMED"
    /\ dialogMode = "PHONE"
    /\ ~childPickerOpen
    /\ childPickerOpen' = TRUE
    /\ UNCHANGED <<activityState, dialogMode, cooldownActive, qrWorker, qrTokenLive,
                   phoneWorker, phoneGen, phoneSent, codeConsumed, verifyOutcome, cookieHasSession,
                   emittedCookieValid, uiBusy, sessionSignedIn, closing>>

DismissChildAreaPicker ==
    /\ childPickerOpen = TRUE
    /\ childPickerOpen' = FALSE
    /\ UNCHANGED <<activityState, dialogMode, cooldownActive, qrWorker, qrTokenLive,
                   phoneWorker, phoneGen, phoneSent, codeConsumed, verifyOutcome, cookieHasSession,
                   emittedCookieValid, uiBusy, sessionSignedIn, closing>>

\* Action 5: Click "获取验证码" -> manager.sendPhoneCode() (BUG-C2)
ClickSendPhoneCode ==
    /\ activityState = "RESUMED"
    /\ dialogMode = "PHONE"
    /\ ~uiBusy
    /\ phoneWorker = "IDLE"
    /\ phoneGen < 3
    /\ IF closing \/ sessionSignedIn THEN
           /\ uiBusy' = IF Patched THEN FALSE ELSE TRUE
           /\ UNCHANGED <<qrWorker, qrTokenLive, phoneWorker, phoneGen, phoneSent,
                          codeConsumed, verifyOutcome, cookieHasSession>>
       ELSE
           /\ uiBusy' = TRUE
           /\ qrWorker' = "IDLE"
           /\ qrTokenLive' = FALSE
           /\ phoneWorker' = "SENDING"
           /\ phoneGen' = phoneGen + 1
           /\ verifyOutcome' = "NONE"
           /\ UNCHANGED <<phoneSent, codeConsumed, cookieHasSession>>
    /\ UNCHANGED <<activityState, dialogMode, childPickerOpen, cooldownActive,
                   emittedCookieValid, sessionSignedIn, closing>>

\* Action 6: sendCode succeeds -> enables OTP entry & starts UI cooldown ticker
SendCodeSucceeds ==
    /\ phoneWorker = "SENDING"
    /\ phoneWorker' = "IDLE"
    /\ phoneSent' = TRUE
    /\ codeConsumed' = FALSE
    /\ verifyOutcome' = "NONE"
    /\ uiBusy' = FALSE
    /\ cooldownActive' = (dialogMode = "PHONE" /\ activityState = "RESUMED")
    /\ UNCHANGED <<activityState, dialogMode, childPickerOpen, qrWorker, qrTokenLive,
                   phoneGen, cookieHasSession, emittedCookieValid, sessionSignedIn, closing>>

\* Action 7: Click "验证登录" -> manager.verifyPhoneCode() (BUG-C2)
ClickVerifyPhoneCode ==
    /\ activityState = "RESUMED"
    /\ dialogMode = "PHONE"
    /\ ~uiBusy
    /\ phoneWorker = "IDLE"
    /\ phoneSent = TRUE
    /\ ~codeConsumed
    /\ phoneGen < 3
    /\ IF closing \/ sessionSignedIn THEN
           /\ uiBusy' = IF Patched THEN FALSE ELSE TRUE
           /\ UNCHANGED <<phoneWorker, phoneGen, phoneSent, codeConsumed, verifyOutcome>>
       ELSE
           /\ uiBusy' = TRUE
           /\ phoneWorker' = "VERIFYING"
           /\ phoneGen' = phoneGen + 1
           /\ phoneSent' = FALSE
           /\ codeConsumed' = TRUE
           /\ verifyOutcome' = "NONE"
    /\ UNCHANGED <<activityState, dialogMode, childPickerOpen, cooldownActive,
                   qrWorker, qrTokenLive, cookieHasSession, emittedCookieValid,
                   sessionSignedIn, closing>>

\* Action 8: verifyCode encounters transient transport IOException / 5xx before sessionid (BUG-PLC-1)
VerifyTransportError ==
    /\ phoneWorker = "VERIFYING"
    /\ phoneWorker' = "IDLE"
    /\ uiBusy' = FALSE
    /\ verifyOutcome' = "TRANSPORT_ERR"
    /\ IF Patched THEN
           \* Patched: rolls back BOTH sent=TRUE and submittedCodes.remove(code)
           /\ phoneSent' = TRUE
           /\ codeConsumed' = FALSE
       ELSE
           \* Unpatched BUG-PLC-1: leaves sent=FALSE & codeConsumed=TRUE, locking out a valid OTP
           UNCHANGED <<phoneSent, codeConsumed>>
    /\ UNCHANGED <<activityState, dialogMode, childPickerOpen, cooldownActive,
                   qrWorker, qrTokenLive, phoneGen, cookieHasSession,
                   emittedCookieValid, sessionSignedIn, closing>>

\* Action 9: verifyCode encounters business wrong-OTP error 1102/1202 (keeps code consumed, restores sent)
VerifyBusinessWrongCode ==
    /\ phoneWorker = "VERIFYING"
    /\ phoneWorker' = "IDLE"
    /\ uiBusy' = FALSE
    /\ phoneSent' = TRUE
    /\ verifyOutcome' = "BUSINESS_ERR"
    /\ UNCHANGED <<activityState, dialogMode, childPickerOpen, cooldownActive,
                   qrWorker, qrTokenLive, phoneGen, codeConsumed, cookieHasSession,
                   emittedCookieValid, sessionSignedIn, closing>>

\* Action 10: verifyCode passport HTTP succeeds -> enters buildSession() (with or without session cookies)
VerifyEnterBuildSession(hasSessionCookie) ==
    /\ phoneWorker = "VERIFYING"
    /\ phoneWorker' = "BUILDING"
    /\ cookieHasSession' = hasSessionCookie
    /\ verifyOutcome' = "POST_AUTH"
    /\ UNCHANGED <<activityState, dialogMode, childPickerOpen, cooldownActive,
                   qrWorker, qrTokenLive, phoneGen, phoneSent, codeConsumed,
                   emittedCookieValid, uiBusy, sessionSignedIn, closing>>

\* Action 11: buildSession() completes (BUG-PLC-2: concurrent cancel cleared cookies before buildSession)
BuildSessionCompletes ==
    /\ phoneWorker = "BUILDING"
    /\ phoneWorker' = "IDLE"
    /\ uiBusy' = FALSE
    /\ IF cookieHasSession THEN
           /\ sessionSignedIn' = TRUE
           /\ emittedCookieValid' = TRUE
           /\ dialogMode' = "NONE"
           /\ childPickerOpen' = FALSE
           /\ cooldownActive' = FALSE
           /\ phoneSent' = FALSE
           /\ codeConsumed' = FALSE
       ELSE IF Patched THEN
           \* Patched: buildSession asserts sessionid/sessionid_ss present; rejects empty session
           /\ UNCHANGED <<sessionSignedIn, emittedCookieValid, dialogMode,
                          childPickerOpen, cooldownActive, phoneSent, codeConsumed>>
       ELSE
           \* Unpatched BUG-PLC-2: emitted an undecodable session without sessionid cookies!
           /\ sessionSignedIn' = TRUE
           /\ emittedCookieValid' = FALSE
           /\ dialogMode' = "NONE"
           /\ childPickerOpen' = FALSE
           /\ cooldownActive' = FALSE
           /\ phoneSent' = FALSE
           /\ codeConsumed' = FALSE
    /\ UNCHANGED <<activityState, qrWorker, qrTokenLive, phoneGen, verifyOutcome, cookieHasSession, closing>>

\* Action 12: Concurrent logout/close starts while dialog is open
StartClosing ==
    /\ activityState = "RESUMED"
    /\ ~closing
    /\ closing' = TRUE
    /\ UNCHANGED <<activityState, dialogMode, childPickerOpen, cooldownActive,
                   qrWorker, qrTokenLive, phoneWorker, phoneGen, phoneSent,
                   codeConsumed, verifyOutcome, cookieHasSession, emittedCookieValid,
                   uiBusy, sessionSignedIn>>

\* Action 13: User cleanly closes account dialog
CloseDialogCleanly ==
    /\ activityState = "RESUMED"
    /\ dialogMode \in {"QR", "PHONE"}
    /\ dialogMode' = "NONE"
    /\ childPickerOpen' = FALSE
    /\ cooldownActive' = FALSE
    /\ uiBusy' = FALSE
    /\ qrWorker' = "IDLE"
    /\ qrTokenLive' = FALSE
    /\ phoneWorker' = "IDLE"
    /\ phoneSent' = FALSE
    /\ codeConsumed' = FALSE
    /\ verifyOutcome' = "NONE"
    /\ cookieHasSession' = FALSE
    /\ UNCHANGED <<activityState, phoneGen, emittedCookieValid, sessionSignedIn, closing>>

\* Action 14: Activity onStop() or onDestroy() calls TvTools.close() (BUG-C1)
ActivityStopOrDestroy(nextState) ==
    /\ activityState = "RESUMED"
    /\ nextState \in {"STOPPED", "DESTROYED"}
    /\ activityState' = nextState
    /\ dialogMode' = "NONE"
    /\ uiBusy' = FALSE
    /\ IF Patched THEN
           \* Patched: TvTools.close() synchronously invokes dialogCleanup -> closes childPicker, stops ticker, cancels workers
           /\ childPickerOpen' = FALSE
           /\ cooldownActive' = FALSE
           /\ qrWorker' = "IDLE"
           /\ qrTokenLive' = FALSE
           /\ phoneWorker' = "IDLE"
           /\ phoneSent' = FALSE
           /\ codeConsumed' = FALSE
           /\ verifyOutcome' = "NONE"
           /\ cookieHasSession' = FALSE
       ELSE
           \* Unpatched BUG-C1: TvTools.close() only called dialog?.dismiss() (async) -> leaks childPicker & cooldownTicker!
           UNCHANGED <<childPickerOpen, cooldownActive, qrWorker, qrTokenLive,
                       phoneWorker, phoneSent, codeConsumed, verifyOutcome, cookieHasSession>>
    /\ UNCHANGED <<phoneGen, emittedCookieValid, sessionSignedIn, closing>>

\* Action 15: Activity resumes from STOPPED, or terminal stutter once DESTROYED
ActivityResume ==
    /\ activityState = "STOPPED"
    /\ activityState' = "RESUMED"
    /\ UNCHANGED <<dialogMode, childPickerOpen, cooldownActive, qrWorker, qrTokenLive,
                   phoneWorker, phoneGen, phoneSent, codeConsumed, verifyOutcome, cookieHasSession,
                   emittedCookieValid, uiBusy, sessionSignedIn, closing>>

TerminalStutter ==
    /\ activityState = "DESTROYED"
    /\ UNCHANGED vars

Next ==
    \/ OpenQrDialog
    \/ QrLoginEndsOrFails
    \/ OpenPhoneDialog
    \/ OpenChildAreaPicker
    \/ DismissChildAreaPicker
    \/ ClickSendPhoneCode
    \/ SendCodeSucceeds
    \/ ClickVerifyPhoneCode
    \/ VerifyTransportError
    \/ VerifyBusinessWrongCode
    \/ \E hasSess \in BOOLEAN : VerifyEnterBuildSession(hasSess)
    \/ BuildSessionCompletes
    \/ StartClosing
    \/ CloseDialogCleanly
    \/ \E st \in {"STOPPED", "DESTROYED"} : ActivityStopOrDestroy(st)
    \/ ActivityResume
    \/ TerminalStutter

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* SAFETY INVARIANTS (Pure Operational Predicates — Zero Synthetic Flags)
\* =========================================================================

\* INV-1 (BUG-C1): Stopping/destroying Activity or leaving Phone dialog leaks zero childPicker windows or cooldown tickers
NoChildWindowOrTickerLeak ==
    (activityState # "RESUMED" \/ dialogMode # "PHONE") =>
        (~childPickerOpen /\ ~cooldownActive)

\* INV-2 (BUG-C3): QR polling worker and Phone SMS worker are strictly mutually exclusive
QrPhoneMutuallyExclusive ==
    ~(qrWorker = "RUNNING" /\ phoneWorker # "IDLE")

\* INV-3 (BUG-C2): Phone dialog is never stuck busy ("发送中…"/"登录中…") when no phone worker task is running
NoStuckBusyUi ==
    (dialogMode = "PHONE" /\ phoneWorker = "IDLE") => ~uiBusy

\* INV-4 (BUG-PLC-2): A signed-in session is never emitted without verified session cookies
ValidSessionOnly ==
    sessionSignedIn => emittedCookieValid

\* INV-5 (BUG-QR-1): Once QR worker is idle, QrLoginClient never leaves a stale live token
NoStaleQrTokenOnFail ==
    (qrWorker = "IDLE") => ~qrTokenLive

\* INV-6 (BUG-PLC-1): Transport error during OTP verification preserves sent & unconsumed OTP for retry
NoValidOtpLockout ==
    (dialogMode = "PHONE" /\ phoneWorker = "IDLE" /\ verifyOutcome = "TRANSPORT_ERR") =>
        (phoneSent /\ ~codeConsumed)

AllSafetyInvariants ==
    /\ TypeOK
    /\ NoChildWindowOrTickerLeak
    /\ QrPhoneMutuallyExclusive
    /\ NoStuckBusyUi
    /\ ValidSessionOnly
    /\ NoStaleQrTokenOnFail
    /\ NoValidOtpLockout

=============================================================================
