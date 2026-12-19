package net.keplerian.telemetry.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import net.keplerian.telemetry.control.ControlService;
import net.keplerian.telemetry.flightrecord.KsdRequestException;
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
    private final ControlService controlService;

    public McpController(ObjectMapper objectMapper, FlightRecordService flightRecordService, TelemetryStore store, KsdWebSocketHandler ksdWebSocketHandler, ControlService controlService) {
        this.objectMapper = objectMapper;
        this.flightRecordService = flightRecordService;
        this.store = store;
        this.ksdWebSocketHandler = ksdWebSocketHandler;
        this.controlService = controlService;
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
                Reads the flight state of Keplerian Space Discovery (KSD) and controls time, selection and the autopilot. KSD must be running and connected to this server.
                Time series are written to files on this machine: call save_flight_record, then read samples.csv / events.csv / parts.json in the returned directory.
                Column meanings and units are in the KSD repository's Docs/FlightRecorder.md (same names as the CSV columns).
                Use list_objects to map objectId to names.
                Only operations a player can do on screen are available. Commands act on the selected craft; use select_object to switch.
                To fly a launch: put a rocket on the pad in the game (the player does this for now), then start_auto_launch, and wait for OrbitInsertion.
                For manual control use set_throttle / set_rotation / set_translation with a duration (they return at once; the input stops after duration game seconds). They fail while the autopilot is on. For a closed control loop, write a program that uses the WebSocket at /ws/control instead.
                To fly a maneuver: add_maneuver, execute_maneuver true (points the craft and turns the autopilot on), time_skip Maneuver, then wait for ManeuverComplete. The autopilot turns off after the burn. Only one maneuver can exist at a time, as on screen.
                time_skip and wait return only when they finish (can take minutes of real time); their result includes the flight state at that moment.
                Units: m, m/s, s, deg. Game time is seconds (Unix time).""");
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
                    "{\"type\":\"object\",\"properties\":{\"seconds\":{\"type\":\"number\",\"description\":\"How many seconds back (real time). 0 or omitted = everything kept (up to 5 minutes).\"}}}"),
            new Tool("get_orbit",
                    "Returns the orbit of an object (default: the selected craft): parent body, semi-major axis, eccentricity, inclination, node, argument of periapsis, mean anomaly, periapsis/apoapsis altitude above the parent's surface, period, time to periapsis/apoapsis, whether it is in orbit (periapsis above the Karman line), and the next SOI change if the predicted path enters another body's SOI. Hyperbolic orbits have null apoapsis/period.",
                    "{\"type\":\"object\",\"properties\":{\"objectId\":{\"type\":\"integer\",\"description\":\"Object id from list_objects. Omit for the selected craft.\"}}}"),
            new Tool("select_object",
                    "Selects an object (craft or body), as clicking it on screen does. For a controllable craft it also starts craft control (opens the control panel, as the SPACE CRAFT CONTROL button does) unless control is false. Other commands act on the selected craft either way.",
                    "{\"type\":\"object\",\"properties\":{\"objectId\":{\"type\":\"integer\"},\"control\":{\"type\":\"boolean\",\"description\":\"Open the control panel for a controllable craft (default true).\"}},\"required\":[\"objectId\"]}"),
            new Tool("set_time_ratio",
                    "Sets the time acceleration ratio (1 = real time, 0 = pause). The game clamps it to the current limit (x1 near the ground or near other craft, x4 during powered flight in the atmosphere, etc.); the result has the applied ratio and the limit. Fails while a time_skip is running.",
                    "{\"type\":\"object\",\"properties\":{\"ratio\":{\"type\":\"number\"}},\"required\":[\"ratio\"]}"),
            new Tool("time_skip",
                    "Fast-forwards like the game's time skip buttons and returns when it ends. It stops a little before the target (60 s before periapsis/apoapsis/nodes, 6000 s before an SOI change, 60 s before a maneuver burn starts). reached=false with reason noTarget means there is no such point (e.g. no apoapsis on a hyperbola, no maneuver, no SOI change ahead).",
                    "{\"type\":\"object\",\"properties\":{\"target\":{\"type\":\"string\",\"enum\":[\"Periapsis\",\"Apoapsis\",\"AscendingNode\",\"DescendingNode\",\"SOI\",\"Maneuver\",\"Seconds\"]},\"seconds\":{\"type\":\"number\",\"description\":\"Game seconds to skip when target is Seconds.\"},\"timeout\":{\"type\":\"number\",\"description\":\"Real seconds to wait before giving up (default 600). The skip itself continues.\"}},\"required\":[\"target\"]}"),
            new Tool("wait",
                    "Waits without changing time acceleration until the given game seconds pass or one of the events happens to the selected craft (also ends on its explosion). Event names: flight recorder event types (Explosion, SoiChange, Landed, ManeuverComplete, ObjectEnter, ObjectLeave, PartsChanged) or flight log events (LiftOff, MaxQ, BoosterJettison, StageSeparation, FairingDeployment, EngineIgnition, EngineCutoff, OrbitInsertion).",
                    "{\"type\":\"object\",\"properties\":{\"seconds\":{\"type\":\"number\",\"description\":\"Game seconds to wait.\"},\"events\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},\"timeout\":{\"type\":\"number\",\"description\":\"Real seconds to wait before giving up (default 600).\"}}}"),
            new Tool("start_auto_launch",
                    "Starts the automatic launch of the selected craft on the launch pad, as the game's launch button does: countdown, then lift-off at full throttle under the autopilot. Parameters not given keep the values set on the launch preparation screen. Returns at once (the countdown runs in real time; countDown in the result, 0 means it has already lifted off). To follow it, wait for a later event such as [\"OrbitInsertion\"] (wait only sees events after it starts, so LiftOff is missed when countDown is 0). Fails if the selected craft is not on the pad.",
                    "{\"type\":\"object\",\"properties\":{\"parameters\":{\"type\":\"object\",\"properties\":{\"targetApAlt\":{\"type\":\"number\",\"description\":\"Target apoapsis altitude (m).\"},\"targetPeAlt\":{\"type\":\"number\",\"description\":\"Target periapsis altitude (m).\"},\"azimuth\":{\"type\":\"number\",\"description\":\"Azimuth of the plane the thrust is kept in (deg, 90 = east). The Earth's rotation adds an eastward velocity, so 0 from the equator gives about 86.5 deg inclination.\"},\"turnStartAlt\":{\"type\":\"number\",\"description\":\"Gravity turn start altitude (m).\"},\"turnEndAlt\":{\"type\":\"number\",\"description\":\"Gravity turn end altitude (m).\"},\"initialPitch\":{\"type\":\"number\",\"description\":\"Initial pitch-over from vertical at the turn start (deg).\"},\"apLimitAlt\":{\"type\":\"number\",\"description\":\"Maximum apoapsis altitude (m).\"},\"peLimitAlt\":{\"type\":\"number\",\"description\":\"Minimum periapsis altitude (m).\"},\"forceFirstStageSeparation\":{\"type\":\"boolean\",\"description\":\"Separate the first stage when the target apoapsis is reached.\"}}},\"control\":{\"type\":\"boolean\",\"description\":\"Open the control panel after lift-off (default true).\"}}}"),
            new Tool("get_launch_parameters",
                    "Returns the selected craft's launch parameters (same names as start_auto_launch), whether the autopilot is on, the launch phase (InitialBoost, GravityTurn, ApAdjustment, InertialNavigation, PeAdjustment, Orbital), whether it is on the pad or counting down, and the SAS mode.",
                    "{\"type\":\"object\",\"properties\":{}}"),
            new Tool("stage",
                    "Separates the next stage of the selected craft (boosters first), as the STAGE SEPARATION button does. Fails if there is nothing to separate.",
                    "{\"type\":\"object\",\"properties\":{}}"),
            new Tool("set_sas",
                    "Sets the SAS of the selected craft to the given state (sending the same mode twice keeps it on, unlike the toggle buttons). Off turns SAS off; Hold keeps the current attitude; the others point the craft.",
                    "{\"type\":\"object\",\"properties\":{\"mode\":{\"type\":\"string\",\"enum\":[\"Off\",\"Hold\",\"Prograde\",\"Retrograde\",\"Normal\",\"Antinormal\",\"RadialOut\",\"RadialIn\",\"Target\",\"Antitarget\",\"Maneuver\"]},\"horizontal\":{\"type\":\"boolean\",\"description\":\"Also turn the HORIZONTAL (roll level) hold on or off. Omit to leave it.\"}},\"required\":[\"mode\"]}"),
            new Tool("set_auto_pilot",
                    "Turns the autopilot of the selected craft on or off, as the AUTO PILOT button does. Turning it off during a launch stops the launch guidance.",
                    "{\"type\":\"object\",\"properties\":{\"enable\":{\"type\":\"boolean\"}},\"required\":[\"enable\"]}"),
            new Tool("add_maneuver",
                    "Creates a maneuver node for the selected craft, as the maneuver planner does. Only one maneuver can exist at a time (as on screen); delete the existing one first. Give the execution time (executeTime in game seconds, or timeFromNow) and the delta-v in the orbit frame (m/s): prograde (along velocity), normal (orbit normal), zenith (radial out). Returns the maneuver with the orbit after the burn and the estimated burn duration (the burn is centred on the node). Fails if the time is in the past, the orbit is not closed, or a maneuver already exists. To execute it, call execute_maneuver.",
                    "{\"type\":\"object\",\"properties\":{\"executeTime\":{\"type\":\"number\",\"description\":\"Game time of the node (Unix seconds).\"},\"timeFromNow\":{\"type\":\"number\",\"description\":\"Game seconds from now to the node.\"},\"prograde\":{\"type\":\"number\"},\"normal\":{\"type\":\"number\"},\"zenith\":{\"type\":\"number\"}}}"),
            new Tool("list_maneuvers",
                    "Lists the selected craft's maneuvers (zero or one for now): index, execute time, time to the node and to the burn start, delta-v components, burn duration, whether the burn has started, and the orbit after the burn (periapsis/apoapsis altitude, period, etc.). Also returns whether the autopilot is on.",
                    "{\"type\":\"object\",\"properties\":{}}"),
            new Tool("execute_maneuver",
                    "Turns automatic execution of the selected craft's maneuver on or off, as the maneuver planner's execute button does: on sets SAS to Maneuver and turns the autopilot on (the burn starts by itself at the right time, centred on the node); off releases SAS and turns the autopilot off. When the burn ends the maneuver is removed and the autopilot turns off (event ManeuverComplete). Fails if there is no maneuver or a launch is in progress.",
                    "{\"type\":\"object\",\"properties\":{\"enable\":{\"type\":\"boolean\"}},\"required\":[\"enable\"]}"),
            new Tool("set_throttle",
                    "Sets the main engine throttle of the selected craft (0 to 1) for duration game seconds, then back to 0. Returns at once. Fails while the autopilot is on.",
                    "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"number\",\"minimum\":0,\"maximum\":1},\"duration\":{\"type\":\"number\",\"description\":\"Game seconds.\"}},\"required\":[\"value\",\"duration\"]}"),
            new Tool("set_rotation",
                    "Rotates the selected craft as holding the rotation keys does, for duration game seconds (-1 to 1 per axis; 1 is the key fully pressed). The input adds to the angular rate every frame while it lasts, and pauses SAS meanwhile; it has no effect during time acceleration. Returns at once. Fails while the autopilot is on.",
                    "{\"type\":\"object\",\"properties\":{\"pitch\":{\"type\":\"number\",\"minimum\":-1,\"maximum\":1},\"yaw\":{\"type\":\"number\",\"minimum\":-1,\"maximum\":1},\"roll\":{\"type\":\"number\",\"minimum\":-1,\"maximum\":1},\"duration\":{\"type\":\"number\",\"description\":\"Game seconds.\"}},\"required\":[\"duration\"]}"),
            new Tool("set_translation",
                    "Fires the RCS of the selected craft to translate it, for duration game seconds (-1 to 1 per axis; x along the craft's long axis, y and z sideways). Returns at once. Fails while the autopilot is on.",
                    "{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"number\",\"minimum\":-1,\"maximum\":1},\"y\":{\"type\":\"number\",\"minimum\":-1,\"maximum\":1},\"z\":{\"type\":\"number\",\"minimum\":-1,\"maximum\":1},\"duration\":{\"type\":\"number\",\"description\":\"Game seconds.\"}},\"required\":[\"duration\"]}"),
            new Tool("release_inputs",
                    "Stops all manual inputs (throttle 0, no rotation, no translation) given by set_throttle / set_rotation / set_translation.",
                    "{\"type\":\"object\",\"properties\":{}}"),
            new Tool("list_parts",
                    "Lists the parts available now (those the VAB / payload factory screens show at the current tech and science level). For each: rowName (use it in save_design), display name, type, kind (rocket = VAB, payload = payload factory), radialOnly (can only be attached to a side), length and diameter (m), dryMass and propellant (kg), thrust (N, vacuum and sea level) and isp (s) for engines, cost, and bottom/top: the extent along the long axis from the part's origin (m), which save_design uses to stack parts end to end.",
                    "{\"type\":\"object\",\"properties\":{\"kind\":{\"type\":\"string\",\"enum\":[\"rocket\",\"payload\"]}}}"),
            new Tool("list_designs",
                    "Lists the saved vehicle designs of the current game (the same list as the VAB and launch preparation screens): id, name, description, kind (rocket / payload), launchCount, totalCost and totalMass (kg).",
                    "{\"type\":\"object\",\"properties\":{\"kind\":{\"type\":\"string\",\"enum\":[\"rocket\",\"payload\"]}}}"),
            new Tool("save_design",
                    "Saves a vehicle design as a VAB design (the player can open it in the VAB; designs are identified by id, so names may repeat, and they cannot be overwritten or deleted from outside). kind rocket (VAB parts) or payload (payload factory parts, one stage). stages: an array of stages, first burning stage first; each stage lists its parts bottom to top, and parts are stacked end to end along the long axis. Every stage of a rocket except the last must end with a decoupler (type Decoupler) at its top, because stages are divided by decouplers as in the VAB. A part object: part (rowName from list_parts), optional invert (upside down), roll (deg about the long axis). Side attachment (boosters, solar panels, legs): give parent (0-based index of an earlier part in the same stage), count (copies spaced evenly around), angle (deg of the first copy), align (bottom or top: matches the parent's bottom or top end) and offset (m, up is positive); side parts are not counted in the stack. A part with location ([x, y, z] m; x up along the axis, origin at the bottom of the first part) and optional rotation ({pitch, yaw, roll}) is placed there as is. Returns the id, mass, cost, height, each part's position, and warnings for coordinate-placed parts that overlap or float.",
                    "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"},\"description\":{\"type\":\"string\"},\"kind\":{\"type\":\"string\",\"enum\":[\"rocket\",\"payload\"]},\"stages\":{\"type\":\"array\",\"items\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{\"part\":{\"type\":\"string\"},\"invert\":{\"type\":\"boolean\"},\"roll\":{\"type\":\"number\"},\"parent\":{\"type\":\"integer\"},\"count\":{\"type\":\"integer\"},\"angle\":{\"type\":\"number\"},\"align\":{\"type\":\"string\",\"enum\":[\"bottom\",\"top\"]},\"offset\":{\"type\":\"number\"},\"location\":{\"type\":\"array\",\"items\":{\"type\":\"number\"}},\"rotation\":{\"type\":\"object\"}},\"required\":[\"part\"]}}}},\"required\":[\"name\",\"kind\",\"stages\"]}"),
            new Tool("list_launch_sites",
                    "Lists the launch sites available now (those the map shows at the current science and operation level): objectId (use it in launch), name, body, latitude and longitude (deg), and occupied (a vehicle is already on the pad).",
                    "{\"type\":\"object\",\"properties\":{}}"),
            new Tool("launch",
                    "Puts a saved design on the pad of a launch site, as the Go to Launch Site button of the launch preparation screen does: rocket (design id from list_designs, kind rocket), optional payload (design id, kind payload; only for rockets with a payload attach point), launchSite (objectId from list_launch_sites), optional name and payloadName (default: the design names), launchType (Simple (default), Advanced or Manual; Manual leaves the autopilot off) and parameters (the same launch parameters as start_auto_launch; the values saved with the design are used for the rest, and the result is saved back to the design). The cost of the rocket (and payload) is paid from the company's cash. Fails if the pad is occupied. The new vehicle is selected; start the launch with start_auto_launch. Returns objectId, cost, cashPoint and the launch parameters.",
                    "{\"type\":\"object\",\"properties\":{\"rocket\":{\"type\":\"string\"},\"payload\":{\"type\":\"string\"},\"launchSite\":{\"type\":\"integer\"},\"name\":{\"type\":\"string\"},\"payloadName\":{\"type\":\"string\"},\"launchType\":{\"type\":\"string\",\"enum\":[\"Simple\",\"Advanced\",\"Manual\"]},\"parameters\":{\"type\":\"object\"}},\"required\":[\"rocket\",\"launchSite\"]}"),
            new Tool("delete_maneuver",
                    "Deletes the maneuver of the selected craft. Fails if there is none or it is burning.",
                    "{\"type\":\"object\",\"properties\":{}}"));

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
                case "get_orbit" -> controlService.getOrbit(arguments.path("objectId").canConvertToLong() ? arguments.path("objectId").asLong() : null);
                case "select_object" -> commandResult(controlService.selectObject(arguments.path("objectId").asLong(), arguments.path("control").isBoolean() ? arguments.path("control").asBoolean() : null));
                case "set_time_ratio" -> commandResult(controlService.setTimeRatio(arguments.path("ratio").asDouble()));
                case "time_skip" -> controlService.timeSkip(arguments.path("target").asText(""), optionalDouble(arguments, "seconds"), optionalDouble(arguments, "timeout"));
                case "start_auto_launch" -> commandResult(controlService.startAutoLaunch(arguments.path("parameters"), arguments.path("control").isBoolean() ? arguments.path("control").asBoolean() : null));
                case "get_launch_parameters" -> controlService.getLaunchParameters();
                case "stage" -> commandResult(controlService.stage());
                case "set_sas" -> commandResult(controlService.setSas(arguments.path("mode").asText(""), arguments.path("horizontal").isBoolean() ? arguments.path("horizontal").asBoolean() : null));
                case "set_auto_pilot" -> commandResult(controlService.setAutoPilot(arguments.path("enable").asBoolean()));
                case "add_maneuver" -> commandResult(controlService.addManeuver(optionalDouble(arguments, "executeTime"), optionalDouble(arguments, "timeFromNow"), arguments.path("prograde").asDouble(0.0), arguments.path("normal").asDouble(0.0), arguments.path("zenith").asDouble(0.0)));
                case "list_maneuvers" -> controlService.getManeuvers();
                case "execute_maneuver" -> commandResult(controlService.executeManeuver(arguments.path("enable").asBoolean()));
                case "set_throttle" -> commandResult(controlService.setManualInput("CommandSetThrottle", net.keplerian.telemetry.api.ControlRestController.pick(arguments, "value"), requiredDuration(arguments)));
                case "set_rotation" -> commandResult(controlService.setManualInput("CommandSetRotation", net.keplerian.telemetry.api.ControlRestController.pick(arguments, "pitch", "yaw", "roll"), requiredDuration(arguments)));
                case "set_translation" -> commandResult(controlService.setManualInput("CommandSetTranslation", net.keplerian.telemetry.api.ControlRestController.pick(arguments, "x", "y", "z"), requiredDuration(arguments)));
                case "release_inputs" -> commandResult(controlService.releaseInputs());
                case "delete_maneuver" -> commandResult(controlService.deleteManeuver());
                case "list_parts" -> controlService.getPartsCatalog(optionalString(arguments, "kind"));
                case "list_designs" -> controlService.getDesigns(optionalString(arguments, "kind"));
                case "save_design" -> commandResult(controlService.saveDesign(arguments));
                case "list_launch_sites" -> controlService.getLaunchSites();
                case "launch" -> commandResult(controlService.launch(arguments));
                case "wait" -> controlService.waitFor(optionalDouble(arguments, "seconds"), stringList(arguments.path("events")), optionalDouble(arguments, "timeout"));
                default -> throw new IllegalArgumentException("Unknown tool: " + name);
            };
        } catch (KsdRequestException e) {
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

    /** 指令が受け付けられなかった（ok=false）ときはツールの失敗にする */
    private static ObjectNode commandResult(ObjectNode result) {
        if (!result.path("ok").asBoolean(false)) {
            throw new KsdRequestException(org.springframework.http.HttpStatus.CONFLICT, "KSD: " + result.path("reason").asText("rejected"));
        }
        return result;
    }

    /** AI からの手動操縦は長さを必須にする（返事に数秒かかるので、長さが無いと1秒で0に戻ってしまう） */
    private static Double requiredDuration(JsonNode arguments) {
        if (!arguments.path("duration").isNumber() || arguments.path("duration").asDouble() <= 0.0) {
            throw new KsdRequestException(org.springframework.http.HttpStatus.BAD_REQUEST, "duration (game seconds, > 0) is required");
        }
        return arguments.path("duration").asDouble();
    }

    private static String optionalString(JsonNode arguments, String field) {
        return arguments.path(field).isTextual() ? arguments.path(field).asText() : null;
    }

    private static Double optionalDouble(JsonNode arguments, String field) {
        return arguments.path(field).isNumber() ? arguments.path(field).asDouble() : null;
    }

    private static List<String> stringList(JsonNode array) {
        List<String> values = new java.util.ArrayList<>();
        array.forEach(value -> values.add(value.asText()));
        return values;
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
