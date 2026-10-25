# FIX Protocol — Session Layer Messages

Session messages manage the FIX connection lifecycle. They are defined in FIX 4.4 and replicated with minor additions in FIXT 1.1. FIXT 1.1 differences are noted per message.

All session messages share a standard **header** and **trailer**:

## Standard Header (all messages)

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 8 | BeginString | String | Y | `FIX.4.4` or `FIXT.1.1` |
| 9 | BodyLength | Length | Y | Byte count of message body |
| 35 | MsgType | String | Y | See message type values below |
| 43 | PossDupFlag | Boolean | N | `Y` if message is a retransmission |
| 49 | SenderCompID | String | Y | Identifies the sender |
| 50 | SenderSubID | String | N | Optional sender sub-identifier |
| 52 | SendingTime | UTCTimestamp | Y | Time message was generated |
| 56 | TargetCompID | String | Y | Identifies the recipient |
| 57 | TargetSubID | String | N | Optional target sub-identifier |
| 34 | MsgSeqNum | SeqNum | Y | Sequence number |
| 97 | PossResend | Boolean | N | `Y` if message may be a duplicate |
| 122 | OrigSendingTime | UTCTimestamp | C | Required if PossDupFlag=Y |
| 115 | OnBehalfOfCompID | String | N | Third-party routing |
| 128 | DeliverToCompID | String | N | Third-party delivery |
| 1128 | ApplVerID | String | N | **FIXT 1.1 only** — overrides DefaultApplVerID for this message |

## Standard Trailer (all messages)

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 10 | CheckSum | String | Y | 3-digit modulo 256 checksum |
| 89 | Signature | Data | N | Digital signature |
| 93 | SignatureLength | Length | C | Required if Signature present |

---

## Logon (35=A)

Initiates or accepts a FIX session. The first message exchanged.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 98 | EncryptMethod | Int | Y | Always `0` (None) in practice |
| 108 | HeartBtInt | Int | Y | Heartbeat interval in seconds |
| 95 | RawDataLength | Length | C | Required if RawData present |
| 96 | RawData | Data | N | Used for logon authentication |
| 141 | ResetSeqNumFlag | Boolean | N | `Y` = reset sequence numbers to 1; also resets ClOrdID registry |
| 789 | NextExpectedMsgSeqNum | SeqNum | N | Sender's expected next incoming SeqNum |
| 383 | MaxMessageSize | Length | N | Maximum message size acceptor can receive |
| 384 | NoMsgTypes | NumInGroup | N | Messages supported |
| 372 | RefMsgType | String | C | MsgType within NoMsgTypes group |
| 385 | MsgDirection | Char | C | `S`=Send, `R`=Receive within NoMsgTypes group |
| 1137 | DefaultApplVerID | String | C | **FIXT 1.1 only** — required; default application version for the session |

**Session establishment flow:**
```
Initiator → Acceptor : Logon (35=A)
Acceptor → Initiator : Logon (35=A)  [echo back with HeartBtInt]
```

If sequence numbers are out of sync, the acceptor may respond with `ResendRequest` instead of or in addition to `Logon`.

---

## Logout (35=5)

Gracefully terminates a FIX session.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 58 | Text | String | N | Reason for logout |

**Logout flow:**
```
Initiator → Acceptor : Logout (35=5)
Acceptor → Initiator : Logout (35=5)  [echo acknowledgement]
```

After receiving a Logout, the connection is closed. The receiving side should not process further application messages after the Logout.

---

## Heartbeat (35=0)

Sent periodically to confirm session liveness. Also sent in response to a `TestRequest`.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 112 | TestReqID | String | C | Required if sent in response to a TestRequest; echo the TestReqID from the request |

**Heartbeat flow:**
```
Side A → Side B : Heartbeat (35=0)  [periodic, every HeartBtInt seconds]

Side A → Side B : TestRequest (35=1, TestReqID="X")
Side B → Side A : Heartbeat (35=0, TestReqID="X")
```

If a Heartbeat is not received within `HeartBtInt + transmission tolerance` seconds, the receiving side sends a `TestRequest`. If no response, the session is terminated.

---

## TestRequest (35=1)

Requests a `Heartbeat` response to confirm the counterparty is still alive.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 112 | TestReqID | String | Y | Arbitrary identifier echoed in the responding Heartbeat |

---

## ResendRequest (35=2)

Requests retransmission of messages within a sequence number range.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 7 | BeginSeqNo | SeqNum | Y | First sequence number requested |
| 16 | EndSeqNo | SeqNum | Y | Last sequence number requested; `0` = request all messages from BeginSeqNo to current |

**Gap fill flow:**
```
Side A detects gap (expected 100, received 105)
Side A → Side B : ResendRequest (BeginSeqNo=100, EndSeqNo=104)
Side B → Side A : SequenceReset (GapFillFlag=Y, NewSeqNo=101)  [if 100 was a session message]
Side B → Side A : ExecutionReport (SeqNum=101, PossDupFlag=Y)
... etc.
```

Session messages (Logon, Logout, Heartbeat, TestRequest, ResendRequest, SequenceReset) are **not** retransmitted; they are gap-filled with `SequenceReset (GapFillFlag=Y)`.

---

## SequenceReset (35=4)

Resets the incoming sequence number. Used in two ways:

1. **Gap Fill** (`GapFillFlag=Y`): Skips over session messages during gap fill
2. **Hard Reset** (`GapFillFlag=N`): Resets the sequence counter (use with caution — may indicate a problem)

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 36 | NewSeqNo | SeqNum | Y | New expected incoming sequence number |
| 123 | GapFillFlag | Boolean | N | `Y` = gap fill (normal); `N` or absent = hard reset |

---

## Reject (35=3)

Session-level rejection of a message that violated session rules. **Not** for business-level rejections (use `BusinessMessageReject` 35=j or `ExecutionReport` with `ExecType=Rejected` for those).

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 45 | RefSeqNum | SeqNum | Y | Sequence number of the rejected message |
| 371 | RefTagID | Int | N | Tag number that caused the rejection |
| 372 | RefMsgType | String | N | MsgType of the rejected message |
| 373 | SessionRejectReason | Int | N | See enumeration below |
| 58 | Text | String | N | Human-readable description |

### SessionRejectReason (tag 373) Values

| Value | Name | Description |
|-------|------|-------------|
| 0 | InvalidTagNumber | Tag not defined for this message |
| 1 | RequiredTagMissing | Required field absent |
| 2 | TagNotDefinedForThisMessageType | Valid tag but not for this MsgType |
| 3 | UndefinedTag | Tag number not defined in FIX |
| 4 | TagSpecifiedWithoutAValue | Tag present but empty |
| 5 | ValueIsIncorrect | Tag value out of range |
| 6 | IncorrectDataFormatForValue | Wrong data type |
| 7 | DecryptionProblem | Decryption failure |
| 8 | SignatureProblem | Signature verification failure |
| 9 | CompIDProblem | SenderCompID / TargetCompID mismatch |
| 10 | SendingTimeAccuracyProblem | SendingTime too far from current time |
| 11 | InvalidMsgType | MsgType not recognised |
| 12 | XMLValidationError | XML message failed schema validation |
| 13 | TagAppearsMoreThanOnce | Duplicate tag in message |
| 14 | TagSpecifiedOutOfRequiredOrder | Tag order violation |
| 15 | RepeatingGroupFieldsOutOfOrder | Repeating group field ordering |
| 16 | IncorrectNumInGroupCountForRepeatingGroup | NoXxx count mismatch |
| 17 | Non-DataValueIncludesFieldDelimiter | Embedded SOH in field |
| 18 | InvalidUnsupportedApplicationVersion | **FIXT 1.1 only** |
| 99 | Other | |

---

## BusinessMessageReject (35=j)

Application-level rejection of a valid but unprocessable message. Used when a message passes session validation but fails business processing (e.g., unknown symbol, throttle breach).

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 45 | RefSeqNum | SeqNum | N | Sequence number of the rejected message |
| 372 | RefMsgType | String | Y | MsgType of the rejected message |
| 379 | BusinessRejectRefID | String | N | Reference ID from the rejected message (e.g., ClOrdID) |
| 380 | BusinessRejectReason | Int | Y | See enumeration below |
| 58 | Text | String | N | Human-readable description |

### BusinessRejectReason (tag 380) Values

| Value | Name |
|-------|------|
| 0 | Other |
| 1 | UnknownID |
| 2 | UnknownSecurity |
| 3 | UnsupportedMessageType |
| 4 | ApplicationNotAvailable |
| 5 | ConditionallyRequiredFieldMissing |
| 6 | NotAuthorized |
| 7 | DeliverToFirmNotAvailableAtThisTime |
| 18 | InvalidPriceIncrement |
