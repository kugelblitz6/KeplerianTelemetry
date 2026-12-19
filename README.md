# KeplerianTelemetry

Keplerian Space Discovery（以下KSD）のテレメトリを受信するSpring Boot サーバ。  
WebSocket 経由で KSDから各天体／宇宙機の軌道情報（カルテシアン要素・ケプラー要素）を収集し、REST API で提供する。

本リポジトリはサーバおよび Web クライアントの**参照実装**である。WebSocket / REST API の仕様に準拠していれば、サーバ・クライアントともに独自実装に置き換えることができる。

---

## 目次

- [ビルド方法](#ビルド方法)
- [実行方法](#実行方法)
- [Web ダッシュボード](#web-ダッシュボード)
- [WebSocket API](#websocket-api)
- [REST API](#rest-api)
- [飛行記録](#飛行記録)
- [外部からの操作](#外部からの操作)
- [MCP サーバ](#mcp-サーバ)
- [データモデル](#データモデル)

---

## ビルド方法

**前提条件:** Maven 3、Java 25

### 開発用ビルド

```bash
mvn package
```

### 配布用バンドルビルド（JRE 同梱）

```bash
mvn package -P bundle
```

`target/dist/KeplerianTelemetry/` 以下に以下が生成される。

| ファイル / フォルダ | 内容 |
|---|---|
| `telemetry-1.0.0.jar` | アプリケーション JAR |
| `start.bat` | 起動スクリプト（Windows） |
| `jdk-25.0.3.9/` | 同梱 Eclipse Adoptium JDK |
| `LICENSES/` | ライセンスファイル |

テストをスキップする場合:

```bash
mvn package -P bundle -DskipTests
```

---

## 実行方法

### 開発環境（ホットリロードあり）

```bash
mvn spring-boot:run
```

### JAR を直接実行

```bash
java -jar target/telemetry-1.0.0.jar
```

### ポートを変更して起動

```bash
java -jar target/telemetry-1.0.0.jar --server.port=9090
```

### 配布バンドルを実行（Windows）

```
target\dist\KeplerianTelemetry\start.bat
```

### 設定

`src/main/resources/application.properties` で変更可能。

| プロパティ | デフォルト値 | 説明 |
|---|---|---|
| `server.port` | `8080` | リスンポート |
| `server.address` | `127.0.0.1` | 受け付けるアドレス。既定ではこの PC からの接続だけを受ける（KSD・ダッシュボード・REST・MCP すべて）。KSD を別の PC で動かすときは `0.0.0.0` などにする。`127.0.0.1` のときは IPv6 の `::1` でも待ち受ける（Windows では `localhost` が先に `::1` へ解決され、KSD の接続先が `ws://localhost:8080/ksd` のため） |
| `logging.level.net.keplerian.telemetry.websocket.KsdWebSocketHandler` | `INFO` | WebSocket ハンドラのログレベル |
| `keplerian.flight-record.dir` | `flight-records` | 飛行記録の書き出し先。相対パスは起動したフォルダから |
| `keplerian.flight-record.max-records` | `20` | 残す飛行記録のフォルダ数（新しい方から） |
| `keplerian.flight-record.record-timeout-seconds` | `120` | 飛行記録を受け取り終えるまで待つ秒数 |
| `keplerian.flight-record.query-timeout-seconds` | `10` | 今の状態・イベント一覧の応答を待つ秒数 |
| `keplerian.control.command-timeout-seconds` | `10` | 指令（早送り・待つ以外）の応答を待つ秒数。早送り・待つは要求の `timeout`（既定600秒）＋30秒待つ |

---

## Web ダッシュボード

`src/main/resources/static/index.html` は参照実装として同梱されている。起動後、ブラウザで `http://localhost:8080/` にアクセスすると確認できる。

- 接続状態インジケーター（緑 / 赤）
- 登録オブジェクト数・シミュレーション時刻のリアルタイム表示
- タイプ別フィルタ
- 直交座標要素・ケプラー要素を含む一覧テーブル
- KSD 本体と同じ軌道線の描画（`orbitRev` が変わったオブジェクトだけ `?orbits=true` で取り直す）
- REST API を 10 秒ごとにポーリングして自動更新

### カスタムクライアントの実装

独自の HTML クライアントを実装する場合、`index.html` を参考にしながら REST API を利用するだけでよい。

- **データ取得:** `GET /api/objects` を任意の間隔でポーリングする
- **単体取得:** `GET /api/objects/{id}` で特定オブジェクトのみ取得できる
- **軌道線:** 通常のレスポンスには軌道線の版 `orbitRev` だけが入る。初回と、`orbitRev` が前回取得時から変わったオブジェクトだけ `?orbits=true` を付けて軌道線（`orbitLegs`）を取得する。描画は「親天体の `pos` ＋ 各点」を結ぶだけでよい（[軌道線の描き方](#軌道線の描き方)）
- **ポーリングの副作用:** `GET /api/objects` を呼び出すたびにサーバが KSD へ `QueryTelemetry` を送信するため、ポーリング間隔がそのままテレメトリの更新頻度になる
- **応答は最新の状態:** `GET /api/objects`（MCP の `list_objects` も）は、送った `QueryTelemetry` への `Telemetry` が届いてから返す（最大2秒）。KSD が未接続か応答がなければ、最後に受け取った値を返す（MCP では `live: false`）

WebSocket への直接接続は不要で、REST API だけで完結する。`index.html` を `static/` フォルダに置けばサーバから配信されるが、別ホストで動かして CORS なしで利用することも可能（サーバは全オリジンを許可している）。

---

## WebSocket API

以下に定めるメッセージ仕様に準拠すれば、本サーバを独自実装のサーバに置き換えることができる。KSD はサーバの実装に依存せず、メッセージの種別・フォーマットのみに依存する。

**エンドポイント:** `ws://localhost:8080/ksd`

### 接続シーケンス

```
KSD                                  サーバ
    |                                   |
    |--- (接続確立) ------------------->|
    |                                   |
    |<-- QueryObjects ------------------|  オブジェクト情報を要求
    |                                   |
    |--- ObjectList ------------------->|  オブジェクト情報を返す
    |                                   |
    |<-- QueryTelemetry ----------------|  テレメトリを要求
    |                                   |
    |--- Telemetry -------------------->|  テレメトリを返す
    |                                   |
    :  以降、REST API の /api/objects 呼  :
    :  び出しごとに QueryTelemetry が    :
    :  送信される                        :
```

KSD は軌道線（`orbitRev` / `orbitLegs`）を、**接続後の最初の `Telemetry` では全オブジェクト分**、以降は**前回送った内容から変わったオブジェクトだけ**送る。
サーバは受け取った軌道線を保持し、軌道線の付いていない `Telemetry` を受けても消さないこと。

---

### サーバ → KSD メッセージ

#### QueryObjects

接続確立時にサーバが送信する。オブジェクトメタデータ（`ObjectList`）を要求する。

```json
{
  "messageType": "QueryObjects"
}
```

#### QueryTelemetry

テレメトリ（`Telemetry`）を要求する。接続確立時および REST `/api/objects` 呼び出し時にKSDへ送信される。

```json
{
  "messageType": "QueryTelemetry"
}
```

---

### KSD → サーバ メッセージ

#### ObjectList

宇宙オブジェクトのメタデータを送信する。

`QueryObjects` への応答のほか、**オブジェクトの集合か親子関係が前回の `ObjectList` から変わったとき**（機体の生成・消滅、SOI 遷移で親天体が変わったときなど）にも、KSD が `Telemetry` の直前に自分から送り直す。
`ObjectList` は現存するオブジェクトの完全な一覧である。サーバは、一覧に載っていないオブジェクトを保持している場合は削除すること。

```json
{
  "messageType": "ObjectList",
  "spaceObjects": [
    {
      "id": 1,
      "name": "Sun",
      "type": "planet",
      "parentId": null,
      "radius": 695700000.0
    },
    {
      "id": 3,
      "name": "Earth",
      "type": "planet",
      "parentId": 1,
      "radius": 6371000.0
    },
    {
      "id": 5,
      "name": "ISS",
      "type": "satellite",
      "parentId": 3,
      "radius": 50.0
    }
  ]
}
```

| フィールド | 型 | 説明 |
|---|---|---|
| `messageType` | string | 固定値 `"ObjectList"` |
| `protocolVersion` | number | メッセージの版（省略可。無ければ `1`）。`2` 以上なら[飛行記録](#飛行記録)の問い合わせに応じる |
| `spaceObjects[].id` | number | オブジェクト固有 ID |
| `spaceObjects[].name` | string | オブジェクト名 |
| `spaceObjects[].type` | string | 種別（`"planet"`, `"satellite"` 等） |
| `spaceObjects[].parentId` | number \| null | 親オブジェクトの ID。なければ `null` |
| `spaceObjects[].radius` | number | 天体の半径（メートル） |

#### Telemetry

各オブジェクトの現在の軌道状態を送信する。
軌道線（`orbitRev` / `orbitLegs`）は変わったオブジェクトにだけ付く（上記「接続シーケンス」参照）。

```json
{
  "messageType": "Telemetry",
  "currentTime": 1609459200,
  "selectedId": 3,
  "spaceObjects": [
    {
      "id": 3,
      "cart": {
        "pos": { "x": 1.496e11, "y": 0.0, "z": 0.0 },
        "vel": { "x": 0.0,      "y": 29784.0, "z": 0.0 }
      },
      "kep": {
        "ep":   1609459200,
        "a":    1.496e11,
        "e":    0.0167086,
        "i":    0.0,
        "raan": 0.0,
        "argp": 102.9373,
        "ma":   100.4646
      },
      "orbitRev": 3735928559,
      "orbitLegs": [
        {
          "parentId": 1,
          "segments": [
            [[-149600000000, 0, 0], [-149577215362, -2610800215, 0]]
          ]
        }
      ]
    }
  ]
}
```

| フィールド | 型 | 説明 |
|---|---|---|
| `messageType` | string | 固定値 `"Telemetry"` |
| `currentTime` | number | シミュレーション時刻（Unix 秒） |
| `selectedId` | number \| null | KSD で選択中のオブジェクト ID。選択は常に1つだけ。未選択なら `null` |
| `spaceObjects[].id` | number | オブジェクト ID |
| `spaceObjects[].cart.pos` | Vector3 | 位置（メートル） |
| `spaceObjects[].cart.vel` | Vector3 | 親天体に対する相対速度（m/s）。座標軸は `pos` と同じ |
| `spaceObjects[].kep.ep` | number | エポック（Unix 秒） |
| `spaceObjects[].kep.a` | number | 長半径（メートル） |
| `spaceObjects[].kep.e` | number | 離心率 |
| `spaceObjects[].kep.i` | number | 軌道傾斜角（度） |
| `spaceObjects[].kep.raan` | number | 昇交点赤経（度） |
| `spaceObjects[].kep.argp` | number | 近点引数（度） |
| `spaceObjects[].kep.ma` | number | 平均近点角（度） |
| `spaceObjects[].orbitRev` | number | 軌道線の版（省略可）。内容が変わると変わる。等しいかどうかの比較にだけ使う |
| `spaceObjects[].orbitLegs` | OrbitLeg[] | 軌道線（省略可。`orbitRev` と同時にだけ付く）。空配列は「軌道線なし」 |

> **ケプラー要素について:** `kep` は親天体の赤道面を基準とした軌道要素で、`pos` とは座標系が異なる（KSD 内部で親天体の赤道傾斜などの変換を経て `pos` になる）。軌道線は `kep` から計算せず、`orbitLegs` を使うこと。

> **注意:** KSDが送出する `nan`、`-nan(ind)`、`inf`、`-inf` 等の非数値はサーバ側で JSON の `null` に変換される。

---

### 飛行記録のメッセージ

[飛行記録](#飛行記録)の問い合わせ。要求には `requestId`（任意の文字列）を付け、KSD は応答に同じ `requestId` を付けて返す。
KSD が `ObjectList` で `protocolVersion` 2 以上を送ってきたときだけ使える。

| 方向 | `messageType` | 内容 |
|---|---|---|
| サーバ → KSD | `QueryFlightRecord` | `{ "requestId": "...", "seconds": 60 }` 直近 `seconds` 秒（実時間。0 なら KSD が保持している全部＝最大5分）の記録を要求する |
| KSD → サーバ | `FlightRecordChunk` | `{ "requestId": "...", "file": "samples.csv", "seq": 0, "last": false, "data": "..." }` 記録の1ファイルの一部 |
| KSD → サーバ | `FlightRecordComplete` | `{ "requestId": "...", "files": [...], "samples": 12334, "events": 18, "objectIds": [...], "firstGameTime": ..., "lastGameTime": ..., "durationRealTime": ... }` すべてのファイルを送り終えた |
| サーバ → KSD | `QueryFlightState` | `{ "requestId": "..." }` 今の状態を要求する |
| KSD → サーバ | `FlightState` | `{ "requestId": "...", "fields": [...], "rows": [[...], ...], "parts": [...] }` |
| サーバ → KSD | `QueryFlightEvents` | `{ "requestId": "...", "seconds": 60 }` 直近 `seconds` 秒のイベントを要求する |
| KSD → サーバ | `FlightEvents` | `{ "requestId": "...", "events": [...], "truncated": false }` |
| KSD → サーバ | `Error` | `{ "requestId": "...", "reason": "no flight record" }` 要求に応えられない |

- `FlightRecordChunk` の `file` は `samples.csv` / `events.csv` / `parts.json` のどれか。ファイルごとに `seq` が 0 から増え、最後の1件で `last` が `true` になる。
  `data` をつなげたものが、KSD のゲーム内の書き出しボタンで書かれるファイルと同じ中身になる（UTF-8）。1件の `data` は最大100万文字
- `FlightState` の `fields` は samples.csv の列名、`rows` は記録中の機体（選択中の機体と、その近く10km以内の宇宙機）ごとの最新の1行。空欄（値が無い）は `null`。`parts` は parts.json の `snapshots` と同じ形
- `FlightEvents` の `events[]` は `{ frame, realTime, gameTime, objectId, type, detail }`（events.csv と同じ）。最大500件で、超えたら新しい方から500件にして `truncated` を `true` にする
- 列の意味と単位は KSD リポジトリの `Docs/FlightRecorder.md` を参照

---

### 外部からの操作のメッセージ

[外部からの操作](#外部からの操作)の指令。`protocolVersion` 3 以上の KSD が応える（自動操縦の指令は 4 以上、マニューバの指令は 5 以上、手動操縦と Subscribe は 6 以上、設計は 7 以上、射場へ出すのは 8 以上）。要求と応答の `requestId` は飛行記録と同じ扱い。
仕様の正本は KSD リポジトリの `Docs/ExternalControl.md`（段階3a〜3d の詳細）。

| 方向 | `messageType` | 内容 |
|---|---|---|
| サーバ → KSD | `CommandSetTimeRatio` | `{ "requestId": "...", "ratio": 100 }` |
| サーバ → KSD | `CommandTimeSkip` | `{ "requestId": "...", "target": "Apoapsis", "seconds": 600, "timeout": 600 }` |
| サーバ → KSD | `CommandWait` | `{ "requestId": "...", "seconds": 60, "events": ["OrbitInsertion"], "timeout": 600 }` |
| サーバ → KSD | `CommandSelectObject` | `{ "requestId": "...", "objectId": 100008, "control": true }`（応答の `CommandResult` に `controlRequested`） |
| サーバ → KSD | `QueryOrbit` | `{ "requestId": "...", "objectId": 100008 }`（`objectId` を省けば選択中の機体） |
| サーバ → KSD | `CommandStartAutoLaunch` | `{ "requestId": "...", "parameters": { "targetApAlt": 300000, ... }, "control": true }` |
| サーバ → KSD | `QueryLaunchParameters` | `{ "requestId": "..." }`（応答は `LaunchParameters`） |
| サーバ → KSD | `CommandStage` | `{ "requestId": "..." }` |
| サーバ → KSD | `CommandSetSas` | `{ "requestId": "...", "mode": "Prograde", "horizontal": true }` |
| サーバ → KSD | `CommandSetAutoPilot` | `{ "requestId": "...", "enable": false }` |
| サーバ → KSD | `CommandAddManeuver` | `{ "requestId": "...", "timeFromNow": 1800, "prograde": 100, "normal": 0, "zenith": 0 }`（`timeFromNow` の代わりに `executeTime` でも可。マニューバは画面と同じく1つまで。応答の `CommandResult` に `maneuver`） |
| サーバ → KSD | `QueryManeuvers` | `{ "requestId": "..." }`（応答は `Maneuvers`） |
| サーバ → KSD | `CommandDeleteManeuver` | `{ "requestId": "..." }` |
| サーバ → KSD | `CommandSetThrottle` | `{ "requestId": "...", "value": 1.0, "duration": 30 }`（`duration` はゲーム内の秒。省けば実時間1秒新しい指令が来ないと0に戻る） |
| サーバ → KSD | `CommandSetRotation` | `{ "requestId": "...", "pitch": 0.5, "yaw": 0, "roll": 0, "duration": 2 }`（-1〜1。キーを押しているのと同じ） |
| サーバ → KSD | `CommandSetTranslation` | `{ "requestId": "...", "x": 1, "y": 0, "z": 0, "duration": 5 }`（-1〜1。RCS の並進） |
| サーバ → KSD | `CommandReleaseInputs` | `{ "requestId": "..." }` 外部からの入力をすべて0に戻す |
| サーバ → KSD | `Subscribe` | `{ "requestId": "...", "rate": 10, "fields": ["altitude", "speed"] }`（最大20回/秒。`rate` 0 で止める） |
| KSD → サーバ | `FlightSample` | `{ "objectId": ..., "fields": [...], "values": [...] }`（選択中の機体の飛行記録の最新の行） |
| サーバ → KSD | `QueryPartsCatalog` | `{ "requestId": "...", "kind": "rocket" }`（`kind` は省略可。応答は `PartsCatalog { techLevel, scienceLevel, parts }`） |
| サーバ → KSD | `CommandSaveDesign` | `{ "requestId": "...", "name": "...", "kind": "rocket", "stages": [[{ "part": "Engine-D2" }, ...], ...] }`（書き方は `Docs/ExternalControl.md` の「段階3e-1 の詳細」。応答の `CommandResult` に `id`、各パーツの位置、`warnings`） |
| サーバ → KSD | `QueryDesigns` | `{ "requestId": "...", "kind": "payload" }`（`kind` は省略可。応答は `Designs { designs }`） |
| サーバ → KSD | `QueryLaunchSites` | `{ "requestId": "..." }`（応答は `LaunchSites { sites: [{ objectId, name, body, latitude, longitude, occupied }] }`） |
| サーバ → KSD | `CommandLaunch` | `{ "requestId": "...", "rocket": "VAB_...", "payload": "VAB_...", "launchSite": 10013, "launchType": "Simple", "parameters": {...} }`（打ち上げ準備の画面の「射場へ行く」と同じ。応答の `CommandResult` に `objectId`、`cost`、`cashPoint`） |
| サーバ → KSD | `CommandExecuteManeuver` | `{ "requestId": "...", "enable": true }`（応答の `CommandResult` に `autoPilot` と `sas`） |
| KSD → サーバ | `CommandResult` | `{ "requestId": "...", "ok": true, "reason": "...", "frame": 123, ... }`（`CommandSetTimeRatio` では `ratio` と `maxRatio` も） |
| KSD → サーバ | `TimeSkipResult` / `WaitResult` | `{ "requestId": "...", "reached": true, "reason": "reached", "frame": 123, "gameTime": ..., "event": {...}, "state": {...} }` |
| KSD → サーバ | `LaunchParameters` | `{ "requestId": "...", "objectId": ..., "parameters": {...}, "autoPilot": true, "launchPhase": "GravityTurn", "onPad": false, "countingDown": false, "sas": "Hold", "horizontal": false }` |
| KSD → サーバ | `Orbit` | `{ "requestId": "...", "objectId": ..., "semimajorAxis": ..., "eccentricity": ..., "periapsisAltitude": ..., "apoapsisAltitude": ..., "nextSoi": ... }` |

---

## REST API

**ベース URL:** `http://localhost:8080/api`

---

### GET /api/objects

登録されているすべての宇宙オブジェクトの情報とテレメトリを取得する。  
呼び出しと同時に、KSDへ `QueryTelemetry` が送信される。

**リクエスト**

```
GET /api/objects
GET /api/objects?orbits=true
```

| パラメータ | 既定値 | 説明 |
|---|---|---|
| `orbits` | `false` | `true` のとき各オブジェクトに軌道線（`orbitLegs`）を含める。`false` のときは `orbitRev` だけを返す |

**レスポンス（200 OK）**

```json
{
  "currentTime": 1609459200,
  "selectedId": 3,
  "objects": [
    {
      "id": 1,
      "name": "Sun",
      "type": "planet",
      "parentId": null,
      "radius": 695700000.0,
      "cart": {
        "pos": { "x": 0.0, "y": 0.0, "z": 0.0 },
        "vel": { "x": 0.0, "y": 0.0, "z": 0.0 }
      },
      "kep": {
        "ep": 1609459200,
        "a": 0.0,
        "e": 0.0,
        "i": 0.0,
        "raan": 0.0,
        "argp": 0.0,
        "ma": 0.0
      }
    },
    {
      "id": 3,
      "name": "Earth",
      "type": "planet",
      "parentId": 1,
      "radius": 6371000.0,
      "cart": {
        "pos": { "x": 1.496e11, "y": 0.0, "z": 0.0 },
        "vel": { "x": 0.0, "y": 29784.0, "z": 0.0 }
      },
      "kep": {
        "ep": 1609459200,
        "a": 1.496e11,
        "e": 0.0167086,
        "i": 0.0,
        "raan": 0.0,
        "argp": 102.9373,
        "ma": 100.4646
      }
    }
  ]
}
```

---

### GET /api/objects/{id}

指定 ID の宇宙オブジェクトを取得する。KSD への問い合わせは行わず、サーバが保持している値を返す。

**リクエスト**

```
GET /api/objects/3
GET /api/objects/3?orbits=true
```

| パラメータ | 既定値 | 説明 |
|---|---|---|
| `orbits` | `false` | `true` のとき軌道線（`orbitLegs`）を含める |

**レスポンス（200 OK）**

```json
{
  "id": 3,
  "name": "Earth",
  "type": "planet",
  "parentId": 1,
  "radius": 6371000.0,
  "cart": {
    "pos": { "x": 1.496e11, "y": 0.0, "z": 0.0 },
    "vel": { "x": 0.0, "y": 29784.0, "z": 0.0 }
  },
  "kep": {
    "ep": 1609459200,
    "a": 1.496e11,
    "e": 0.0167086,
    "i": 0.0,
    "raan": 0.0,
    "argp": 102.9373,
    "ma": 100.4646
  }
}
```

**レスポンス（404 Not Found）**

指定 ID が存在しない場合。ボディなし。

---

## 飛行記録

KSD の飛行記録（選択中の機体と、その近く10km以内の宇宙機の状態を毎フレーム記録したもの）を取り出す。

- **時系列はファイルで渡す**。サーバが KSD から受け取り、この PC に CSV / JSON で書き出す。応答はフォルダのパスと概要だけ
- **今の状態とイベント一覧は応答で直接返す**

### POST /api/flight-record

直近の記録を KSD から取り寄せ、`keplerian.flight-record.dir` の下に新しいフォルダ（`yyyyMMdd-HHmmss`）を作って書き出す。書き終わるまで待つ。

| クエリ | 既定 | 説明 |
|---|---|---|
| `seconds` | `0` | 直近何秒ぶんか（実時間）。0 なら KSD が保持している全部（最大5分） |

```json
{
  "directory": "C:\\KeplerianTelemetry\\flight-records\\20261219-105640",
  "files": ["samples.csv", "events.csv", "parts.json"],
  "samples": 12334,
  "events": 18,
  "objectIds": [1001, 1002],
  "firstGameTime": 852076800.0,
  "lastGameTime": 852077050.5,
  "durationRealTime": 205.3
}
```

### GET /api/flight-state

今の状態。中身は `FlightState` メッセージから `messageType` と `requestId` を除いたもの。

### GET /api/flight-events

直近 `seconds` 秒（既定 0＝全部）のイベント。中身は `FlightEvents` メッセージから `messageType` と `requestId` を除いたもの。

### エラー

| ステータス | 意味 |
|---|---|
| 404 | KSD に記録が無い（`{"error": "KSD: no flight record"}`） |
| 503 | KSD が接続していない |
| 504 | KSD が時間内に応答しなかった |

---

## 外部からの操作

KSD を外部から操作する（KSD 側の `Docs/ExternalControl.md`）。できるのはプレイヤーが画面でできる操作だけで、指令は選択中の機体に効く。
早送り・待つは、終わるまで応答を返さない（実時間で数分かかることがある）。

| メソッド | パス | body / 引数 | 内容 |
|---|---|---|---|
| POST | `/api/control/time-ratio` | `{"ratio": 100}` | 時間加速の倍率（0 で一時停止）。上限で切り詰めた値と上限を返す。早送り中は受け付けない |
| POST | `/api/control/time-skip` | `{"target": "Apoapsis", "seconds": 600, "timeout": 600}` | 画面の早送りと同じ。`target` は `Periapsis` / `Apoapsis` / `AscendingNode` / `DescendingNode` / `SOI` / `Maneuver` / `Seconds`（`seconds` を使う） |
| POST | `/api/control/wait` | `{"seconds": 60, "events": ["OrbitInsertion"], "timeout": 600}` | 時間加速を変えずに、ゲーム内時刻で `seconds` 秒経つか、選択中の機体に `events` のどれかが起きるまで待つ（爆発でも終わる） |
| POST | `/api/control/select` | `{"objectId": 100008, "control": true}` | 選択する機体（天体も可）を切り替える。操作できる機体なら、SPACE CRAFT CONTROL ボタンと同じく操作パネルも開く（`control: false` で開かない） |
| GET | `/api/control/orbit` | `?objectId=100008`（省略可） | 軌道要素、近点・遠点の高度、周期、近点・遠点までの時間、次の SOI |
| POST | `/api/control/auto-launch` | `{"parameters": {"targetApAlt": 300000, "azimuth": 90}, "control": true}` | 射点の選択中の機体で自動打ち上げを始める（画面の「打上」と同じカウントダウンからリフトオフ）。省いた項目は打上準備の画面で決めた値のまま。すぐ返るので、`wait` で `OrbitInsertion` などを待つ（`countDown` が 0 なら応答の時点でリフトオフ済みで、`LiftOff` は待っても拾えない） |
| GET | `/api/control/launch-parameters` | なし | 打ち上げパラメータ、自動操縦の入・切、フェーズ、射点にいるか、カウントダウン中か、SAS |
| POST | `/api/control/stage` | なし | 次のステージへ（ブースターが先）。分離するものが無ければ 409 |
| POST | `/api/control/sas` | `{"mode": "Prograde", "horizontal": true}` | SAS をその状態にする。`mode` は `Off` / `Hold` / `Prograde` / `Retrograde` / `Normal` / `Antinormal` / `RadialOut` / `RadialIn` / `Target` / `Antitarget` / `Maneuver` |
| POST | `/api/control/auto-pilot` | `{"enable": false}` | 自動操縦の入・切 |
| POST | `/api/control/maneuvers` | `{"timeFromNow": 1800, "prograde": 100, "normal": 0, "zenith": 0}` | マニューバを作る（`executeTime` でも可）。ΔV は軌道座標系の m/s。画面と同じく1つまでで、すでにあれば 409 |
| GET | `/api/control/maneuvers` | なし | マニューバの一覧（今は0件か1件。実施時刻、残り時間、ΔV、噴射時間、噴射後の軌道） |
| POST | `/api/control/maneuvers/execute` | `{"enable": true}` | マニューバの自動実行の入・切（画面の実行ボタンと同じ。SAS をマニューバ方向にして自動操縦を入れる）。噴射が終わるとマニューバが消えて自動操縦が切れる。マニューバが無い・打ち上げ中なら 409 |
| POST | `/api/control/throttle` | `{"value": 1.0, "duration": 30}` | スロットル（0〜1）。`duration`（ゲーム内の秒）を省けば実時間1秒で0に戻る。自動操縦中は 409 |
| POST | `/api/control/rotation` | `{"pitch": 0.5, "duration": 2}` | 回転（-1〜1。キーを押しているのと同じ）。時間加速中は効かない |
| POST | `/api/control/translation` | `{"x": 1, "duration": 5}` | RCS の並進（-1〜1） |
| POST | `/api/control/release-inputs` | なし | 外部からの入力をすべて0に戻す |
| GET | `/api/control/parts?kind=rocket` | なし | 使えるパーツの一覧（今の技術レベルで VAB・ペイロード工場の画面に出るもの） |
| GET | `/api/control/designs?kind=rocket` | なし | 保存済みの設計の一覧（今のゲームのもの） |
| POST | `/api/control/designs` | `{"name": "...", "kind": "rocket", "stages": [[...], ...]}` | 機体の設計を VAB の設計として保存する。段の境目のデカプラ抜け・使えないパーツなどは 409 |
| GET | `/api/control/launch-sites` | なし | 射場の一覧（今のレベルで地図に出るもの。`occupied` は射点に先客がいるか） |
| POST | `/api/control/launch` | `{"rocket": "VAB_...", "payload": "VAB_...", "launchSite": 10013, "parameters": {...}}` | 保存した設計を射場へ出す（費用を所持金から引く）。射点に先客がいる・設計の種類の取り違えなどは 409。打ち上げは `auto-launch` で始める |
| DELETE | `/api/control/maneuvers` | なし | マニューバを消す。無い・噴射中なら 409 |

- 指令が受け付けられなかった（`ok: false`）ときは 409。KSD が未接続なら 503、応答が無ければ 504、KSD が `Error` を返したら 400
- 打ち上げパラメータの項目（`targetApAlt`、`targetPeAlt`、`azimuth`、`turnStartAlt`、`turnEndAlt`、`initialPitch`、`apLimitAlt`、`peLimitAlt`、`forceFirstStageSeparation`）は打上準備の画面と同じ。単位は m と度
- `time-skip` と `wait` の結果の `reached` / `reason` の意味と、`events` に書ける名前は `Docs/ExternalControl.md` を参照。結果の `state` は `GET /api/flight-state` と同じ形


### 制御プログラム用の WebSocket

自作の制御プログラムは `ws://localhost:8080/ws/control` につなぐ。

- KSD と同じ形の指令（`Command〇〇`、`QueryOrbit`、`QueryLaunchParameters`、`QueryManeuvers`、`QueryPartsCatalog`、`QueryDesigns`、`QueryLaunchSites`）を JSON で送ると、KSD へ中継して応答を返す。応答の `requestId` はプログラムが付けたもの。失敗は `{ "messageType": "Error", "requestId": "...", "reason": "..." }`
- `{ "messageType": "Subscribe", "requestId": "...", "rate": 10, "fields": ["gameTime", "altitude"] }` で、選択中の機体の状態を `FlightSample` で送り続ける（最大20回/秒、`rate` 0 で止める。`fields` を省けば全部）。列名は飛行記録の samples.csv と同じ
- プログラムがすべて切れたら、外部からの入力をすべて0に戻す
- ブラウザ上のページからは、`Origin` が localhost のものだけつなげる

---

## MCP サーバ

`http://localhost:8080/mcp` で MCP サーバ（Streamable HTTP）として動く。Claude Code などの MCP クライアントから、KSD の飛行記録を読み、時間・選択・自動操縦を操作できる。

Claude Code に登録する例:

```bash
claude mcp add --transport http keplerian-telemetry http://localhost:8080/mcp
```

| ツール | 引数 | 内容 |
|---|---|---|
| `list_objects` | なし | KSD のオブジェクト一覧（id・名前・種別・親）、選択中の ID、ゲーム内時刻 |
| `get_flight_state` | なし | `GET /api/flight-state` と同じ |
| `get_flight_events` | `seconds` | `GET /api/flight-events` と同じ |
| `save_flight_record` | `seconds` | `POST /api/flight-record` と同じ。返されたフォルダのファイルをクライアントが読む |
| `get_orbit` | `objectId`（省略可） | `GET /api/control/orbit` と同じ |
| `select_object` | `objectId`, `control` | `POST /api/control/select` と同じ |
| `set_time_ratio` | `ratio` | `POST /api/control/time-ratio` と同じ |
| `time_skip` | `target`, `seconds`, `timeout` | `POST /api/control/time-skip` と同じ |
| `wait` | `seconds`, `events`, `timeout` | `POST /api/control/wait` と同じ |
| `start_auto_launch` | `parameters`, `control` | `POST /api/control/auto-launch` と同じ |
| `get_launch_parameters` | なし | `GET /api/control/launch-parameters` と同じ |
| `stage` | なし | `POST /api/control/stage` と同じ |
| `set_sas` | `mode`, `horizontal` | `POST /api/control/sas` と同じ |
| `set_auto_pilot` | `enable` | `POST /api/control/auto-pilot` と同じ |
| `add_maneuver` | `executeTime` / `timeFromNow`, `prograde`, `normal`, `zenith` | `POST /api/control/maneuvers` と同じ |
| `list_maneuvers` | なし | `GET /api/control/maneuvers` と同じ |
| `execute_maneuver` | `enable` | `POST /api/control/maneuvers/execute` と同じ |
| `set_throttle` | `value`, `duration` | `POST /api/control/throttle` と同じ（`duration` は必須） |
| `set_rotation` | `pitch`, `yaw`, `roll`, `duration` | `POST /api/control/rotation` と同じ（`duration` は必須） |
| `set_translation` | `x`, `y`, `z`, `duration` | `POST /api/control/translation` と同じ（`duration` は必須） |
| `release_inputs` | なし | `POST /api/control/release-inputs` と同じ |
| `list_parts` | `kind` | `GET /api/control/parts` と同じ |
| `list_designs` | `kind` | `GET /api/control/designs` と同じ |
| `save_design` | `name`, `description`, `kind`, `stages` | `POST /api/control/designs` と同じ |
| `list_launch_sites` | なし | `GET /api/control/launch-sites` と同じ |
| `launch` | `rocket`, `payload`, `launchSite`, `name`, `payloadName`, `launchType`, `parameters` | `POST /api/control/launch` と同じ |
| `delete_maneuver` | なし | `DELETE /api/control/maneuvers` と同じ |

- ファイルはサーバの PC に書かれるので、MCP クライアントが同じ PC で動いていればそのまま読める
- 指令が受け付けられなかったときや KSD の応答が無いときは、ツールの結果を `isError: true` にして理由を返す
- ブラウザ上のページから叩かれないよう、`Origin` が localhost 以外の要求は 403 にする

---

## データモデル

### Vector3

| フィールド | 型 | 説明 |
|---|---|---|
| `x` | double | X 成分 |
| `y` | double | Y 成分 |
| `z` | double | Z 成分 |

### CartesianElements

| フィールド | 型 | 説明 |
|---|---|---|
| `pos` | Vector3 | 位置（メートル）。太陽系の座標原点からの絶対座標 |
| `vel` | Vector3 | 親天体に対する相対速度（m/s）。座標軸は `pos` と同じ |

### KeplerianElements

| フィールド | 型 | 説明 |
|---|---|---|
| `ep` | long | エポック（Unix 秒） |
| `a` | double | 長半径（メートル） |
| `e` | double | 離心率（0〜1） |
| `i` | double | 軌道傾斜角（度） |
| `raan` | double | 昇交点赤経（度） |
| `argp` | double | 近点引数（度） |
| `ma` | double | 平均近点角（度） |

### TelemetryResponse（REST レスポンス）

| フィールド | 型 | 説明 |
|---|---|---|
| `currentTime` | Long | 現在のシミュレーション時刻（Unix 秒） |
| `selectedId` | Long \| null | KSD で選択中のオブジェクト ID。未選択なら `null` |
| `objects` | SpaceObject[] | 全オブジェクトの配列 |

### SpaceObject

| フィールド | 型 | 説明 |
|---|---|---|
| `id` | long | 固有 ID |
| `name` | string | オブジェクト名 |
| `type` | string | 種別 |
| `parentId` | Long \| null | 親オブジェクト ID |
| `radius` | Double \| null | 天体の半径（メートル） |
| `cart` | CartesianElements | 直交座標要素 |
| `kep` | KeplerianElements | ケプラー要素 |
| `orbitRev` | number \| null | 軌道線の版。未受信なら `null` |
| `orbitLegs` | OrbitLeg[] | 軌道線。`?orbits=true` のときだけ含まれる |

### OrbitLeg

軌道線の1区間。SOI（作用圏）の遷移を含む軌道では、遷移ごとに別のレッグになる。

| フィールド | 型 | 説明 |
|---|---|---|
| `parentId` | number | このレッグの親天体 ID（オブジェクト自身の `parentId` と異なることがある） |
| `segments` | number[][][] | 途切れずに結ぶ点列 `[[x, y, z], ...]` の配列。点は親天体の `pos` からの相対位置（メートル、1m 単位に丸め済み、座標軸は `pos` と同じ） |

### 軌道線の描き方

各 `segments` の点列を、`parentId` の天体の `pos` を足して折れ線（閉じない）で結ぶ。
KSD 本体の描画と同じ線になり、オブジェクトの `pos` はこの線上に乗る。

- 点にはKSD 側で必要な座標変換（親天体の赤道傾斜、打ち上げ・弾道飛行中の対地座標系表示など）が適用済み
- 楕円軌道は始点と終点が同じ点なので、閉じた線になる
- 親天体が受信データに無い場合、`parentId` が `0`（太陽系共通重心）なら原点とみなす
- `pos` と同様、座標系は Unreal Engine の左手系（Z が上）
