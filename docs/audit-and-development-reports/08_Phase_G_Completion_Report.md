# PHASE G COMPLETION REPORT
## Advanced Basket + Exit + Protection Intelligence

**JVM/Kotlin performance verification = PENDING** (لا يزال — لم يتغيّر منذ Phase A).

---

## ملخص فوري

- **5 ملفات Kotlin جديدة بالكامل** في `engine3-decision/.../exitintel/` — `ExitEngine.kt` القديم **لم يُلمَس إطلاقاً**، ولا أي ملف من Phase A-F.
- **تعديل صغير إضافي (backward-compatible) على `EvidenceSnapshot`** (Phase E): إضافة `= null` كقيمة افتراضية لكل الحقول الاختيارية — اكتُشف أثناء كتابة اختبار Kotlin أن غيابها كان سيمنع التجميع، راجع القسم 6.
- **20 اختبار جديد نُفِّذ فعلياً وبنجاح 100%** (18 سيناريو مطلوب + 2 اختبار noise recovery إضافي) + **272 اختبار Phase A-F أُعيد تشغيلها بالكامل ونجحت 100%** = **292 اختبار إجمالي ناجح.**
- **اكتشاف سلوكي حقيقي مهم موثَّق (وليس bug)**: انقلاب `LiquidityZone` يحمل دائماً `magnitude=1.0`، ما يجعله يتجاوز عتبة "التعارض القوي" فوراً ويصعّد مباشرة لـSEVERE — بخلاف إشارات مستمرة كـOFI/Flow التي تتدرّج مع حجمها. راجع القسم 7.
- **hard conditions تتجاوز كل شيء فوراً، soft path يتطلّب استمرارية (hysteresis) لمقاومة الـnoise** — مُختبَر مباشرة بما فيه اختبار "استرداد الصحة يُصفِّر العدّاد".
- **لا regression** في A/B/C/D/E/F (272/272).

---

## 1) الملفات المعدَّلة أو المُضافة

| الملف | نوع التغيير |
|---|---|
| `exitintel/ThesisHealthEngine.kt` | **جديد** (G1/G2) |
| `exitintel/ExitConfluenceEngine.kt` | **جديد** (G3) |
| `exitintel/PartialCloseAndProfitProtection.kt` | **جديد** (G4/G8) |
| `exitintel/ExitDecisionEngine.kt` | **جديد** (G5/G6/G7/G9) |
| `exitintel/ExitIntelligenceTest.kt` | **جديد** — 3 حالات Kotlin مطابقة للمُنفَّذ فعلياً |
| `entry/EntryQualityScoreEngine.kt` | **مُعدَّل بسيطاً**: `EvidenceSnapshot` أصبحت كل حقولها الاختيارية بقيمة افتراضية `null` (إضافي بحت، غير كاسر) |
| `exit/ExitEngine.kt` (القديم)، أي ملف من `risk/`, `grid/`, Engine2, Engine4, bridge-service, mt5-ea | **لم تُلمَس إطلاقاً** |

---

## 2) Classes الجديدة

`ThesisHealthEngine`, `ExitConfluenceEngine`, `PartialCloseCalculator`, `ProfitProtectionEngine`, `ExitDecisionEngine`.

## 3) Data Models

`DegradationSignal`/`DegradationSeverity`/`ThesisHealthResult`، `ExitEvidenceItem`/`ExitConfluenceState`/`ExitConfluenceInputs`، `PartialCloseConfig`/`PartialCloseDecision`، `ProfitProtectionAction`/`ProfitProtectionResult`، `HardExitConditions`/`BasketExitContext`/`ExitDecision`/`ExitDecisionResult`.

---

## 4) Thesis Monitoring + Degradation Logic (G1/G2)

`ThesisHealthEngine` **لا يفترض** أن جودة الدخول تبقى ثابتة — يُعاد تقييم `EntryConfluenceState` بالكامل من أدلة **حيّة** (بإعادة استخدام `EntryQualityScoreEngine` من Phase E حرفياً، دون تكرار منطق) في كل تحديث، ثم يُقارَن بجودة الأصل المُجمَّدة. الانحدار مُصنَّف لأسباب مسمّاة منفصلة (ضعف تدريجي، انعكاس مفاجئ، فقدان تأكيد، تعارض قوي ناشئ، تدهور Flow/OFI/Microprice/Absorption/دعم الـzone) — **وليس مجرد رقم واحد ينخفض**.

## 5) Exit Confluence (G3) — لا exit من علم واحد

`ExitConfluenceEngine` يحوّل إشارات `ThesisHealthResult` + spread + فشل السيولة + بيانات قديمة إلى قائمة بنود مُصنَّفة (`OK`/`LOW`/`MEDIUM`/`HIGH`) مع `dominantReasons` صريحة — **مطابق تماماً لمثالك المطلوب** (OFI reversal HIGH، Flow decay HIGH، إلخ).

## 6) خطأ Kotlin حقيقي اكتُشف أثناء كتابة الاختبار
`EvidenceSnapshot` (من Phase E) لم تكن تحمل قيماً افتراضية لحقولها الاختيارية — أي استدعاء Kotlin لا يُمرِّر كل الحقول الـ16 كان سيفشل بالتجميع. اكتُشف هذا فوراً أثناء كتابة `ExitIntelligenceTest.kt` (الذي يحتاج بناء `EvidenceSnapshot` بحقول جزئية فقط، تماماً كما يفعل منفذ Python الذي كان يحمل `= None` منذ البداية). **الإصلاح:** إضافة `= null` لكل الحقول الاختيارية — تعديل إضافي بحت، متوافق تماماً مع كل استدعاء قديم (لا يوجد أي مستدعٍ خارجي أصلاً)، ويطابق الآن سلوك منفذ Python.

## 7) القرار الأهم بنيوياً: Hard Path مقابل Soft Path مع Hysteresis (G5-G7, G9)

- **Hard conditions** (`HardExitConditions`، 6 شروط): أي شرط واحد صحيح → `FULL_CLOSE` فوري، **يتجاوز حتى آلية الاستمرارية أدناه** — مُختبَر مباشرة (G11.5, G11.7, G11.11, G11.12).
- **Soft path**: مبني على `overallSeverity` من `ThesisHealthResult`، لكن **لا يُفعَّل من قراءة واحدة** — يتطلّب استمرارية (`moderateStreakForReduce=3`، `severeStreakForFullClose=2`، كلاهما placeholders صريحة). **العدّاد يُصفَّر فوراً عند أي تحديث لا يحمل نفس شدة التدهور** — مُختبَر مباشرة في `test_phase_g_noise_recovery.py`: تسلسل (moderate, moderate, **صحي**, moderate, moderate) **لا يصل أبداً لـREDUCE** رغم وجود 4 إشارات moderate إجمالاً، لأن التعافي في المنتصف يُصفِّر العدّاد — بينما نفس العدد من التحديثات **المتتالية بلا انقطاع** يصل لـREDUCE فعلاً (اختبار تباين مباشر).

## 8) اكتشاف سلوكي مهم (وليس bug): حساسية `LiquidityZone`
أثناء بناء سيناريو "تدهور متوسط" (G11.3)، انقلاب `liquidityZoneConfirmed` من `true` إلى `false` وحده كان يُصعِّد الحالة مباشرة لـ`SEVERE` بدل `MODERATE` المطلوبة للسيناريو — لأن تصنيف هذا الحقل (الموروث من Phase E) يُعطيه دائماً `magnitude=1.0` بغض النظر عن أي شيء آخر، وهذا يتجاوز `strongConflictThreshold=0.6` فوراً. **هذا ليس خطأ برمجياً** (منطقياً معقول: فقدان تأكيد الـzone بالكامل هو حدث ثنائي حاد، بخلاف OFI/Flow المستمرين) — لكنه **لم يكن قراراً تصميمياً واعياً موثَّقاً من قبل**؛ اكتُشف بالاختبار الفعلي وتم توثيقه الآن صراحة في كود Phase G وهذا التقرير، ويستحق مراجعة واعية عند معايرة Replay (هل هذا السلوك مرغوب فعلاً، أم يجب تخفيف حدّة `magnitude` لحقل `LiquidityZone` ليتدرّج بدل القفز؟).

## 9) Partial Close + Profit Protection (G4/G8)

`PartialCloseCalculator`: نسبة الإغلاق = دالة صريحة لـ`exitQuality` و`(1-thesisHealth)`، محدودة بـ`[0.2, 0.75]`، **provisional صراحة**. `ProfitProtectionEngine`: **لا تسمية "smartProfitLock" مُستعارة** — مبني حصراً من basket PnL + `ThesisHealthResult` + `ExitConfluenceState` (كلها من V3 نفسها) — يوصي بقفل جزئي أو كلي فقط عند وجود ربح فعلي **و** تدهور أدلة حقيقي، **مُختبَر مباشرة (G11.6)**.

---

## 10) نتائج الاختبارات

```
G11 (18 سيناريو مطلوب): 18 passed, 0 failed
G9 إضافي (noise recovery): 2 passed, 0 failed
──────────────────────────────────────────
Phase G subtotal: 20 passed, 0 failed
```

كل الحالات الـ14 المطلوبة في G11 حاضرة بالاسم ونجحت — healthy→HOLD، mild→HOLD، moderate مستمر→REDUCE، severe مستمر→FULL_CLOSE، hard invalidation→FULL_CLOSE فوري، ربح+تدهور→حماية، خسارة+إبطال→خروج كامل، noise (1-3 ticks)→لا خروج، فشل سيولة→ظاهر بوضوح، OFI+Flow معاً→أقوى من كل منهما منفرداً، حالة مركز/تنفيذ غير مؤكَّدة→سلوك آمن (FULL_CLOSE وليس تخمين)، REDUCE يُحدِّث RiskBudget فعلياً، FULL_CLOSE يُصفِّر حالة الـcampaign/basket.

---

## 11) Regression — A + B + C + D + E + F كاملة

```
Phase A: 31 | B: 43 | C: 60 | D: 48 | E: 54 | F: 36
──────────────────────────────────────────
Regression: 272/272 passed, 0 failed

TOTAL PROJECT (A→G): 292 passed, 0 failed
```
تأكيد إضافي: صفر مستدعين خارجيين لأي ملف Phase G، ولم يُفتَح `ExitEngine.kt`/`RiskEngine.kt`/`GridEngine.kt` القديمة أو أي ملف Engine2/Engine4/bridge-service/mt5-ea.

---

## 12) Performance Proxy (JVM/Kotlin performance verification = PENDING)

```
thesis health:              23.860 us/update (Python proxy, NOT JVM)
exit confluence:             3.128 us/update
basket recalculation:        1.047 us/update
دورة قرار خروج كاملة:         7.891 us/update
```
لا O(n²) أو أي انفجار خوارزمي مكتشَف في هذه المرحلة (بخلاف Phase D/F). `thesis health` هي الأبطأ نسبياً لأنها تُعيد تشغيل `EntryQualityScoreEngine.evaluate()` بالكامل كل تحديث (13 بنداً) — تكلفة متوقَّعة ومقبولة، وليست خطأ أداء. لا I/O ولا blocking في أي مكان (مطابق لـG10/G13).

---

## 13) القيود (Limitations)

1. **كل العتبات provisional صراحة**: `moderateStreakForReduce`, `severeStreakForFullClose`, `PartialCloseConfig` weights, `ProfitProtectionConfig` thresholds.
2. **حساسية `LiquidityZone` القافزة (القسم 8)** تحتاج قراراً واعياً عند معايرة Replay — هل هي سلوك مرغوب أم يجب تدريجها؟
3. **`ExitConfluenceEngine.computeExitQuality`** متوسط بسيط صريح (OK=0, LOW=0.3, MEDIUM=0.6, HIGH=1.0) — provisional، ليس نموذجاً مُعايَراً.
4. **لا composition root بعد** — نفس نتيجة الأودت الأصلي.

---

## 14) هل اجتازت Phase G كل acceptance criteria؟

| المعيار | الحالة |
|---|---|
| exit logic قابل للتفسير | ✅ breakdown كامل، لا علم واحد |
| noise-resistant | ✅ مُختبَر مباشرة (hysteresis + streak reset) |
| basket-level | ✅ `BasketExitContext` |
| reduction صحيح | ✅ مُختبَر (RiskBudget يتحدّث) |
| full exit صحيح | ✅ hard + soft مُختبَران |
| RiskBudget يتحدّث بعد كل تغيير | ✅ |
| لا regression في A-F | ✅ 272/272 |
| memory bounded | ✅ نفس انضباط كل الفيزات (retireClosedBaskets) |
| hot path بلا blocking/I/O | ✅ |
| كل threshold/mapping جديد provisional | ✅ |

**Phase G اجتازت كل معايير القبول بالكامل.**

---

**توقفت هنا كما طلبت. لن أبدأ Phase H قبل مراجعتك واعتمادك لهذا التقرير.**
