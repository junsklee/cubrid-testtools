package com.navercorp.cubridqa.builder.tester;

import com.sun.net.httpserver.HttpExchange;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Keeps the connection of a request alive whose answer takes long. The Builder sends a case and waits on the same
 * connection until it has ended, which can be more than an hour, and a router or firewall between the two forgets a
 * connection on which nothing was said for some time: the answer then goes nowhere, and the Builder waits for hours.
 *
 * <p>So when the answer is not there after the time the Builder asked for, the status line goes out with {@link #HEADER}, and a
 * blank each time after that; JSON may begin with blanks. The real status then stands in the answer as "httpStatus".
 */
public final class AnswerBeat implements AutoCloseable {
    /** The seconds between two signs of life. In the Builder's request as a field, in the tester's answer as a header. */
    public static final String FIELD = "beatSeconds";
    public static final String HEADER = "X-Beat-Seconds";
    public static final String STATUS = "httpStatus";

    private static final ScheduledExecutorService CLOCK = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "answer-beat");
        t.setDaemon(true);
        return t;
    });

    private final HttpExchange exchange;
    private final Logger logger;
    private ScheduledFuture<?> beats;
    private long every;
    private OutputStream body;
    private boolean over;

    public AnswerBeat(HttpExchange exchange, Logger logger) {
        this.exchange = exchange;
        this.logger = logger;
    }

    /** @param everyMs 0: never, as for a Builder that does not ask for it */
    public synchronized void start(long everyMs) {
        if (everyMs <= 0 || beats != null || over) return;
        every = everyMs;
        beats = CLOCK.scheduleWithFixedDelay(this::beat, everyMs, everyMs, TimeUnit.MILLISECONDS);
    }

    private synchronized void beat() {
        if (over) return;
        try {
            if (body == null) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set(HEADER, String.valueOf(Math.max(1, every / 1000)));
                exchange.sendResponseHeaders(200, 0);   // 0: in pieces, the length is not known yet
                body = exchange.getResponseBody();
            }
            body.write(' ');
            body.flush();
        } catch (IOException | RuntimeException e) {
            // The Builder has closed the connection: the case ends as ever, and sending its answer says so
            logger.warning("No sign of life sent any more: " + e);
            beats.cancel(false);
        }
    }

    /** Sends the answer, and with it the last thing on this connection. */
    public synchronized void answer(int status, JSONObject payload) throws IOException {
        close();
        if (body == null) {
            new HttpResponseWriter().sendJson(exchange, status, payload);
            return;
        }
        if (status != 200) payload.put(STATUS, status);
        try (OutputStream os = body) {
            os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** No more signs of life. */
    @Override
    public synchronized void close() {
        over = true;
        if (beats != null) beats.cancel(false);
    }
}
