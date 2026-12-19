package net.keplerian.telemetry.websocket;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.keplerian.telemetry.control.ControlService;
import net.keplerian.telemetry.flightrecord.FlightRecordService;
import net.keplerian.telemetry.model.ObjectInfoMessage;
import net.keplerian.telemetry.model.SpaceObjectInput;
import net.keplerian.telemetry.model.TelemetryMessage;
import net.keplerian.telemetry.store.TelemetryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Component
public class KsdWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(KsdWebSocketHandler.class);

    private static final String QUERY_OBJECTS = "{\"messageType\":\"QueryObjects\"}";
    private static final String QUERY_TELEMETRY = "{\"messageType\":\"QueryTelemetry\"}";

    // -nan(ind) / nan / -inf など C++ 非数値リテラルを null に置換する。文字列値の内側には一致しない
    private static final Pattern NON_NUMERIC_PATTERN =
            Pattern.compile("(?<![\"\\w])-?(?:nan|inf(?:inity)?)(?:\\([^)]*\\))?(?![\"\\w])", Pattern.CASE_INSENSITIVE);

    private final ObjectMapper objectMapper;
    private final TelemetryStore store;
    private final FlightRecordService flightRecordService;
    private final ControlService controlService;
    private final Set<WebSocketSession> sessions = new CopyOnWriteArraySet<>();
    // refreshTelemetry() が待っている、次の Telemetry の受信
    private final Set<CompletableFuture<Void>> telemetryWaiters = new CopyOnWriteArraySet<>();

    public KsdWebSocketHandler(ObjectMapper objectMapper, TelemetryStore store, FlightRecordService flightRecordService, ControlService controlService) {
        this.objectMapper = objectMapper;
        this.store = store;
        this.flightRecordService = flightRecordService;
        this.controlService = controlService;
    }

    /**
     * 接続中の KSD へメッセージを送る（普通は1つ。複数あれば最初の1つ）
     *
     * @return 送れたら true。KSD が接続していなければ false
     */
    public boolean sendToKsd(String payload) {
        for (WebSocketSession session : sessions) {
            if (!session.isOpen()) continue;
            try {
                send(session, payload);
                return true;
            } catch (Exception e) {
                log.warn("Failed to send to {}: {}", session.getId(), e.getMessage());
            }
        }
        return false;
    }

    /** WebSocketSession の送信はスレッドセーフでないので、セッションごとに順に送る */
    private static void send(WebSocketSession session, String payload) throws java.io.IOException {
        synchronized (session) {
            session.sendMessage(new TextMessage(payload));
        }
    }

    @Override
    public void afterConnectionEstablished(@NonNull WebSocketSession session) throws Exception {
        sessions.add(session);
        log.info("KSD connected: {}", session.getId());
        send(session, QUERY_OBJECTS);
        log.debug("Sent QueryObjects to {}", session.getId());
        requestObjectList();
        controlService.onConnected();
    }

    public void requestObjectList() {
        for (WebSocketSession session : sessions) {
            if (!session.isOpen()) continue;
            try {
                send(session, QUERY_TELEMETRY);
                log.debug("Sent QueryTelemetry (scheduled) to {}", session.getId());
            } catch (Exception e) {
                log.warn("Failed to send QueryTelemetry to {}: {}", session.getId(), e.getMessage());
            }
        }
    }

    /**
     * KSD へ QueryTelemetry を送り、応答の Telemetry が届いてストアが更新されるまで待つ。
     * ストアの currentTime と selectedId は Telemetry を受け取ったときにしか変わらないので、
     * 問い合わせだけ送ってすぐ読むと前回の値が返る（機体を選ぶ前の selectedId など）。
     * ObjectList が変わっていれば KSD はその前に ObjectList を送るので、一覧も最新になる
     *
     * @return 更新できたら true。KSD が接続していない、または timeout までに届かなければ false
     */
    public boolean refreshTelemetry(Duration timeout) {
        if (sessions.stream().noneMatch(WebSocketSession::isOpen)) {
            return false;
        }
        CompletableFuture<Void> waiter = new CompletableFuture<>();
        telemetryWaiters.add(waiter);
        try {
            requestObjectList();
            waiter.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            telemetryWaiters.remove(waiter);
        }
    }

    @Override
    protected void handleTextMessage(@NonNull WebSocketSession session, @NonNull TextMessage message) {
        try {
            String payload = message.getPayload();
            log.debug("Raw payload ({} chars)", payload.length());
            JsonNode root = parse(payload);

            String messageType = root.path("messageType").asText("");
            switch (messageType) {
                case "Telemetry"            -> handleTelemetry(objectMapper.treeToValue(root, TelemetryMessage.class));
                case "ObjectList"           -> handleObjectInfo(objectMapper.treeToValue(root, ObjectInfoMessage.class));
                case "FlightRecordChunk"    -> flightRecordService.onFlightRecordChunk(root);
                case "FlightRecordComplete" -> flightRecordService.onFlightRecordComplete(root);
                case "FlightState", "FlightEvents" -> flightRecordService.onQueryResponse(root);
                case "CommandResult", "TimeSkipResult", "WaitResult", "Orbit", "LaunchParameters", "Maneuvers", "PartsCatalog", "Designs", "LaunchSites" -> controlService.onResponse(root);
                case "FlightSample"         -> controlService.onFlightSample(root);
                case "Error"                -> {
                    flightRecordService.onError(root);
                    controlService.onError(root);
                }
                default                     -> log.warn("Unknown messageType '{}' from {}", messageType, session.getId());
            }
        } catch (Exception e) {
            String payload = message.getPayload();
            log.error("Failed to process message from {}: {}", session.getId(), e.getMessage());
            log.error("Failing payload: {}", payload.length() > 2000 ? payload.substring(0, 2000) + "..." : payload);
        }
    }

    /**
     * C++ の非数値リテラル（-nan(ind) など）を null に置き換えてから読む。
     * ただし飛行記録の分割メッセージは置き換えない。中身が CSV / JSON の大きな文字列で、置き換えが文字列の中身にも当たりうるため
     * （KSD は CSV の非数値を空欄で書くので、置き換えは要らない）
     */
    private JsonNode parse(String payload) throws java.io.IOException {
        String head = payload.substring(0, Math.min(100, payload.length()));
        if (head.contains("\"FlightRecordChunk\"")) {
            return objectMapper.readTree(payload);
        }
        return objectMapper.readTree(NON_NUMERIC_PATTERN.matcher(payload).replaceAll("null"));
    }

    private void handleTelemetry(TelemetryMessage msg) {
        store.setCurrentTime(msg.currentTime());
        store.setSelectedId(msg.selectedId());
        for (SpaceObjectInput o : msg.spaceObjects()) {
            store.putTelemetry(o.id(), o.cart(), o.kep(), o.orbitRev(), o.orbitLegs());
        }
        log.debug("Updated {} objects at t={}", msg.spaceObjects().size(), msg.currentTime());
        for (CompletableFuture<Void> waiter : telemetryWaiters) {
            waiter.complete(null);
        }
    }

    private void handleObjectInfo(ObjectInfoMessage msg) {
        // ObjectList が正本。載っていないオブジェクトは消えたものとして削除してから反映する
        store.retainOnly(msg.spaceObjects().stream().map(info -> info.id()).collect(java.util.stream.Collectors.toSet()));
        for (var info : msg.spaceObjects()) {
            store.putInfo(info);
        }
        log.info("Stored info for {} objects", msg.spaceObjects().size());
    }

    @Override
    public void afterConnectionClosed(@NonNull WebSocketSession session, @NonNull CloseStatus status) {
        sessions.remove(session);
        if (sessions.stream().noneMatch(WebSocketSession::isOpen)) {
            flightRecordService.onDisconnected();
            controlService.onDisconnected();
        }
        log.info("KSD disconnected: {} ({})", session.getId(), status);
    }

    @Override
    public void handleTransportError(@NonNull WebSocketSession session, @NonNull Throwable exception) {
        log.error("Transport error [{}]: {}", session.getId(), exception.getMessage());
    }
}
