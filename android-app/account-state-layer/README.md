# Account State Layer

طبقة تجميع مستقلة، **بدون أي اعتماد على مصدر بيانات معين**. مصدر الحقيقة
الفعلي الآن هو Engine 4 (MT5 Bridge)، بعد التصحيح المعماري:

```
قديم (غلط): Engine 1 (cTrader) → Account State Layer
جديد (صحيح): Engine 4 (MT5 Bridge) → Account State Layer
```

## البنية

| الملف | المسؤولية | الحالة |
|---|---|---|
| `model/AccountModels.kt` | `AccountState`/`PositionState`/`GridState`/`TradeDirection` — مملوكة هنا | ✅ جاهز |
| `model/CriticalEvent.kt` | عقد الدخول (transport-agnostic) | ✅ جاهز |
| `store/AccountStateStore.kt` | مصدر الحقيقة الوحيد لـ `AccountState` | ✅ جاهز، thread-safe |
| `store/PositionStore.kt` | مصدر الحقيقة الوحيد للصفقات + اشتقاق `GridState` | ✅ جاهز، thread-safe |
| `AccountStateLayer.kt` | واجهة واحدة: `ingest(event)` + قراءة | ✅ جاهز |

## ⚠️ تعديل جوهري: الطبقة بقت transport-agnostic بالكامل

في التصميم الأول، `AccountStateLayer` كان بيشترك مباشرة في `EventBus.critical`
بتاع Engine 1 (cTrader). بعد ما تأكد إن التنفيذ الفعلي على **MT5** (حساب مختلف
تمامًا عن cTrader)، تم حذف هذا الاعتماد بالكامل. الطبقة الآن:

- **لا تعرف مين بيغذّيها** — عندها دالة واحدة بس: `ingest(event: CriticalEvent)`
- **Engine 4** (`Mt5BridgeClient`) هو من يستدعيها فعليًا، عبر `BridgeEventMapper`
- ملف `normalize/CriticalEventNormalizer.kt` (كان placeholder لـ cTrader) **تم حذفه** لأنه بقى غير ذي صلة — MT5 بيرسل JSON منظّم جاهز، مش protobuf خام محتاج placeholder

## الأودت (تم التحقق فعليًا)

```
Engine 4 (Mt5BridgeClient)
        │  ingest(CriticalEvent)  ← عبر BridgeEventMapper
        ▼
Account State Layer  ◄── صفر اعتماد على Engine 1 أو Engine 2 الآن
        │  AccountState / GridState (قراءة فقط)
        ▼
Engine 3 (Decision)
```

## الخطوة القادمة

بناء **Bridge Service** (VPS، Python/Node) و**MT5 EA** (MQL5) — المكونان
المتبقيان من سلسلة التنفيذ الكاملة، خارج نطاق مشروع Android/Kotlin تمامًا.
