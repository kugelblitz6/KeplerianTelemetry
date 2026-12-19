package net.keplerian.telemetry.flightrecord;

import org.springframework.http.HttpStatus;

/**
 * KSD への問い合わせ・指令に失敗したとき（未接続、応答なし、KSD が Error を返したなど）。REST ではこの status で返す
 */
public class KsdRequestException extends RuntimeException {

    private final HttpStatus status;

    public KsdRequestException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
