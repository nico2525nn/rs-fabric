# Minecraft 1.20.1 Adaptive Rust Fabric Runtime

## Rust 100%を基準に、Fabric Modが必要とするJava実行領域だけを動的に拡張するMinecraft Runtime

**Target:** Minecraft Java Edition 1.20.1<br>
**Native runtime:** Rust / Pumpkin-derived<br>
**Compatibility target:** Fabric Loader / Fabric API / Mixin / arbitrary Fabric Mods<br>
**Flagship compatibility target:** Create Fabric 6.0.8.x + Create Addons<br>
**Java runtime:** Java 17 / HotSpot<br>
**Core concept:** Adaptive Java Intrusion<br>
**Default state:** Rust 100%<br>
**Worst-case fallback:** Java-dominant execution

---

# 1. Executive Decision

本プロジェクトでは、Minecraft serverの基本状態を

> **100% Rust**

とする。

Fabric Modを導入すると、そのModが実際に要求するJava semanticsに応じて、

```text
Rust
 ↓
Guarded Rust
 ↓
Hybrid Rust / Java
 ↓
Java-owned subsystem
 ↓
Full Java fallback
```

とJava干渉範囲を自動的に拡大する。

重要なのは、

> **Fabricが入っているからJava serverになる**

のではない。

Modが存在していても、

```text
registryだけ追加
recipeだけ追加
commandだけ追加
起動時処理だけ
特定イベントだけ
```

なら、通常のMinecraft tickはほぼ完全にRustのまま動く。

逆にCreateのようにMinecraft内部へ深く入り込むModでは、Createが実際に活動している領域・処理だけJava比率が上がる。

したがって本プロジェクトの実行モデルは、

> **Modpackごと、subsystemごと、objectごと、tickごとにRust/Java比率が変化する**

ものとする。

---

# 2. なぜこのArchitectureなのか

純Rust serverでFabric互換を実現するとき、極端な選択肢は二つある。

```text
A. Rust server + Javaは完全に排除
```

ではFabric Mod ecosystemを失う。

一方、

```text
B. Minecraft Javaを正本として残して
   Rustをacceleratorにする
```

では、

```text
Rust entity architecture
Rust chunk layout
Rust scheduler
parallel simulation
GC elimination
cache-friendly data layout
```

といったPumpkin型Rust serverの最大の利点を失う。

そこで中間ではなく、逆方向から考える。

```text
Pure Rust Minecraft
        │
        │ Mod requirements
        ▼
必要な部分だけJava化
```

する。

これを **Adaptive Java Intrusion Architecture** とする。

---

# 3. Target Environment

Minecraft 1.20.1を固定targetとする。

FabricではMinecraft 1.17～1.20.4にJava 17が推奨されており、1.20.1はJava 17世代として扱える。

Create Fabricについても1.20.1向けに6.0.8.1が存在し、Fabric/Quiltのclient/server双方を対象としている。

Create Fabricのsource repositoryにも明確な`mc1.20.1/fabric/dev` branchが存在している。

このためreference targetを、

```text
Minecraft      1.20.1
Java           17
Fabric Loader  pinned
Fabric API     pinned
Create Fabric  6.0.8.1
```

とする。

---

# 4. Top-Level Architecture

```text
                        MODPACK
                           │
                ┌──────────▼──────────┐
                │   Fabric Frontend   │
                │                     │
                │ Fabric Loader       │
                │ Mixin               │
                │ Access Wideners     │
                │ Mod Entrypoints     │
                └──────────┬──────────┘
                           │
                     interference
                        analysis
                           │
                ┌──────────▼──────────┐
                │ Adaptive Planner    │
                │                     │
                │ static envelope     │
                │ runtime guards      │
                │ ownership policy    │
                │ deoptimization      │
                └──────────┬──────────┘
                           │
          ┌────────────────┴────────────────┐
          │                                 │
          ▼                                 ▼
   Rust Native Runtime                  JVM Runtime
   RUST_ONLY / HYBRID                     Minecraft Java + Fabric
          │                                 │
          ├ world                           ├ Java callbacks
          ├ chunks                          ├ Mixin code
          ├ entities                        ├ Mod objects
          ├ physics                         ├ reflection
          ├ scheduler                       ├ custom threads
          ├ worldgen                        └ unsupported code
          └ networking
          │                                 │
          └──────── Adaptive Bridge ────────┘
```

RUST_ONLYとHYBRIDではRustがmain runtimeとなり、JVMは必要なexecution islandを形成する。
FULL_JAVAではJVMがMinecraft stateとserver lifecycleのauthorityとなり、Rustは証明済みのbulk acceleratorとしてだけ任意で動く。
「Rust 100%」はModなしのdefault modeを指し、全execution modeのauthorityをRustに固定する意味ではない。

---

# 5. Fabric / Mixinは再実装しない

Fabric LoaderとMixinをRustへ書き直す必要はない。

実際のFabric Loaderには、Mixin適用後のclass bytecodeを取得する`getPostMixinClassByteArray()`の経路があり、pre-Mixin classへMixin transformerを適用してからclassを定義している。

Mixin自身もclass bytecodeを読み込み、Mixinとpostprocessorを適用して変換済みbytecodeを返す構造になっている。

したがって、

```text
Minecraft classes
+
Fabric Mods
+
Mixins
       │
       ▼
Real Fabric / Mixin frontend
       │
       ▼
Post-Mixin classes
```

までは既存実装に任せる。

Rust側は、

> **「Mixinが何をしたかったか」ではなく、「最終的なJava programが何を要求しているか」**

を見る。

ただしPost-Mixin bytecodeの観測だけでは、Fabric Modとの互換性は証明できない。
Javaへ渡すMinecraft objectは、Fabric/Mixinが定義した実クラスのinstanceであり、Modから見えるreference identityとMixin追加stateを維持しなければならない。
Rust proxyやwrapperをMinecraft classの代わりにJava callbackへ渡してはならない。
この条件を保証できないobject graphは、最初にJavaへ所有させる。

---

# 6. Two-Stage Adaptation

可変実行は二段階に分ける。

## Stage A — Startup Planning

server起動前に、

```text
Mods
Mixins
Access Wideners
Entrypoints
class transformations
registrations
reflection usage
JNI usage
```

などを解析する。

ここで、

> **このModpackが将来Javaを必要とする可能性のある最大領域**

を決める。

これを **Java Envelope** と呼ぶ。

例えば軽量Modなら、

```text
COMMAND
RECIPE
SERVER_STARTED_EVENT
```

だけ。

Createなら、

```text
BLOCK_ENTITY
ENTITY
FLUID
CONTRAPTION
KINETIC
CUSTOM NETWORKING
```

などまで広がる。

---

## Stage B — Runtime Activation

Envelopeに入っているからといって、常にJavaを実行するわけではない。

実際にその処理が発生したときだけJava pathをactivateする。

つまり、

```text
Java Envelope
≠
Java CPU usage
```

である。

ここが今回の構想で最も重要。

---

# 7. Runtime Execution States

各semantic operationは4状態を持つ。

| State | 意味 |
|---|---|
| **NATIVE** | 完全Rust |
| **GUARDED** | Rust fast path。必要時だけJava |
| **HYBRID** | Rust処理中にJava callbackあり |
| **JAVA** | Javaが処理を所有 |

状態は例えば、

```text
ENTITY_TICK
BLOCK_TICK
BLOCK_ENTITY_TICK
ENTITY_QUERY
PATHFIND
COLLISION
WORLDGEN
NETWORK
COMMAND
RECIPE
```

ごとに保持する。

---

# 8. Guarded Fast Path

典型的なhot pathは、

```text
if JavaHookInactive:
    rust_fast_path()
else:
    hybrid_path()
```

とする。

ただし毎回重いlookupをする必要はない。

例えば、

```text
OperationSlot {
    mode
    generation
    dispatch_function
}
```

を持つ。

通常状態なら、

```text
dispatch = rust_entity_tick
```

Modによってhookが必要になれば、

```text
dispatch = hybrid_entity_tick
```

へtick boundaryで差し替える。

これならNative状態ではほぼ通常のRust function dispatchに近い。

---

# 9. Assumption + Deoptimization Model

この考え方はJIT compilerのspeculative optimizationに近い。

Graal/Truffleでは、

> 「ある条件が真である」

というAssumptionを置いて高速codeを生成し、そのAssumptionが破れたときcompiled codeをinvalidateして、よりgenericなexecutionへ戻す仕組みがある。

本プロジェクトでも同じ思想を使う。

例えば、

```text
Assumption:
ENTITY_TICK has no Java observer
```

ならRustのみ。

ModがJava observerを登録したら、

```text
invalidate ENTITY_TICK assumption
```

して、

```text
Native
→ Guarded
```

へ移行する。

これはJava bytecode JITではなくRust runtimeのdispatch設計として実装する。

---

# 10. Runtime State ChangeはSafepointで行う

Rust/Java切り替えを任意のinstruction途中で行わない。

基本的には、

```text
tick boundary
chunk load/unload
entity spawn/despawn
block entity creation/destruction
dimension load
datapack reload
```

などをsafepointとする。

例えば、

```text
tick N

Rust Entity Tick
      │
Java requirement detected
      │
      ▼
pending deoptimization

──── Tick Boundary ────

mode updated

tick N+1

Hybrid Entity Tick
```

とする。

これによりstate synchronizationを管理しやすくする。

---

# 11. 重要：所有権を毎tick往復させない

実行中可変だからといって、

```text
Rust-owned
→ Java-owned
→ Rust-owned
→ Java-owned
```

を同じobjectについて繰り返してはいけない。

これは複雑すぎる。

代わりに、

> **Object ownershipの昇格は原則一方向**

にする。

```text
Native
  ↓
Hybrid
  ↓
Java-owned
```

一度Java-visible identityやfield semanticsが必要になったobjectは、そのobjectのlife cycle中はその状態を維持する。

objectがdespawn/destructしたら終了。

新しいobjectはまたNativeから開始できる。

---

# 12. これでもRuntime Java率は下げられる

所有権昇格を戻さなくても、Java CPU比率は実行中に大きく変化する。

例えばCreate contraptionが、

```text
spawn
↓
Java-heavy execution
↓
contraption destroyed
```

なら、そのJava-owned objectsも消える。

結果として、

```text
Java CPU 35%
↓
5%
```

のように戻れる。

つまり変化させるべきなのは、

> **同じobjectのownership**

ではなく、

> **現在存在するJava-dependent execution domains**

である。

---

# 13. Lazy Java Materialization

Pure Rust objectに、最初からJava mirrorを全て作る必要はない。

例えばRust Entityに、

```text
EntityId
Position
Velocity
Components
Optional<JavaHandle>
```

を持たせる。

Java Modから一度も触られなければ、

```text
JavaHandle = none
```

のまま。

Java accessが発生したとき、

```text
Rust Entity
      │
      ▼
materialize
      │
      ▼
Java representation
```

を作る。

以後stable handleで同じJava objectへ到達する。

---

# 14. Java Materializationが危険なclass

すべてをlazy proxyにできるわけではない。

Modが、

```text
direct field access
reflection
identity comparison
inheritance assumptions
Mixin-added fields
synchronized state
```

などを要求する場合、単純proxyでは意味が変わる。

その場合Plannerは、

```text
Object
→ Type
→ Subsystem
```

の順にJava ownershipを広げる。

例えば、

```text
custom BlockEntity type
```

だけJava-ownedにすることもできる。

それでも安全でなければ、

```text
all BlockEntities
```

へ広げる。

最悪の場合、

```text
whole world/server
```

までJavaへfallback可能にする。

ここでいうJava ownershipは、Rust objectを表すproxyを作ることではない。
Fabric/Mixinで変換されたMinecraft classの実instanceと、Mixinが加えたfield/stateをJVM側に置き、そのobjectのidentityをlife cycle中維持する。
Fabric API callbackなど、Minecraft classを引数に取るJava codeにはその実instanceを渡す。
Java codeがそのinstanceから辿れるreference graphもownership domainに含める。
transitiveなfield accessの範囲を証明できない場合は、対象subsystem、world、またはserver全体へJava ownershipを広げる。
そのJava-visible objectを実classとしてmaterializeできない場合、そのdomainでHYBRIDを使わない。
value-onlyのimmutable snapshotを渡すRust向けcallbackは作れるが、それをFabric API互換とは数えない。

---

# 15. Contamination Domains

Java干渉度は複数の軸で管理する。

```text
Code domain
Object domain
Type domain
Spatial domain
Temporal domain
Subsystem domain
```

である。

例えば、

```text
Chunk A:
pure vanilla
→ Rust

Chunk B:
Create factory
→ Hybrid

Chunk C:
vanilla
→ Rust
```

が可能。

この思想を **Java Contamination Map** と呼ぶ。

---

# 16. Spatial Adaptation

Createとの相性が特に良い部分。

世界全体にCreateが導入されていても、

```text
Create machineが存在しないchunk
```

までJavaでtickする必要はない。

各chunk/sectionに、

```text
ContaminationMask
```

を持つ。

例:

```text
Chunk (10, 20)

CREATE_BLOCK_ENTITY = true
CONTRAPTION          = false
MODDED_ENTITY        = false
CUSTOM_FLUID         = true
```

Rust world tickはこのmaskからexecution planを選択する。

---

# 17. Type-Level Adaptation

Vanilla entityとMod entityを同じexecution modeにする必要もない。

```text
Zombie        → Rust
Skeleton      → Rust
Player        → Guarded
CreateEntity  → Java/Hybrid
AddonEntity   → Java
```

とする。

block entityでも、

```text
Furnace                   → Rust
Chest                     → Rust
MechanicalPressBlockEntity → Java/Hybrid
```

のように分離する。

これによりCreateを導入しただけでVanilla entity tick全体がJavaへ落ちることを防ぐ。

---

# 18. Event-Level Adaptation

Fabric APIのeventはruntime可変化と非常に相性が良い。

Fabricのevent systemではarray-backed eventが一般的で、登録されたlistener配列をイベント発生時に順番に呼ぶ構造になっている。

そこで各Fabric eventに、

```text
interest bit
```

を持たせる。

例えば誰も、

```text
SERVER_TICK
```

をlistenしていなければ、

```text
Rust tick
```

からJavaへ入らない。

listenerが存在するときだけ、

```text
Rust
↓
Java Fabric Event
↓
Rust
```

となる。

これだけでも「Fabric Modを入れただけ」のpenaltyを非常に小さくできる。

---

# 19. Registry/Data-Only Mods

最もRust率を高くできるケース。

例えばModが、

```text
blocks
items
recipes
loot tables
tags
registries
```

だけ追加する場合。

initialization時にJava/Fabricを走らせ、

```text
registered state
↓
native representationへimport
```

した後は、

```text
runtime Java CPU ≈ 0
```

まで持っていける可能性がある。

つまりFabric Modが存在していても実質Pure Rust server。

---

# 20. Commands / Networking

command Modなら、

```text
通常tick
→ Rust

command実行
→ Java
```

だけ。

custom networkingなら、

```text
通常packet
→ Rust

registered Mod channel
→ Java
```

のみ。

このようにJava干渉は「Modが存在するか」ではなく、

> **そのModのJava semanticsが今必要か**

で決める。

---

# 21. Runtime Class Loadingへの対応

起動時解析だけでは100%安全ではない。

Javaはruntime class loadingやclass retransformationを行える。

Java 17のInstrumentation APIでは、class load/redefine/retransform時に`ClassFileTransformer`を呼ぶことができる。

さらにJVMTIでは、

```text
ClassFileLoadHook
ThreadStart
ClassLoad
```

などを監視できる。

したがってCompatibility JVMにはobserverを置き、

```text
new class loaded
new Java thread started
class retransformed
```

などを検出する。

class定義やthread実行の前に該当Assumptionをinvalidateし、実instanceのidentityを保てるdomainだけJava領域へ昇格する。
その場で安全に昇格できない場合は、unknown bytecodeをRust-owned stateへ実行させず、execution supervisorへFULL_JAVA restartを要求する。

---

# 22. Unknown Java Thread

Modが独自threadを作った場合は保守的に扱う。

例えば、

```text
Mod initialization
↓
new Thread(...)
```

を作り、そのthreadがMinecraft objectを非同期に触る可能性があるなら、細かいRust ownership推論は危険になる。

この場合は対象domainを、

```text
Hybrid
```

または、

```text
Java-owned
```

へ昇格する。

JVMTIにはThreadStart eventが存在するため、少なくともthread生成そのものは観測可能。

---

# 23. Dynamic Deoptimizationの限界

何でも実行中に安全に変更できるわけではない。

特に、

```text
arbitrary reflection
Unsafe
native JNI libraries
runtime class generation
complex MethodHandle
unknown invokedynamic
```

を使うModは難しい。

そのようなModを検出した場合はstartup時点でJava Envelopeを大きくする。

Plannerは、worldを開く前に次のexecution modeを選ぶ。

| Mode | 実行とstateのauthority |
|---|---|
| **RUST_ONLY** | Modなし。JVMを起動せず、Rustが全Minecraft stateを所有する |
| **HYBRID** | 検証済みのModpack fingerprintだけを許可する。Java-visible objectは実Mixin済みJava instanceとし、未検証domainはJavaへ所有させる |
| **FULL_JAVA** | 対象版の通常のMinecraft Java server + Fabric Loader/Mixinを実行し、JVMが全Minecraft stateを所有する。Rustは証明済みのbulk acceleratorだけを任意で呼ぶ |

Modのexact fingerprintが検証済みHYBRID profileに一致しない場合はFULL_JAVAを選ぶ。
静的解析で証明できない任意bytecodeをRust-owned stateへ接続しない。
HYBRID profileは、対応するMinecraft、Fabric Loader、Mod、Mixin変換結果のhashを固定する。

つまり、

> **runtime adaptabilityはstartup analysisを置き換えるものではない。**

startupでは「どこまでJava化する可能性があるか」を判断し、

runtimeでは「その中のどこを今実際にJavaで動かすか」を判断する。

---

# 24. Worst-Case Fallback

Compatibilityの最後の逃げ道として、

```text
Full Java
```

を残す。

つまりArchitecture上は、

```text
Pure Rust
 ↓
mostly Rust
 ↓
hybrid
 ↓
mostly Java
 ↓
standard Java execution
```

という連続したspectrumを持つ。

未知ModによってNativeizerが理解できない処理が発生しても、

> Rust側で無理に再現しない。

Javaへ渡す。

FULL_JAVAは、Rust serverの上に不完全なJava shadow objectを載せるmodeではない。
Minecraft 1.20.1の通常のJava serverと実Fabric/Mixinをauthorityとして起動し、Mod codeは実際のMinecraft Java objectへアクセスする。
Rustへ渡すaccelerator inputは、Javaから一括snapshotされた値または明示的なstable handleに限定する。

---

# 25. Full Javaへの切り替えはStartupで判断する

ただし、

```text
tick中に突然server全体をJavaへ移行
```

は非常に難しい。

したがってFull Java terminal fallbackが必要になりそうなModは、startup planningで検出する。

Runtimeで許可するdeoptimizationは、

```text
object
type
chunk
dimension
subsystem
```

程度を中心にする。

server全体のauthority切替はstartup時のみを基本とする。

これが実装複雑度を大幅に下げる。

HYBRID serverもworldを開く前にmodeを確定する。
ModpackをHYBRIDで安全に実行できるexact profileを証明できない場合は、FULL_JAVAで起動する。
起動後にunknown classが現れた際、state migrationを装って継続してはならない。
identityを保ったdomain promotionが証明できない実装では、そのModpackをHYBRID profileに登録しない。

想定外のruntime requirementでdomain promotionを安全に行えない場合は、live authority switchをしない。
execution supervisorはsafepointで処理をquiesceし、通常のserver stop hookを呼び、world・player・Modの永続stateを互換形式へflushしてHYBRID processを閉じる。
その後、同一Minecraft版・Modpack・worldでFULL_JAVA serverを起動し、保存済みstateから再開する。
この再起動経路を検証できないModpackはHYBRID profileに登録せず、最初からFULL_JAVAを選ぶ。
save/flushに失敗した場合は再起動を強行せず、データを保持したままfail-closedで停止する。

---

# 26. Createの実行モデル

Create Fabric 6.0.8.1を主要stress targetとする。

Createは単純なevent Modではない。

1.20.1 Fabric sourceには、

```text
EntityMixin
PlayerMixin
ServerLevelAccessor
LivingEntityAccessor
Fluid-related mixins/accessors
minecart-related mixins
```

などMinecraft内部との多数の接点が存在する。

さらにCreate独自の、

```text
KineticBlockEntity
Contraption
Belts
Processing
Trains
Kinetic networks
```

等がある。

したがってCreate導入時にはJava Envelopeは広くなる。

しかし**Java CPU使用率まで常に広くする必要はない**。

---

# 27. Create — Empty World

Createが導入されていても、

```text
Create machine = 0
Contraption = 0
Train = 0
```

なら、

```text
Vanilla entity tick
Vanilla chunk tick
Vanilla block tick
worldgen
networking
```

は基本Rust。

Create global event callback等だけJavaを呼ぶ。

つまり、

```text
Create installed
≠
Create-heavy execution
```

とする。

---

# 28. Create — Small Factory

Create machineがあるchunkだけ、

```text
Chunk mode:
HYBRID
```

になる。

例えば、

```text
Rust world tick
   │
   ├─ vanilla chunks → Rust
   │
   └─ Create chunks
           │
           ▼
       Java island
           │
       Create ticks
           │
           ▼
       changes commit
```

とする。

Java interferenceはfactory規模に応じて自然に増える。

---

# 29. Create — Contraption

contraption entityが生成されたら、

```text
Contraption Execution Domain
```

を作る。

そのentity自身はHybrid/Java-owned。

周辺entity queryやcollision candidate generationはRustで可能。

つまり、

```text
Rust broadphase
       ↓
candidate list
       ↓
Java Create collision semantics
```

のように分離する。

Contraptionが消えればdomainも消える。

---

# 30. Create Addons

AddonによってCreate classへさらにMixinが適用された場合、

```text
Post-Mixin hash
```

が変わる。

そのmethodに対して存在していたnative specializationはinvalidate。

```text
Rust specialized
      ↓
Guarded/Java
```

へdeoptする。

Addonが無関係なCreate subsystemはRustのままでよい。

これにより、

> **Addon一つ追加 → Create全部Java**

を避ける。

---

# 31. Post-Mixin Fingerprinting

各native specializationは、

```text
Minecraft version
Fabric Loader
Mod hashes
Mixin result
Target method bytecode hash
Native runtime version
```

に紐付ける。

例えば、

```text
Create KineticNetwork.tick
```

について、

```text
known hash
→ optimized Rust implementation

unknown hash
→ Java
```

とする。

性能より互換性を優先する。

---

# 32. Java Bridge

bridgeは細粒度JNIを避ける。

悪い例:

```text
Rust
 ↓
JNI getPosition
 ↓
Java
 ↓
Rust
 ↓
JNI getVelocity
 ↓
Java
```

良い例:

```text
Rust
 ↓
one Java island invocation
 ↓
Java performs related operations
 ↓
batched mutation/result
 ↓
Rust
```

CoreSwapは1.20.1でJava/Fabric環境の下にRust native worldgenを配置し、JNIを使ってbulk処理をnative化する実例になっている。CoreSwap自身もMod互換のためcarvers/featuresをJavaへ残している。

本プロジェクトは方向こそ逆だが、

> **大きい境界でRust/Javaを分ける**

という点は参考になる。

---

# 33. JVM Residency

「Rust 100%」を三種類に分ける必要がある。

### Native CPU Coverage

実際のCPU処理が何% Rustか。

### Native State Coverage

Minecraft stateの何%をRustがauthorityとして持つか。

### JVM Residency

JVM process/runtimeが存在しているか。

例えば、

```text
Native CPU      99.8%
Native State    99%
JVM resident    YES
```

もあり得る。

JVMがidleならCPU性能にはほぼ影響しないが、memoryは消費する。

---

# 34. JVMを完全に起動しないケース

Modなしなら当然、

```text
Pure Rust
JVM = OFF
```

でよい。

さらに将来的には、Modを別のbootstrap JVM processで事前解析して、

```text
runtime Java requirement = none
```

と証明できるModpackなら、

```text
bootstrap JVM exits
↓
server runtime = Pure Rust
```

という構成も可能。

ただしこれは後期optimization。

初期実装ではJava compatibilityの可能性がある場合、JVMをidle状態で保持する方が安全。

---

# 35. Nativeizerの役割

Nativeizerは「Java compiler」にはしない。

まず、

```text
Post-Mixin code
       ↓
semantic dependency analysis
       ↓
Rust operation mapping
```

を行う。

例えば、

```text
world.getBlockState()
```

を、

```text
WORLD_BLOCK_LOOKUP
```

として認識。

対応するRust implementationを利用する。

native化できない処理だけJava islandへ残す。

---

# 36. Nativeization Spectrum

```text
N0 Pure Rust
    ↓
N1 Rust + guard
    ↓
N2 Rust + Java callback
    ↓
N3 Java-owned object
    ↓
N4 Java subsystem
    ↓
N5 Full Java
```

これを固定levelではなくruntime stateとして利用する。

---

# 37. 例：ほとんど何もしないFabric Mod

Mod A:

```text
server startedでlogを出す
recipeを3個追加
commandを1つ追加
```

Startup:

```text
JVM
 ↓
Mod initialization
 ↓
recipes imported
command registered
```

Runtime:

```text
Normal tick     → Rust
Entity tick     → Rust
Chunk tick      → Rust
Worldgen        → Rust
Physics         → Rust

/customcommand  → Java
```

Native CPU Coverageはほぼ100%。

これが今回のArchitectureを採用する最大の理由の一つ。

---

# 38. 例：普通のGameplay Mod

Mod B:

```text
custom block
custom BlockEntity
player interaction callback
```

Runtime:

```text
Vanilla blocks         → Rust
Vanilla block entities → Rust
Custom BlockEntity     → Hybrid/Java
Player callback        → Java when fired
Other player logic     → Rust
```

Modの存在だけでserver全体をJava化しない。

---

# 39. 例：Create

```text
No factory nearby
→ almost Rust

factory loaded
→ affected chunks Hybrid

contraption active
→ contraption domain Java/Hybrid

contraption removed
→ domain disappears

player moves elsewhere
→ Create Java CPU falls
```

これこそ「Java interferenceが実行中に可変」の具体像。

---

# 40. Performance Model

Pure Rustを100とする。

目標は固定値ではなく、ワークロードによってJava率が変わる。

| 実行状態 | Pure Rust比の目標感 |
|---|---:|
| Vanilla | 98～100 |
| Data-only Mod | 97～100 |
| 軽量Fabric Mod | 90～99 |
| 普通のModpack | 75～95 |
| Create導入・活動少 | 85～98 |
| Create中規模Factory | 65～85 |
| Create-heavy | 45～75 |
| Java依存が極端 | Java baselineへ接近 |

これは設計目標であり実測保証ではない。

重要なのは、

> Createがインストールされているか

ではなく、

> **今のtickでJava-dependent workloadがどれだけ存在するか**

で性能が変化すること。

---

# 41. Avoid Deoptimization Thrashing

Guardを頻繁にON/OFFすると逆効果。

Graal/Truffleでもassumption invalidationを頻繁に繰り返すとdeoptimization cycleが問題になるため、invalidation回数を抑える設計が推奨されている。

本プロジェクトでも、

```text
same object:
Rust ↔ Java ↔ Rust ↔ Java
```

は禁止。

代わりに、

```text
object ownership = monotonic

active execution domains = dynamic
```

とする。

---

# 42. Runtime Metrics

最低限、

```text
Native CPU %
Java CPU %
Bridge CPU %

Native state %
Hybrid objects
Java-owned objects

Active JVM islands
Active contaminated chunks

Native calls
Java callbacks
Deoptimizations
Promotions

Event Java calls
Create Java calls
Mixin fallback calls
```

を計測する。

表示例:

```text
Runtime Execution

Rust CPU           91.4%
Java CPU            6.8%
Bridge               1.8%

Rust-owned state    96.2%
Hybrid               2.7%
Java-owned           1.1%

Java domains:
  Create Kinetics       ACTIVE
  Contraptions          INACTIVE
  Custom Commands       IDLE

Contaminated chunks: 14 / 928

Deoptimizations: 2
```

この可視化はArchitectureそのものの検証に必須。

---

# 43. Development Architecture

```text
adaptive-minecraft/
│
├── runtime-rust/
│   ├── world/
│   ├── chunk/
│   ├── entity/
│   ├── block/
│   ├── physics/
│   └── scheduler/
│
├── pumpkin-adapter/
│
├── fabric-frontend/
│   ├── loader/
│   ├── mixin-observer/
│   ├── instrumentation/
│   └── registration-tracker/
│
├── adaptive-planner/
│   ├── interference-graph/
│   ├── envelope/
│   ├── assumptions/
│   └── deoptimizer/
│
├── execution-supervisor/
│   ├── mode-selector/
│   ├── safe-stop/
│   └── full-java-restart/
│
├── java-bridge/
│   ├── handles/
│   ├── materialization/
│   ├── state-sync/
│   └── island-runtime/
│
├── compat/
│   ├── fabric-api/
│   ├── create/
│   └── known-mods/
│
├── nativeizer/
│   ├── classfile/
│   ├── bytecode/
│   └── semantic-ir/
│
└── benchmarks/
```

---

# 44. Development Order

最初からCreateをnative化しない。

### Phase 1

Pure Rust Minecraft 1.20.1 runtime。

Pumpkinを最大限参考・再利用する。

Pumpkinのupstream HEADがMinecraft 1.20.1を支えるとは仮定しない。
2026-10-08時点のupstream compatibility trackerでは1.20/1.20.1は非対応である。
そのためPhase 1の実装前に再利用するupstream commit SHAと1.20.1向けport差分を固定し、版ごとのupstream保守policyを改めて確認する。
Minecraft 1.20.1 / protocol 763の接続・login・chunk・基本tick実動作を通過しないupstream pinはPhase 1のruntimeとして扱わない。
[Pumpkin compatibility tracker](https://github.com/Pumpkin-MC/Pumpkin/issues/1401) · [upstream version policy](https://github.com/Pumpkin-MC/Pumpkin/discussions/219)

Phase 1 pins Pumpkin commit `f15db29d2966727da35a813eb7e0aaa4ba62a6d0` for its Rust world-generation and chunk model. Its 1.21.1 packet flow and registry IDs are not used on the 1.20.1 wire. The protocol-763 networking boundary is pinned to Valence commit `c4177cab47ae109c848a431756d5d7c0207c05ed`, whose protocol version is 763 and login flow targets 1.20.1. This boundary is necessary because Pumpkin's 1.21.1 configuration-state login flow does not exist in protocol 763; the Pumpkin adapter maps generated block meanings into the 1.20.1 registry and rejects unmapped states. Both pins and their runtime roles are recorded in `UPSTREAM.md`.

Pumpkin chunk generation and adaptation run outside Valence's update loop on one Tokio blocking task at a time, matching `Level::fetch_chunks`'s upstream call contract. Requests are bounded to 25 chunks; one batch can wait in the request queue, and a rendezvous completion handoff prevents completed chunks from accumulating. Each batch uses a fresh Pumpkin `Level` so the upstream in-memory loaded-chunk cache is released after adaptation.

Phase 1's live acceptance check is `scripts/phase1-smoke.py`: coalesced status and login packets, Login Success, Game Join, the surface spawn Y, Set Compression and compressed frames, a Keep Alive exchange, all 49 chunks in the configured client view, and the server's 50 ms runtime tick. The local smoke mode uses offline authentication only when explicitly selected; it defaults to loopback and rejects non-loopback binds. Normal runtime configuration keeps online authentication enabled.

### Phase 2

Fabric Loader `0.19.5` and its real Mixin runtime launch the pinned Minecraft
`1.20.1` frontend on Java 17. A probe Mod adds a unique field to the actual
`MinecraftServer` class through Mixin. A non-mutating JVM
`ClassFileTransformer` records bounded class metadata and SHA-256 hashes at
class-definition input; the live probe must confirm the field through the
Fabric-loaded class and the observer must find the same marker in those bytes.
This validates the post-Mixin observation point without calling Fabric
Loader's private implementation methods. The Phase 2 smoke check also requires
a successful loopback server startup and orderly stop, plus unit tests for
class metadata and report serialization. Pinned tool and frontend versions,
their roles, and persistent-cache invocation are recorded under
`UPSTREAM.md` and `fabric-frontend/README.md`.

### Phase 3

Rust runtimeからJDK 17のJVMへ一度だけ粗いcallbackを呼び、戻り値をRust側
で検証する。JNI Invocation APIを使うcallback機能はoptional Cargo feature
とし、classpath jarが明示された場合だけJVMを起動する。通常のRust起動では
JVMを起動しない。VM handleはruntime resourceとして保持する。Fabric依存の
ない独立bridge jarを使い、日本語を含むrequest/response round tripと
protocol 763 serverの継続動作をlive smokeで確認する。使用pinと再現手順は
`UPSTREAM.md`と`runtime-rust/README.md`に記録する。

### Phase 4

Guarded event dispatch。

Fabric API `ServerTickEvents.END_SERVER_TICK`を使い、tick listenerがない
「何もしないFabric Mod」と、listenerを登録するprobe Modを別々に実行する。
listenerがないケースでは、Mod initializerが空のno-op Modを実際のFabric
Loaderで読み込み、tickごとのRust→Java event dispatchが0回のまま、Rust
dispatcherがNative mode（generation 0）を保ってtickを進めることを確認する。
listenerがあるケースでは、登録時にRust側のinterest bitを一度だけ立てる。
Rust fixed tickからJavaへ入り、Minecraft server thread上で実際の
`ServerTickEvents.END_SERVER_TICK` invokerを呼び、そのlistenerからRustへ戻る
経路を検証する。eventに渡す実際の`MinecraftServer` objectについて、Rust側で
継承階層・具体class名・同一objectの継続を確認する（dedicated serverの具体class
は`MinecraftDedicatedServer`）。event dispatch中にそのobjectの基底classへMixinが
追加したfieldにtick stateを書き、同じobjectからJavaが読み戻した値を照合する。
最初の実event dispatch後にdispatcherがtick境界でHybrid modeへ一度だけ切り替わる
ことを確認する。lifecycleの開始・終了通知は一回限りの制御通知とし、Rustは
毎tick Java stateをpollしない。

どちらのケースもRust側protocol 763 serverを同時に動かし、既存のstatus/login/
compression/Keep Alive/chunk実動作を確認する。Fabric event bridgeの対象はこの
Phaseではserver tick一種類に限定し、custom object ownershipや同一world stateの
共有までは主張しない。それらは後続Phaseの責務とする。

### Phase 5

Custom `BlockEntityType`のJava ownershipを、supporting custom Blockと合わせて
実際のMinecraft 1.20.1 Fabric serverで検証する。Probe Modは固有namespaceで
custom BlockとBlockEntityTypeを登録する。Rustは起動時に渡された正確な
registry keyとnamespaced type IDだけをJava-ownedとして記録し、同じregistryの
未登録vanilla control type（`minecraft:furnace`）はJava-ownedにしない。未登録
typeはRust-ownedと推測せずunclassifiedのままにする。

隔離したprobe worldにcustom Blockを置き、Minecraftのregistered type factoryが
生成した実際のcustom BlockEntityを取得する。そのinstanceについて、Fabric
ClassLoader上の具体class、登録typeに対するRust ownership判定、Mixinが
`BlockEntity` base classへ追加したfield、Java内で同じinstance referenceが
維持されることを確認する。instanceのmutable stateとlifecycleはJavaが所有し、
Rustへfieldを複製せず、proxyを作らず、Java object referenceを保持しない。

Rustのtype ownership registryは重複・衝突・不正なregistry keyをfail-closedで
扱う。protocol 763のstatus/login/chunk/compression/Keep Alive live smokeを
embedded Fabric serverと同時に通す。Modがあるだけで無関係なvanilla typeや
server全体をJava-ownedにしない。

このPhaseではcustom EntityType全般、Rustからのobject materialization、stable
handle/generation、chunkやspatial contamination、runtime deoptimization、共有
world authorityを実装しない。object handleはPhase 6、type/object/spatial
contaminationはPhase 7の責務とする。

### Phase 6

Lazy Java materializationとstable handleを、Phase 5で登録したcustom
`BlockEntityType`一種類で実証する。Harness内のRust objectは最初
`JavaHandle = none`とし、Java側がそのobjectへ初めてアクセスしたときだけ
materializeする。Rustのrequestを受けたJava fixtureは、Minecraft server thread上で
実worldにBlockを置き、登録済み`BlockEntityType`のfactoryが作ったFabric/Mixin後の
実`BlockEntity`を返す。Rustはその実instanceへのJNI global referenceをstable handle
tableで保持し、Rust objectのoptional handleへ結びつける。proxyやMinecraft objectの
Rust mirrorは作らず、mutable fieldとMixin stateはJava側に残す。

Handleはslotとgenerationを含むopaque valueとし、Rust pointerやslot indexだけを
公開しない。同じRust objectへのmaterialization要求は同じhandleと同じJava objectを
返し、factoryを再実行しない。Rustがhandleをresolveすると同じ実Java objectを返し、
Javaはworld lookupとのreference `==`、Fabric classloader、Java state、Mixin stateを
照合する。object removalではglobal referenceを解放してhandleをinvalidateする。
解放済みRust object IDはterminalとし、同じIDの再materializeを拒否する。
Java factory生成後にJNI class確認・global reference作成・handle登録が失敗した場合は、
server thread上でfixtureへrollbackを依頼して実worldの生成objectを除去する。
slot再利用時にはgenerationを進め、以前のhandleが別objectを指さないことを、再利用後
のstale handle resolveも含めて確認する。unknown Rust object、重複release、stale handle、
登録type/class不一致、server停止後のmaterialize/resolveはfail-closedにする。
server stop時は残存global referenceを全て解放する。
system-loaded bridgeが保持するFabric materializer delegate、停止したserver object、
Fabric callback Methodもserver stop後にclearし、Knot classloaderをcallback経由で保持しない。

このPhaseのJNI object操作はFabric server threadからの同期request/responseに限定し、
Java bridge境界でserver thread以外からのrequest/resolve/releaseを拒否する。
実動作fixtureでは別threadから三操作を呼び、JNI到達前に拒否されることも確認する。
unknown ID、wrong owner、duplicate release、retired ID再materializeを実動作で拒否し、
materializerが別instanceを返した場合はruntime classが同じでもworld上の生成objectとreference identityが
一致しないためhandleをcommitせず、生成時に記録した実instanceをrollbackして同じobject IDのretryが成功すること、
さらにregistered classと異なるruntime classを持つworld instanceもownership policyが拒否してrollbackとretryが
成功することを確認する。
protocol 763のstatus/login/chunk/compression/Keep Alive live smokeもembedded serverと
同時に通す。一般的なEntityType、任意threadからのMinecraft操作、large-scale handle
performance、type/object/spatial contamination、runtime deoptimization、共有world
authorityは実装せず、それぞれ後続Phaseの責務とする。

### Phase 7

Chunk/type/object単位のcontamination。

Phase 5のexact registry/type policyとPhase 6のgeneration付き`ObjectHandle`を
共通のJava contamination stateへ束ねる。登録済みtype policyはobjectの生存期間を
越えて保持し、live objectとspatial indexはworld上の実objectと同じ期間だけ保持する。
対象範囲はmaterializeされたcustom `BlockEntityType`であり、未登録vanilla furnaceは
`Unclassified`のままとする。contamination bitはchunkごとのlive contributor handle集合
から導出し、handle slot再利用後もgenerationを含むhandle全体で識別する。chunk keyは
dimensionと座標の組、block座標からchunk座標への変換は負座標を正しく扱うfloor
divisionとする。

Java metadataのtype/positionとglobal referenceは同じlive world `BlockEntity`から採取する。
materializerが異なるJava instanceを返した場合、class名が一致していてもmetadata作成時に拒否する。
その場合のrollback targetはmaterializerの返却値ではなく、placement時に記録した実world instanceとし、
handle・contamination indexのどちらもcommitしない。

`scripts/phase4-smoke.py --include-phase7`は独立したFabric server runで次を実証する。
同じoverworld chunkの二objectを一件ずつ除去して最後のcontributorまでchunkが残ること、
解放slotを次のchunkのobjectが再利用してもstale generationでresolve/releaseできないこと、
隣chunkのobjectを残して元chunkだけcleanになること、最後のobject removalでactive chunkが
ゼロになること、type policyは残ること、vanilla furnaceがobjectやcontributorに混入しない
ことを6段階のRust snapshot checkpointで確認する。実world removalの成功後にだけRust側の
handleとcontamination contributorを同じrelease transactionで除去する。素材化からRustの
handle/index commitに失敗した場合はserver threadでworld objectをrollbackする。server stop
ではglobal referenceを全て閉じ、active contaminationを空にする。

Rust unit testsはexact type、複数contributor、last contributor cleanup、dimension isolation、
negative block coordinates、duplicate add/remove、stale generationを確認する。従来のPhase 2–6
live smokeとprotocol 763 testもPhase 7 smokeに含める。

このPhaseはloaded fixture world内のcustom BlockEntity配置・除去に対するindexを証明する。
tick dispatch/deoptimization、world全体scan、任意Modpack、chunk unload/reload persistence、
Createのmulti-chunk propagationや性能は対象に含めない。

### Phase 8

Runtime deoptimization。

実装は独立してreview・revertできるnative capability単位で積み上げる。最初の基盤は、
startup時に固定したclass-origin snapshotであり、class定義をloader identity・internal name・
exact SHA-256 bytesに束縛し、host artifactが曖昧な場合は拒否する。snapshotはboundedかつ
zero-initialized ownership contractを持ち、Mod class membershipはsort/finalize後だけ検索可能とする。
この基盤PRのC boundary testsと既存Fabric/protocol integration smokeは、native admission gateや
runtime deoptimizationの完了証拠には数えない。実admission経路のfocused live proofとPhase 8
regression matrixが揃うまでPhase 8を完了としない。

Phase 8.1では、Fabricの`Knot.init`からMixin plugin・Mod entrypoint dispatchより前に、実際に選ばれた
`MinecraftGameProvider`のgame JARとruntime libraryも含めたorigin inventoryを固定する。Mod originと
provider artifactが同じpathを指す場合はMod identityを優先し、provider artifactを別Modとして扱わない。
`MinecraftGameProvider.unlockClassPath`が行う起動時の一度の拡張は、その時点でcapturedした順序付きplanの
path・prefix・mutation・URLと照合する。URL originは、認証済みURL sinkが正常終了した後だけavailableにする。
snapshot公開前に、選択済みMinecraftGameProviderの`validParentClassPath`とKnot delegateの実値
`validParentCodeSources`を同一monitor下で正規化・完全一致照合し、不変snapshotへ記録する。
snapshot公開後のparent-classpath policy変更は拒否する。公開前のFabric初期classpath構築は、その確定後のtarget URL群と
parent allowlistをsnapshotへ封じる。
このcaptureとclasspath封印はclass definitionを許可するpolicyではなく、後続のdefinition-admission gateが
判定するorigin証拠を固定する段階である。

Phase 8.2はnative definition-admission primitiveを追加する。許可判定前にleaseを取得し、
class-definition ticketのsinkまたはcancelが
終わるまで保持する。close後は新規threadのleaseを拒否する一方、既存leaseを持つ同一threadのnested
definitionはadmission identityと`pthread_t`に束縛したthread stateで本人性を確認し、
その処理の一部としてdrain完了まで許可する。close latch前にactiveを予約して`close_requested == 0`を観測したentryは
in-flight leaseとして数え、`request_close`後に処理が戻る場合もdrainまで保持する。close latchまたはDRAININGを観測したentryは
予約を取り消して拒否する。
closeはmonotonic clockでbounded waitし、
timeout・clock・wait failure後も再openせず、全lease解放後にだけterminal stateへ進める。
これとは別に、runtimeのowner thread終了後もsupervisorが保持・解放できるlifecycle leaseを同一admissionにつき
最大1つ設ける。このleaseはactive countを維持してdrain/terminal publicationを止めるが、class definitionを許可しない。
supervisorは外部serverのstop・saveを含むlifecycle proof完了後にだけ解放する。handleのtransferやcopyは呼び出し側が同期し、
generation付きhandleで古いcopyからの二重解放を拒否する。terminal publicationにはdefinition leaseとlifecycle leaseの
両方が解放済みであることを要求する。
この状態機械のunit testは後続の実JVM definition sinkとのrace proofの代用にはしない。
既知のclass-definition sinkはVMへの定義要求全体を包む。`ClassFileLoadHook` callbackだけでは定義の公開完了まで
leaseを保持できないため、wrapped sinkを通らないapplication/non-JRT definitionはarm前後とも拒否する。
例外は次項のexact bootstrap runtime-image definitionだけとする。

JVMはapplication sinkのticket外でbootstrap loaderからJava runtime image内のclassを遅延定義する。
これを拒否すると通常のclass linkageまで壊れるため、Phase 8.2 gateの唯一のticket例外として、
bootstrap loaderかつ稼働中Java 17 runtime imageのresource名とclass bytesが完全一致する定義だけを許可する。
image pathは`java.home` system propertyを信頼せず、稼働中VMのJVMTI entry pointを含む`libjvm.so`から解決する。
gateのarm処理では`InstrumentationImpl`のtransformer追加・削除・native method prefix変更を先に閉じ、
進行中の登録を排出する。その後verifierを最後に一度だけ登録し、admissionを公開する。公開後も同APIを拒否するため、
verifierの後へJava transformerを追加したり、verifierを取り除いたりできない。
JDK 17ではretransformation-capable Java transformerの後にnative JVMTI transformerが実行されるため、
native gateは唯一または最後にロードされるclassfile transformer agentでなければならない。Agent_OnLoadは
process command line上のagent順と`-XX:+DisableAttachMechanism`を検証し、後続native agentまたはAttach APIが
有効な場合はVM起動時にfail-closedとする。
gateより前に指定するnative agentは、起動設定に含まれる信頼済みruntime componentとして扱う。その`Agent_OnLoad`や
gateの`ClassFileLoadHook`有効化前に実行される`VMInit` callbackによるclass定義はadmission gateの保証対象外であり、
Java Modに対する保護境界へ未信頼native agentを含めない。
この確認では`argv[0]`を除外し、Java launcherのmain class・`-jar`・module・source-file境界以降をVM optionとして
解釈せず、値を別tokenに取るlauncher optionも値tokenごと読み飛ばす。live regressionはAttach flagをmain argumentに
置いてもAttach無効化として誤認しないことを確認する。
この検証はnative `ClassFileLoadHook`と最終Java transformerの両方で行い、変更bytes、runtime image外の
bytes、application loaderの定義には適用しない。live JVM testは稼働中JDKと異なる有効なJDKを`java.home`へ
指定した状態で遅延bootstrap定義をcounter差分で確認し、後続native agentを指定したVMが起動時に拒否されること、
変更したruntime image bytesとruntime image外のbootstrap定義が実definition hookで拒否されることも確認する。
java.homeのdecoyは有効なJDKのruntime imageから抽出し、対象class bytesが稼働中imageと異なることを事前確認する。
Java verifierの拒否時は事前確保した不正class bytesを返し、transformer例外をno-opとして扱うInstrumentationの挙動や
拒否時の追加allocationに依存しない。
close操作はadmissionを先に閉じ、内部mutex取得をmonotonic deadlineまでpollする。leaseのdrainは待たないが、
競合mutexの取得には最大30秒かかり得る。drain待機はmutexを保持せず、atomic active-lease snapshotを
monotonic pollingするため、期限後のmutex再取得を成功扱いしない。live JVM testはInstrumentationImplの
registration monitorを競合させ、armとtransformer登録の同時実行を確認する。terminal publication中にthread-state
mutexを保持している間はpthread cancellationを無効化し、全mutex解放後に元のcancel stateへ戻す。

Phase 8.3では、HYBRID/FULL_JAVAで共有するworld rootのidentityと単一authority leaseを
定める。runtimeはJava worldを開く前にcanonical rootをclaimし、leaseをworldの
authorityが解放されるまで保持する。Linuxではrootからworldまで各directoryを
`openat(O_DIRECTORY|O_NOFOLLOW)`でwalkし、opened world directory descriptorに対する
OS lockをlease中保持する。identityのread/writeも同じdescriptor相対に固定し、pathを
再解決しない。これにより準備・claim中のsymlink/rename raceとsidecar lock unlinkによる
二重claimを防ぐ。childは同じdescriptorのduplicateを継承し、正常save完了までauthorityを
保持する。FDはclose-on-execでduplicateし、childのpre-execだけでinherit可にする。Java起動時の
native agentはMod初期化前にFD_CLOEXECを設定・読戻し確認するため、native fork+execの孫processへ
authority lockが漏れない。fork後にexecせずFDを保持する同一user processはこの保証に含まれず、
同じOS user権限で動く悪意あるModを隔離するsandboxではない。
child起動直前にvisible pathとheld inodeが一致することも確認する。さらにJava agentは
Minecraft 1.20.1の`LevelStorage.createSession`が通常どおり解決したworld pathを、Session構築の
直前に継承FD pathと照合する。一致時だけSessionが保持するPathをFD pathへ差し替え、
`directoryName`、canonical game directory、`--world`、`--universe`、バックアップ/user cacheの
配置は元の設定のまま維持する。不一致、agent適用失敗、またはpinned bytecode形状の変化は
worldを開く前にfail-closedにする。これにより起動時検査とworld fileの実アクセスが同じinodeに
固定され、child起動とSession作成の間のvisible path差し替えでも別worldへ書き込まない。
KnotClassLoaderは名前文字列だけで判定せず、system classloaderが解決したClass objectと
transform対象loaderのClass identityおよびその定義loaderを照合する。LevelStorageの別loader定義も
path guardの対象にし、認証済みKnotのhookとKnot上で実行されたredirectだけをready証拠にする。
これは同じOS user権限で動く悪意あるModからworld file自体を隔離するsandboxではない。埋込みJava
serverのlauncher threadはRust ECS resourceより長生きできるため、embedded runtimeのleaseは
process-globalに保持し、OS process終了まで解放しない。rootはJDKの`Properties.load`と同じ規則で解決した
`server.properties`の有効な`level-name`から決め、world rootを変えるCLI引数は拒否する。
解決したworld nameとcanonical game directoryを`--world`/`--universe`として固定し、
server.propertiesの再読込時に別rootへ切り替わる競合も防ぐ。新規worldには永続UUIDを
atomicに割り当て、壊れたidentityとidentityのない既存データはfail-closedにする。
ただしruntime専有の予約名
`.rs-fabric-world-identity.<canonical non-nil UUID>.tmp`に一致するregular fileは、
identityのatomic作成前に中断したtransaction metadataとして扱う。内容は書込み途中の可能性が
あるため読まず、削除もせず、新identityのUUID候補からだけ除外する。この予約名のentryが
あっても、この予約名と現在のleaseに一致するcompatibility backend lock entry以外の既存entryが
あればworldを採用せずfail-closedにする。予約名でもsymlinkやdirectoryなどregular file以外は拒否する。
identityのないrootを調査するentry数は、認証済みの
compatibility backend sidecar lockも含めて4096件までとし、超過時はidentityを作らずfail-closedにする。
そのためmacOS/Windowsではsidecar lockが上限の1件を使い、残留stageを置ける数が1件少ない。
これは中断したidentity作成を回復可能にしつつ、
既存world dataの暗黙採用と無制限scanを防ぐ契約である。
FULL_JAVAを起動する前にJava引数に使うUTF-8 universeとUTF-8 TMPDIRを解決し、Gradleが出力した
launch config・classpath・Loom launch configの内容attestationを照合してからworldをclaimする。
別runtimeが同じrootを同時にclaimできないことと、非defaultの`level-name`配下に
identityが作られることを別processの実行で確認する。leaseのBusy診断はOS lockの実際の
競合だけに使う。identityのない既存worldを暗黙に採用しない。
子の保存先が継承FDと同じinodeであることを実Minecraft 1.20.1 serverで確認し、
visible path差し替えを挟んだ別process probeではdecoyへ一切書かずfail-closedするか、
継承FD側だけに保存することを確認する。
FULL_JAVA supervisorは子のstdout/stderrを転送する。Minecraftの`Done`ログはreadiness証拠にせず、
固定された`MinecraftDedicatedServer.setupServer` bytecode上で、実際の`Done` logger invocationの直後かつ
唯一の成功return直前に挿入された認証済み`D` receiptを使う。readyにはこのreceiptに加えて、子ごとのprivate
readiness pipe上でnative agentが記録するSession hook適用とSession path redirectの順序付きacknowledgementを要求する。
さらにJava側は、固定された`ServerNetworkIo.bind`呼出しが戻った直後に、認証済みMinecraftの実際のbind引数と
effective `server.properties`を照合し、hostnameはMinecraftが既に解決したaddressを使う。hostnameを
Java bridgeやLinux supervisorで再解決しない。Nettyのfuture、`isActive()`、`localAddress()`はvirtual dispatchの
結果を信頼根拠にせず、native agentが記録されたNIO/Epoll server channelから実descriptorを取得する。
native agentはdescriptorを複製して、TCP stream socketであること、`SO_ACCEPTCONN`、`getsockname`の実address/port、
socket inodeを同期確認する。JDK17とpinned Netty版のchannel descriptor layoutもreadiness契約に含め、
クラスやfield構造が異なる場合はbindを証明せずfail-closedにする。成功したときだけ、実endpointとinodeを
認証済みprivate readiness pipeへ記録する。
Netty 4.1.82.Finalの`AbstractBootstrap`/`ServerBootstrap` bind producer、channel factory、
`DefaultChannelPromise`と完了状態を実装する`DefaultPromise`、NIO/Epoll server channelと実bind
pipelineのpost-Mixin class fingerprintも固定する。`syncUninterruptibly()`が依存する
`awaitUninterruptibly()`を早期returnするMixinを実起動fixtureで与え、実登録完了前のbindをreadyとして
扱わないことを確認する。
`AbstractBootstrap.initAndRegister()`では、`ChannelFactory.newChannel()`が作ったserver socket channelと
`EventLoopGroup.register(channel)`が返したfutureのchannelを、exact `DefaultChannelPromise`または
exact final `AbstractBootstrap$PendingRegistrationPromise` (superclassも固定済み
`DefaultChannelPromise`) の宣言済み `private final channel` fieldから直接読み、同一objectであることを
`doBind`へ戻る前に確認する。そのうえで試行単位のone-shot receiptをarmし、exact
`AbstractChannel$AbstractUnsafe.register0`の`doRegister()`成功後・registration promiseのsuccess前に
実channel registrationを記録する。bind futureのsuccessだけでなく、このreceiptと同じchannelおよび
実際のNIO/Epoll event loop identityをそろえた場合だけregistrationを証明する。future accessorや
event-loop accessorは証明に使わない。
さらに、固定した`AbstractBootstrap.doBind0`のentryで、同じ登録future・factory channel・完了済み
transport receiptを照合してからevent loopへ`channel.bind()`をscheduleする。正しいchannelを含む
既成功promiseを`EventLoopGroup.register()`から返しても、`register0`を通らなければsocket bindより前に拒否する。
NIO selector registration (`NioEventLoop.unwrappedSelector`) と、Epollの
`EpollEventLoop.add`→`LinuxSocket`/`Socket`/`FileDescriptor.intValue`→`Native.epollCtlAdd`の
descriptor registration chainも固定する。Epollではnative descriptor検査に渡すFDがNettyのregistration
で使われたFDと一致することを含め、`FileDescriptor.intValue()`差替えを実起動fixtureで拒否する。
`ServerNetworkIo`の全メソッドはfingerprintしない。constructor、`<clinit>`、`bind`、`stop`と、
それらから到達する同class helperのclosureに加え、`server`、`active`、`channels`、`connections`、
`DEFAULT_CHANNEL`、`EPOLL_CHANNEL`の宣言形状を固定する。これはevent-loop選択、external bind、
listener registry、shutdownのreadiness契約を保ちながら、gameplay tick、`getConnections()`、
`bindLocal()`と追加fieldをreadiness pinから外し、通常のgameplay/API Mixinを許す境界である。
固定された`ServerNetworkIo.bind` call siteは、bridge内の同期try/finally wrapperを通して
`ServerBootstrap.bind()`を実行する。wrapperは認証済みKnot callerとexact bootstrap receiverを検証し、
登録guardをそのreceiver/threadだけに有効化する。`AbstractBootstrap.initAndRegister()`は
`ChannelFactory.newChannel()`が作ったchannelと`EventLoopGroup.register(channel)`が返したfutureの
channelを、exact `DefaultChannelPromise`またはexact final
`AbstractBootstrap$PendingRegistrationPromise` (superclassも固定済み`DefaultChannelPromise`)の
宣言済み`private final channel` fieldから直接読み、同一objectであることを`doBind`へ戻る前に確認する。
登録確認はscope内で一度だけ成功できる。wrapperはbind futureを直接検証・捕捉してから元のfutureを返し、
正常・例外のどちらでもscopeを消去する。scope外のMod用Bootstrapと`LocalServerChannel`を使う
`bindLocal()`はreadiness検査に入らず、別の実起動positive probeで動作を確認する。`doBind0` guardは
exact channelにMinecraft bind registration attemptがarmされていない場合、Knot loader/caller認証より前に
returnする。これによりLevelStorage検証前に起動するMod PreLaunchからのLocalServerChannel bindを許し、
同じPreLaunch fixtureの実bind成功とLevelStorage hookより前の完了順序をlive smokeで確認する。
native descriptor検証は捕捉futureのchannelだけを対象にし、virtual`ChannelFuture.channel()`を証拠に使わない。
IPv4要求に対するLinuxのIPv4-mapped IPv6 socketは、
mapped prefixと要求IPv4 addressが一致し、`IPV6_V6ONLY=0`の場合だけ同じendpointとして認証する。
`MinecraftServer.getNetworkIo()`と`getWorlds()`もlifecycle control method fingerprintへ含め、dedicated
server subclassによる同名overrideも拒否する。bind producerのdecoy listener/promise、event-loop registration
futureのchannel差替え、同じfactory channelを含む既成功promiseの偽装、future accessor overwrite、
network-I/O/world getter overwriteを実起動fixtureで与え、
channel bindのschedule前に失敗し、
readiness BIND/READY、world load、成功saveの前にfail-closedすることを確認する。
Linux supervisorはreceipt内の同じinodeが`/proc/<child>/fd`で子に所有され、
`/proc/<child>/net/tcp{,6}`で記録済みaddress/portのLISTEN entryであることをready公開前に確認する。
空の`server-ip`はwildcard address、数値の`server-ip`はそのaddress、hostnameはMinecraftのbind引数として
渡された解決済みaddress、`server-port=0`は割当済みの非zero portとして検証する。
Nettyのbind producerを変更して成功futureだけを返すMixinと、NIO server channelのvirtual bind状態を
成功に偽装するMixinは、それぞれ変更対象Netty classのpost-Mixin fingerprintでmethod実行前に拒否する。
この確認自体はNettyのvirtual active/address状態をsocketの根拠にせず、捕捉した実channelのnative descriptorと
kernel listener tableを直接照合する。
このpipeはstdout/stderr markerや通常のexec子孫processからreadiness recordを分離するが、
Java child内の悪意あるMod/native codeが同じprocess内で継承FDへ直接writeする攻撃を認証・防止するものではない。
そのような同一OS user権限のModはPhase 8.3のsandbox境界外である。
hook recordは検証済みKnot上のtransform成功後、redirect recordはtransform時に検証したKnot
Class identity bitがtrueで、解決したpathと継承FDのinode一致を確認した後だけ送る。stdout/stderrの
markerは診断用としready根拠にしない。子の出力はsupervisor出力と行頭で識別できる形に転送し、
偽markerをFileDescriptorへ直接書くMod fixtureでもready前提が変わらないことを
実起動で確認する。readiness pinはstartup・lifecycleのcontrol method本体と固定Fabric callback、
world load・socket bindのreadiness closureを保護する一方、通常のgameplay methodへ再帰的に広げない。
追加のno-op tick Mixinを有効にしたFULL_JAVA実起動でready、login、save、reconnectが成功し、
authority・session・bind・lifecycleのoverwrite fixtureが引き続き拒否されることを確認する。
world session生成前に
失敗したchildが誤ってexit code 0を返す場合も、
server-ready前の終了は失敗として呼出元へ返す。supervisorはpipeのEOFではなくJava child自身の
終了を監視し、終了後のstdout/stderr回収には上限を設ける。childがexecした孫processがpipeを保持しても、
world leaseの解放を妨げないことを確認する。実Minecraftでplayer NBT保存と同一UUIDの
再ログインを確認する。
identityの新規作成では内容をflushしてからatomicに公開する。POSIXではdirectory metadataも
syncし、Windowsでは既存identityを置き換えないwrite-through moveで公開する。
このleaseだけではPhase 8 Fの証明にならず、後続のsupervisor/FULL_JAVA起動も同じ
identity・profile・排他契約へ参加させ、world/player/Mod stateのflushと再接続まで証明する。
macOS/Windowsの既存embedded P4起動は、canonical path確認と永続sidecar file lockを使う
互換backendで維持する。このbackendはLinuxのdescriptor-relative race proofを主張しない。
FULL_JAVAはparent-death save contractを実装・実証したLinuxだけで有効にし、他OSではworldを
claimする前に拒否する。Phase 8.3のpath-race保証を他OSへ拡張する場合は、そのOSのnative
handle-relative traversalと別process integration proofを追加する。

### Phase 9

Createを巨大Java islandとして動かす。

### Phase 10

Createをspatial/type単位へ細分化。

### Phase 11

Create hotspot nativeization。

### Phase 12

Optional semantic Nativeizer/AOT研究。

---

# 45. 最初の重要PoC

最初にやるべきPoCはCreateではない。

次の六つ。

```text
A. Fabric Modなし
→ JVM 0
→ Rust 100%

B. 起動時だけ動くFabric Mod
→ JVM initialize
→ runtime Rust ≈100%

C. Tick eventを1つ登録するFabric Mod
→ listener interestがあるtickだけRustからFabric eventへ入る
→ 本物のMinecraftServer objectとMixin stateをRust/Java間で往復確認
→ listenerのないtick処理はRust fast path

D. Fabric eventとMixin
→ callbackに本物のpost-Mixin Minecraft Java objectを渡す
→ object identity / Mixin state / Java側のfield変更を維持
→ RustとJavaの両側から同一world stateを確認

E. HYBRID未検証Modpack
→ worldを開く前にFULL_JAVAを選択
→ 通常のMinecraft 1.20.1 Fabric serverとして起動・接続できる
→ live authority switchを使わない

F. HYBRID実行中に安全なdomain promotionができないruntime requirementを検出
→ safepointでworld / player / Modの永続stateをflush
→ supervisorが同一worldをFULL_JAVAで再起動
→ 保存内容とプレイヤー状態を確認して再接続
```

この六つが成立すれば、

> **Java干渉度可変architectureそのもの**

が証明できる。

その後Createへ進む。

---

# 46. 「完全互換」の意味

Architectureとして目標にするのは、

> **native化できないJava behaviorを捨てず、Java executionへfallback可能であること**

である。

ただし、

> 任意のFabric Modが初日から100%完全互換

を保証できるという意味ではない。

特に、

```text
Unsafe
native JNI
custom ClassLoader
runtime instrumentation
weird reflection
cross-thread Minecraft mutation
```

などはPlannerを保守的にする。

そのようなModではJava Envelopeが巨大になり、最悪Full Javaへ落ちる。

それでも、

```text
unsupported
→ crash
```

ではなく、

```text
unsupported
→ Java
```

を設計原則とする。

---

# 47. Architectureの最大の利点

この構成では、

```text
Nativeization成功率
```

がプロジェクトの生死を決めない。

仮にCreateを10%しかRust化できなくても動く。

50%ならさらに速くなる。

90%まで行けばPure Rustに近づく。

つまり、

```text
compatibility
```

と、

```text
native coverage
```

を分離できる。

これは非常に重要。

---

# 48. Scope Boundary

以下は完成条件にしない。

```text
Java VM再実装
Mixin Rust再実装
Fabric Loader Rust再実装
arbitrary Java bytecode compiler
GC semantics再実装
invokedynamic完全native化
reflection完全native化
```

それらが必要になった時点で、

> Java-to-Rust Compiler / JVM Project

へ変質する。

このプロジェクトではJVM fallbackを残すことでそこへ進まない。

---

# 49. Final Architecture

最終イメージ:

```text
                        Fabric Modpack
                              │
                        Real Fabric/Mixin
                              │
                   Startup Interference Map
                              │
                              ▼
                    Adaptive Runtime Planner
                              │
                    Execution Mode Selector
           ┌──────────────────┼───────────────────┐
           │                  │                   │
       RUST_ONLY           HYBRID              FULL_JAVA
           │                  │                   │
      Rust runtime      Rust + Fabric JVM    Minecraft Java server
      no JVM             Java islands         + Fabric / Mixin
           │                  │                   │
           └──────────────────┼───────────────────┘
                              │
                 Stable object / state contract
                              │
                        Minecraft World

Unexpected runtime requirement
            │
            ▼
Execution Supervisor: quiesce → save/flush → stop
            │
            └──────── restart as FULL_JAVA

Runtime examples:

No Mods
Rust ████████████████████ 100%
Java

Light Fabric Mod
Rust ███████████████████░  97%
Java █                     3%

Create idle
Rust ██████████████████░░  90%
Java ██                   10%

Create factory
Rust █████████████░░░░░░░  65%
Java ███████              35%

Extreme Java Modpack
Rust ██████░░░░░░░░░░░░░░  30%
Java ██████████████       70%
```

その割合はMod listだけでなく、

> **現在ロードされているworld、chunk、entity、block entity、event、contraption、player activity**

によって変化する。

---

# 50. Final Recommendation

このArchitectureを採用する。

ただし実行中可変は、

> **任意stateをRust↔Java間で自由に往復させる**

ものにはしない。

代わりに、

> **Rustをdefaultとし、必要になったexecution domainをJavaへ昇格させる。**

そして、

> **Java-dependent domainが消えれば、その分だけ実際のJava workloadも自然に消える。**

というモデルにする。

この方式なら、

```text
Fabricを導入しただけ
```

でRustの性能優位を失わない。

Createを入れていても、何もCreate machineryが存在しない場所ではほぼRust。

巨大factoryへ近付けばJava比率が上昇。

contraptionが消えたりchunkがunloadされればJava比率が低下する。

したがってプロジェクトの本質は、

> **Rust serverへJava compatibility layerを載せること**

ではない。

> **Rust 100%のMinecraft runtimeに、必要なJava semanticsが局所的・動的に侵入してくるruntimeを作ること**

である。

これを最終アーキテクチャの中心思想とする。
