package io.github.centrifugal.centrifuge;

import com.google.protobuf.ByteString;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.centrifugal.centrifuge.internal.protocol.Protocol;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Data that can't be decoded, usually the login page of a public network: the client tells
 * the app and reconnects, whenever it comes. Before, it stopped for good.
 */
public class BadDataTest {

    private static final byte[] LOGIN_PAGE = "<html>Please log in</html>".getBytes(StandardCharsets.UTF_8);

    private FakeCentrifugoServer server;
    private Client client;
    private final List<String> events = new CopyOnWriteArrayList<>();

    @Before
    public void setUp() throws Exception {
        server = new FakeCentrifugoServer();
        server.start();
    }

    @After
    public void tearDown() throws Exception {
        if (client != null) {
            client.close(1000);
        }
        server.stop();
    }

    private void connect(int minDelay, int maxDelay, Runnable onConnected) {
        Options opts = new Options();
        opts.setMinReconnectDelay(minDelay);
        opts.setMaxReconnectDelay(maxDelay);
        client = new Client(server.url(), opts, new EventListener() {
            @Override
            public void onConnected(Client c, ConnectedEvent e) {
                events.add("connected");
                onConnected.run();
            }

            @Override
            public void onConnecting(Client c, ConnectingEvent e) {
                events.add("connecting:" + e.getCode());
            }

            @Override
            public void onDisconnected(Client c, DisconnectedEvent e) {
                events.add("disconnected:" + e.getCode());
            }

            @Override
            public void onError(Client c, ErrorEvent e) {
                events.add("error");
            }

            @Override
            public void onMessage(Client c, MessageEvent e) {
                events.add("message:" + new String(e.getData(), StandardCharsets.UTF_8));
            }
        });
        client.connect();
    }

    private static Protocol.Reply message(String text) {
        return Protocol.Reply.newBuilder().setPush(Protocol.Push.newBuilder()
                .setMessage(Protocol.Message.newBuilder().setData(ByteString.copyFromUtf8(text)))).build();
    }

    @Test
    public void testReconnectsOnAnEstablishedConnection() throws Exception {
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch second = new CountDownLatch(2);
        connect(1, 10, () -> {
            first.countDown();
            second.countDown();
        });
        assertTrue(first.await(5, TimeUnit.SECONDS));

        // What came before the bad data is handled, what follows it isn't.
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        message("before").writeDelimitedTo(frame);
        frame.write(LOGIN_PAGE);
        server.sendRaw(frame.toByteArray());
        server.sendReply(message("after"));

        assertTrue("connected again", second.await(5, TimeUnit.SECONDS));
        assertEquals(Arrays.asList("connecting:0", "connected", "message:before", "error", "connecting:1", "connected"), events);
    }

    /** Each ends where a field could, so that a message cut off there looks whole. */
    @Test
    public void testReconnectsOnACutOffMessage() throws Exception {
        byte[][] frames = {
                {0x14},
                {0x0a, 0x08, 0x01},
                {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x0f},
        };
        for (byte[] frame : frames) {
            events.clear();
            CountDownLatch first = new CountDownLatch(1);
            CountDownLatch second = new CountDownLatch(2);
            connect(1, 10, () -> {
                first.countDown();
                second.countDown();
            });
            assertTrue(first.await(5, TimeUnit.SECONDS));
            server.sendRaw(frame);
            assertTrue(Arrays.toString(frame), second.await(5, TimeUnit.SECONDS));
            assertEquals(Arrays.asList("connecting:0", "connected", "error", "connecting:1", "connected"), events);
            client.close(1000);
        }
    }

    @Test
    public void testReconnectsOnATextFrame() throws Exception {
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch second = new CountDownLatch(2);
        connect(1, 10, () -> {
            first.countDown();
            second.countDown();
        });
        assertTrue(first.await(5, TimeUnit.SECONDS));
        server.sendText("<html>Please log in</html>");
        assertTrue("connected again", second.await(5, TimeUnit.SECONDS));
        assertEquals(Arrays.asList("connecting:0", "connected", "error", "connecting:1", "connected"), events);
    }

    @Test
    public void testReconnectsWhenItComesInsteadOfTheConnectReply() throws Exception {
        AtomicBoolean sent = new AtomicBoolean();
        server.deferCommand = cmd -> {
            if (!cmd.hasConnect() || !sent.compareAndSet(false, true)) {
                return false;
            }
            server.sendRaw(LOGIN_PAGE);
            return true;
        };
        CountDownLatch connected = new CountDownLatch(1);
        connect(1, 10, connected::countDown);
        assertTrue("connected", connected.await(5, TimeUnit.SECONDS));
        assertEquals(Arrays.asList("connecting:0", "error", "connected"), events);
    }

    /** A faulty server may send it after every connect, which alone starts the delay again. */
    @Test
    public void testDelayGrowsWhileConnectionsEndThisWay() throws Exception {
        AtomicInteger connects = new AtomicInteger();
        connect(20, 30_000, () -> {
            connects.incrementAndGet();
            server.sendRaw(LOGIN_PAGE);
        });
        Thread.sleep(2000);
        // About 50 or more with a delay that doesn't grow.
        int n = connects.get();
        assertTrue(n + " connections", n >= 2 && n <= 20);
    }
}
