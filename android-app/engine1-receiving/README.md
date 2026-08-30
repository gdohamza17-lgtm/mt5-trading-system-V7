# Engine 1 — Receiving (cTrader Open API)

محرك الاستقبال والمصادقة والاشتراك **فقط** — بدون أي تحليل. الآن **مربوط
فعليًا** بالكلاسات المولَّدة الحقيقية من ملفات `.proto` الرسمية (بعد ما
المستخدم شغّل `protoc` بنفسه وتأكدنا من كل اسم حقل حرفيًا مقابل النص
الرسمي) — **مفيش أي placeholder ولا pseudocode متبقي** في مسار الاتصال
الأساسي.

## البنية

| الملف | الطبقة | الحالة |
|---|---|---|
| `core/Clock.kt` | Core | ✅ |
| `core/EventEnvelope.kt` | Core | ✅ |
| `core/RawWireEvent.kt` | Core | ✅ |
| `core/EventBus.kt` | Core | ✅ |
| `transport/FrameCodec.kt` | Transport | ✅ |
| `transport/Backoff.kt` | Transport | ✅ |
| `transport/TcpTlsSocketTransport.kt` | Transport | ✅ |
| `transport/OutboundQueue.kt` | Transport | ✅ |
| `transport/ConnectionSupervisor.kt` | Transport | ✅ |
| `transport/CTraderSocketClient.kt` | Transport | ✅ **ربط حقيقي كامل** — كل رسائل الـ handshake (ApplicationAuth/AccountAuth/SymbolsList/Subscribe) مبنية بالـ builder الحقيقي |
| `auth/OAuth2TokenManager.kt` | Auth | ✅ |
| `auth/SecureTokenStore.kt` | Auth | ✅ |
| `codec/ProtoPayloadTypes.kt` | Codec | ✅ **جديد** — أرقام مؤكَّدة حرفيًا من enum الرسمي |
| `codec/ProtoMessageCodec.kt` | Codec | ✅ **ربط حقيقي** — `ProtoMessage.parseFrom()`/`.build().toByteArray()` الفعليين، صفر placeholder |
| `symbols/SymbolRegistry.kt` | Symbols | ✅ |
| `proto/*.proto` | مرجع | ✅ الملفات الرسمية من Spotware |

## ما تغيّر في هذه الجولة (Real Binding Pass)

1. **`ProtoMessageCodec`**: بقى بيفكّ ويبني `ProtoMessage` (الغلاف
   الرئيسي) فعليًا. اكتشفنا إنه معرّف في `OpenApiCommonMessages.proto` →
   package `com.xtrader.protocol.proto.commons` — **مش** نفس الـ package
   اللي فيه بقية الرسائل (`...openapi.v2`). لازم import منفصل.
2. **`CTraderSocketClient`**: كل خطوة في الـ handshake بقت بتبني الرسالة
   الحقيقية (`ProtoOAApplicationAuthReq.newBuilder()...build()`) بدل
   `mapOf(...)`. الـ dispatch عند الاستقبال بقى بيقارن `payloadType`
   برقم حقيقي (`2101`, `2103`, `2115`...) بدل تخمين.
3. **`PayloadType.kt`/`PayloadCategory` القديمة اتحذفت بالكامل** — كانت
   تصنيف عام مؤقت، دلوقتي الأرقام الحقيقية (`ProtoOAPayloadTypes`) هي
   مصدر الحقيقة الوحيد.
4. **`MarketDataLayer.isCritical()` اتحذفت** — كانت مبنية على
   `PayloadCategory` القديمة وبقت غير مستخدمة أصلًا، لأن حالة
   الحساب/الصفقات مصدرها دلوقتي MT5 (Engine 4)، مش cTrader.

## ⚠️ نقاط تحتاج تأكيدك بعد Gradle build

- **`ProtoOASymbolsListRes.symbol`** نوعه `repeated ProtoOALightSymbol`،
  **مش** `ProtoOASymbol` (فيه كلاس منفصل تاني بالاسم ده لرسالة مختلفة —
  تأكد الاستيراد صح لو الـ IDE اقترح الكلاس الغلط)
- أرقام `ProtoOAPayloadTypes` اتنسخت حرفيًا من enum الرسمي، **لكن لسه محتاجة
  تأكيد فعلي بعد الـ compile** إن أسماء الـ getters المولَّدة (`getBid()`,
  `getSymbolId()`, `hasBid()`...) مطابقة لتوقعاتي — لو `protoc` ولّد بأسلوب
  تسمية مختلف شوية، ابعتلي نص الخطأ بالظبط

## الخطوة القادمة

Gradle build حقيقي (`android-app/build.gradle.kts.snippet` بيحتاج
`protobuf-javalite` + `sourceSets` بيشاور على `generated/`) — ده هو الاختبار
الحقيقي الوحيد اللي هيثبت أو ينفي دقة الربط ده.
