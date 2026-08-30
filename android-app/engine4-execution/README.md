# Engine 4 — Execution (MT5 Bridge Client)

جانب Android من الجسر. يستقبل `ExecutionCommand` من Engine 3، يترجمه لرسالة
WebSocket حسب `mt5-bridge-protocol.md`، وينتظر التأكيد. لا يحلل، لا يقرر —
فقط يرسل وينتظر ويبلّغ.

## البنية

| الملف | المسؤولية | الحالة |
|---|---|---|
| `model/BridgeMessages.kt` | عقود الرسائل (مطابقة لملف البروتوكول تمامًا) | ✅ جاهز |
| `model/BridgeJsonCodec.kt` | encode/decode صريح، بدون مكتبة reflection | ✅ جاهز |
| `mapper/ExecutionCommandMapper.kt` | `ExecutionCommand` (Engine 3) → `OutboundCommand` (سلكي) | ✅ جاهز |
| `mapper/BridgeEventMapper.kt` | رسائل واردة → `CriticalEvent` (يغذي Account State Layer) | ✅ جاهز |
| `transport/Backoff.kt` | نسخة محلية، بدون اعتماد على Engine 1 | ✅ جاهز |
| `transport/Mt5BridgeClient.kt` | عميل WebSocket كامل: اتصال، إعادة اتصال، إرسال/استقبال، idempotency | ✅ جاهز |

## ⚠️ تصحيح معماري مهم طُبّق هنا

`Account State Layer` **لم يعد يعتمد على Engine 1 إطلاقًا**. بدل ما يكون هو
اللي "يشترك" في `EventBus.critical`، أصبح عنده دالة واحدة بسيطة:
`ingest(event: CriticalEvent)`. **Engine 4 هو من يستدعيها** كل ما توصل رسالة
`POSITION_EVENT`/`ACCOUNT_SNAPSHOT` من MT5 — لأن MT5 هو مصدر الحقيقة الفعلي
الآن، مش cTrader.

راجع `AccountStateLayer.kt` المحدّث في مجلد `account-state-layer` — تأكدت
بنفس فحص الـ imports إن اعتماده على Engine 1 بقى **صفر تمامًا**.

## idempotency (مهم جدًا لاتصال موبايل)

كل أمر له `clientCommandId` (UUID) فريد. `sendCommand()` ينتظر رد بنفس الـ id
عبر `CompletableDeferred`، مع timeout صريح (10 ثواني افتراضيًا). **لو الرد ما
وصلش، الدالة ترجّع `null` — مش نجاح ضمني.** المستدعي (نقطة التنسيق في Engine 3
لاحقًا) لازم يتعامل مع `null` كـ "النتيجة غير معروفة"، مش "فشل" ولا "نجاح" —
تحتاج تتأكد فعليًا من حالة الصفقة قبل أي قرار تاني (تجنبًا لتنفيذ مزدوج لو
أعدت المحاولة بدون تأكد).

## ما هو ناقص فعليًا (خارج نطاق Android بالكامل)

1. **Bridge Service** (على الـ VPS، Python/Node على الأرجح) — يستقبل نفس
   رسائل WebSocket دي، ويتواصل بـ IPC محلي مع الـ EA
2. **MT5 EA** (MQL5) — ينفذ فعليًا، يقرأ/يكتب ملفات IPC، يرسل تأكيدات

هذول الاتنين مشروعان منفصلان تمامًا عن كود Android/Kotlin، وما زلنا محتاجين
نبنيهم لو حبيت.

## سلسلة التنفيذ الكاملة الآن

```
DecisionEngine (Engine 3)
        │  ExecutionCommand
        ▼
Mt5BridgeClient.sendCommand()  (Engine 4)
        │  WSS + JSON
        ▼
Bridge Service (VPS, غير مبني بعد)
        │  IPC محلي
        ▼
MT5 EA (غير مبني بعد)
        │  تنفيذ فعلي + تأكيدات
        ▼
Mt5BridgeClient (استقبال) → AccountStateLayer.ingest() → Engine 3 (قراءة لاحقة)
```
