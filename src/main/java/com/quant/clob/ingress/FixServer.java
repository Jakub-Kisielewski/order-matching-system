package com.quant.clob.ingress;

import java.nio.charset.StandardCharsets;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.GlobalEventExecutor;

import com.quant.clob.disruptor.OutboundRing;

/**
 * The FIX TCP server: listens on a port, gives every accepted connection its own
 * FixFrameDecoder → FixSessionHandler pipeline, and shuts down by logging every client out.
 *
 * Threads: one boss thread accepts connections, and one worker thread does all reading, writing
 * and session logic for every connection. With a single worker, OrderSink is only ever called from
 * one thread, so the Disruptor can use its single producer mode.
 *
 * Uses Linux's native epoll transport when it's available, NIO otherwise.
 *
 * Engine replies (step 9): with an OutboundRing, an OutboundDispatcher drains it on the worker
 * thread and hands each reply to its session through the SessionDirectory. Both rely on there being
 * exactly one worker thread, so every session and the dispatcher share it. More worker threads would
 * need one outbound ring and one directory per thread.
 *
 * Start up: engine (OrderSink) first, then start(). Shut down: stop(), then the engine.
 */
final class FixServer {

  record Config(String host, int port, boolean preferEpoll) {
    static final String DEFAULT_HOST = "127.0.0.1";
    static final int DEFAULT_PORT = 9876;

    static Config defaults() {
      return new Config(DEFAULT_HOST, DEFAULT_PORT, true);
    }
  }

  static final int WORKER_THREADS = 1;
  static final Duration DEFAULT_LOGOUT_WAIT = Duration.ofSeconds(30); // the RoE's wait for a deliberate Logout reply
  static final byte[] TEXT_SHUTDOWN = "Exchange shutting down".getBytes(StandardCharsets.US_ASCII);

  private static final int SO_BACKLOG = 128;
  // outbound data queued for one client before the channel reports itself unwritable.
  // there is no slow client policy yet (the RoE doesn't cover it), so this only marks the limit
  private static final WriteBufferWaterMark WRITE_BUFFER_WATER_MARK = new WriteBufferWaterMark(32 * 1024, 64 * 1024);
  private static final long STOP_POLL_MILLIS = 10;

  private final Config config;
  private final OrderSink orderSink;
  private final LongSupplier wallClock;
  private final SessionRegistry registry = new SessionRegistry();
  private final SessionDirectory directory = new SessionDirectory();
  private final OutboundDispatcher dispatcher; // null without an outbound ring

  private EventLoopGroup bossGroup;
  private EventLoopGroup workerGroup;
  private ChannelGroup connections;
  private Channel serverChannel;
  private boolean usesEpoll;

  // without engine replies: they are not delivered
  FixServer(Config config, OrderSink orderSink, LongSupplier wallClock) {
    this(config, orderSink, wallClock, null);
  }

  FixServer(Config config, OrderSink orderSink, LongSupplier wallClock, OutboundRing outboundRing) {
    this.config = config;
    this.orderSink = orderSink;
    this.wallClock = wallClock;
    this.dispatcher = outboundRing == null ? null : new OutboundDispatcher(outboundRing, directory);
  }

  // binds and returns once the server is accepting connections. a failed bind (e.g. port in use)
  // stops the threads again and throws, so the exchange never runs half started
  void start() throws InterruptedException {
    if (serverChannel != null) throw new IllegalStateException("FixServer already started");

    usesEpoll = config.preferEpoll() && Epoll.isAvailable();
    IoHandlerFactory ioHandlerFactory = usesEpoll ? EpollIoHandler.newFactory() : NioIoHandler.newFactory();
    Class<? extends ServerChannel> serverChannelClass = usesEpoll ? EpollServerSocketChannel.class : NioServerSocketChannel.class;

    bossGroup = new MultiThreadIoEventLoopGroup(1, ioHandlerFactory);
    workerGroup = new MultiThreadIoEventLoopGroup(WORKER_THREADS, ioHandlerFactory);
    connections = new DefaultChannelGroup("fix-connections", GlobalEventExecutor.INSTANCE);
    if (dispatcher != null) {
      dispatcher.start(workerGroup.next()); // the only worker event loop, shared with every session
    }

    ServerBootstrap bootstrap = new ServerBootstrap()
        .group(bossGroup, workerGroup)
        .channel(serverChannelClass)
        .option(ChannelOption.SO_BACKLOG, SO_BACKLOG)
        .option(ChannelOption.SO_REUSEADDR, true)
        .childOption(ChannelOption.TCP_NODELAY, true)
        .childOption(ChannelOption.SO_KEEPALIVE, false) // FIX heartbeats detect dead connections
        .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
        .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WRITE_BUFFER_WATER_MARK)
        .childHandler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(SocketChannel channel) {
            connections.add(channel); // removed automatically when the channel closes
            FixSessionHandler.configurePipeline(channel.pipeline(), registry, directory, orderSink, wallClock);
          }
        });

    try {
      serverChannel = bootstrap.bind(config.host(), config.port()).sync().channel();
    } catch (InterruptedException e) {
      shutDownThreads();
      throw e;
    } catch (Exception e) {
      // sync() rethrows the bind failure as it is, e.g. a java.net.BindException, which is checked but undeclared
      shutDownThreads();
      throw new IllegalStateException("Could not start FIX server on " + config.host() + ":" + config.port(), e);
    }
  }

  void stop() {
    stop(DEFAULT_LOGOUT_WAIT);
  }

  // 1. stop accepting connections 2. deliberate Logout to every session 3. wait for the replies,
  // up to logoutWait 4. close whatever is left 5. stop the threads. safe to call more than once
  void stop(Duration logoutWait) {
    if (serverChannel == null) return;
    serverChannel.close().syncUninterruptibly();

    for (Channel connection : connections) {
      FixSessionHandler session = connection.pipeline().get(FixSessionHandler.class);
      if (session != null) session.logout(TEXT_SHUTDOWN); // runs on the connection's own thread
    }

    long deadline = System.nanoTime() + logoutWait.toNanos();
    while (!connections.isEmpty() && System.nanoTime() < deadline) {
      try {
        Thread.sleep(STOP_POLL_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }

    connections.close().awaitUninterruptibly();
    shutDownThreads();
    serverChannel = null;
  }

  // the port actually bound, useful when the config asked for port 0 (any free port)
  int port() {
    return ((InetSocketAddress) serverChannel.localAddress()).getPort();
  }

  boolean usesEpoll() {
    return usesEpoll;
  }

  boolean isTerminated() {
    return bossGroup != null && bossGroup.isTerminated() && workerGroup.isTerminated();
  }

  ChannelGroup connections() {
    return connections;
  }

  OutboundDispatcher dispatcher() {
    return dispatcher;
  }

  SessionRegistry registry() {
    return registry;
  }

  private void shutDownThreads() {
    // no quiet period: everything has already been closed by the time this runs
    workerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    bossGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
  }
}
