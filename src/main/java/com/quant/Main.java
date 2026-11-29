package com.quant;

import com.quant.clob.ingress.IngressGateway;

/**
 * Starts the exchange.
 *
 * Usage: java -jar order-matching-system.jar [host] [port]
 * Defaults to 127.0.0.1:9876. Port 0 picks any free port.
 *
 * Stops cleanly on Ctrl-C (or SIGTERM): a shutdown hook logs every client out, then stops the
 * engine. If the engine halts because of a bug, the process exits with status 1, which runs the
 * same shutdown hook.
 *
 * Exit status: 1 engine halted, 2 bad arguments, 3 could not start (e.g. port in use, unknown host).
 */
public class Main {

    private static final int HALTED_EXIT_STATUS = 1;
    private static final int USAGE_EXIT_STATUS = 2;
    private static final int START_FAILED_EXIT_STATUS = 3;

    public static void main(String[] args) throws Exception {
        if (args.length > 2) {
            usage("too many arguments");
        }
        String host = args.length > 0 ? args[0] : IngressGateway.DEFAULT_HOST;
        int port = args.length > 1 ? parsePort(args[1]) : IngressGateway.DEFAULT_PORT;

        Exchange exchange = new Exchange(host, port, () -> {
            System.err.println("Engine halted, shutting the exchange down");
            System.exit(HALTED_EXIT_STATUS);
        });
        try {
            exchange.start(); // stops its own threads again if it fails
        } catch (IllegalStateException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            System.err.println(e.getMessage() + ": " + cause);
            System.exit(START_FAILED_EXIT_STATUS);
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("Shutting down: logging clients out");
            exchange.stop();
            System.out.println("Exchange stopped");
        }, "shutdown"));

        System.out.println("Exchange listening on " + host + ":" + exchange.port());
        // main returns here: the engine and Netty threads keep the JVM running until shutdown
    }

    private static int parsePort(String text) {
        try {
            int port = Integer.parseInt(text);
            if (port < 0 || port > 65535) usage("port must be 0 to 65535: " + text);
            return port;
        } catch (NumberFormatException e) {
            usage("port is not a number: " + text);
            return -1; // unreachable, usage exits
        }
    }

    private static void usage(String problem) {
        System.err.println(problem);
        System.err.println("usage: java -jar order-matching-system.jar [host] [port]");
        System.exit(USAGE_EXIT_STATUS);
    }
}
