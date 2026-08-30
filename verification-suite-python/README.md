# Verification Suite (Python) — A → H

هذا المجلد **ليس جزءاً من كود المشروع الفعلي** (Kotlin/Python/MQL5 في `android-app`/`bridge-service`/`mt5-ea`) — هو مجموعة الاختبارات التي استُخدمت **لإثبات صحة منطق** كل الإضافات الجديدة (Phase A → H) أثناء التطوير، عبر منفذ Python مطابق منطقياً لكل كلاس Kotlin مقابل.

## لماذا Python وليس Kotlin مباشرة؟

بيئة التطوير التي كُتِب فيها هذا الكود **لا تملك `kotlinc` ولا `javac` ولا اتصال إنترنت** لتثبيت أي منهما (موثَّق بالتفصيل في `docs/audit-and-development-reports/02_Phase_A_Report.md`، القسم 5). لذلك كل اختبار كُتِب **مرتين**: نسخة Kotlin حقيقية (في `android-app/*/src/test/kotlin/...`، صحيحة بالمراجعة الدقيقة لكن **لم تُنفَّذ بمترجم Kotlin بعد**)، ونسخة Python مطابقة منطقياً هنا **نُفِّذت فعلياً** وأثبتت صحة الخوارزميات — بما في ذلك اكتشاف وإصلاح **9+ أخطاء حقيقية** عبر مختلف الفيزات (تفاصيل كل خطأ في تقرير الـPhase المعني تحت `docs/audit-and-development-reports/`).

**بمجرد توفر بيئة Gradle/kotlinc حقيقية، الخطوة التالية الصحيحة هي تشغيل اختبارات Kotlin الحقيقية والتحقق أنها تعطي نفس النتائج** — هذا لم يحدث بعد (موثَّق صراحة في `09_H_Final_Validation_Report.md` كـ"JVM/Kotlin Verification = PENDING").

## كيفية التشغيل

كل مجلد `phaseX/` مستقل، ويحتوي ملفات `test_*.py` (اختبارات صحة، تُخرِج `PASS`/`FAIL` لكل حالة) و`benchmark*.py` (قياسات أداء **Python فقط، ليست JVM** — كل ملف benchmark يُصرِّح بذلك صراحة في مخرجاته).

```bash
cd verification-suite-python/phaseA
python3 test_correctness.py

cd ../phaseB
python3 test_zones.py
python3 test_wall_scenarios.py
python3 test_memory_bounds.py

# ... وهكذا لكل مجلد phaseC حتى phaseH
```

لا حاجة لأي تثبيت (`pip install`) — كل شيء يعتمد على مكتبة Python القياسية فقط.

## ملخص النتائج (وقت آخر تشغيل كامل)

| المرحلة | عدد الاختبارات | النتيجة |
|---|---|---|
| A | 31 | ✅ 31/31 |
| B | 43 | ✅ 43/43 |
| C | 60 | ✅ 60/60 |
| D | 48 | ✅ 48/48 |
| E | 54 | ✅ 54/54 |
| F | 36 | ✅ 36/36 |
| G | 20 | ✅ 20/20 |
| H | 11 | ✅ 11/11 |
| **الإجمالي** | **303** | ✅ **303/303** |

للتفاصيل الكاملة لكل اختبار، السيناريوهات المغطاة، والأخطاء المُكتشَفة والمُصلَحة، راجع تقرير كل مرحلة في `../docs/audit-and-development-reports/`.
