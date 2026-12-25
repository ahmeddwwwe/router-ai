# راوتري الذكي

إدارة وربط راوترك على شبكة البيت.

## الحالة بصراحة
- محاولة ربط حقيقي واحدة براوتر ZTE ZXHN H168N V3.5 على الشبكة المحلية، بعقد دخول مثبت من fixture منقاة. نجاح الدخول على راوتر حقيقي لسه غير مثبت (G5 مفتوحة).
- تقرير تشخيصي JSON عبر share sheet، والتقاط يدوي مرة واحدة منقى، من غير كلمة مرور أو توكن أو هاش أو كوكي.
- باقة WE: المتبقي يدوي من My WE محليًا، وقياس بايتات واي فاي على الجهاز ده بس بإذن الوصول للاستخدام. لا قراءة حساب WE ولا إجمالي مخمن، وعدّادات الراوتر غايبة لحد دليل التقاط.
- أرقام المثال في شاشة «مثال» معلمة ومش من راوتر حقيقي.
- مفيش مساعد ومفيش حظر أجهزة في النسخة دي.
- APK debug غير مسلّم للنشر.

## البناء والاختبار
- `node tests/run-tests.js`
- `node tests/user-advanced-test.js`
- `bash tests/run-java-tests.sh` — السويت السريع محتاج Android SDK 34 (`android.jar` من `platforms/android-34`) أو متغير `ANDROID_JAR` يشاور عليه؛ من غيره يفشل بـexit 2 ورسالة واضحة، لأنه بيجمّع `RouterBridge` و`DiagnosticFileProvider`.
- `bash tests/run-deep-tests.sh` (deep، منفصل)
- GitHub Actions: job سريع وjob deep إجباري منفصل.
- البناء: `VERSION_CODE=27 VERSION_NAME=2.7.0-debug bash build.sh` (minSdk 24، targetSdk 34، بلا ABI native — Java/WebView).
- الإصدارات الموسومة وCHANGELOG.md في المستودع؛ APK الـdebug من نفس commit الوسم.
