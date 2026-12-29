package com.thermostream.ws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class StreamWebSocketHandler extends TextWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(StreamWebSocketHandler.class);
    public static final int MAX_OUTBOUND_QUEUE_SIZE = 256;
    public static final int MAX_SUBSCRIPTIONS_PER_SESSION = 32;

    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, ClientState> sessions = new ConcurrentHashMap<>();
    private final AtomicLong eventSeq = new AtomicLong(1);
    private final AtomicLong sentEvents = new AtomicLong(0);
    private final AtomicLong droppedEvents = new AtomicLong(0);
    private final ExecutorService senderExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "thermostream-ws-sender");
        t.setDaemon(true);
        return t;
    });

    public StreamWebSocketHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @PreDestroy
    public void shutdown() {
        senderExecutor.shutdownNow();
    }

    private static class ClientState {
        final WebSocketSession session;
        final ConcurrentHashMap<String, Subscription> subscriptions = new ConcurrentHashMap<>();
        final BlockingQueue<String> outboundQueue = new ArrayBlockingQueue<>(MAX_OUTBOUND_QUEUE_SIZE);
        final AtomicBoolean draining = new AtomicBoolean(false);

        ClientState(WebSocketSession session) {
            this.session = session;
        }
    }

    private record Subscription(String subscriptionId, String channel, String deviceId) {
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        ClientState state = new ClientState(session);
        sessions.put(session.getId(), state);
        enqueuePayload(state, Map.of("type", "CONNECTED", "serverTime", System.currentTimeMillis()));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        ClientState removed = sessions.remove(session.getId());
        if (removed != null) {
            removed.outboundQueue.clear();
            removed.subscriptions.clear();
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        ClientState state = sessions.get(session.getId());
        if (state == null) return;
        try {
            JsonNode node = objectMapper.readTree(message.getPayload());
            String type = node.path("type").asText();
            if ("SUBSCRIBE".equals(type)) {
                String subId = node.path("subscriptionId").asText();
                String channel = node.path("channel").asText();
                String deviceId = node.hasNonNull("deviceId") ? node.path("deviceId").asText() : null;
                if (subId.isBlank() || channel.isBlank() || subId.length() > 128 || channel.length() > 64) {
                    return;
                }
                if (!state.subscriptions.containsKey(subId) && state.subscriptions.size() >= MAX_SUBSCRIPTIONS_PER_SESSION) {
                    enqueuePayload(state, Map.of(
                            "type", "ERROR",
                            "code", "SUBSCRIPTION_LIMIT_EXCEEDED",
                            "message", "单会话最多允许 " + MAX_SUBSCRIPTIONS_PER_SESSION + " 个订阅"
                    ));
                    return;
                }
                state.subscriptions.put(subId, new Subscription(subId, channel, deviceId));
                enqueuePayload(state, Map.of("type", "SUBSCRIBED", "subscriptionId", subId, "channel", channel));
            } else if ("UNSUBSCRIBE".equals(type)) {
                String subId = node.path("subscriptionId").asText();
                state.subscriptions.remove(subId);
            } else if ("PING".equals(type)) {
                enqueuePayload(state, Map.of("type", "PONG", "serverTime", System.currentTimeMillis()));
            }
        } catch (Exception ex) {
            log.debug("Invalid WS message from {}: {}", session.getId(), ex.getMessage());
        }
    }

    public void broadcastChannel(String channel, String type, Object data) {
        String eventId = "evt-" + eventSeq.getAndIncrement();
        long now = System.currentTimeMillis();
        for (ClientState state : sessions.values()) {
            for (Subscription sub : state.subscriptions.values()) {
                if (channel.equals(sub.channel())) {
                    Map<String, Object> msg = new LinkedHashMap<>();
                    msg.put("type", type);
                    msg.put("subscriptionId", sub.subscriptionId());
                    msg.put("eventId", eventId);
                    msg.put("serverTime", now);
                    msg.put("data", data);
                    enqueuePayload(state, msg);
                }
            }
        }
    }

    public void broadcastDeviceTelemetry(String deviceId, Object data) {
        String eventId = "evt-" + eventSeq.getAndIncrement();
        long now = System.currentTimeMillis();
        for (ClientState state : sessions.values()) {
            for (Subscription sub : state.subscriptions.values()) {
                if ("DEVICE_TELEMETRY".equals(sub.channel()) && deviceId.equals(sub.deviceId())) {
                    Map<String, Object> msg = new LinkedHashMap<>();
                    msg.put("type", "TELEMETRY_UPDATED");
                    msg.put("subscriptionId", sub.subscriptionId());
                    msg.put("eventId", eventId);
                    msg.put("serverTime", now);
                    msg.put("data", data);
                    enqueuePayload(state, msg);
                }
            }
        }
    }

    public int getActiveConnections() {
        return sessions.size();
    }

    public long getSentEvents() {
        return sentEvents.get();
    }

    public long getDroppedEvents() {
        return droppedEvents.get();
    }

    private void enqueuePayload(ClientState state, Object payload) {
        if (!state.session.isOpen()) {
            droppedEvents.incrementAndGet();
            return;
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (Exception ex) {
            droppedEvents.incrementAndGet();
            return;
        }
        if (!state.outboundQueue.offer(json)) {
            droppedEvents.incrementAndGet();
            return;
        }
        scheduleDrain(state);
    }

    private void scheduleDrain(ClientState state) {
        if (state.draining.compareAndSet(false, true)) {
            try {
                senderExecutor.execute(() -> drainSession(state));
            } catch (RejectedExecutionException ex) {
                state.draining.set(false);
            }
        }
    }

    private void drainSession(ClientState state) {
        try {
            while (state.session.isOpen()) {
                String msg = state.outboundQueue.poll();
                if (msg == null) {
                    break;
                }
                try {
                    state.session.sendMessage(new TextMessage(msg));
                    sentEvents.incrementAndGet();
                } catch (IOException | IllegalStateException ex) {
                    droppedEvents.incrementAndGet();
                    break;
                }
            }
        } finally {
            state.draining.set(false);
            if (state.session.isOpen() && !state.outboundQueue.isEmpty()) {
                scheduleDrain(state);
            }
        }
    }

    public Set<String> getSubscribedChannels() {
        return sessions.values().stream()
                .flatMap(s -> s.subscriptions.values().stream().map(Subscription::channel))
                .collect(java.util.stream.Collectors.toSet());
    }
}
