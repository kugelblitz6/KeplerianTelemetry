package net.keplerian.telemetry.websocket;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.keplerian.telemetry.control.ControlService;
import net.keplerian.telemetry.flightrecord.KsdRequestException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 自作の制御プログラム用の WebSocket（/ws/control。KSD 側の Docs/ExternalControl.md 段階3d）。
 *
 * プログラムは KSD と同じ形の指令（Command〇〇、QueryOrbit など）を JSON で送る。受け側が KSD へ中継し、応答をプログラムの requestId を付けて返す。
 * Subscribe はプログラムごとに受け側で受け持ち、KSD へは全プログラムの最大の頻度・列の和で購読して、プログラムごとに間引いて送る。
 * プログラムがすべて切れたら、KSD の外部入力を0に戻す。
 */
@Component
public class ProgramWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(ProgramWebSocketHandler.class);

    /** 中継する問い合わせ（Command〇〇 はすべて中継する） */
    private static final Set<String> RELAYED_QUERIES = Set.of("QueryOrbit", "QueryLaunchParameters", "QueryManeuvers", "QueryPartsCatalog", "QueryDesigns", "QueryLaunchSites");

    private static final double MAX_RATE = 20.0;

    private record Subscription(double rate, List<String> fields, long lastSentNanos) {
    }

    private final ObjectMapper objectMapper;
    private final ControlService controlService;
    private final Set<WebSocketSession> sessions = ConcurrentHashMap.newKeySet();
    private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();

    public ProgramWebSocketHandler(ObjectMapper objectMapper, ControlService controlService) {
        this.objectMapper = objectMapper;
        this.controlService = controlService;
        controlService.addSampleListener(this::onFlightSample);
        controlService.addConnectListener(this::updateKsdSubscription);
    }

    @Override
    public void afterConnectionEstablished(@NonNull WebSocketSession session) {
        sessions.add(session);
        log.info("Program connected: {}", session.getId());
    }

    @Override
    public void afterConnectionClosed(@NonNull WebSocketSession session, @NonNull CloseStatus status) {
        sessions.remove(session);
        subscriptions.remove(session.getId());
        updateKsdSubscription();
        // プログラムが落ちたときに入力が残らないように（長さを指定した入力も含めて止める）
        if (sessions.isEmpty()) {
            controlService.sendWithoutResponse("CommandReleaseInputs", objectMapper.createObjectNode());
        }
        log.info("Program disconnected: {} ({})", session.getId(), status);
    }

    @Override
    protected void handleTextMessage(@NonNull WebSocketSession session, @NonNull TextMessage message) {
        String requestId = "";
        try {
            JsonNode root = objectMapper.readTree(message.getPayload());
            requestId = root.path("requestId").asText("");
            String messageType = root.path("messageType").asText("");
            if (!(root instanceof ObjectNode node)) {
                sendError(session, requestId, "message must be a JSON object");
                return;
            }
            if (messageType.equals("Subscribe")) {
                handleSubscribe(session, requestId, node);
                return;
            }
            if (!messageType.startsWith("Command") && !RELAYED_QUERIES.contains(messageType)) {
                sendError(session, requestId, "unknown messageType: " + messageType);
                return;
            }
            String clientRequestId = requestId;
            controlService.relay(node).whenComplete((response, error) -> {
                if (error != null) {
                    Throwable cause = error.getCause() != null ? error.getCause() : error;
                    sendError(session, clientRequestId, cause instanceof KsdRequestException kre ? kre.getMessage() : String.valueOf(cause));
                    return;
                }
                response.put("requestId", clientRequestId);
                sendQuietly(session, response.toString());
            });
        } catch (Exception e) {
            sendError(session, requestId, "invalid message: " + e.getMessage());
        }
    }

    private void handleSubscribe(WebSocketSession session, String requestId, ObjectNode request) {
        double rate = request.path("rate").asDouble(-1.0);
        if (rate < 0.0) {
            sendError(session, requestId, "rate is required (0 stops)");
            return;
        }
        rate = Math.min(rate, MAX_RATE);
        List<String> fields = new java.util.ArrayList<>();
        request.path("fields").forEach(field -> fields.add(field.asText()));
        Subscription previous = subscriptions.get(session.getId());
        if (rate == 0.0) {
            subscriptions.remove(session.getId());
        } else {
            subscriptions.put(session.getId(), new Subscription(rate, fields, 0L));
        }
        // 列名の確認は KSD に任せる（知らない列なら KSD が断る）
        ObjectNode ksdResult = updateKsdSubscriptionAndWait();
        ObjectNode result = objectMapper.createObjectNode();
        result.put("messageType", "CommandResult");
        result.put("requestId", requestId);
        boolean ok = ksdResult != null && ksdResult.path("ok").asBoolean(false);
        result.put("ok", ok);
        if (!ok) {
            // 断られたら前の購読のまま
            if (previous != null) {
                subscriptions.put(session.getId(), previous);
            } else {
                subscriptions.remove(session.getId());
            }
            result.put("reason", ksdResult != null ? ksdResult.path("reason").asText("rejected") : "KSD is not connected or did not respond");
            updateKsdSubscription();
        }
        result.put("rate", ok ? rate : (previous != null ? previous.rate() : 0.0));
        sendQuietly(session, result.toString());
    }

    /** 全プログラムの購読をまとめて KSD へ送る。最大の頻度で、列はどれかが全部を望めば全部、そうでなければ和 */
    private ObjectNode buildKsdSubscription() {
        double rate = 0.0;
        boolean allFields = false;
        Set<String> fields = new LinkedHashSet<>();
        for (Subscription subscription : subscriptions.values()) {
            rate = Math.max(rate, subscription.rate());
            if (subscription.fields().isEmpty()) {
                allFields = true;
            }
            fields.addAll(subscription.fields());
        }
        ObjectNode params = objectMapper.createObjectNode();
        params.put("rate", rate);
        if (!allFields && !fields.isEmpty()) {
            ArrayNode array = params.putArray("fields");
            fields.forEach(array::add);
        }
        return params;
    }

    private void updateKsdSubscription() {
        controlService.sendWithoutResponse("Subscribe", buildKsdSubscription());
    }

    private ObjectNode updateKsdSubscriptionAndWait() {
        ObjectNode message = buildKsdSubscription();
        message.put("messageType", "Subscribe");
        try {
            return controlService.relay(message).get();
        } catch (Exception e) {
            return null;
        }
    }

    private void onFlightSample(JsonNode sample) {
        long now = System.nanoTime();
        // KSD へ頼んでいる頻度（全プログラムの最大）。それと同じ頻度を求めるプログラムには間引かずに全部渡す
        // （KSD からは送信がまとまって届くことがあり、到着の間隔で間引くと取りこぼす）
        double ksdRate = subscriptions.values().stream().mapToDouble(Subscription::rate).max().orElse(0.0);
        JsonNode fieldNames = sample.path("fields");
        JsonNode values = sample.path("values");
        for (WebSocketSession session : sessions) {
            Subscription subscription = subscriptions.get(session.getId());
            // KSD はフレームごとにしか送れないので、到着の間隔は揺らぐ。間隔の8割を過ぎていれば送る（ちょうどの間隔で切ると1回おきに落ちる）
            if (subscription == null || (subscription.rate() < ksdRate && now - subscription.lastSentNanos() < (long) (0.8e9 / subscription.rate()))) {
                continue;
            }
            subscriptions.put(session.getId(), new Subscription(subscription.rate(), subscription.fields(), now));
            ObjectNode out = objectMapper.createObjectNode();
            out.put("messageType", "FlightSample");
            out.set("objectId", sample.path("objectId"));
            ArrayNode outFields = out.putArray("fields");
            ArrayNode outValues = out.putArray("values");
            for (int index = 0; index < fieldNames.size(); index++) {
                String name = fieldNames.get(index).asText();
                if (subscription.fields().isEmpty() || subscription.fields().contains(name)) {
                    outFields.add(name);
                    outValues.add(values.path(index));
                }
            }
            sendQuietly(session, out.toString());
        }
    }

    private void sendError(WebSocketSession session, String requestId, String reason) {
        ObjectNode error = objectMapper.createObjectNode();
        error.put("messageType", "Error");
        error.put("requestId", requestId);
        error.put("reason", reason);
        sendQuietly(session, error.toString());
    }

    private static void sendQuietly(WebSocketSession session, String payload) {
        if (!session.isOpen()) {
            return;
        }
        try {
            synchronized (session) {
                session.sendMessage(new TextMessage(payload));
            }
        } catch (Exception e) {
            log.warn("Failed to send to program {}: {}", session.getId(), e.getMessage());
        }
    }
}
