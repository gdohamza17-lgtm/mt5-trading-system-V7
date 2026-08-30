# بروتوكول الجسر: Engine 3/4 (Android) ↔ VPS Bridge Service ↔ MT5 EA

## 1. المكونات الثلاثة ومسؤولية كل واحد

| المكوّن | أين يعمل | اللغة | المسؤولية |
|---|---|---|---|
| **Engine 4 Client** | تطبيق أندرويد | Kotlin | يستقبل `ExecutionCommand` من Engine 3، يرسله عبر WSS، يستقبل النتائج |
| **Bridge Service** | VPS (نفس جهاز MT5) | Python/Node (مشروع منفصل تمامًا) | خادم WSS يواجه الإنترنت + IPC محلي مع الـ EA |
| **MT5 EA** | داخل MT5 Desktop على الـ VPS | MQL5 | ينفذ الأوامر فعليًا على حساب التداول، يقرأ/يكتب ملفات IPC |

⚠️ **Bridge Service ليس جزءًا من مشروع Android/Kotlin** — هو مشروع منفصل بالكامل يعمل على الـ VPS. سأبنيه لك كمشروع منفصل لو حبيت، لكن معماريًا هو خارج حدود "Engine 1-4" الأصلية تمامًا (مش من الأربعة محركات).

---

## 2. طبقة النقل (Android ↔ Bridge Service)

- **WebSocket Secure (wss://)** فوق TLS — اتصال دائم ثنائي الاتجاه (مش HTTP request/response عادي)، لأن محتاجين نستقبل تحديثات صفقات لحظية (مش بس نرسل أوامر)
- **مصادقة الاتصال:** مفتاح API منفصل تمامًا عن OAuth بتاع cTrader — Header عند فتح الاتصال: `Authorization: Bearer {bridgeApiKey}`
- **Reconnect:** نفس منطق `Backoff` اللي بنيناه في Engine 1 (exponential + jitter) — لازم يتكرر هنا بشكل مستقل

## 3. طبقة IPC المحلية (Bridge Service ↔ MT5 EA)

- **آلية:** ملفات JSON في مجلد مشترك (`MQL5/Files/bridge/`)، الـ EA بيفحصها كل tick أو عبر `OnTimer()` كل مثلًا 100-250ms
- `commands_inbox.json` → أوامر جديدة من الـ Bridge للـ EA
- `commands_ack/{commandId}.json` → تأكيد التنفيذ من الـ EA للـ Bridge
- `account_snapshot.json` → يكتبها الـ EA دوريًا (كل ثانية مثلًا)
- ⚠️ هذا **ليس مايكرو ثانية** — فيه polling delay حقيقي (متوقع ~100-300ms إضافية). لازم يُقاس فعليًا، مش يُفترض.

---

## 4. رسائل البروتوكول (العقود)

### 4.1 من Android → Bridge → EA: أمر تنفيذ

```json
{
  "messageType": "EXECUTION_COMMAND",
  "clientCommandId": "uuid-v4-...",
  "issuedAtMs": 1730980000000,
  "command": {
    "type": "OPEN_POSITION",
    "symbol": "XAUUSD",
    "direction": "BUY",
    "lot": 0.05,
    "gridLevel": 3,
    "reason": "Layer 3: trigger distance reached AND re-confirmed..."
  }
}
```

أنواع `command.type` الممكنة (تطابق `ExecutionCommand` sealed class من Engine 3 تمامًا):
`OPEN_POSITION`, `CLOSE_POSITION`, `CLOSE_BASKET`, `PARTIAL_CLOSE_BASKET`

**`clientCommandId` إلزامي لكل أمر** — هذا مفتاح الـ idempotency: لو الشبكة قطعت واتبعت نفس الأمر تاني، الـ EA يتجاهله لو شاف نفس الـ id اتنفذ قبل كده. **بدون هذا، مخاطر تنفيذ نفس الأمر مرتين حقيقية جدًا على اتصال موبايل غير مستقر.**

### 4.2 من EA → Bridge → Android: تأكيد التنفيذ

```json
{
  "messageType": "EXECUTION_RESULT",
  "clientCommandId": "uuid-v4-...",
  "status": "FILLED",
  "brokerTicketId": "123456789",
  "filledPrice": 2405.32,
  "filledLot": 0.05,
  "executedAtMs": 1730980000350,
  "errorReason": null
}
```

`status`: `FILLED` | `REJECTED` | `PARTIAL_FILL` | `FAILED`
لو `REJECTED`/`FAILED`، `errorReason` إلزامي (نص واضح، مش كود رقمي غامض) — نفس مبدأ Safety Layer: فشل واضح، مش صامت.

### 4.3 من EA → Bridge → Android: تحديث صفقة (يغذي Account State Layer)

```json
{
  "messageType": "POSITION_EVENT",
  "eventType": "OPENED",
  "positionId": "123456789",
  "symbol": "XAUUSD",
  "direction": "BUY",
  "lot": 0.05,
  "entryPrice": 2405.32,
  "gridLevel": 3,
  "currentPnl": 0.0,
  "asOfMs": 1730980000400
}
```

`eventType`: `OPENED` | `UPDATED` | `CLOSED`

### 4.4 من EA → Bridge → Android: لقطة الحساب (تُرسل دوريًا، مثلًا كل ثانية)

```json
{
  "messageType": "ACCOUNT_SNAPSHOT",
  "balance": 828.24,
  "equity": 850.10,
  "freeMargin": 700.00,
  "marginLevelPercent": 340.5,
  "asOfMs": 1730980001000
}
```

---

## 5. ⚠️ التبعة المعمارية المهمة: مصدر Account State Layer يتغيّر

بما إن رسائل `POSITION_EVENT` و`ACCOUNT_SNAPSHOT` أعلاه هي **الحقيقة الفعلية** (من MT5، مش cTrader)، فإن:

```
قديم:  Engine 1 (cTrader EventBus.critical) → Account State Layer
جديد:  Engine 4 MT5 Bridge Client → Account State Layer
```

`Account State Layer` نفسه (المخازن + الواجهة) **يبقى كما هو بدون تغيير** — بس مصدر
التغذية (`normalize/CriticalEventNormalizer` حاليًا) لازم يتغيّر ليستهلك رسائل
`POSITION_EVENT`/`ACCOUNT_SNAPSHOT` القادمة من WebSocket بتاع Engine 4، مش من
`RawWireEvent` بتاع cTrader. cTrader هيفضل مصدر **بيانات سوقية فقط** (Engine 2)، ومصدر
**هوية/OAuth** (Engine 1)، لكن مش مصدر حالة الحساب بعد الآن.

---

## 6. ما هو مطلوب فعليًا قبل كتابة الكود

1. ✅ تثبيت شكل الرسائل أعلاه (أو تعديلها لو حابب)
2. تحديد مجلد الملفات المشترك بين Bridge Service والـ EA على الـ VPS (المسار الفعلي)
3. تحديد فاصل الـ polling (`OnTimer` interval) في الـ EA — trade-off بين السرعة واستهلاك الموارد
4. قرار: هل Bridge Service مسؤوليتي أبنيه بلغة تانية (Python غالبًا)، ولا عندك تفضيل؟

هل توافق على شكل الرسائل دي، ولا تحب تعدّل حاجة فيها قبل ما نبدأ الكود الفعلي؟
