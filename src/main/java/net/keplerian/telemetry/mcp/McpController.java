package net.keplerian.telemetry.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import net.keplerian.telemetry.flightrecord.FlightRecordException;
import net.keplerian.telemetry.flightrecord.FlightRecordService;
import net.keplerian.telemetry.model.SpaceObject;
import net.keplerian.telemetry.store.TelemetryStore;
import net.keplerian.telemetry.websocket.KsdWebSocketHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * MCP サーバ（Streamable HTTP。応答は SSE を使わず JSON で返す）。
 * <p>
 * Claude Code などの MCP クライアントから KSD の飛行記録を読むための窓口。ツールは REST API と同じ問い合わせを呼ぶ。
 * 時系列はファイルに書き出してパスを返し、今の状態とイベントは応答で直接返す（KSD 側の Docs/FlightRecorder.md 段階2）。
 */
@RestController
@RequestMapping("/mcp")
public class McpController {

    private static final Logger log = LoggerFactory.getLogger(McpController.class);

    private static final String DEFAULT_PROTOCOL_VERSION = "2025-06-18";
    private static final Set<String> SUPPORTED_PROTOCOL_VERSIONS = Set.of("2025-06-18", "2025-03-26", "2024-11-05");

    private final ObjectMapper objectMapper;
    private final FlightRecordService flightRecordService;
    private static final Duration REFRESH_TIMEOUT = Duration.ofSeconds(2);

    private final TelemetryStore store;
    private final KsdWebSocketHandler ksdWebSocketHandler;

    public McpController(ObjectMapper objectMapper, FlightRecordService flightRecordService, TelemetryStore store, KsdWebSocketHandler ksdWebSocketHandler) {
        this.objectMapper = objectMapper;
        this.flightRecordService = flightRecordService;
        this.store = store;
        this.ksdWebSocketHandler = ksdWebSocketHandler;
    }

    /** サーバからの通知（SSE）は使わない */
    @GetMapping
    public ResponseEntity<JsonNode> get() {
        return withEmptyObject(HttpStatus.METHOD_NOT_ALLOWED);
    }

    /**
     * 本文の無い応答の代わりに、空のオブジェクト {} を返す。
     * 本文の無い応答は、環境によって途中で接続が閉じなくなった（Windows の通信監視ソフトが /mcp への応答を中継しているらしい）。
     * 202 の本文はクライアントが読まないので、付けても害は無い
     */
    private ResponseEntity<JsonNode> withEmptyObject(HttpStatus status) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(objectMapper.createObjectNode());
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> post(@RequestBody JsonNode body, HttpServletRequest request) {
        // ブラウザ上のページから localhost の MCP を叩かせる攻撃（DNS リバインディング）を防ぐ。MCP クライアントは Origin を付けない
        if (!isAllowedOrigin(request.getHeader("Origin"))) {
            return withEmptyObject(HttpStatus.FORBIDDEN);
        }
        if (body.isArray()) {
            ArrayNode responses = objectMapper.createArrayNode();
            for (JsonNode message : body) {
                JsonNode response = handle(message);
                if (response != null) {
                    responses.add(response);
                }
            }
            return responses.isEmpty() ? withEmptyObject(HttpStatus.ACCEPTED) : ResponseEntity.ok(responses);
        }
        JsonNode response = handle(body);
        return response == null ? withEmptyObject(HttpStatus.ACCEPTED) : ResponseEntity.ok(response);
    }

    private static boolean isAllowedOrigin(String origin) {
        if (origin == null || origin.isEmpty()) {
            return true;
        }
        try {
            String host = URI.create(origin).getHost();
            return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host) || "::1".equals(host);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** JSON-RPC のメッセージ1つ。通知（id なし）と応答には null を返す */
    private JsonNode handle(JsonNode message) {
        String method = message.path("method").asText("");
        JsonNode id = message.get("id");
        if (id == null || id.isNull()) {
            return null;
        }
        try {
            JsonNode result = switch (method) {
                case "initialize" -> initialize(message.path("params"));
                case "ping" -> objectMapper.createObjectNode();
                case "tools/list" -> listTools();
                case "tools/call" -> callTool(message.path("params"));
                default -> null;
            };
            if (result == null) {
                return error(id, -32601, "Method not found: " + method);
            }
            ObjectNode response = objectMapper.createObjectNode();
            response.put("jsonrpc", "2.0");
            response.set("id", id);
            response.set("result", result);
            return response;
        } catch (IllegalArgumentException e) {
            return error(id, -32602, e.getMessage());
        } catch (Exception e) {
            log.error("MCP {} failed", method, e);
            return error(id, -32603, e.getMessage());
        }
    }

    private ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id);
        ObjectNode error = response.putObject("error");
        error.put("code", code);
        error.put("message", message);
        return response;
    }

    private ObjectNode initialize(JsonNode params) {
        String requested = params.path("protocolVersion").asText("");
        ObjectNode result = objectMapper.createObjectNode();
        result.put("protocolVersion", SUPPORTED_PROTOCOL_VERSIONS.contains(requested) ? requested : DEFAULT_PROTOCOL_VERSION);
        result.putObject("capabilities").putObject("tools");
        ObjectNode serverInfo = result.putObject("serverInfo");
        serverInfo.put("name", "keplerian-telemetry");
        serverInfo.put("version", "1.0.0");
        result.put("instructions", """
                Reads the flight state of Keplerian Space Discovery (KSD). KSD must be running and connected to this server.
                Time series are written to files on this machine: call save_flight_record, then read samples.csv / events.csv / parts.json in the returned directory.
                Column meanings and units are in the KSD repository's Docs/FlightRecorder.md (same names as the CSV columns).
                Use list_objects to map objectId to names.""");
        return result;
    }

    private record Tool(String name, String description, String inputSchema) {
    }

    private static final List<Tool> TOOLS = List.of(
            new Tool("list_objects",
                    "Lists the objects (planets, moons, spacecraft) KSD currently has: id, name, type, parentId. Also returns the selected object id and the game time, fetched from KSD at the time of the call (live=false means KSD did not answer and the values are the last ones received).",
                    "{\"type\":\"object\",\"properties\":{}}"),
            new Tool("get_flight_state",
                    "Returns the latest flight recorder sample of each recorded craft (the selected craft and nearby craft within 10 km) as columns (fields) and rows, plus the current parts layout of each. Field names are the samples.csv columns.",
                    "{\"type\":\"object\",\"properties\":{}}"),
            new Tool("get_flight_events",
                    "Returns flight events (lift-off, staging, explosion, selection change, etc.) of the last N seconds. At most 500; if more, the newest 500 with truncated=true.",
                    "{\"type\":\"object\",\"properties\":{\"seconds\":{\"type\":\"number\",\"description\":\"How many seconds back (real time). 0 or omitted = everything kept (up to 5 minutes).\"}}}"),
            new Tool("save_flight_record",
                    "Fetches the flight record (per-frame time series) of the last N seconds from KSD and writes samples.csv, events.csv and parts.json to a new folder on this machine. Returns the folder path and a summary. Read the files to analyse the flight.",
                    "{\"type\":\"object\",\"properties\":{\"seconds\":{\"type\":\"number\",\"description\":\"How many seconds back (real time). 0 or omitted = everything kept (up to 5 minutes).\"}}}"));

    private ObjectNode listTools() throws Exception {
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode tools = result.putArray("tools");
        for (Tool tool : TOOLS) {
            ObjectNode node = tools.addObject();
            node.put("name", tool.name());
            node.put("description", tool.description());
            node.set("inputSchema", objectMapper.readTree(tool.inputSchema()));
        }
        return result;
    }

    private ObjectNode callTool(JsonNode params) throws Exception {
        String name = params.path("name").asText("");
        JsonNode arguments = params.path("arguments");
        double seconds = arguments.path("seconds").asDouble(0.0);
        Object content;
        try {
            content = switch (name) {
                case "list_objects" -> listObjects();
                case "get_flight_state" -> flightRecordService.getFlightState();
                case "get_flight_events" -> flightRecordService.getFlightEvents(seconds);
                case "save_flight_record" -> flightRecordService.saveFlightRecord(seconds);
                default -> throw new IllegalArgumentException("Unknown tool: " + name);
            };
        } catch (FlightRecordException e) {
            // ツールの失敗は JSON-RPC のエラーではなく isError の結果で返す（モデルが理由を読めるように）
            return toolResult(e.getMessage(), true);
        }
        return toolResult(objectMapper.writeValueAsString(content), false);
    }

    private ObjectNode listObjects() {
        // 最新の Telemetry が届くまで待つ。currentTime と selectedId は Telemetry でしか更新されないため
        final boolean live = ksdWebSocketHandler.refreshTelemetry(REFRESH_TIMEOUT);
        ObjectNode result = objectMapper.createObjectNode();
        // false なら KSD が未接続か応答がなく、最後に受け取った時点の値
        result.put("live", live);
        if (store.getCurrentTime() != null) {
            result.put("currentTime", store.getCurrentTime());
        } else {
            result.putNull("currentTime");
        }
        if (store.getSelectedId() != null) {
            result.put("selectedId", store.getSelectedId());
        } else {
            result.putNull("selectedId");
        }
        ArrayNode objects = result.putArray("objects");
        for (SpaceObject object : store.getAll()) {
            ObjectNode node = objects.addObject();
            node.put("id", object.id());
            node.put("name", object.name());
            node.put("type", object.type());
            if (object.parentId() != null) {
                node.put("parentId", object.parentId());
            } else {
                node.putNull("parentId");
            }
        }
        return result;
    }

    private ObjectNode toolResult(String text, boolean isError) {
        ObjectNode result = objectMapper.createObjectNode();
        ObjectNode item = result.putArray("content").addObject();
        item.put("type", "text");
        item.put("text", text);
        result.put("isError", isError);
        return result;
    }
}
