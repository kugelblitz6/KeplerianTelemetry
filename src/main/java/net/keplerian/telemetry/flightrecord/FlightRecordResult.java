package net.keplerian.telemetry.flightrecord;

import java.util.List;

/**
 * 飛行記録をファイルに書き出した結果
 *
 * @param directory        書き出したフォルダ（絶対パス）
 * @param files            書き出したファイル名（samples.csv / events.csv / parts.json）
 * @param samples          samples.csv の行数（列名の行を除く）
 * @param events           events.csv の行数（列名の行を除く）
 * @param objectIds        記録に含まれる機体の ID
 * @param firstGameTime    最初の行のゲーム内時刻（秒）
 * @param lastGameTime     最後の行のゲーム内時刻（秒）
 * @param durationRealTime 記録の長さ（実時間の秒）
 */
public record FlightRecordResult(
        String directory,
        List<String> files,
        int samples,
        int events,
        List<Long> objectIds,
        double firstGameTime,
        double lastGameTime,
        double durationRealTime) {
}
