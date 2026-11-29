# Rules of Engagement
This document specifies the subset of FIX 4.4 this order matching system accepts.

Field separator is SOH (`0x01`), shown as `|` below.

## Supported MsgTypes

| MsgType | Name | Direction |
|---|---|---|
| A | Logon | Both |
| 0 | Heartbeat | Both |
| 1 | Test Request | Both |
| 3 | Reject | Both |
| 5 | Logout | Both |
| D | NewOrderSingle | Inbound (client → exchange) |
| F | Order Cancel Request | Inbound (client → exchange) |
| 9 | Order Cancel Reject | Outbound (exchange → client) |

Any other MsgType receives a session Reject with `373=11` (Invalid MsgType).

## General rules
- Each message lists **required** tags (must be present) and **optional** tags (accepted if present).
- Every field must have the form `<tag>=<value>`, where the tag is a positive integer made only of digits. A field that doesn't (no `=`, an empty tag, or a non-digit in the tag) receives a session Reject with `373=0` (Invalid tag number).
- A field with an empty value (e.g. `44=`) receives a session Reject with `373=4` (Tag specified without a value).
- Tags not listed for a message are ignored.
- A supported tag that appears more than once in a message receives a session Reject with `373=13` (Tag appears more than once). Repeated tags that aren't supported for that message are ignored like any other unsupported tag.
- Apart from `8`, `9`, `35` (first, second, third) and `10` (last), fields may appear in any order. Header fields (`49`, `56`, `34`, `52`) are not required to come before body fields, and `373=14` (Tag specified out of required order) is never sent.
- If a message has more than one problem, only the first one found is reported.

## Standard header and trailer
Required on every message, in both directions.

| Tag | Name | Rule |
|---|---|---|
| 8 | BeginString | Must be the first field. Must be `FIX.4.4` |
| 9 | BodyLength | Must be the second field. Byte count from after the SOH ending `9=` up to and including the SOH before `10=` |
| 35 | MsgType | Must be the third field |
| 49 | SenderCompID | Inbound: must be one of the client CompIDs and match the CompID that logged on for this session. Outbound: `EXCH` |
| 56 | TargetCompID | Inbound: must be `EXCH`. Outbound: the client's CompID |
| 34 | MsgSeqNum | Positive integer, see Sequence numbers |
| 52 | SendingTime | UTCTimestamp, see Data formats |
| 10 | CheckSum | Must be the last field. Sum of all bytes from `8=` up to and including the SOH before `10=`, mod 256, as exactly 3 digits |

Header violations:
- **Garbled message** (`8`, `9`, `35` not first, second and third; BodyLength wrong; CheckSum wrong): dropped silently, no response, and the expected inbound sequence number is not incremented.
- **BeginString is not `FIX.4.4`**: exchange sends Logout, then disconnects. Before a successful Logon the client's CompID isn't known, so the exchange disconnects without sending anything (see Logout sequence).
- **CompID problem** (`49` or `56` wrong): exchange sends Logout, then disconnects.
- **Missing or badly formatted `34`** (not a positive integer, e.g. `34=0` or `34=2a`): exchange sends Logout, then disconnects. A Reject can't be sent because it needs a valid sequence number for `45` RefSeqNum. A badly formatted `34` is treated exactly like a missing one.
- **Missing required header tag** (`49`, `52`, `56`): session Reject with `373=1`.
- **Badly formatted `52`**: session Reject with `373=6`.

## Data formats

| Type | Format | Example |
|---|---|---|
| Price | Digits, a `.`, then exactly 2 digits. No sign. Must be greater than 0. Maximum `21474836.47` | `10.50`, `0.05` (not `10.5`, `10`, `10.500`, `0.00`) |
| Qty | Positive whole number, digits only. Maximum `2147483647` | `100` |
| UTCTimestamp | `YYYYMMDD-HH:MM:SS` or `YYYYMMDD-HH:MM:SS.sss`, UTC. Outbound always includes milliseconds | `20261128-09:30:00.000` |
| char | Single character | `1` |
| ClOrdID | Positive whole number, digits only, 1 to 18 digits. Used by `11` ClOrdID and `41` OrigClOrdID | `1001` |
| Identifier | 1 to 20 bytes of printable ASCII. Used by `112` TestReqID | `TEST1` |
| Text | Free text. Inbound `58` longer than 128 bytes is truncated to 128 bytes for logging and is not rejected | `Logging out` |

Prices are converted to an integer number of ticks internally (tick size 0.01, so `10.50` → `1050`). Because every price must have exactly 2 decimal places, every valid price is on a tick.

The Price and Qty maximums are the largest values the engine can store (a 32-bit signed integer, in ticks for prices). Larger values receive a session Reject with `373=5`.

An Identifier that is longer than 20 bytes, or contains a byte outside printable ASCII (`0x20`–`0x7E`), receives a session Reject with `373=5`.

A ClOrdID that contains a non-digit receives a session Reject with `373=6`. One with more than 18 digits, or equal to 0, receives a session Reject with `373=5`. ClOrdIDs are compared as numbers, so `007` is the same ClOrdID as `7`.

## Supported CompIDs
- `EXCH` = exchange
- `CLIENT1` … `CLIENT100` = clients

Multiple clients may be connected at the same time. Each CompID may have at most one live session.

## Sessions

### Sequence numbers
- Each session has two independent sequence numbers, one per direction.
- Sequence numbers reset to 1 on each logon (see Logon, `141=Y`).
- Inbound `34` higher than expected (gap): exchange sends Logout, then disconnects. Resend requests are not supported.
- Inbound `34` lower than expected: exchange sends Logout, then disconnects.

### Logon sequence
1. The first message on a new connection must be a Logon. If anything else arrives first, the exchange disconnects without responding.
2. If no Logon arrives within 10 seconds of the connection opening, the exchange disconnects without responding.
3. The exchange validates the Logon. If it's valid, the exchange responds with its own Logon. Both sides start at `34=1`.
4. If `49` is missing or isn't one of the client CompIDs, the exchange disconnects without sending anything, because it doesn't know which client to address.
5. If the Logon is otherwise invalid (bad `98`, `108` or `141`, or `56` not `EXCH`), the exchange sends Logout with a reason in `58`, then disconnects.
6. If the CompID already has a live session, the exchange sends Logout to the new connection and closes it. The existing session is unaffected.
7. A Logon received on a session that is already logged on: the exchange sends Logout, then disconnects.

### Heartbeats and test requests
- Heartbeat interval is fixed at 30 seconds (`108=30`).
- Each side sends a Heartbeat if it has sent no other message for 30 seconds.
- If the exchange receives no message for 36 seconds (1.2 × 30), it sends a Test Request.
- If no Heartbeat echoing that `112` arrives within a further 30 seconds, the exchange sends Logout, then disconnects.
- When the exchange receives a Test Request, it immediately replies with a Heartbeat echoing `112`.

### Logout sequence
- On receiving a Logout, the receiving side replies with its own Logout, then the connection closes.
- **Logout because of an error.** Wherever these rules say the exchange "sends Logout, then disconnects" (sequence gap or sequence number too low, CompID problem, BeginString mismatch, missing or badly formatted `34`, Test Request timeout, invalid or duplicate Logon, a second Logon), the exchange closes the connection as soon as the Logout has been sent. It doesn't wait for a reply.
- **Deliberate Logout** (e.g. exchange shutdown). The exchange sends Logout, waits for the client's Logout reply, then closes. If no reply arrives within 30 seconds, it closes anyway.
- While waiting for that reply, the exchange ignores every inbound message except the client's Logout. Orders and cancels received in that time are not passed to the engine.
- **Unknown client.** When the exchange would send a Logout but doesn't know which client it's talking to (before a successful Logon, with `49` missing or not a client CompID), it closes the connection without sending anything.

## Exchange busy
- The exchange queues orders and cancels internally before matching them. If that queue is full when a NewOrderSingle (`D`) or Order Cancel Request (`F`) arrives, the message receives a session Reject with `373=99` (Other) and `58=Exchange busy`. `371` is not sent.
- The session stays logged on, and the Reject counts for sequence numbering like any other.
- The rejected message never reached the engine, so its ClOrdID is not used up. The client may send the same order again, with the same ClOrdID and a new MsgSeqNum, as long as it hasn't sent a message with a greater ClOrdID since (see Order identifiers).

## Capacity limits
- The order book holds at most 1,000,000 resting orders across all clients, and at most 100,000 price levels across both sides.
- Both limits are checked before any matching. A NewOrderSingle is rejected, without trading, if the book has no room for one more order, or if it is a limit order whose price has no existing level on its own side and no free price level is left. This applies even if the order would have matched in full.
- The rejection is a session Reject with `373=99` (Other) and `58=Order book full`. `371` is not sent. The order reached the engine, so its ClOrdID is used up.
- Order Cancel Requests are never rejected for capacity.

## Engine replies
Some messages are answered by the matching engine rather than by the session:

| Message | Engine reply | Fields |
|---|---|---|
| NewOrderSingle whose ClOrdID isn't greater than the client's previous one (see Order identifiers) | Session Reject (`35=3`) | `45` = the NewOrderSingle's `34`, `373=99`, no `371`, `58=ClOrdID must be greater than the previous one` |
| NewOrderSingle that doesn't fit (see Capacity limits) | Session Reject (`35=3`) | `45` = the NewOrderSingle's `34`, `373=99`, no `371`, `58=Order book full` |
| Order Cancel Request that can't be carried out | Order Cancel Reject (`35=9`) | See `9 - Order Cancel Reject` |

How engine replies are delivered:
- A reply is sent on the session the message arrived on, numbered with that session's outbound sequence numbers like any other message.
- Engine replies are sent in the order the engine made its decisions.
- Engine replies are produced separately from the session's own replies, so they can arrive after a session reply to a later message. For example, after a NewOrderSingle (`34=5`) and a Test Request (`34=6`), the Heartbeat answering the Test Request may arrive before the Reject for the NewOrderSingle. Use `45` (or `11`/`41` on an Order Cancel Reject) to match a reply to its message.
- Replies are sent while the connection is open, including after the exchange has sent a deliberate Logout.
- If the session has ended before the reply is ready (the client disconnected or logged out, or logged on again as a new session), the reply is not delivered.

## Order identifiers
- `11` ClOrdID is chosen by the client and is a number (see Data formats). Each ClOrdID a client sends must be greater than every ClOrdID that client has sent before during the trading day (the lifetime of the exchange process), across all of its sessions. Gaps are allowed: `1`, `2`, `5`, `9` is a valid sequence.
- New orders and cancel requests share one sequence. A cancel request needs its own ClOrdID, greater than the previous one, and it uses that ClOrdID up even though a cancel isn't an order.
- A ClOrdID is used up once its message reaches the engine, whatever happens next: it stays used after the order rests, fills, is cancelled or is rejected for the book being full, and after the cancel succeeds or is rejected. A message rejected before it reaches the engine (a session Reject for its content, or Exchange busy) doesn't use up its ClOrdID.
- Because ClOrdIDs only go up, a ClOrdID that isn't greater than the client's previous one is treated as a duplicate. A NewOrderSingle gets a session Reject with `373=99`. An Order Cancel Request gets an Order Cancel Reject with `102=6`.
- ClOrdIDs are namespaced per client, so two different clients may use the same ClOrdID.
- `37` OrderID is the exchange's internal integer order ID.

## Message definitions

### A - Logon
Direction: Both

| Tag | Name | Required | Rule |
|---|---|---|---|
| 98 | EncryptMethod | Y | Must be `0` (none) |
| 108 | HeartBtInt | Y | Must be `30` |
| 141 | ResetSeqNumFlag | Y | Must be `Y` |

The exchange's Logon response contains `98=0`, `108=30` and `141=Y`.

### 0 - Heartbeat
Direction: Both

| Tag | Name | Required | Rule |
|---|---|---|---|
| 112 | TestReqID | N | Identifier. Present only when answering a Test Request. Must echo that request's `112` |

### 1 - Test Request
Direction: Both

| Tag | Name | Required | Rule |
|---|---|---|---|
| 112 | TestReqID | Y | Identifier. Answered with a Heartbeat echoing it |

### 3 - Reject
Direction: Both

Sent by the exchange when an inbound message is well framed but can't be accepted. When received from a client, it is logged and gets no response.

| Tag | Name | Required | Rule |
|---|---|---|---|
| 45 | RefSeqNum | Y | `34` of the message being rejected |
| 371 | RefTagID | N | The tag that caused the rejection. The exchange always sends it when one specific tag is at fault |
| 373 | SessionRejectReason | N | Always sent by the exchange. Values below |
| 58 | Text | N | Always sent by the exchange. Human-readable reason |

`373` values used by the exchange:

| Value | Meaning | Used for |
|---|---|---|
| 0 | Invalid tag number | Malformed field: no `=`, an empty tag, or a non-digit in the tag |
| 1 | Required tag missing | A required tag is absent |
| 4 | Tag specified without a value | e.g. `44=` |
| 5 | Value is incorrect (out of range) for this tag | Unsupported values, e.g. `55` not `AAPL`, `59` not `0`, quantity `0`, `44` present on a market order, Price or Qty above the maximum, Identifier too long, ClOrdID `0` or longer than 18 digits |
| 6 | Incorrect data format for value | Value can't be parsed, e.g. `44=10.5`, `38=abc`, bad timestamp, a ClOrdID with a non-digit |
| 11 | Invalid MsgType | MsgType not in the supported list |
| 13 | Tag appears more than once | Duplicate tag in one message |
| 99 | Other | On a NewOrderSingle: ClOrdID not greater than the client's previous one (see Order identifiers), exchange busy (see Exchange busy), or order book full (see Capacity limits). Exchange busy also applies to Order Cancel Requests |

A rejected message still counts for sequence numbering: the expected inbound `34` is incremented.

### 5 - Logout
Direction: Both

| Tag | Name | Required | Rule |
|---|---|---|---|
| 58 | Text | N | Reason for the logout. The exchange always sends it |

### D - NewOrderSingle
Direction: Inbound

| Tag | Name | Required | Rule |
|---|---|---|---|
| 11 | ClOrdID | Y | ClOrdID format. Must be greater than every ClOrdID this client has sent during the trading day (see Order identifiers), otherwise a session Reject with `373=99` |
| 55 | Symbol | Y | Only `AAPL` |
| 54 | Side | Y | `1` = Buy, `2` = Sell |
| 60 | TransactTime | Y | UTCTimestamp |
| 38 | OrderQty | Y | Qty format. Must be greater than 0 |
| 40 | OrdType | Y | `1` = Market, `2` = Limit |
| 44 | Price | Conditional | Required when `40=2`. Must be absent when `40=1`. Price format |
| 59 | TimeInForce | N | Only `0` (Day). If absent, defaults to Day |

Invalid orders receive a session Reject (`35=3`) with the relevant `373` and `371`.

### F - Order Cancel Request
Direction: Inbound

| Tag | Name | Required | Rule |
|---|---|---|---|
| 41 | OrigClOrdID | Y | ClOrdID format. ClOrdID of the order to cancel. Must name a live (resting) order belonging to the same client |
| 11 | ClOrdID | Y | ClOrdID format. New ClOrdID for this cancel request. Must be greater than every ClOrdID this client has sent during the trading day, otherwise an Order Cancel Reject with `102=6` |
| 55 | Symbol | Y | Must match the original order |
| 54 | Side | Y | Must match the original order |
| 60 | TransactTime | Y | UTCTimestamp |
| 38 | OrderQty | Y | Must match the original order's `38` (the quantity originally ordered, not the quantity remaining) |

- Badly formatted or missing tags receive a session Reject (`35=3`), as for NewOrderSingle.
- A well-formed cancel that can't be carried out receives an Order Cancel Reject (`35=9`).
- A partially filled order is still live and can be cancelled.

### 9 - Order Cancel Reject
Direction: Outbound

| Tag | Name | Required | Rule |
|---|---|---|---|
| 37 | OrderID | Y | Internal order ID of the order named by `41`, or `NONE` if unknown |
| 11 | ClOrdID | Y | ClOrdID of the cancel request |
| 41 | OrigClOrdID | Y | `41` from the cancel request |
| 39 | OrdStatus | Y | Current status if the order is live: `0` = New, `1` = Partially filled. Otherwise `8` = Rejected |
| 434 | CxlRejResponseTo | Y | Always `1` (Order Cancel Request) |
| 102 | CxlRejReason | N | Always sent. Values below |
| 58 | Text | N | Always sent. Human-readable reason |

`102` values used by the exchange:

| Value | Meaning | Used for | `58` |
|---|---|---|---|
| 0 | Too late to cancel | The order is no longer live (already filled or cancelled) | `Too late to cancel` |
| 1 | Unknown order | No order with that `41` exists for this client. Also used for orders belonging to another client, so their existence isn't revealed | `Unknown order` |
| 6 | Duplicate ClOrdID received | The cancel request's own `11` isn't greater than the client's previous ClOrdID | `Duplicate ClOrdID` |
| 99 | Other | `54`, `55` or `38` don't match the original order | `Side, symbol or quantity does not match the order` |

An Order Cancel Reject is an engine reply: see Engine replies for how it is delivered.

## Not yet supported
- ExecutionReport (`35=8`). Until it's added:
  - Orders are not acknowledged.
  - Fills are not reported.
  - Successful cancels are not confirmed.
  - The unfilled remainder of a market order is discarded without notification.
- Resend requests and sequence gap recovery (`2`, `4`, `43` PossDupFlag).
- Order modification (`G`).
- Time in force other than Day.
- Per-client message rate limits.
