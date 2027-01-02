package io.github.centrifugal.centrifuge;

import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import io.github.centrifugal.centrifuge.internal.backoff.Backoff;
import io.github.centrifugal.centrifuge.internal.protocol.Protocol;

public class Subscription {

    final private Client client;
    final private String channel;
    final private SubscriptionOptions opts;
    private boolean recover;
    // Since or the state getter gave a position: the getter isn't called until the server
    // refuses to recover from it.
    private boolean stateLoaded;
    private long offset;
    private String epoch = "";
    final private SubscriptionEventListener listener;
    private volatile SubscriptionState state = SubscriptionState.UNSUBSCRIBED;
    /** Calls that wait for the subscription, made in the order of the keys. */
    final private Map<Long, CallFuture<Throwable>> futures = new ConcurrentSkipListMap<>();
    private long lastCall; // Used on the client's executor only.
    private final Backoff backoff;
    private ScheduledFuture<?> refreshTask;
    private ScheduledFuture<?> resubscribeTask;
    private int resubscribeAttempts = 0;
    private String token;
    private com.google.protobuf.ByteString data;
    // Set from the app's thread, read on the client thread when subscribing.
    private volatile FilterNode tagsFilter;
    private boolean deltaNegotiated;
    private byte[] prevData;
    // Numeric channel ID assigned by the server when channel compaction is
    // negotiated. Pushes then carry this ID instead of the channel name.
    // Only touched on the client executor thread (subscribe reply / unsubscribe).
    private long pushId = 0;
    // Bumped on each new sendSubscribe/sendRefresh attempt. Async tokenGetter
    // callbacks capture the epoch at issue time and bail if it has moved on,
    // so a stale token from an earlier attempt cannot land on a later one.
    private long subscribeEpoch = 0;
    // Bumped each time the subscription becomes unsubscribed. A subscribe command
    // carries the value it was sent with, so its reply is dropped when an
    // unsubscribe (and possibly a new subscribe) happened meanwhile: that reply
    // belongs to a subscribe the server was told to end.
    private long unsubscribeCount = 0;
    // Removed from the client's registry: it can't subscribe again.
    private volatile boolean removed = false;

    Subscription(final Client client, final String channel, final SubscriptionEventListener listener, final SubscriptionOptions options) {
        this.client = client;
        this.channel = channel;
        this.listener = listener;
        this.backoff = new Backoff();
        this.opts = options;
        this.token = opts.getToken();
        if (opts.getData() != null) {
            this.data = com.google.protobuf.ByteString.copyFrom(opts.getData());
        }
        this.tagsFilter = opts.getTagsFilter();
        this.prevData = null;
        this.deltaNegotiated = false;
        if (opts.getSince() != null) {
            this.offset = opts.getSince().getOffset();
            this.epoch = opts.getSince().getEpoch();
            this.recover = true;
            this.stateLoaded = true;
        }
    }

    Subscription(final Client client, final String channel, final SubscriptionEventListener listener) {
        this(client, channel, listener, new SubscriptionOptions());
    }

    void markRemoved() {
        this.removed = true;
    }

    long getUnsubscribeCount() {
        return unsubscribeCount;
    }

    void setState(SubscriptionState state) {
        this.state = state;
    }

    public SubscriptionState getState() {
        return this.state;
    }

    public String getChannel() {
        return channel;
    }

    SubscriptionEventListener getListener() {
        return listener;
    }

    long getOffset() {
        return offset;
    }

    private void setOffset(long offset) {
        this.offset = offset;
    }

    String getEpoch() {
        return epoch;
    }

    private void setEpoch(String epoch) {
        this.epoch = epoch;
    }

    // Access must be synchronized.
    void resubscribeIfNecessary() {
        if (this.getState() != SubscriptionState.SUBSCRIBING) {
            return;
        }
        if (this.resubscribeTask != null && !this.resubscribeTask.isDone()) {
            // A subscribe error is retried after its backoff, also across a reconnect
            // (as centrifuge-js): the retry subscribes once it fires.
            return;
        }
        this.sendSubscribe();
    }

    void sendRefresh() {
        if (this.opts.getTokenGetter() == null) {
            return;
        }
        this.client.getExecutor().submit(() -> {
            final long epoch = ++Subscription.this.subscribeEpoch;
            Client.fetchSubscriptionToken(Subscription.this.opts.getTokenGetter(), new SubscriptionTokenEvent(Subscription.this.getChannel()), (err, token) -> Subscription.this.client.submitAnswer(() -> {
                if (Subscription.this.subscribeEpoch != epoch) {
                    return;
                }
                if (Subscription.this.getState() != SubscriptionState.SUBSCRIBED) {
                    return;
                }
                if (err != null) {
                    if (err instanceof UnauthorizedException) {
                        Subscription.this.failUnauthorized(true);
                        return;
                    }
                    Subscription.this.listener.onError(Subscription.this, new SubscriptionErrorEvent(new SubscriptionTokenError(err)));
                    Subscription.this.refreshTask = Subscription.this.client.getScheduler().schedule(
                            Subscription.this::sendRefresh,
                            Subscription.this.backoff.duration(0, 10000, 20000),
                            TimeUnit.MILLISECONDS
                    );
                    return;
                }
                if (token == null || token.equals("")) {
                    this.failUnauthorized(true);
                    return;
                }
                Subscription.this.token = token;
                Subscription.this.client.subRefreshSynchronized(Subscription.this.channel, token, (error, result) -> {
                    if (Subscription.this.subscribeEpoch != epoch) {
                        return;
                    }
                    if (Subscription.this.getState() != SubscriptionState.SUBSCRIBED) {
                        return;
                    }
                    Throwable errorOrNull = error != null ? error : (result == null ? new NullPointerException() : null);
                    if (errorOrNull != null) {
                        Subscription.this.listener.onError(Subscription.this, new SubscriptionErrorEvent(new SubscriptionRefreshError(errorOrNull)));
                        if (error instanceof ReplyError) {
                            ReplyError e;
                            e = (ReplyError) error;
                            if (e.isTemporary()) {
                                Subscription.this.refreshTask = Subscription.this.client.getScheduler().schedule(
                                        Subscription.this::sendRefresh,
                                        Subscription.this.backoff.duration(0, 10000, 20000),
                                        TimeUnit.MILLISECONDS
                                );
                            } else {
                                Subscription.this.dropRefusedToken();
                                Subscription.this._unsubscribe(true, e.getCode(), e.getMessage());
                            }
                            return;
                        } else {
                            Subscription.this.refreshTask = Subscription.this.client.getScheduler().schedule(
                                    Subscription.this::sendRefresh,
                                    Subscription.this.backoff.duration(0, 10000, 20000),
                                    TimeUnit.MILLISECONDS
                            );
                        }
                        return;
                    }
                    if (result.getExpires()) {
                        Subscription.this.refreshTask = Subscription.this.client.getScheduler().schedule(
                                Subscription.this::sendRefresh,
                                result.getTtl(),
                                TimeUnit.SECONDS
                        );
                    }
                });
            }));
        });
    }

    void moveToSubscribing(int code, String reason) {
        if (this.getState() == SubscriptionState.SUBSCRIBING) {
            // Still subscribing (e.g. across a reconnect): a pending resubscribe keeps
            // its backoff instead of retrying at once on the next connect.
            return;
        }
        if (this.getState() == SubscriptionState.SUBSCRIBED) {
            // Leaving SUBSCRIBED: drop the pending token-refresh task tied to the
            // subscribe reply we are leaving behind, so it cannot fire later against
            // the state a resubscribe replaces.
            this.clearSubscribedState();
        }
        this.setState(SubscriptionState.SUBSCRIBING);
        this.listener.onSubscribing(this, new SubscribingEvent(code, reason));
    }

    void moveToUnsubscribed(boolean sendUnsubscribe, int code, String reason) {
        if (this.getState() == SubscriptionState.UNSUBSCRIBED) {
            return;
        }
        this._unsubscribe(sendUnsubscribe, code, reason);
    }

    void handlePublication(Protocol.Publication pub) throws Exception {
        ClientInfo info = ClientInfo.fromProtocolClientInfo(pub.getInfo());
        PublicationEvent event = new PublicationEvent();
        byte[] pubData = pub.getData().toByteArray();
        if (this.deltaNegotiated) {
            if (pub.getDelta()) {
                byte[] prevData = this.getPrevData();
                if (prevData == null) {
                    throw new Exception("delta publication without a base");
                }
                pubData = Fossil.applyDelta(prevData, pubData);
            }
            // The app gets its own copy: changing it must not change the next delta's base.
            this.setPrevData(pubData.clone());
        }
        event.setData(pubData);
        event.setInfo(info);
        event.setOffset(pub.getOffset());
        event.setTags(pub.getTagsMap());
        if (pub.getOffset() > 0) {
            this.setOffset(pub.getOffset());
            // The epoch of a channel that had no stream at subscribe time comes with its
            // first publication, and is taken with the offset it belongs to.
            if (!pub.getEpoch().isEmpty()) {
                this.setEpoch(pub.getEpoch());
            }
        }
        this.listener.onPublication(this, event);
    }

    void moveToSubscribed(Protocol.SubscribeResult result) throws Exception {
        // Leaving SUBSCRIBING: drop any pending resubscribe task and reset the
        // resubscribe backoff step.
        this.clearSubscribingState();
        this.setState(SubscriptionState.SUBSCRIBED);
        // The flag comes from every reply: a channel without recovery isn't asked to recover
        // again, or every resubscribe would report a failed recovery though nothing was lost.
        this.recover = result.getRecoverable();
        this.deltaNegotiated = result.getDelta();
        // Channel compaction: register the numeric channel ID assigned by the
        // server (0 when not negotiated — also clears a stale ID from a previous
        // subscribe session).
        this.setPushId(result.getId());

        byte[] data = null;
        if (result.getData() != null) {
            data = result.getData().toByteArray();
        }
        // The position of the reply is stored before the subscribed event, as in
        // centrifuge-js: the event reports it, and a handler that throws stops the
        // client before anything after the event runs, which made the next recovery
        // start from an older position. After a recovery it is the position recovered
        // from, which the recovered publications below move.
        // A reply with neither an offset nor an epoch has no position: the server knows no
        // stream of the channel, e.g. its broker read from a replica that lags behind. It
        // doesn't replace the position known already.
        if (result.getOffset() > 0 || !result.getEpoch().isEmpty()) {
            this.setOffset(result.getOffset());
            this.setEpoch(result.getEpoch());
        }
        SubscribedEvent event = new SubscribedEvent(result.getWasRecovering(), result.getRecovered(), result.getPositioned(), result.getRecoverable(), result.getPositioned() || result.getRecoverable() ? new StreamPosition(result.getOffset(), result.getEpoch()) : null, data);
        this.listener.onSubscribed(this, event);

        for (Protocol.Publication publication : result.getPublicationsList()) {
            this.client.handlePub(this.channel, publication);
        }

        for(Map.Entry<Long, CallFuture<Throwable>> entry: this.futures.entrySet()) {
            CallFuture<Throwable> f = entry.getValue();
            f.complete(null);
        }
        this.futures.clear();

        if (result.getExpires()) {
            this.refreshTask = this.client.getScheduler().schedule(
                Subscription.this::sendRefresh,
                result.getTtl(),
                TimeUnit.SECONDS
            );
        }
    }

    /**
     * The server refused the subscription for good, maybe because of the token: a later
     * subscribe() gets a new one. Without a token getter there is none to get.
     */
    private void dropRefusedToken() {
        if (this.opts.getTokenGetter() != null) {
            this.token = "";
        }
    }

    void subscribeError(ReplyError err) {
        if (err.getCode() == Client.ERROR_CODE_UNRECOVERABLE_POSITION && this.opts.getStateGetter() != null) {
            // Unrecoverable position with state getter: reset position so the next
            // subscribe attempt calls the getter to reload app state from scratch.
            this.recover = false;
            this.stateLoaded = false;
            this.setOffset(0);
            this.setEpoch("");
            this.setPrevData(null);
            this.scheduleResubscribe();
            return;
        }
        if (err.getCode() == 109 && this.opts.getTokenGetter() == null) {
            // The token expired and there is no token getter to get another one: like a
            // connection, unauthorized, instead of subscribing again without a token (the
            // server answers 103 and the app sees "permission denied"). As centrifuge-js.
            this.listener.onError(this, new SubscriptionErrorEvent(new ConfigurationError(
                    new Exception("subscription token expired but no tokenGetter set in SubscriptionOptions"))));
            this._unsubscribe(false, Client.UNSUBSCRIBED_UNAUTHORIZED, "unauthorized");
            return;
        }
        this.listener.onError(this, new SubscriptionErrorEvent(new SubscriptionSubscribeError(err)));
        if (err.getCode() == 109) { // Token expired.
            this.token = "";
            this.scheduleResubscribe();
        } else if (err.isTemporary()) {
            this.scheduleResubscribe();
        } else {
            this.dropRefusedToken();
            this._unsubscribe(false, err.getCode(), err.getMessage());
        }
    }

    /**
     * Set the server-side publication tags filter. Applied on the next subscribe
     * attempt, not the current one. Pass {@code null} to clear it. Cannot be
     * combined with delta compression. Build with {@link FilterNodeBuilder}.
     *
     * @throws IllegalStateException if delta compression is enabled for this subscription.
     */
    public void setTagsFilter(FilterNode tagsFilter) {
        if (tagsFilter != null && this.opts.getDelta() != null && !this.opts.getDelta().isEmpty()) {
            throw new IllegalStateException("cannot use delta and tags filter together");
        }
        this.tagsFilter = tagsFilter;
    }

    /**
     * Subscribe to the channel.
     *
     * @throws IllegalStateException if the subscription was removed from the client: the
     *                               client no longer tracks it, so the server would keep a
     *                               subscription whose publications are dropped.
     */
    public void subscribe() {
        if (this.removed) {
            throw new IllegalStateException("subscription to the channel " + this.channel + " was removed from the client");
        }
        this.client.getExecutor().submit(() -> {
            if (Subscription.this.removed) {
                return;
            }
            if (Subscription.this.getState() == SubscriptionState.SUBSCRIBED || Subscription.this.getState() == SubscriptionState.SUBSCRIBING) {
                return;
            }
            Subscription.this.setState(SubscriptionState.SUBSCRIBING);
            try {
                Subscription.this.listener.onSubscribing(Subscription.this, new SubscribingEvent(Client.SUBSCRIBING_SUBSCRIBE_CALLED, "subscribe called"));
            } finally {
                // A handler that throws doesn't stop the subscribe; one that called
                // unsubscribe() queued it after this step.
                Subscription.this.sendSubscribe();
            }
        });
    }

    Protocol.SubscribeRequest createSubscribeRequest() {
        final boolean isRecover = this.getRecover();
        StreamPosition streamPosition = new StreamPosition();

        if (isRecover) {
            streamPosition.setOffset(this.getOffset());
            streamPosition.setEpoch(this.getEpoch());
        }

        Protocol.SubscribeRequest.Builder builder = Protocol.SubscribeRequest.newBuilder();

        builder.setChannel(this.channel).setToken(this.token);
        if (this.data != null) {
            builder.setData(this.data);
        }
        if (isRecover) {
            builder.setRecover(true)
                    .setEpoch(streamPosition.getEpoch())
                    .setOffset(streamPosition.getOffset());
        }

        builder.setPositioned(this.opts.isPositioned());
        builder.setRecoverable(this.opts.isRecoverable());
        builder.setJoinLeave(this.opts.isJoinLeave());
        builder.setDelta(this.opts.getDelta());
        if (this.tagsFilter != null) {
            builder.setTf(this.tagsFilter.getProtoNode());
        }
        // Always offer channel compaction: when the server supports and allows it,
        // the subscribe result carries a numeric channel ID and subsequent pushes
        // use that ID instead of the string channel name.
        long flag = Client.SUBSCRIPTION_FLAG_CHANNEL_COMPACTION;
        if (this.opts.getStateGetter() != null) {
            // Ask the server to reject the subscribe with error 112 when recovery
            // from the provided position is impossible, instead of returning
            // recovered=false — so we can call the state getter again to reload state.
            flag |= Client.SUBSCRIPTION_FLAG_REJECT_UNRECOVERED;
        }
        builder.setFlag(flag);

        return builder.build();
    }

    void sendSubscribe() {
        if (this.client.getState() != ClientState.CONNECTED) {
            // Subscribed once the client connects (the connect reply resubscribes every
            // subscribing subscription), as centrifuge-js: no token or state requested
            // while disconnected, and no second request for the same subscribe on connect.
            return;
        }
        // State getter: ask the app for its current state position. Only called
        // when we don't have a saved position (first subscribe or after a position
        // reset due to unrecoverable position error 112). On normal reconnects with
        // a valid saved position we skip the getter and let the server try recovery —
        // the getter is only called again if recovery fails.
        if (this.opts.getStateGetter() != null && !this.stateLoaded) {
            final long epoch = ++this.subscribeEpoch;
            SubscriptionGetStateEvent getStateEvent = new SubscriptionGetStateEvent(this.channel);
            Client.fetchSubscriptionState(this.opts.getStateGetter(), getStateEvent, (err, position) -> Subscription.this.client.submitAnswer(() -> {
                if (Subscription.this.subscribeEpoch != epoch) {
                    return;
                }
                if (Subscription.this.getState() != SubscriptionState.SUBSCRIBING) {
                    return;
                }
                if (err != null || position == null) {
                    Throwable cause = err != null ? err : new NullPointerException("null stream position");
                    Subscription.this.listener.onError(Subscription.this, new SubscriptionErrorEvent(new SubscriptionGetStateError(cause)));
                    Subscription.this.scheduleResubscribe();
                    return;
                }
                Subscription.this.recover = true;
                Subscription.this.stateLoaded = true;
                Subscription.this.setOffset(position.getOffset());
                Subscription.this.setEpoch(position.getEpoch() == null ? "" : position.getEpoch());
                Subscription.this.continueSubscribe();
            }));
            return;
        }
        this.continueSubscribe();
    }

    private void continueSubscribe() {
        if (this.token.equals("") && this.opts.getTokenGetter() != null) {
            final long epoch = ++this.subscribeEpoch;
            SubscriptionTokenEvent subscriptionTokenEvent = new SubscriptionTokenEvent(this.channel);
            Client.fetchSubscriptionToken(this.opts.getTokenGetter(), subscriptionTokenEvent, (err, token) -> Subscription.this.client.submitAnswer(() -> {
                if (Subscription.this.subscribeEpoch != epoch) {
                    return;
                }
                if (Subscription.this.getState() != SubscriptionState.SUBSCRIBING) {
                    return;
                }
                if (err != null) {
                    if (err instanceof UnauthorizedException) {
                        Subscription.this.failUnauthorized(true);
                        return;
                    }
                    Subscription.this.listener.onError(Subscription.this, new SubscriptionErrorEvent(new SubscriptionTokenError(err)));
                    Subscription.this.scheduleResubscribe();
                    return;
                }
                if (token == null || token.equals("")) {
                    Subscription.this.failUnauthorized(false);
                    return;
                }
                Subscription.this.token = token;
                Subscription.this.client.sendSubscribe(Subscription.this, Subscription.this.createSubscribeRequest());
            }));
        } else {
            Subscription.this.client.sendSubscribe(this, this.createSubscribeRequest());
        }
    }

    public void unsubscribe() {
        this.client.getExecutor().submit(() -> {
            Subscription.this._unsubscribe(true, Client.UNSUBSCRIBED_UNSUBSCRIBE_CALLED, "unsubscribe called");
        });
    }

    private void clearSubscribedState() {
        if (this.refreshTask != null) {
            this.refreshTask.cancel(true);
            this.refreshTask = null;
        }
        // Ends a refresh in flight (its token request or its sub_refresh command): a
        // resubscribe that reuses the token doesn't start a new attempt, so the stale
        // continuation would otherwise refresh the new subscribed period too and start a
        // second refresh chain.
        this.subscribeEpoch++;
    }

    private void clearSubscribingState() {
        // Reset the backoff step so the next resubscribe cycle starts from
        // minResubscribeDelay again instead of continuing to grow from where a
        // previous cycle left off.
        this.resubscribeAttempts = 0;
        if (this.resubscribeTask != null) {
            this.resubscribeTask.cancel(true);
            this.resubscribeTask = null;
        }
    }

    private void _unsubscribe(boolean sendUnsubscribe, int code, String reason) {
        if (this.getState() == SubscriptionState.UNSUBSCRIBED) {
            return;
        }
        if (this.getState() == SubscriptionState.SUBSCRIBED) {
            this.clearSubscribedState();
        } else if (this.getState() == SubscriptionState.SUBSCRIBING) {
            this.clearSubscribingState();
        }
        this.setState(SubscriptionState.UNSUBSCRIBED);
        this.unsubscribeCount++;
        // Channel compaction ID is no longer valid once unsubscribed.
        this.setPushId(0);
        if (sendUnsubscribe) {
            this.client.sendUnsubscribe(this.getChannel());
        }
        for(Map.Entry<Long, CallFuture<Throwable>> entry: this.futures.entrySet()) {
            CallFuture<Throwable> f = entry.getValue();
            f.complete(new SubscriptionStateError(this.getState()));
        }
        this.futures.clear();
        this.listener.onUnsubscribed(this, new UnsubscribedEvent(code, reason));
    }

    private void scheduleResubscribe() {
        if (this.getState() != SubscriptionState.SUBSCRIBING) {
            return;
        }
        if (this.resubscribeTask != null) {
            // One pending retry at most: an overwritten task fired too, subscribing again
            // or fetching a token while disconnected.
            this.resubscribeTask.cancel(false);
        }
        this.resubscribeTask = this.client.getScheduler().schedule(
                Subscription.this::startResubscribing,
                Subscription.this.backoff.duration(this.resubscribeAttempts, this.opts.getMinResubscribeDelay(), this.opts.getMaxResubscribeDelay()),
                TimeUnit.MILLISECONDS
        );
        this.resubscribeAttempts++;
    }

    void startResubscribing() {
        this.client.getExecutor().submit(() -> {
            // The retry timer may have fired just before the app's unsubscribe() (or a
            // subscribe reply) ran: it then belongs to an attempt that ended.
            if (Subscription.this.getState() != SubscriptionState.SUBSCRIBING) {
                return;
            }
            Subscription.this.sendSubscribe();
        });
    }

    boolean getRecover() {
        return this.recover;
    }

    private void failUnauthorized(boolean sendUnsubscribe) {
        this._unsubscribe(sendUnsubscribe, Client.UNSUBSCRIBED_UNAUTHORIZED, "unauthorized");
    }

    public void publish(byte[] data, ResultCallback<PublishResult> cb) {
        this.client.getExecutor().submit(() -> Subscription.this.publishSynchronized(data, cb));
    }

    private void publishSynchronized(byte[] data, ResultCallback<PublishResult> cb) {
        CallFuture<Throwable> f = new CallFuture<>();
        long call = ++this.lastCall;
        this.futures.put(call, f);
        this.client.settle(f, err -> {
            if (err != null) {
                cb.onDone(err, null);
                return;
            }
            this.futures.remove(call);
            this.client.publish(this.getChannel(), data, cb);
        }, e -> {
            Subscription.this.futures.remove(call);
            cb.onDone(e, null);
        });
        if (this.getState() == SubscriptionState.SUBSCRIBED) {
            f.complete(null);
        }
    }

    public void history(HistoryOptions opts, ResultCallback<HistoryResult> cb) {
        this.client.getExecutor().submit(() -> Subscription.this.historySynchronized(opts, cb));
    }

    private void historySynchronized(HistoryOptions opts, ResultCallback<HistoryResult> cb) {
        CallFuture<Throwable> f = new CallFuture<>();
        long call = ++this.lastCall;
        this.futures.put(call, f);
        this.client.settle(f, err -> {
            if (err != null) {
                cb.onDone(err, null);
                return;
            }
            this.futures.remove(call);
            this.client.history(this.getChannel(), opts, cb);
        }, e -> {
            Subscription.this.futures.remove(call);
            cb.onDone(e, null);
        });
        if (this.getState() == SubscriptionState.SUBSCRIBED) {
            f.complete(null);
        }
    }

    public void presence(ResultCallback<PresenceResult> cb) {
        this.client.getExecutor().submit(() -> Subscription.this.presenceSynchronized(cb));
    }

    private void presenceSynchronized(ResultCallback<PresenceResult> cb) {
        CallFuture<Throwable> f = new CallFuture<>();
        long call = ++this.lastCall;
        this.futures.put(call, f);
        this.client.settle(f, err -> {
            if (err != null) {
                cb.onDone(err, null);
                return;
            }
            this.futures.remove(call);
            this.client.presence(this.getChannel(), cb);
        }, e -> {
            Subscription.this.futures.remove(call);
            cb.onDone(e, null);
        });
        if (this.getState() == SubscriptionState.SUBSCRIBED) {
            f.complete(null);
        }
    }

    public void presenceStats(ResultCallback<PresenceStatsResult> cb) {
        this.client.getExecutor().submit(() -> Subscription.this.presenceStatsSynchronized(cb));
    }

    private void presenceStatsSynchronized(ResultCallback<PresenceStatsResult> cb) {
        CallFuture<Throwable> f = new CallFuture<>();
        long call = ++this.lastCall;
        this.futures.put(call, f);
        this.client.settle(f, err -> {
            if (err != null) {
                cb.onDone(err, null);
                return;
            }
            this.futures.remove(call);
            this.client.presenceStats(this.getChannel(), cb);
        }, e -> {
            Subscription.this.futures.remove(call);
            cb.onDone(e, null);
        });
        if (this.getState() == SubscriptionState.SUBSCRIBED) {
            f.complete(null);
        }
    }

    private byte[] getPrevData() {
        return prevData;
    }

    private void setPrevData(byte[] prevData) {
        this.prevData = prevData;
    }

    // Update the channel compaction ID registration in the client's push routing
    // registry. Pass 0 to clear (no compaction / sub gone). Always re-registers
    // even when the ID is unchanged: the client drops the registry on transport
    // teardown and on reconnect the server commonly assigns the same ID again, so
    // the registration must be restored. Runs on the client executor thread.
    private void setPushId(long id) {
        if (id == 0 && this.pushId == 0) {
            return;
        }
        long oldId = this.pushId;
        this.pushId = id;
        this.client.updateSubscriptionPushId(this, oldId, id);
    }

    // Resets cached subscription state on "state invalidated" (unsubscribe code
    // 2502 or connection disconnect code 3014) so the resubscribe re-syncs: clears
    // the token (next subscribe fetches a fresh one via the token getter), the
    // fossil delta base (a stale base would corrupt decoding of the first
    // publication), and the channel-compaction ID mapping. The recovery position
    // is reset to a sentinel epoch ("_") the server can never match (offset 0);
    // the recover flag is left untouched. So a recoverable subscription
    // resubscribes with wasRecovering=true, recovered=false — letting the app
    // reload via its existing recovery-failure path — while a non-recoverable one
    // just resubscribes (the sentinel is not sent). The real epoch/offset are
    // adopted from the subscribe reply. Runs on the client executor thread.
    void invalidateState() {
        if (this.opts.getTokenGetter() != null) {
            // Only a token the getter can replace: a static token is kept, and the
            // server rejects it if it's no longer valid.
            this.token = "";
        }
        // Only for a subscription with a position: a reply without one keeps what is stored,
        // and the sentinel would report a loss that didn't happen. A reply without recovery
        // clears the recover flag, but leaves the position.
        if (this.recover || this.stateLoaded || this.offset > 0 || !this.epoch.isEmpty()) {
            this.epoch = "_";
        }
        this.offset = 0;
        this.prevData = null;
        this.setPushId(0);
    }
}
