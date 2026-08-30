# PHASE F COMPLETION REPORT
## Dynamic Risk + Basket Intelligence

**JVM/Kotlin performance verification = PENDING** (لا يزال — لم يتغيّر منذ Phase A).

---

## ملخص فوري

- **9 ملفات Kotlin جديدة بالكامل** في `engine3-decision/.../risk/` — `RiskEngine.kt`/`GridEngine.kt`/`ExitEngine.kt` القديمة **لم تُلمَس إطلاقاً**، ولا أي ملف Engine2، ولا Engine4/MT5 EA/Python bridge.
- **هذه المرحلة تحسم أخيراً مشكلة `pointValuePerLot` المُعلَّقة منذ الأودت الأصلي** — عبر `ContractSpecs` + `DynamicLotSizer` الجديدين، اللذين يرفضان صراحة (`NO_TRADE`) بدل الافتراض غير الآمن `pointValuePerLot=1.0`.
- **36 اختبار جديد نُفِّذ فعلياً وبنجاح 100%** (18 F11 + 18 F12) + **236 اختبار Phase A-E أُعيد تشغيلها بالكامل ونجحت 100%** = **272 اختبار إجمالي ناجح.**
- **خطأ أداء حقيقي واحد اكتُشف وأُصلِح بواسطة الـbenchmark نفسه** (نفس فئة خطأ OFI في Phase D) — راجع القسم 8.
- **سقف الـ90% مُطبَّق بنيوياً، غير قابل للتجاوز من أي مكوّن** — مُختبَر مباشرة.
- **لا daily cap** — نفس مبدأ Phase E، النشاط محكوم بالـRisk Budget فقط.
- **لا regression** في A/B/C/D/E (236/236).

---

## 1) الملفات المعدَّلة أو المُضافة

| الملف | نوع التغيير |
|---|---|
| `risk/ContractSpecs.kt` | **جديد** (F5) |
| `risk/DynamicLotSizer.kt` | **جديد** (F5) — إضافي بجانب `LotSizer`/`PercentOfEquityLotSizer` القديمين، لا يستبدلهما |
| `risk/RiskBudget.kt` | **جديد** (F1) |
| `risk/RiskAllocationMapper.kt` | **جديد** (F2) |
| `risk/RiskBudgetController.kt` | **جديد** (F1/F13) — **يحتوي إصلاح أداء حقيقي، راجع القسم 8** |
| `risk/HardRiskVetoChecker.kt` | **جديد** (F3) |
| `risk/PositionConstructionPlan.kt` | **جديد** (F4/F8: `PositionConstructionPlanner` + `RiskBasketState`) |
| `risk/LayerDecisionEngine.kt` | **جديد** (F6) |
| `risk/RiskRecalculator.kt` | **جديد** (F7) |
| `risk/RiskBudgetTest.kt` | **جديد** — 5 حالات Kotlin مطابقة للمُنفَّذ فعلياً |
| `risk/RiskEngine.kt`, `grid/GridEngine.kt`, `exit/ExitEngine.kt` (القديمة) | **لم تُلمَس إطلاقاً** |
| كل ملفات `engine2-analysis`, `engine4-execution`, `bridge-service`, `mt5-ea` | **لم تُلمَس إطلاقاً** |

---

## 2) Classes الجديدة

`DynamicLotSizer`, `RiskAllocationMapper`, `RiskBudgetController`, `HardRiskVetoChecker`, `PositionConstructionPlanner`, `LayerDecisionEngine`, `RiskRecalculator`.

## 3) Data Models

`ContractSpecs`, `RiskBudget`, `RiskAllocationConfig`/`AllocationMappingResult`/`AllocationTier`, `RiskReservation`/`ReservationResult`, `RiskVetoReason`/`RiskVetoInputs`/`RiskVetoResult`, `PositionConstructionPlan`/`PositionConstructionPlanResult`, `RiskBasketState`, `LayerDecision`/`LayerDecisionInputs`/`LayerDecisionResult`, `ActualFillResult`.

---

## 4) RiskBudget Logic (F1) — التمييز الحرج

**90% هو سقف استخدام الـRisk Budget المُعرَّف، وليس نسبة خسارة من رصيد الحساب.** `configuredMaxRiskBudget` رقم بعملة الإيداع **يُدخِله المُشغِّل نفسه** (مبلغ صغير نسبياً مقارنة بحقوق الملكية بطبيعته)، وهذا الكلاس لا يخترعه — فقط يفرض سقف الـ90% **فوقه**. `RiskBudget.HARD_CAP_FRACTION = 0.90` ثابت غير قابل للتهيئة لقيمة أعلى.

## 5) Risk Allocation (F2) — Mapping واضح وقابل للمعايرة

دالة خطية مُتقطِّعة صريحة (weak→floor، strong→متوسط، exceptional→السقف نفسه)، **موثَّقة صراحةً كـprovisional** عبر `AllocationMappingResult.isProvisional=true` وتعليق الكود. **مُختبَرة مباشرة (F11.1-4):** إشارة ضعيفة (0.2) → تخصيص منخفض؛ قوية (0.8) → أعلى بوضوح؛ استثنائية (0.95) → تصل للسقف بالضبط؛ **حتى عند إشارة=1.0، لا يتجاوز التخصيص 90% إطلاقاً.**

## 6) Hard Risk Vetoes (F3)

9 شروط مستقلة عن الـscore تماماً — **مُختبَرة فرداً فرداً (F11.5, F11.6, F11.11, F11.12 + المزيد)**، بما فيها الحالة الحرجة: إشارة قوية + margin غير كافٍ/بيانات قديمة/تنفيذ غير قابل للتحقق = veto بغض النظر عن جودة الإشارة.

## 7) Position Construction + Dynamic Lot Sizing (F4/F5) — حسم `pointValuePerLot` نهائياً

`DynamicLotSizer` **يرفض العمل** (`NoTrade`) إذا: `ContractSpecs` غير صالحة (بما فيها عدم توفّر معدّل تحويل عملة عند اختلاف عملة التسعير عن الإيداع — بالضبط اكتشاف Phase A)، أو `tickValuePerLot` غير قابل للاشتقاق، أو الحجم المحسوب خارج `[minVolume, maxVolume]`، أو `marginRequirementPerLot` غير متوفر. **لا يوجد أي مسار افتراضي غير آمن — لا `pointValuePerLot=1.0` مطلقاً.** `PositionConstructionPlanner.maxLayers` **مُشتَق من الميزانية المتبقية فعلياً مقسومة على مخاطرة كل طبقة**، وليس رقماً ثابتاً.

## 8) F13 — المركزية + الخطأ الحقيقي المُكتشَف بالـbenchmark

**`RiskBudgetController` هو السلطة الوحيدة**: `LayerDecisionEngine.decide()` **لا يمكنه إصدار `ADD` إلا عبر استدعاء `reserve()` داخلياً** — لا يوجد مسار للمستدعي يتجاوز هذا الاستدعاء. **مُختبَر مباشرة (F12.4, F12.5):** طلب تخصيص كان سيتجاوز 90% → `HOLD` قسراً، بغض النظر عن كون كل الشروط الأخرى صحيحة.

### الخطأ الحقيقي المُكتشَف (نفس فئة خطأ OFI في Phase D)
`totalAllocated()` كان يعيد حساب مجموع **كل الحجوزات عبر كل الـbaskets من الصفر** في كل استدعاء لـ`reserve()` — تكلفة O(عدد الحجوزات الكلي) لكل استدعاء، أي O(n²) إجمالاً مع تراكم الحجوزات. **ظهر بوضوح شديد في benchmark هذه المرحلة**: اختبار مُصغَّر لـ5000 حجز عبر ~1000 basket استغرق **3.2 ثانية**، والـbenchmark المُخطَّط له بمقياس 100,000 دورة **تجاوز حد وقت التنفيذ بالكامل (timeout)**. **الإصلاح:** مجموع تراكمي محدَّث تزايدياً (`totalAllocatedRunning`) — إضافة عند الحجز، طرح عند الإخلاء الكلي/الجزئي — نفس النتيجة النهائية بالضبط، تكلفة O(1) مُتوسَّطة. **بعد الإصلاح: نفس الاختبار (5000 حجز) = 0.016 ثانية (تحسّن ~205×).** طُبِّق في Kotlin وPython معاً، وأُعيد تشغيل كل اختبارات F11/F12 بعده (36/36 لا تزال ناجحة بنفس النتائج).

## 9) Recalculation (F7) + Basket State (F8) + Campaign/Opportunity/Layer (F9)

`RiskRecalculator.recalculatePosition()` يحسب متوسط السعر والحجم الكلي **من قائمة التنفيذات الفعلية الكاملة في كل مرة** (وليس تعديلاً تراكمياً فوق قيمة سابقة متوقَّعة) — **مُختبَر بمثال basket من 3 طبقات** بأسعار تنفيذ فعلية مختلفة عن أي قيمة "متوقَّعة" افتراضية. `RiskBasketState` يحمل `campaignId`/`opportunityId`/`layerIds` (يُعاد استخدام `CampaignTracker` من Phase E مباشرة، بلا تكرار منطق).

---

## 10) نتائج الاختبارات

```
F11 (Dynamic Risk, 12 مطلوبة + إضافات): 18 passed, 0 failed
F12 (Basket lifecycle, 12 مطلوبة + إضافات): 18 passed, 0 failed
──────────────────────────────────────────
Phase F subtotal: 36 passed, 0 failed
```

كل الحالات الـ12 المطلوبة في F11 وكل الحالات الـ12 المطلوبة في F12 حاضرة بالاسم ونجحت — بما فيها: إشارة ضعيفة/قوية/استثنائية، السقف لا يُتجاوَز أبداً، margin غير كافٍ، ContractSpecs غير صالحة، تخفيض الميزانية المتبقية عبر طبقات متتالية، استعادة السعة بعد الإغلاق الجزئي/الكلي، إعادة الحساب من التنفيذ الفعلي، الخروج القسري/التخفيض القسري، إعادة تعيين الـcampaign بعد إغلاق basket سابق.

---

## 11) Regression — A + B + C + D + E كاملة

```
Phase A: 31 | Phase B: 43 | Phase C: 60 | Phase D: 48 | Phase E: 54
──────────────────────────────────────────
Regression: 236/236 passed, 0 failed

TOTAL PROJECT (A+B+C+D+E+F): 272 passed, 0 failed
```
تأكيد إضافي: صفر مستدعين خارجيين لأي ملف Phase F، ولم يُفتَح أي ملف من `RiskEngine.kt`/`GridEngine.kt`/`ExitEngine.kt` القديمة أو أي ملف Engine2/Engine4/Python-bridge/MT5-EA للتعديل.

---

## 12) Performance Proxy (JVM/Kotlin performance verification = PENDING)

```
دورة قرار مخاطرة كاملة (allocation mapping + lot sizing + layer decision + reservation),
بعد إصلاح خطأ O(n²): 11.379 us/cycle عبر 100,000 دورة (Python proxy, NOT JVM)
```
**لا I/O، لا قاعدة بيانات، لا شبكة، لا blocking** في أي من الكلاسات التسعة — مطابق تماماً لمتطلب F15. الرقم أعلاه Python فقط، لا يُستشهَد به كـlatency حقيقي.

---

## 13) القيود (Limitations)

1. **كل العتبات/الأوزان في `RiskAllocationConfig` provisional صراحة** — تحتاج معايرة Replay.
2. **`ContractSpecs` لا تزال تحتاج وصلاً فعلياً بمصدر بيانات حي** (نفس نتيجة Phase A: `ProtoOASymbolByIdReq`/`ProtoOALightSymbol`/تحويل العملة — لم تُبنَ بعد؛ Phase F يستهلك `ContractSpecs` كمُدخَل جاهز، لا يجلبه).
3. **صيغة `maxLossUnderModel`** نموذج تبسيطي صريح (`riskPerLayer × maxLayers`) — لا يمثّل أسوأ حالة حقيقية (فجوات السعر/الانزلاق قد يتجاوزانه)، موثَّق بصراحة في الكود.
4. **`RiskRecalculator.recalculateBasketRiskPercent`** يستخدم نفس شكل الصيغة الموجودة أصلاً في `RiskEngine.checkGate` القديم (اتساق متعمَّد)، وليس نموذجاً جديداً مُعايَراً.
5. **لا composition root بعد** — نفس نتيجة الأودت الأصلي، لم تتغيّر. كل كود Phase F صحيح ومُختبَر منطقياً لكن غير مُشغَّل حياً.

---

## 14) هل اجتازت Phase F كل acceptance criteria الـ14؟

| # | المعيار | الحالة |
|---|---|---|
| 1 | RiskBudget واضح | ✅ |
| 2 | سقف 90% مُطبَّق بصرامة | ✅ مُختبَر مباشرة، بنيوياً غير قابل للتجاوز |
| 3 | ContractSpecs مُتحقَّق منها | ✅ |
| 4 | Dynamic lot sizing صحيح | ✅ — يحسم مشكلة `pointValuePerLot` المُعلَّقة منذ الأودت |
| 5 | Layer sizing ديناميكي | ✅ مُشتَق من الميزانية، ليس ثابتاً |
| 6 | remaining risk يتحدّث بعد كل تنفيذ | ✅ مُختبَر (F11.7-9) |
| 7 | basket state صحيح | ✅ |
| 8 | campaign/opportunity/layer IDs واضحة | ✅ يُعاد استخدام Phase E |
| 9 | hard vetoes تعمل | ✅ |
| 10 | high-activity بلا daily cap | ✅ |
| 11 | لا طريقة لتجاوز RiskBudget من أي engine | ✅ مُختبَر مباشرة |
| 12 | كل اختبارات F تمر | ✅ 36/36 |
| 13 | regression A-E يمر بالكامل | ✅ 236/236 |
| 14 | thresholds/mapping provisional | ✅ |

**Phase F اجتازت كل معايير القبول الـ14 بالكامل.**

---

**توقفت هنا كما طلبت. لن أبدأ Phase G (Exit/Basket protection advanced) قبل مراجعتك واعتمادك لهذا التقرير.**
