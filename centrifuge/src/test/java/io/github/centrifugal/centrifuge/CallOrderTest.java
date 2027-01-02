package io.github.centrifugal.centrifuge;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.centrifugal.centrifuge.internal.protocol.Protocol;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Calls made one after the other reach the server in that order, also when they had to
 * wait for the connection or for the subscription.
 */
public class CallOrderTest {

    private static final int CALLS = 40;

    private FakeCentrifugoServer server;
    private Client client;
    private final CountDownLatch held = new CountDownLatch(1);

    @Before
    public void setUp() throws Exception {
        server = new FakeCentrifugoServer();
        server.start();
        client = new Client(server.url(), new Options(), new EventListener() {});
    }

    @After
    public void tearDown() throws Exception {
        client.close(1000);
        server.stop();
    }

    private static byte[] data(int i) {
        return String.valueOf(i).getBytes(StandardCharsets.UTF_8);
    }

    /** The data of the publish and send commands, in the order the server got them. */
    private List<String> order() {
        List<String> order = new ArrayList<>();
        for (Protocol.Command cmd : server.received()) {
            if (cmd.hasPublish()) {
                order.add(cmd.getPublish().getData().toStringUtf8());
            } else if (cmd.hasSend()) {
                order.add(cmd.getSend().getData().toStringUtf8());
            }
        }
        return order;
    }

    private void assertOrder() throws Exception {
        List<String> want = new ArrayList<>();
        for (int i = 1; i <= CALLS; i++) {
            want.add(String.valueOf(i));
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (order().size() < CALLS && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(want, order());
    }

    @Test
    public void testCallsMadeWhileConnecting() throws Exception {
        server.deferCommand = cmd -> {
            if (cmd.hasConnect()) {
                held.countDown();
                return true;
            }
            return false;
        };
        client.connect();
        assertTrue("connect sent", held.await(5, TimeUnit.SECONDS));
        for (int i = 1; i <= CALLS; i++) {
            if (i % 3 == 0) {
                client.send(data(i), e -> {});
            } else {
                client.publish("news", data(i), (e, r) -> {});
            }
        }
        // The calls are queued behind each other on the client's executor.
        client.getExecutor().submit(() -> {}).get(5, TimeUnit.SECONDS);
        server.releaseDeferredCommands();
        assertOrder();
    }

    /**
     * The commands that wait may not be the first ones of the client: a hash map has the
     * order of the command IDs only for those.
     */
    @Test
    public void testCallsMadeWhileReconnecting() throws Exception {
        client.connect();
        // Connect has the ID 1, these 2 to 13: the next ones cross a multiple of 16.
        for (int i = 1; i <= 12; i++) {
            CountDownLatch done = new CountDownLatch(1);
            client.rpc("warm up", data(i), (e, r) -> done.countDown());
            assertTrue("rpc", done.await(5, TimeUnit.SECONDS));
        }
        server.deferCommand = cmd -> {
            if (cmd.hasConnect()) {
                held.countDown();
                return true;
            }
            return false;
        };
        server.closeConnection();
        assertTrue("connect sent", held.await(5, TimeUnit.SECONDS));
        List<String> want = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            want.add(String.valueOf(i));
            client.publish("news", data(i), (e, r) -> {});
        }
        client.getExecutor().submit(() -> {}).get(5, TimeUnit.SECONDS);
        server.releaseDeferredCommands();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (order().size() < 6 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(want, order());
    }

    @Test
    public void testCallsMadeWhileSubscribing() throws Exception {
        server.deferCommand = cmd -> {
            if (cmd.hasSubscribe()) {
                held.countDown();
                return true;
            }
            return false;
        };
        client.connect();
        Subscription sub = client.newSubscription("news", new SubscriptionEventListener() {});
        sub.subscribe();
        assertTrue("subscribe sent", held.await(5, TimeUnit.SECONDS));
        for (int i = 1; i <= CALLS; i++) {
            sub.publish(data(i), (e, r) -> {});
        }
        client.getExecutor().submit(() -> {}).get(5, TimeUnit.SECONDS);
        server.releaseDeferredCommands();
        assertOrder();
    }
}
