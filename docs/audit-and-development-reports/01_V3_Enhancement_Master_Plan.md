# V3 ENHANCEMENT MASTER PLAN
## تصميم فقط — لا تعديل كود حتى اعتماد هذه الخطة بالكامل

---

## A. المسار الحالي فعلياً (Current V3 — من الكود الفعلي، وليس افتراضاً)

```
cTrader Socket (Engine1: CTraderSocketClient)
  → RawWireEvent
  → EventBus.market (SharedFlow — منقطع حالياً، راجع تقرير الأودت القسم 3)
  → QuoteNormalizer (Engine2)
      → MarketEvent.QuoteTick   (bid, ask, bidVolume, askVolume, microprice[محسوب لكن غير مُستخدَم بالكامل])
      → MarketEvent.DepthUpdate (bidLevels[], askLevels[] — من DepthBookCache، الذي يعيد بناء incremental adds/deletes)
  → DomEngine.onDepthUpdate()        → DomState (imbalance إجمالي، لا يوجد per-level، history=5 snapshots فقط)
  → LiquidityEngine.onDepthUpdate()  → LiquidityState (concentration، absorption بدائي top-level فقط، history=5)
  → FlowEngine.onQuoteTick()         → FlowState (tick-rule inferred pressure، window=20 ticks)
  → MicrostructureEngine.combine(dom, flow, liquidity) → MicrostructureState (pressureScore وزنّي: Flow 30% + Liquidity 25% + DOM 20% + Acceleration 15% + Microprice 10%[=0.0 دائماً حالياً])
  → InformationAggregator.aggregate() → MarketState (direction, pressureScore, confidence, invalidation)
  → [Engine3] DecisionEngine → GridEngine (ADD/HOLD قرار طبقة) → RiskEngine (PercentOfEquityLotSizer — pointValuePerLot=1.0 غير آمن) → ExitEngine (invalidation فقط)
  → ExecutionCommand (sealed: OpenPosition/ClosePosition/CloseBasket/PartialCloseBasket)
  → [Engine4] ExecutionCommandMapper → Mt5BridgeClient (WebSocket)
  → Python bridge-service (idempotency + results_cache + file IPC)
  → MT5 EA (BridgeCommandHandler → CTrade.Buy/Sell، SL/TP=0 دائماً)
```

**القيود الجوهرية الحالية المهمة للتصميم الجديد (كلها موثّقة داخل الكود نفسه):**
1. **`DepthBookCache` بلا تاريخ إطلاقاً** — تخزّن فقط الحالة الحالية لكل `quoteId` (Map بسيط). لا age، لا previous volume، لا replenishment count. هذا يعني: **كل ما تطلبه المرحلة 2 من الخطة (per-level history) غير موجود حالياً بأي شكل — يحتاج بناء طبقة state جديدة بالكامل.**
2. **`DomEngine`/`LiquidityEngine` يعملان على الحجم الإجمالي (aggregate) وليس per-price-level.** لا يوجد "zone" ولا "wall" ككيان بيانات حالياً — فقط رقمين (`bidVolume`, `askVolume`) وresult واحد لكل تحديث.
3. **`microprice` محسوب فعلاً في `MarketEvent.QuoteTick`** (volume-weighted، صيغة صحيحة) لكن **غير مُستهلَك** — `MicrostructureEngine.micropriceComponent = 0.0` بشكل صريح مع تعليق "wire in at aggregator level if available". **هذا بالضبط ما تطلبه المرحلة 8.**
4. **`FlowEngine` يستخدم tick-rule heuristic صريح** (ليس trade tape حقيقي) — موثّق بأمانة تامة في تعليق الكلاس نفسه، يطابق تحذير المرحلة 9 حرفياً وهو موجود بالفعل.
5. **absorption الحالي بدائي جداً:** 2-snapshot فقط، top-level فقط، بدون duration/confidence/displacement — نقطة انطلاق صحيحة اتجاهياً لكن بعيدة عن متطلبات المرحلة 6.
6. **لا يوجد أي مفهوم لـ sweep أو replenishment score أو wall reliability حالياً — صفر كود.**
7. **الأوزان في `MicrostructureEngine.ScoreWeights.DEFAULT` (30/25/20/15/10%) معلنة صراحة في الكود نفسه كـ"غير مُتحقَّق منها تجريبياً"** — نفس فلسفة "لا أوزان عشوائية" التي تطلبها المرحلة 10 موجودة فعلاً كمبدأ، لكن التحقق التجريبي (Phase 5/Replay) لم يحدث لأن الـ pipeline غير موصول أصلاً (نفس نتيجة الأودت).
8. **كل الـ Engines الأربعة (`DomEngine`, `LiquidityEngine`, `FlowEngine`, `MicrostructureEngine`) مصممة كـ pure functions/classes بحالة داخلية بسيطة (rolling history صغير)** — لا تعتمد على Android framework، لا side effects — هذا يجعلها **قابلة تماماً للتوسعة بدون كسر العقد الخارجي (input/output types)**، وهي ميزة معمارية حقيقية يجب الحفاظ عليها.

---

## B. المسار المُحسَّن المقترح (Enhanced V3 — نفس المعمارية، طبقات أعمق)

```
... (كما هو حتى DepthUpdate) ...
  → DepthBookCache (مُوسَّع: يحتفظ بتاريخ per-level، ليس فقط الحالة الحالية)
  → PriceLevelTracker (جديد) → per-level: age, persistence, replenishmentCount, volumeAdded/Removed, estimated consumption/cancellation
  → DomEngine (مُوسَّع: input من PriceLevelTracker بدل aggregate فقط)
  → LiquidityZoneEngine (جديد، يستهلك PriceLevelTracker) → LiquidityZone[] (status: ACTIVE/WEAKENING/ABSORBING/REPLENISHING/SWEPT/CANCELLED/INVALIDATED)
  → WallClassifier (جديد، جزء من LiquidityZoneEngine أو مستقل) → WallReliabilityScore لكل zone
  → SweepDetector (جديد) → SweepEvent[] (successful/failed)
  → AbsorptionDetector (توسعة LiquidityEngine الحالي) → AbsorptionEvent (side, consumedVolume, displacement, duration, confidence)
  → ReplenishmentTracker (جديد، جزء من PriceLevelTracker/LiquidityZoneEngine) → replenishmentScore لكل zone
  → FlowEngine (مُوسَّع: + burst/acceleration/decay/reversal/response-to-liquidity/response-after-sweep)
  → MicrostructureEngine (مُوسَّع: microprice فعلياً مفعّل + velocity/acceleration، يستهلك مخرجات الطبقات الجديدة أعلاه)
  → InformationAggregator (مُوسَّع: MarketState يحمل الآن zones/walls/sweeps/absorption/replenishment كحقول إضافية، وليس فقط pressureScore)
  → EntryConfluenceEngine (جديد، في Engine3): يستهلك MarketState الموسّع → EntryQualityScore (rationale موثّق، أوزان مُبرَّرة، thresholds صريحة)
  → ExecutionFeasibilityGate (جديد، في Engine3 قبل ExecutionCommand): spread/slippage/liquidity/minEdge → NO_TRADE أو يمرر
  → RiskEngine (مُصلَح: point value/tick value/tick size/contract size/min-max volume/volume step من مصدر بيانات حقيقي؛ NO_TRADE لو غير متاح)
  → GridEngine (مُوسَّع: distance trigger + thesis validity + microstructure alignment + liquidity condition + risk condition → ADD/HOLD/REDUCE/EXIT)
  → ExitEngine (مُوسَّع: thesis degradation/pressure reversal/liquidity failure/flow loss/adverse absorption/spread deterioration/stale data/execution problems/basket risk → HOLD/PARTIAL_CLOSE/FULL_CLOSE)
  → ExecutionCommand → Mt5BridgeClient → Python → MT5 EA   (بدون تغيير — الأودت أثبت أن هذه الطبقة سليمة)
```

**مبدأ التصميم الأساسي:** كل مكوّن جديد هو **إضافة موازية (additive)** فوق الـ pipeline الحالي، وليس استبدالاً. أي Engine حالي (`DomEngine`, `LiquidityEngine`, `FlowEngine`, `MicrostructureEngine`) يبقى موجوداً بعقده الحالي (input/output types)، ويُوسَّع داخلياً أو يُغذَّى بمدخلات إضافية اختيارية — **لا يوجد أي كسر لعقد `Bridge 2/3` الموثَّق في الكود الحالي.**

---

## 1) الملفات التي ستتغيّر

| الملف | نوع التغيير |
|---|---|
| `engine2-analysis/.../normalize/DepthBookCache.kt` | توسعة: إضافة تاريخ per-level (ليس استبدال البنية الحالية) |
| `engine2-analysis/.../dom/DomEngine.kt` | توسعة: استهلاك per-level data إضافي بجانب aggregate الحالي |
| `engine2-analysis/.../liquidity/LiquidityEngine.kt` | توسعة كبيرة: absorption الحالي يبقى، يُضاف إليه zone/wall/sweep/replenishment كطبقة أعلى |
| `engine2-analysis/.../flow/FlowEngine.kt` | توسعة: burst/acceleration/decay/reversal إضافية فوق netPressure الحالي |
| `engine2-analysis/.../microstructure/MicrostructureEngine.kt` | تعديل مستهدف: تفعيل `micropriceComponent` فعلياً (كان `0.0` صراحة)، إضافة velocity/acceleration |
| `engine2-analysis/.../aggregator/InformationAggregator.kt` | توسعة: `MarketState` يحمل حقولاً إضافية (zones, walls, sweeps, absorption, replenishment) |
| `engine3-decision/.../decision/DecisionEngine.kt` | تعديل: يستهلك `MarketState` الموسّع + `EntryConfluenceEngine` + `ExecutionFeasibilityGate` |
| `engine3-decision/.../grid/GridEngine.kt` | توسعة: قرار الطبقة يعتمد على thesis validity + microstructure alignment، ليس المسافة فقط (كما هو مصمَّم فعلاً اليوم — تعميق نفس المبدأ) |
| `engine3-decision/.../risk/RiskEngine.kt` | **إصلاح حرج:** `pointValuePerLot` الآن يُشتق من بيانات العقد الفعلية بدل default=1.0؛ `NO_TRADE` عند غياب البيانات |
| `engine3-decision/.../exit/ExitEngine.kt` | توسعة: طبقات حماية متعددة مستقلة بدل invalidation وحيدة |

## 2) الملفات التي لن تتغيّر (مؤكَّد من التصميم)

- **كل طبقة `engine4-execution` بالكامل** (`Mt5BridgeClient.kt`, `ExecutionCommandMapper.kt`, `BridgeEventMapper.kt`, `BridgeMessages.kt`, `BridgeJsonCodec.kt`) — الأودت أثبت سلامتها، والمستخدم أكّد صراحةً عدم لمسها.
- **`bridge-service` (Python) بالكامل** — لا تغيير مطلوب في أي بند من الفجوات الأربع.
- **`mt5-ea/*.mqh` و`BridgeExpert.mq5` بالكامل** — بالتصريح المباشر: "لا تعيد بناء الـEA".
- **`account-state-layer`** — خارج نطاق التحسين المطلوب هذه المرحلة (Basket/Grid intelligence يقرأ منه، لا يعدّله).
- **`engine1-receiving` (باستثناء الحاجة لاحقاً لربط `EventBus.market` في Composition Root بالمرحلة 16 فقط، وهذا ربط لا تعديل منطق).**
- **`openapi-proto-messages` و`generated-java-classes`** — لا حاجة لأي تعديل في هذه المرحلة (البيانات الخام المتاحة من الـ proto كافية لكل ما هو مطلوب في المراحل 1-15؛ لم يظهر أي حقل مفقود في الـ proto حتى الآن).

## 3) Classes جديدة (مقترحة، Engine2 ما لم يُذكر خلاف ذلك)

- `PriceLevelTracker` — يحتفظ بتاريخ لكل مستوى سعري (age, volumeHistory, replenishmentCount) مبنياً فوق `DepthBookCache`.
- `LiquidityZone` (data class) + `LiquidityZoneEngine` — يبني/يحدّث الـ zones من `PriceLevelTracker`.
- `WallClassifier` (أو جزء من `LiquidityZoneEngine`) — يصنّف Persistent/Temporary/Disappearing/Replenishing Wall وينتج `WallReliabilityScore`.
- `SweepDetector` + `SweepEvent` (data class).
- `AbsorptionDetector` + `AbsorptionEvent` (data class) — يستبدل/يوسّع الحقل البدائي `absorptionDetected: Boolean` الحالي في `LiquidityState`.
- `ReplenishmentTracker` — قد يكون جزءاً من `LiquidityZoneEngine` بدل كلاس منفصل (قرار تصميم يُحسم في Phase B).
- `EntryConfluenceEngine` + `EntryQualityScore` (data class) — **في `engine3-decision`، وليس Engine2** (Engine2 لا يقرر، فقط يصف — نفس مبدأ الكود الحالي الموثَّق).
- `ExecutionFeasibilityGate` (`engine3-decision`) — ينتج `FeasibilityResult` (PASS أو `NO_TRADE` مع سبب).
- `ContractSpecs` (`engine3-decision` أو `account-state-layer`) — يحمل point value/tick value/tick size/contract size/min-max volume/volume step **من مصدر بيانات حقيقي** (يحتاج تحديد المصدر — راجع "المخاطر" أدناه).

## 4) Interfaces جديدة

- لا حاجة فعلية لواجهات (interfaces) بالمعنى الصارم في هذه المرحلة — التصميم الحالي بالكامل يعتمد على data classes + دوال pure functions بدون DI framework أو polymorphism معقّد، وهذا نمط سليم يجب الاستمرار عليه بدل إدخال تجريد غير ضروري. **الاستثناء الوحيد المحتمل:** واجهة صغيرة لمصدر `ContractSpecs` (`ContractSpecsProvider`) إن قررنا أن المصدر قد يتغيّر (مثلاً: من رسالة cTrader `ProtoOASymbol` مقابل قيمة مُهيَّأة يدوياً) — يُحسم في Phase F.

## 5) Data models الجديدة (ملخص الحقول المطلوبة من طلبك، مبنية فوق الموجود)

- `PriceLevelState`: price, currentVolume, previousVolume, volumeAdded, volumeRemoved, estimatedConsumption, estimatedCancellation, age, persistence, replenishmentCount, depletion, distanceFromMarket, priceResponse.
- `LiquidityZone`: lowerPrice, upperPrice, side, currentVolume, strength, persistence, replenishmentScore, depletionScore, age, distance, priceResponse, flowResponse, status (enum المطلوب).
- `WallReliabilityScore`: مبني من (size × age × persistence × priceImpact) — بدون ادّعاء "spoof detection" (تسمية صريحة: `unreliabilityHint` أو مشابه بدل "spoofing").
- `SweepEvent`: direction, levelsTraversed, consumedVolume, duration, priceDisplacement, followThrough, outcome (SUCCESSFUL/FAILED).
- `AbsorptionEvent`: side, consumedVolume, displacement, duration, confidence.
- `MicropriceState` (توسعة داخل `FlowState` أو state جديد صغير): microprice, deviation (عن mid)، velocity، acceleration.
- `EntryQualityScore`: rawScore, normalizedScore [0,1]، breakdown per-component (للتفسير والتصحيح لاحقاً)، confidence.
- `FeasibilityResult`: sealed class (`Feasible(estimatedEdge)` / `NoTrade(reason)`).
- `ContractSpecs`: pointValue, tickValue, tickSize, contractSize, minVolume, maxVolume, volumeStep, marginRequirement.

## 6) Call paths الجديدة (إضافية فوق الموجود، بلا كسر)

```
DepthBookCache.applyNewQuote/applyDeletedQuote (كما هي)
  → PriceLevelTracker.onBookUpdate(bookSnapshot) [جديد]
  → LiquidityZoneEngine.update(priceLevels) [جديد] → LiquidityZone[]
      → WallClassifier.classify(zone) [جديد] → WallReliabilityScore
      → SweepDetector.check(priceLevels, timeWindow) [جديد] → SweepEvent?
      → AbsorptionDetector.check(zone, priceMovement) [جديد] → AbsorptionEvent?
  → DomEngine.onDepthUpdate(event, priceLevels?) [مُوسَّع، اختياري backward-compatible]
  → FlowEngine.onQuoteTick(event) [مُوسَّع داخلياً]
  → MicrostructureEngine.combine(dom, flow, liquidity, zones?, microprice?) [مُوسَّع]
  → InformationAggregator.aggregate(...) → MarketState [موسَّع]
  → EntryConfluenceEngine.score(marketState, gridState, riskState) [جديد] → EntryQualityScore
  → ExecutionFeasibilityGate.check(marketState, entryScore, spread, contractSpecs) [جديد] → FeasibilityResult
  → DecisionEngine.decide(...) [يستهلك الاثنين أعلاه بدل pressureScore مباشرة]
```

## 7) Dependencies

- **لا مكتبات خارجية جديدة مطلوبة.** كل شيء قابل للبناء بـ Kotlin stdlib فقط (كما هو الحال في كل الكود الحالي — `ArrayDeque`, `data class`, دوال رياضية بسيطة). هذا مقصود: تقليل latency وتعقيد البناء.
- **الاعتماد الوحيد الحقيقي غير المحسوم:** مصدر `ContractSpecs` (المرحلة 12) — يحتاج بيانات مثل point value/tick size/contract size التي **قد تأتي من رسالة `ProtoOASymbol` (موجودة أصلاً في `openapi-proto-messages`)** عبر Engine1، أو من تهيئة يدوية. هذا قرار معماري يجب حسمه في Phase F قبل الكتابة، وليس افتراضاً الآن.

## 8-12) الأثر على كل محرك

| المحرك | الأثر |
|---|---|
| **Engine1** | لا تغيير في المنطق؛ فقط الحاجة (لاحقاً في Phase F إن اعتُمد) لقراءة `ProtoOASymbol` من أجل `ContractSpecs` — إضافة استهلاك رسالة موجودة، ليس تعديل بروتوكول. |
| **Engine2** | الأثر الأكبر — كل الملفات الخمسة تُوسَّع (راجع القسم 1). العقد الخارجي (`MarketEvent` كمدخل، `MarketState` كمخرج) **يبقى متوافقاً للخلف** (حقول تُضاف، لا تُحذف ولا تُغيَّر توقيعاتها). |
| **Engine3** | إضافة طبقتين جديدتين (`EntryConfluenceEngine`, `ExecutionFeasibilityGate`) + إصلاح `RiskEngine` + توسعة `GridEngine`/`ExitEngine` الداخلية بدون تغيير توقيع `ExecutionCommand` الخارجي — Engine4 لا يلاحظ أي فرق. |
| **Engine4** | **صفر تغيير.** هذا شرط تصميمي صريح ومُلتزَم به بالكامل. |
| **AccountState** | صفر تغيير في هذه المرحلة؛ `GridEngine`/`RiskEngine` تقرأ منه كما هو الحال اليوم (لا تعديل على `AccountStateLayer`/`PositionStore`). |

## 13) المخاطر

1. **مصدر `ContractSpecs` غير محسوم بعد** — لو لم تتوفر بيانات العقد الحقيقية من `ProtoOASymbol` أو مصدر آخر، فإن "NO_TRADE عند غياب البيانات" (كما طلبت) يعني عملياً **لن يُنفَّذ أي trade إطلاقاً** حتى يُحسم هذا المصدر — هذا Blocker حقيقي للمرحلة 12 يجب حسمه أولاً كنقاش تصميم، وليس افتراضاً.
2. **الأوزان (`ScoreWeights`, `EntryQualityScore` weights) بلا بيانات تاريخية حقيقية للمعايرة** — الـ pipeline لم يُشغَّل حياً بعد (Composition Root لم يُبنَ)، فلا يوجد replay data حقيقي لمعايرة الأوزان تجريبياً كما تطلب المرحلة 10 و17 (Replay/Validation) — **هذا يعني أن أي أوزان أولية ستبقى "معقولة هندسياً" وليست "مُثبَتة إحصائياً" حتى تتوفر بيانات replay فعلية** — يجب توضيح هذا كحد معروف، لا إخفاؤه.
3. **زيادة تعقيد الحالة الداخلية لكل Engine (per-level tracking) قد ترفع استهلاك الذاكرة/CPU في hot path** — يجب قياسها فعلياً (Phase H) وليس افتراض أنها مهملة.
4. **`microprice` velocity/acceleration تحتاج معدل عيّنات كافٍ** (الـ `windowSize=20` الحالي في `FlowEngine` قد لا يكون كافياً أو قد يكون زائداً) — قرار تجريبي يحتاج replay data أيضاً.
5. **الفصل بين "estimated consumption" و"estimated cancellation"** (المرحلة 2) **قد لا يكون ممكناً بدقة كافية من بيانات cTrader المتاحة فعلياً** (depth snapshots + quote adds/deletes فقط، بدون trade-by-trade attribution) — كما طلبت صراحةً، سنُبقي التسميات صادقة (`estimated`/`inferred`) بدل الادّعاء بيقين غير موجود؛ هذا يعني أن دقة هذه الميزة تحديداً **محدودة بنيوياً بمصدر البيانات نفسه**، وليس بجودة الكود.

## 14) خطة الـ Rollback

- **مستوى الـ commit/patch (Phase A حتى J):** كل Phase هي commit/patch مستقل قابل للـ revert منفرداً (كما طلبت). لأن كل تعديل additive على العقود الخارجية (راجع القسم 6-8)، فإن التراجع عن أي Phase لاحقة **لا يكسر** الـ Phases السابقة.
- **مستوى Feature flag (مقترح، يُحسم في Phase A):** إضافة flag بسيط (مثلاً `EnhancementConfig.enabled: Boolean` لكل مكوّن جديد) يسمح بتشغيل V3 الحالي "كما هو" جنباً إلى جنب مع المكوّنات الجديدة أثناء الـ replay comparison (المرحلة 17) — هذا يخدم متطلب "قارن CURRENT V3 ضد ENHANCED V3 على نفس البيانات" مباشرة دون الحاجة لفرعين منفصلين من الكود.
- **لا rollback على مستوى قاعدة بيانات/حالة محفوظة** — لأنه (كما أثبت الأودت) **لا توجد قاعدة بيانات في المشروع حالياً**؛ كل الحالة in-memory داخل الـ Engines، فالـ rollback يعني ببساطة العودة لنسخة الكود السابقة.

## 15) Baseline Metrics (قبل أي Phase)

**لا يمكن تأسيس baseline حقيقي حالياً** لأن الـ pipeline غير موصول حياً (Composition Root غير موجود بعد — Phase I في خطتك). الخطوة العملية الصحيحة:
1. Phase J (Replay/Validation) تحتاج بيانات replay حقيقية (ticks + depth events مسجَّلة) — **هذه غير موجودة في أي من الملفات الثلاثة المفحوصة حتى الآن.** يجب إما تسجيلها من حساب Demo حي أولاً، أو توضيح إن كانت موجودة في مكان آخر لم يُرفَع بعد.
2. بمجرد توفر بيانات replay، baseline = تشغيل **V3 الحالي كما هو (بدون أي من التحسينات)** على تلك البيانات وتسجيل كل الـ metrics المطلوبة (expectancy, profit factor, MAE/MFE, إلخ) كنقطة مقارنة قبل قبول أي Phase.

## 16) Acceptance Criteria لكل Phase (مختصر — التفصيل الكامل يُكتب عند بدء كل Phase فعلياً)

| Phase | معيار القبول الأساسي |
|---|---|
| A (DepthBook+DOM) | `PriceLevelTracker` ينتج age/persistence/replenishmentCount صحيحة على بيانات replay مُسجَّلة يدوياً (unit test بسيناريو معروف يدوياً)؛ لا انحدار في زمن معالجة `DomEngine.onDepthUpdate()` (قياس Before/After) |
| B (Zones+Walls) | كل `LiquidityZone` ينتقل بين الحالات السبع المطلوبة بمنطق قابل للاختبار (unit tests لكل انتقال حالة)؛ `WallReliabilityScore` يميّز عملياً بين سيناريو "wall كبيرة قصيرة العمر تختفي" و"wall مستقرة متجددة" في بيانات اختبار مُصطنعة |
| C (Sweep/Absorption/Replenishment) | `SweepDetector` يميّز successful/failed على سيناريوهات مُصطنعة معروفة؛ `AbsorptionEvent` يحمل duration/confidence حقيقيين وليس boolean فقط |
| D (Microstructure/Flow/Microprice) | `micropriceComponent` لم يعد `0.0`؛ اختبار وحدة يثبت أن المعادلة والوحدات صحيحة (مقارنة يدوية بأرقام معروفة) قبل تفعيله في `MicrostructureEngine.combine()` |
| E (Entry Confluence) | `EntryQualityScore` موثَّق بالكامل (rationale/normalization/thresholds/sensitivity/failure modes) **قبل** اعتماد الأوزان النهائية — هذا شرط صريح منك |
| F (Feasibility+Risk) | `RiskEngine` يرفض (`NO_TRADE`) فعلياً عند غياب `ContractSpecs` صالحة — اختبار يثبت عدم وجود fallback صامت لقيمة افتراضية غير آمنة |
| G (Basket+Exit) | `GridEngine`/`ExitEngine` قرارات قابلة للتفسير (كل قرار يحمل سبباً نصياً، كما هو الحال اليوم فعلاً) |
| H (Latency) | كل تحسين latency مرفق بقياس Before/After فعلي (كما طلبت) — لا claims بدون رقم |
| I (Composition Root) | tick واحد افتراضي يمر فعلياً من `EventBus.market` حتى `Mt5BridgeClient.send()` — أول إثبات حي لعمل الـ pipeline بالكامل منذ v1 |
| J (Replay/Validation) | Enhanced V3 وCurrent V3 يعملان على نفس بيانات الـ replay بالضبط، والمقاييس المطلوبة (expectancy, profit factor, إلخ) تُقاس للاثنين بشكل قابل للمقارنة المباشرة |

---

## ملاحظة ختامية مهمة قبل البدء

هذه الخطة **تصميمية بالكامل، لا كود منفَّذ**. نقطتان يجب حسمهما بقرار منك قبل بدء Phase A فعلياً:

1. **مصدر `ContractSpecs`** (المرحلة 12/13.1) — هل نستخدم `ProtoOASymbol` من cTrader (يحتاج فحص حقول هذا الـ message تحديداً للتأكد من احتوائه point value/tick size/contract size فعلاً)، أم مصدر آخر؟
2. **بيانات الـ Replay** (القسم 15/17) — هل متوفرة من قبل (تسجيل تاريخي)، أم نحتاج خطوة تسجيل من حساب Demo أولاً قبل أي معايرة أوزان فعلية؟

جاهز للبدء في **Phase A** فور تأكيدك على هذه الخطة (وإجابتك على النقطتين أعلاه إن كانت لديك إجابة جاهزة، أو تفويضي لاستكشافهما كجزء من Phase A نفسها).
