## 2.8.4-debug (versionCode 37)

- استكشاف ما بعد الدخول يقرأ `<script src>` والـinline scripts والنص الظاهر: مرشحات أسماء ملفات `.lp/.gch/.lua/.html/.htm/.asp/.cgi/.xml/.json` نسبية أو مطلقة وأي string يبدأ بـ`/`، بنفس فلاتر نفس الأصل ومنع query وdenylist وعمق 3. لكل صفحة `linksFound` و`scriptSources` و`literalCandidates` (حتى 40 منقاة) و`rejected[{candidate,reason}]` و`whyNothing`.
- أخطاء `cmapi` تُسجل كدليل `cmapiErrors[{label,location}]` (script أو html) ولا تُعرض كعطل راوتر؛ وصفحة فاضية أو فيها cmapi تُجرَّب مرة واحدة GET بـ`X-Requested-With: XMLHttpRequest` ويُسجل `xhrProbe{status,bytes,elements,changed}` من غير اعتماد على نتيجته.

## 2.8.3-debug (versionCode 36)

- حكم CVE-2021-21735 من build الفيرموير الكامل: EG1T1..4 متأثر، EG1T10+ مصلَّح، EG1T5..9 فجوة دليل (لا مأمّن ولا متأثر)، وغير المطابق/الناقص غير مثبت؛ كارت واضح في بيانات ما بعد الدخول وقسم `security` في التقرير بالمصدر. مسارات `wizard`/`pppoe`/`psk`/`passphrase`/`GetPassword` في denylist الاستكشاف، والتطبيق لا يطلبها أبدًا.
- استكشاف ما بعد الدخول: روابط من HTML الخام (frameset مكتوب من script وسكريبت غير مقفول لا يبتلع الصفحة)، meta refresh، `location=`، وscript literals لمسارات، وبذرة Location من POST 302، وعمق 3؛ لكل صفحة `structure` و`linksFound` و`guessNote`، وforms بـ`hasValue`/`hasPasswordField` بلا قيم. نفس السقوف: 20 صفحة/256KB/15 ثانية/GET فقط.

## 2.8.2-debug (versionCode 35)

- denylist استكشاف ما بعد الدخول بقت مطابقة مقاطع كاملة بحدود `/ _ - .` لا substring: `del` لا تحجب `model`/`device_model`، بينما `del_device` و`delete.html` و`factory-reset` لسه ممنوعة.
- `tests/fixtures/README.md`: G5 مثبت على هاردوير حقيقي ويشاور على `docs/hardware-proof.md` بدل «بوابة مفتوحة».

## 2.8.1-debug (versionCode 34)

- إصلاح التقرير التشخيصي: التنقية على القيم قبل `JSON.stringify` مرة واحدة، وregex يقف عند الفاصلة العربية والترقيم فلا يأكل قفل النص؛ `RouterBridge` لا يعدّل الـpayload (`redactExport` اتشالت)، و`JsonCheck` صارم + `assertNoSecrets` يرفضان فقط بـ`export-json-invalid` قبل الكتابة/المشاركة، وJS يعيد `JSON.parse` قبل الإرسال لJava.
- حقول مركبة `attempt.fields` (اسم/نوع) و`attempt.sentFields` من Java مباشرة، و`fieldNames` منها؛ سجل الراوتر يُمسح بداية كل محاولة وكل مدخل بـ`attemptId` بلا تكرار؛ خطوات بلا توقيت تأخذ وقت الوصول `atSource:"received"` ولا `null`.
- استكشاف ما بعد الدخول أوسع: سقف 20 صفحة/15 ثانية مع `budgetStop` و`queue`، أولوية devices ثم wan ثم dsl ثم wifi، وجرد forms/tablesDetail/links ونص 600 و`looksLike` heuristic بدليل ومعاينة JSON/XML منقاة، و`postLogin` كامل في التصدير.
- إزالة إعادة التشغيل وضبط المصنع من الواجهة و`SENSITIVE_ACTIONS` و`parseCommand` (رد بسبب الإزالة فقط، بلا endpoint مخمن)، وجرد كل عناصر التحكم في `docs/controls-inventory.md`.

## 2.8.0-debug (versionCode 33)

- إصدار الفيرموير الكامل من صفحات ما بعد الدخول (نمط build أو سطر مسمّى) مع المصدر والدليل، أو فارغ مع المسارات المفحوصة.
- جرد صفحات ما بعد الدخول في الشاشة والتقرير (`postLogin`: pagesFetched/pagesSkipped بأسباب، path/status/bytes/title/جداول/نص منقى)، والقيم غير المستخرجة «غير متاح» بسبب.
- الإثبات على الهاردوير موثق في `docs/hardware-proof.md` (G5 بدليل حقيقي 2026-12-25).
- القيود الأمنية للاستكشاف: GET فقط، BFS عمق 2، نفس الأصل، ممنوع query والمسارات الخطرة، سقف 12 صفحة/256KB/8 ثواني تتابعي.
- `IF_LogOff` علامة جلسة، وعلامات الحكم بأنواع وأماكن وعينة منقاة في التقرير؛ logout جوه script لوحده مش علامة.

## 2.7.5-debug (versionCode 32)

- التوكن: أي عنصر جذري نصه بشكل توكن (أرقام أو `[A-Za-z0-9_-]{4,128}`) مقبول، وعنصر ابن `g_logintoken`/`logintoken` أولًا؛ `ajax_response_xml_root` تأكيد إضافي مش شرط. رفض الفاضي/الأقواس/الأطول من 512/غير الشكل.
- DeepTest على العقد الجديد: happy بجذر `<root>` أرقام، وحالة child token، وخطأ بشكل غير توكن؛ وصفحة الـfixture تُنزع منها كل سكريبتات src الخارجية قبل إضافة سكريبتات الاختبار حتى لا يفشل جلب jquery في CI فيوقف الإرسال.

## 2.7.4-debug (versionCode 31)

- سجل تحركات محلي ring buffer آخر 500 سطر مع عدد المحذوف، داخل التقرير التشخيصي فقط وبلا أسرار أو قيم حقول.

# Changelog

## 2.7.3-debug (versionCode 30)
- التوكن: XML root.text لـajax_response_xml_root فقط؛ غير XML أرقام/فواصل أو أول عدد صحيح غير غامض، fail-closed.
- إرسال _sessionTOKEN المستخرج من _sessionTmpToken مع action=login.
- verdict: login_err_msg/wrong/invalid = فشل؛ فورم بلا خطأ = unknown-session؛ نجاح بلا فورم + logout وكلمتين بنيويتين.
- تشخيص بعد محاولة غير ناجحة: أول 300 حرف منقاة ووجود نص خطأ صريح؛ الالتقاط يقرا firmware build الكامل لو ظاهر.

## 2.7.2-debug (versionCode 29)
- إصلاح التوكن: قيمته نص رد التوكن كله (`$(xml).text()`) لا عنصر XML، مع fail-closed للفاضي/الأقواس/الأطول من 512/سطرين مختلفين.
- الالتقاط: تفاصيل طلب التوكن (status وContent-Type وحجم ومسار نهائي وأسماء كوكيز ومعاينة منقاة).
- fixture من التقاط حقيقي من راوتر أحمد 2026-12-25 (ZXHN H168N V3.5)، وإلغاء إعادة التركيب كمصدر.

## 2.7.0-debug (غير مسلّم)
- حذف أرقام الداشبورد التجريبية لشاشة مثال معلمة، حذف المساعد والحظر، باقة WE أمينة.

## 2.6.0 (debug, غير مسلّم)
- تقرير تشخيصي JSON عبر share sheet من غير أسرار.
- التقاط يدوي مرة واحدة منقى (HTML وسكريبتات وتوكن بلا قيمة).
- باقة غير متاحة بلا مصدر موثق + إدخال متبقي يدوي محلي.
- حظر معطّل لحد جلسة حقيقية وجهاز معروف.
- مساعد محلي من غير مفتاح API.
- GitHub Actions: سريع + deep إجباري منفصل.

## 2.4.0
- بطاقة الربط أولًا وتحذير جهاز غريب مضغوط.
