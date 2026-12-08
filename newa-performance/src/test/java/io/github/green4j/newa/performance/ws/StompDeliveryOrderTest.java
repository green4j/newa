/*
 * Copyright (c) 2023-2026 Anatoly Gudkov and others.
 *
 * Licensed under the MIT License.
 * See the LICENSE file in the project root for details.
 */

package io.github.green4j.newa.performance.ws;

import io.github.green4j.newa.performance.BenchmarkOptions;
import io.github.green4j.newa.performance.ws.spring.SpringWsApplication;
import io.github.green4j.newa.performance.ws.spring.SpringWsServer;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageHandler;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.support.ExecutorChannelInterceptor;
import org.springframework.messaging.support.ExecutorSubscribableChannel;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where an out of order STOMP stream comes from, established rather than assumed.
 * <p>
 * The chain is one publisher thread, one destination, one subscriber, one connection, and TCP under all of
 * it - so the order ought to survive, and the first suspect for a stream which arrives shuffled is the
 * benchmark's own client rather than the framework. This holds the framework to it with a different client
 * altogether - the JDK's, whose frames are handed over one at a time by the JDK's own thread.
 * <p>
 * {@code clientOutboundChannel} is an {@code ExecutorSubscribableChannel}: Boot gives it
 * {@code availableProcessors() * 2} threads, so two consecutive publications to one destination are two
 * tasks two threads may finish in either order. Whether they actually do in a given run depends on the
 * machine and its load, so the test does not wait for it to happen: it holds one message on its thread until
 * a later one has been handled. A pool which keeps no order lets the later one through on another thread and
 * the subscriber gets the two swapped, on any machine and at any rate; one which kept order would never hand
 * the later one over, and the hold would run out.
 */
public class StompDeliveryOrderTest {
    private static final long RATE = 5000;
    private static final int MESSAGES = 4000;
    private static final int TIMEOUT_SECONDS = 60;
    private static final int HOLD_SECONDS = 10;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    public void oneThreadOnTheOutboundChannelDeliversInOrder() throws Exception {
        final int outOfOrder = outOfOrderWith("1", null);
        assertEquals(0, outOfOrder,
                "With a single outbound thread the broker has nothing to reorder with, so a shuffled "
                        + "stream here would be the client's doing and not the framework's");
    }

    @Test
    public void theDefaultPoolLetsALaterMessageOvertake() throws Exception {
        final HoldFirst hold = new HoldFirst();
        final int outOfOrder = outOfOrderWith("0", hold); // 0 leaves Boot's own pool alone

        assertFalse(hold.ranOut,
                "Boot's outbound pool never handled a later publication while an earlier one was held on "
                        + "its thread, which would mean it keeps order and the shuffle seen in a benchmark "
                        + "run comes from somewhere else");
        assertTrue(outOfOrder > 0,
                "A later publication was handled while an earlier one was held, yet the subscriber got "
                        + "them in order, so the shuffle is not made by the outbound pool");
    }

    /**
     * @param outbound threads to pin the broker's outbound channel to, {@code "0"} to leave Boot's default
     * @param interceptor to add to the outbound channel, or null
     * @return how many messages arrived after one which was published later
     */
    private int outOfOrderWith(final String outbound,
                               final ExecutorChannelInterceptor interceptor) throws Exception {
        final String previous = System.getProperty(BenchmarkOptions.PREFIX + "outbound");
        System.setProperty(BenchmarkOptions.PREFIX + "outbound", outbound);
        try (WsServer running = WsServerMain.start(SpringWsApplication.STOMP, 0, 2, 1,
                WsPayload.DEFAULT_SIZE, RATE)) {
            if (interceptor != null) {
                ((SpringWsServer) running).context()
                        .getBean("clientOutboundChannel", ExecutorSubscribableChannel.class)
                        .addInterceptor(interceptor);
            }
            final Publisher[] publishers = WsServerMain.publish(running, 1, RATE);
            try {
                final int backwards = outOfOrder(collect(running.port()));
                System.out.printf("outbound=%s: %d of %d messages arrived after a later one%n",
                        outbound, backwards, MESSAGES);
                return backwards;
            } finally {
                WsServerMain.stop(publishers);
            }
        } finally {
            if (previous == null) {
                System.clearProperty(BenchmarkOptions.PREFIX + "outbound");
            } else {
                System.setProperty(BenchmarkOptions.PREFIX + "outbound", previous);
            }
        }
    }

    private static int outOfOrder(final long[] sequences) {
        int backwards = 0;
        for (int i = 1; i < sequences.length; i++) {
            if (sequences[i] <= sequences[i - 1]) {
                backwards++;
            }
        }
        return backwards;
    }

    /**
     * @param port to subscribe to
     * @return the sequence numbers in the order they came off the wire
     */
    private long[] collect(final int port) throws Exception {
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        final WebSocket socket = http.newWebSocketBuilder()
                .subprotocols("v12.stomp")
                .buildAsync(URI.create("ws://127.0.0.1:" + port + WsPayload.PATH), new Collector(received))
                .get(10, TimeUnit.SECONDS);
        try {
            socket.sendText("CONNECT\naccept-version:1.2\nheart-beat:0,0\nhost:127.0.0.1\n\n\0", true)
                    .get(5, TimeUnit.SECONDS);
            received.poll(10, TimeUnit.SECONDS); // CONNECTED
            socket.sendText("SUBSCRIBE\nid:0\ndestination:" + WsPayload.TOPIC
                    + WsPayload.channelId(0) + "\n\n\0", true).get(5, TimeUnit.SECONDS);

            final long[] sequences = new long[MESSAGES];
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
            int count = 0;
            while (count < MESSAGES && System.nanoTime() < deadline) {
                final String frame = received.poll(1, TimeUnit.SECONDS);
                if (frame == null) {
                    continue;
                }
                final int start = frame.indexOf('{');
                if (start < 0) {
                    continue;
                }
                sequences[count++] = WsPayload.readSequence(
                        Unpooled.wrappedBuffer(frame.getBytes(StandardCharsets.US_ASCII)), start);
            }
            if (count < MESSAGES) {
                throw new IllegalStateException("Only " + count + " of " + MESSAGES + " arrived");
            }
            return sequences;
        } finally {
            socket.abort();
        }
    }

    /**
     * Holds the first publication the outbound channel hands to a thread until one published after it has
     * been handled, and lets every other message through untouched. Only the hold can run out, and only when
     * the channel never hands over a later publication while an earlier one is held; then it lets go so that
     * the test can say so.
     */
    private static final class HoldFirst implements ExecutorChannelInterceptor {
        private final AtomicLong held = new AtomicLong(-1);
        private final CountDownLatch overtaken = new CountDownLatch(1);
        private volatile boolean ranOut;

        @Override
        public Message<?> beforeHandle(final Message<?> message,
                                       final MessageChannel channel,
                                       final MessageHandler handler) {
            final long sequence = sequenceOf(message);
            if (sequence >= 0 && held.compareAndSet(-1, sequence)) {
                try {
                    ranOut = !overtaken.await(HOLD_SECONDS, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return message;
        }

        @Override
        public void afterMessageHandled(final Message<?> message,
                                        final MessageChannel channel,
                                        final MessageHandler handler,
                                        final Exception failure) {
            final long first = held.get();
            if (first >= 0 && sequenceOf(message) > first) {
                overtaken.countDown();
            }
        }

        /**
         * @param message the outbound channel carries
         * @return the sequence number of a publication, -1 for any other frame the channel carries
         */
        private static long sequenceOf(final Message<?> message) {
            if (SimpMessageHeaderAccessor.getMessageType(message.getHeaders()) != SimpMessageType.MESSAGE
                    || !(message.getPayload() instanceof byte[])) {
                return -1;
            }
            final byte[] payload = (byte[]) message.getPayload();
            int start = 0;
            while (start < payload.length && payload[start] != '{') {
                start++;
            }
            return start < payload.length ? WsPayload.readSequence(Unpooled.wrappedBuffer(payload), start) : -1;
        }
    }

    /**
     * Collects whole messages, joining the fragments the JDK client may hand them over in. The JDK calls
     * this back from one thread at a time and in the order the frames arrived, so nothing here can be the
     * thing which shuffles a stream.
     */
    private static final class Collector implements WebSocket.Listener {
        private final BlockingQueue<String> received;
        private final StringBuilder pending = new StringBuilder();

        private Collector(final BlockingQueue<String> received) {
            this.received = received;
        }

        @Override
        public CompletionStage<?> onText(final WebSocket socket,
                                         final CharSequence data,
                                         final boolean last) {
            pending.append(data);
            if (last) {
                received.add(pending.toString());
                pending.setLength(0);
            }
            socket.request(1);
            return null;
        }
    }
}
