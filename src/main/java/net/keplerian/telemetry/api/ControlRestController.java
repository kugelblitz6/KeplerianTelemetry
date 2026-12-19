package net.keplerian.telemetry.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.keplerian.telemetry.control.ControlService;
import net.keplerian.telemetry.flightrecord.KsdRequestException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 外部から KSD を操作する REST API（KSD 側の Docs/ExternalControl.md 段階3）。MCP（/mcp）と同じ指令を REST でも使えるようにする
 */
@RestController
@RequestMapping("/api/control")
public class ControlRestController {

    private final ControlService service;

    public ControlRestController(ControlService service) {
        this.service = service;
    }

    /** body: {"ratio": 100}。受け付けられなければ（早送り中など）409 */
    @PostMapping("/time-ratio")
    public ResponseEntity<ObjectNode> setTimeRatio(@RequestBody JsonNode body) {
        if (!body.path("ratio").isNumber()) {
            throw new KsdRequestException(HttpStatus.BAD_REQUEST, "ratio is required");
        }
        return commandResult(service.setTimeRatio(body.path("ratio").asDouble()));
    }

    /** body: {"target": "Apoapsis", "seconds": 600, "timeout": 600}。早送りが終わるまで待って TimeSkipResult を返す */
    @PostMapping("/time-skip")
    public ObjectNode timeSkip(@RequestBody JsonNode body) {
        return service.timeSkip(body.path("target").asText(""), optionalDouble(body, "seconds"), optionalDouble(body, "timeout"));
    }

    /** body: {"seconds": 60, "events": ["OrbitInsertion"], "timeout": 600}。どちらかを満たすまで待って WaitResult を返す */
    @PostMapping("/wait")
    public ObjectNode waitFor(@RequestBody JsonNode body) {
        List<String> events = new ArrayList<>();
        body.path("events").forEach(event -> events.add(event.asText()));
        return service.waitFor(optionalDouble(body, "seconds"), events, optionalDouble(body, "timeout"));
    }

    /** body: {"objectId": 100008, "control": true}。操作できる機体なら操作パネルも開く（control: false で開かない）。見つからなければ 409 */
    @PostMapping("/select")
    public ResponseEntity<ObjectNode> selectObject(@RequestBody JsonNode body) {
        if (!body.path("objectId").canConvertToLong()) {
            throw new KsdRequestException(HttpStatus.BAD_REQUEST, "objectId is required");
        }
        return commandResult(service.selectObject(body.path("objectId").asLong(), body.path("control").isBoolean() ? body.path("control").asBoolean() : null));
    }

    /** 軌道要素と近点・遠点など。objectId を省けば選択中の機体 */
    /** body: {"parameters": {"targetApAlt": 300000, ...}, "control": true}。射点にいなければ 409 */
    @PostMapping("/auto-launch")
    public ResponseEntity<ObjectNode> startAutoLaunch(@RequestBody(required = false) JsonNode body) {
        JsonNode safe = body != null ? body : com.fasterxml.jackson.databind.node.NullNode.getInstance();
        return commandResult(service.startAutoLaunch(safe.path("parameters"), safe.path("control").isBoolean() ? safe.path("control").asBoolean() : null));
    }

    @GetMapping("/launch-parameters")
    public ObjectNode getLaunchParameters() {
        return service.getLaunchParameters();
    }

    /** 分離するものが無ければ 409 */
    @PostMapping("/stage")
    public ResponseEntity<ObjectNode> stage() {
        return commandResult(service.stage());
    }

    /** body: {"mode": "Prograde", "horizontal": true} */
    @PostMapping("/sas")
    public ResponseEntity<ObjectNode> setSas(@RequestBody JsonNode body) {
        return commandResult(service.setSas(body.path("mode").asText(""), body.path("horizontal").isBoolean() ? body.path("horizontal").asBoolean() : null));
    }

    /** body: {"enable": false} */
    @PostMapping("/auto-pilot")
    public ResponseEntity<ObjectNode> setAutoPilot(@RequestBody JsonNode body) {
        return commandResult(service.setAutoPilot(body.path("enable").asBoolean()));
    }

    /** body: {"timeFromNow": 1800, "prograde": 100, "normal": 0, "zenith": 0}（executeTime でも可）。すでにマニューバがあるなど断られたら 409 */
    @PostMapping("/maneuvers")
    public ResponseEntity<ObjectNode> addManeuver(@RequestBody JsonNode body) {
        return commandResult(service.addManeuver(optionalDouble(body, "executeTime"), optionalDouble(body, "timeFromNow"), body.path("prograde").asDouble(0.0), body.path("normal").asDouble(0.0), body.path("zenith").asDouble(0.0)));
    }

    @GetMapping("/maneuvers")
    public ObjectNode getManeuvers() {
        return service.getManeuvers();
    }

    /** body: {"enable": true}。マニューバが無い、打ち上げ中なら 409 */
    @PostMapping("/maneuvers/execute")
    public ResponseEntity<ObjectNode> executeManeuver(@RequestBody JsonNode body) {
        return commandResult(service.executeManeuver(body.path("enable").asBoolean()));
    }

    /** 使えるパーツの一覧。kind=rocket / payload で絞れる */
    @GetMapping("/parts")
    public ObjectNode getPartsCatalog(@RequestParam(required = false) String kind) {
        return service.getPartsCatalog(kind);
    }

    /** 保存済みの設計の一覧。kind=rocket / payload で絞れる */
    @GetMapping("/designs")
    public ObjectNode getDesigns(@RequestParam(required = false) String kind) {
        return service.getDesigns(kind);
    }

    /** body: {"name": "...", "kind": "rocket", "stages": [[{"part": "..."}, ...], ...]}。パーツや段の分け方の誤りなどで断られたら 409 */
    @PostMapping("/designs")
    public ResponseEntity<ObjectNode> saveDesign(@RequestBody JsonNode body) {
        return commandResult(service.saveDesign(body));
    }

    /** 射場の一覧 */
    @GetMapping("/launch-sites")
    public ObjectNode getLaunchSites() {
        return service.getLaunchSites();
    }

    /** body: {"rocket": "VAB_...", "payload": "VAB_...", "launchSite": 123, "parameters": {...}}。射点に先客がいるなどで断られたら 409 */
    @PostMapping("/launch")
    public ResponseEntity<ObjectNode> launch(@RequestBody JsonNode body) {
        return commandResult(service.launch(body));
    }

    /** マニューバが無い、噴射中なら 409 */
    @DeleteMapping("/maneuvers")
    public ResponseEntity<ObjectNode> deleteManeuver() {
        return commandResult(service.deleteManeuver());
    }

    /** body: {"value": 1.0, "duration": 30}。duration（ゲーム内の秒）を省けば、実時間で1秒新しい指令が来ないと0に戻る。自動操縦中は 409 */
    @PostMapping("/throttle")
    public ResponseEntity<ObjectNode> setThrottle(@RequestBody JsonNode body) {
        return commandResult(service.setManualInput("CommandSetThrottle", pick(body, "value"), optionalDouble(body, "duration")));
    }

    /** body: {"pitch": 0.5, "yaw": 0, "roll": 0, "duration": 2}（-1〜1。キーを押しているのと同じ） */
    @PostMapping("/rotation")
    public ResponseEntity<ObjectNode> setRotation(@RequestBody JsonNode body) {
        return commandResult(service.setManualInput("CommandSetRotation", pick(body, "pitch", "yaw", "roll"), optionalDouble(body, "duration")));
    }

    /** body: {"x": 1, "y": 0, "z": 0, "duration": 5}（-1〜1。RCS の並進） */
    @PostMapping("/translation")
    public ResponseEntity<ObjectNode> setTranslation(@RequestBody JsonNode body) {
        return commandResult(service.setManualInput("CommandSetTranslation", pick(body, "x", "y", "z"), optionalDouble(body, "duration")));
    }

    /** 外部からの入力をすべて0に戻す */
    @PostMapping("/release-inputs")
    public ResponseEntity<ObjectNode> releaseInputs() {
        return commandResult(service.releaseInputs());
    }

    @GetMapping("/orbit")
    public ObjectNode getOrbit(@RequestParam(required = false) Long objectId) {
        return service.getOrbit(objectId);
    }

    private static ResponseEntity<ObjectNode> commandResult(ObjectNode result) {
        return ResponseEntity.status(result.path("ok").asBoolean(false) ? HttpStatus.OK : HttpStatus.CONFLICT).body(result);
    }

    /** 数値の項目だけを写す（無い項目は送らず、KSD 側の既定にする） */
    public static ObjectNode pick(JsonNode body, String... fields) {
        ObjectNode values = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        for (String field : fields) {
            if (body.path(field).isNumber()) {
                values.put(field, body.path(field).asDouble());
            }
        }
        return values;
    }

    private static Double optionalDouble(JsonNode body, String field) {
        return body.path(field).isNumber() ? body.path(field).asDouble() : null;
    }

    @ExceptionHandler(KsdRequestException.class)
    public ResponseEntity<Map<String, String>> handle(KsdRequestException e) {
        return ResponseEntity.status(e.getStatus()).body(Map.of("error", e.getMessage()));
    }
}
