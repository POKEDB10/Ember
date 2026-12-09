package edu.ember.client;

import edu.ember.common.model.Message;
import edu.ember.common.model.MessageStatus;
import edu.ember.common.model.SocialPost;
import edu.ember.common.model.UserProfile;
import edu.ember.common.model.StoryItem;
import edu.ember.common.model.PollData;
import edu.ember.common.exceptions.EmberException;
import edu.ember.common.security.E2eCrypto;
import edu.ember.common.protocol.FrameFactory;
import edu.ember.common.protocol.KvPayloadCodec;
import edu.ember.common.protocol.WireFrame;
import edu.ember.common.protocol.WireOpcodes;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Facade for client authentication, messaging, and model observation. @concept Facade, MVC */
public final class ClientController implements AutoCloseable {
    private final ServerLink socket;
    private final ClientStateModel model = new ClientStateModel();
    private final OutboundSenderThread outbound;
    private final InboundReceiverThread inbound;
    private final AtomicLong correlationIds = new AtomicLong();
    private final ExecutorService outboxWriter = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ember-client-outbox-writer");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ember-client-heartbeat");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService mediaWorker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ember-client-media-worker");
        thread.setDaemon(true);
        return thread;
    });
    /** Frames are applied here, in arrival order, so decrypting never blocks the network reader. */
    private final ExecutorService frameWorker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ember-client-frames");
        thread.setDaemon(true);
        return thread;
    });
    /** Encrypts outgoing messages in order (it may wait for the recipients' device keys). */
    private final ExecutorService sealer = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ember-client-sealer");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<Long, java.util.concurrent.CompletableFuture<Map<String, String>>> keyRequests =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, KeyCacheEntry> keyCache = new java.util.concurrent.ConcurrentHashMap<>();
    /** This device's end-to-end key pair; null until signed in. */
    private volatile E2eCrypto.Identity identity;
    /** Keys this device used before it adopted the account key: kept to read older messages. */
    private volatile java.util.List<E2eCrypto.Identity> olderIdentities = java.util.List.of();
    /** True when {@link #identity} is the account key shared by all devices (never retired on logout). */
    private volatile boolean sharedIdentity;
    /** The password typed for the current sign-in, held only until the key backup is opened. */
    private volatile char[] pendingPassword;
    static final String LOCKED_TEXT = "🔒 This message cannot be read on this device "
            + "(sent before it was set up, or tampered with).";

    private record KeyCacheEntry(long atMs, java.util.List<E2eCrypto.DeviceKey> keys) { }

    /** The server refused to give out keys for a conversation (the same rules as sending to it). */
    private static final class KeysRefused extends IOException {
        private static final long serialVersionUID = 1L;

        KeysRefused(String message) {
            super(message);
        }
    }

    /** The current voice call (desktop calls always use the encrypted relay), or null. */
    private volatile CallSession call;
    private volatile CallSession lastCall;
    private volatile long ringCorrelation;
    private volatile long acceptCorrelation;
    private volatile Runnable callListener = () -> { };
    /** Server half of the calls v2 flag, from AUTH_OK. */
    private volatile boolean serverCallsV2;
    private final edu.ember.client.call.CallSettings callSettings;
    private volatile edu.ember.client.call.AudioDevices.Provider audioDevices = edu.ember.client.call.AudioDevices.JAVA_SOUND;

    private volatile String activeConversationId;
    private volatile String sessionToken;
    private volatile LocalOutbox outbox;
    private volatile boolean closing;
    private volatile boolean readReceiptsEnabled = true;
    private final Path clientDataRoot;

    public ClientController(String host, int port, Path trustStore, char[] password)
            throws Exception {
        this(host, port, trustStore, password, Path.of("client_data"));
    }

    public ClientController(String host, int port, Path trustStore, char[] password,
            Path clientDataRoot) throws Exception {
        this(ServerLink.tls(host, port, trustStore, password), clientDataRoot);
    }

    /** Works over any link: a direct TLS socket or the website's WebSocket. */
    public ClientController(ServerLink link, Path clientDataRoot) throws IOException {
        this.clientDataRoot = clientDataRoot;
        callSettings = edu.ember.client.call.CallSettings.load(clientDataRoot.resolve("call-settings.properties"));
        socket = link;
        outbound = new OutboundSenderThread(link.output());
        inbound = new InboundReceiverThread(link.input(), this);
        outbound.start();
        inbound.start();
        heartbeat.scheduleAtFixedRate(() -> {
            if (model.userId() != null && !socket.isClosed()) {
                ping();
            }
        }, 15, 15, TimeUnit.SECONDS);
    }

    public ClientStateModel model() { return model; }

    public void login(String username, char[] password) {
        pendingPassword = password.clone();
        sendCommand(WireOpcodes.CMD_AUTH_LOGIN, Map.of("user", username,
                "pass", new String(password), "calls", "1"));
    }

    public void register(String username, char[] password, String displayName) {
        pendingPassword = password.clone();
        sendCommand(WireOpcodes.CMD_AUTH_REGISTER, Map.of("user", username,
                "pass", new String(password), "displayName", displayName, "calls", "1"));
    }

    public String sendMessage(String conversationId, String body) {
        return sendMessageWithIdAndTtl(conversationId, body, UUID.randomUUID().toString(), 0);
    }

    public String sendMessage(String conversationId, String body, int ttlSec) {
        return sendMessageWithIdAndTtl(conversationId, body, UUID.randomUUID().toString(), ttlSec);
    }

    public String sendMessageWithId(String conversationId, String body, String clientMsgId) {
        return sendMessageWithIdAndTtl(conversationId, body, clientMsgId, 0);
    }

    public String sendMessageWithIdAndTtl(String conversationId, String body, String clientMsgId,
            int ttlSec) {
        return sendMessageWithReply(conversationId, body, clientMsgId, ttlSec, "");
    }

    public String sendReply(String conversationId, String body, int ttlSec, String replyToId) {
        return sendMessageWithReply(conversationId, body, UUID.randomUUID().toString(), ttlSec,
                replyToId);
    }

    public String forwardMessage(String sourceMessageId, String targetConversationId) {
        Message source = model.conversationIds().stream()
                .flatMap(id -> model.messages(id).stream())
                .filter(message -> message.clientMsgId().equals(sourceMessageId))
                .findFirst().orElseThrow();
        Message forwarded = new Message(source, UUID.randomUUID().toString(), model.userId(),
                targetConversationId, System.currentTimeMillis());
        return sendMessageWithId(targetConversationId, forwarded.body(), forwarded.clientMsgId());
    }

    private String sendMessageWithReply(String conversationId, String body, String clientMsgId,
            int ttlSec, String replyToId) {
        if (model.userId() == null) {
            throw new IllegalStateException("Authenticate before sending a message");
        }
        if (ttlSec != 0 && ttlSec != 15) {
            throw new IllegalArgumentException("Supported message TTL values are 0 and 15 seconds");
        }
        String replyPreview = model.messages(conversationId).stream()
                .filter(message -> message.clientMsgId().equals(replyToId)).findFirst()
                .map(message -> message.body().substring(0, Math.min(100, message.body().length())))
                .orElse("");
        if (model.messages(conversationId).stream()
                .noneMatch(existing -> existing.clientMsgId().equals(clientMsgId))) {
            Message message = new Message(clientMsgId, model.userId(), conversationId, body,
                    System.currentTimeMillis(), ttlSec, replyToId, replyPreview);
            message.advanceStatus(MessageStatus.PENDING_LOCAL);
            model.addMessage(message);
        }
        // Encrypted on this device first; the server only ever stores and forwards the sealed text.
        sealer.execute(() -> {
            String sealed;
            try {
                sealed = sealBody(conversationId, clientMsgId, body);
            } catch (Exception exception) {
                model.deleteMessage(clientMsgId);
                if (!(exception.getCause() instanceof KeysRefused)) { // a refusal already shows the server's error
                    model.setError("400", "Not sent: " + exception.getMessage());
                }
                return;
            }
            WireFrame frame = commandFrame(WireOpcodes.CMD_MSG_SEND,
                    Map.of("clientMsgId", clientMsgId, "convId", conversationId, "body", sealed,
                            "ttlSec", Integer.toString(ttlSec), "replyToId", replyToId));
            outboxWriter.execute(() -> persistAndSend(frame));
        });
        return clientMsgId;
    }

    public void resume(String token, long lastGlobalSeq) {
        sendCommand(WireOpcodes.CMD_AUTH_RESUME,
                Map.of("token", token, "lastGlobalSeq", Long.toString(lastGlobalSeq), "calls", "1"));
    }

    public void resumeStoredSession(String userId) throws IOException {
        Path tokenFile = clientDataRoot.resolve(userId).resolve("session.token");
        if (!Files.exists(tokenFile)) {
            throw new IOException("No saved session token");
        }
        String token = Files.readString(tokenFile, StandardCharsets.UTF_8);
        resume(token, model.lastGlobalSequence());
    }

    public void ping() {
        sendCommand(WireOpcodes.CMD_PING, Map.of());
    }

    public void simulateNetworkDrop() {
        try {
            socket.close();
        } catch (IOException exception) {
            model.setError("500", "Could not simulate connection drop");
        }
    }

    public void requestHistory(String conversationId, long beforeSequence, int limit) {
        sendCommand(WireOpcodes.CMD_HISTORY_PULL, Map.of("convId", conversationId,
                "beforeSeq", Long.toString(beforeSequence), "limit", Integer.toString(limit)));
    }

    public String sessionToken() { return sessionToken; }
    public String transport() { return socket.describe(); }
    public boolean readReceiptsEnabled() { return readReceiptsEnabled; }
    public void setReadReceiptsEnabled(boolean enabled) { readReceiptsEnabled = enabled; }

    public void openConversation(String conversationId) {
        activeConversationId = conversationId;
        model.openConversation(conversationId);
    }

    public void markRead(String conversationId, String messageId) {
        sendCommand(WireOpcodes.CMD_MSG_RECEIPT, Map.of("convId", conversationId,
                "clientMsgId", messageId, "status", "READ"));
    }

    public void setTyping(String conversationId, boolean typing) {
        sendCommand(WireOpcodes.CMD_TYPING, Map.of("convId", conversationId,
                "typing", Boolean.toString(typing)));
    }

    public void reactMessage(String clientMsgId, String emoji, boolean remove) {
        sendCommand(WireOpcodes.CMD_MSG_REACT, Map.of("clientMsgId", clientMsgId,
                "emoji", emoji, "remove", Boolean.toString(remove)));
    }

    public void editMessage(String clientMsgId, String newBody) {
        String conversationId = model.conversationIds().stream()
                .filter(id -> model.messages(id).stream().anyMatch(m -> m.clientMsgId().equals(clientMsgId)))
                .findFirst().orElse(null);
        sealer.execute(() -> {
            try {
                String sealed = conversationId == null ? newBody : sealBody(conversationId, clientMsgId, newBody);
                sendCommand(WireOpcodes.CMD_MSG_EDIT, Map.of("clientMsgId", clientMsgId, "newBody", sealed));
            } catch (Exception exception) {
                model.setError("400", "Edit not sent: " + exception.getMessage());
            }
        });
    }

    public void deleteMessage(String clientMsgId) {
        sendCommand(WireOpcodes.CMD_MSG_DELETE, Map.of("clientMsgId", clientMsgId));
    }

    public void pinMessage(String clientMsgId, boolean pinned) {
        sendCommand(WireOpcodes.CMD_MSG_PIN, Map.of("clientMsgId", clientMsgId,
                "pinned", Boolean.toString(pinned)));
    }

    public void starMessage(String clientMsgId, boolean starred) {
        sendCommand(WireOpcodes.CMD_MSG_STAR, Map.of("clientMsgId", clientMsgId,
                "starred", Boolean.toString(starred)));
    }

    public void createGroup(String name, String description) {
        sendCommand(WireOpcodes.CMD_GROUP_CREATE,
                Map.of("name", name, "desc", description, "member.n", "0"));
    }

    public void changeGroupMember(String groupId, String targetUser, String action) {
        sendCommand(WireOpcodes.CMD_GROUP_MEMBER,
                Map.of("groupId", groupId, "targetUser", targetUser, "action", action));
    }

    public void requestGroupInfo(String groupId) {
        sendCommand(WireOpcodes.CMD_GROUP_INFO, Map.of("groupId", groupId));
    }

    public void updateProfile(String displayName, String bio) {
        updateProfile(displayName, bio, false);
    }

    public void updateProfile(String displayName, String bio, boolean privateAccount) {
        sendCommand(WireOpcodes.CMD_PROFILE_UPDATE, Map.of("userId", model.userId(),
                "displayName", displayName, "bio", bio,
                "privateAccount", Boolean.toString(privateAccount)));
    }

    public void follow(String targetUserId, boolean following) {
        sendCommand(WireOpcodes.CMD_FOLLOW_ACTION, Map.of("targetUserId", targetUserId,
                "follow", Boolean.toString(following)));
    }

    public void approveFollow(String followerUserId, boolean approve) {
        sendCommand(WireOpcodes.CMD_FOLLOW_ACTION, Map.of("targetUserId", followerUserId,
                "action", "APPROVE", "approve", Boolean.toString(approve)));
    }

    public void blockUser(String targetUserId, boolean blocked) {
        sendCommand(WireOpcodes.CMD_USER_BLOCK, Map.of("targetUserId", targetUserId,
                "blocked", Boolean.toString(blocked)));
    }

    public void reportObject(String targetType, String targetId, String reason) {
        sendCommand(WireOpcodes.CMD_MOD_REPORT, Map.of("targetType", targetType,
                "targetId", targetId, "reason", reason));
    }

    public void uploadMedia(byte[] imageBytes, String fileName) {
        mediaWorker.execute(() -> {
            String encoded = java.util.Base64.getEncoder().encodeToString(imageBytes);
            sendCommand(WireOpcodes.CMD_MEDIA_UPLOAD,
                    Map.of("fileName", fileName, "data", encoded));
        });
    }

    public void createPost(String mediaId, String caption) {
        sendCommand(WireOpcodes.CMD_POST_CREATE, Map.of("mediaId", mediaId, "caption", caption));
    }

    public void createStory(String mediaId, String caption) {
        sendCommand(WireOpcodes.CMD_STORY_CREATE,
                Map.of("mediaId", mediaId, "caption", caption));
    }

    public void requestStories() {
        sendCommand(WireOpcodes.CMD_STORY_VIEW, Map.of());
    }

    public void createPoll(String groupId, String question, java.util.List<String> options) {
        Map<String, String> fields = new HashMap<>();
        fields.put("groupId", groupId);
        fields.put("question", question);
        fields.put("option.n", Integer.toString(options.size()));
        for (int index = 0; index < options.size(); index++) {
            fields.put("option." + index, options.get(index));
        }
        sendCommand(WireOpcodes.CMD_POLL_CREATE, fields);
    }

    public void votePoll(String pollId, int option) {
        sendCommand(WireOpcodes.CMD_POLL_VOTE,
                Map.of("pollId", pollId, "option", Integer.toString(option)));
    }

    public void closePoll(String pollId) {
        sendCommand(WireOpcodes.CMD_POLL_CLOSE, Map.of("pollId", pollId));
    }

    public void requestAdminData() {
        sendCommand(WireOpcodes.CMD_ADMIN_ACTION, Map.of("action", "REPORTS"));
    }

    public void unlockUser(String username) {
        sendCommand(WireOpcodes.CMD_ADMIN_ACTION,
                Map.of("action", "UNLOCK", "username", username));
    }

    public void interactPost(String postId, String action, String text) {
        sendCommand(WireOpcodes.CMD_POST_INTERACT,
                Map.of("postId", postId, "action", action, "text", text == null ? "" : text));
    }

    public void requestFeed(String ownerUserId) {
        sendCommand(WireOpcodes.CMD_FEED_PULL,
                Map.of("ownerUserId", ownerUserId == null ? "" : ownerUserId, "limit", "30"));
    }

    public void requestProfile(String userId) {
        sendCommand(WireOpcodes.CMD_PROFILE_GET, Map.of("userId", userId));
    }

    public void requestMedia(String mediaId, boolean thumbnail) {
        sendCommand(WireOpcodes.CMD_MEDIA_GET, Map.of("mediaId", mediaId,
                "thumbnail", Boolean.toString(thumbnail)));
    }

    /** Logging out also retires this device's key: it gets no new encrypted messages and forgets its key. */
    // ---- voice calls ----

    public CallSession call() { return call; }

    /** The call that just ended, so its window can show why. */
    public CallSession lastCall() { return lastCall; }

    /** Runs on the Swing thread whenever a call starts, changes or ends. */
    public void setCallListener(Runnable listener) { callListener = listener; }

    private void callChanged() {
        CallSession current = call;
        if (current != null && current.state() == CallSession.State.ENDED) {
            lastCall = current;
            call = null;
        }
        javax.swing.SwingUtilities.invokeLater(() -> callListener.run());
    }

    private CallSession newCall(String conversationId, boolean incoming, String callId) {
        String[] parts = conversationId.split(":");
        String title = parts.length == 3 ? (parts[1].equals(model.userId()) ? parts[2] : parts[1])
                : java.util.Optional.ofNullable(model.groupDetails(parts[1])).map(g -> "#" + g.name()).orElse("group");
        boolean v2 = serverCallsV2 && callSettings.callsV2();
        return new CallSession(model.userId(), conversationId, title, incoming, callId,
                (kind, fields) -> {
                    Map<String, String> all = new HashMap<>(fields);
                    all.put("kind", kind);
                    sendCommand(WireOpcodes.CMD_CALL, all);
                },
                packet -> outbound.enqueue(new WireFrame.Builder(WireOpcodes.CMD_CALL_MEDIA).payload(packet).build()),
                this::callChanged,
                v2 ? callSettings : null, audioDevices,
                v2 ? new edu.ember.client.call.StatsLog(clientDataRoot.resolve("call-stats.log")) : null);
    }

    /** This device's call settings (quality mode, devices, Speaker mode, overlay, v2 switch). */
    public edu.ember.client.call.CallSettings callSettings() {
        return callSettings;
    }

    /** True when the server offers calls v2 (the device setting must also be on). */
    public boolean serverCallsV2() {
        return serverCallsV2;
    }

    /** Tests replace the real microphone and speaker. */
    public void setAudioDevices(edu.ember.client.call.AudioDevices.Provider devices) {
        audioDevices = devices;
    }

    /** Starts a voice call in a direct or group chat. */
    public void startCall(String conversationId) {
        if (call != null || model.userId() == null) {
            return;
        }
        call = newCall(conversationId, false, "");
        WireFrame ring = commandFrame(WireOpcodes.CMD_CALL, Map.of("kind", "ring", "convId", conversationId,
                "video", "false"));
        ringCorrelation = ring.correlationId();
        outbound.enqueue(ring);
        callChanged();
    }

    /**
     * Calls v2 hand-off link: the website page that offers to continue this voice call with video.
     * Null when there is nothing to hand off (no answered 1:1 v2 call, or no website address).
     */
    public String handoffUrl() {
        CallSession current = call;
        String web = socket.webUrl();
        if (web == null || current == null || !current.v2() || current.state() != CallSession.State.ACTIVE) {
            return null;
        }
        return web + "/?join=" + current.callId();
    }

    public void acceptCall() {
        CallSession current = call;
        if (current == null || current.state() != CallSession.State.RINGING_IN) {
            return;
        }
        WireFrame accept = commandFrame(WireOpcodes.CMD_CALL, Map.of("kind", "accept", "callId", current.callId()));
        acceptCorrelation = accept.correlationId();
        outbound.enqueue(accept);
    }

    public void hangUp() {
        CallSession current = call;
        if (current == null) {
            return;
        }
        if (!current.callId().isEmpty()) {
            sendCommand(WireOpcodes.CMD_CALL, Map.of("kind",
                    current.state() == CallSession.State.RINGING_IN ? "decline" : "end", "callId", current.callId()));
        }
        current.end("call ended");
    }

    private void onCallFrame(WireFrame frame, Map<String, String> fields) {
        String kind = fields.getOrDefault("kind", "");
        CallSession current = call;
        if (frame.correlationId() != 0 && frame.correlationId() == ringCorrelation && current != null) {
            current.ringing(fields.getOrDefault("callId", ""));
        } else if (frame.correlationId() != 0 && frame.correlationId() == acceptCorrelation && current != null) {
            current.roster(fields);
        } else if (kind.equals("ring")) {
            if (current != null) {
                sendCommand(WireOpcodes.CMD_CALL, Map.of("kind", "decline", "callId", fields.getOrDefault("callId", "")));
                return;
            }
            call = newCall(fields.getOrDefault("convId", ""), true, fields.get("callId"));
            callChanged();
        } else if (current != null && current.callId().equals(fields.get("callId"))) {
            current.onEvent(fields);
        }
    }

    public void logout() {
        hangUp();
        E2eCrypto.Identity me = identity;
        if (me != null && model.userId() != null) {
            if (!sharedIdentity) { // the account key stays active: the other devices still use it
                sendCommand(WireOpcodes.CMD_DEVICE_KEY, Map.of("deviceId", me.deviceId(), "action", "retire"));
            }
            try {
                Files.deleteIfExists(clientDataRoot.resolve(model.userId()).resolve("device-key.properties"));
            } catch (IOException exception) {
                model.setError("500", "Could not delete this device's key");
            }
        }
        sendCommand(WireOpcodes.CMD_AUTH_LOGOUT, Map.of());
        close();
    }

    public void addListener(ClientModelListener listener) { model.addListener(listener); }
    public void removeListener(ClientModelListener listener) { model.removeListener(listener); }

    @Override
    public void close() {
        CallSession current = call;
        if (current != null) {
            current.end("call ended");
        }
        closing = true;
        heartbeat.shutdownNow();
        frameWorker.shutdownNow();
        sealer.shutdownNow();
        keyRequests.values().forEach(future -> future.cancel(true));
        mediaWorker.shutdownNow();
        outbound.stopSending();
        outboxWriter.shutdown();
        try {
            socket.close();
        } catch (IOException exception) {
            model.setError("500", "Connection close failed");
        }
        inbound.interrupt();
    }

    /** Called on the network reader thread. Key replies are answered here; all else goes in order to the worker. */
    void handleFrame(WireFrame frame) {
        if (frame.opcode() == WireOpcodes.EVT_CALL_MEDIA) {
            CallSession current = call; // voice packets skip the queue: they must never wait
            if (current != null) {
                current.onMedia(frame.payload());
            }
            return;
        }
        if (frame.opcode() == WireOpcodes.EVT_KEYS || frame.opcode() == WireOpcodes.EVT_ERROR) {
            var waiting = keyRequests.remove(frame.correlationId());
            if (waiting != null) {
                Map<String, String> fields = KvPayloadCodec.decode(frame.payload());
                if (frame.opcode() == WireOpcodes.EVT_KEYS) {
                    waiting.complete(fields);
                    return;
                }
                // Refused (for example not a member, or blocked): the error is also shown as usual below.
                waiting.completeExceptionally(new KeysRefused(fields.getOrDefault("message", "Keys unavailable")));
            }
        }
        if (frame.opcode() == WireOpcodes.EVT_KEYS_CHANGED) {
            keyCache.clear();
            return;
        }
        try {
            frameWorker.execute(() -> handleFrameNow(frame));
        } catch (java.util.concurrent.RejectedExecutionException closed) {
            // the controller is closing
        }
    }

    private void handleFrameNow(WireFrame frame) {
        Map<String, String> fields = new HashMap<>(KvPayloadCodec.decode(frame.payload()));
        // An update changes a message we already have: judge it by that message's own chat, and drop
        // updates that claim another chat (the server must not move text between chats).
        String chat = fields.get("convId");
        if (frame.opcode() == WireOpcodes.EVT_MSG_UPDATE && fields.containsKey("clientMsgId")) {
            Message stored = storedMessage(fields.get("clientMsgId"));
            if (stored != null) {
                String sender = fields.get("senderUserId");
                if ((chat != null && !stored.conversationId().equals(chat))
                        || (sender != null && !stored.senderUserId().equals(sender))) {
                    return; // an update may not move a message to another chat or another sender
                }
                chat = stored.conversationId();
                fields.put("convId", chat);
                fields.put("senderUserId", stored.senderUserId()); // decrypt as the stored message only
            }
        }
        if (fields.getOrDefault("body", "").startsWith(E2eCrypto.PREFIX)) {
            openSealed(fields);
        } else if (fields.containsKey("body") && chat != null && model.userId() != null
                && wasEncrypted(chat)) {
            // Plain text in a chat that has been encrypted: shown, but clearly flagged as not verified.
            fields.put("body", "⚠ unencrypted message in an encrypted chat (not verified): " + fields.get("body"));
        }
        if (frame.opcode() == WireOpcodes.EVT_CALL) {
            onCallFrame(frame, fields);
            return;
        }
        if (frame.opcode() == WireOpcodes.EVT_ERROR && call != null
                && (frame.correlationId() == ringCorrelation || frame.correlationId() == acceptCorrelation)) {
            call.end(fields.getOrDefault("message", "call failed"));
        }
        if (frame.opcode() == WireOpcodes.EVT_AUTH_OK) {
            sessionToken = fields.get("token");
            serverCallsV2 = Boolean.parseBoolean(fields.getOrDefault("callsV2", "false"));
            String userId = fields.get("userId");
            initializeOutbox(userId);
            setUpIdentity(userId, fields.get("keyBackup"));
            model.authenticated(userId, "ADMIN".equals(fields.get("role")));
        } else if (frame.opcode() == WireOpcodes.EVT_MSG_ACK) {
            model.updateAcknowledgement(fields.get("clientMsgId"),
                    Long.parseLong(fields.get("convSeq")), Long.parseLong(fields.get("globalSeq")),
                    Long.parseLong(fields.getOrDefault("expiresAtMs", "0")));
            model.updateStatus(fields.get("clientMsgId"), MessageStatus.SENT);
            acknowledgeOutbox();
        } else if (frame.opcode() == WireOpcodes.EVT_MSG_UPDATE
                && fields.getOrDefault("state", "").equals("EXPIRED")) {
            model.removeMessage(fields.get("clientMsgId"));
        } else if (frame.opcode() == WireOpcodes.EVT_MSG_UPDATE
                && fields.getOrDefault("state", "").equals("REACTION")) {
            model.updateReaction(fields.get("clientMsgId"), fields.get("emoji"),
                    Integer.parseInt(fields.get("count")));
        } else if (frame.opcode() == WireOpcodes.EVT_MSG_UPDATE
                && fields.getOrDefault("state", "").equals("EDITED")) {
            model.updateMessageBody(fields.get("clientMsgId"), fields.get("body"));
        } else if (frame.opcode() == WireOpcodes.EVT_MSG_UPDATE
                && fields.getOrDefault("state", "").equals("DELETED")) {
            model.deleteMessage(fields.get("clientMsgId"));
        } else if (frame.opcode() == WireOpcodes.EVT_MSG_UPDATE
                && fields.getOrDefault("state", "").equals("PINNED")) {
            model.updatePinned(fields.get("clientMsgId"), Boolean.parseBoolean(fields.get("pinned")));
        } else if (frame.opcode() == WireOpcodes.EVT_MSG_UPDATE
                && fields.getOrDefault("state", "").equals("STARRED")) {
            model.updateStarred(fields.get("clientMsgId"), fields.get("userId"),
                    Boolean.parseBoolean(fields.get("starred")));
        } else if (frame.opcode() == WireOpcodes.EVT_MSG_DELIVER) {
            handleDelivery(fields);
        } else if (frame.opcode() == WireOpcodes.EVT_RECEIPT_UPDATE) {
            String names = fields.getOrDefault("readBy", "");
            model.updateReceipt(fields.get("clientMsgId"),
                    Integer.parseInt(fields.getOrDefault("delivered", "0")),
                    Integer.parseInt(fields.getOrDefault("read", "0")),
                    Integer.parseInt(fields.getOrDefault("total", "1")), names);
        } else if (frame.opcode() == WireOpcodes.EVT_SYNC_ITEM) {
            handleDelivery(fields);
        } else if (frame.opcode() == WireOpcodes.EVT_SYNC_DONE) {
            drainOutbox();
        } else if (frame.opcode() == WireOpcodes.EVT_GROUP_UPDATE) {
            model.updateGroup(fields.get("groupId"), Integer.parseInt(fields.get("member.n")));
            if (fields.containsKey("groupName")) {
                int count = Integer.parseInt(fields.get("member.n"));
                java.util.Map<String, edu.ember.common.model.UserRole> members = new java.util.HashMap<>();
                for (int index = 0; index < count; index++) {
                    members.put(fields.get("member." + index),
                            edu.ember.common.model.UserRole.valueOf(fields.get("role." + index)));
                }
                model.updateGroup(new edu.ember.common.model.GroupChat(fields.get("groupId"),
                        fields.get("groupName"), fields.get("description"), members));
            }
        } else if (frame.opcode() == WireOpcodes.EVT_HISTORY_PAGE) {
            model.addHistoryMessage(readMessage(fields));
        } else if (frame.opcode() == WireOpcodes.EVT_PONG) {
            model.heartbeatReceived();
        } else if (frame.opcode() == WireOpcodes.EVT_PRESENCE_UPDATE) {
            model.updatePresence(fields.get("userId"), Boolean.parseBoolean(fields.get("online")));
        } else if (frame.opcode() == WireOpcodes.EVT_TYPING) {
            model.updateTyping(fields.get("convId"), fields.get("userId"),
                    Boolean.parseBoolean(fields.get("typing")));
        } else if (frame.opcode() == WireOpcodes.EVT_PROFILE_DATA) {
            if (fields.containsKey("displayName")) {
                model.setProfile(new UserProfile(fields.get("userId"), fields.get("displayName"),
                        fields.getOrDefault("bio", ""), fields.getOrDefault("avatarMediaId", ""),
                        Boolean.parseBoolean(fields.getOrDefault("privateAccount", "false"))));
            }
        } else if (frame.opcode() == WireOpcodes.EVT_FEED_PAGE) {
            if (fields.containsKey("comment.n")) {
                int count = Integer.parseInt(fields.getOrDefault("comment.n", "0"));
                java.util.List<edu.ember.common.model.PostComment> comments = new java.util.ArrayList<>();
                for (int index = 0; index < count; index++) {
                    comments.add(new edu.ember.common.model.PostComment(
                            fields.get("comment.id." + index), fields.get("postId"),
                            fields.get("comment.author." + index),
                            fields.get("comment.text." + index),
                            Long.parseLong(fields.get("comment.created." + index))));
                }
                model.setComments(fields.get("postId"), comments);
                return;
            }
            int count = Integer.parseInt(fields.getOrDefault("post.n", "0"));
            java.util.List<SocialPost> posts = new java.util.ArrayList<>();
            for (int index = 0; index < count; index++) {
                posts.add(new SocialPost(fields.get("post." + index), fields.get("owner." + index),
                        fields.get("media." + index), fields.getOrDefault("caption." + index, ""),
                        Long.parseLong(fields.getOrDefault("created." + index, "0")),
                        Integer.parseInt(fields.getOrDefault("likes." + index, "0")),
                        Integer.parseInt(fields.getOrDefault("comments." + index, "0")),
                        Boolean.parseBoolean(fields.getOrDefault("liked." + index, "false"))));
            }
            model.setSocialPosts(posts);
        } else if (frame.opcode() == WireOpcodes.EVT_STORY_UPDATE) {
            int count = Integer.parseInt(fields.getOrDefault("story.n", "0"));
            java.util.List<StoryItem> stories = new java.util.ArrayList<>();
            for (int index = 0; index < count; index++) {
                stories.add(new StoryItem(fields.get("story." + index), fields.get("owner." + index),
                        fields.get("media." + index), fields.getOrDefault("caption." + index, ""),
                        Long.parseLong(fields.get("created." + index)),
                        Long.parseLong(fields.get("expires." + index))));
            }
            model.setStories(stories);
        } else if (frame.opcode() == WireOpcodes.EVT_POLL_UPDATE) {
            int optionCount = Integer.parseInt(fields.get("option.n"));
            int memberCount = Integer.parseInt(fields.get("member.n"));
            java.util.List<String> options = new java.util.ArrayList<>();
            java.util.List<String> members = new java.util.ArrayList<>();
            java.util.Map<String, Integer> votes = new java.util.HashMap<>();
            for (int index = 0; index < optionCount; index++) {
                options.add(fields.get("option." + index));
            }
            for (int index = 0; index < memberCount; index++) {
                String member = fields.get("member." + index);
                members.add(member);
                if (fields.containsKey("vote." + index)) {
                    votes.put(member, Integer.parseInt(fields.get("vote." + index)));
                }
            }
            PollData poll = new PollData(fields.get("pollId"), fields.get("groupId"),
                    fields.get("question"), options, members, fields.getOrDefault("creator", ""));
            votes.forEach(poll::vote);
            if (Boolean.parseBoolean(fields.get("closed"))) {
                poll.close(Long.parseLong(fields.getOrDefault("closedAt", "0")));
            }
            model.setPoll(poll);
        } else if (frame.opcode() == WireOpcodes.EVT_ADMIN_DATA) {
            int reportCount = Integer.parseInt(fields.getOrDefault("report.n", "0"));
            int lockedCount = Integer.parseInt(fields.getOrDefault("locked.n", "0"));
            java.util.List<edu.ember.common.model.ModerationReport> reports = new java.util.ArrayList<>();
            java.util.List<String> locked = new java.util.ArrayList<>();
            for (int index = 0; index < reportCount; index++) {
                reports.add(new edu.ember.common.model.ModerationReport(fields.get("report.id." + index),
                        fields.get("reporter." + index), fields.get("targetType." + index),
                        fields.get("targetId." + index), fields.get("reason." + index),
                        Long.parseLong(fields.get("created." + index))));
            }
            for (int index = 0; index < lockedCount; index++) { locked.add(fields.get("locked." + index)); }
            model.setAdminData(reports, locked);
        } else if (frame.opcode() == WireOpcodes.EVT_MEDIA_OK) {
            model.mediaUploaded(fields.get("mediaId"));
        } else if (frame.opcode() == WireOpcodes.EVT_MEDIA_DATA) {
            model.setMedia(fields.get("mediaId"), java.util.Base64.getDecoder().decode(fields.get("data")));
        } else if (frame.opcode() == WireOpcodes.EVT_ERROR) {
            model.setError(fields.getOrDefault("code", "500"),
                    fields.getOrDefault("message", "Request failed"));
        }
    }

    void connectionEnded(Exception exception) {
        if (!closing && !socket.isClosed()) {
            model.setError("503", "Connection ended: " + exception.getMessage());
        }
    }

    private void handleDelivery(Map<String, String> fields) {
        Message message = readMessage(fields);
        message.advanceStatus(MessageStatus.DELIVERED);
        model.addMessage(message);
        if (!message.senderUserId().equals(model.userId())) {
            sendCommand(WireOpcodes.CMD_MSG_RECEIPT, Map.of("convId", message.conversationId(),
                    "clientMsgId", message.clientMsgId(), "status", "DELIVERED"));
        }
    }

    private Message readMessage(Map<String, String> fields) {
        String replyToId = fields.getOrDefault("replyToId", "");
        String replyPreview = fields.getOrDefault("replyPreview", "");
        if (replyPreview.isEmpty() && !replyToId.isEmpty()) {
            // Encrypted chats: the server cannot quote the parent, so quote our own decrypted copy.
            replyPreview = model.messages(fields.get("convId")).stream()
                    .filter(parent -> parent.clientMsgId().equals(replyToId)).findFirst()
                    .map(parent -> parent.body().substring(0, Math.min(100, parent.body().length())))
                    .orElse("");
        }
        Message message = new Message(fields.get("clientMsgId"), fields.get("senderUserId"),
                fields.get("convId"), fields.get("body"),
                Long.parseLong(fields.get("serverTs")),
                Integer.parseInt(fields.getOrDefault("ttlSec", "0")),
                replyToId, replyPreview);
        message.setExpiresAtMs(Long.parseLong(fields.getOrDefault("expiresAtMs", "0")));
        int reactionCount = Integer.parseInt(fields.getOrDefault("reaction.n", "0"));
        for (int index = 0; index < reactionCount; index++) {
            message.setReactionCount(fields.get("reaction.emoji." + index),
                    Integer.parseInt(fields.get("reaction.count." + index)));
        }
        message.assignSequences(Long.parseLong(fields.get("convSeq")),
                Long.parseLong(fields.get("globalSeq")));
        // Sync items carry pin and star state, so a new device shows them without a live event.
        message.setPinned(Boolean.parseBoolean(fields.getOrDefault("pinned", "false")));
        if (Boolean.parseBoolean(fields.getOrDefault("starred", "false")) && model.userId() != null) {
            message.setStarred(model.userId(), true);
        }
        message.advanceStatus(MessageStatus.DELIVERED);
        return message;
    }

    // ---- end-to-end encryption (format shared with the website; see E2eCrypto) ----

    /**
     * Loads this device's key pair, or adopts the account key: with the password just typed, the
     * key backup from the server is opened, so this device reads the same messages as the account's
     * other devices. The first device of an account uploads its own key as the backup. The key used
     * before is kept to read older messages.
     */
    private void setUpIdentity(String userId, String backup) {
        char[] password = pendingPassword;
        pendingPassword = null;
        try {
            Path file = clientDataRoot.resolve(userId).resolve("device-key.properties");
            java.util.Properties saved = new java.util.Properties();
            E2eCrypto.Identity me = null;
            java.util.List<E2eCrypto.Identity> older = new java.util.ArrayList<>();
            if (Files.exists(file)) {
                try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    saved.load(reader);
                }
                me = E2eCrypto.loadIdentity(saved.getProperty("deviceId"),
                        E2eCrypto.decode(saved.getProperty("private")), saved.getProperty("public"));
                for (int index = 0; saved.containsKey("older." + index + ".deviceId"); index++) {
                    older.add(E2eCrypto.loadIdentity(saved.getProperty("older." + index + ".deviceId"),
                            E2eCrypto.decode(saved.getProperty("older." + index + ".private")),
                            saved.getProperty("older." + index + ".public")));
                }
            }
            boolean shared = "true".equals(saved.getProperty("shared"));
            boolean changed = me == null;
            if (me == null) {
                me = E2eCrypto.newIdentity();
            }
            boolean hasBackup = backup != null && !backup.isEmpty();
            String upload = null; // "0" = store the backup, "1" = replace the old one
            if (password != null && hasBackup && !me.deviceId().equals(E2eCrypto.backupDeviceId(backup))) {
                try {
                    E2eCrypto.Identity account = E2eCrypto.openBackup(password, userId, backup);
                    if (!changed) {
                        older.add(me);
                        sendCommand(WireOpcodes.CMD_DEVICE_KEY, Map.of("deviceId", me.deviceId(), "action", "retire"));
                    }
                    me = account;
                    shared = true;
                    changed = true;
                } catch (java.security.GeneralSecurityException passwordChanged) {
                    // The backup was sealed with an older password (reset by email): this key replaces it.
                    upload = "1";
                    shared = true;
                    changed = true;
                }
            } else if (password != null && !hasBackup) {
                upload = "0"; // the account's first device: its key becomes the account key
                shared = true;
                changed = true;
            } else if (hasBackup && me.deviceId().equals(E2eCrypto.backupDeviceId(backup))) {
                shared = true;
            }
            if (changed) {
                saved.clear();
                saved.setProperty("deviceId", me.deviceId());
                saved.setProperty("public", me.publicKey());
                saved.setProperty("private", E2eCrypto.encode(E2eCrypto.privateKeyBytes(me)));
                saved.setProperty("shared", Boolean.toString(shared));
                for (int index = 0; index < older.size(); index++) {
                    saved.setProperty("older." + index + ".deviceId", older.get(index).deviceId());
                    saved.setProperty("older." + index + ".public", older.get(index).publicKey());
                    saved.setProperty("older." + index + ".private",
                            E2eCrypto.encode(E2eCrypto.privateKeyBytes(older.get(index))));
                }
                Files.createDirectories(file.getParent());
                try (var writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                    saved.store(writer, "Ember device key: keep private, never share");
                }
                restrictToOwner(file);
            }
            identity = me;
            olderIdentities = java.util.List.copyOf(older);
            sharedIdentity = shared;
            sendCommand(WireOpcodes.CMD_DEVICE_KEY, Map.of("deviceId", me.deviceId(), "pub", me.publicKey()));
            if (upload != null) {
                // Sealing takes a moment (600,000 PBKDF2 rounds): done off the receive thread, after the key is registered.
                E2eCrypto.Identity account = me;
                String replace = upload;
                char[] secret = password;
                password = null; // the task below owns and wipes it
                sealer.execute(() -> {
                    try {
                        sendCommand(WireOpcodes.CMD_DEVICE_KEY, Map.of("deviceId", account.deviceId(), "action", "backup",
                                "backup", E2eCrypto.sealBackup(secret, userId, account), "replace", replace));
                    } catch (java.security.GeneralSecurityException exception) {
                        model.setError("500", "The key backup could not be made");
                    } finally {
                        java.util.Arrays.fill(secret, '\0');
                    }
                });
            }
        } catch (IOException | java.security.GeneralSecurityException | RuntimeException exception) {
            model.setError("500", "Encryption could not be set up on this device");
        } finally {
            if (password != null) {
                java.util.Arrays.fill(password, '\0');
            }
        }
    }

    private static void restrictToOwner(Path file) {
        try {
            Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException notPosix) {
            file.toFile().setReadable(false, false);
            file.toFile().setReadable(true, true);
        }
    }

    /** Device keys of everyone in a conversation, cached for a minute (refreshed on key changes). */
    private java.util.List<E2eCrypto.DeviceKey> keysFor(String conversationId, boolean fresh) throws Exception {
        KeyCacheEntry hit = keyCache.get(conversationId);
        if (hit != null && !fresh && System.currentTimeMillis() - hit.atMs() < 60_000) {
            return hit.keys();
        }
        WireFrame request = commandFrame(WireOpcodes.CMD_KEYS_GET, Map.of("convId", conversationId));
        var reply = new java.util.concurrent.CompletableFuture<Map<String, String>>();
        keyRequests.put(request.correlationId(), reply);
        outbound.enqueue(request);
        Map<String, String> fields;
        try {
            fields = reply.get(10, TimeUnit.SECONDS);
        } finally {
            keyRequests.remove(request.correlationId());
        }
        java.util.List<E2eCrypto.DeviceKey> keys = new java.util.ArrayList<>();
        int count = Integer.parseInt(fields.getOrDefault("n", "0"));
        java.util.List<String> members = chatMembers(conversationId);
        for (int index = 0; index < count; index++) {
            String user = fields.getOrDefault("user." + index, "");
            String device = fields.getOrDefault("dev." + index, "");
            String publicKey = fields.getOrDefault("pub." + index, "");
            // Only well-formed keys of people actually in this chat are used; anything else is ignored.
            E2eCrypto.Identity self = identity;
            boolean fakeSelf = self != null && device.equals(self.deviceId())
                    && (!user.equals(model.userId()) || !publicKey.equals(self.publicKey()));
            if (fakeSelf) {
                // Anything claiming to be this device must be exactly this device's key.
                model.setError("KEY", "⚠ The server listed a fake copy of this device. It was ignored.");
                continue;
            }
            if (device.matches("[A-Za-z0-9_-]{16,43}") && publicKey.matches("[A-Za-z0-9_-]{87}")
                    && user.matches("[a-z0-9_]{3,20}") && (members == null || members.contains(user))) {
                keys.add(new E2eCrypto.DeviceKey(user, device, publicKey,
                        Boolean.parseBoolean(fields.get("active." + index))));
            }
        }
        keyCache.put(conversationId, new KeyCacheEntry(System.currentTimeMillis(), keys));
        rememberKeyed(keys);
        noticeNewDevices(keys);
        return keys;
    }

    /**
     * Trust on first use: the first devices seen for a person are remembered. A device that shows
     * up later (a new phone, or a key the server slipped in) is announced, so the person can
     * compare the safety number before trusting it.
     */
    private synchronized void noticeNewDevices(java.util.List<E2eCrypto.DeviceKey> keys) {
        Path file = clientDataRoot.resolve(model.userId()).resolve("known-devices.txt");
        try {
            java.util.Set<String> known = new java.util.TreeSet<>(Files.exists(file)
                    ? Files.readAllLines(file, StandardCharsets.UTF_8) : java.util.List.of());
            java.util.Set<String> knownUsers = new java.util.HashSet<>();
            known.forEach(line -> knownUsers.add(line.split(" ")[0]));
            boolean changed = false;
            for (E2eCrypto.DeviceKey key : keys) {
                E2eCrypto.Identity self = identity;
                if (!key.active() || (self != null && isThisDevice(key, self))) {
                    continue;
                }
                String line = key.userId() + " " + key.deviceId() + " " + key.publicKey();
                if (known.add(line)) {
                    changed = true;
                    if (knownUsers.contains(key.userId())) {
                        // A device added to your own account also receives your messages: warn about that too.
                        model.setError("KEY", key.userId().equals(model.userId())
                                ? "🔑 A new device was added to YOUR account. If it is not yours, change your password."
                                : "🔑 " + key.userId() + " signed in on a new device. Compare the device codes.");
                    }
                }
            }
            if (changed) {
                Files.write(file, known, StandardCharsets.UTF_8);
            }
        } catch (IOException exception) {
            model.setError("500", "Could not save known devices");
        }
    }

    /** Chats that have ever carried an encrypted message: they never fall back to plain text. */
    private synchronized void markEncrypted(String conversationId) {
        Path file = clientDataRoot.resolve(model.userId()).resolve("encrypted-chats.txt");
        try {
            java.util.Set<String> chats = new java.util.TreeSet<>(Files.exists(file)
                    ? Files.readAllLines(file, StandardCharsets.UTF_8) : java.util.List.of());
            if (chats.add(conversationId)) {
                Files.write(file, chats, StandardCharsets.UTF_8);
            }
        } catch (IOException exception) {
            model.setError("500", "Could not save chat encryption state");
        }
    }

    private synchronized boolean wasEncrypted(String conversationId) {
        Path file = clientDataRoot.resolve(model.userId()).resolve("encrypted-chats.txt");
        try {
            return Files.exists(file) && Files.readAllLines(file, StandardCharsets.UTF_8).contains(conversationId);
        } catch (IOException exception) {
            return true; // unsure: refuse plain text
        }
    }

    private boolean isThisDevice(E2eCrypto.DeviceKey key, E2eCrypto.Identity self) {
        return key.userId().equals(model.userId()) && key.deviceId().equals(self.deviceId())
                && key.publicKey().equals(self.publicKey());
    }

    /** A device's code: 8 groups of 5 digits from 128 bits of its key's hash (the website computes the same). */
    public static String deviceCode(String publicKey) throws java.security.GeneralSecurityException {
        byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(E2eCrypto.decode(publicKey));
        StringBuilder code = new StringBuilder();
        for (int group = 0; group < 8; group++) {
            if (group > 0) {
                code.append(' ');
            }
            code.append(String.format("%05d", (((hash[2 * group] & 0xFF) << 8) | (hash[2 * group + 1] & 0xFF)) % 100_000));
        }
        return code.toString();
    }

    /**
     * How to check a direct chat: this device's code (from its own key, never from the server) and
     * the codes of the other person's devices as the server lists them. Each person finds their own
     * device code on the other's screen, and nobody should see a code they do not recognise.
     * Returns an empty string when the other person has no keys yet.
     */
    public String safetyNumber(String otherUserId) throws Exception {
        E2eCrypto.Identity me = identity;
        String self = model.userId();
        String conversationId = "dm:" + (self.compareTo(otherUserId) < 0 ? self + ":" + otherUserId : otherUserId + ":" + self);
        java.util.List<String> theirs = new java.util.ArrayList<>();
        java.util.List<String> myOthers = new java.util.ArrayList<>();
        for (E2eCrypto.DeviceKey key : keysFor(conversationId, true)) {
            if (key.active() && key.userId().equals(otherUserId)) {
                theirs.add(deviceCode(key.publicKey()));
            } else if (key.active() && me != null && key.userId().equals(self) && !isThisDevice(key, me)) {
                myOthers.add(deviceCode(key.publicKey()));
            }
        }
        if (theirs.isEmpty() || me == null) {
            return "";
        }
        return "This device:\n  " + deviceCode(me.publicKey())
                + (myOthers.isEmpty() ? "" : "\nYour other devices:\n  " + String.join("\n  ", myOthers))
                + "\n" + otherUserId + "'s devices:\n  " + String.join("\n  ", theirs);
    }

    private Path keyedFile() {
        return clientDataRoot.resolve(model.userId()).resolve("keyed-users.txt");
    }

    /** People we have ever seen keys for: we never fall back to plain text for them. */
    private synchronized void rememberKeyed(java.util.List<E2eCrypto.DeviceKey> keys) {
        try {
            java.util.Set<String> known = new java.util.TreeSet<>(Files.exists(keyedFile())
                    ? Files.readAllLines(keyedFile(), StandardCharsets.UTF_8) : java.util.List.of());
            boolean changed = false;
            for (E2eCrypto.DeviceKey key : keys) {
                changed |= key.active() && known.add(key.userId());
            }
            if (changed) {
                Files.write(keyedFile(), known, StandardCharsets.UTF_8);
            }
        } catch (IOException exception) {
            model.setError("500", "Could not save known encryption contacts");
        }
    }

    private synchronized boolean everKeyed(String userId) {
        try {
            return Files.exists(keyedFile()) && Files.readAllLines(keyedFile(), StandardCharsets.UTF_8).contains(userId);
        } catch (IOException exception) {
            return true; // unsure: refuse plain text
        }
    }

    /** The body to send: encrypted for every device in the chat, plain only for people never seen with keys. */
    private String sealBody(String conversationId, String clientMsgId, String text) throws Exception {
        E2eCrypto.Identity me = identity;
        if (me == null) {
            throw new IOException("encryption is not ready on this device");
        }
        java.util.List<E2eCrypto.DeviceKey> all = keysFor(conversationId, false);
        java.util.List<E2eCrypto.DeviceKey> active = all.stream().filter(E2eCrypto.DeviceKey::active).toList();
        boolean othersHaveKeys = active.stream().anyMatch(key -> !key.userId().equals(model.userId()));
        if (!othersHaveKeys) {
            // Plain text only for a chat that never used encryption, with people never seen with keys
            // (they have not opened the new app yet). Otherwise refuse: a server hiding keys cannot
            // trick this device into sending readable text.
            if (wasEncrypted(conversationId) || all.stream().anyMatch(key -> !key.userId().equals(model.userId()))
                    || members(conversationId).stream().anyMatch(this::everKeyed)) {
                throw new IOException("their devices are missing, so it cannot be encrypted");
            }
            return text;
        }
        markEncrypted(conversationId);
        return E2eCrypto.seal(me, conversationId, model.userId(), clientMsgId, text, active);
    }

    /** Everyone in a chat (this user included), or null when a group's members are not known yet. */
    private java.util.List<String> chatMembers(String conversationId) {
        String[] parts = conversationId.split(":");
        if (parts.length == 3 && parts[0].equals("dm")) {
            return java.util.List.of(parts[1], parts[2]);
        }
        var group = parts.length == 2 ? model.groupDetails(parts[1]) : null;
        return group == null ? null : new java.util.ArrayList<>(group.members().keySet());
    }

    /** A message we already hold, or null. */
    private Message storedMessage(String clientMsgId) {
        for (String conversationId : model.conversationIds()) {
            for (Message message : model.messages(conversationId)) {
                if (message.clientMsgId().equals(clientMsgId)) {
                    return message;
                }
            }
        }
        return null;
    }

    /** The other people in a chat: the partner of a direct chat, or the group's known members. */
    private java.util.List<String> members(String conversationId) {
        String[] parts = conversationId.split(":");
        if (parts.length == 3 && parts[0].equals("dm")) {
            return java.util.List.of(parts[1].equals(model.userId()) ? parts[2] : parts[1]);
        }
        var group = parts.length == 2 ? model.groupDetails(parts[1]) : null;
        return group == null ? java.util.List.of() : group.members().keySet().stream()
                .filter(member -> !member.equals(model.userId())).toList();
    }

    /** Replaces an encrypted body with its text, or with a notice when this device cannot read it. */
    private void openSealed(Map<String, String> fields) {
        String conversationId = fields.get("convId");
        String sender = fields.get("senderUserId");
        String id = fields.get("clientMsgId");
        try {
            E2eCrypto.Identity me = identity;
            if (me == null || conversationId == null || sender == null) {
                throw new java.security.GeneralSecurityException("cannot decrypt yet");
            }
            fields.put("body", openWithAnyKey(me, conversationId, sender, id, fields.get("body")));
            markEncrypted(conversationId);
        } catch (Exception exception) {
            fields.put("body", LOCKED_TEXT);
        }
    }

    /** Tries the current key, then the keys this device used before (older messages were sealed for those). */
    private String openWithAnyKey(E2eCrypto.Identity me, String conversationId, String sender, String id, String body)
            throws Exception {
        java.util.List<E2eCrypto.Identity> keys = new java.util.ArrayList<>(olderIdentities);
        keys.add(0, me);
        java.security.GeneralSecurityException last = null;
        for (E2eCrypto.Identity key : keys) {
            try {
                return E2eCrypto.open(key, conversationId, sender, id, body, keysFor(conversationId, false));
            } catch (java.security.GeneralSecurityException notThisKey) {
                last = notThisKey;
            }
        }
        try {
            return E2eCrypto.open(me, conversationId, sender, id, body, keysFor(conversationId, true));
        } catch (java.security.GeneralSecurityException stillUnknown) {
            throw last != null ? last : stillUnknown;
        }
    }

    private void sendCommand(int opcode, Map<String, String> fields) {
        outbound.enqueue(commandFrame(opcode, fields));
    }

    private WireFrame commandFrame(int opcode, Map<String, String> fields) {
        byte[] payload = edu.ember.common.protocol.KvPayloadCodec.encode(new HashMap<>(fields));
        return new WireFrame.Builder(opcode).correlationId(correlationIds.incrementAndGet())
                .payload(payload).build();
    }

    private void initializeOutbox(String userId) {
        try {
            Path userDirectory = clientDataRoot.resolve(userId);
            Files.createDirectories(userDirectory);
            outbox = new LocalOutbox(userDirectory.resolve("outbox.dat"));
            Files.writeString(userDirectory.resolve("session.token"), sessionToken,
                    StandardCharsets.UTF_8);
        } catch (IOException | EmberException exception) {
            model.setError("500", "Could not open local message outbox");
        }
    }

    private void persistAndSend(WireFrame frame) {
        try {
            LocalOutbox current = outbox;
            if (current == null) {
                throw new IOException("Outbox is not initialized");
            }
            current.enqueue(frame);
            outbound.enqueue(frame);
        } catch (IOException exception) {
            model.setError("507", "Could not save pending message");
        }
    }

    private void acknowledgeOutbox() {
        outboxWriter.execute(() -> {
            try {
                if (outbox != null && outbox.size() > 0) {
                    outbox.removeFirst();
                }
            } catch (IOException exception) {
                model.setError("507", "Could not update local message outbox");
            }
        });
    }

    private void drainOutbox() {
        LocalOutbox current = outbox;
        if (current == null) {
            return;
        }
        for (WireFrame frame : current.snapshot()) {
            outbound.enqueue(frame);
        }
    }
}
