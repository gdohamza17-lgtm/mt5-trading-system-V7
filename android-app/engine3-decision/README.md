# Engine 3 — Decision + Risk + Smart Grid + Exit

يستقبل `MarketState` (من Engine 2) + `AccountState`/`GridState` (من Execution/Position
Manager لاحقًا)، ويُخرج `ExecutionCommand` واحد فقط لكل تقييم. لا يحلل السوق (Engine 2
مسؤوليته)، ولا ينفذ أوامر (Engine 4 مسؤوليته).

## البنية

| الملف | المسؤولية | الحالة |
|---|---|---|
| `model/AccountModels.kt` | عقود المدخلات (Account/Position/Grid/RiskConfig) | ✅ جاهز |
| `model/ExecutionCommand.kt` | عقد Bridge 5 (بما فيها `NoAction` صريح) | ✅ جاهز |
| `risk/RiskEngine.kt` | Gate صارم + `LotSizer` قابل للاستبدال | ⚠️ جاهز هيكليًا، **صيغة اللوت لسه placeholder** |
| `grid/GridEngine.kt` | دخول أولي + إضافة طبقة (تريغر + إعادة تأكيد كاملة) | ✅ جاهز، يطبّق بالضبط القرار اللي اتفقنا عليه (رفض Martingale العشوائي) |
| `exit/ExitEngine.kt` | خروج مبني على `invalidation` من Engine 2 | ✅ جاهز |
| `decision/DecisionEngine.kt` | ينسّق الكل، Exit له أولوية دائمًا قبل Entry | ✅ جاهز |

## ⚠️ قرار لسه مفتوح: صيغة حجم اللوت

`PercentOfEquityLotSizer` هو **افتراض مؤقت** (نسبة % ثابتة من الـ Equity) — اخترته
لأنه الأكثر أمانًا من بين الخيارات الأربعة اللي ناقشناهم (مقابل صيغ مرتبطة بالثقة أو
بالمسافة، وهي أقرب لمنحنى مخاطرة شبيه بـ Martingale). **هذا مش قرار نهائي منك** —
لما تحدد الصيغة النهائية، تقدر تستبدل الكلاس اللي يطبّق `LotSizer` بدون ما تلمس أي
كود تاني في Engine 3 (Risk/Grid/Exit كلهم بيتعاملوا مع الواجهة `LotSizer` فقط، مش مع
التنفيذ الفعلي).

كمان `pointValuePerLot` داخل `PercentOfEquityLotSizer` قيمة placeholder (`1.0`) —
لازم تتحدد صح لكل رمز (الذهب مختلف تمامًا عن EURUSD) قبل أي استخدام فعلي.

## القاعدة الأهم المطبّقة في GridEngine

المسافة السعرية (`minLayerDistancePriceUnits`) هي **تريغر لإعادة التقييم فقط**،
مش أمر تلقائي. عند الوصول لها، الكود يعيد فحص **كل الشروط من الصفر** بالضبط
زي فحص الدخول الأول:
- الاتجاه لسه متفق مع السلة؟
- `invalidation` من Engine 2 = false؟
- الثقة فوق حد إضافة الطبقة؟
- مفيش liquidity vacuum؟
- Risk Gate يسمح (طبقات/تعرض/هامش/مخاطرة السلة)؟

أي شرط يفشل → `NoAction` مع سبب صريح مسجّل، مش تخمين ذكي (مطابق تمامًا للبند 38
من مستندك الأصلي: Safety Layer).

## ما هو ناقص فعليًا

هذا Engine كامل منطقيًا ومستقل عن أي placeholder خارجي — على عكس Engine 1/2، مفيش
هنا أي اعتماد على ملفات `.proto`. لكنه يعتمد على:
1. قرارك النهائي بخصوص صيغة اللوت
2. اختبار الـ thresholds (`minLayerDistancePriceUnits`, `minConfidenceToEnter`,
   `minConfidenceToAddLayer`...) على بيانات حقيقية لكل رمز — Phase 5

## الخطوة القادمة

Engine 4 (Execution) — يستقبل `ExecutionCommand` وينفذه فقط، بدون أي تحليل إضافي.
هذا هو الجزء اللي أجّلناه بسبب سؤال MT4/MT5 مقابل cTrader للتنفيذ الفعلي.
