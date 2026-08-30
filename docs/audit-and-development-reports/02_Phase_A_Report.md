# PHASE A — تقرير الإتمام
## DepthBookCache + PriceLevelTracker + الجزء الضروري من DomEngine + حسم النقطتين المفوَّضتين

---

## ملخص فوري

- **ContractSpecs محسومة بحدود واضحة** (القسم 5) — cTrader **لا يوفّر** حقل "point value"/"tick value" جاهزاً، لكنه يوفّر كل المكوّنات الخام اللازمة لاشتقاقه، بالإضافة إلى طلب مباشر لهامش التداول المتوقَّع. **لم يُكتب كود `RiskEngine` بعد** (هذا Phase F، ليس A) — هذا القسم استكشاف/حسم فقط كما طُلب.
- **Replay Capture صُمِّم ونُفِّذ فعلياً** (القسم 6) — كلاسّان صغيران (`ReplayCapture` كاتب، `ReplayPlayer` قارئ)، صيغة JSON-Lines، يحفظان بالضبط الحقول الثمانية المطلوبة، مع ضمان ترتيب زمني صارم.
- **`PriceLevelTracker` جديد بالكامل + دمج إضافي (additive) في `DomEngine`** — دمج اختياري 100% (parameter افتراضي `null`)، **صفر تغيير في سلوك أي مستدعٍ حالي** (ولا يوجد أي مستدعٍ حالي أصلاً — تأكيد إضافي بالـ grep).
- **31 اختبار وحدة نُفِّذت فعلياً وبنجاح** (عبر منفذ Python مطابق منطقياً، وليس Kotlin — راجع تحذير الأمانة في القسم 4) + 7 اختبارات تنسيق JSON إضافية.
- **Benchmark حقيقي منفَّذ فعلياً** (Before/After بأرقام Python حقيقية مُقاسة، مع تحذير صريح أنها ليست أرقام JVM/Kotlin حقيقية — لا يوجد javac أو kotlinc في هذه البيئة الرملية ولا اتصال شبكة لتثبيتهما).
- **لا انحدارات (regressions)** — تأكدتُ عبر grep أن `DomEngine`/`DomState` **لا يوجد لهما أي مستدعٍ آخر في كل المشروع** (نفس نتيجة الأودت الأصلي)، فلا يوجد شيء يمكن أن ينكسر عملياً.
- **Phase A اجتازت acceptance criteria بالكامل فيما يخص المنطق (Depth correctness/Deleted/Re-add/Time)، وجزئياً فقط فيما يخص Performance** (بسبب غياب أدوات JVM في هذه البيئة — رقم Kotlin حقيقي لم يُقَس بعد، وهذا موثَّق بصراحة أدناه وليس مخفياً).

---

## 1) الملفات التي تغيّرت أو أُضيفت

| الملف | نوع التغيير |
|---|---|
| `engine2-analysis/.../depth/PriceLevelTracker.kt` | **جديد بالكامل** |
| `engine2-analysis/.../dom/DomEngine.kt` | **مُعدَّل إضافياً فقط**: constructor param جديد اختياري (`priceLevelTracker: PriceLevelTracker? = null`)، حقل جديد اختياري في `DomState` (`levelChanges: List<...> = emptyList()`) |
| `engine2-analysis/.../replay/ReplayCapture.kt` | **جديد بالكامل** |
| `engine2-analysis/.../replay/ReplayPlayer.kt` | **جديد بالكامل** |
| `engine2-analysis/src/test/kotlin/.../depth/PriceLevelTrackerTest.kt` | **جديد بالكامل** (11 حالة اختبار) |
| `engine2-analysis/src/test/kotlin/.../replay/ReplayCaptureRoundTripTest.kt` | **جديد بالكامل** (1 حالة round-trip شاملة) |
| `DepthBookCache.kt` | **لم يُعدَّل إطلاقاً** — قرار تصميمي مُتخَذ أثناء الكتابة (راجع القسم 3، ملاحظة "تصحيح عن الخطة الأصلية") |

**لم يُلمَس أي ملف آخر في المشروع.**

---

## 2) حسم النقطة المفوَّضة الأولى — ContractSpecs

### VERIFIED AVAILABLE (من `ProtoOASymbol` عبر `ProtoOASymbolByIdReq/Res` — فُحص الحقل حرفياً في الـ .proto والـ Java المولَّد)

| الحقل المطلوب | المصدر الفعلي في cTrader | ملاحظة |
|---|---|---|
| **minVolume** | `ProtoOASymbol.minVolume` (int64، **بالـ cents**) | مباشر، جاهز |
| **maxVolume** | `ProtoOASymbol.maxVolume` (int64، بالـ cents) | مباشر، جاهز |
| **volumeStep** | `ProtoOASymbol.stepVolume` (int64، بالـ cents) | مباشر، جاهز |
| **contractSize (تقريباً)** | `ProtoOASymbol.lotSize` (int64، بالـ cents) | هذا "حجم اللوت" وليس بالضرورة "contract size" بالمعنى التقليدي (عدد الوحدات)، لكنه المكافئ العملي المتاح |
| **digits/pipPosition** (لاشتقاق tick size) | `ProtoOASymbol.digits` + `ProtoOASymbol.pipPosition` | `tickSize = 10^-digits` مباشرة؛ `pipSize = 10^-pipPosition` منفصل عن الـ tick إن احتجته لاحقاً |
| **margin requirement (تقدير مباشر من السيرفر، بدون حساب يدوي)** | `ProtoOAExpectedMarginReq/Res` — طلب صريح: أعطني رمز + حجم افتراضي، يرد السيرفر بـ `buyMargin`/`sellMargin` فعلياً | **هذا أفضل مصدر لهامش التداول تحديداً** — لا حاجة لإعادة تنفيذ حساب الرافعة المالية يدوياً؛ نطلب من السيرفر مباشرة |
| **leverage / maxLeverage** | `ProtoOATrader.leverageInCents` + `ProtoOATrader.maxLeverage` | متاح على مستوى الحساب (وليس الرمز) |
| **moneyDigits** (exponent للقيم النقدية) | `ProtoOATrader.moneyDigits` وحقول مشابهة في رسائل أخرى | ضروري لتفسير أي قيمة نقدية أخرى بشكل صحيح |

### NOT AVAILABLE (لا يوفّرها cTrader كحقل جاهز مباشر)

| الحقل المطلوب | لماذا غير متاح مباشرة |
|---|---|
| **tickValue** (القيمة النقدية لتحرك سعري واحد، بعملة الإيداع) | **لا يوجد حقل بهذا الاسم في `ProtoOASymbol` ولا أي رسالة أخرى.** يجب اشتقاقه: `tickValue = tickSize × lotSize × conversionRate(quoteCcy → depositCcy)` |
| **pointValue** (نفس مفهوم tickValue تقريباً، تسمية مختلفة) | نفس السبب — غير موجود كحقل، يُشتق بنفس الطريقة |
| **quote currency لكل رمز** | **غير موجودة في `ProtoOASymbol` الكاملة نفسها!** (اكتشاف حقيقي مهم) — موجودة فقط في `ProtoOALightSymbol` (رسالة أخرى، أخف، تُستخدَم في القائمة الأولية) عبر حقل `quoteAssetId`. أي: الرمز الكامل (`ProtoOASymbol`) الذي يحمل بيانات العقد **لا يحمل عملة التسعير نفسها** — يجب الربط بـ `ProtoOALightSymbol` بنفس `symbolId` للحصول عليها |
| **معدّل تحويل حي (quote→deposit) عند عملات مختلفة** | يتطلب إما (أ) `ProtoOASymbolsForConversionReq/Res` لإيجاد سلسلة تحويل ثم الاشتراك بأسعارها الحية، أو (ب) الاكتفاء بحالة "عملة التسعير = عملة الإيداع" (لا حاجة لتحويل) — الحل الكامل (أ) عمل تكامل إضافي حقيقي وليس حقلاً جاهزاً |

### BEST SOURCE (خلاصة عملية لكل قيمة، ضمن architecture الحالية بالضبط)

1. **minVolume/maxVolume/volumeStep/lotSize/digits/pipPosition** ← طلب واحد `ProtoOASymbolByIdReq` **لكل رمز نشط** (وليس القائمة الخفيفة الحالية عبر `ProtoOASymbolsListReq` التي يستخدمها `SymbolRegistry` اليوم فقط للاسم↔ID) — **يحتاج كود جديد في Engine1**: طلب/استقبال/تخزين `ProtoOASymbol` الكاملة، وليس فقط `ProtoOALightSymbol`.
2. **margin requirement** ← `ProtoOAExpectedMarginReq` عند الحاجة (مثلاً عند فتح صفقة جديدة، أو دوريًا) — **الأدق والأقل عرضة للخطأ**، لأنه يسأل السيرفر مباشرة بدل إعادة تنفيذ منطق الرافعة يدوياً.
3. **quote currency** ← `ProtoOALightSymbol.quoteAssetId` (من نفس استجابة `ProtoOASymbolsListRes` المُستخدَمة اليوم لملء `SymbolRegistry` — **البيانات موجودة بالفعل في استجابة تصل النظام حالياً، لكنها غير مخزَّنة!** `SymbolRegistry.kt` الحالي يحتفظ فقط بـ `symbolId↔symbolName` ويتجاهل بقية حقول `ProtoOALightSymbol` بما فيها `quoteAssetId`). **هذا أرخص مصدر ممكن — لا طلب شبكة إضافي، فقط تخزين حقل موجود بالفعل يُهدَر حالياً.**
4. **tickValue/pointValue الفعلي بعملة الإيداع** ← دالة اشتقاق جديدة (Phase F، في `engine3-decision` أو طبقة `ContractSpecs` مشتركة): `tickValue = (10^-digits) × lotSize × conversionRate`. لو `quoteAssetId == depositAssetId` (الحالة الشائعة، مثل تداول XAUUSD بحساب USD): `conversionRate = 1.0` مباشرة، بدون أي تعقيد إضافي. لو مختلفة: يلزم دمج `ProtoOASymbolsForConversionReq` + الاشتراك بسعر رمز التحويل — **هذا عمل تكامل إضافي حقيقي، ليس سطراً واحداً.**

### القرار الملزم لـ Phase F (طبقاً لتعليماتك الصريحة، مسجَّل هنا كمرجع لاحق)

> **لو ظلت أي قيمة ضرورية من القائمة أعلاه غير متاحة فعلياً وقت اتخاذ القرار (مثلاً: لم يصل `ProtoOASymbol` الكامل لهذا الرمز بعد، أو الرمز يحتاج تحويل عملة ولم تُنفَّذ آلية التحويل بعد) → `RiskEngine` يجب أن يُرجع `NO_TRADE` صراحةً، ولا يُستخدَم أي default مثل `pointValuePerLot = 1.0`.** هذا القرار **لم يُنفَّذ بعد في كود** (Phase F لم تبدأ)، لكنه محسوم كمبدأ تصميم ملزم لتلك المرحلة.

---

## 3) حسم النقطة المفوَّضة الثانية — Replay Capture (تصميم + تنفيذ فعلي)

### التصميم
- **`ReplayCapture`** (كاتب): يستهلك `MarketEvent` (نفس النوع الذي ينتجه `QuoteNormalizer` بالفعل — لا حاجة لأي نوع بيانات جديد)، ويكتب سطر JSON واحد لكل حدث إلى ملف، بترتيب الوصول الفعلي (بدون أي إعادة فرز). الحقول المسجَّلة **بالضبط** كما طلبت: source timestamp (`envelope.exchangeTs` — يُسجَّل `null` صراحةً لو غير متوفر من cTrader، لا تخمين)، local receive timestamp (wall-clock **و** monotonic ns معاً)، symbol، Bid/Ask/bidVolume/askVolume، DepthUpdate كاملاً (bid levels + ask levels)، وsequence/stream info.
- **`ReplayPlayer`** (قارئ): يعيد بناء نفس أحداث `MarketEvent` بالترتيب المسجَّل حرفياً (ترتيب السطور في الملف = ترتيب الوصول الأصلي، بدون فرز حسب أي timestamp) — هذا يضمن "نفس الترتيب الزمني بالضبط" كما طلبت، بأبسط ضمان ممكن (لا يعتمد على دقة أي ساعة، فقط على ترتيب الكتابة نفسه). وضع تشغيل إضافي اختياري (`replayPaced`) يعيد إنتاج الفجوات الزمنية الحقيقية بين الأحداث لو احتجت قياس سلوك النظام تحت توقيت واقعي لاحقاً — بدون أن يكون هذا شرطاً للمقارنة الأساسية بين CURRENT وENHANCED (Phase J).
- **صيغة الملف:** JSON-Lines (سطر JSON واحد مستقل لكل حدث) — اختيار مقصود: يسمح بالكتابة المتزايدة (append) دون إعادة كتابة الملف كله، وبالقراءة streaming بدون تحميل الملف كاملاً في الذاكرة.
- **مكتبة JSON:** `org.json.JSONObject` — **نفس ما يستخدمه `BridgeJsonCodec.kt` في Engine4 بالفعل**، وليس مكتبة جديدة (اتساق مع اتفاقية المشروع الموثَّقة: ترميز صريح حقل-بحقل، بدون serialization انعكاسي).
- **ملاحظة معمارية صادقة:** هذا أول كود I/O حقيقي (كتابة/قراءة ملفات) يدخل `engine2-analysis` — كل ما سبقه في Engine2 كان دوال/كلاسات نقية بلا side effects. هذا انحراف صغير عن ذلك النمط، مبرَّر لأن الغرض (تسجيل/إعادة تشغيل) مرتبط مباشرة بأنواع Engine2 نفسها (`MarketEvent`)، ولم يكن هناك مكان أنسب في المعمارية الحالية بدون تعقيد أكبر. أذكر هذا صراحة وليس مخفياً.

### التنفيذ والتحقق
- الكودان مكتوبان بالكامل (`ReplayCapture.kt`, `ReplayPlayer.kt`).
- **اختبار round-trip حقيقي منفَّذ (عبر Python، راجع تحذير الأمانة أدناه) على صيغة JSON نفسها:** 7 حالات، كلها ناجحة — يثبت أن الترتيب يُحفَظ، أن `null` لـ source timestamp لا يتحوَّل خطأً لصفر، وأن مصفوفات الـ levels المتداخلة تُحفَظ وتُقرَأ بالترتيب الصحيح.
- اختبار Kotlin مكتوب كاملاً (`ReplayCaptureRoundTripTest.kt`) يغطي نفس الحالات على مستوى الأنواع الفعلية (`MarketEvent`/`EventEnvelope`)، **غير مُنفَّذ فعلياً بعد** لنفس سبب غياب أدوات Kotlin (القسم 4).

---

## 4) الكود الذي أُضيف — `PriceLevelTracker` + دمج `DomEngine`

### قرار تصميمي مهم (تصحيح عن الخطة الأصلية، مُعلَن بصراحة)

خطة V3 Enhancement الأصلية ذكرت أن `DepthBookCache.kt` سيُوسَّع. **بعد التصميم الفعلي، قررتُ عدم لمسه إطلاقاً.** السبب: الأودت أثبت أن `DepthBookCache` صحيح تماماً (Category A) في إعادة بناء الكتاب من التحديثات التزايدية — أي تعديل عليه، مهما بدا بسيطاً، يحمل خطر كسر شيء مثبَت الصحة بلا داعٍ حقيقي. البديل الذي نفَّذته: `PriceLevelTracker` طبقة **مستقلة تماماً وفوقية** تستهلك مخرجات `DepthBookCache` الحالية (أو حتى مخرجات `MarketEvent.DepthUpdate` النهائية مباشرة، دون الحاجة لـ `DepthBookCache` أصلاً — انظر أدناه) دون أي تعديل على بنيته الداخلية. **هذا يحقق نفس الهدف (ذاكرة تاريخية لكل price level) بمخاطرة أقل بكثير.**

### `PriceLevelTracker` — الوظيفة
- **الهوية:** كل "level" يُعرَّف بـ `(symbol, side, price)` — وليس بـ `quoteId` الخاص بـ cTrader. اكتشاف حقيقي أثناء الفحص: `QuoteNormalizer` الحالي **لا يجمّع** أكثر من `quoteId` عند نفس السعر في `MarketEvent.DepthUpdate` — أي قد تصل عدة إدخالات بنفس السعر. `PriceLevelTracker` يجمّعها داخلياً في مستوى منطقي واحد قبل حساب أي تاريخ — هذا مُختبَر صراحةً (حالة اختبار #8).
- **واجهتان عامّتان:** واحدة تعمل مباشرة من `DepthBookCache` (للاستخدام المباشر/الاختبار)، وأخرى (**هي نقطة الدمج الفعلية مع `DomEngine`**) تعمل مباشرة من `MarketEvent.DepthUpdate.bidLevels/askLevels` — بدون أي حاجة لمعرفة `DepthBookCache` أو Engine1 إطلاقاً، محافظةً على حدود الملكية الموثَّقة في المشروع (نفس مبدأ "DOM لا يعرف Engine1 يوجد" الموجود فعلاً في تعليقات `MarketEvent.kt`).
- **الحقول المُنتَجة لكل تغيير:** `currentVolume`, `previousVolume`, `volumeAdded`, `volumeRemoved`, `ageNs`, `lastChangedAtNs`, `replenishmentCount`, `isReappeared`, `justRemoved`, `updateCount`.
- **خارج نطاق Phase A عمداً (قرار مطابق لتعليماتك):** `estimatedConsumption`/`estimatedCancellation`, `distanceFromMarket`, `priceResponse`, `depletion` (كمقياس منفصل عن `volumeRemoved` الخام) — هذه تحتاج ربطاً مع Flow/حركة السعر، وهو تحديداً ما طلبتَ تأجيله لِـ Phase C/D. **لم أخترعها بأرقام وهمية؛ ببساطة غير موجودة في هذا الإصدار.**
- **معالجة الحذف (Deleted levels):** عند وصول حجم المستوى لصفر، يُحذَف record بالكامل من الذاكرة الداخلية فوراً — لا بيانات قديمة تبقى (مُختبَر صراحةً: حالة اختبار #5 تتحقق أن `ageAndPersistenceNs()` يرجع `null` بعد الحذف).
- **معالجة إعادة الظهور (Re-add):** عند حذف مستوى، يُفتَح "tombstone" (طابع وقت الحذف) لمدة أفق زمني قابل للتهيئة (افتراضياً 10 دقائق بالـ ns الأحادي الاتجاه). لو عاد نفس السعر خلال هذا الأفق، يُعلَّم `isReappeared = true` **مع age يبدأ من صفر من جديد** (لا استمرار خاطئ لعمر المستوى القديم) — مُختبَر صراحةً (حالتا اختبار #6 و#7، بما فيها التأكد أن انتهاء الأفق الزمني يمنع العلامة).
- **التوقيت:** كل شيء يعتمد حصراً على `nowNs` المُمرَّر من الخارج (وهو `event.envelope.receivedAtNs` — نفس القيمة الأحادية الاتجاه المستخدمة بالفعل في `DomEngine`/`FlowEngine` الحاليين) — **صفر استدعاء لـ `System.nanoTime()` أو `System.currentTimeMillis()` داخل الكلاس نفسه**، بالضبط كما طلبت. مُختبَر صراحةً (حالة اختبار #9 بأرقام ns غير واقعية عمداً لإثبات أن الحساب دالة رياضية بحتة في المُدخلات، لا "ساعة" حقيقية).

### الدمج في `DomEngine` — إضافي بحت
- `DomEngine` أصبح يقبل `priceLevelTracker: PriceLevelTracker? = null` (باراميتر جديد، **آخر** الباراميترات، بقيمة افتراضية) — أي استدعاء حالي بصيغة `DomEngine()` أو `DomEngine(historyDepth = X)` **يبقى يعمل حرفياً بدون أي تعديل.**
- `DomState` أصبح يحمل حقلاً جديداً `levelChanges: List<PriceLevelTracker.PriceLevelSnapshot> = emptyList()` (حقل أخير، بقيمة افتراضية) — أي بناء/مطابقة حالي لـ `DomState` positional يبقى صحيحاً.
- **لا تغيير إطلاقاً** في حساب `imbalance`/`imbalanceAcceleration`/`bidBehavior`/`askBehavior`/`liquidityVacuum` — نفس المنطق الحالي حرفياً، سطراً بسطر.
- **تأكيد فعلي، وليس افتراضاً:** بحثت (`grep`) عن كل استدعاء لـ `DomEngine(` أو `DomState(` في كامل المشروع خارج ملف `DomEngine.kt` نفسه — **صفر نتائج**. هذا يعني حرفياً: لا يوجد أي كود آخر في المشروع بأكمله يمكن أن ينكسر من هذا التعديل، لأنه لا يستدعي `DomEngine` أصلاً بعد (نفس نتيجة الأودت الأصلي — لا composition root بعد).

---

## 5) Tests — تحذير أمانة صريح ثم النتائج

**لا يوجد javac ولا kotlinc في هذه البيئة الرملية، ولا اتصال إنترنت لتثبيت أيهما (network egress معطَّل).** لذلك:
- الاختبارات **الحقيقية بلغة Kotlin مكتوبة بالكامل** (`PriceLevelTrackerTest.kt` — 11 حالة، `ReplayCaptureRoundTripTest.kt` — حالة round-trip شاملة) — **صحيحة بمراجعة يدوية دقيقة، لكن لم تُنفَّذ فعلياً بمترجم Kotlin بعد.**
- للتعويض بأقصى درجة أمانة ممكنة: كتبتُ **منفذاً مطابقاً منطقياً بلغة Python** (نفس تدفق التحكم، نفس الشروط، نفس بنية البيانات المفاهيمية) لكل من `PriceLevelTracker` وصيغة JSON الخاصة بـ Replay، **ونفّذت 31 + 7 = 38 حالة اختبار فعلياً وبنجاح 100%** (النتيجة الفعلية أدناه، وليست ادّعاءً).

```
$ python3 test_correctness.py
[... 31 سطراً ...]
TOTAL: 31 passed, 0 failed

$ python3 json_format_check.py
[... 7 أسطر ...]
ALL PASS
```

**هذا يثبت صحة الخوارزمية والمنطق فعلياً (تنفيذ حقيقي، ليس تخميناً)، لكنه لا يثبت أن كود Kotlin نفسه يترجَم بلا أخطاء type-level — ذلك يبقى غير مؤكَّد حتى تتوفر بيئة Gradle/kotlinc حقيقية (Phase I على الأقل، أو أي وقت أبكر يتوفر فيه الاتصال).** هذا حد حقيقي لهذه البيئة، أذكره بصراحة بدل الادّعاء بشيء لم يحدث.

---

## 6) Benchmarks — Before / After (بأرقام حقيقية، مع تحذير أمانة مطابق)

**نفس القيد:** لا يمكن قياس زمن Kotlin/JVM حقيقي هنا. الأرقام التالية **حقيقية ومُنفَّذة فعلياً على Python 3 في هذه البيئة تحديداً** — وليست أرقام JVM/Kotlin ممثِّلة، وأُصرِّح بذلك بوضوح بدل تسميتها "latency فعلي للنظام".

**الحمل الاصطناعي:** كتاب من 10 مستويات لكل جانب (نفس `maxLevelsPerSide` الافتراضي في `DepthBookCache` الحالي فعلياً)، 200,000 تحديث، كل تحديث يغيّر 1-3 مستويات عشوائياً، وكل 50 تحديثاً استبدال الكتاب بالكامل (لتفعيل مسار الحذف/إعادة الظهور).

```
N_UPDATES = 200000, LEVELS_PER_SIDE = 10

BEFORE (naive full re-sum, current DomEngine logic): 1.1084s total, 5.542 microseconds/update (Python)
AFTER  (PriceLevelTracker, incremental per-level):   3.9629s total, 19.815 microseconds/update (Python)

AFTER / BEFORE ratio (Python, this sandbox): 3.58x
```

**تفسير صادق للرقم:** "After" أبطأ من "Before" في Python — وهذا **متوقَّع ومقصود، وليس انحداراً**: "Before" (منطق `DomEngine` الحالي فعلياً) يجمع فقط مجموع الحجم؛ "After" (`PriceLevelTracker`) يحسب تاريخاً كاملاً لكل مستوى (age/persistence/replenishment/tombstones) — عمل إضافي حقيقي لغرض إضافي حقيقي، وليس "تحسين أداء" في هذه المرحلة. **السؤال الصحيح الذي لم تتم الإجابة عليه بعد بسبب غياب أدوات JVM:** هل هذا العبء الإضافي، عند تنفيذه فعلياً بـ Kotlin/JVM (المتوقَّع أن يكون أسرع بمقدار كبير من نسبة Python، ربما رتبة حجم كاملة أو أكثر لعمليات HashMap/ArrayList المكافئة)، يبقى جزءاً صغيراً ومحدوداً من ميزانية زمن معالجة الـ tick الكلية؟ **هذا يحتاج قياس Kotlin/JVM حقيقي لاحقاً — لا أدّعي إجابة الآن.**

---

## 7) Regressions

**لا يوجد أي انحدار.** الدليل المباشر: `grep` عن `DomEngine(` و`DomState(` في كل ملفات `.kt` بالمشروع خارج `DomEngine.kt` نفسه أعاد **صفر نتائج** — لا يوجد أي مستدعٍ حالي لهذا الكود على الإطلاق (نفس نتيجة الأودت: لا composition root بعد)، وبالتالي لا شيء قابل للانكسار عملياً. التعديلات نفسها (باراميتر اختياري جديد، حقل اختياري جديد) additive-only بحكم التصميم أيضاً، بصرف النظر عن غياب المستدعين.

---

## 8) هل اجتازت Phase A acceptance criteria بالكامل؟

| المعيار | الحالة |
|---|---|
| **Depth correctness** (current/previous/added/removed/age/persistence لكل level) | ✅ **اجتازت** — 4 حالات اختبار مباشرة، منفَّذة وناجحة |
| **Deleted levels** (لا تبقى state قديمة) | ✅ **اجتازت** — حالة اختبار مباشرة تتحقق أن `ageAndPersistenceNs` يرجع `null` بعد الحذف |
| **Re-add** (يُميَّز عن استمرار القديم) | ✅ **اجتازت** — حالتا اختبار (ضمن الأفق وخارجه) |
| **Time** (monotonic فقط، لا wall-clock) | ✅ **اجتازت** — تصميماً (لا استدعاء `System.*` داخل الكلاس) وباختبار مباشر |
| **Performance: أرقام Before/After حقيقية** | ⚠️ **جزئياً فقط** — أرقام Python حقيقية ومُنفَّذة، لكن **ليست** أرقام JVM/Kotlin الحقيقية المطلوبة فعلياً؛ هذا قيد بيئة العمل (لا كومبايلر Kotlin/Java متاح، لا إنترنت)، وليس تقصيراً في القياس نفسه — القياس الحقيقي بلغة الإنتاج **لم يحدث بعد وهذا معلن بصراحة**، وليس مموَّهاً كأنه حدث |
| **عدم تعديل الأوزان (30/25/20/15/10)** | ✅ **التزام كامل** — لم تُلمَس |
| **عدم تجاوز نطاق Phase A** (لا Zone/Wall/Sweep/Absorption/Replenishment scoring) | ✅ **التزام كامل** — `replenishmentCount` المُضاف عدّاد حدث خام فقط (زيادة بعد نقصان)، وليس "replenishment score" أو تصنيفاً — تمييز متعمَّد وموثَّق في الكود نفسه |

**الخلاصة: Phase A ناجحة منطقياً وهندسياً بالكامل. البند الوحيد غير المكتمل 100% هو قياس الأداء الحقيقي بلغة الإنتاج (Kotlin/JVM)، بسبب قيد أدوات هذه البيئة تحديداً — وهذا مُعلَن بوضوح تام، وليس متجاوَزاً بصمت.** التوصية: عند الوصول لـ Phase I (Composition Root) أو أي نقطة أبكر يتوفر فيها Gradle/kotlinc حقيقي، أول شيء يجب تنفيذه هو إعادة هذا القياس تحديداً بلغة Kotlin الفعلية قبل اعتماد أي قرار أداء نهائي.

---

## جاهز لـ Phase B؟

بناءً على ما سبق: **نعم، من ناحية المنطق** (Depth correctness مثبتة، لا انحدار، النطاق محترَم). **التحفظ الوحيد:** لم يُقَس أداء Kotlin/JVM حقيقي بعد — إن كانت سرعة القرار الفعلية (latency budget) أولوية حرجة قبل المتابعة، أقترح حسم هذا أولاً (بمجرد توفر بيئة بناء) بدل تأجيله لـ Phase H كما في الخطة الأصلية. القرار لك.
