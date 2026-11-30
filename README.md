# Order matching system

## Design Goals
This project is a simulation of Java may be used in high frequency trading, so it is written in a more procedural/data driven way than standard Java.
- No object allocation after the program is initialised, everything (orders, price levels, events, buffers) is created at startup and reused. This keeps the garbage collector from being called on the hot path.
- Low latency, a single thread owns each piece of state so no locks are needed, and data only crosses between threads through the disruptor rings.
- Procedural/data driven style, plain data objects, object pools and flyweight events rather than a deep class hierarchy.

## Trade lifecycle in this system
### High level
![High level architecture diagram](static/highLevelArchitecture.svg)

Client connects to exchange via the Ingress Gateway (backed by Netty) and submits either a market/limit buy/sell order (over TCP using the FIX protocol) to the matching engine which will find a matching
buy/sell order to then execute the trade.

### Lower level
#### Inbound (Orders)
![Inbound order flow architecture diagram](static/inboundFlow.svg)

Orders sent from clients arrive at the Fix Frame Decoder which splits the incoming byte stream into one Frame per FIX message, checking BodyLength and CheckSum and drops garbled data. These frames are then sent to the Fix Session Handler which is in charge of: parsing the frame (as per the [Rules of Engagement Doc](docs/RULES_OF_ENGAGEMENT.md)) with the Fix Parser, registering with the Session Directory (maps a client to its live session so the engine replies can be routed back to it) at Logon and checking rules with the Session Registry (enforces one logon per CompID, not relevant for inbound orders), and sending session level messages to clients with the Fix Encoder. Valid orders are then sent to the Order Sink which will then forward the order to the inbound disruptor ring and then the matching engine. 

Inbound is handled by 2 threads:
- Boss thread: Netty boss thread that accepts new TCP connections, hands each one to worker thread
- Worker thread: Netty worker thread that for each connection reads, frames, parses, enforces session rules, maintains timers, encodes and writes. Also publishes valid orders into inbound disruptor ring and consumes from outbound ring.

Only using one worker thread to handle input is made possible as Netty registers all sockets with Linux's epoll (if unavailable uses NIO), no work on worker thread blocks to prevent a slow connection from blocking other connections.

#### Outbound (Engine Replies)
![Outbound engine replies flow architecture diagram](static/outboundFlow.svg)

Currently the engine replies only to a new order being rejected or why an order cancel request got rejected. The engine is run on one thread to ensure correctness, and allow for low latency with no locks being used. The Engine Event Handler is the sole consumer of the inbound ring where each InboundEvent is turned into a MatchingEngine call. The RingEngineResponses is the sole producer for the outbound ring. The outbound ring has no consumer thread, rather the Netty worker thread reads the ring with an EventPoller (reads whatever has arrived in the ring and then returns). The inbound ring is locked to the matching engine thread as the only thing that thread does is match trades. 

At the end of each engine batch RingEngineResponses signals the Netty worker thread, which schedules a drain on its event loop (only one wake up is pending at a time, so a batch of many replies is still one drain). The Outbound Dispatcher then polls every reply from the ring and looks up the session in the Session Directory by client and session id. If that session has ended since the order was sent the reply is dropped. Otherwise the Fix Session Handler encodes the reply with the Fix Encoder, gives it that session's next sequence number and writes it. Once the ring is drained every session with replies waiting is flushed to its socket.

#### Matching Engine
The matching engine runs on its own thread and is the only thing that touches the order book, so nothing in it needs locks. Each InboundEvent from the Engine Event Handler becomes either a new order or a cancel order call.

A new order goes through these steps:
1. The ClOrdID must be strictly higher than the client's last one (orders and cancels share the same sequence), otherwise it is rejected. From here on the ClOrdID is used up, even if the order is rejected in the next step.
2. Capacity is checked before matching, if a limit order would need a new price level and none are free, or there are no free orders left, it is rejected with "Order book full".
3. The order is taken from the order pool and matched against the other side of the book with price-time priority, best price first and oldest order first within a price. A limit order matches while it crosses the spread and whatever is left rests in the book at its price. A market order matches until it is filled or that side of the book is empty, anything left is discarded and never rests.

Order book:
- Each side is a TreeMap of price to PriceLevel (bids highest first, asks lowest first). The TreeMap is only used when a new price level is created, to find its neighbours.
- Price levels are linked from best to worst and the book keeps a pointer to the best bid and best ask, so matching and reading the top of the book are O(1).
- Each PriceLevel holds a doubly linked queue of orders, so adding at the back, filling from the front and cancelling from the middle are all O(1).

Pools and lookups:
- All Orders (1M) and PriceLevels (100k) are created at startup and kept in free-list pools. Filled or cancelled orders and empty price levels go back to the pool rather than becoming garbage.
- The LiveOrderIndex is an open addressing hash table from (client, ClOrdID) to resting order, so a cancel can find its order without allocating. A cancel must name a resting order of the same client and match its side, symbol and quantity, otherwise an OrderCancelReject is sent.

## Feature Set
- Clients can submit market and limit orders.
- Clients can cancel resting orders.
- FIX 4.4 session layer: Logon, Heartbeat, TestRequest, Logout and Reject
- Price-time priority matching with O(1) best bid/ask
- Capacity limits of 1M orders and 100k price levels
- "Exchange busy" reject when the inbound ring is full
- Zero allocation in the parser, encoder and disruptor rings, checked by tests
- Single symbol (AAPL), Day orders only

## Limitations
- No ExecutionReports yet, so a client never learns that its order was accepted or filled
- No resend/gap fill of FIX messages and no persistence, everything is lost on restart
- The order book still allocates, TreeMap/HashMap box the price keys
- Only one Netty worker thread

## Tech Stack
- Java 21
- Netty 4.2
- LMAX Disruptor 4.0
- JUnit 5

## Build, Run and Test
Requires Java 21 and Maven.

Build:
```
mvn package
```

Run tests:
```
mvn test
```

Run the exchange (defaults to 127.0.0.1:9876, port 0 picks any free port):
```
java -jar target/order-matching-system-1.0-SNAPSHOT.jar [host] [port]
```

Ctrl-C logs every client out before the exchange stops.

Exit codes:
- 1: engine halted
- 2: bad arguments
- 3: failed to start (e.g. port in use, unknown host)

## How to Connect
TODO

## Performance
TODO

## Project File Structure
```
order-matching-system/
├── .gitignore
├── README.md
├── pom.xml
├── docs/
│   └── RULES_OF_ENGAGEMENT.md  # FIX messages and rules clients must follow
├── static/                     # Architecture diagrams (svg and excalidraw sources)
└── src/
    ├── main/java/com/quant/
    │   ├── Main.java           # Entry point, parses arguments and handles shutdown
    │   ├── Exchange.java       # Wires the engine, disruptor rings and ingress gateway together
    │   └── clob/
    │       ├── ingress/        # Netty TCP Server, FIX Framer/Parser/Encoder, sessions, outbound dispatcher
    │       ├── disruptor/      # Inbound and outbound ring buffers and their events
    │       ├── engine/         # Matching engine, order book, pools and live order index
    │       └── egress/         # Empty, for future logging (see Extensions)
    ├── main/resources/
    │   ├── application.properties  # Empty
    │   └── db/migration/       # Empty
    └── test/java/com/quant/    # Tests for each package
```

## Extensions
- Add logging with kdb+ database
- Extend to multiple instruments
- Introduce "equalised access" problem for client connections
- More order types e.g. stop loss
