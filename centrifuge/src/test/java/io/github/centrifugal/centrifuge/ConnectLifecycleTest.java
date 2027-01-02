package io.github.centrifugal.centrifuge;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import io.github.centrifugal.centrifuge.internal.protocol.Protocol;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** When the client opens its connection, and that it opens none after close(). */
public class ConnectLifecycleTest {

    private FakeCentrifugoServer server;
    private Client client;
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final LinkedBlockingQueue<TokenCallback> tokenRequests = new LinkedBlockingQueue<>();

    @Before
    public void setUp() throws IOException {
        server = new FakeCentrifugoServer();
        server.start();
    }

    @After
    public void tearDown() throws InterruptedException {
        if (client != null) {
            client.close(1000);
        }
        server.stop();
    }

    private class Recorder extends EventListener {
        @Override
        public void onConnecting(Client c, ConnectingEvent e) {
            events.add("connecting:" + e.getCode());
        }

        @Override
        public void onConnected(Client c, ConnectedEvent e) {
            events.add("connected");
        }

        @Override
        public void onDisconnected(Client c, DisconnectedEvent e) {
            events.add("disconnected:" + e.getCode());
        }

        @Override
        public void onError(Client c, ErrorEvent e) {
            events.add("error:" + e.getError().getClass().getSimpleName());
        }
    }

    /** A client whose token getter answers only when the test does. */
    private Client newClientWithGetter() {
        Options opts = new Options();
        opts.setMinReconnectDelay(50);
        opts.setMaxReconnectDelay(100);
        opts.setTokenGetter(new ConnectionTokenGetter() {
            @Override
            public void getConnectionToken(ConnectionTokenEvent event, TokenCallback cb) {
                tokenRequests.add(cb);
            }
        });
        client = new Client(server.url(), opts, new Recorder());
        return client;
    }

    private TokenCallback nextTokenRequest() throws InterruptedException {
        TokenCallback cb = tokenRequests.poll(5, TimeUnit.SECONDS);
        assertNotNull("token requested", cb);
        return cb;
    }

    private void awaitEvent(String event, int times) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (java.util.Collections.frequency(events, event) < times && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(event + " in " + events, java.util.Collections.frequency(events, event) >= times);
    }

    private List<String> connectTokens() {
        List<String> out = new java.util.ArrayList<>();
        for (Protocol.Command cmd : server.received()) {
            if (cmd.hasConnect()) {
                out.add(cmd.getConnect().getToken());
            }
        }
        return out;
    }

    /**
     * The server closes a connection that sends no connect command in time (Centrifugo: 3502
     * after 10 s), and that code stops the client. So the token comes first, then the connection.
     */
    @Test
    public void testTokenIsRequestedBeforeTheConnectionIsOpened() throws Exception {
        newClientWithGetter().connect();
        TokenCallback cb = nextTokenRequest();
        Thread.sleep(500);
        assertEquals("connections opened while the token is awaited", 0, server.openSockets());

        cb.Done(null, "token");
        awaitEvent("connected", 1);
        assertEquals(java.util.Arrays.asList("connecting:0", "connected"), events);
        assertEquals(java.util.Arrays.asList("token"), connectTokens());
    }

    /** An error of the getter is reported and the token requested again after the delay. */
    @Test
    public void testTokenErrorIsRetriedWithoutAConnection() throws Exception {
        newClientWithGetter().connect();
        nextTokenRequest().Done(new IOException("backend is down"), null);
        TokenCallback second = nextTokenRequest();
        assertEquals(java.util.Arrays.asList("connecting:0", "error:TokenError"), events);
        assertEquals(0, server.openSockets());

        second.Done(null, "token");
        awaitEvent("connected", 1);
        assertEquals(java.util.Arrays.asList("token"), connectTokens());
    }

    /** A token requested before disconnect() is not used by the attempt of a later connect(). */
    @Test
    public void testTokenOfAnEndedAttemptIsIgnored() throws Exception {
        newClientWithGetter().connect();
        TokenCallback first = nextTokenRequest();
        client.disconnect();
        client.connect();
        TokenCallback second = nextTokenRequest();

        first.Done(null, "old");
        Thread.sleep(300);
        assertEquals(0, server.openSockets());

        second.Done(null, "new");
        awaitEvent("connected", 1);
        Thread.sleep(200);
        assertEquals(java.util.Arrays.asList("new"), connectTokens());
        assertEquals(1, server.openSockets());
    }

    /** A handler that throws on the getter's error stops the client, it isn't left connecting. */
    @Test
    public void testThrowingHandlerOfTokenErrorStopsTheClient() throws Exception {
        Options opts = new Options();
        opts.setTokenGetter(new ConnectionTokenGetter() {
            @Override
            public void getConnectionToken(ConnectionTokenEvent event, TokenCallback cb) {
                cb.Done(new IOException("backend is down"), null);
            }
        });
        client = new Client(server.url(), opts, new Recorder() {
            @Override
            public void onError(Client c, ErrorEvent e) {
                super.onError(c, e);
                if (e.getError() instanceof TokenError) {
                    throw new IllegalStateException("handler failed");
                }
            }
        });
        client.connect();
        awaitEvent("disconnected:2", 1);
        assertEquals(ClientState.DISCONNECTED, client.getState());
    }

    /** A null token is a mistake of the app: the client stops, it isn't left connecting. */
    @Test
    public void testNullTokenStopsTheClient() throws Exception {
        client = new Client(server.url(), new Options(), new Recorder());
        client.setToken(null);
        client.connect();
        awaitEvent("disconnected:2", 1);
    }

    /** connect() from the event that close() causes must not open a connection nobody closes. */
    @Test
    public void testConnectInDisconnectedHandlerOfCloseDoesNothing() throws Exception {
        client = new Client(server.url(), new Options(), new Recorder() {
            @Override
            public void onDisconnected(Client c, DisconnectedEvent e) {
                super.onDisconnected(c, e);
                c.connect();
            }
        });
        client.connect();
        awaitEvent("connected", 1);

        assertTrue("closed", client.close(5000));
        Thread.sleep(500);
        assertEquals(java.util.Arrays.asList("connecting:0", "connected", "disconnected:0"), events);
        assertEquals(ClientState.CLOSED, client.getState());
        assertEquals("open connections after close()", 0, server.openSockets());
    }

    /** A reconnect timer that fired before disconnect() and connect() ran starts no second attempt. */
    @Test
    public void testStaleReconnectTimerStartsNoAttempt() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Options opts = new Options();
        opts.setMinReconnectDelay(300);
        opts.setMaxReconnectDelay(300);
        opts.setTokenGetter(new ConnectionTokenGetter() {
            @Override
            public void getConnectionToken(ConnectionTokenEvent event, TokenCallback cb) {
                tokenRequests.add(cb);
            }
        });
        client = new Client(server.url(), opts, new Recorder());
        client.connect();
        nextTokenRequest().Done(new Exception("no token now"), null);
        awaitEvent("error:TokenError", 1);
        Thread.sleep(50);
        // A slow handler, while the timer fires.
        client.getExecutor().submit(() -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        });
        client.disconnect();
        client.connect();
        Thread.sleep(600);
        release.countDown();
        nextTokenRequest();
        assertEquals("a second token request", null, tokenRequests.poll(700, TimeUnit.MILLISECONDS));
    }

    /** close() closes for good also when the onDisconnected handler connects and throws. */
    @Test
    public void testCloseWithThrowingDisconnectedHandler() throws Exception {
        client = new Client(server.url(), new Options(), new Recorder() {
            @Override
            public void onDisconnected(Client c, DisconnectedEvent e) {
                c.connect();
                throw new IllegalStateException("a bug of the app");
            }

            @Override
            public void onError(Client c, ErrorEvent e) {
                events.add("error in " + c.getState());
            }
        });
        client.connect();
        awaitEvent("connected", 1);
        assertTrue("terminated", client.close(3000));
        Thread.sleep(300);
        awaitEvent("error in DISCONNECTED", 1);
        assertEquals(ClientState.CLOSED, client.getState());
        assertEquals("open connections", 0, server.openSockets());
    }

    /** A token that comes after close() is ignored, not an exception in the app's thread. */
    @Test
    public void testTokenAfterCloseIsIgnored() throws Exception {
        newClientWithGetter().connect();
        TokenCallback cb = nextTokenRequest();
        assertTrue("terminated", client.close(3000));
        cb.Done(null, "late");
        assertEquals(ClientState.CLOSED, client.getState());
    }

    /** The same for a subscription token and a subscription state. */
    @Test
    public void testSubscriptionResultsAfterCloseAreIgnored() throws Exception {
        answerAfterClose(false);
    }

    /** Also when close() has not finished yet. */
    @Test
    public void testSubscriptionResultsDuringCloseAreIgnored() throws Exception {
        answerAfterClose(true);
    }

    private void answerAfterClose(boolean closing) throws Exception {
        LinkedBlockingQueue<StateCallback> stateRequests = new LinkedBlockingQueue<>();
        client = new Client(server.url(), new Options(), new Recorder());
        SubscriptionOptions tokenOpts = new SubscriptionOptions();
        tokenOpts.setTokenGetter(new SubscriptionTokenGetter() {
            @Override
            public void getSubscriptionToken(SubscriptionTokenEvent event, TokenCallback cb) {
                tokenRequests.add(cb);
            }
        });
        SubscriptionOptions stateOpts = new SubscriptionOptions();
        stateOpts.setStateGetter(new SubscriptionStateGetter() {
            @Override
            public void getSubscriptionState(SubscriptionGetStateEvent event, StateCallback cb) {
                stateRequests.add(cb);
            }
        });
        SubscriptionEventListener listener = new SubscriptionEventListener() {
            @Override
            public void onError(Subscription sub, SubscriptionErrorEvent e) {
                events.add("subscription error");
            }
        };
        client.newSubscription("token", tokenOpts, listener).subscribe();
        client.newSubscription("state", stateOpts, listener).subscribe();
        client.connect();
        TokenCallback token = nextTokenRequest();
        StateCallback state = stateRequests.poll(5, TimeUnit.SECONDS);
        assertNotNull("state requested", state);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(closing ? 1 : 0);
        client.getExecutor().submit(() -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        });
        client.close(closing ? 0 : 3000);
        token.Done(new Exception("late"), null);
        state.Done(new Exception("late"), null);
        release.countDown();
        assertTrue("terminated", client.close(3000));
        assertEquals("errors in " + events, 0, java.util.Collections.frequency(events, "subscription error"));
    }
}
