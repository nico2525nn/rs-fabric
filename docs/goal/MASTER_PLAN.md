# RS-Fabric — Ultra-Long Goal Master Plan

> **対象**: `nico2525nn/rs-fabric` / Minecraft Java Edition 1.20.1 / Rust-first Adaptive Java Intrusion Runtime  
> **基準点**: `main` commit `672c5d30c30a9efa5a41c5a5832b41658cca9a84`（2026-10-19 JST確認）  
> **位置付け**: Phase 1–12の検証成果を、本番の通常起動・単一ワールド・完全なゲームプレイ・実Fabric Mod互換・測定可能なRust高速化・公開リリースへつなぐ**長期実行計画**。  
> **優先順位**: `PLAN.md`（設計の正本） > 実コードと実測証拠 > 本書 > Goalの一時的な判断。矛盾を発見したら無言で`PLAN.md`を上書きしない。根拠と決定記録を残して解消する。

## 0. Goalの使命と最終定義

RS-Fabricを「Phase 1–12の個別PoC群」から、利用者が普通に起動・停止・再起動できるMinecraft 1.20.1の**実動するAdaptive Rust/Fabricサーバー**へ完成させる。

最終的に以下を**同時に**成立させる。

1. **RUST_ONLY**: 対応が証明されたVanillaワークロードではJVMを起動せず、Rustがサーバーの正本として世界・tick・プレイヤー・永続データを管理する。未実装のVanilla仕様がある場合、それを隠して完成としない。
2. **HYBRID**: 実Fabric Loader/Mixinを必要な時だけ利用し、証明済みのRust安全領域はRustで実行し続ける。イベント・型・オブジェクト・chunk・時点ごとにJava依存の範囲を記録する。実行中の一時的なJava呼び出しと、Java-ownedへ単調昇格するオブジェクトを混同しない。
3. **FULL_JAVA**: 未検証ModpackやRustで意味を保証できない操作を、可能な限り通常のFabric Minecraft Javaサーバーとして動かす。全Modの100%互換を宣言することではない。互換性の担保は実Fabricの挙動が基準。
4. **安全な移行**: HybridでRust処理が継続不能と判定された場合、既存の検証済み境界を用いてquiesce → save/flush → 停止 → Javaへ再起動し、同一worldとプレイヤー状態の保全を実証する。**Rust/Java双方が同一ワールドに同時に書くことは絶対にない**。
5. **実用性**: インストール、設定、起動、診断、停止、アップグレード、障害復旧が実際に可能。実クライアント・複数プレイヤー・複数ワールド/ディメンション・保存・再起動・Modを検証する。
6. **性能**: 互換性だけでなく、比較可能なJava baselineより実際に有利な代表ワークロードを示す。CPU、MSPT、GC、RSS/JVM heap、JNI境界回数、state authorityの割合を再現性ある方法で記録する。Rust採用自体を速度改善の証拠にしない。
7. **品質と公開**: 対応範囲を偽らず、テスト/CI、ソース・依存ライセンス、操作説明、リリースアーティファクト、再現可能な証拠を揃え、公開リリースとして届ける。

**長時間実行が目標ではない。品質条件を満たすまで継続することがGoalである。** 途中の成功は必ず何が証明されたかを限定して記載する。

## 1. 現状の確認済み事実（2026-10-19）

- `PLAN.md`はMinecraft **1.20.1**、Java **17**、Rust/Pumpkin由来world、Fabric Loader/Mixin、Create Fabric **6.0.8.1**を目標とする。UPSTREAM.mdに依存ピンがある。Fabric Loader `0.19.5`、Fabric API `0.92.12+1.20.1`、Valence protocol `763`、Pumpkinピンなど、版を無断で変更しない。Gradle/Loomを動かす**ビルドホストのJava 25+**と実行時Java 17は別。
- `runtime-rust/src/execution_profile.rs`の`StartupMode`は現在`FullJava`のみで、`select_startup_mode()`は無条件に`FullJava`を返す。通常の`--select-launch`はまだ自動Hybrid起動ではない。
- `runtime-rust/src/main.rs`はRust/Valenceのprotocol 763サーバーと、別途埋め込みFabricテスト環境を持つ。既存Phase 4の通信成功は、**統一された単一のMinecraft世界の実証ではない**。
- Phase 8 FはPR #53でLinux固定fixtureのHybrid → save → FullJava → player reconnectの証拠を取得した。一般Modpack、通常selector、OSによる実書込失敗の網羅証拠ではない。GitHub ActionsでのPR #53再実行証拠はない。
- Phase 9: 実Create FabricのFull Java経路でCreative Motor / Shaft、永続化と再起動を検証。**CreateのHybrid実行とは違う**。
- Phase 10: `create:motor`を中心に型・世代付きhandle・chunk contaminationを追跡。**一般的なCreateドメインのscheduler連携ではない**。
- Phase 11: `KineticNetwork.calculateStress()`のRust/JNI候補がend-to-endでJavaより遅かったため本番接続しない判断は正しい。これを無視して再実装・再接続しない。
- Phase 12: Nativeizer/AOTは現時点で本番採用しない。Java bytecode compiler/JVM再実装へ範囲を拡散させない。
- 公開済みリポジトリ。ライセンス、トップレベルREADME、CI、リリース前提をレビューする。確認せず「ある」「ない」と決めつけない。

上記は作業開始時点の基準。実装途中で変化したら`STATUS.md`に最新SHAと事実を記録する。

## 2. 絶対に守る設計・安全原則

1. **単一authority**: あるworld/chunk/entity/stateに対するauthoritative writerはある時点で一つ。RustとJVMを同時に動かしても二重シミュレーション/二重saveを行わない。network player sessionも同一の論理サーバーへ紐付ける。
2. **意味論を優先**: 未知のregistry ID、post-Mixin class/methodのhash不一致、不完全origin snapshot、不明なModの副作用、JNI callback失敗、バージョン相違はNative許可の根拠にしない。明示的かつ監査可能なフォールバックへ。
3. **現実的なRust-first**: JVMを毎回起動する『Pure Rust』は認めない。Rust/JavaのCPU割合、state ownership、JVM residencyを別計測。Javaが必要なModを利用しただけで全処理をJavaにする設計も最終目標としない。ただし証拠がない時のFull Java退避は正しい。
4. **昇格の一方向性**: object/stateのauthorityは勝手にJava → Rustへ戻さない。計測上Java仕事量が減ることと、authority降格は別。降格を可能にするなら将来別の可逆性・parity証明が必要。
5. **Fabricの正しい環境**: 実Fabric Loader、実Mixin、Access Widener、class loader、実Modの初期化・イベントを使う。偽実装やテスト用Javaスタブを『Mod互換』と呼ばない。
6. **JVM再実装禁止**: Mixin、reflection、GC、invokedynamicをRustで一般再実装しようとしない。意味が不明な部分はJava fallbackを設計の一部として使う。
7. **世界データ保全が最優先**: save失敗、crash、タイムアウト、二重起動、破損、部分書き込み、Mod変更時に、失敗を成功に変換しない。既存worldの破壊を伴うテストは絶対に実施しない。
8. **増分で証明**: 各PRは意味が一つ。巨大な機能群をまとめてmergeしない。反証テスト、後方互換性、負例、shutdown/cleanupを必ず含む。
9. **プラットフォームを偽らない**: descriptor-relative world lockやpromotion proofがLinux限定なら、その境界をREADME/コードで明示。Windows/macOSは同等の独立証拠が得られるまで限定対応。
10. **実測で棄却**: Javaより遅い細粒度JNI処理を高速化という理由で採用しない。境界越えの大きなバッチ化、Rust内完結、layout/algorithmの改善を優先。

## 3. 長期間Goal運用の契約

### 3.1 作業開始時

- `main`、`PLAN.md`、`UPSTREAM.md`、最新PR、未マージDraft、既存テスト、利用可能なtoolchain/ディスク/Actions枠を確認する。
- 最初に **ベースラインタグ**（例: `baseline/2026-10-19-phase1-12`、競合時は別名）を打ち、SHA/作成日時と状態を記録。タグ運用ポリシーが不明なら不用意な公開タグを作らず記録だけにする。
- 必ず`docs/goal/`に後述する台帳を作成。初回Goalターンで作業分解・依存グラフ・検証コマンドを確定させる。
- 既存のDraft PR #9/#35/#37/#39等が新しい実装と重複・陳腐化していないか調査。**根拠なしに削除・閉鎖しない**。方針決定を台帳へ。
- root `PLAN.md`は設計正本として保存。改稿の必要があれば変更理由と影響範囲を`DECISIONS.md`に記録、変更を最小限にする。より詳細なタスク計画は`docs/goal/MASTER_PLAN.md`に置く。

### 3.2 必須永続ドキュメント

| ファイル | 内容 / 更新規則 |
|---|---|
| `PLAN.md` | 既存Architectureの正本。重大変更のみ理由・レビュー付きで改稿 |
| `docs/goal/MASTER_PLAN.md` | 本書の最新版。マイルストーン、依存関係、受入基準、scope |
| `docs/goal/STATUS.md` | **常に最新**。UTC/JST時刻、base/head SHA、完了/進行中/ブロック、次の具体的な一手、PR/検証リンク |
| `docs/goal/DECISIONS.md` | 非自明な設計決定のADR。代替案、理由、破壊的影響、戻し方 |
| `docs/goal/VERIFICATION.md` | 各テストのコマンド・環境・実行SHA・出力・合否。fixtureと本番の区別、ログartifactの所在 |
| `docs/goal/COMPATIBILITY.md` | 対象OS/Java/Fabric/Modpack/Vanilla機能と実行モードごとの証明レベル |
| `docs/goal/PERFORMANCE.md` | 固定ベンチ定義、baseline、生測定、統計、profiler、退行条件 |
| `docs/goal/BLOCKERS.md` | 再現方法、最小失敗例、原因仮説、試行回数、選択肢、外部承認待ち |

台帳はドキュメント量を増やすためではなく、**コンテキストが消えても5分以内に正しい再開位置を決められる**ようにするため。コードと重複する細かいメソッド一覧などは作らない。

### 3.3 自律継続・引き継ぎ

- 毎回のセッション開始、Goal reset、コンテキスト圧縮後は**必ず** `PLAN.md` → `docs/goal/MASTER_PLAN.md` → `STATUS.md` → `DECISIONS.md` → 直近PR/CI → git statusの順に再読。
- 作業が一区切りするごと、または1〜2時間ごとに、`STATUS.md`の「今どこ・何をしている・何が証明された・次の1コマンド」を更新し、必要なら小さくcommit。
- `STATUS.md`には完了していない成果を「完了」にしない。レビュー待ち、実機未実施、CI未実施などを必ず明記。
- **Goal継続を停止するのは、最終受入条件が全部揃うか、外部の不可避な承認/障害で安全な自動継続が不能な場合のみ**。後者は詳細なBLOCKERを残し、可能な独立タスクへ移る。無意味な無限再試行は禁止。
- 途中のモデル/エージェント変更は実装品質の証拠にしない。手順や環境に応じて既存ツールを使用。特定モデルの指定禁止。
- 同時sub-agentは**最大2体**。各自に独立worktree・権限・対象領域を与える。主Goalが最終統合・検証責任を持つ。競合するファイルの同時変更禁止。
- 一つの重大失敗につき、原因・修正・再検証を明確化。再現がなく3回以上同じ種類の試行を繰り返したら戦略再検討。検証コマンドを短絡させて緑にすることは禁止。

### 3.4 Git/PR規律

- `main`への直接コミット・force push禁止。すべて専用feature branch + worktree。PR作成は未完成でも可能だが**Draft**、mergeは全ゲート通過後だけ。
- 各PRは「なぜ必要か・前提・変更・リスク・負例・検証・戻し方・PLAN整合」を記載。production経路変更とfixture修正を可能なら分ける。
- 実装→集中テスト→独立厳格レビュー（少なくとも構造・競合/生存期間・例外経路・世界データ保全・測定・最小性）→修正→最終head再テスト→merge。
- レビューの『8/10』等は参考にすぎない。blockerの残存ゼロと**そのheadでの実テスト**を優先。
- マージ後にはmain上で統合スモークを回し、`STATUS.md`を更新。古い成功ログを新しいheadに転用しない。
- GitHub Actions時間が少ない場合、ローカルで相当するテストを実行し証拠を残す。ただしCI未実行を緑と書かない。公開リリース前に選定したCIを実走させる。

## 4. Critical Path — 依存関係と実装順

```text
M0 Baseline/リスク台帳/検証環境固定
 ├── M1 FULL_JAVA通常起動の基盤品質と配布可能な起動方法
 ├── M2 Vanilla 1.20.1実クライアント整合性・Rust経路のギャップ測定
 └── M3 唯一のAuthority・World/Player/Tick/Networkの統合契約
             │
             ├── M4 Production Runtime Selector (FullJava by default)
             │        │
             │        ├── M5 RUST_ONLY実Vanilla経路の段階的完成
             │        └── M6 HYBRID verified admissionと実イベント・world統合
             │                  │
             │                  └── M7 Production Promotion/Crash Recovery
             │
             └── M8 実Fabric Mod / Create互換マトリクス ──┐
                                                            │
                         M9 計測/最適化 ────────────────────┤
                                                            ▼
                         M10 長時間運用/CI/クロスOS境界
                                                            │
                                                            ▼
                         M11 パッケージ/ドキュメント/RC
                                                            │
                                                            ▼
                         M12 v1.0 受入監査・公開リリース
```

独立可能なM2、CI雛形、ドキュメントなどは並行化可能。M3なしでM6を『統合済』としない。M8のCreate FULL_JAVA証明を、Create HYBRID証明に流用しない。

## M0 — 現状監査・テスト基盤の固定（最初の必須PR）

**作業**: 既存コード、`PLAN.md`、全Phaseのテスト、`world_authority`、`execution_profile`、`runtime_guard`、`java_bridge`、起動API、`scripts/`、`.github/workflows/`、公開ライセンス/配布リスクを整理。現状の正直な能力表を作る。作業環境のディスク、JDK17/JDK25、Gradle、Cargo、Cache rootを確定。CI最小ジョブを追加（format/lint/unit/build、Linux smoke selectionの縮小版）。

**テスト**: 既存Rust各feature、Gradle test/build、phase1/4/8/9/10/11、promotionを実行可能な範囲でベースライン化。実行不能なら理由を書く。生ログはgitに巨大サイズで入れず、artifactや再取得可能な外部保存と要約を残す。

**Exit**: 現行main SHA、何が本番経路で何がfixtureか、未検証箇所、CIの状態、依存品のhashと起動方法が明確。既存PRの整理方針が決まる。まだFeature実装へ走らない。

## M1 — FULL_JAVA経路を普通に使える状態へ

**理由**: Full Javaが確実に動かなければすべての安全なfallbackが破綻する。先に安全網を製品レベルにする。

**作業**:

- `--select-launch`をdev/fixture依存から独立した配布/起動パスへ整理。Fabric Loader、Minecraft本体、API/Mod jarのピンと検証、正しいJava17 runtime、eula・settings・world selectionの扱いを明示する。
- game directory、mods、world root、readiness、port bind、player identity、終了コード、ログ、保存、SIGINT/SIGTERM、再起動を検証。`eula.txt`を実ユーザー環境で勝手に承認しない。fixtureのテスト用EULAは隔離。
- 世界データのatomicity、fsync/flush、ロック再取得、二重起動拒否、起動中失敗、worker死亡、ハングしたshutdown、再起動、プロセスツリー回収を証明。
- 大きなModpack/長いパス/Windows差異/破損jarを安全に扱う。無断で削除・補修・上書きしない。

**Exit**: 未知ModpackはFull Javaで**既存Fabric互換の範囲**に退避。実クライアントが接続し、ワールドに操作し、保存・停止・再起動・再接続できる。実ユーザーのworldに書かない隔離環境とテストWorldで3回以上再現。安全な失敗は閉じる。

## M2 — Vanilla/Protocol 763/ワールド整合性ギャップを完全に可視化

**理由**: 現在のRust pathはProtocol 763 login/基本chunk生成等が中心であり、Minecraft 1.20.1の完全なVanilla server機能を意味しない。

**作業**:

- Java 1.20.1 Fabric baselineとRS-Fabric RUST_ONLY候補を同一シード、同一操作で比較する**機能マトリクス**を作る。
- Network: status, login, compression, encryption/online authentication, disconnect/reconnect, keepalive, game states, player inventory, block update, entities, dimension travel, packets境界（coalesced/fragmented/invalid/late）。
- World: block registry、block state、生成とチャンク境界、block/fluid tick、redstone、lighting、biomes、block entities、structures、save/load、seed、playerdata、level.dat、scoreboards、commands、advancements。
- Gameplay: place/break、interaction、entity movement/collision、damage、AI、pathfinding、inventory/crafting、respawn/portal、permissions、複数プレイヤーでの整合性。
- 既存Pumpkin 1.21.1のworld stateとValence 1.20.1レジストリ変換は未知stateを捨てない。**バージョンの異なるレジストリを安易に自動一致扱いしない。** ネイティブVanilla機能が未実装なら確実に検出してmode選択へ反映。

**Exit**: Vanilla featureごとに`PASS_NATIVE` / `PASS_JAVA` / `UNPROVEN` / `UNSUPPORTED`が存在し、最小の実Minecraftテストが再現可能。単なるlogin成功をVanilla完了と主張しない。

## M3 — 唯一のWorld AuthorityとRust/Java統合実行モデル（最重要）

**理由**: 「Rustネットワークでplayerが見た世界」と「Fabric JVMでModが変更した世界」が別物ならHybridではない。既存のauthority lockとJNI stable handlesを実ゲームプレイへつなぐ。

**作業**:

- ワールドの正本・tickの正本・player sessionの正本を**各モードで明示**。Modeごとにsingle writerと所有権移動の表・図を作成。Linux world descriptor leaseの契約は維持。
- Rust world state（Block/Chunk/Entity/BlockEntity/Player/Inventory/Dimension）とJavaの実`MinecraftServer` / `ServerWorld`が共有する識別子・更新順序・callback粒度・commit boundary・save boundaryを定義。単なるコピー/二重インスタンスを禁止。
- cross-language messagingはversionedでbounded、backpressureを持ち、idempotency key / sequence / epoch / generationを利用。型不一致・stale handle・off-thread JNI・再接続・途中失敗で状態を汚染しない。
- 実tickではNative eligible domainだけRustが適用し、Java-owned domainはJavaでシミュレーション。owner thread順序・mod callback順序・vanilla consistencyを守る。`tick.rs`の50ms clockと実Fabric tickが二重進行しないようにする。
- chunk streaming、world save、player I/Oの真のauthoritative pathを一つにする。bridgeが読み出すworld stateはリアルであり、テスト用マーカーではない。
- Minecraft clientを実接続し、Fabric Modイベントが変更したblock/inventory/stateを同クライアントが直ちに観測し、Rust側のsnapshot・保存内容と一致することを検証。

**Exit**: Hybridで一つのworld authority、単一tick、単一player sessionが証明される。Fabricが変更した世界をRustネットワーク接続のplayerが観測/操作/保存/再読み込み可能。二重writer、重複tick、event reorder、死んだhandleがゼロ。失敗注入でもワールドを破損しない。

## M4 — Production Runtime Selectorと正確な対応判定

**現状の障害**: `StartupMode`に`FullJava`しかなく、`select_startup_mode()`が無条件でFullJavaを返す。これはテスト限定のpromotionとは別。

**作業**:

- `RUST_ONLY` / `HYBRID` / `FULL_JAVA`という選択モデルを実装。選択理由コード・fingerprint・許可された領域・禁止された領域・fallback理由・人間可読表示を作る。
- fingerprint: Minecraft/Fabric/Java/OS/Modpack原本hash、依存関係、Config/registry、post-Mixin bytecode+origin（観測可能な範囲）、native runtime build identity。検証されないパスは許可条件としない。
- RUST_ONLYはModゼロ**かつ必要なVanilla機能が証明された構成のみ**。Modを見つけたら即Hybridと決めるのではなく、完全証明済みのtype/event/behavior policyで選ぶ。未知はFullJava。
- 選択の結果をログだけでなくユーザーへ`--explain-plan`等のread-only診断で表示し、何がNative eligibilityを阻害したか特定できるようにする。dry-runはworld lease claimやmodpackの破壊的変更を行わない。
- 動的Mod/Config/Mixin変更を検出した場合は無条件継続せず安全なprovision/restartへ。署名やhashの不一致を無視しない。

**Exit**: 通常起動で3経路のうち証明済みの経路だけ選択でき、未知modは必ず安全側。意図的なhash/config改変・偽origin・未知Mixin/loaderではnativeを許可しない。1回の再起動前後で正しいモード理由が残る。

## M5 — RUST_ONLYでVanilla 1.20.1サーバーを段階的に完成

**作業**: M2マトリクスの赤をユーザー操作の重要度・正しさに基づき順次実装。単なるtick/Chunkでなく、player lifecycle、block/item interaction、world persistence、physics、entity、commands、dimension、network等をJavaとの差分テストで確認。最小単位PRで進める。Pumpkin由来コンポーネントの能力を正しく評価し、必要ならピン固定/adapterを変更。ただし既存1.20.1 protocolとの意味の不一致を回避。

**重要**: すべてのVanilla機能を一挙に実装可能と仮定しない。互換性の厳密な目標・範囲・既知不足は`COMPATIBILITY.md`に掲載。ゲームプレイの主要部が未実装なら『RUST_ONLY v1.0完全版』とはしない。証明できないVanilla gameplayが残る場合は一般ユーザーの通常起動でRustを選択しない。

**Exit**: リリース対応を宣言するVanilla 1.20.1の操作群を、実クライアント・保存/再起動・複数人で一通り検証。JVM residency = OFFをプロセス/メモリ/child process evidenceで確認。実ワールドtickはRust authority。

## M6 — HYBRIDをfixtureから実ゲーム処理へ統合

**作業**:

- Phase 4 event interest、Phase 5 Type ownership、Phase 6 handles、Phase 7 contamination、Phase 8 runtime guard、Phase 10 Create spatial trackingを実プレイに組み込む。
- Modが追加するregistry/recipe/commandなど起動時限定の変更を、許可された形式でRustへ反映。実行時callback、Minecraft Java object、post-Mixin stateが必要なものだけJavaへ。
- block/entity/typeごとのJava-owned判定と、chunk/domain contaminationの境界を**実schedulerのdispatch**に結び付ける。Create motorのみの例から、登録された任意のexact typeへ一般化。未知typeをRust-ownedと推測しない。
- loader/class originに基づく安全なauthorization。単に『Mod名を知っている』でRust実行許可を与えない。適用可能なmodpack fingerprintや規約を限定。
- JNI回数・バッチ粒度・デッドロック/再入/JVM safepoint・チャンク境界を計測して最小化する。多くの細粒度callbackに最適化を託さない。
- CreateのKineticNetworkとcontraptionは、セマンティクスが保証されるまではJava-ownedで良い。Rustは周辺の独立したnative domainを使い続けることを証明する。

**Exit**: 実クライアント経由のplayer操作でNative domainとJava domainが同じworld内で共存。イベントを止めるとJava CPU仕事量が減り、Rust独立domainは正しく回る。既存のCreate FULL_JAVA smokeではなく、**HYBRIDでのJava island + Rust処理の同居を実証**する。

## M7 — Runtime requirement検出 → Production Full Java promotion

**作業**:

- PR #53の固定Linux promotion fixtureを再利用し、通常のM4 selector・M3 world authorityへ接続する。専用`--phase8-promotion-smoke`無しで検証できるproduction経路にする。
- 実Mod/実generated-class/実Mixin変更から来たauthentic runtime requirementによるpromotionを証明。合法なsequenceとsource receiptを明示。
- 保存中エラー、容量不足、権限拒否、SIGKILL、部分書き込み、再起動中JVM crash、timeout、ポート占有、profile不一致、world lock競合に対して**データ損失なし or 確実なfail closed**。人工的な『証拠を拒否した』だけのテストとOS実書込失敗を分けて検証する。
- 同じworld inode/永続player identityと再接続、二重起動拒否。失敗したpromotionを成功として再試行しない。quarantine状態の回復・診断を設計。
- Linux以外は証拠不足のままpromotionを解禁しない。通常起動FullJavaは別ルートで維持。

**Exit**: Linuxの一般化された**少なくとも2種の相異なる許可済み実Mod**で、通常起動のHybrid→FullJava自動昇格を3連続成功。実save失敗注入、クラッシュ/タイムアウト注入、再接続/永続世界をテスト。FullJavaを先行選択する未知Modpackも安全。

## M8 — Fabric/Modpack/Createの互換性マトリクス

**作業**:

- 実際の配布Modpackは権利・ライセンスを尊重して取得、hashを記録し、再現可能なfixtureを用意。可能なら再配布禁止jarをrepoへcommitしない。
- 層を分ける: A）no Mods/Rust eligible、B）起動時のみMod、C）Fabric API event、D）Mixin/BlockEntity、E）Create+少数addon、F）unknown complex modpack/FULL_JAVA。
- Mod load order、classloader、resources、custom registry、recipe、command、worldgen、entity、chunk、block interactions、playerdata、dimension、saved NBT、Mod追加/削除/更新の変化をテスト。
- Createはmotor/shaftの動作だけでなく、Kinetic network、speed/stress、rotational link、contraption、world unload/reload、複数chunk、simulated factory、addon Mixin/破壊的変更を順次検証。各領域がNative/Hybrid/FullJavaのどれで合格したか記録。
- 『任意ModpackでHYBRID』を完成条件にしない。未知や性能悪化のあるModは正直にFULL_JAVAへ。**FullJava互換が通常Fabricの互換性を大きく下回らないこと**を確認する。

**Exit**: 代表Modセットをversion/hash付きで公開し、少なくともFullJava fallbackでは通常Fabric同等の重要動作を確認。対応を宣言するHybridモデルはM3/M6と一致する実ゲームワークロードで証明。

## M9 — 観測性・再現ベンチ・実測による性能最適化

**作業**:

- 3系統のbaseline: Java 17 Minecraft/Fabric Vanilla、同じModを入れたFabric、RS-Fabric FullJava（wrapper追加オーバーヘッド）。native/hybridと同一world seed、view distance、player数、JVM/GC、Mod、hardwareで比較。
- ワークロード: ①spawn/生成/探索、②no-op/軽量Mod、③通常ワールドでプレイヤー操作、④Create idle、⑤Create motor network、⑥Create大規模factory、⑦保存・再起動。Javaが不可避な経路は速さを無理に目標にしない。
- 計測値: tps、MSPT p50/p95/p99、CPU time総量とRust/Java/bridge内訳、RSS/heap peak、allocation/GC pause、JNI calls/latency、native vs Java object/chunk/state coverage、chunk/IO throughput、起動/ウォームアップ時間。
- warmup/測定回数/外れ値定義を事前固定。最低3独立run、条件変化を明示。`release` buildを用いる。サーバーが正常に動くこととベンチログの整合を照合。
- Java側の計算をJNIへ移して逆に遅くする設計を禁止。Phase 11の`calculateStress()`不採用を維持。代わりに、Rust側で完結する大きなworld/chunk/entity/physics単位やアルゴリズム・データ配置・Bridge batchingを優先。
- 代表的なRust eligibleワークロードで、**Java/Fabric基準に対するp95 MSPTの20%以上改善**を当面の目標にする。ただし条件・反証・改善不可の理由を記録し、未達なら『速度改善完成』と主張しない。FullJava/Java-ownedが主体のCreateワークロードは互換性・オーバーヘッドの抑制を目的に別測定。

**Exit**: 公開可能なraw measurementと統計があり、Rust eligible workloadで意味ある改善を検証。性能退行アラームが機能し、native coverageの数値が実際のCPU計測と混同されない。

## M10 — 安定性/セキュリティ/CI/長時間稼働

**作業**:

- 単体→統合→実Minecraft→fail-injection→soakのピラミッドを作る。定常CIはfmt + Rust/Linux/Java test + 小smoke、重いJava integrationは手動/夜間、RCは全マトリクス実行。
- Linux releaseを最初の対象にする。macOS/Windowsではビルド/FullJava互換を別に証明し、Linux固有のdescriptor race proofと同等でない機能は利用不可にする。
- 1/4/16人、様々なrender/view distance、World unload/load、chunk生成、実操作、GC、強制停止、host reboot、ディスク満杯、権限/ACL、遅延ネットワーク、クラッシュ後再開を検証。
- **24時間連続稼働**（候補release）、**72時間連続稼働**（v1.0最終候補の少なくとも1代表構成）を目標にする。テスト中データの不正書換・重複world owner・永続world劣化は許容ゼロ。
- 単純なp95低下ではなく、tick stall/deadlock、queue増大、JNI global ref leak、fd/thread/process leak、player identity混乱、save lossを監視。
- 認証/online-modeをdefaultに保ち、offline-modeはローカル閉域テスト限定。path traversal/symlink、Mod/Config tampering、悪意ある長い入力、world identity・Modpack hash/acceptanceの境界を重点レビュー。

**Exit**: RC相当headで指定CI・統合・soakが合格。失敗は実際のログ・再現手順・修正PRに対応し、残存blockerゼロ。

## M11 — ユーザー導入可能なDistributionと公開ドキュメント

**作業**:

- リポジトリroot READMEを整備: 何が動く/動かない、Rust-only/Hybrid/FullJavaの現在の条件、ハード要件/対象OS、Java17/Gradle25の区別、手順、スクリーンショット不要、トラブルシュート、パフォーマンス、既知制限。
- LICENSE選定と上流/Mod/MCの配布・商標条件をレビュー。ユーザー承認なしにライセンスを勝手に決めない。配布できないjarやEULA承認済みのファイルは同梱しない。
- end-userの起動手順は**Gradle/Loomの開発用runServerに依存しない**方式にする。Rustバイナリ、必要なagent/JAR、Modpackの参照パス、Java17探索、設定例をversionedに固定し、各artifactのhash/manifestを載せる。
- CLI: 設定検証/dry-run/起動/停止/ログ/診断/exit codes、必要なら実用的なサービス運用例。初回起動でworldを勝手に変更しない。
- 対応Modpack・既知不具合・Fallback例・world migration policyを公開。バグ報告テンプレートにOS, JDK, fingerprint, anonymized logs, repro, world backup確認を必須化。

**Exit**: 開発環境のない**クリーンなLinuxマシン**でREADMEに従うだけでインストール→実クライアント接続→Minecraftプレイ→save→shutdown→restartまで成功。ビルドと配布を再現可能。

## M12 — Release Candidate監査 → v1.0

**RC凍結**: すべての機能をfreezeし、修正はblockerだけ。最終SHA/Modpack hash/toolchain版/ビルドartifactを固定。

**受入判定**（全部「証拠あり」でなければ未完了）:

- [ ] `main`から、文書に従ってビルド/配布できる（署名・SHA・依存ライセンスが正しい）。
- [ ] 実エンドユーザー向けの通常起動でFULL_JAVAが安全に動き、Modpackと保存worldが失われない。
- [ ] `RUST_ONLY`がサポート宣言したVanilla機能をJVMなしで実行、実クライアント・複数人・永続データを検証。
- [ ] `HYBRID`が**単一world/tick/player authority**のもとでRust/Javaのdomain共存を本物のFabric/Mixinで証明。
- [ ] 通常のRuntime SelectorがRust/Hybridを誤選択せず、未知・不正ModpackがFULL_JAVAへ安全に戻る。
- [ ] 通常経路の自動promotionが許可済み構成で実動作し、保存失敗/プロセス故障/復旧の負例も証明。
- [ ] Fabric API・Create等の互換性表で「どのモードで何ができるか」が証拠付き。
- [ ] 代表Rust eligible workloadで再現可能な高速化を確認。Javaベースより遅い不採用候補を誤って有効化していない。
- [ ] RC headそのものに対して全指定テスト、実Minecraft、24h/72h soak、ネガティブケースが合格。
- [ ] README/ライセンス/導入・障害復旧方法/既知制限/リリースアーティファクトが揃う。
- [ ] 未解決の世界破損・二重writer・認証突破・保存失敗の黙殺・無限デッドロックなど重大blockerがゼロ。
- [ ] 独立厳格レビュー済み、レビュー対象SHAと公開artifactのSHAが一致する。

**重要**: M5/M6/M7が一つでも「fixtureのみ」ならv1.0として完了宣言しない。代わりにhonestなAlpha/Beta releaseとして範囲を限定して公開してよいが、**Goalの完了とは別**。ユーザーが許可しない限りスコープを縮小して勝手に「完成」に変更しない。

## 5. テスト設計と信頼レベル

| レベル | 証拠の意味 | 具体例 | 公表可能な表現 |
|---|---|---|---|
| E0 | 型/静的のみ | cargo check, compile, lint | 「コンパイル確認」 |
| E1 | 単体・純粋関数 | mode decision, handle generation, serialization | 「ユニット検証」 |
| E2 | JVM/Protocol契約 | mock/fixtureでJNI callback, packet | 「境界契約確認」 |
| E3 | 実Minecraft + Fabric | 本物のJava17 serverとクライアント接続 | 「この固定fixtureで実動作」 |
| E4 | 複数Mod/保存/クラッシュ | controlled modpackとfault injection | 「この構成群で互換性証拠」 |
| E5 | 本番経路 + 長時間 | 普通の起動方法、24/72h、複数player | 「公開対応範囲で運用検証」 |

1レベルの証拠を上位の証拠と言い換えない。PoCの成功をproduction integrationに流用しない。CIジョブがskip/cancelだった場合は明記。

**追加するべき代表テスト**:

- モード選択契約: zero/one/several mods、未知hash、既知/未知Mixin、Mod追加/削除、origin mismatch、config revision、JDK/OS mismatch。
- Single-writer property: Rust write vs Java write交錯、world double-open、player session転送、stale event、遅延ACK、IPC損失、crash/restart。
- JNI boundaries: server thread confinement、reentrant callback、global ref lifetime、class loader unload、generated class admission、definition lease、return value parity。
- Real world: 2種以上のdimension、save/quiesce/crash、playerdata、container inventory、chunk contamination、block tick/event ordering。
- Security: symlink/world path traversal、untrusted config、late classpath URL、world fingerprint change、EULA／offline auth switch、permission failure。
- Create: recipe load、motor/shaft、network回転、chunk跨ぎ、contraption実動作、world reload、known addon Mixin、未知addon fallback。

**ローカル既存コマンド起点**（存在を再確認してから利用）:

```bash
cargo test --locked -p rs-fabric-runtime
cargo test --locked --features jvm-callback -p rs-fabric-runtime
cargo fmt --all -- --check
python3 scripts/phase1-smoke.py
python3 scripts/phase4-smoke.py --include-phase8-runtime-guard
python3 scripts/phase9-create-smoke.py
python3 scripts/phase10-create-spatial-smoke.py
python3 scripts/phase8-promotion-smoke.py
```

上記は概念上のテスト集合。各scriptの引数・前提/Java toolchain/cache・ローカルport・起動サーバーはREADMEと`--help`を先に確認。Java17、Gradle host JDK25、persistent cacheに十分な容量があるようにする。これらだけを走らせてM3～M12達成とみなさない。

## 6. 本番運用の重要な判断ゲート（ADRs）

**A. 実行トポロジー**: Embedded JVMか隔離プロセスかを決める時は、性能より単一authority・classloader・crash isolation・thread規則を優先。必要ならRustネットワークとJava runtimeを接続するadapterを導入してよいが、『両方の独立ワールド』は不採用。状態/通信境界に意味論の明確な契約が必要。

**B. Nativeization適格性**: (1)既知のpost-Mixin identity、(2)Java意味論のparity、(3)適切なthread/safepoint、(4)単一state owner、(5)性能メリット、(6)fallback経路がすべて成立する候補のみ本番有効化。

**C. Rust Vanilla不足**: unimplemented gameplayがある間は該当ワークロードをRust eligibleとしない。既存の限定Rust protocol PoCを、一般的なVanilla serverとして公開しない。

**D. Unknown Fabric**: 原則FULL_JAVA。ユーザーが実験的Hybridを強制するオプションを作る場合でも、通常の安全なselectorとは別、警告とworld backup要件を明記。worldを破損させる抜け道にしない。

**E. Goalと現実**: 数日/数週間という日数自体は制限しないが、時間が足りなくても検証を省略しない。エージェントが権限を持たないOS実機、ライセンス判断、実ユーザーEULA、秘密情報、外部公開操作は勝手に代行せずユーザーの確認待ちblockerとして明示。

## 7. 高頻度の厳格レビュー項目

各PRで最低限以下を確認する。必要に応じて同じsub-agentを異なるroleで使い回し、同時実行2体まで。

1. **本質・原因**: 目先のエラー回避ではなく、契約違反の根本を修正したか。
2. **Architecture整合**: `PLAN.md`のRust-first / domain / single-authority / fallbackを守っているか。
3. **正しさ**: Version/registry/JVM/classloader/Mixin/world semantics/プレイヤー状態が一致するか。
4. **並行・lifecycle**: shutdown、drop、lock、lease、reentrancy、stale callback、fault injectionで破綻しないか。
5. **最小性/保守性**: 過剰抽象・コード重複・大規模再設計・無関係変更がないか。
6. **性能と証拠**: 仮定で『高速』と主張せず、正しいhead・release build・正しいbaseline・実テスト結果があるか。
7. **セキュリティ/配布**: 認証、world data、Mod licenses、path race、EULA等の違反がないか。
8. **失敗時挙動**: 安全側fallbackと可観測なエラー、修復/rollback手順があるか。

`root cause unresolved`、`world corruption possible`、`false production claim`、`hardcoded fixture identity in normal path`はスコアに関係なくmerge不可。

## 8. 詰まったときの復旧・縮退・優先度

- 失敗を再現 → ログ、SHA、Mod hash、OS、JDK、実行mode、world seed/backup、最後の有効な状態を固定 → 最小失敗ケース → root-cause仮説 → 反証テスト → 修正PR。
- 巨大な実装が詰まれば、プロトコル、world authority、selector、Fabric integration、test harnessなど機能単位に分割する。**仕様を勝手に緩めない**。
- 既存のPhase 8 Fの固定成功から一般化できない場合、FullJava先行選択を安全網として維持しながら段階的にテスト範囲を広げる。未証明Hybridを強制解禁しない。
- ハードウェア・実Modやライセンス・Actions quotaなど外部理由で進められない項目は、他のMの独立作業へ。全作業が詰まったら、`BLOCKERS.md`の具体的な1〜3件の選択肢だけをユーザーへ提示する。
- 「テストが通らない→テストを弱める」「遅い→計測を外す」「Modが壊れる→検出コードを削除する」「worldロックが面倒→無効化する」は禁止。

## 9. ステータス書式（毎回更新）

```markdown
# RS-Fabric Goal Status
Updated: YYYY-MM-DDTHH:MM:SSZ
Base main SHA: ...
Working branch / worktree: ...
Current milestone: M...
Last verified merge: PR #... @ SHA ...

## What is proved (exact scope / environment)
- [E3] ...

## What is NOT proved
- ...

## In progress
- ...

## Blockers / risks
- ...

## Tests on current head
- command / result / log URL or artifact / OS / JDK / timestamp

## Next three executable actions
1. ...
2. ...
3. ...

## Recovery notes
- Last command/known failing scenario; safe cleanup/retry instruction.
```

**コミット/マージ直後は必ずhead SHAとテスト証拠を更新**。古いログを現在の修正の合格記録に流用しない。

## 10. 引き継ぎ用の1分要約（Goal reset直後に読む）

- 「本物のFabric互換性を残したRust-first Minecraft 1.20.1 server」がゴール。
- `PLAN.md`を設計正本とし、Rootを勝手に再設計しない。
- 今の出発点は`672c5d30`。通常`--select-launch`はFULL_JAVA固定、Phase 8 promotionはLinux固定fixture、Create FULL_JAVAは実証済み、Native Create stressはJavaより遅く不採用。
- 最初はM0 → M1/M2 → **M3 single-authority integration** → M4 selector → M5 Native Vanilla → M6 Hybrid → M7 promotion → M8 Create → M9 perf → M10 soak → M11 docs/package → M12 v1.0。
- ブランチ/worktree分離、sub-agent最大2、PR未完成はDraft、証拠がないmerge不可、main直コミットなし。
- リセット後は`docs/goal/STATUS.md`を見て**次の具体的な一手**から続ける。
- 最後まで完了したと宣言できるのは、M12のすべてのチェックがRCと同じheadで満たされた時だけ。

## 11. 終了報告の必須内容

Goal終了時は成果を1枚の結果表にまとめる。

- バージョンと実際のgit tag / SHA / downloadable release artifact。
- `RUST_ONLY / HYBRID / FULL_JAVA`各modeの**実際の通常起動での対応範囲**。
- Vanilla機能、Fabric Loader/API、Create、addonの実動作マトリクスと明確な未対応範囲。
- どの実クライアント・実Mod・ワールド保存・player reconnect・OS・Java/Fabric版で合格したか。
- 24h/72hなどのsoak、性能比較の生証拠、テスト/CIの状態。
- 未解決Issueや残余リスク、再現手順、退避/復旧手順。
- 最終独立レビュー結果、`PLAN.md`との整合性、世界データ保全の証明。

**終了のために事実を盛らないこと。最終成果物を使える人が、何が安全に使えて何が使えないか判断できることが完成の条件。**
