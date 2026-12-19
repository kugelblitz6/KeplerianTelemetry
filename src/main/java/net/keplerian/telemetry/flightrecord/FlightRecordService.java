package net.keplerian.telemetry.flightrecord;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.keplerian.telemetry.websocket.KsdWebSocketHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * KSD の飛行記録の問い合わせ（KSD 側の Docs/FlightRecorder.md 段階2）。
 *
 * <ul>
 *   <li>時系列（samples.csv など）は KSD から分割して送られてくるので、つなげてファイルに書く</li>
 *   <li>今の状態とイベント一覧は、KSD の応答をそのまま返す</li>
 * </ul>
 * 要求には requestId を付け、応答の requestId で待っている呼び出し元へ渡す。
 */
@Component
public class FlightRecordService {

    private static final Logger log = LoggerFactory.getLogger(FlightRecordService.class);

    /** KSD が送ってくるファイル名。これ以外は書かない（フォルダの外へ書かせないため） */
    private static final Set<String> ALLOWED_FILES = Set.of("samples.csv", "events.csv", "parts.json");

    private static final DateTimeFormatter FOLDER_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** このサービスが作るフォルダの名前。古いものを消すときは、これに合うものだけを対象にする */
    private static final java.util.regex.Pattern FOLDER_NAME = java.util.regex.Pattern.compile("\\d{8}-\\d{6}(_\\d+)?");

    private final ObjectMapper objectMapper;
    private final KsdWebSocketHandler ksd;
    private final Path outputRoot;
    private final int maxRecords;
    private final long recordTimeoutSeconds;
    private final long queryTimeoutSeconds;

    private final Map<String, PendingRecord> pendingRecords = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<ObjectNode>> pendingQueries = new ConcurrentHashMap<>();

    /** 書き出し中の1件。WebSocket のメッセージは1セッションにつき順に届くので、同時に触られることはない */
    private static final class PendingRecord {
        final CompletableFuture<FlightRecordResult> future = new CompletableFuture<>();
        final Map<String, Writer> writers = new HashMap<>();
        final Map<String, Integer> nextSeq = new HashMap<>();
        final List<String> completedFiles = new ArrayList<>();
        Path directory;
    }

    public FlightRecordService(ObjectMapper objectMapper,
                               @Lazy KsdWebSocketHandler ksd,
                               @Value("${keplerian.flight-record.dir:flight-records}") String outputDir,
                               @Value("${keplerian.flight-record.max-records:20}") int maxRecords,
                               @Value("${keplerian.flight-record.record-timeout-seconds:120}") long recordTimeoutSeconds,
                               @Value("${keplerian.flight-record.query-timeout-seconds:10}") long queryTimeoutSeconds) {
        this.objectMapper = objectMapper;
        this.ksd = ksd;
        this.outputRoot = Path.of(outputDir).toAbsolutePath().normalize();
        this.maxRecords = maxRecords;
        this.recordTimeoutSeconds = recordTimeoutSeconds;
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    // ---- 呼び出し側（REST / MCP）

    /**
     * 直近 seconds 秒の記録を KSD から取り寄せ、ファイルに書き出す。書き終わるまで待つ
     *
     * @param seconds 直近何秒ぶんか。0 以下なら KSD が保持している全部
     */
    public FlightRecordResult saveFlightRecord(double seconds) {
        String requestId = UUID.randomUUID().toString();
        PendingRecord pending = new PendingRecord();
        pendingRecords.put(requestId, pending);
        try {
            ObjectNode request = objectMapper.createObjectNode();
            request.put("messageType", "QueryFlightRecord");
            request.put("requestId", requestId);
            request.put("seconds", seconds);
            send(request);
            return await(pending.future, recordTimeoutSeconds);
        } catch (FlightRecordException e) {
            discard(pending);
            throw e;
        } finally {
            pendingRecords.remove(requestId);
        }
    }

    /** 今の状態（記録中の各機の最新1行）と今のパーツ構成 */
    public ObjectNode getFlightState() {
        return query("QueryFlightState", null);
    }

    /**
     * 直近 seconds 秒のイベント
     *
     * @param seconds 直近何秒ぶんか。0 以下なら KSD が保持している全部
     */
    public ObjectNode getFlightEvents(double seconds) {
        return query("QueryFlightEvents", seconds);
    }

    private ObjectNode query(String messageType, Double seconds) {
        String requestId = UUID.randomUUID().toString();
        CompletableFuture<ObjectNode> future = new CompletableFuture<>();
        pendingQueries.put(requestId, future);
        try {
            ObjectNode request = objectMapper.createObjectNode();
            request.put("messageType", messageType);
            request.put("requestId", requestId);
            if (seconds != null) {
                request.put("seconds", seconds);
            }
            send(request);
            ObjectNode response = await(future, queryTimeoutSeconds);
            response.remove("messageType");
            response.remove("requestId");
            return response;
        } finally {
            pendingQueries.remove(requestId);
        }
    }

    private void send(ObjectNode request) {
        if (!ksd.sendToKsd(request.toString())) {
            throw new FlightRecordException(HttpStatus.SERVICE_UNAVAILABLE, "KSD is not connected");
        }
    }

    private static <T> T await(CompletableFuture<T> future, long timeoutSeconds) {
        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new FlightRecordException(HttpStatus.GATEWAY_TIMEOUT, "KSD did not respond in " + timeoutSeconds + " s");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FlightRecordException(HttpStatus.SERVICE_UNAVAILABLE, "interrupted");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof FlightRecordException fre) {
                throw fre;
            }
            throw new FlightRecordException(HttpStatus.INTERNAL_SERVER_ERROR, String.valueOf(e.getCause()));
        }
    }

    // ---- KSD からの応答（KsdWebSocketHandler から呼ばれる）

    public void onFlightRecordChunk(JsonNode message) {
        PendingRecord pending = pendingRecords.get(message.path("requestId").asText(""));
        if (pending == null || pending.future.isDone()) {
            return;
        }
        try {
            String file = message.path("file").asText("");
            if (!ALLOWED_FILES.contains(file)) {
                throw new FlightRecordException(HttpStatus.BAD_GATEWAY, "unexpected file from KSD: " + file);
            }
            int seq = message.path("seq").asInt(-1);
            int expected = pending.nextSeq.getOrDefault(file, 0);
            if (seq != expected) {
                throw new FlightRecordException(HttpStatus.BAD_GATEWAY, "chunk out of order: " + file + " seq " + seq + " (expected " + expected + ")");
            }
            if (pending.directory == null) {
                pending.directory = createRecordDirectory();
            }
            Writer writer = pending.writers.get(file);
            if (writer == null) {
                writer = Files.newBufferedWriter(pending.directory.resolve(file), StandardCharsets.UTF_8);
                pending.writers.put(file, writer);
            }
            writer.write(message.path("data").asText(""));
            pending.nextSeq.put(file, seq + 1);
            if (message.path("last").asBoolean(false)) {
                writer.close();
                pending.writers.remove(file);
                pending.completedFiles.add(file);
            }
        } catch (FlightRecordException e) {
            pending.future.completeExceptionally(e);
        } catch (IOException e) {
            pending.future.completeExceptionally(new FlightRecordException(HttpStatus.INTERNAL_SERVER_ERROR, "failed to write flight record: " + e.getMessage()));
        }
    }

    public void onFlightRecordComplete(JsonNode message) {
        PendingRecord pending = pendingRecords.get(message.path("requestId").asText(""));
        if (pending == null || pending.future.isDone()) {
            return;
        }
        if (pending.directory == null || !pending.writers.isEmpty()) {
            pending.future.completeExceptionally(new FlightRecordException(HttpStatus.BAD_GATEWAY, "flight record ended before all files were received"));
            return;
        }
        List<Long> objectIds = new ArrayList<>();
        message.path("objectIds").forEach(id -> objectIds.add(id.asLong()));
        pending.future.complete(new FlightRecordResult(
                pending.directory.toString(),
                List.copyOf(pending.completedFiles),
                message.path("samples").asInt(),
                message.path("events").asInt(),
                objectIds,
                message.path("firstGameTime").asDouble(),
                message.path("lastGameTime").asDouble(),
                message.path("durationRealTime").asDouble()));
        log.info("Flight record saved: {} ({} samples)", pending.directory, message.path("samples").asInt());
        pruneOldRecords();
    }

    /** FlightState / FlightEvents */
    public void onQueryResponse(JsonNode message) {
        CompletableFuture<ObjectNode> future = pendingQueries.get(message.path("requestId").asText(""));
        if (future != null && message instanceof ObjectNode node) {
            future.complete(node);
        }
    }

    public void onError(JsonNode message) {
        String requestId = message.path("requestId").asText("");
        FlightRecordException error = new FlightRecordException(HttpStatus.NOT_FOUND, "KSD: " + message.path("reason").asText("error"));
        PendingRecord pending = pendingRecords.get(requestId);
        if (pending != null) {
            pending.future.completeExceptionally(error);
        }
        CompletableFuture<ObjectNode> future = pendingQueries.get(requestId);
        if (future != null) {
            future.completeExceptionally(error);
        }
    }

    /** KSD が切れたら、待っている要求をすべて失敗にする */
    public void onDisconnected() {
        FlightRecordException error = new FlightRecordException(HttpStatus.SERVICE_UNAVAILABLE, "KSD disconnected");
        pendingRecords.values().forEach(p -> p.future.completeExceptionally(error));
        pendingQueries.values().forEach(f -> f.completeExceptionally(error));
    }

    // ---- ファイル

    private Path createRecordDirectory() throws IOException {
        Files.createDirectories(outputRoot);
        String baseName = LocalDateTime.now().format(FOLDER_FORMAT);
        Path directory = outputRoot.resolve(baseName);
        for (int suffix = 2; Files.exists(directory); ++suffix) {
            directory = outputRoot.resolve(baseName + "_" + suffix);
        }
        return Files.createDirectory(directory);
    }

    /** 失敗した書き出しの途中のファイルを消す */
    private void discard(PendingRecord pending) {
        for (Writer writer : pending.writers.values()) {
            try {
                writer.close();
            } catch (IOException ignored) {
                // 消すので構わない
            }
        }
        pending.writers.clear();
        if (pending.directory != null) {
            try (Stream<Path> files = Files.walk(pending.directory)) {
                files.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            } catch (IOException e) {
                log.warn("Failed to delete incomplete flight record {}: {}", pending.directory, e.getMessage());
            }
        }
    }

    /** 新しい方から maxRecords 個を残す（フォルダ名は日時で始まるので、名前順＝時刻順） */
    private void pruneOldRecords() {
        if (maxRecords <= 0) {
            return;
        }
        try (Stream<Path> entries = Files.list(outputRoot)) {
            List<Path> directories = entries.filter(Files::isDirectory).filter(path -> FOLDER_NAME.matcher(path.getFileName().toString()).matches()).sorted(Comparator.comparing(Path::getFileName).reversed()).toList();
            for (Path old : directories.subList(Math.min(maxRecords, directories.size()), directories.size())) {
                try (Stream<Path> files = Files.walk(old)) {
                    files.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
                }
            }
        } catch (IOException e) {
            log.warn("Failed to prune flight records: {}", e.getMessage());
        }
    }

    public Path getOutputRoot() {
        return outputRoot;
    }
}
