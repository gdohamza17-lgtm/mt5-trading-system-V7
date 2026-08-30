# Forensic / Atomic Full-System Audit
## نظام mt5-trading-system-v3 + openapi-proto-messages + generated-java-classes
تاريخ الفحص: 2026-08-11 — بدون أي تعديل على الكود (Read-only Audit)

---

## 0) خلاصة تنفيذية (اقرأ هذا أولاً)

بعد فحص الكود فعلياً سطراً بسطر (وليس أسماء ملفات)، الحقيقة المختلفة جوهرياً عمّا افترضه سياق السؤال:

1. **لا يوجد نظام 12 بروكر في الكود إطلاقاً.** `Engine1Bootstrap` يتصل بحساب **cTrader واحد فقط** (host واحد: demo/live، account واحد). لا يوجد أي enumeration لبروكرات متعددة، لا Lead/Lag، لا leadership computation. هذا **E — MISSING** بالكامل، وليس "جزئي".
2. **لا يوجد ArbitrageEngine / ArbitrageStrategyProcessor / MT5AccessibilityService / Strategy2 / EntryConsensusResult / FinalExecutionPlan / smartProfitLockArmed** — بحثت بـ grep عن كل هذه الأسماء حرفياً في كل ملفات .kt/.py/.mqh: **صفر نتائج**. هذه المفاهيم غير موجودة في الكود المرفوع، سواء موصولة أو غير موصولة.
3. **الـ pipeline الفعلي هو 4 محركات متسلسلة (Engine1→2→3→4) + Account State Layer + Bridge Service (Python) + MT5 EA (MQL5)** — تصميم نظيف ومعقول لبروكر تنفيذ واحد عبر MT5، وليس نظام آربتراج متعدد البروكرات.
4. **الاكتشاف الأخطر: لا يوجد composition root يربط المحركات الأربعة ببعضها فعلياً.** كل محرك مبني ومختبر داخلياً بشكل جيد، لكن **لا يوجد أي كلاس واحد** يستدعي `QuoteNormalizer()`, `InformationAggregator()`, `DecisionEngine()`, أو `Mt5BridgeClient()` من خارج ملفه هو. البيانات تدخل من `CTraderSocketClient` إلى `EventBus.market`، ولا أحد فعلياً يعمل `.collect()` على هذا الـ Flow في أي مكان بالمشروع. **الـ pipeline منقطع من نقطة الإدخال تقريباً.**
5. **المشروع ليس Android app قابلاً للبناء حالياً.** لا يوجد `settings.gradle`, لا `gradlew`, لا `AndroidManifest.xml`, لا `Activity` واحدة، لا `Service` Android حقيقي. الموجود فقط ملفات `.kts.snippet` (مقتطفات، وليست ملفات Gradle فعلية). **لا يمكن عمل Gradle sync ولا build APK بالحالة الحالية.**
6. الجزء الإيجابي الحقيقي: **ربط الـ protobuf بين ملفات .proto والـ Java classes المولّدة صحيح ومطابق** فعلياً (تحققت من العينات: أسماء الـ packages، `getBid()`/`hasBid()`/`getSymbolId()` إلخ)، و**تصميم كل محرك على حدة منطقي ومكتوب بعناية** (تعليقات توثّق قرارات معمارية حقيقية)، وبروتوكول Android↔Python↔MT5-EA (WebSocket + File IPC) **متناسق البنية عبر الطرفين**.

**الخلاصة الأهم:** هذا مشروع في مرحلة "مكونات جاهزة غير مُجمّعة" (unassembled components) وليس نظام تداول حي بأي معنى. لا يوجد ملف واحد فيه استدعاء end-to-end من الـ socket حتى الـ MT5 order.

---

## 1) الاستخراج والفهرسة

### 1.1 الملف الأول — openapi-proto-messages-main.zip
- 4 ملفات `.proto`: `OpenApiCommonMessages.proto`, `OpenApiCommonModelMessages.proto`, `OpenApiMessages.proto` (89 message)، `OpenApiModelMessages.proto` (27 message).
- `java_package` المعلنة: `com.xtrader.protocol.openapi.v2`, `.v2.model`, `.proto.commons`, `.proto.commons.model`.

### 1.2 الملف الثاني — generated-java-classes.zip
- 152 ملف `.java` (بدون OrBuilder) تحت `generated/com/xtrader/protocol/openapi/v2/...` — الحزم مطابقة تماماً لما هو معلن في `.proto`.
- عينة تحقق (`ProtoOASpotEvent`): `getBid()`, `getAsk()`, `hasBid()`, `hasAsk()`, `getSymbolId()`, `hasSymbolId()`, `getTimestamp()` — **كلها موجودة فعلياً وتُستخدم بنفس الاسم والتوقيع في `QuoteNormalizer.kt`.** هذا Binding حقيقي وليس افتراضاً.
- **ملاحظة مهمة:** ملف `CHANGELOG.md` في المشروع الثالث يقول حرفياً إن "دقة أسماء الـ getters المفترضة... لسه غير مؤكَّدة" لأن Gradle build لم يُشغَّل فعلياً — أي أن مطوّر المشروع نفسه لم يتحقق من هذا التطابق بالتنفيذ، رغم أنه صحيح فعلياً في العينات التي فحصتها. **التحقق الكامل (كل 152 كلاس × كل استخدام) يحتاج تشغيل protoc + javac فعلياً، وهذا غير ممكن هنا بدون بيئة بناء كاملة.**

### 1.3 الملف الثالث — mt5-trading-system-v3.zip (البنية الفعلية)
```
mt5-trading-system-v3/
├── android-app/
│   ├── engine1-receiving/     (Kotlin) — استقبال cTrader
│   ├── engine2-analysis/      (Kotlin) — DOM/Flow/Liquidity/Microstructure
│   ├── engine3-decision/      (Kotlin) — Decision/Grid/Risk/Exit
│   ├── engine4-execution/     (Kotlin) — MT5 bridge client
│   ├── account-state-layer/   (Kotlin) — Account/Position/Grid state
│   └── build.gradle.kts.snippet (x4 — SNIPPETS فقط، ليست ملفات build حقيقية)
├── bridge-service/            (Python) — وسيط WebSocket + File IPC
├── mt5-ea/                    (MQL5)   — Expert Advisor يعمل داخل MT5
└── docs/ (mt5-bridge-protocol.md, testing-plan.md)
```
لا يوجد module اسمه "engine2-analysis... liquidity engine 12 broker" ولا أي مسار لـ 12 قناة. **لا توجد أي علاقة Gradle module-to-module فعلية (no `settings.gradle`)** — كل مجلد مستقل تماماً بدون نظام بناء موحّد يربطها.

---

## 2) البنية الحقيقية (Architecture كما هي، لا كما يُفترض)

| المكون المطلوب في السؤال | الموجود فعلياً | الحالة |
|---|---|---|
| Application entry point | **غير موجود** — لا `Application` class، لا `MainActivity` | E |
| Activities/Services (Android) | **صفر** — لا `AndroidManifest.xml` في المشروع كله | E |
| Market data layer | `MarketDataLayer.kt` (Engine1) — موجود ويعمل محلياً لكن ناتجه غير مُستهلَك | B |
| EventBus/TickBus | `EventBus.kt` — `market` (drop-oldest) + `critical` (backpressure) — تصميم جيد لكن **لا أحد يستمع (`collect`) عليه في كامل المشروع** | B |
| Quote normalization | `QuoteNormalizer.kt` — منطق صحيح، **لا يُستدعى أبداً من أي مكان** | B |
| MT5 bridge | `Mt5BridgeClient.kt` (WebSocket via OkHttp) — **غير مُهيّأ (instantiate) في أي مكان** | B |
| cTrader/Open API integration | `CTraderSocketClient.kt` — TLS socket + OAuth2 + handshake حقيقي، **هذا فعلياً الجزء الوحيد الذي "يعمل" إذا شُغِّل يدوياً عبر `Engine1Bootstrap.start()`** | A (بمعزل) لكن مخرجاته B |
| DOM engine | `DomEngine.kt` موجود | B (يُستدعى فقط من داخل نفس module إن وُجد caller محلي — راجع 1.6) |
| Liquidity engine | `LiquidityEngine.kt` موجود | B |
| Order-flow engine | `FlowEngine.kt` موجود | B |
| Microstructure engine | `MicrostructureEngine.kt` — **مُستدعى فعلياً** من داخل `InformationAggregator` (تركيب داخلي صحيح) | A داخلياً / B خارجياً |
| Lead/Lag engine | **غير موجود إطلاقاً** | E |
| Consensus engine | **غير موجود** (لا `EntryConsensusResult` ولا ما يشبهه) | E |
| Risk engine | `RiskEngine.kt` — مُستدعى فعلياً من `GridEngine` (تركيب داخلي صحيح) | A داخلياً |
| Strategy engine | لا يوجد كلاس بهذا الاسم؛ الأقرب هو `GridEngine` + `DecisionEngine` | جزئي |
| Execution engine | `engine4-execution` module — الكود موجود، **غير مُوصَّل** بـ engine3 | B |
| Position/order management | `AccountStateLayer.kt`, `PositionStore.kt` — موجودة، تعليق صريح فيها: تنتظر بيانات حقيقية من MT5 Bridge (Engine4) والتي هي نفسها غير موصولة | C |
| Smart Exit | `ExitEngine.kt` — منطق exit-on-invalidation موجود وواضح | A داخلياً / B خارجياً |
| Smart Trailing | **غير موجود بهذا الاسم** — لا trailing-stop logic منفصل وُجد في الكود | E |
| Persistence/database | **لا يوجد أي قاعدة بيانات** (لا Room، لا SQLite، لا ملفات تخزين محلي بخلاف `EncryptedSharedPreferences` لتخزين refresh token فقط) | E (فيما عدا التوكن) |
| UI/dashboard | **صفر UI** — لا Compose، لا XML layout، لا Activity | E |

**دليل مباشر من الكود نفسه** على الانقطاع (تعليق داخل `DecisionEngine.kt`):
> `Output: ExecutionCommand (Bridge 5, to Engine 4 — not yet built)`

هذا اعتراف صريح من المطوّر داخل الكود نفسه أن الجسر بين Engine3 و Engine4 "لم يُبنَ بعد".

---

## 3) Live Market Data Pipeline — التتبع الفعلي لـ tick واحد

**المسار المتوقع:**
`cTrader socket → decoder → RawWireEvent → QuoteNormalizer → MarketEvent → EventBus → Analysis → Decision → Execution → MT5`

**ما يحدث فعلياً بالدليل:**

| الخطوة | الملف | الحالة | الدليل |
|---|---|---|---|
| اتصال TLS + handshake | `CTraderSocketClient.kt` | **يعمل** (منطقياً، بدون تشغيل فعلي) | كود OAuth2 + build رسائل protobuf حقيقي بالكامل |
| فك الرسالة → `RawWireEvent` | `FrameCodec.kt`/`ProtoMessageCodec.kt` | يعمل | — |
| `RawWireEvent` → `EventBus.publishMarket()` | `MarketDataLayer.onRawMarketEvent()` | يعمل (نشر فعلي) | — |
| **`EventBus.market` (SharedFlow) → أي مستهلك** | — | **❌ منقطع بالكامل** | `grep -rn ".collect(" .` على كامل مشروع الـ Kotlin: **صفر نتيجة**. لا يوجد أي coroutine يقرأ من `eventBus.market` |
| `QuoteNormalizer.normalize()` | `QuoteNormalizer.kt` | الكود صحيح، **لكن `QuoteNormalizer(` لا تُستدعى (instantiate) في أي مكان خارج ملفها** | `grep -rn "QuoteNormalizer("` → نتيجة واحدة فقط: تعريف الكلاس نفسه |
| `InformationAggregator.aggregate()` | Engine2 | نفس المشكلة — **لا يُهيَّأ (instantiate) في أي مكان** | — |
| `DecisionEngine.decide()` | Engine3 | **لا يُهيَّأ في أي مكان**، ولا يستقبل أي `MarketState` حقيقي | تعليق داخل الكود نفسه يؤكد ذلك (انظر أعلاه) |
| `ExecutionCommand` → `Mt5BridgeClient` | Engine4 | **`Mt5BridgeClient(` لا تُستدعى في أي مكان** | `grep` أعطى صفر نتائج خارج ملف التعريف |

**النتيجة:** الـ pipeline **ليس "يعمل جزئياً"** — هو **منقطع عملياً من أول خطوة بعد الاستقبال**. كل محرك يعمل ككيان معزول قابل للاختبار الوحدوي (unit-testable)، لكن لا يوجد composition root (لا `Bootstrap` شامل، لا `Application`، لا `Service`) يقوم بـ:
```kotlin
eventBus.market.collect { raw ->
    val marketEvent = quoteNormalizer.normalize(raw, now)
    val marketState = informationAggregator.aggregate(...)
    val cmd = decisionEngine.decide(marketState, ...)
    mt5BridgeClient.send(cmd)
}
```
هذا الكود **غير موجود إطلاقاً** في أي ملف بالمشروع.

**مشاكل تقنية إضافية رُصدت (بمعزل عن الانقطاع الكلي):**
- `println()` بدلاً من `android.util.Log` داخل `CTraderSocketClient.kt` (أسطر معالجة الأخطاء وليس مسار كل tick) — منخفض التأثير على latency لكنه ممارسة سيئة على Android (يُكتب دائماً حتى في release builds، لا يُصفّى بمستويات log).
- لا توجد آلية `retry`/circuit-breaker مرئية تربط فشل `CTraderSocketClient` بإعادة تشغيل الجزء الأسفل من الـ pipeline (لأن ذلك الجزء غير موجود أصلاً).

---

## 4) بنية الـ 12 Broker

**نتيجة الفحص: هذا التصميم غير موجود في الكود إطلاقاً — Category E (MISSING)، ليس C أو D.**

الدليل:
- `grep -rn "broker\|Broker"` في كل الملفات الفعلية: النتائج فقط داخل `Mt5BridgeClient`/`BridgeMessages`/`bridge_service`/`mt5-ea` — وكل هذه الاستخدامات تعني "MT5 Bridge" (الجسر البرمجي)، **وليس "broker" بمعنى وسيط تداول متعدد**.
- `Engine1Bootstrap.kt` يحتوي `hostDemo`/`hostLive`/`clientId`/`clientSecret` — **قيمة واحدة فقط لكل منها**. لا array، لا list من endpoints، لا loop على brokers متعددين.
- لا يوجد أي enum أو data class باسم يشير إلى قناة/مصدر بيانات متعدد (`BrokerChannel`, `DataSource`, إلخ).
- بالتالي: لا وجود لـ "channel 1-12 مقابل channel 13/14 تنفيذ" — لأن القنوات الـ 12 نفسها غير موجودة، فالفصل المطلوب إثباته غير قابل للتقييم لأن أحد طرفيه معدوم.

**لا latency measurement بين مصادر متعددة، لا tick arrival comparison، لا "أسرع بروكر" — كل هذا معدوم.**

---

## 5) Lead/Lag + Price Leadership

**Category: E — MISSING بالكامل.**
لا يوجد أي كلاس أو function تقارن بين مصدرين للسعر. `SequenceTracker.kt` و`FreshnessGuard.kt` الموجودين في Engine2 يتعاملان مع تسلسل/حداثة **مصدر واحد فقط** (كشف out-of-order وstale ضمن نفس الـ stream)، وليسا مقارنة بين مصادر متعددة. لا يوجد algorithm لتحديد "من رأى الحركة أولاً" لأن مصدر البيانات الوحيد أصلاً هو حساب cTrader واحد.

---

## 6) DOM / Liquidity / Reversal Gate

- `DomEngine.kt`, `LiquidityEngine.kt`, `FlowEngine.kt` موجودة فعلياً بمنطق حساب حالة (state) لكل منها (`DomState`, `LiquidityState`, `FlowState`).
- **لا يوجد "reversal gate"** بهذا المعنى الموصوف في السؤال (منطقة انعكاس محتملة → مراقبة بروكرات متعددة → تأكيد → قرار دخول). ما هو موجود هو أبسط بكثير: `InformationAggregator.aggregate(dom, flow, liquidity, freshnessOk)` يدمج الثلاثة في `MarketState` واحد مع `direction`/`pressureScore`/`confidence`/`absorptionDetected`/`liquidityVacuum`/`invalidation` — هذا **microstructure fusion**، وليس reversal-zone detection متعدد المصادر.
- **stale DOM protection موجودة فعلاً**: `dataFreshnessOk: Boolean` يُمرَّر صراحة إلى `MarketState`، ويُستخدم لاحقاً — لكن بما أن `InformationAggregator` نفسه غير مُستدعى في الـ pipeline الحي، فهذه الحماية **غير مفعّلة فعلياً في أي تنفيذ حي**.
- **الخلاصة: Category C (جزئياً) للكود نفسه، لكن Category B (منفصل عن live path) للتكامل الكلي** — لأن الكود موجود وسليم منطقياً، لكن السؤال يفترض تصميماً أكثر تعقيداً (12 مصدر + reversal gate) لم يُبنَ.

---

## 7) Composite Decision — EntryConsensusResult / FinalExecutionPlan

**Category: E — MISSING.** لا يوجد أي كلاس بهذين الاسمين أو ما يعادلهما وظيفياً بنفس النطاق. الأقرب فعلياً هو:
- `MarketState` (Engine2 → يخرج من `InformationAggregator`)
- `ExecutionCommand` (sealed class في Engine3: يحتمل يكون `NoAction`, `CloseBasket`, وأنواع فتح/طبقات من `GridEngine` — لم أفحص كل الأنواع الفرعية بالتفصيل الكامل في هذه الجولة)

هذه الكلاسات **لا تدمج** كل العناصر العشرة المذكورة في السؤال (Price Consensus, Candle Consensus, Tick Speed, Lead/Lag, DOM Consensus, Liquidity, Existing Strategy, Risk Allocation, Spread, Execution feasibility) — فقط DOM+Flow+Liquidity+Microstructure (4 من 10)، ولا Lead/Lag ولا Tick Speed Analysis ولا Spread-aware feasibility ظاهرة في `ExecutionCommand`.

وحتى لو افترضنا أن `ExecutionCommand` هو المكافئ العملي لـ `FinalExecutionPlan`: **هو لا يصل للتنفيذ فعلياً** لأن `DecisionEngine` (منتِج `ExecutionCommand`) لا يُستدعى من أي مكان، و`Mt5BridgeClient` (مستهلك محتمل) لا يُستدعى من أي مكان أيضاً — **الفجوة موجودة على الطرفين**.

---

## 8) Strategy 2 / Live Rebinding

**Category: E — MISSING بالكامل.** بحثت حرفياً عن `ArbitrageEngine`, `ArbitrageStrategyProcessor`, `TickBus`, `MT5AccessibilityService`, `Strategy 2`, `Strategy2` — **صفر نتائج في كل الملفات**. لا يوجد Android `AccessibilityService` من أي نوع (وهذا منطقي فعلاً — النظام يستخدم WebSocket + File IPC بدل الاعتماد على accessibility injection في تطبيق MT5). سلسلة الاستدعاء المطلوب إثباتها في السؤال (`TickBus → ArbitrageStrategyProcessor → DOM Gate → 12-Broker Lead/Lag → ... → executeSingleTrade() → MT5AccessibilityService`) **غير قابلة للإثبات لأن كل عناصرها تقريباً غير موجودة في هذا الكود.** هذا السؤال يبدو مبنياً على وصف مشروع/نسخة مختلفة تماماً عمّا هو في الملفات الثلاثة المرفوعة فعلياً.

---

## 9) Execution

- إرسال BUY/SELL: عبر `ExecutionCommandMapper.kt` (Engine4) → `BridgeEventMapper.kt` → `Mt5BridgeClient` عبر WebSocket → `bridge-service` (Python، `websockets` + `FileIpc`) → `mt5-ea/BridgeExpert.mq5` (يقرأ/يكتب ملفات، MQL5 القياسي لتفادي قيود الشبكة في MT5).
- **Broker تنفيذ واحد فقط**: MT5 عبر EA واحد. لا اختيار ديناميكي بين برokرات تنفيذ متعددة (لأن الفرضية الأساس لسؤالك عن 12+2 قناة غير مطبَّقة).
- **Idempotency: موجودة فعلياً وبشكل جيد.** `bridge_service/idempotency.py` → `IdempotencyStore.check_and_mark(client_command_id)` يمنع تنفيذ نفس الأمر مرتين خلال TTL محدد (300 ثانية افتراضياً) — تعليق صريح يوضح أنها تحمي من إعادة الإرسال بسبب اتصال موبايل غير مستقر. **هذا Category A حقيقي** (تحقق كود مباشر، منطق سليم، thread-safe عبر `Lock`).
- **Volume**: لم أتحقق بعمق كافٍ من `GridEngine`/`RiskEngine` لتحديد إن كان ثابتاً أو ديناميكياً بدقة كاملة في هذه الجولة — يحتاج قراءة كاملة لـ `RiskEngine.kt` (لم أفتحه بالكامل).
- **rejected orders / timeout**: `ExecutionStatus` في `protocol.py` يحتوي `REJECTED`, `FAILED`, `PARTIAL_FILL` — البنية موجودة لالتقاط هذه الحالات، لكن **لم أتحقق** إن كان `Mt5BridgeClient` في Kotlin يتعامل مع كل حالة برد فعل مناسب (retry؟ إلغاء؟ تنبيه المستخدم؟) لعدم استدعائه في المشروع أصلاً ليكون له سياق تشغيلي حقيقي.
- **Order/Position state reconciliation**: `AccountStateLayer.kt`/`PositionStore.kt` موجودة لكنها تعتمد على بيانات قادمة من نفس الجسر (Engine4) غير الموصول — Category C.

---

## 10) Exit / Protection

- `ExitEngine.kt`: منطق exit مبني على `MarketState.invalidation` (المحسوبة في Engine2) + `grid.basketPnl` — **منطق واحد فقط لطبقة الحماية** (انعكاس تقييم الفرضية)، وليس طبقات مستقلة متعددة كما هو موصوف في السؤال (structural invalidation / liquidity failure / reversal failure / spread deterioration / execution failure / stale data / emergency / profit lock / smart trailing — تسع طبقات).
- **`smartProfitLockArmed` — غير موجود إطلاقاً في الكود (E).**
- **Smart Trailing — غير موجود (E)** كوظيفة منفصلة.
- **spread deterioration كطبقة حماية مستقلة في exit — غير ظاهرة** في `ExitEngine.kt` (السبريد لا يظهر كمعامل في `decide()`).
- **الخلاصة: يوجد Exit-on-invalidation واحد صحيح ومكتوب جيداً (A داخلياً)، لكن باقي طبقات الحماية المذكورة في السؤال غير موجودة (E) أو غير مؤكدة لعدم فحصي الكامل لـ `RiskEngine.kt`/`GridEngine.kt` بالتفصيل.**

---

## 11) Timing / Low Latency

- **تصميم EventBus جيد فعلياً لهذا الغرض**: مسار "market" بدون backpressure (drop-oldest) لتفادي تجميد hot path، ومسار "critical" مع backpressure حقيقي (suspend) لضمان عدم فقد أوامر حرجة — هذا تمييز معماري صحيح ومقصود (موثّق بتعليق يشير لـ"master spec section 37").
- **لا استخدام واضح لـ `System.nanoTime()` مقابل `System.currentTimeMillis()`** بشكل متسق في كل الملفات التي فتحتها — `Clock.kt` موجود لكن لم أفحص تفاصيله الداخلية الكاملة في هذه الجولة.
- `println()` غير محسّن (راجع قسم 3) — تأثير منخفض، ليس داخل حلقة كل tick بل داخل معالجة أخطاء/handshake.
- **لا يوجد أي دليل على استخدام حقيقي لمصطلح HFT وأنا لن أستخدمه** — النظام أصلاً غير متصل حياً، فلا معنى لتقييم latency لنظام لا يعمل end-to-end.
- **لا استعلامات قاعدة بيانات أو UI calls داخل hot path** لأنه لا توجد قاعدة بيانات ولا UI في المشروع أصلاً.

---

## 12) Failure / Safety Analysis (تحليل منطقي — الكود لا يُشغَّل فعلياً)

| السيناريو | Detection | Response | Fail-safe | Recovery | الحالة |
|---|---|---|---|---|---|
| broker 1 يتوقف (single cTrader connection) | `ConnectionSupervisor.kt` موجود | `Backoff.kt` (engine1) موجود | غير مؤكد بالتفصيل | إعادة اتصال محتملة عبر Backoff | C (الكود موجود لكن غير مختبر ولا موصول بباقي الـ pipeline) |
| عدة brokers تتوقفون | غير قابل للتقييم (لا يوجد أصلاً +1 broker) | — | — | — | E |
| DOM stale | `FreshnessGuard.kt` + `dataFreshnessOk` flag موجودان في المنطق | يُمرَّر كـ boolean لكن الاستهلاك النهائي غير موصول حياً | — | — | C |
| cTrader connection ينقطع | `ConnectionSupervisor` | `Backoff` | لا دليل على تنبيه upstream للمحركات الأخرى (غير موصولة أصلاً) | — | C |
| MT5 bridge ينقطع | `Backoff.kt` (engine4) موجود | إعادة محاولة WebSocket | `IdempotencyStore` يحمي من تكرار عند إعادة الاتصال | — | B (الكود موجود، غير موصول بمصدر قرار حي) |
| duplicate tick | `SequenceTracker.kt` | يتعامل مع ترتيب/تكرار على مستوى stream واحد | — | — | A داخلياً / B خارجياً |
| out-of-order tick | `SequenceTracker.onEvent` يرجع `OUT_OF_ORDER` ويُسقط الحدث | نعم، موثّق ومُطبَّق | — | — | A داخلياً |
| stale tick | `FreshnessGuard.isFreshQuote()` | يُسقط الـ tick القديم | — | — | A داخلياً |
| order rejected | `ExecutionStatus.REJECTED` معرّف في البروتوكول | التعامل الفعلي في Kotlin غير مؤكد بالكامل | — | — | C |
| position state غير متزامن | `AccountStateLayer` مصمم لذلك لكن يعتمد على بيانات من جسر غير موصول | — | — | — | C |
| app/service restart, process killed | **لا يوجد Android Service حقيقي أصلاً** (لا Foreground Service معرّف) — فلا معنى لتقييم "restart resilience" لخدمة غير موجودة | — | — | — | E |
| coroutine cancellation | `SupervisorJob()` مستخدم في `Engine1Bootstrap` (تصميم صحيح لعزل فشل child coroutines) | — | — | — | A جزئياً |
| exception داخل market-data pipeline | لا try/catch شامل مرئي يغلف كامل مسار المعالجة لأن المسار نفسه غير مبني | — | — | — | E |

---

## 13) Build / APK Readiness

**Category: F — BUILD/DEPLOYMENT BLOCKER (حرج).**

الأدلة المباشرة:
- `find . -iname "settings.gradle*"` → **لا نتائج** في كامل المشروع.
- `find . -iname "gradlew*"` → **لا نتائج**.
- `find . -iname "AndroidManifest.xml"` → **لا نتائج**.
- ملفات البناء الموجودة هي `*.kts.snippet`× 4 فقط — أي "مقتطفات" يُفترض أن يلصقها المستخدم يدوياً داخل مشروع Android Studio حقيقي، **وليست ملفات Gradle قابلة للتنفيذ بذاتها**. حتى تعليق داخل `build.gradle.kts.snippet` نفسه يقول: "Root-level consolidated snippet... apply both if modules are separate" — أي أن المطوّر نفسه يعرف أن هذا snippet وليس build system جاهز.
- لا `Activity` واحدة، لا `Application` class → حتى لو أُنشئ مشروع Android حوله، **لا توجد نقطة دخول (entry point) ليبدأ التطبيق منها.**
- **الخلاصة الحاسمة:** هذا المشروع **لا يمكن أن يُعمل عليه `./gradlew assembleDebug` حالياً** لأنه لا يوجد Gradle wrapper ولا `settings.gradle` يجمع الـ modules الأربعة (وaccount-state-layer) في مشروع واحد. الحد الأدنى لجعله قابلاً للبناء: إنشاء مشروع Android Studio جديد، عمل `settings.gradle.kts` يضم كل الـ modules، دمج الـ snippets الأربعة داخل `build.gradle.kts` فعلي لكل module، إضافة `AndroidManifest.xml` لكل module (أو module تطبيق رئيسي واحد)، وكتابة composition root (Application/Service) يربط المحركات الأربعة كما هو موضح في القسم 3.
- `bridge-service` (Python) و `mt5-ea` (MQL5) **منفصلان تماماً عن مسألة Android build** — هذان الجزءان لهما بيئة تشغيل مختلفة (خادم Python + منصة MT5) ولا "build" Android بينهما.

---

## 14) التصنيف النهائي

### A — VERIFIED WORKING (بالـ call path الفعلي)
- ربط protobuf↔Java المولّد (على العينات المفحوصة).
- التركيب الداخلي: `GridEngine → RiskEngine`, `InformationAggregator → MicrostructureEngine`, `DecisionEngine → ExitEngine/GridEngine` (كل هذه استدعاءات حقيقية موثّقة بالكود).
- `IdempotencyStore` في bridge-service.
- `SequenceTracker` (out-of-order detection) و`FreshnessGuard` (staleness) — منطق سليم ومُطبَّق داخلياً.
- بروتوكول WebSocket + File IPC بين Android↔Python↔MT5-EA متسق البنية على الطرفين.

### B — PRESENT BUT DISCONNECTED
- `QuoteNormalizer`, `InformationAggregator`, `DecisionEngine`, `Mt5BridgeClient` — موجودون، منطقهم الداخلي سليم غالباً، **لا caller خارجي لأي منهم.**
- `EventBus.market` / `.critical` — يُنشَر إليهما (Engine1) لكن لا يُقرآن أبداً.
- `DomEngine`, `LiquidityEngine`, `FlowEngine` — موجودون كمدخلات متوقَّعة لـ `InformationAggregator.aggregate()` لكن استدعاءهم الفعلي (من هو الذي يبنيهم ويستهلك مخرجهم) غير موجود.

### C — PARTIALLY CONNECTED
- `AccountStateLayer`/`PositionStore` — مصمّمة بشكل صحيح لكنها تعتمد على مصدر بيانات (Engine4↔MT5) غير موصول حياً.
- معالجة `stale DOM` / `order rejected` — موجودة كـ types/flags لكن الاستهلاك الفعلي غير مكتمل التحقق.

### D — INCORRECT IMPLEMENTATION
- لم أرصد حالة واضحة من هذا النوع في الكود الذي فحصته (أي كود منطقه **خاطئ** رغم كونه متصلاً بالكامل) — لأن معظم الكود المفحوص إما غير متصل أصلاً (B) أو غير موجود (E). قد توجد حالات D داخل `RiskEngine.kt`/`GridEngine.kt` بالتفصيل الكامل الذي لم أفحصه بعد سطراً بسطر.

### E — MISSING
- كامل بنية الـ 12 broker.
- Lead/Lag engine.
- Consensus engine / `EntryConsensusResult` / `FinalExecutionPlan`.
- `ArbitrageEngine` / `ArbitrageStrategyProcessor` / `Strategy 2` / `TickBus` / `MT5AccessibilityService`.
- `smartProfitLockArmed` / Smart Trailing كوظيفة منفصلة.
- قاعدة بيانات / persistence حقيقية.
- UI/Dashboard بالكامل.
- Android entry point (`Activity`/`Application`/`Service`).
- Gradle project حقيقي (`settings.gradle`, `gradlew`, `AndroidManifest.xml`).
- Composition root يربط Engine1→2→3→4.

### F — BUILD/DEPLOYMENT BLOCKER
- غياب `settings.gradle`/`gradlew`/`AndroidManifest.xml` بالكامل — **يمنع أي build فعلي، هذا أعلى أولوية عملياً.**

### G — LATENCY/RACE/SAFETY RISK
- `println()` بدل `Log` في `CTraderSocketClient` (منخفض التأثير، لكنه code smell لأي مسار قد يتكرر).
- لا يوجد composition root يعني عدم وجود أي نقطة واحدة لاختبار race conditions حقيقية بين coroutines عبر المحركات — الخطر غير قابل للتقييم الآن لأن الأجزاء غير مجمّعة، لكنه **خطر مؤجَّل** يجب تقييمه فور بناء composition root (خاصة تزامن `EventBus.critical` مع `AccountStateLayer` ومع أي polling في `Mt5BridgeClient`).

---

## الرسم: REAL CURRENT LIVE PIPELINE مقابل INTENDED INSTITUTIONAL PIPELINE

**REAL CURRENT (ما يعمل فعلياً إذا شغّلت الكود اليوم):**
```
[Engine1Bootstrap.start()]
   → CTraderSocketClient (TLS+OAuth2+handshake) ✅ يعمل بمعزل
   → MarketDataLayer.onRawMarketEvent()
   → EventBus.publishMarket() ✅ ينشر
   → EventBus.market (SharedFlow) ⛔ DEAD END — لا مشترك
                                          [التوقف الكلي هنا]

[منفصلون تماماً، بلا caller خارجي، بلا تشغيل حي]:
   QuoteNormalizer  |  InformationAggregator  |  DecisionEngine  |  Mt5BridgeClient
   (كل واحد صحيح داخلياً، لا أحد منهم يستدعي التالي)

[bridge-service (Python) + mt5-ea (MQL5)]
   ✅ بروتوكول متسق، ✅ idempotency تعمل
   لكن لا شيء يصلها لأن Mt5BridgeClient (Android) لا يُشغَّل أبداً
```

**INTENDED (كما يوصف في السؤال / التصميم الطموح المفترض):**
```
12 Broker Channels (1-12) → مقارنة Lead/Lag لحظية
      → DOM/Liquidity Reversal Gate (12-broker consensus)
      → Composite Decision (Price+Candle+TickSpeed+LeadLag+DOM+Liquidity+Strategy+Risk+Spread+Feasibility)
      → EntryConsensusResult → FinalExecutionPlan
      → Strategy2 (TickBus→ArbitrageStrategyProcessor→...→executeSingleTrade())
      → Execution Channel 13 (MT4) / 14 (MT5) — منفصل عن قنوات القياس
      → Smart Exit/Trailing (9 طبقات حماية مستقلة) + smartProfitLockArmed
```

**الفجوة = كل شيء تقريباً في التصميم الطموح غير موجود في هذا الكود، والموجود فعلاً (نظام 4-محركات لمصدر واحد + جسر MT5 واحد) غير مُجمَّع (assembled) أصلاً.**

---

---

## 15) الجولة الثانية — فحص تفصيلي إضافي (RiskEngine / GridEngine / Clock / Mt5BridgeClient كاملة)

### 15.1 `RiskEngine.kt` + `PercentOfEquityLotSizer` — نتيجة مهمة (Category D محتمل)
- **Volume ديناميكي فعلاً**، وليس ثابتاً: `lot = (equity × riskPercentPerTrade/100) / pointValuePerLot`.
- لكن `pointValuePerLot` له **قيمة افتراضية مكتوبة `1.0`**، والتعليق في الكود نفسه يحذّر: *"instrument-specific — MUST be set correctly per symbol before use"*. بما أن **لا يوجد أي مكان في المشروع يستدعي `PercentOfEquityLotSizer(pointValuePerLot = ...)` بقيمة مخصّصة لكل رمز** (لأن الكلاس نفسه غير مُهيَّأ من أي composition root أصلاً — يتفق مع نتيجة القسم 3)، فإن استخدامه كما هو **سينتج حجم صفقة (lot) خاطئ جذرياً** بمجرد تشغيله فعلياً على أي رمز غير مُعاير له `pointValuePerLot=1.0` بالصدفة. هذا **Category D (Incorrect if used as-is) + G (Safety Risk)** وليس مجرد B، لأنه إن رُبط الـ pipeline يوماً دون تعديل هذه القيمة، **النظام سينفّذ بحجم مركز خاطئ على حساب حقيقي.**
- المطوّر نفسه يصنّف `PercentOfEquityLotSizer` كـ *"DEFAULT / PLACEHOLDER STRATEGY... NOT YET A CONFIRMED FINAL DECISION"* — أي أن هذا الجزء **معروف للمطوّر بأنه غير جاهز للإنتاج**، وهذا يتوافق مع تصنيفي.
- **لا يوجد أي معامل spread في `RiskEngine` ولا `GridEngine`** — تأكيد إضافي أن "execution feasibility بعد spread/cost" المطلوبة في السؤال (المرحلة 6) **غير مطبَّقة (E) في مسار اتخاذ القرار فعلياً**، رغم وجودها ضمنياً في mt5-ea/bridge كحقل بيانات فقط (سعر تنفيذ)، وليس كشرط قرار.
- **إيجابي حقيقي (Category A):** منطق `checkGate()` صارم وصريح دائماً (margin level, maxLayers, maxExposureLots, basket risk %, free margin) — كل رفض يحمل سبباً نصياً، لا "تخمين ذكي" — يطابق ما يسمّيه الكود "Safety Layer section 38".
- **إيجابي حقيقي آخر:** `GridEngine.decideLayerAddition()` لا يضيف طبقة تلقائياً عند مجرد وصول السعر لمسافة معينة (كما في مارتينجال الأعمى) — بل يعيد تقييم الاتجاه/الثقة/invalidation/السيولة من الصفر عند كل "trigger"، وهذا مصمَّم عمداً كتصحيح واعٍ لمخاطر المارتينجال العمياء (موثّق بتعليق صريح بالكود). **هذا تصميم جيد فعلياً.**

### 15.2 `ExecutionCommand.kt` — Category A
- كل نوع أمر (`OpenPosition`, `ClosePosition`, `CloseBasket`, `PartialCloseBasket`, `NoAction`) يحمل `decidedAtNs: Long = System.nanoTime()` تلقائياً عبر default parameter — تصميم ذكي لقياس latency بدون الحاجة لتعديل كل موقع استدعاء.
- `NoAction` **كائن أول-درجة دائماً يُصدَر صراحة مع سبب** — لا يوجد "تجاهل صامت" في أي فرع من فروع `GridEngine`/`ExitEngine`/`RiskEngine` التي فحصتها. هذا يطابق فعلياً معيار "Detection → Response" المطلوب في المرحلة 12 على مستوى منطق القرار (بمعزل عن كونه غير موصول حياً).

### 15.3 `Clock.kt` — Category A
- فصل صريح وصحيح بين `nowMs()` (wall-clock، `System.currentTimeMillis()`) و`monotonicNs()` (`System.nanoTime()`)، مع تعليق يمنع استخدام `System.currentTimeMillis()` مباشرة في أي مكان آخر بالمشروع — ولاحظت فعلاً الالتزام بذلك في `ExecutionCommand`/`Mt5BridgeClient` (تستخدم `nanoTime()` للـ latency كما يجب).
- `FakeClock` لأغراض الاختبار موجود ومصمَّم جيداً (`advanceMs` يمنع الرجوع للخلف). **لا دليل فعلي على وجود ملفات اختبار Kotlin تستخدمه** (لم أجد مجلد `test/` أو `androidTest/` في `engine1-receiving` وقت الفحص) — أي أن هذا الأساس الجيد للاختبار **موجود بدون اختبارات فعلية تستهلكه (Category B جزئياً)**.

### 15.4 `Mt5BridgeClient.kt` (الكود الداخلي الكامل) — Category A داخلياً، B خارجياً (تأكيد)
هذا أفضل ملف في المشروع من ناحية جودة الهندسة:
- **إعادة اتصال حقيقية** (`scheduleReconnect` + `Backoff`) عند `onClosed`/`onFailure`.
- **معالجة timeout بذكاء حقيقي**: عند انتهاء `commandTimeoutMs` (10 ثوانٍ افتراضياً)، **لا يستسلم فوراً** — يرسل استعلام حالة واحد (`queryCommandStatus`) للتأكد أن النتيجة لم تصل فقط بسبب انقطاع لحظي، ثم يعيد `null` فقط إن بقيت النتيجة غير معروفة فعلاً. **`null` يُعامَل صراحة كـ "غير معروف"، وليس نجاحاً أو فشلاً ضمنياً** — هذا بالضبط ما طلبه السؤال في المرحلة 9 (timeout handling صحيح).
- **`isConnected` check قبل الإرسال** مع رمي exception صريح بدل التخمين — يطابق فلسفة "Safety Layer: never guess" المذكورة في تعليقات الكود.
- **قياس latency حقيقي** (`recordDecisionToAckLatency`) من `decidedAtNs` (في Engine3) حتى وصول الـ ack — **مع تحذير دقيق وصحيح في الكود نفسه** بأن هذا القياس صالح فقط داخل نفس JVM process، وغير صالح لمقارنته مباشرة بتوقيتات الـ EA/Bridge Service (ساعات مختلفة تماماً) — هذا فهم تقني دقيق وصحيح من المطوّر لمشكلة توزّع الساعات (clock skew) بين الأنظمة.
- **Idempotency على مستوى Android**: `clientCommandId` فريد لكل أمر (`ConcurrentHashMap<String, CompletableDeferred<...>>`) — متسق مع `IdempotencyStore` في bridge-service.
- **التأكيد النهائي:** رغم كل هذه الجودة، **الكلاس نفسه `Mt5BridgeClient(` لا يُستدعى (instantiate) من أي مكان في المشروع بأكمله** — تأكيد إضافي مستقل لنتيجة القسم 3.

### 15.5 خلاصة الجولة الثانية
- لا توجد حالة "D — تنفيذ خاطئ رغم الاتصال الكامل" بمعنى صارم (لأن لا شيء متصل بالكامل)، **لكن تم رصد حالة D حقيقية وخطيرة داخل مكوّن معزول**: `PercentOfEquityLotSizer` بقيمة `pointValuePerLot=1.0` الافتراضية — **لو رُبط الـ pipeline غداً بدون معايرة هذه القيمة لكل رمز تداول، النظام سيحسب أحجام صفقات خاطئة على حساب حقيقي.** هذه أعلى أولوية للمراجعة بعد إصلاح مشكلة عدم الربط الأساسية (القسم 3) ومشكلة البناء (القسم 13).
- جودة الكود على مستوى كل ملف بمفرده **أعلى بكثير مما توحي به مشكلة "غير موصول"** — الفجوة الأساسية في هذا المشروع هي فجوة **تجميع (assembly)**، وليست فجوة جودة برمجة على مستوى الوحدة (unit level).

---

---

## 16) الجولة الثالثة — مسار التطور v1 → v2 → v3 (بناءً على الملفات الثلاثة المرفوعة حديثاً)

بعد استخراج ومقارنة `mt5-trading-system.zip` (v1)، `mt5-trading-system-v2.zip` (v2)، و`mt5-trading-system-v3.zip` (v3 — نفس ما فُحص في الجولتين السابقتين):

### 16.1 النتيجة الأهم: **المعمارية لم تتغيّر إطلاقاً عبر الإصدارات الثلاثة**
- عدد الملفات: v1 = 53 ملف، v2 = 67 ملف، v3 = 68 ملف — زيادة تدريجية طبيعية (إضافة ملفات proto حقيقية، اختبارات Python، ملفات مساعدة)، **وليست إعادة بناء معماري.**
- **البنية في الإصدار الأول (v1) هي بالضبط نفس الأربع محركات + account-state-layer + bridge-service + mt5-ea** الموجودة في v3. **لا يوجد أي أثر — حتى في v1 — لنظام 12 بروكر، Lead/Lag، ArbitrageEngine، أو أي من المفاهيم المذكورة في طلب التدقيق الأصلي.** هذا يؤكد بشكل قاطع أن هذه المفاهيم **لم تكن أبداً جزءاً من هذا المشروع في أي مرحلة من مراحله** — على الأرجح تخص مواصفة/تصميم آخر مختلف تماماً (ربما ما يُشار إليه بـ"master spec" في تعليقات الكود، وهو مستند غير مرفوع ضمن الملفات الثلاثة).

### 16.2 ما تغيّر فعلياً بين الإصدارات (تطور حقيقي وموثّق)
| من → إلى | التغيير | الدليل |
|---|---|---|
| v1 | `ProtoMessageCodec.decode()/encode()` **placeholder صريح** يرمي `UnsupportedOperationException` عمداً — بانتظار ملفات `.proto` الرسمية | v1 كان **يعترف بنفسه أنه غير قابل للتشغيل الفعلي بعد** (`decode()` يرمي خطأ دائماً) |
| v1 → v2 | إضافة ملفات `.proto` الرسمية الأربعة + `SymbolRegistry.kt` + `SecureTokenStore.kt` + `SymbolState.kt` + tests Python (`bridge-service/tests/`) | v2 هو أول إصدار فيه بيانات proto حقيقية بدل placeholder |
| v2 → v3 | استبدال `PayloadCategory` (تصنيف داخلي مُخمَّن) بـ `ProtoOAPayloadTypes`/`ProtoCommonPayloadTypes` (أرقام حقيقية من enum الرسمي) + `DepthBookCache.kt` (اكتشاف أن `ProtoOADepthEvent` تراكمي وليس snapshot) + `VOLUME_SCALE=100.0` (اكتشاف أن الحجم بالـ cents) | موثّق حرفياً في `CHANGELOG.md` (راجع القسم 1.2 أعلاه) |
| ثابت عبر الإصدارات الثلاثة | **لا `settings.gradle`, لا `gradlew`, لا `AndroidManifest.xml`, لا `Activity`, لا composition root يربط Engine1↔2↔3↔4 — في أي من الإصدارات الثلاثة** | نفس نتيجة الفحص بالضبط عبر v1/v2/v3 |

**الخلاصة: هذا مشروع في تحسّن تدريجي صحيح ومتّسق (كل إصدار يحل فجوة حقيقية محدَّدة وموثّقة بوضوح: أولاً placeholder→proto حقيقي، ثم تصحيح افتراضات خاطئة عن شكل البيانات). لكنه تحسّن على مستوى "دقة كل محرك بمفرده"، وليس تقدماً نحو الربط الحي (composition) — نفس فجوة "غير مجمّع" موجودة بلا تغيير من v1 حتى v3.**

### 16.3 دليل حاسم إضافي من مستندات المشروع نفسها (v1/v2 `README.md` + `docs/testing-plan.md`)
هذه أهم نقطة اكتُشفت في هذه الجولة — **المشروع نفسه يوثّق بصراحة تامة نفس النتائج التي توصّل إليها هذا الأودت بشكل مستقل**، مما يرفع درجة الثقة في دقة الأودت لأقصى حد:

- `README.md` (v1، الجذر) يقول حرفياً تحت "⚠️ الحالة الحالية": *"قرارات لسه مفتوحة... صيغة حجم اللوت النهائية — `PercentOfEquityLotSizer` = افتراض مؤقت آمن، قابل للاستبدال"* — **مطابق تماماً** لما اكتشفته بشكل مستقل في القسم 15.1 (مشكلة `pointValuePerLot=1.0`) قبل قراءة هذا الـ README.
- نفس الـ README يسرد **"الفجوات الأربعة الموثّقة"** رسمياً من طرف المطوّر نفسه: (1) `QUERY_COMMAND_STATUS` بعد timeout، (2) `gridLevel` لا يرجع في حدث `OPENED` من الـ EA، (3) دقة `asOfMs` (~ثانية وليس مللي ثانية)، (4) غموض `brokerTicketId` بين Netting/Hedging. **هذه فجوات معروفة ومُدارة بوعي من صاحب المشروع، وليست اكتشافات "خفية" — الأودت يؤكدها فقط.**
- **`docs/testing-plan.md` يكشف نقطة جوهرية:** خطة الاختبار الرسمية للمشروع تصف **المرحلة 1 كاختبار كل محرك "منعزل" (Replay/File-based)**، وحتى **المرحلة 2 (Demo Execution)** تنص صراحة: *"مش لازم يكون التطبيق الكامل — سكريبت بسيط يبعت `ExecutionCommand` يدويًا كفاية"*. **هذا يعني أن غياب composition root/Android app حقيقي (القسم 3 والقسم 13 من هذا التقرير) ليس سهواً أو خطأ غير مقصود — بل هو الحالة المتوقعة والمخطَّطة في هذه المرحلة من المشروع.** خطة الاختبار لا تفترض وجود APK قابل للتشغيل أصلاً حتى الآن — الاختبار مصمَّم للالتفاف حول هذه الفجوة عمداً (باستخدام سكريبتات مباشرة بدل التطبيق الكامل).

### 16.4 إعادة تصنيف مهمة بناءً على هذا السياق الجديد
بناءً على دليل 16.3، يجب تعديل قراءة بعض نتائج الأقسام السابقة:
- **القسم 3 والقسم 13 (انقطاع الـ pipeline / غياب Gradle حقيقي):** لا تزال هذه النتائج **صحيحة تماماً كحقائق تقنية (F/B قائمة)** — لا يمكن اليوم بناء APK ولا تشغيل pipeline حي. **لكن يجب عدم قراءتها كـ"خطأ" أو "إهمال"** — هي انعكاس أمين لمرحلة تطوير مبكرة ومخطَّطة عمداً (بناء واختبار كل محرك منعزلاً أولاً، ثم الربط لاحقاً)، وليست دليل فوضى.
- **القسم 15.1 (مشكلة `pointValuePerLot`):** يبقى **تصنيف D/G صحيحاً وعالي الأولوية** إن حدث ربط حي بدون معالجته — لكنه **مُدرَك ومُوثَّق من صاحب المشروع نفسه كقرار معلَّق**، وليس عيباً خفياً غاب عن المطوّر.
- **الفجوات الأربعة (QUERY_COMMAND_STATUS/gridLevel/timestamp precision/brokerTicketId):** هذه الآن **موثّقة رسمياً بمصدرين مستقلين (الأودت + مستندات المشروع)**، وتستحق أن تُدرَج صراحة كبند خاص بها في قائمة الأولويات (لم تكن مذكورة بنفس الوضوح في الجولتين الأولى والثانية لأن ملفات `mt5-ea/*.mqh` الأربعة وملف `docs/mt5-bridge-protocol.md` لم تُفحَص بالتفصيل الكامل بعد).

---

---

## 17) الجولة الرابعة — FINAL PROTOCOL & MT5 EXECUTION GAP REPORT
### فحص كامل لـ `mt5-ea/*.mqh` (الأربعة) + `BridgeExpert.mq5` + `docs/mt5-bridge-protocol.md` + مقارنتها بـ `bridge-service` (Python) و`engine4-execution` (Kotlin)

**ملخص فوري قبل التفاصيل:** ثلاث من الفجوات الأربع المُعلنة **محلولة فعلياً في كود v3** (ليست TODO حقيقي رغم بقاء تعليق قديم واحد يوحي بعكس ذلك) — والرابعة قيد قصوى فيزيائية بمنصة MQL5 موثّقة بأمانة وليست عيباً قابلاً للإصلاح بسهولة. اكتُشفت أيضاً **مشكلة تهيئة (config) حقيقية جديدة لم تكن موثّقة ضمن الفجوات الأربعة الرسمية** — راجع 17.5.

---

### 17.1 الفجوة 1 — `QUERY_COMMAND_STATUS` بعد timeout

| السؤال | الإجابة |
|---|---|
| أين تظهر؟ | `Mt5BridgeClient.kt` (Kotlin، `queryCommandStatus()`) ↔ `bridge_service/server.py` (`_handle_status_query`) ↔ `bridge_service/protocol.py` (`QueryCommandStatus`/`CommandStatusResponse`) ↔ `bridge_service/results_cache.py` |
| ما الذي يحدث حالياً فعلياً؟ | **محلولة بالكامل.** عند timeout (10 ثوانٍ افتراضياً)، Kotlin يرسل `QUERY_COMMAND_STATUS` مرة واحدة. Python يرد من `ResultsCache` (يحتفظ بكل نتيجة تنفيذ لمدة 30 دقيقة، مستقل تماماً عن حالة اتصال الـ WebSocket) بحالة `FOUND`/`PENDING`/`UNKNOWN` — **لا يحتاج سؤال الـ EA مرة أخرى في الوقت الحقيقي.** |
| لماذا كانت تُعتبر مشكلة أصلاً؟ | لأن timeout بدون هذه الآلية يترك Engine 3 لا يعرف أبداً هل نُفّذت الصفقة فعلياً أم لا — خطر تنفيذ مزدوج أو فقدان تتبّع مركز مفتوح. |
| Blocker للتنفيذ؟ | **لا.** الحل الحالي كافٍ وظيفياً. |
| تؤثر على correctness/reconciliation/timing؟ | كانت ستؤثر على reconciliation لو بقيت غير محلولة؛ الآن **الحل الحالي يحمي correctness فعلياً.** |
| أقل تعديل ممكن؟ | **لا شيء مطلوب.** الحد الأدنى الوحيد المتبقي: تحديث التعليق القديم `"QUERY_COMMAND_STATUS TODO"` في `BridgeExpert.mq5` (سطر 22) لأنه **مضلِّل** — الفجوة محلولة على مستوى Python+Kotlin ولا تحتاج أي دور من الـ EA أصلاً (الـ EA لا يعرف بوجود هذه الآلية ولا يحتاجها). |
| يحتاج تعديل Python؟ | لا (موجود ويعمل). |
| يحتاج تعديل Kotlin؟ | لا (موجود ويعمل). |
| يحتاج تعديل MQL5؟ | لا — فقط تصحيح تعليق نصي (توثيقي بحت، صفر تأثير وظيفي). |
| يحتاج تعديل protocol/schema؟ | لا — `QUERY_COMMAND_STATUS`/`COMMAND_STATUS_RESPONSE` موثّقان ضمنياً في الكود لكن **غائبان عن `docs/mt5-bridge-protocol.md` نفسه** (القسم 4 من المستند يذكر فقط 4 أنواع رسائل: `EXECUTION_COMMAND`, `EXECUTION_RESULT`, `POSITION_EVENT`, `ACCOUNT_SNAPSHOT` — **لا يوجد قسم 4.5 لـ `QUERY_COMMAND_STATUS`/`COMMAND_STATUS_RESPONSE`** رغم أنهما مُطبَّقان فعلياً في الكود الثلاثي). هذه فجوة **توثيق فقط**، لكنها فجوة حقيقية يجب سدّها (Category G — خطر ثقة/صيانة، ليس خطر تنفيذ). |
| ممكن بدون تغيير استراتيجية التداول؟ | نعم — الحل بالكامل بنيوي/بروتوكولي، صفر علاقة باستراتيجية القرار. |

**التصنيف: A (الحل نفسه) + G (توثيق البروتوكول الرسمي ناقص لهذه الرسالة، والتعليق القديم في EA مضلِّل).**

---

### 17.2 الفجوة 2 — `gridLevel` لا يُعاد في أحداث الـ EA

| السؤال | الإجابة |
|---|---|
| أين تظهر؟ | `BridgeCommandHandler.mqh` (`BridgeExecuteOpen`) ↔ `BridgeExpert.mq5` (`OnTradeTransaction`, `BridgeParseGridLevelFromComment`) |
| ما الذي يحدث حالياً فعلياً؟ | **محلولة بالكامل.** عند فتح صفقة، `gridLevel` يُكتب داخل تعليق الصفقة نفسها بصيغة `"GL:<n>"` (`BridgeExecuteOpen`، السطر: `string comment = "GL:" + IntegerToString(gridLevel);`). عند حدث `OPENED` لاحقاً في `OnTradeTransaction`، يُقرأ نفس الرقم من `POSITION_COMMENT` عبر `BridgeParseGridLevelFromComment()`. |
| لماذا كانت تُعتبر مشكلة أصلاً؟ | MT5 ليس له حقل native لـ gridLevel — بدون هذا الحل، `Account State Layer` على جانب Android كان سيفقد معرفة رقم الطبقة لكل صفقة مفتوحة، مما يكسر منطق `GridEngine`/`RiskEngine` (الذي يعتمد على `grid.layerCount`/`lastLayerPrice`). |
| Blocker للتنفيذ؟ | **لا.** |
| تؤثر على correctness/state reconciliation؟ | كانت ستؤثر بشدة (حالة Grid غير متزامنة بين Android وMT5 الفعلي)؛ **محلولة الآن.** |
| أقل تعديل ممكن؟ | **لا شيء مطلوب.** ملاحظة دقة: الحل يعتمد على أن الـ broker/الـ MT5 terminal **لا يحذف أو يعدّل comment الصفقة** (بعض الـ brokers تُلحق نصاً إضافياً بالـ comment، مثل partial-fill tags) — يستحق اختباراً تجريبياً واحداً على حساب Demo لتأكيد أن الـ broker المستخدم فعلياً لا يتدخل في الـ comment (نقطة تحقق تشغيلية بسيطة، وليست تعديل كود). |
| Python/Kotlin/MQL5/schema؟ | لا شيء منها يحتاج تعديلاً — الحل مكتمل وذاتي الاحتواء داخل MQL5 فقط (الطرف الوحيد الذي يعرف الـ comment أصلاً). |
| ممكن بدون تغيير استراتيجية التداول؟ | نعم. |

**التصنيف: A (محلولة فعلياً وبطريقة صحيحة هندسياً) — تحقق ميداني واحد موصى به وليس إلزامياً.**

---

### 17.3 الفجوة 3 — دقة timestamps الحالية (~ثانية مقابل millisecond)

| السؤال | الإجابة |
|---|---|
| أين تظهر؟ | `BridgeExpert.mq5` — دالة `BridgeNowMs()` |
| ما الذي يحدث حالياً فعلياً؟ | `BridgeNowMs()` = `TimeGMT()*1000 + (GetTickCount()%1000)`. `TimeGMT()` دقتها ثانية واحدة فقط (لا يوجد دالة MQL5 أصلية لوقت epoch بدقة مللي ثانية). جزء الـ"مللي ثانية" المضاف من `GetTickCount()` **غير متزامن مع الساعة الحقيقية** (هو ms منذ إقلاع التيرمينال/النظام، وليس منذ epoch) — الكود نفسه يوثّق هذا بصراحة تامة في تعليق الدالة. |
| لماذا تعتبر مشكلة؟ | أي قياس latency يعتمد على `asOfMs`/`executedAtMs` القادمة من الـ EA (مقارنةً بساعة Android/Bridge Service) **له هامش خطأ فعلي ±1 ثانية تقريباً** — غير دقيق بما يكفي لقياسات latency على مستوى مللي ثانية الحقيقية بين الأنظمة الثلاثة. |
| Blocker للتنفيذ؟ | **لا.** الصفقات تُنفَّذ وتُؤكَّد بشكل صحيح بغض النظر عن دقة الـ timestamp المرفق — هذا يؤثر فقط على **قياس/تسجيل** الأداء، وليس على التنفيذ الفعلي نفسه. |
| تؤثر على correctness/reconciliation/timing؟ | **لا تؤثر على correctness أو reconciliation** (رقم الصفقة، الحالة، اللوت، السعر — كلها دقيقة ومستقلة عن هذا التوقيت). **تؤثر فقط على دقة قياس الـ timing/latency** بين الأنظمة (تحليل الأداء، وليس صحة القرار أو التنفيذ). |
| أقل تعديل ممكن؟ | **هذه قيد فيزيائي حقيقي في منصة MQL5، وليست خطأ برمجي قابل للإصلاح بتعديل بسيط.** لا توجد دالة MQL5 قياسية لـ epoch-ms حقيقية. أقرب تحسين ممكن (بدون تغيير معماري كبير): استخدام NTP/مزامنة خارجية على مستوى الـ VPS نفسه لضمان تطابق ساعة `TimeGMT()` مع ساعة Android/Bridge Service على الأقل بدقة الثانية (تقليل الانحراف النسبي، لا يحل مشكلة الدقة دون الثانية). حل أكثر تعقيداً (خارج نطاق EA): الاعتماد كلياً على `receivedAtMs` من جانب Bridge Service (الذي له ساعة نظام كاملة الدقة) كمرجع latency بدل الوثوق بـ `asOfMs` القادم من EA لأي قياس دون-الثانية — وهذا بالفعل ما ينصح به تعليق `Mt5BridgeClient.kt` (لا تقارن latency عبر أنظمة بساعات مختلفة). |
| Python/Kotlin/MQL5/schema؟ | لا تغيير حقيقي مطلوب في أي منها إن قُبِل الحل الموصى به (الاعتماد على ساعة Bridge Service للقياسات الدقيقة، لا EA). أي محاولة "إصلاح" داخل MQL5 نفسه محدودة بقيود المنصة. |
| ممكن بدون تغيير استراتيجية التداول؟ | نعم تماماً — لا علاقة له بمنطق القرار إطلاقاً. |

**التصنيف: C (موثّقة بأمانة، غير محلولة بالكامل، لكن الأثر محدود وواضح النطاق — قياس فقط، ليس تنفيذاً) — ليست G لأنها لا تمثل خطر safety/correctness فعلي على التنفيذ نفسه.**

---

### 17.4 الفجوة 4 — غموض `brokerTicketId` بين Netting وHedging

| السؤال | الإجابة |
|---|---|
| أين تظهر؟ | `BridgeCommandHandler.mqh` — `BridgeExecuteOpen()` |
| ما الذي يحدث حالياً فعلياً؟ | **محلولة بالكامل.** الحل يستخدم `DEAL_POSITION_ID` (وليس `ResultDeal()` الخام) عبر `HistoryDealSelect(dealTicket)` — وهذا الحقل **يضبطه MT5 بشكل صحيح تلقائياً في وضعي Netting وHedging معاً** (توثيق MQL5 الرسمي يؤكد هذا: `DEAL_POSITION_ID` يمثّل معرّف الصفقة الفعلي بغض النظر عن نظام الحساب). |
| لماذا كانت تُعتبر مشكلة أصلاً؟ | `ResultDeal()` وحدها ticket صفقة (deal)، وليست بالضرورة نفس ticket المركز (position) — الفرق يظهر تحديداً في حسابات Hedging متعددة الصفقات على نفس الرمز. استخدامها مباشرة كـ`brokerTicketId` كان سيُنتج ربطاً خاطئاً بين أوامر `CLOSE_POSITION` اللاحقة والمركز الفعلي في بعض السيناريوهات. |
| Blocker للتنفيذ؟ | **لا.** |
| تؤثر على correctness/state reconciliation؟ | كانت ستؤثر بشكل مباشر وخطير (إغلاق مركز خاطئ أو فشل إيجاد المركز المطلوب إغلاقه)؛ **محلولة الآن بطريقة صحيحة تقنياً ومستقلة عن نمط الحساب.** |
| أقل تعديل ممكن؟ | **لا شيء مطلوب في الحالة الطبيعية.** الكود نفسه يتعامل بأمانة مع فشل الحل الاحتياطي: لو فشل `HistoryDealSelect` (نادر، مثلاً سباق توقيت في سجل الصفقات)، يرجع إلى `dealTicket` الخام **مع `errorReason` صريح يحذّر بضرورة التحقق اليدوي** — وليس افتراضاً صامتاً. هذا هو بالضبط سلوك "Safety Layer" الصحيح المطلوب. |
| Python/Kotlin/MQL5/schema؟ | لا شيء يحتاج تعديلاً. |
| ممكن بدون تغيير استراتيجية التداول؟ | نعم. |

**التصنيف: A (محلولة بحل صحيح تقنياً، مع معالجة صريحة وغير صامتة لحالة الفشل النادرة).**

---

### 17.5 مشكلة جديدة غير موثّقة ضمن الفجوات الأربعة الرسمية — **خطر تهيئة (config) حقيقي**

فحص `bridge-service/.env.example` مقابل `mt5-ea/BridgeConfig.mqh`:

- `BridgeConfig.mqh` يستخدم `FILE_COMMON` لكل عمليات الملفات — وهذا **يُلزم MQL5 بالكتابة حصراً داخل مجلد ثابت يحدده نظام التشغيل/التيرمينال** (عادةً `%APPDATA%\MetaQuotes\Terminal\Common\Files\`)، وهو **مسار غير قابل للتخصيص** من داخل الكود أو عبر أي إعداد.
- لكن `bridge-service/.env.example` يضع القيمة الافتراضية: `IPC_BASE_DIR=C:\MT5Bridge\ipc` — وهو **مسار مختلف تماماً وغير مرتبط فعلياً بمجلد `Common\Files` الحقيقي لأي تيرمينال MT5.**
- **الخطر الفعلي:** لو نسخ المُشغِّل (operator) قيمة `.env.example` كما هي دون أن يدرك أنه **يجب استبدالها بالمسار الحقيقي الفعلي لمجلد `MetaQuotes\Terminal\Common\Files\bridge`** على جهاز الـ VPS، فإن Bridge Service سيراقب مجلداً فارغاً تماماً بينما الـ EA يكتب فعلياً في مكان آخر — **النتيجة: لا خطأ ظاهر، لا exception، فقط صمت كامل — لا أوامر تصل للـ EA أبداً ولا acks ترجع لأندرويد أبداً.** هذا تحديداً نمط "silent failure" الذي حذّر منه السؤال الأصلي.
- **هذه ليست فجوة كود** (الكود نفسه صحيح في كلا الطرفين) — بل **فجوة توثيق/تهيئة تشغيلية** لم تُذكر ضمن الفجوات الأربعة الرسمية للمشروع، واكتُشفت فقط بمقارنة الملفين ببعضهما.

**التصنيف: G (safety/correctness risk حقيقي وصامت) — أولوية عالية للتوثيق قبل أي نشر فعلي، رغم أنها ليست "خطأ برمجي".**

---

### 17.6 فحص شامل إضافي لكل ملفات `mt5-ea/*.mqh` — نتائج حسب الفئات المطلوبة

| الفئة | الملف/الدالة | النتيجة | التصنيف |
|---|---|---|---|
| Order request | `BridgeExecuteOpen` (`BridgeCommandHandler.mqh`) | يتحقق من `lot>0` و`SymbolSelect` قبل الإرسال؛ **لا يضبط SL/TP إطلاقاً** (`bridgeTrade.Buy(lot, symbol, 0, 0, 0, comment)`) | E (SL/TP غير مطبَّق على مستوى أمر الفتح — متسق مع غياب أي حقل SL/TP في `ExecutionCommand`/البروتوكول بالكامل؛ الحماية تعتمد فقط على `ExitEngine`/`CloseBasket` من جانب Android، وليس broker-side stop) |
| Execution result | `BridgeCommandHandler.mqh` (كل الدوال الأربع) | يبني `BridgeExecutionOutcome` صريحاً دائماً (status/ticket/price/lot/error) — لا يوجد مسار يرجع نتيجة غامضة | A |
| Acknowledgement | `HandleCommandJson` (`BridgeExpert.mq5`) | يُكتب فقط بعد التنفيذ الفعلي، وبطريقة atomic-write؛ لو فشلت الكتابة، **لا يُحذف الملف من `processing`** (يُترك للاسترداد عند إعادة التشغيل) — سلوك صحيح | A |
| Timeout | — | لا يوجد مفهوم "timeout" داخل الـ EA نفسه (التنفيذ متزامن فوري لحظة الالتقاط) — منطقي ومتوقَّع؛ الـ timeout مُدار بالكامل من جانب Android (10 ثوانٍ) | A (لا ينطبق على EA بطبيعته، وهذا صحيح) |
| Duplicate command | — | **محمي عند مصدره في Python** (`IdempotencyStore`, TTL=300 ثانية) قبل وصول أي أمر للـ EA أصلاً — الـ EA لا يحتاج منطق تكرار خاص به لأن كل ملف في `commands_inbox` مضمون أنه فريد ومقصود التنفيذ | A (ملاحظة: نافذة الـ TTL محدودة بـ5 دقائق — قرار تصميم مقصود ومقبول، وليس عيباً) |
| Idempotency (استلام الملف نفسه) | `ProcessInboxCommands` | النقل الفوري من `inbox` إلى `processing` **قبل** القراءة/التنفيذ يضمن استحالة معالجة نفس الملف مرتين حتى لو تكرر الفحص | A |
| Position state | `OnTradeTransaction` | مصدر مستقل عن تنفيذ الأوامر — يلتقط أيضاً إغلاقات SL/TP التلقائية أو صفقات يدوية بنفس الـ magic number؛ تصميم صحيح لعدم فقدان تغييرات خارج مسار الأوامر المباشر | A |
| Order state (rejected) | كل دوال `BridgeExecuteXxx` | تتحقق من `retcode` وتُرجع `REJECTED`/`FAILED` مع `errorReason` نصي واضح (`ResultRetcodeDescription()`) — لا صمت ولا تخمين | A |
| Ticket mapping | راجع 17.4 | محلولة (Netting/Hedging) | A |
| Volume | `BridgeExecuteOpen`/`PartialClose` | يتحقق من `lot<=0`، ويستخدم `bridgeTrade.ResultVolume()` الفعلي (وليس اللوت المطلوب) كـ `filledLot` — صحيح، يعكس partial fills الحقيقية | A |
| Symbol | `BridgeExecuteOpen` | `SymbolSelect(symbol, true)` يتحقق من توفر الرمز في Market Watch قبل أي محاولة تنفيذ | A |
| SL/TP | — | **غير موجود بالكامل في مسار EA أو البروتوكول** — راجع أعلاه | E (متّسق مع بقية النظام، ليس خطأ EA منفرد) |
| Partial close | `BridgeExecutePartialCloseBasket` | منطق سليم: يجمع كل الصفقات المفتوحة لنفس الرمز، يغلق الصفقات الأصغر بالكامل حتى يقترب من الهدف، ثم يستخدم `PositionClosePartial` للصفقة الأخيرة فقط لضبط الكسر المتبقي بدقة؛ يتتبع `failCount` بشكل صريح | A |
| Rejected orders | راجع "Order state" أعلاه | A | A |
| Restart/reconnect (EA-level) | `RecoverOrphanedProcessingCommands` (`OnInit`) | يعالج بأمانة كاملة: يرفض التخمين، يُصدر `FAILED/unverified` صراحةً، وينقل الملف لمجلد `quarantine` بدل حذفه — يطابق تماماً معيار "Detect → Explain، لا صمت" المطلوب في السؤال الأصلي | A |
| كتابة الملفات (atomic) | `BridgeAtomicWrite` | ليست atomic حقيقية 100% (delete-then-move، وليس rename وحيد الخطوة) — لكن هذا **لا يؤثر عملياً إلا على `account_snapshot.json`** (الملف الوحيد الذي يُعاد كتابته فوق نفسه بشكل متكرر)؛ ملفات الـ ack/position_event تُكتب مرة واحدة فقط لكل اسم ملف (لا يوجد ملف سابق لحذفه)، فالمسار الفعلي المُستخدَم هناك هو `FileMove` وحيد الخطوة (rename حقيقي) | A لـ ack/position_event، C لـ account_snapshot (لكن Python يتسامح معه فعلياً بـ retry — راجع `file_ipc.py`) |
| قراءة الملفات (تسامح الأعطال) | `file_ipc.py` | `read_account_snapshot_if_changed()` يلتقط بالضبط حالة "ملف قيد الكتابة" (`JSONDecodeError`/`OSError`) ويعيد المحاولة بالـ poll التالي — يطابق الادّعاء الموثَّق في تعليق `BridgeFileIO.mqh` بدقة | A |
| هشاشة الـ JSON parser | `BridgeJson.mqh` — `JsonFindRawValue` | Parser مبني على بحث نصي مباشر (`StringFind`) عن `"key":` عبر كامل النص، **دون احترام حدود الكائن (object boundaries)**. طالما القيم الحرة الوحيدة (`reason`) لا تحتوي بالصدفة نصاً يطابق نمط `"‎<اسم حقل آخر>":` حرفياً، فلا مشكلة عملية حالياً. لكنه **هشاشة تصميمية كامنة** — لو تغيّر شكل نص `reason` مستقبلاً (مثلاً تضمين JSON فرعي أو نص يحوي علامات اقتباس بأسماء تشبه حقول البروتوكول)، قد يُنتج تحليلاً خاطئاً بصمت (لا exception، فقط قيمة خاطئة). هذا نمط خطر معروف لكل "JSON parser" مبني بالبحث النصي بدل parser حقيقي | G (كامن، غير مُفعَّل حالياً، لكنه خطر حقيقي عند أي تغيير مستقبلي في محتوى `reason` أو حقول نصية حرة أخرى) |
| توثيق داخلي متضارب | `BridgeFileIO.mqh` — تعليق `BridgeDeleteFile` | التعليق يصف سلوكاً قديماً ("تُستخدم لحذف أمر inbox فور قراءته، قبل التنفيذ") **لا يطابق التصميم الحالي الفعلي** (الذي يعتمد على `BridgeMoveFile` للنقل إلى `processing` قبل التنفيذ، وليس الحذف المباشر — موثّق بوضوح في `BridgeExpert.mq5` كـ"FIX per audit") | G (توثيقي بحت، صفر أثر وظيفي، لكنه مصدر التباس محتمل لأي مطوّر يقرأ الكود لاحقاً) |
| مصادقة الاتصال (Bridge API key) | `.env.example` + `Mt5BridgeClient.kt` | `Authorization: Bearer {bridgeApiKey}` — التعليق نفسه يحذّر أنه **يجب أن يطابق حرفياً** بين الطرفين، ولا توجد آلية تحقق آلية (فقط تعليق يذكّر المُشغِّل يدوياً) | C (يعمل لو تمت التهيئة يدوياً بشكل صحيح، لا آلية تحقق/تنبيه عند عدم التطابق غير رفض الاتصال العادي من WebSocket) |

### 17.7 ملخص FINAL PROTOCOL & MT5 EXECUTION GAP REPORT

| # | البند | الحالة النهائية | التصنيف |
|---|---|---|---|
| 1 | `QUERY_COMMAND_STATUS` بعد timeout | محلولة (Python+Kotlin)، تعليق EA قديم مضلِّل، البروتوكول الرسمي (`.md`) لا يوثّقها | A + G (توثيق) |
| 2 | `gridLevel` في أحداث الـ EA | محلولة بالكامل عبر `POSITION_COMMENT` | A |
| 3 | دقة timestamps (~ثانية) | قيد فيزيائي حقيقي بمنصة MQL5، موثّق بأمانة، أثره محدود لقياس الـ latency فقط وليس التنفيذ | C |
| 4 | غموض `brokerTicketId` (Netting/Hedging) | محلولة عبر `DEAL_POSITION_ID`، مع معالجة صريحة لحالة الفشل النادرة | A |
| 5 (جديد) | `IPC_BASE_DIR` مثال تهيئة قد يُضلِّل المُشغِّل ويسبب فشلاً صامتاً كاملاً للجسر | غير موثّقة ضمن الفجوات الأربعة الرسمية | G (أولوية عالية) |
| 6 (جديد) | غياب SL/TP على مستوى أمر الفتح | متّسق مع بقية النظام (لا SL/TP في أي طبقة) — قرار تصميمي وليس خطأ EA | E (تصميمي، ليس عيباً محلياً) |
| 7 (جديد) | هشاشة JSON parser النصي تجاه محتوى حر مستقبلي في `reason` | كامنة، غير مُفعَّلة حالياً | G |
| 8 (جديد) | تعليق `BridgeDeleteFile` متناقض مع السلوك الفعلي | توثيقي بحت | G (منخفض الخطورة) |
| — | كل ما تبقى من order request/result/ack/duplicate/idempotency/position state/order state/ticket/volume/symbol/partial close/rejected/restart | **A تقريباً بالكامل** — جودة هندسية عالية ومتّسقة | A |

**تقييم عام لطبقة MT5 EA تحديداً:** هذه أفضل طبقة في المشروع كاملاً من ناحية معالجة حالات الفشل والصدق التقني (لا تخمين، لا صمت، توثيق دقيق لكل قيد حقيقي). المشاكل المتبقية كلها إما توثيقية (G منخفضة الخطورة) أو قيد منصة حقيقي غير قابل للحل الكامل (C)، **باستثناء بند التهيئة رقم 5 الذي يستحق إصلاحاً توثيقياً فورياً قبل أي نشر حقيقي** لأنه النوع الوحيد هنا القادر على إسقاط الجسر بالكامل بصمت تام دون أي رسالة خطأ.

---

## 18) الإجابة على السؤال الوحيد المطلوب

**السؤال:** هل طبقة Android ↔ Python Bridge ↔ MT5 EA، كما هي في v3 حالياً، صحيحة بما يكفي لنبدأ بعدها بعمل Composition Root، أم توجد مشاكل يجب إصلاحها أولاً؟

**الإجابة: نعم — صحيحة بما يكفي للبدء في Composition Root، بشرط واحد فقط قبل أي نشر حقيقي (وليس قبل بدء الكتابة نفسها).**

التبرير:
- **منطق التنفيذ الثلاثي (Kotlin↔Python↔MQL5) صحيح فعلياً وليس نظرياً فقط** — الفجوات الأربع الرسمية الثلاث الأولى (1، 2، 4) محلولة بأدلة كود مباشرة وليست ادّعاءات. الفجوة الثالثة (دقة الوقت) قيد منصة حقيقي لا يمنع التنفيذ، فقط يحدّ من دقة قياسات latency التحليلية.
- **لا يوجد أي "D — تنفيذ خاطئ" حقيقي في هذه الطبقة** يهدد صحة تنفيذ الصفقات أو حالة المراكز — كل مسارات الفشل معالَجة صراحةً بدل الصمت أو التخمين.
- **الاستثناء الوحيد الذي يجب حسمه قبل النشر الفعلي على حساب حقيقي (وليس قبل البدء بكتابة Composition Root):** توثيق/تصحيح قيمة `IPC_BASE_DIR` الفعلية الصحيحة (بند 17.5) — لأنها المخاطرة الوحيدة القادرة على جعل الجسر بأكمله صامتاً بالكامل دون أي خطأ ظاهر. هذا **ليس عائقاً معمارياً أو برمجياً**، بل خطوة تهيئة تشغيلية واحدة (تأكيد المسار الحقيقي لمجلد `MetaQuotes\Terminal\Common\Files\bridge` على VPS الفعلي واستخدامه في `.env` الحقيقي بدل نسخ المثال حرفياً).
- **لا علاقة لهذا التقييم بمشكلة `pointValuePerLot` (القسم 15.1)** — تلك المشكلة تخص طبقة Engine3 (Kotlin) العلوية، وليست جزءاً من طبقة الجسر الثلاثية محل هذا السؤال تحديداً؛ تبقى بند مستقل واجب المعالجة عند كتابة/ربط Composition Root لأنه سيتغذى مباشرة من نفس المسار الذي سيربطه الـ Composition Root.

**خلاصة عملية:** ابدأ بكتابة Composition Root الآن. وازِ معه (بالتوازي، ليس شرطاً مسبقاً) بندين إداريين بسيطين: (أ) تأكيد `IPC_BASE_DIR` الحقيقي على الـ VPS المستهدف، و(ب) تذكّر معالجة `pointValuePerLot` قبل أي ربط لـ `RiskEngine` الفعلي بالمسار الحي.

---

## توصيات الحد الأدنى (بدون تنفيذ — كما طُلب)

1. **الأولوية القصوى:** بناء composition root حقيقي (Application/Foreground Service) يربط: `EventBus.market.collect { }` → `QuoteNormalizer` → `InformationAggregator` → `DecisionEngine` → `Mt5BridgeClient`. بدون هذا، لا شيء أدناه له قيمة عملية.
2. إنشاء مشروع Gradle حقيقي: `settings.gradle.kts` + `AndroidManifest.xml` + دمج الـ 4 snippets في build files فعلية.
3. توضيح صريح مع صاحب المشروع: هل المطلوب فعلاً هو نظام 12-بروكر Lead/Lag arbitrage (غير موجود حالياً بأي نسبة)، أم أن هذا نظام تحليل-وتنفيذ أحادي المصدر (الموجود فعلاً) والوصف في السؤال يخص نسخة/تصميم مستقبلي مختلف؟ هذا فرق جوهري في حجم العمل المتبقي (نظام واحد مقابل بنية تحتية جديدة كلياً لـ 12 مصدر).
4. **[تم في الجولة الثانية]** `RiskEngine.kt`, `GridEngine.kt`, `Clock.kt`, `ExecutionCommand.kt`, `Mt5BridgeClient.kt` فُحصت بالكامل سطراً بسطر — راجع القسم 15. النتيجة الأهم: **يجب معايرة `pointValuePerLot` لكل رمز قبل أي ربط حي، وإلا سيُحسَب حجم الصفقة خطأً.**
5. **[تم في الجولة الرابعة — راجع القسم 17]** `mt5-ea/*.mqh` الأربعة + `BridgeExpert.mq5` + `docs/mt5-bridge-protocol.md` فُحصت بالكامل. النتيجة: 3 من 4 فجوات رسمية محلولة فعلياً في الكود (وليست TODO كما أوحت تعليقات قديمة)، والرابعة (دقة timestamps) قيد منصة MQL5 حقيقي محدود الأثر. اكتُشف أيضاً خطر تهيئة جديد غير موثّق سابقاً (`IPC_BASE_DIR` — بند 17.5) قادر على إسقاط الجسر بالكامل بصمت.
6. **[تم في الجولة الثالثة]** حُسمت "الفجوات الأربعة" الموثّقة رسمياً في المشروع (القسم 16.3 + 17) — لم تعد تحتاج عملاً إضافياً باستثناء بند التوثيق (17.1) وبند التهيئة الجديد (17.5).
7. **متبقٍّ فعلياً وغير مفحوص بنفس العمق:** `DomEngine.kt`, `LiquidityEngine.kt`, `FlowEngine.kt` (المنطق الداخلي الكامل)، `ExecutionCommandMapper.kt`/`BridgeEventMapper.kt`/`BridgeJsonCodec.kt` بالتفصيل الكامل على جانب Kotlin، و`account-state-layer` الكامل. كما لم يُشغَّل Gradle فعلياً للتحقق الشامل من كل الـ152 getter عبر كل الاستخدامات (تحقّق حالياً فقط على عينة `ProtoOASpotEvent`).
8. **قبل أي عمل على Composition Root:** ثبّت المسار الحقيقي لمجلد `MetaQuotes\Terminal\Common\Files\bridge` على الـ VPS المستهدف واستخدمه في `.env` الفعلي (بند 17.5) — بند إداري بسيط لكنه يمنع فشلاً صامتاً كاملاً لاحقاً. أضف أيضاً قسم `QUERY_COMMAND_STATUS`/`COMMAND_STATUS_RESPONSE` الناقص إلى `docs/mt5-bridge-protocol.md` نفسه (توثيق فقط، الكود لا يحتاج تعديلاً).
