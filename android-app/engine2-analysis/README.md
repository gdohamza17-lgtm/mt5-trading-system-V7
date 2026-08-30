# Engine 2 — Analysis

محرك التحليل فقط. لا يرسل أوامر، لا يعرف Transport/Auth، ولا يعرف Account/Risk/Grid
(دول جزء من Engine 3 لاحقًا). مدخله الوحيد: `MarketEvent` من Bridge 2. مخرجه
الوحيد: `MarketState` عبر Bridge 3.

## البنية

| الملف | الطبقة | الحالة |
|---|---|---|
| `model/MarketEvent.kt` | عقد Bridge 2 | ✅ جاهز |
| `normalize/FreshnessGuard.kt` | Normalization | ✅ جاهز |
| `normalize/SequenceTracker.kt` | Normalization | ✅ جاهز |
| `normalize/QuoteNormalizer.kt` | Normalization | 🔴 placeholder — بينتظر `ProtoMessageCodec` الحقيقي من Engine 1 |
| `normalize/SymbolState.kt` | Normalization | ✅ جاهز — كاش خفيف لآخر حجم معروف لكل رمز (يُغذّي `QuoteTick.microprice`) |
| `../engine1-receiving/symbols/SymbolRegistry.kt` | Engine 1 (مستورد هنا) | ✅ جاهز — ترجمة `symbolId` ↔ `symbolName` |
| `dom/DomEngine.kt` | Analysis | ⚠️ جاهز هيكليًا، **الحدود الرقمية (thresholds) عشوائية مؤقتًا** |
| `flow/FlowEngine.kt` | Analysis | ⚠️ جاهز، **لكن اقرأ التحذير أدناه بخصوص دقة "الـ Flow"** |
| `liquidity/LiquidityEngine.kt` | Analysis | ⚠️ جاهز هيكليًا، thresholds عشوائية مؤقتًا |
| `microstructure/MicrostructureEngine.kt` | Analysis | ✅ جاهز، يطبّق الأوزان المتفق عليها (30/25/20/15/10) |
| `aggregator/InformationAggregator.kt` | Analysis | ✅ جاهز، يخرج `MarketState` + منطق `invalidation` |

## ⚠️ تحذير صريح مهم بخصوص Flow Engine

cTrader Open API بتديك تحديثات **أسعار (bid/ask)**، مش تدفق **صفقات منفذة
فعليًا مع معرفة مين كان المُبادر (aggressor)**. لذلك `FlowEngine` الحالي
**يستنتج** الضغط من اتجاه حركة السعر (tick rule)، وهذه طريقة معروفة في أبحاث
الـ microstructure لكنها **تقريبية وليست دقيقة 100%** (نفس عائلة خوارزمية
Lee-Ready الأكاديمية). لو cTrader يوفر لاحقًا بيانات tick volume أو last-traded
الحقيقية، لازم نستبدل هذا المنطق بشيء أدق.

## كل الـ Thresholds المذكورة placeholder وليست نهائية

كل رقم زي `REPLENISH_THRESHOLD`, `THIN_LIQUIDITY_THRESHOLD`,
`ABSORPTION_VOLUME_THRESHOLD`, `DIRECTION_THRESHOLD`... هذه قيم افتراضية
معقولة هندسيًا لكنها **لم تُختبر على بيانات حقيقية**. لازم تُراجع وتُعدّل في
Phase 5 (Replay/Testing) لكل رمز (الذهب مختلف عن EURUSD) — تمامًا كما ينص
مستندك الأصلي.

## ما هو ناقص فعليًا

`QuoteNormalizer` لسه placeholder لأنه يعتمد على `RawWireEvent` الحقيقي، وهذا
بدوره يعتمد على `ProtoMessageCodec` في Engine 1 اللي لسه مش موصول بملفات
`.proto` الرسمية. بمجرد ما تربطها، `QuoteNormalizer.normalize()` هو المكان
الوحيد اللي يحتاج تعديل ليطابق (ProtoOASpotEvent → QuoteTick,
ProtoOADepthEvent → DepthUpdate).

## الخطوة القادمة

Engine 3 (Decision + Risk + Smart Grid) — يستقبل `MarketState` من هنا +
Account/Position/Grid/Risk state، ويتخذ القرار الفعلي. Engine 2 لا يعرف عن
Engine 3 أي شيء، والعكس صحيح إلا عبر Bridge 4.

## ⚠️ اكتشاف حقيقي من مراجعة .proto الرسمية: SpotEvent مفيهوش Volume

`ProtoOASpotEvent` (تحديث السعر اللحظي) بيحمل **السعر فقط** — لا يوجد حقل
حجم (volume) فيه إطلاقًا حسب الملف الرسمي. الحجم الحقيقي بييجي بس من
`ProtoOADepthEvent`. لو `QuoteNormalizer` بنى `QuoteTick` من `SpotEvent`
لوحده، الـ `microprice` (وزنه 10% في `MicrostructureEngine`) هيفضل دايمًا
= mid price بسيط، وده بيلغي فائدة الميزة دي فعليًا.

**الحل المطبّق:** `SymbolState` — كاش خفيف (مش Engine جديد) بيسجّل آخر حجم
معروف من أحدث `DepthUpdate` لكل رمز. `QuoteNormalizer` بيستخدمه عند بناء
`QuoteTick` من `SpotEvent`. لو مفيش depth وصل لسه، الكاش بيرجّع `(0.0, 0.0)`
والـ fallback الأصلي (mid price) بيشتغل زي ما هو — بدون crash ولا بيانات
غلط، بس أدق لما الـ depth يبدأ يوصل.
