package io.github.centrifugal.centrifuge;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.centrifugal.centrifuge.internal.protocol.Protocol;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class EpochAndEndpointTest {

    private FakeCentrifugoServer server;
    private Client client;

    @After
    public void tearDown() throws InterruptedException {
        if (client != null) {
            client.close(1000);
        }
        if (server != null) {
            server.stop();
        }
    }

    private Subscription recoverableSub(LinkedBlockingQueue<String> events) throws Exception {
        CountDownLatch connected = new CountDownLatch(1);
        Options opts = new Options();
        opts.setMinReconnectDelay(50);
        opts.setMaxReconnectDelay(100);
        client = new Client(server.url(), opts, new EventListener() {
            @Override
            public void onConnected(Client c, ConnectedEvent e) {
                connected.countDown();
            }
        });
        client.connect();
        assertTrue(connected.await(5, TimeUnit.SECONDS));
        Subscription sub = client.newSubscription("ch", new SubscriptionEventListener() {
            @Override
            public void onSubscribed(Subscription s, SubscribedEvent e) {
                events.add("subscribed");
            }

            @Override
            public void onPublication(Subscription s, PublicationEvent e) {
                events.add("publication:" + e.getOffset());
            }
        });
        sub.subscribe();
        assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
        return sub;
    }

    private Protocol.SubscribeRequest subscribeRequest(int index) {
        int n = 0;
        for (Protocol.Command cmd : server.received()) {
            if (cmd.hasSubscribe() && n++ == index) {
                return cmd.getSubscribe();
            }
        }
        return null;
    }

    /**
     * A subscribe reply without an epoch (no stream yet): the epoch comes with the first
     * publication, and the next recovery sends it. An empty epoch would skip the server's
     * epoch check.
     */
    @Test
    public void testEpochTakenFromFirstPublication() throws Exception {
        server = new FakeCentrifugoServer();
        server.onSubscribe = (channel, req) -> Protocol.SubscribeResult.newBuilder().setRecoverable(true).build();
        server.start();
        LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
        recoverableSub(events);
        server.sendPush(Protocol.Push.newBuilder().setChannel("ch")
                .setPub(Protocol.Publication.newBuilder().setOffset(1).setEpoch("E1").build()).build());
        assertEquals("publication:1", events.poll(5, TimeUnit.SECONDS));
        server.disconnect(3001, "reconnect");
        assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
        Protocol.SubscribeRequest resubscribe = subscribeRequest(1);
        assertNotNull(resubscribe);
        assertTrue(resubscribe.getRecover());
        assertEquals(1, resubscribe.getOffset());
        assertEquals("E1", resubscribe.getEpoch());
    }

    /** A reconnect after a first reply without an epoch, with no publication in between. */
    @Test
    public void testResubscribesAfterFirstReplyWithoutEpoch() throws Exception {
        server = new FakeCentrifugoServer();
        server.onSubscribe = (channel, req) -> Protocol.SubscribeResult.newBuilder().setRecoverable(true).build();
        server.start();
        LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
        recoverableSub(events);
        server.disconnect(3001, "reconnect");
        assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
        assertTrue(subscribeRequest(1).getRecover());
        assertEquals("", subscribeRequest(1).getEpoch());
    }

    /** A subscribe reply without an epoch doesn't drop the epoch already known. */
    @Test
    public void testReplyWithoutEpochKeepsKnownEpoch() throws Exception {
        server = new FakeCentrifugoServer();
        AtomicInteger replies = new AtomicInteger();
        server.onSubscribe = (channel, req) -> replies.incrementAndGet() == 1
                ? Protocol.SubscribeResult.newBuilder().setRecoverable(true).setEpoch("E1").build()
                : Protocol.SubscribeResult.newBuilder().setRecoverable(true).setRecovered(true).setWasRecovering(true).build();
        server.start();
        LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
        recoverableSub(events);
        server.disconnect(3001, "reconnect");
        assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
        server.disconnect(3001, "reconnect");
        assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
        assertEquals("E1", subscribeRequest(2).getEpoch());
    }

    /**
     * Connects and reconnects twice, and returns the positions asked to recover from, as
     * "offset epoch". The publication comes after the second reply.
     */
    private List<String> positionsAsked(boolean serverSide, Protocol.SubscribeResult second,
                                        Protocol.Publication publication) throws Exception {
        server = new FakeCentrifugoServer();
        AtomicInteger replies = new AtomicInteger();
        Protocol.SubscribeResult[] results = {position(10, "e1"), second, position(0, "")};
        if (serverSide) {
            server.onCommand = cmd -> !cmd.hasConnect() ? null : Protocol.Reply.newBuilder().setId(cmd.getId())
                    .setConnect(Protocol.ConnectResult.newBuilder().setClient("fake-client")
                            .putSubs("ch", results[Math.min(replies.getAndIncrement(), 2)])).build();
        } else {
            server.onSubscribe = (channel, req) -> results[Math.min(replies.getAndIncrement(), 2)];
        }
        server.start();
        LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
        if (serverSide) {
            Options opts = new Options();
            opts.setMinReconnectDelay(50);
            opts.setMaxReconnectDelay(100);
            client = new Client(server.url(), opts, new EventListener() {
                @Override
                public void onSubscribed(Client c, ServerSubscribedEvent e) {
                    events.add("subscribed");
                }

                @Override
                public void onPublication(Client c, ServerPublicationEvent e) {
                    events.add("publication:" + e.getOffset());
                }
            });
            client.connect();
            assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
        } else {
            recoverableSub(events);
        }
        server.disconnect(3001, "reconnect");
        assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
        if (publication != null) {
            server.sendPush(Protocol.Push.newBuilder().setChannel("ch").setPub(publication).build());
            assertEquals("publication:" + publication.getOffset(), events.poll(5, TimeUnit.SECONDS));
        }
        server.disconnect(3001, "reconnect");
        assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));

        List<String> asked = new java.util.ArrayList<>();
        for (Protocol.Command cmd : server.received()) {
            Protocol.SubscribeRequest req = cmd.hasSubscribe() ? cmd.getSubscribe()
                    : cmd.hasConnect() ? cmd.getConnect().getSubsMap().get("ch") : null;
            if (req != null && req.getRecover()) {
                asked.add(req.getOffset() + " " + req.getEpoch());
            }
        }
        client.close(1000);
        server.stop();
        return asked;
    }

    private static Protocol.SubscribeResult position(long offset, String epoch) {
        return Protocol.SubscribeResult.newBuilder().setRecoverable(true).setOffset(offset).setEpoch(epoch).build();
    }

    /**
     * A reply with neither an offset nor an epoch has no position (the server knows no stream
     * of the channel, e.g. its broker read from a replica that lags behind) and keeps the one
     * known: otherwise publications are delivered again.
     */
    @Test
    public void testReplyWithoutPositionKeepsTheKnownOne() throws Exception {
        for (boolean serverSide : new boolean[]{false, true}) {
            assertEquals(java.util.Arrays.asList("10 e1", "10 e1"),
                    positionsAsked(serverSide, position(0, ""), null));
        }
    }

    /**
     * A reply without a position would keep the sentinel, and the next recovery would report
     * a loss that didn't happen.
     */
    @Test
    public void testInvalidatedStateWithoutPositionLeavesNoSentinel() throws Exception {
        server = new FakeCentrifugoServer();
        server.onSubscribe = (channel, req) -> position(0, "");
        server.start();
        Options opts = new Options();
        opts.setMinReconnectDelay(50);
        opts.setMaxReconnectDelay(100);
        client = new Client(server.url(), opts, new EventListener() {
        });
        LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
        Subscription sub = client.newSubscription("ch", new SubscriptionEventListener() {
            @Override
            public void onSubscribed(Subscription s, SubscribedEvent e) {
                events.add("subscribed");
            }
        });
        sub.invalidateState();
        sub.subscribe();
        client.connect();
        assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
        server.disconnect(3001, "reconnect");
        assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
        assertTrue(subscribeRequest(1).getRecover());
        assertEquals(0, subscribeRequest(1).getOffset());
        assertEquals("", subscribeRequest(1).getEpoch());
    }

    /** Otherwise every resubscribe reports a failed recovery, though nothing was lost. */
    @Test
    public void testChannelWithoutRecoveryIsNotAskedToRecoverAgain() throws Exception {
        for (boolean withGetter : new boolean[]{false, true}) {
            server = new FakeCentrifugoServer();
            AtomicInteger replies = new AtomicInteger();
            server.onSubscribe = (channel, req) -> replies.incrementAndGet() < 3
                    ? Protocol.SubscribeResult.getDefaultInstance() : position(0, "");
            server.start();
            Options opts = new Options();
            opts.setMinReconnectDelay(50);
            opts.setMaxReconnectDelay(100);
            client = new Client(server.url(), opts, new EventListener() {
            });
            AtomicInteger calls = new AtomicInteger();
            SubscriptionOptions subOpts = new SubscriptionOptions();
            if (withGetter) {
                subOpts.setStateGetter(new SubscriptionStateGetter() {
                    @Override
                    public void getSubscriptionState(SubscriptionGetStateEvent event, StateCallback cb) {
                        calls.incrementAndGet();
                        cb.Done(null, new StreamPosition(3, "e"));
                    }
                });
            } else {
                subOpts.setSince(new StreamPosition(3, "e"));
            }
            LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
            client.newSubscription("ch", subOpts, new SubscriptionEventListener() {
                @Override
                public void onSubscribed(Subscription s, SubscribedEvent e) {
                    events.add("subscribed");
                }
            }).subscribe();
            client.connect();
            assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
            server.disconnect(3001, "reconnect");
            assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
            assertTrue(subscribeRequest(0).getRecover());
            assertFalse("state getter " + withGetter, subscribeRequest(1).getRecover());
            assertEquals(withGetter ? 1 : 0, calls.get());
            // An invalidation isn't lost: recovery enabled later would succeed although the
            // state is outdated.
            server.unsubscribePush("ch", 2502, "state invalidated");
            assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
            server.disconnect(3001, "reconnect");
            assertEquals("subscribed", events.poll(5, TimeUnit.SECONDS));
            assertTrue(subscribeRequest(3).getRecover());
            assertEquals(0, subscribeRequest(3).getOffset());
            assertEquals("_", subscribeRequest(3).getEpoch());
            client.close(1000);
            server.stop();
        }
    }

    @Test
    public void testReplyWithOnlyAnOffsetIsTaken() throws Exception {
        for (boolean serverSide : new boolean[]{false, true}) {
            assertEquals(java.util.Arrays.asList("10 e1", "5 "),
                    positionsAsked(serverSide, position(5, ""), null));
        }
    }

    @Test
    public void testEpochOfANewStreamIsTaken() throws Exception {
        for (boolean serverSide : new boolean[]{false, true}) {
            assertEquals(java.util.Arrays.asList("10 e1", "1 e2"), positionsAsked(serverSide, position(0, ""),
                    Protocol.Publication.newBuilder().setOffset(1).setEpoch("e2").build()));
        }
    }

    /** An endpoint OkHttp can't open: a configuration error, and the client stays disconnected. */
    @Test
    public void testInvalidEndpointReportsConfigurationError() throws Exception {
        List<String> errors = new CopyOnWriteArrayList<>();
        CountDownLatch errored = new CountDownLatch(1);
        client = new Client("localhost:8000/connection/websocket", new Options(), new EventListener() {
            @Override
            public void onError(Client c, ErrorEvent e) {
                errors.add(e.getError().getClass().getSimpleName());
                errored.countDown();
            }
        });
        client.connect();
        assertTrue(errored.await(5, TimeUnit.SECONDS));
        Thread.sleep(200);
        assertEquals(java.util.Collections.singletonList("ConfigurationError"), errors);
        assertEquals(ClientState.DISCONNECTED, client.getState());
    }
}
