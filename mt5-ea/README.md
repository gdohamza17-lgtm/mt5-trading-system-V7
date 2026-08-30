# MT5 EA — Bridge Executor

الجانب التنفيذي الفعلي على حساب MT5. **لا يحلل السوق ولا يقرر أي شيء** —
يستقبل أوامر من `commands_inbox/`، ينفذها، ويكتب النتيجة. مطابق حرفيًا لـ
`mt5-bridge-protocol.md` ولسلوك `Bridge Service` الموثّق في الـ README بتاعه.

## الملفات

| الملف | المسؤولية |
|---|---|
| `BridgeConfig.mqh` | مسارات المجلدات + الثوابت (لازم تطابق `.env` بتاع Bridge Service) |
| `BridgeJson.mqh` | Parser/Builder يدوي بسيط — **مش مكتبة JSON عامة**، مبني خصيصًا لشكل رسائلنا المسطّحة |
| `BridgeFileIO.mqh` | القراءة/الكتابة الآمنة (atomic write-then-rename) — المكان الوحيد المسموح له يلمس FileOpen مباشرة |
| `BridgeCommandHandler.mqh` | التنفيذ الفعلي (Buy/Sell/Close) عبر `CTrade` |
| `BridgeExpert.mq5` | الملف الرئيسي: `OnInit`/`OnTimer`/`OnTradeTransaction` |

## التثبيت

1. انسخ كل الملفات (`.mqh` + `.mq5`) إلى `MQL5/Experts/` في مجلد بيانات
   الـ MT5 على الـ VPS (Data Folder، تقدر توصله من: File → Open Data Folder
   داخل MT5)
2. افتح `BridgeExpert.mq5` في MetaEditor واعمل Compile (F7) — تأكد مفيش أخطاء
3. **مهم:** في MT5 → Tools → Options → Expert Advisors → فعّل:
   - "Allow Algo Trading"
   - "Allow DLL imports" (مش لازم فعليًا هنا لأننا مستخدمين ملفات مش DLL، لكن فعّلها للأمان)
4. اسحب `BridgeExpert` على أي شارت (الـ EA نفسه بيدير كل الرموز، مش مرتبط
   بشارت معين — الشارت هنا مجرد "مكان تشغيل")
5. تأكد إن **"Allow Algo Trading"** مفعّل على الزرار العلوي في MT5 نفسه (مش
   بس في Options)

## ⚠️ نقطة حرجة: مسار الملفات المشترك (FILE_COMMON)

الكود بيستخدم `FILE_COMMON` في كل عمليات الملفات — يعني المسار الفعلي على
الـ VPS هيكون:

```
C:\Users\<user>\AppData\Roaming\MetaQuotes\Terminal\Common\Files\bridge\
```

**مش** المسار الخاص بكل ترمينال (`Terminal\<hash>\MQL5\Files\`). السبب:
`Common\Files` ثابت بغض النظر عن أي Terminal ID، وده أسهل لخدمة Python
الخارجية إنها توصله بمسار ثابت.

**لازم تتأكد إن `IPC_BASE_DIR` في `.env` بتاع Bridge Service يشاور بالظبط
على نفس المسار ده** (`...\Common\Files\bridge`), وإلا الاتنين هيكتبوا/يقروا
من مجلدين مختلفين تمامًا من غير أي خطأ ظاهر.

## ⚠️ فجوات موثّقة بصراحة (مش عيوب مخفية)

### 1. حذف أمر الـ inbox قبل التنفيذ
حسب طلبك الصريح بمنع أي معالجة مزدوجة، الكود بيحذف ملف الأمر **فورًا بعد
القراءة، قبل التنفيذ**. لو الـ EA اتقفل/انهار بين الحذف وكتابة الـ ack،
النتيجة تضيع من غير أي أثر على جانب MT5 — لا تكرار، لكن كمان لا استرجاع.
هذا نفس تصنيف فجوة `QUERY_COMMAND_STATUS` اللي أجّلناها كـ TODO.

### 2. `gridLevel` مش متتبَّع في حدث `OPENED`
MT5 مالوش حقل أصلي يخزّن `gridLevel`. الحدث `POSITION_EVENT` من نوع
`OPENED` بيرجّع `gridLevel: 0` دايمًا حاليًا. القيمة الصحيحة موجودة في
الـ ack الأصلي (لأن الأمر نفسه فيه `gridLevel`)، لكن مش بترجع تاني في حدث
الفتح. لو ده مهم لاحقًا، الحل الأنضف هو تخزين `gridLevel` داخل حقل
`comment` بتاع الصفقة وقت الفتح، واستخراجه منه هنا.

### 3. دقة الوقت (`asOfMs`)
`BridgeNowMs()` دقتها **ثانية واحدة تقريبًا فقط**، مش مللي ثانية حقيقية —
MQL5 مالوش دالة مباشرة لوقت epoch بدقة مللي ثانية. موثّق بوضوح في الكود
نفسه، مش وهم دقة زايف.

### 4. تعيين `brokerTicketId` بعد الفتح
بيُستخدم `ResultDeal()` (دايمًا صالح وفريد). لكن هل هو **نفس تذكرة
المركز (Position Ticket)** بيعتمد على وضع الحساب (Netting أو Hedging) عند
البروكر بتاعك — **لازم تتحقق بنفسك** من هذا السلوك على حسابك الفعلي قبل
الاعتماد عليه، موثّق كتحذير صريح جوه الكود.

## قبل أي اختبار

اتبع Phase 5 من مستندك الأصلي: **حساب Demo فقط في البداية**. لا تربط
حساب حقيقي قبل ما تتأكد إن:
- الأوامر بتتنفذ صح (BUY/SELL/Close/Partial Close)
- الـ ack بيوصل لـ Android بشكل صحيح
- `POSITION_EVENT`/`ACCOUNT_SNAPSHOT` بيحدّثوا `Account State Layer` صح
- سيناريو قطع الاتصال (اقفل Bridge Service وشغّله تاني) بيشتغل زي المتوقع
