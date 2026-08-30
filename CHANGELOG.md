# CHANGELOG

## v3 — Real Protobuf Binding (بناءً على protoc الفعلي من المستخدم)

المستخدم شغّل `protoc` بنفسه على الملفات الرسمية وأكّد أسماء الـ packages
(`com.xtrader.protocol.openapi.v2`, `.model`, `.proto.commons`, `.commons.model`).

**تغييرات جوهرية:**
- `ProtoMessageCodec`: ربط حقيقي كامل (`ProtoMessage.parseFrom`/`build().toByteArray()`) — صفر placeholder
- `CTraderSocketClient`: كل رسائل الـ handshake (ApplicationAuth/AccountAuth/
  GetAccountList/SymbolsList/SubscribeSpots/SubscribeDepth) مبنية بالـ builder الحقيقي
- `ProtoPayloadTypes.kt` (جديد): أرقام مؤكَّدة حرفيًا من enum الرسمي (2100-2174, 50, 51)
- `QuoteNormalizer`: parsing حقيقي لـ `ProtoOASpotEvent`/`ProtoOADepthEvent`
- `DepthBookCache.kt` (جديد): اكتشفنا إن `ProtoOADepthEvent` تراكمي (incremental) مش
  snapshot — بنينا كاش لإعادة بناء الدفتر الكامل
- `VOLUME_SCALE=100.0` (جديد): اكتشفنا إن `ProtoOADepthQuote.size` بالـ cents، محتاج تحويل
- حذف `PayloadType.kt`/`PayloadCategory` القديمة بالكامل (بقت غير مستخدمة ومتضاربة مع الواقع)
- `build.gradle.kts.snippet` محدَّث بـ `protobuf-javalite` (مش commented-out) + sourceSets

**الحالة:** الكود مُراجَع بدقة، الأودت نظيف، 26 اختبار Python لسه ناجحين.
**لسه غير مؤكَّد:** Gradle build حقيقي — ده الاختبار الوحيد اللي هيثبت
دقة أسماء الـ getters المفترضة (`getBid()`, `hasBid()`, `getSymbolId()`...).

## v3 + Phases A→H (Microstructure Enhancement + Entry/Risk/Exit Intelligence + Composition Root)

**ملخص شامل لكل ما أُضيف فوق v3 الأصلية عبر جلسة تطوير كاملة (Forensic Audit → Phase A → Phase H):**

هذه الإضافات **كلها فوقية (additive)** — لم يُحذف ولم يُعَد كتابة أي منطق أصلي في `DomEngine`/`LiquidityEngine`/`FlowEngine`/`MicrostructureEngine`/`RiskEngine`/`GridEngine`/`ExitEngine`/`DecisionEngine` القديمة، ولا في Engine4/bridge-service/mt5-ea. كل الكود الجديد مُختبَر بمنفذ Python مطابق منطقياً (لا يوجد Gradle/kotlinc في بيئة التطوير حتى الآن)، وأي bug حقيقي اكتُشف بالتنفيذ الفعلي أُصلِح في المصدرين معاً (Kotlin وPython) — راجع تقارير كل Phase للتفاصيل الكاملة.

**Phase A — Depth Memory:**
- `engine2/depth/PriceLevelTracker.kt` (جديد): تاريخ لكل price level (age/persistence/replenishment)، memory-bounded.
- `engine2/replay/ReplayCapture.kt` + `ReplayPlayer.kt` (جديد): تسجيل/إعادة تشغيل JSON-Lines لتيار MarketEvent.
- `DomEngine.kt`: دمج إضافي اختياري لـ`PriceLevelTracker` (بدون تغيير المنطق الحالي).
- **ContractSpecs محسومة استكشافياً**: cTrader لا يوفّر tickValue جاهزاً، يحتاج اشتقاق من `ProtoOASymbol`+تحويل عملة (لم يُوصَل بعد).

**Phase B — Liquidity Zones + Wall Intelligence:**
- `engine2/zones/LiquidityZone.kt`, `LiquidityZoneEngine.kt`, `WallClassifier.kt` (جديد): تجميع مستويات متجاورة إلى zones، آلة حالات 7 حالات، تصنيف جدران بدون ادّعاء "spoofing".
- `LiquidityEngine.kt`: دمج إضافي اختياري.
- **Bug مُصلَح**: `isTrendingDown()` كان يقارن طرفي النافذة فقط، فشل مع نمط "استهلاك ثم تعافي".

**Phase C — Sweep + Absorption + Replenishment:**
- `engine2/zones/SweepEvent.kt`+`SweepDetector.kt`, `AbsorptionEvent.kt`+`AbsorptionDetector.kt`, `ReplenishmentProfile.kt`+`ReplenishmentTracker.kt` (جديد).
- **2 bug مُصلَحان في `SweepDetector`**: ترتيب معالجة zones غير مضمون عند sweep متعدد المستويات بنفس التحديث؛ تتبّع "أقصى نقطة وصلها السعر" كان يبدأ متأخراً فيفوت ارتداداً حدث أثناء التجميع.

**Phase D — OFI + Queue Imbalance + Microprice + Flow:**
- `engine2/microstructure/OrderFlowImbalanceEngine.kt`, `QueueImbalanceEngine.kt`, `DepthAdjustedOfiCalculator.kt`, `MicropriceEngine.kt`, `MicrostructureFusionEngine.kt` (جديد).
- `FlowEngine.kt`: توسعة (persistence/acceleration/decay/reversal/duration) + **إصلاح bug قديم من قبل Phase A** (حالة مشتركة بين الرموز) + `FlowZoneResponseTracker.kt` (جديد).
- **microprice مُفعَّل فعلياً** (كان `0.0` صريحاً) — نفس الصيغة القديمة الصحيحة.
- **Bug أداء مُصلَح**: OFI كان يعيد حساب المجموع كاملاً كل tick (O(n))، أُصلِح لمجموع تراكمي O(1).

**Phase E — Entry Intelligence:**
- `engine3/entry/*.kt` (جديد بالكامل): `OpportunityState`, `EntryZone`, `EntryConfluenceState`, `EntryQualityScoreEngine`, `HardVetoChecker`, `EntryTimingStateMachine`, `CampaignTracker`, `ExecutionFeasibilityGate`, `RiskInterfaceInfo`.
- **Bug/غموض تسمية مُصلَح**: `sweepDirection` أُعيدت تسميته `sweepImpliedDirection` مع توثيق كامل.
- لا daily trade cap في أي مكان — مُختبَر صراحة (500 فرصة مستقلة).

**Phase F — Dynamic Risk + Basket Intelligence:**
- `engine3/risk/ContractSpecs.kt`, `DynamicLotSizer.kt`, `RiskBudget.kt`, `RiskAllocationMapper.kt`, `RiskBudgetController.kt`, `HardRiskVetoChecker.kt`, `PositionConstructionPlan.kt`, `LayerDecisionEngine.kt`, `RiskRecalculator.kt` (جديد بالكامل) — إضافي بجانب `RiskEngine.kt`/`GridEngine.kt` القديمين.
- **يحسم أخيراً مشكلة `pointValuePerLot=1.0` المُعلَّقة منذ الأودت الأصلي** — `DynamicLotSizer` يرفض (`NO_TRADE`) بدل الافتراض غير الآمن.
- سقف 90% لاستخدام Risk Budget مُطبَّق بنيوياً، غير قابل للتجاوز من أي مكوّن.
- **Bug أداء مُصلَح**: `RiskBudgetController.totalAllocated()` كان O(n) لكل استدعاء (O(n²) إجمالاً)، أُصلِح لمجموع تراكمي O(1) (تحسّن ~205×).

**Phase G — Advanced Basket + Exit + Protection:**
- `engine3/exitintel/ThesisHealthEngine.kt`, `ExitConfluenceEngine.kt`, `PartialCloseAndProfitProtection.kt`, `ExitDecisionEngine.kt` (جديد بالكامل) — إضافي بجانب `ExitEngine.kt` القديم.
- Hard conditions تتجاوز كل شيء فوراً؛ soft path يتطلّب استمرارية (hysteresis) لمقاومة الـnoise — مُختبَر مباشرة.
- **اكتشاف سلوكي موثَّق (وليس bug)**: انقلاب `LiquidityZone` يحمل `magnitude=1.0` ثابتة، يُصعِّد فوراً لـSEVERE.

**Phase H — Replay Validation + Composition Root:**
- `composition-root/CompositionRoot.kt` (جديد، module جديد بالكامل): أول wiring حقيقي بين Engine1→Engine2 (A-D)، مع توثيق صريح للفجوات المتبقية (ContractSpecs حية، حلقة تغذية الحساب) بدل كود وهمي.
- **لا يوجد dataset حقيقي بعد** — كل الاختبارات والقياسات حتى هذه اللحظة اصطناعية، مُعلَنة صراحة كذلك.
- التصنيف النهائي: **NOT READY** (راجع `H_Final_Validation_Report.md` للتفاصيل والخطوات التالية).

**الحالة الإجمالية بعد كل الفيزات:** 303 اختبار (Python-executed) ناجحة 100%، صفر انحدار عبر كل الإضافات، صفر تعديل على Engine4/bridge-service/mt5-ea. **JVM/Kotlin performance verification لا يزال PENDING** — لا يوجد Gradle/kotlinc في أي بيئة استُخدمت لبناء هذا الكود حتى الآن.

## v2 / v1

راجع الإصدارات السابقة (نفس المعمارية الأساسية — 4 محركات + account-state-layer + bridge-service + mt5-ea — بلا تغيير جوهري عبر v1→v2→v3؛ التطور كان في دقة كل محرك، وليس المعمارية).
