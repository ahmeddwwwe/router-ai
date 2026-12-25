# Fixture عقد دخول ZTE ZXHN H168N V3.5 — منقّاة

- **المصدر:** ما أرسله أحمد في الشات من راوتره الحقيقي أثناء تطوير 1.7–2.0،
  وآخرها fixture 1.9 الكاملة. هذه الملفات إعادة تركيب منقّاة لما ظهر هناك،
  لا ملف التقاط خام: لا كلمة مرور، لا توكن حقيقي، لا كوكيز، لا قيم جلسة.
- **تاريخ الالتقاط/التوثيق:** 2026-12-25.
- **الجهاز/الفيرموير:** ZTE ZXHN H168N V3.5.
- **ما أثبته الالتقاط:**
  - طلب `http://192.168.1.1/` يتحوّل إلى HTTPS على نفس العنوان
    (`https://192.168.1.1:443/`).
  - صفحة الدخول فيها سكريبتات jQuery بمسارات نسبية بلا شرطة مائلة أولى
    (`jquery/jquery-1.7.2.min.js` و`jquery/jquery.validate.min.js`)، وحقول
    `Frm_Username` و`Frm_Password` و`FakePasPassword` (و`IF_LogOff` مخفي).
  - `g_loginToken(xml)`: ‏`xmlObj=$(xml).text()`، وكلمة المرور من
    `$('#Frm_Password').val()`، والصيغة `sha256(Password+xmlObj)` بمكتبة
    js-sha256 (أبجدية hex صغيرة `0123456789abcdef` وعلامتا `JS_SHA256` و`sha224`).
  - الإرسال عبر `webSubmitForm`: تعريفه ينشئ FORM بـ`method='POST'` و
    `action=''` و`id='flogin'` ويعرّضه كـ`this.Form`، و`g_loginToken` يضيف
    `addParameter('Username', …)` و`addParameter('Password', SHA256Password)` و
    `addParameter('action','login')` ثم `LoginFormObj.Form.submit()`؛ والـaction
    الفارغ يُرسل لعنوان الصفحة النهائي نفسه.
  - مسار التوكن: `/function_module/login_module/login_page/logintoken_lua.lua`.
- **بوابة G5 مفتوحة:** لا أثر `login-ok` حقيقي في المستودع؛ أي `login-ok` في الاختبارات نتيجة Mock فقط.
- **ما لم يثبته:** نجاح الدخول فعليًا على الراوتر، وقيمة `FakePasPassword`
  الصحيحة ودورها، وسلوك طبقة Socket على الجهاز. قيمة التوكن في الاختبارات
  (`tok12345`) placeholder اصطناعي، ورد ما بعد الدخول في الاختبارات mock.
- **الملفات:**
  - `zte-zxhn-h168n-v3.5-login.html` — هيكل صفحة الدخول المنقّى (الحقول والسكريبتات).
  - `zte-zxhn-h168n-v3.5-login-scripts.js` — مقتطفات السكريبتات المنقّاة
    (علامات مكتبة js-sha256 فقط، لا المكتبة كاملة).
- `MockRouterTest` يقرأ الملفين من القرص ويتحقق من العقد عليهما، بدل بناء
  HTML داخل كود الاختبار لهذا العقد تحديدًا.
