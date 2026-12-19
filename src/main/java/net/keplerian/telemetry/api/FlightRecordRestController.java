package net.keplerian.telemetry.api;

import com.fasterxml.jackson.databind.node.ObjectNode;
import net.keplerian.telemetry.flightrecord.FlightRecordException;
import net.keplerian.telemetry.flightrecord.FlightRecordResult;
import net.keplerian.telemetry.flightrecord.FlightRecordService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 飛行記録の REST API。MCP（/mcp）と同じ問い合わせを REST でも使えるようにする
 */
@RestController
@RequestMapping("/api")
public class FlightRecordRestController {

    private final FlightRecordService service;

    public FlightRecordRestController(FlightRecordService service) {
        this.service = service;
    }

    /**
     * 直近 seconds 秒の飛行記録を KSD から取り寄せ、サーバの PC にファイルで書き出す
     *
     * @param seconds 直近何秒ぶんか。0 なら KSD が保持している全部（既定は5分）
     */
    @PostMapping("/flight-record")
    public FlightRecordResult saveFlightRecord(@RequestParam(defaultValue = "0") double seconds) {
        return service.saveFlightRecord(seconds);
    }

    /** 今の状態（記録中の各機の最新1行）と今のパーツ構成 */
    @GetMapping("/flight-state")
    public ObjectNode getFlightState() {
        return service.getFlightState();
    }

    /**
     * 直近 seconds 秒のイベント（最大500件。超えたら新しい方から500件で truncated が true）
     *
     * @param seconds 直近何秒ぶんか。0 なら KSD が保持している全部
     */
    @GetMapping("/flight-events")
    public ObjectNode getFlightEvents(@RequestParam(defaultValue = "0") double seconds) {
        return service.getFlightEvents(seconds);
    }

    @ExceptionHandler(FlightRecordException.class)
    public ResponseEntity<Map<String, String>> handle(FlightRecordException e) {
        return ResponseEntity.status(e.getStatus()).body(Map.of("error", e.getMessage()));
    }
}
