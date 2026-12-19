package net.keplerian.telemetry.flightrecord;

import org.springframework.http.HttpStatus;

/**
 * 飛行記録の問い合わせに失敗したとき。REST ではこの status で返す
 */
public class FlightRecordException extends RuntimeException {

    private final HttpStatus status;

    public FlightRecordException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
