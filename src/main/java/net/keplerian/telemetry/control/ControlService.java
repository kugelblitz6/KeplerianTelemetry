package net.keplerian.telemetry.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.keplerian.telemetry.flightrecord.KsdRequestException;
import net.keplerian.telemetry.websocket.KsdWebSocketHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * KSD を外部から操作する指令（KSD 側の Docs/ExternalControl.md 段階3）。
 *
 * 指令に requestId を付けて KSD へ送り、同じ requestId の応答（CommandResult / TimeSkipResult / WaitResult / Orbit）を待って返す。
 * KSD が Error を返したら KsdRequestException にする。
 */
@Component
public class ControlService {

    /** 早送り・待つで、KSD 側の timeout に足して待つ秒数（KSD の timeout 応答が先に届くように） */
    private static final long WAIT_MARGIN_SECONDS = 30;

    /** KSD 側の早送り・待つの既定の timeout（ATelemetry::DefaultCommandTimeoutSeconds と同じ） */
    private static final double DEFAULT_WAIT_TIMEOUT_SECONDS = 600.0;

    private final ObjectMapper objectMapper;
    private final KsdWebSocketHandler ksd;
    private final long commandTimeoutSeconds;

    private final Map<String, CompletableFuture<ObjectNode>> pending = new ConcurrentHashMap<>();

    /** KSD からの FlightSample を受け取る相手（プログラム用の WebSocket） */
    private final List<Consumer<JsonNode>> sampleListeners = new CopyOnWriteArrayList<>();
    /** KSD がつながったときに呼ぶ相手（購読をし直すため） */
    private final List<Runnable> connectListeners = new CopyOnWriteArrayList<>();

    public ControlService(ObjectMapper objectMapper,
                          @Lazy KsdWebSocketHandler ksd,
                          @Value("${keplerian.control.command-timeout-seconds:10}") long commandTimeoutSeconds) {
        this.objectMapper = objectMapper;
        this.ksd = ksd;
        this.commandTimeoutSeconds = commandTimeoutSeconds;
    }

    // ---- 指令

    /** 時間加速の倍率を指定する。上限で切り詰めた後の倍率（ratio）と上限（maxRatio）を返す */
    public ObjectNode setTimeRatio(double ratio) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("ratio", ratio);
        return request("CommandSetTimeRatio", params, commandTimeoutSeconds);
    }

    /**
     * 画面の早送りと同じ。早送りが終わるまで待つ
     *
     * @param target  Periapsis / Apoapsis / AscendingNode / DescendingNode / SOI / Maneuver / Seconds
     * @param seconds target が Seconds のときの秒数
     * @param timeout 待つ実時間の上限（秒）。null なら KSD の既定（600秒）
     */
    public ObjectNode timeSkip(String target, Double seconds, Double timeout) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("target", target);
        if (seconds != null) {
            params.put("seconds", seconds);
        }
        return requestWait("CommandTimeSkip", params, timeout);
    }

    /**
     * 時間加速を変えずに、ゲーム内時刻で seconds 秒経つか、events のどれかが起きるまで待つ
     *
     * @param events 飛行記録のイベントの type（Explosion、SoiChange、Landed など）か FlightLog の detail（StageSeparation、OrbitInsertion など）
     */
    public ObjectNode waitFor(Double seconds, List<String> events, Double timeout) {
        ObjectNode params = objectMapper.createObjectNode();
        if (seconds != null) {
            params.put("seconds", seconds);
        }
        if (events != null && !events.isEmpty()) {
            events.forEach(params.putArray("events")::add);
        }
        return requestWait("CommandWait", params, timeout);
    }

    /**
     * 選択する機体（天体も可）を切り替える
     *
     * @param control 操作できる機体のとき、操作を始めて操作パネルを開くか（null なら KSD の既定＝開く）
     */
    public ObjectNode selectObject(long objectId, Boolean control) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("objectId", objectId);
        if (control != null) {
            params.put("control", control);
        }
        return request("CommandSelectObject", params, commandTimeoutSeconds);
    }

    /** 軌道要素と近点・遠点など。objectId が null なら選択中の機体 */
    public ObjectNode getOrbit(Long objectId) {
        ObjectNode params = objectMapper.createObjectNode();
        if (objectId != null) {
            params.put("objectId", objectId);
        }
        return request("QueryOrbit", params, commandTimeoutSeconds);
    }

    /**
     * 射点の選択中の機体で自動打ち上げを始める（画面の「打上」と同じカウントダウンからリフトオフ）
     *
     * @param parameters 打ち上げパラメータ（省いた項目は今の値）。null なら全部今の値
     * @param control    リフトオフしたら操作パネルを開くか（null なら KSD の既定＝開く）
     */
    public ObjectNode startAutoLaunch(JsonNode parameters, Boolean control) {
        ObjectNode params = objectMapper.createObjectNode();
        if (parameters != null && parameters.isObject()) {
            params.set("parameters", parameters);
        }
        if (control != null) {
            params.put("control", control);
        }
        return request("CommandStartAutoLaunch", params, commandTimeoutSeconds);
    }

    /** 選択中の機体の打ち上げパラメータ・自動操縦・フェーズ・SAS */
    public ObjectNode getLaunchParameters() {
        return request("QueryLaunchParameters", objectMapper.createObjectNode(), commandTimeoutSeconds);
    }

    /** 次のステージへ（画面の STAGE SEPARATION と同じ） */
    public ObjectNode stage() {
        return request("CommandStage", objectMapper.createObjectNode(), commandTimeoutSeconds);
    }

    /** SAS をその状態にする。mode は Off / Hold / Prograde など。horizontal は null なら変えない */
    public ObjectNode setSas(String mode, Boolean horizontal) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("mode", mode);
        if (horizontal != null) {
            params.put("horizontal", horizontal);
        }
        return request("CommandSetSas", params, commandTimeoutSeconds);
    }

    /** 自動操縦の入・切 */
    public ObjectNode setAutoPilot(boolean enable) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("enable", enable);
        return request("CommandSetAutoPilot", params, commandTimeoutSeconds);
    }

    /** マニューバを作る（1つまで。画面と同じ）。executeTime（ゲーム内の絶対時刻）か timeFromNow（今からの秒）のどちらか。ΔV は m/s */
    public ObjectNode addManeuver(Double executeTime, Double timeFromNow, double prograde, double normal, double zenith) {
        ObjectNode params = objectMapper.createObjectNode();
        if (executeTime != null) {
            params.put("executeTime", executeTime);
        }
        if (timeFromNow != null) {
            params.put("timeFromNow", timeFromNow);
        }
        params.put("prograde", prograde);
        params.put("normal", normal);
        params.put("zenith", zenith);
        return request("CommandAddManeuver", params, commandTimeoutSeconds);
    }

    /** 選択中の機体のマニューバの一覧（今は0件か1件） */
    public ObjectNode getManeuvers() {
        return request("QueryManeuvers", objectMapper.createObjectNode(), commandTimeoutSeconds);
    }

    /** マニューバの自動実行の入・切（画面のマニューバ実行ボタンと同じ。SAS をマニューバ方向にして自動操縦を入れる） */
    public ObjectNode executeManeuver(boolean enable) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("enable", enable);
        return request("CommandExecuteManeuver", params, commandTimeoutSeconds);
    }

    /** マニューバを消す */
    public ObjectNode deleteManeuver() {
        return request("CommandDeleteManeuver", objectMapper.createObjectNode(), commandTimeoutSeconds);
    }

    /** 外部からの手動操縦。throttle は value（0〜1）、rotation は pitch/yaw/roll、translation は x/y/z（-1〜1）。duration（ゲーム内の秒）を省けば、実時間で1秒新しい指令が来ないと0に戻る */
    public ObjectNode setManualInput(String messageType, ObjectNode values, Double duration) {
        ObjectNode params = values.deepCopy();
        if (duration != null) {
            params.put("duration", duration);
        }
        return request(messageType, params, commandTimeoutSeconds);
    }

    /** 使えるパーツの一覧（今の技術レベルで VAB・ペイロード工場の画面に出るもの）。kind は rocket / payload、null なら両方 */
    public ObjectNode getPartsCatalog(String kind) {
        ObjectNode params = objectMapper.createObjectNode();
        if (kind != null) {
            params.put("kind", kind);
        }
        return request("QueryPartsCatalog", params, commandTimeoutSeconds);
    }

    /** 機体の設計を VAB の設計として保存する。design は {name, description?, kind, stages | parts}（Docs/ExternalControl.md「機体の設計」） */
    public ObjectNode saveDesign(JsonNode design) {
        ObjectNode params = design.isObject() ? ((ObjectNode) design).deepCopy() : objectMapper.createObjectNode();
        params.remove("messageType");
        params.remove("requestId");
        return request("CommandSaveDesign", params, commandTimeoutSeconds);
    }

    /** 保存済みの設計の一覧（今のゲームのもの）。kind は rocket / payload、null なら両方 */
    public ObjectNode getDesigns(String kind) {
        ObjectNode params = objectMapper.createObjectNode();
        if (kind != null) {
            params.put("kind", kind);
        }
        return request("QueryDesigns", params, commandTimeoutSeconds);
    }

    /** 射場の一覧（今のレベルで画面の地図に出るもの） */
    public ObjectNode getLaunchSites() {
        return request("QueryLaunchSites", objectMapper.createObjectNode(), commandTimeoutSeconds);
    }

    /** 保存した設計を射場へ出す（打ち上げ準備の画面の「射場へ行く」と同じ）。launch は {rocket, payload?, launchSite, name?, payloadName?, launchType?, parameters?} */
    public ObjectNode launch(JsonNode launch) {
        ObjectNode params = launch.isObject() ? ((ObjectNode) launch).deepCopy() : objectMapper.createObjectNode();
        params.remove("messageType");
        params.remove("requestId");
        return request("CommandLaunch", params, commandTimeoutSeconds);
    }

    /** 外部からの入力をすべて0に戻す */
    public ObjectNode releaseInputs() {
        return request("CommandReleaseInputs", objectMapper.createObjectNode(), commandTimeoutSeconds);
    }

    /**
     * プログラム用の WebSocket からの指令をそのまま KSD へ中継し、応答を非同期に返す。
     * 早送り・待つは KSD 側の timeout に余裕を足して待つ
     */
    public CompletableFuture<ObjectNode> relay(ObjectNode message) {
        String messageType = message.path("messageType").asText("");
        long timeoutSeconds = commandTimeoutSeconds;
        ObjectNode params = message.deepCopy();
        params.remove("messageType");
        params.remove("requestId");
        if (messageType.equals("CommandTimeSkip") || messageType.equals("CommandWait")) {
            double ksdTimeout = params.path("timeout").asDouble(0.0) > 0 ? params.path("timeout").asDouble() : DEFAULT_WAIT_TIMEOUT_SECONDS;
            params.put("timeout", ksdTimeout);
            timeoutSeconds = (long) Math.ceil(ksdTimeout) + WAIT_MARGIN_SECONDS;
        }
        long finalTimeout = timeoutSeconds;
        return CompletableFuture.supplyAsync(() -> request(messageType, params, finalTimeout));
    }

    /** KSD へ送るだけで応答を待たない（購読の更新、接続が切れたときの入力の解除） */
    public boolean sendWithoutResponse(String messageType, ObjectNode params) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("messageType", messageType);
        request.put("requestId", UUID.randomUUID().toString());
        request.setAll(params);
        return ksd.sendToKsd(request.toString());
    }

    public void addSampleListener(Consumer<JsonNode> listener) {
        sampleListeners.add(listener);
    }

    public void addConnectListener(Runnable listener) {
        connectListeners.add(listener);
    }

    /** KSD からの FlightSample（KsdWebSocketHandler から） */
    public void onFlightSample(JsonNode message) {
        sampleListeners.forEach(listener -> listener.accept(message));
    }

    /** KSD がつながった（KsdWebSocketHandler から） */
    public void onConnected() {
        connectListeners.forEach(Runnable::run);
    }

    private ObjectNode requestWait(String messageType, ObjectNode params, Double timeout) {
        double ksdTimeout = timeout != null && timeout > 0 ? timeout : DEFAULT_WAIT_TIMEOUT_SECONDS;
        params.put("timeout", ksdTimeout);
        return request(messageType, params, (long) Math.ceil(ksdTimeout) + WAIT_MARGIN_SECONDS);
    }

    private ObjectNode request(String messageType, ObjectNode params, long timeoutSeconds) {
        String requestId = UUID.randomUUID().toString();
        CompletableFuture<ObjectNode> future = new CompletableFuture<>();
        pending.put(requestId, future);
        try {
            ObjectNode request = objectMapper.createObjectNode();
            request.put("messageType", messageType);
            request.put("requestId", requestId);
            request.setAll(params);
            if (!ksd.sendToKsd(request.toString())) {
                throw new KsdRequestException(HttpStatus.SERVICE_UNAVAILABLE, "KSD is not connected");
            }
            ObjectNode response = future.get(timeoutSeconds, TimeUnit.SECONDS);
            response.remove("requestId");
            return response;
        } catch (TimeoutException e) {
            throw new KsdRequestException(HttpStatus.GATEWAY_TIMEOUT, "KSD did not respond in " + timeoutSeconds + " s");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new KsdRequestException(HttpStatus.SERVICE_UNAVAILABLE, "interrupted");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof KsdRequestException kre) {
                throw kre;
            }
            throw new KsdRequestException(HttpStatus.INTERNAL_SERVER_ERROR, String.valueOf(e.getCause()));
        } finally {
            pending.remove(requestId);
        }
    }

    // ---- KSD からの応答（KsdWebSocketHandler から呼ばれる）

    /** CommandResult / TimeSkipResult / WaitResult / Orbit */
    public void onResponse(JsonNode message) {
        CompletableFuture<ObjectNode> future = pending.get(message.path("requestId").asText(""));
        if (future != null && message instanceof ObjectNode node) {
            future.complete(node);
        }
    }

    public void onError(JsonNode message) {
        CompletableFuture<ObjectNode> future = pending.get(message.path("requestId").asText(""));
        if (future != null) {
            future.completeExceptionally(new KsdRequestException(HttpStatus.BAD_REQUEST, "KSD: " + message.path("reason").asText("error")));
        }
    }

    /** KSD が切れたら、待っている指令をすべて失敗にする */
    public void onDisconnected() {
        KsdRequestException error = new KsdRequestException(HttpStatus.SERVICE_UNAVAILABLE, "KSD disconnected");
        pending.values().forEach(f -> f.completeExceptionally(error));
    }
}
