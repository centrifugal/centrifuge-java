package io.github.centrifugal.centrifuge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Calls that wait while attempts fail or the client is closed, and a {@code since} without an epoch. */
public class WaitingCallsTest {

    private FakeCentrifugoServer server;
    private Client client;

    @Before
    public void setUp() throws Exception {
        server = new FakeCentrifugoServer();
        server.start();
    }

    @After
    public void tearDown() throws Exception {
        client.close(1000);
        server.stop();
    }

    private static void assertFailed(BlockingQueue<Throwable> errors) throws Exception {
        Throwable e = errors.poll(2, TimeUnit.SECONDS);
        assertTrue("the call ended with " + e, e instanceof IOException);
        assertEquals("ended once", 0, errors.size());
    }

    /** A refused connection doesn't end the calls that weren't sent yet; disconnect() does. */
    @Test
    public void testCallsWaitWhileAttemptsFail() throws Exception {
        server.refuse.set(2);
        BlockingQueue<String> ended = new ArrayBlockingQueue<>(10);
        client = new Client(server.url(), new Options(), new EventListener() {});
        client.publish("news", new byte[]{1}, (e, r) -> ended.add("publish " + e));
        client.connect();
        client.rpc("method", new byte[]{1}, (e, r) -> ended.add("rpc " + e));
        client.send(new byte[]{1}, e -> ended.add("send " + e));
        List<String> got = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            got.add(ended.poll(4, TimeUnit.SECONDS));
        }
        Collections.sort(got);
        assertEquals(Arrays.asList("publish null", "rpc null", "send null"), got);

        BlockingQueue<Throwable> errors = new ArrayBlockingQueue<>(10);
        client.disconnect();
        server.refuse.set(1000);
        client.connect();
        client.publish("news", new byte[]{1}, (e, r) -> errors.add(e));
        client.disconnect();
        assertFailed(errors);
    }

    @Test
    public void testCloseEndsCallThatWaitsForSubscription() throws Exception {
        BlockingQueue<Throwable> errors = new ArrayBlockingQueue<>(10);
        client = new Client(server.url(), new Options(), new EventListener() {});
        Subscription sub = client.newSubscription("news", new SubscriptionEventListener() {});
        sub.subscribe();
        sub.publish(new byte[]{1}, (e, r) -> errors.add(e));
        client.close(1000);
        assertFailed(errors);
    }

    @Test
    public void testCallMadeInDisconnectedHandlerOfCloseEnds() throws Exception {
        BlockingQueue<Throwable> errors = new ArrayBlockingQueue<>(10);
        CountDownLatch connected = new CountDownLatch(1);
        Subscription[] sub = new Subscription[1];
        client = new Client(server.url(), new Options(), new EventListener() {
            @Override
            public void onConnected(Client client, ConnectedEvent event) {
                connected.countDown();
            }

            @Override
            public void onDisconnected(Client client, DisconnectedEvent event) {
                sub[0].publish(new byte[]{1}, (e, r) -> errors.add(e));
            }
        });
        sub[0] = client.newSubscription("news", new SubscriptionEventListener() {});
        client.connect();
        assertTrue(connected.await(5, TimeUnit.SECONDS));
        client.close(1000);
        assertFailed(errors);
    }

    /** Calls of a subscribed subscription, and of the client in onDisconnected, whose turn comes after close(). */
    @Test
    public void testCallsBehindCloseEnd() throws Exception {
        BlockingQueue<String> ended = new ArrayBlockingQueue<>(20);
        CountDownLatch subscribed = new CountDownLatch(1);
        client = new Client(server.url(), new Options(), new EventListener() {
            @Override
            public void onDisconnected(Client client, DisconnectedEvent event) {
                client.send(new byte[]{1}, e -> ended.add("send " + (e != null)));
                client.rpc("method", new byte[]{1}, (e, r) -> ended.add("rpc " + (e != null)));
                client.publish("news", new byte[]{1}, (e, r) -> ended.add("publish " + (e != null)));
                client.history("news", new HistoryOptions.Builder().build(), (e, r) -> ended.add("history " + (e != null)));
                client.presence("news", (e, r) -> ended.add("presence " + (e != null)));
                client.presenceStats("news", (e, r) -> ended.add("presenceStats " + (e != null)));
            }
        });
        Subscription sub = client.newSubscription("news", new SubscriptionEventListener() {
            @Override
            public void onSubscribed(Subscription sub, SubscribedEvent event) {
                // Both are queued before this handler returns: the publish gets its second turn after the close.
                sub.publish(new byte[]{1}, (e, r) -> ended.add("sub.publish " + (e != null)));
                new Thread(() -> {
                    try {
                        client.close(1000);
                    } catch (InterruptedException ignored) {
                    }
                }).start();
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ignored) {
                }
                subscribed.countDown();
            }
        });
        sub.subscribe();
        client.connect();
        assertTrue(subscribed.await(5, TimeUnit.SECONDS));
        List<String> got = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            got.add(String.valueOf(ended.poll(2, TimeUnit.SECONDS)));
        }
        Collections.sort(got);
        assertEquals(Arrays.asList("history true", "presence true", "presenceStats true", "publish true",
                "rpc true", "send true", "sub.publish true"), got);
        assertNull(ended.poll(100, TimeUnit.MILLISECONDS));
    }

    @Test
    public void testSinceWithoutEpoch() throws Exception {
        for (StreamPosition since : new StreamPosition[]{new StreamPosition(), new StreamPosition(0, null)}) {
            CountDownLatch subscribed = new CountDownLatch(2);
            SubscriptionEventListener listener = new SubscriptionEventListener() {
                @Override
                public void onSubscribed(Subscription sub, SubscribedEvent event) {
                    subscribed.countDown();
                }
            };
            if (client != null) {
                client.close(1000);
            }
            client = new Client(server.url(), new Options(), new EventListener() {});
            SubscriptionOptions opts = new SubscriptionOptions();
            opts.setSince(since);
            client.newSubscription("news", opts, listener).subscribe();
            client.newSubscription("other", listener).subscribe();
            client.connect();
            assertTrue("both subscribed", subscribed.await(5, TimeUnit.SECONDS));
        }
    }
}
