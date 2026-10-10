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
The runtime also pins Fabric Loader `0.19.5` by SHA-256
`93044e4dd46de5d8136701292f05e868da096d2c9fddb4793e4fdbcc63efc695`: the Dev
Launcher may append that archive to the system loader after agent startup, and
it becomes trusted infrastructure only after its digest, `fabricloader`
metadata ID, system loader identity, and class-entry bytes all match.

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

Compatibility JVMのagentはFabric Mod初期化前に`Thread.start()`のbootstrap-visible
gateを有効にし、Mod initializationから作られるthreadも実行前に捕捉する。
thread callerはStackWalkerが返す実Class identity、ClassLoader、ProtectionDomainの
code sourceでMod artifact由来かを分類し、package/class名prefixで信頼しない。
server起動後は未観測class定義と既存classの再定義/再変換も監視する。class
definition transformerはclassが実行可能になる前にRustへ一度だけrequirementを通知し、
unknown classとretransformationを拒否する。

`MethodHandles.Lookup.defineHiddenClass*`は通常のClassFileTransformer callbackを発生させないため、
bootstrap-visible gateをJDK 17の`Lookup.ClassDefiner.defineClass(boolean, Object)`直前へ挿入し、
factory経由と`ClassDefiner`直接構築の双方を同じ実行前境界で判定する。hidden flag、保存されたLookup、
class bytesをgateへ渡し、named class定義にはhidden classの例外を適用しない。既知artifactと既知loaderから
呼ばれたJDK `InnerClassLambdaMetafactory`のlambda class生成だけは、host classがstartup inventoryに
含まれる場合に許可する。
Modやlibraryが`LambdaMetafactory.metafactory/altMetafactory`を直接呼ぶ場合は、
正確な`ClassDefiner`からLambdaMetafactoryまでのstackに加え、実caller classとLookup hostの双方が
非hidden classで、同じ非null ClassLoader・Module・一意な凍結済みartifact entryを持つことを確認する。
両entryのartifact identityが一致する場合だけ許可し、同じloader/nameが複数artifactにある曖昧な対応は拒否する。
Java origin indexとnative definition snapshotの両方がこの関係を独立に検証する。
Fabric Loader 0.19.5の実起動では、`MinecraftGameProvider.initialize`がMod discoveryより前に
Log4jを初期化し、`ServiceLoaderUtil`から複数のLookup hostを使う直接metafactory呼出しが発生する。
実サーバーの起動ログではLookup hostとしてLog4j APIの
`PropertiesUtil$Environment`、`ProviderUtil`、`ServiceLoaderUtil`、`SortedArrayStringMap`、
`StackLocator`、`Strings`と、Log4j Coreの`ThreadContextDataInjector`、`WatchManager`が確認された。
Core側の呼出しはLog4j APIの`ServiceLoaderUtil`をcallerに使い、Lookup hostは別のCore archiveに属する。
さらに実起動ではLog4j Coreの`PluginCache`、`PluginRegistry`、`ClassLoaderContextSelector`、
`BasicAuthorizationProvider`、`LoggerContext`、`FastDateParser`に加えてMojang loggingの`LogQueues`も、
同じlogger初期化中に
lambda classを生成する。個別host列では起動経路を網羅できないため、P8ではこの一点に限って許可根拠を
固定host列から固定artifactとclass entryの検証へ拡張する。

agentは正確な`setupLogHandler(FabricLauncher, boolean)`入口で、初期化を行わずcallerと9個の既知Lookup hostの
Class identity、同じtarget loader/module、resolved archive内の一意なentry、およびLog4j API/CoreとMojang loggingの
完全なjar SHA-256を
照合してseedを作る。seedに保持する一時origin indexは、追加hostの定義直前にも、同じKnot loader/module、
固定されたlogging artifact identity、archive内のclass entry bytes一致、resolved classpath上の一意性を検証する。
通常の`invokedynamic`ではJVMが選んだhost classをこの条件で認証する。setup中はcallsite ownerとLookupが
同一のself-pairとなる通常bootstrap経路も、9個のseed済みServiceLoader host identityとそのartifact IDに完全一致する場合だけ許可する。
このbootstrap経路の許可は`setupLogHandler`の正常returnで閉じるseedに従い、一般のsame-artifact self-pairへ拡張しない。
別artifact間の明示的callerは
`ServiceLoaderUtil`と9個の既知Lookup identityの完全なseed組合せに限り、setup中だけ許可する。
同じ固定logging artifact内の一般の明示的caller/hostは、両方のclass entryが一致し、同じ固定artifactに
属する場合だけ許可する。ただしpublic `ServiceLoaderUtil.loadServices(Class, Lookup)`経路では、
callerとLookup hostが同じLog4j API jarにあってもLookupの所有者をartifactだけで証明できないため、
seedで認証した正確なbootstrap pair以外は拒否する。seed閉鎖後の同じartifact借用もJava gateとnative gateが拒否する。
Java gateはnative ClassDefiner authorizerより先に実行されるため、Modのlive probeではJavaの拒否markerと未実行のprovider initializerを確認し、
native側はseed pair policyのC unit testと起動中の許可/拒否markerで確認する。
Mod artifact、Mod caller、別loader、別module、重複class entry、変更されたarchiveはこの例外に入らない。

終了時のLog4j formatter pathもseed closure前に代表的なmessageを実際に生成して暖機する。
この初期化では`ParameterizedNoReferenceMessageFactory`から`ParameterFormatter.<clinit>`のdirect
LambdaMetafactory callsiteへ進むため、`ParameterFormatter` identityも初期化せず追加の専用warmup identityとして捕捉する。
これはServiceLoaderUtilがcallerから受け取る9個のLookup集合には含めない。
seed open中に限り、`PropertiesUtil$Environment`または`ParameterFormatter`の正確なcaptured Class identityが
callerとLookupの双方で同一となるself-pairを許可する。どちらも同じKnot loader/module、callerと同じpin済み
Log4j API artifact ID、固有entry digestを持つことをJavaとnativeが照合し、ParameterFormatterの許可には
専用markerを出す。一般のLog4j host pairや`ServiceLoaderUtil`が受け取る借用Lookupはこの暖機例外に含めず、
seed closure後は両self-pairも許可しない。ライブtestはParameterFormatterの実hidden-class生成がseed window内に
Java/native双方で許可され、formatter warmup後にseedが閉じ、その後の借用LookupがJava gateで拒否される順序を確認する。
seed matcherが失敗した後のgeneric same-artifact fallbackも、この二つのself-pairをJavaのClass identity/name検査と
nativeのsame-Class/signature検査で明示拒否する。9個のServiceLoaderUtil借用Lookup集合からParameterFormatterを分離し、
ModがそのLookupを渡す実行probeは、Java gateの拒否と未実行provider initializerを確認する。Java gateの順序上、
この拒否ではnative ClassDefiner authorizerへ到達しない。native unit testはLog4j warmup self-pairのidentity/artifact/lifetime条件と
ServiceLoaderUtilの未seeded Lookup pair拒否を確認し、startup live testはParameterFormatter self-pairがnative seed matcherを通過することを確認する。

Log4j 2.19.0のJVM shutdown hookが呼ぶ
`DefaultShutdownCallbackRegistry$RegisteredCancellable.cancel()`にも、同method内の`invokedynamic` predicateを
起動中に一度リンクする専用warmupを設ける。これは9個のServiceLoader Lookup集合へ追加せず、別のseed identityとして
exact Class、Log4j Coreのpinned artifact digest、固有class entry、loader/module、artifact IDをJavaとnativeが照合する。
seed open中の同一`RegisteredCancellable` Class self-pairだけを許し、隔離したCollectionにそのinstanceのSoftReferenceを一つ置いて
実際の`cancel()`を呼び、predicateがhookを除去したことまで確かめる。ServiceLoaderUtil経由、別のLog4j class、seed closure後の
同じself-pairは許可しない。`setupLogHandler`正常returnによるseed closeは変更せず、Log4j registry全体を先に実行せず、
本来のJVM shutdown hookを通常どおり最後まで走らせる。

entry hookは有効な引数であるlauncherだけを渡し、provider identityは認証済みのstack frameから取得する。
seedは`setupLogHandler`の各正常return直前に閉じる。Java gateがlifecycle write lockでseed利用を停止し、既存Java readerを排出するが、
この時点では一時origin indexを保持する。native gateはJava policy callbackより前に取得したseed admission leaseを閉じ、
Java policy成功後からnative ClassDefiner ticketのsink/cancel完了までを排出する。両方のreaderがなくなった後にだけ一時origin indexを解放し、
どのMod `preLaunch` entrypointよりも前に例外のborrow期間を終える。閉鎖hookはlocal変数に依存せず、
Java StackWalkerとnative JVMTIの両方で正確なFabric frame列を再認証する。
logger handlerがなく`setupLogHandler`が初期化前に戻る場合も、その正常returnでseedを閉じる。native gateはFabricの正確な
`initialize`→`setupLogHandler`呼出し列、caller identity、9個のanchor Lookup identityと個別artifact IDに加えて専用
ParameterFormatter identity/artifact IDとshutdown-cancellation identity/artifact IDを再検証する。
artifact IDは初期化前と完全snapshotで同じ安定したorigin keyを使い、`SERVER_STARTED`時の完全なnative origin snapshotでも
9 anchor class、専用ParameterFormatter identity、およびshutdown-cancellation identityが対応する一意なartifact IDを持つことを確認してからruntime policyをarmする。
seedのnative weak-reference部分はsetupの正常returnでseedを閉じた後、`SERVER_STARTED`時に完全snapshotと
各Class identity/artifact IDを照合し終えた直後、policy armより前に解放する。arm時のidentity照合に限って保持し、
weak referenceのためClassLoaderやClassを生存させない。照合に失敗した場合はterminal/disarm時にも解放する。
通常の`invokedynamic`経路はこの直接呼出し例外を使わず、既存のBootstrapMethodInvokerと最終callerの
厳密なframe chainを維持する。
JDK自身の高arity exact invoker生成に必要な
`InvokerBytecodeGenerator`由来のLambdaFormは、callerがbootstrap-loadedの同クラスで、host classも
bootstrap-loadedの場合に限り許可する。この例外はbootstrap hostに限定され、application/Mod hostの
hidden class定義には適用しない。任意のModによるhidden class生成は拒否する。
例外判定は`InvokerBytecodeGenerator.loadMethod(byte[])`だけでは成立しない。final `ClassDefiner` sinkから
辿るstack frameで同メソッドと、JDK 17の
`generateCustomizedCode(LambdaForm, MethodType)`、`generateLambdaFormInterpreterEntryPoint(MethodType)`、または
`generateNamedFunctionInvoker(MethodTypeForm)`のClass identity・method name・descriptorに一致させ、さらにその
直上のframeを各entrypointのJDK caller（`LambdaForm.compileToBytecode()`、`LambdaForm.prepare()`、または
`LambdaForm$NamedFunction.computeInvoker(MethodTypeForm)`）と照合する。
これらのentrypointが内部で生成したclass bytesを渡す直接呼出しだけを許可し、Modが`IMPL_LOOKUP`でprivate
`loadMethod`を呼びcrafted class bytesを渡す経路、および`ClassFile.newInstanceNoCheck`とprivate
`ClassDefiner`constructorを使ってgateを迂回する経路は、JVM class definition前に拒否する。hidden flagを
外してbootstrap Lookupからnamed classとして定義する同じ経路も拒否する。両経路のcrafted `<clinit>`
markerが未実行であることと、高arity exact invokerによる実JDK LambdaForm生成を許可することを実JDK 17で
確認する。
この正確なJDK LambdaForm経路は未信頼Mixin frameを含むAPI呼出しから発生した場合も、Modが供給したclass bytesではないため
候補としてnative verifierへ渡す。bootstrap host、JDK生成frame、class shapeとbytesの独立検証が揃わないcandidateは拒否する。
Mixin frameだけを理由にこの検証済みJDK出力を拒否すると、lifecycle invokerなどの本来の認証拒否より先にJVMが停止するため、
untrusted callerの一般hidden class生成を許可する例外にはしない。

呼出しstackと実JDK 17.0.20.1+1の起動観測から、Log4jのcaller-sensitive MethodHandle生成は
`MethodHandleImpl$BindCaller`のJDK固定`INJECTED_INVOKER_TEMPLATE`を使ったhidden helperを必要とすることを確認する。
この経路だけは`ClassDefiner.defineClass(boolean, Object)`、その単一引数overload、
`BindCaller.makeInjectedInvoker(Class)`、`BindCaller$1.computeValue(Class)`の正確なclass/method identityとdescriptor、
生成名`lookupClass.getName() + "$$InjectedInvoker"`を照合して許可する。native gateはpremain中に凍結した
JDK template bytesとの完全一致、hidden flag、`initialize=true`、`classData=null`も独立検証する。
hostがMod由来であっても、Mod bytesを使う一般hidden definitionとは異なり、この固定JDK helperだけを許可する。

Minecraft 1.20.1のJFR event登録も、通常起動時にJDK `EventHandlerCreator.makeEventHandlerClass()`から
named handler classを生成する。これを実サーバー起動で確認したため、JDK 17.0.20.1+1に限る追加例外を設ける。
bootstrap-loaded `jdk.jfr.internal.handlers.EventHandler` lookup、`STRONG_LOADER_LINK` flags、
`initialize=false`、`classData=null`、`EventHandler` + event ID + timestamp + PIDのJFR生成名、
および`ClassDefiner`→`Lookup.defineClass`→`SecuritySupport$6.run`→`AccessController`→
`SecuritySupport.defineClass`→`EventHandlerCreator.makeEventHandlerClass`の隣接frame列を照合する。
Java gateとnative gateがそれぞれstackを検査し、native側は一回限りticket内のbyte snapshotもclass definition sinkで照合する。
JFR生成名を装ったMod classの直接定義はこのJDK frame列を持たないため拒否する。他のnamed class definitionは引き続き拒否する。

Phase 8の実起動では、class-origin inventoryがrecord keyを構築する過程でJDK 17
`ClassSpecializer`がbootstrap loaderへ`java.lang.invoke.BoundMethodHandle$Species_L...`をnamed definitionすることも確認した。
これはJDKが通常のMethodHandle処理から型キー`L`と`L/I/J/F/D`で生成するspeciesであり、一般のnamed class許可にはしない。
bootstrap `System$2.defineClass`から`ClassSpecializer$Factory.generateConcreteSpeciesCode/loadSpecies`、
`ClassSpecializer.findSpecies`、`BoundMethodHandle$SpeciesData.extendWith`へ続く完全なstackとJDKの固定source文字列をnative gateが
definition sinkで検証する。Java transformerは`L`始まりのspecies名、JDK生成のclass version/superclass/source/field/method layoutを検証し、
同じJDK stackをnative gateへ照会する。native側はClassLoader.defineClass1のsinkでもstackを再検証する。
同名class、非bootstrap loader、別generator、crafted bytesによるdefinitionは許可しない。

実Minecraft起動では、JDK 17 `Proxy$ProxyBuilder`が`System$2.defineClass`から`ClassLoader.defineClass1`を呼び、
Fabric/MixinExtras起動時にproxy stubを生成する。これは上記の通常Knot/Mixin loader経路を通らないが、
bytesはModから渡されず、固定JDKのProxyBuilderが生成する。JDK 17の固定bytecodeでは、生成名はpublicかつexported
interface用の`jdk.proxyN.$ProxyN`、publicだが非exportedなinterface用の`com.sun.proxy.jdk.proxyN.$ProxyN`、
またはnon-public interfaceと同じpackageの`<interface-package>.$ProxyN`であることを確認した。
そこで、このJDK 17経路だけは
bootstrap-loaded `System$2.defineClass`、`Proxy$ProxyBuilder.defineProxyClass/build`、
`Proxy.lambda$getProxyConstructor$0`、bootstrap `Proxy$$Lambda`、`AbstractClassLoaderValue`、
`Proxy.getProxyConstructor/newProxyInstance`の正確なframe identityとdescriptor、および
これら3形式に合致する`$Proxy`と10進数字のclass名をnative gateとClassFileLoadHookで照合して許可する。
callerがModから呼んだかどうかは権限根拠にせず、JDK自身の固定generatorと生成namespaceに限定する。
実際のpackageはJDKが受け取ったinterfaceから選ばれるが、Modがproxy bytesを直接供給する経路や他のnamed class定義は引き続き拒否する。

MixinExtras 0.5.5の`LocalRefImpl`も通常起動で遅延生成されるため、その1クラスだけnamed-definition admissionを追加する。
許可は固定したMixinExtras artifact class digest、exact `GeneratedImplDummy` hostとloader、生成名、ASMで検証した
class shape、およびlate injectionから`ClassGenUtils`に至る正確なMixinExtras/reflection/hidden-lambda call chainがすべて一致する場合に限る。
bootstrap Java gateとnative gateはstackを独立に検査し、native gateはone-shot permitに保存したloader・name・byte snapshotを
class definition sinkでも再照合する。Modが直接呼ぶ`ClassGenUtils`、`LocalRefClassGenerator`、Lookups、または同名classは
許可しない。他のMixinExtras生成classおよびnamed `Lookup.defineClass`は引き続き拒否する。

`ServerLifecycleEvents`の公開invokerはsubscriberを呼び始める前のfanout境界で認証する。
Mixin priorityだけでは同順位・高順位のhandlerに順序を奪われるため、Instrumentationのpost-Mixin class transformerが
Fabric APIの正確なlifecycle fanout class/method descriptorを確認し、実装bytecodeの先頭と正常returnに
authorization/completion callを挿入する。target methodのsignatureが変わる場合はclass definitionをfail-closedで拒否する。
正確なfanout methodとhidden invoker、`MinecraftServer`内のFabric Mixin handlerから対象`runServer`/`shutdown`への
隣接frame列が一体で存在しない場合、最初のsubscriberより前に拒否する。Fabric lifecycle adapterはlistener method
referenceも同じframe列内に確認し、その後にだけ`SERVER_STARTED`/`SERVER_STOPPED`通知を認める。
Modによるevent invoker直接呼出しやbridge method反射呼出しは、実Minecraft serverのlifecycle frame列を持たないため拒否する。
同順位・最大priorityのPhase 8 Mixin fixtureでも、post-Mixin gateがhandlerより前に実行されることをlive testする。
Mixin適用後のmethod単位で`@MixinMerged` ownerと、そのMixin class entryを読み込んだ正確なMod originを凍結する。
Mixin handler由来のlifecycle callbackとthread startは、対象Minecraft methodのframeに加え、正確なMixin owner、
source artifact、Mod IDも照合する。handler名suffix、target package、Mixin後のMinecraft ClassLoaderだけでは認証しない。
Loom development runではFabric Modの`build/resources/<sourceSet>` rootに対応する
`build/classes/java/<sourceSet>`を同じModのclass originとして固定し、jar実行時と同じentry digest検査を行う。

Platform ClassLoaderはclass-origin transformer admissionの対象外なので、platform-loaded Lookupからのnamed
`defineClass`もClassDefiner入口で直接判定し、実行前にrequirementを通知して拒否する。
既存classの再definition/retransformationはbootstrap/platform classを含めoriginにかかわらず拒否する。
Bridgeの反復server-thread check、task submission、Rust tick dispatchはcapture時に作ったMethodHandleを使い、
JDK reflection inflationによる名前付き`GeneratedMethodAccessor`のruntime生成を避ける。

起動時class profileはartifact path、定義ClassLoader、各`.class` entry名と元archiveのSHA-256を固定する。
新規named classのadmissionはCodeSourceとloaderだけで決めず、まず現在のarchive entryを凍結済みdigestと照合する。
Fabric Knot loaderではresource URLもCodeSource originと一致させ、`FabricLauncher.getClassByteArray(name, true)`が返す
pre-Mixin bytesのSHA-256をClassFileTransformerへ届いた実bytesと照合する。ClassTweakerのtarget setと全targetの
pre-Mixin digestはprofile capture時に固定するため、既存targetのAccessWidenerVisitor変更もadmissionを通らない。
全targetのsnapshot出力を二度取得して一致を確認し、profile中の変異もfail-closedにする。server環境でFabricが
除外するclient-only targetにはdigestを与えず、runtime admissionでも拒否する。非targetは固定したClassTweaker
target setが変化していないことを照合した上でpre-Mixin出力を取得する。
Fabric以外のloaderでは実bytesを元archiveの凍結digestと照合する。既知artifactへのclass追加・既存entry内容の変更は、
loaderが一致しても許可しない。
guard arming時には許可済みの`(ClassLoader identity, internal class name, SHA-256)`規則をnative所有の不変tableへ複製し、
定義sinkでもJava origin indexとは独立に同じloader・name・bytesを照合する。ModがreflectionでJava側のloader-origin
collectionへ未知loaderを追加してもadmissionは変化せず、実JVM fixtureで`<clinit>`前の拒否を確認する。
Fabric Loader APIは
Instrumentationの実loaded-class一覧から定義元ClassLoaderを特定し、そのloaderでMod originを取得する。
Mod origin inventoryが不完全な間はadmissionを許可せず、完全になるまで再取得する。

Mixin pluginやMinecraft本体は最初のclass変換中にJDK `LambdaMetafactory`を使ったhidden classを
生成することがある。Minecraft host classは、Fabric resolved classpath上の一意なarchive entry、正確なtarget
ClassLoader、照合済みResource URL、変更されていないClassTweaker profileが揃う場合に限りこのJDK生成経路を使える。
`SERVER_STARTED`時点のruntime guard armingまでMod origin一覧のcaptureを遅らせてはならない。
verified Fabric Loader 0.19.5の`Knot.init(String[])`をinstrumentし、
`FabricLoaderImpl.invokeEntrypoints("preLaunch", ...)`の直前でMod artifact一覧をrefreshする。
この境界はFabric LoaderのMod resolution/freeze、ClassTweakerとMixin transformerの初期化、launcher classpathのunlock後で、
最初のMod `preLaunch` entrypointとそれが要求するclass transformationより前にある。
preLaunch entrypoint class自身やMixin plugin classが最初のMixin変換対象になる場合も、class loadingを始める前にinventoryを確定する。
class identity、loader、archive entry digest、Fabric Loaderの正確なmethod descriptorを照合し、
Mod pluginが動く前にinventoryを確定する。captureが完了しない場合はMod entrypointを呼ばずfail-closedにする。
runtime dispatcherとnative definition rulesのarm時点は従来どおり`SERVER_STARTED`の直前とし、
ここではstartup inventoryを準備するだけにする。

ここでいうunknown classは、起動時に解決したModpack/classpath artifactにclass entryが
存在せず、ClassFileTransformerへ届いたbytesがFabric pre-Mixin digest（Fabric Knot loader）または
元archive digest（その他loader）と一致せず、または起動時に
観測していないClassLoaderから定義されるclassを指す。guard arming中も先行thread-origin
inventoryをprovisional allowlistとして使うが、class name・artifact・loaderだけで未知bytesを許可しない。
既に定義されたMixin適用済みclass identityはguard arming時に
`Instrumentation.getAllLoadedClasses()`が返す実loaded `Class<?>`からだけ記録する。
transform callbackはdefinition成功を証明しないため、callbackで見ただけのname/loader identityを
startup classとしてgrandfatherしない。arming後の新規definitionは毎回origin、loader、frozen byte digestを
検証する。arming後に初めて
Mixin変換され、凍結済みFabric pre-Mixin bytesと異なるlazy classは、正当なMixin出力を独立検証できないため
実行前に拒否してRustへrequirementを通知する。runtime-generated classや新しいClassLoaderも同様に
実行前に拒否する。
既存classのredefinition/retransformationはbootstrap/platform classを含めoriginにかかわらず拒否する。

安全にobject/type/chunk domainへ昇格できないrequirementではlive authority switchを
行わない。Rust dispatcherをquiesceし、通常のserver stop/save hookを呼び、
`SERVER_STOPPED`とlauncher thread終了の両方を待つ。server起動前のMod initializerで
失敗した場合に限り、Minecraftの`runServer`がworld loadへ入っていないこととlauncher
thread終了を確認して新規worldをFULL_JAVAに作らせる。`runServer`開始後の起動失敗は
通常のsave完了を証明できないためchildを起動せずfail-closedにする。

FULL_JAVA childより前に埋め込みCompatibility JVMを破棄し、launcherとMod由来threadを
残さない。保存済みworldはMinecraftServerが解決した実際のworld root pathを使って
`level.dat`を確認する。Rustが確定したcanonical world rootをFULL_JAVA childへ渡し、
`runServer`がworldを開く前にMinecraftServerが解決したrootと一致することを検証する。
`server.properties`の`level-name`変更で別directoryへ向いたchildはworld open前に拒否する。
probe未指定のMod initializerは`server.properties`を読む前提を持たず、active world pathは
MinecraftServer lifecycleから取得する。observer reportの書込み失敗、JVM破棄失敗、save完了失敗、または
child起動失敗は成功扱いにせずfail-closedで終了する。
埋め込みMinecraftDedicatedServerのconsole readerはhost processのstdinを共有しない。
Fabric launcherの`main`はserver threadを開始してすぐ戻ることがあるため、入力隔離はlauncher終了ではなく
`SERVER_STOPPED`の全callback完了後にEOFで解放する。worldを開く前のstartup failureではlauncher終了後に解放する。
これによりstopped JVMのterminal class gateがconsole command用classの遅延定義を拒否する競合を防ぎ、
FULL_JAVA childの標準入力も保持する。
`SERVER_STOPPED`後はin-flight thread判定と直列化してguardをdisarmし、保持していたMod
artifact/ClassLoader参照を解放する。それ以後のMod shutdown listenerによるthread startが
停止済みruntimeへの新しいrequirement callbackを発生させてはならない。停止後の新しいMod-origin
thread startはRust callbackを呼ばず、Thread.run実行前にterminal gateで拒否する。terminal判定には
artifact pathとfrozen class-entry digestだけを保持し、ClassLoader参照は保持しない。
Thread/ClassDefinerに挿入済みのgateはSERVER_STOPPED後も再transformで除去できず、試行をRust callbackなしで拒否する。
Log4j shutdown hookはMinecraftのworld save/closeおよび`SERVER_STOPPED` fanout後も通常どおりJVM終了時に実行する。
そのhookが呼ぶ`RegisteredCancellable.cancel()`の唯一のhidden predicate callsiteは早期seed中に既にリンクされているため、
terminal class admission後にLog4j registryを実行したり、snapshot/ClassLoader参照を保持したりする例外は設けない。
SERVER_STOPPED後のnamed ClassDefiner呼出しはlookup hostが既知のMinecraft/Fabric/JDK classでも一律に拒否する。

Bridgeのsupervisor-only JNI entryはJava stackにBridge外のcallerがないことを検証し、Modの直接・反射呼出しが
supervisor状態やone-shot claimを変更する前に拒否する。この検査は任意native libraryの識別やsandboxを行うものではない。
native JNIから任意のJNI callを行うModを同一プロセスのHYBRID guardで隔離することはできないため、そのModは
world open前にFULL_JAVAを選択する。native codeを含むModの安全性をJava call-stack gateで保証してはならない。

Phase 8 live smokeは、別々のFabric runでruntime class definition、class
hidden class definition（JDK 17 `Unsafe`/`IMPL_LOOKUP`からのcrafted generator/`loadMethod`攻撃と
direct `ClassDefiner` constructor攻撃、platform-loaderへのnamed class定義攻撃を含む）、
post-Mixin `MinecraftServer`と同じbinary nameを持つ改変classをprivate `Lookup#defineClass`と
direct JNI `DefineClass`から定義しようとする攻撃を含める。両経路ともクラス初期化前に各gateで
拒否し、live serverのclass identityとMixin markerが保たれることを確認する。
class retransformation、Mod initialization中のunknown thread、およびそのrejectionで
Mod startup自体が失敗する経路を発生させる。Mod thread fixtureは`net.minecraft.*`の
package名を装い、同名classを別ClassLoaderでも定義する。さらに、実lifecycle setup permit発行後かつ
platform-loader named-definition fixture hostはguard arming前にJRTからロードしてprobe setupを分離する。
guard arming後には未ロードであることをInstrumentationで確認した`com.sun.security.auth.module.NTSystem`を
通常ロードしてnative ClassLoader sinkのbyte-exact admissionを通し、native sink markerに同class名を記録する。
ロード後にはInstrumentation上のclass identityとplatform loader identityを再確認し、
同じresourceの改変bytesをnative exact-JRT predicateが拒否するpositive/negativeを確認する。
Fabricの本物の`SERVER_STARTED` handlerより前に、Fabric handler suffixを偽装したMod Mixinから
公開event invokerを呼ぶ経路と、`MinecraftServer.tick`へmergeされたMod Mixinからworker threadを
起動する経路を別々に実行し、前者はadapter認証時に拒否、後者は`Thread.run`前に`unknown-thread`へdeoptする。
thread worker bodyが動かず、world save/stop後に同一worldをFULL_JAVAで再起動できることも検証する。各runで実行前拒否、
package-prefix spoofの拒否、既知host classからの遅延lambda hidden class生成の許可、
single-shot requirement通知、Hybrid dispatch停止を確認し、running serverは通常の
world save/stop、信頼済みMinecraft/Fabric workerのthread start通過、およびSERVER_STOPPED後の
Mod-origin thread startとnamed class定義をcallbackなしで拒否するterminal guardを確認する。Mod startup failureはworldを開く前のlauncher終了を確認する。
`level-name`を変更するnegative caseは、旧Compatibility JVM破棄後のFULL_JAVA childが
別worldを開かずに拒否されることを検証する。ほかのcaseでは、保存済みworldの非defaultな
`level-name`を含め、同じ実world rootとPhase 8 durable markerを検証する。再起動後の
serverはprotocol 763 status/login/chunk/compression/Keep Aliveを完了する。
FULL_JAVA stop commandが成功し、embedded console inputの隔離とlauncher終了時の解放を
確認する。既存Phase 2–7 smoke、Rust unit tests、Fabric agent tests、Java 17実動作を同時に通す。
追加のpreLaunch単独runでは、`setupLogHandler`後のseed closure、完全なMod inventoryのfreeze、
Mod entrypoint実行前の順序を実ログで確認する。Modは`WatchManager`と同じLog4j API artifactの`ParameterFormatter`
Lookupを`ServiceLoaderUtil`へ個別に渡し、両方とも結果が空でprovider initializerが動かないことに加えて、Mod jarのbytecodeを
`Lookup.defineHiddenClass`へ直接渡す。hidden class定義がgateで拒否され、initializer実行前に
runtime requirementが一度だけ無効化されることを確認する。streamが空であることだけを拒否の証拠にはしない。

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
