# جرد صفحات فيرموير ZXHN H168N V3.5 — مصدر لكل سطر

الجهاز: ZXHN H168N V3.5، build `V3.5.0_EG1T2_TE` (WE).
القاعدة: كل سطر هنا وراه مصدر مذكور بالمسار والسطر. أي صفحة أو حقل مش في
الجدول بيبقى **غير متاح**، والتطبيق بيعرضه «غير متاح» ومش بيخمّنه.

الحالة في عمود «على جهازه» معناها واحد من تلاتة:

- **مثبت** — الطلب رجع 200 من راوتره نفسه في تقرير تشخيصي حقيقي.
- **404 على جهازه** — الطلب رجع 404 من راوتره.
- **منشور فقط** — المصدر بيقولها، وما اتجربتش على جهازه.

## المصادر

- **S1** — تحليل فيرموير H168N V3.5 (zeyadazima، killzte):
  <https://zeyadazima.com/iot%20exploitation/killzte/>
  (بيسمّي صفحات `common_page/*_lua.lua` بأسمائها، منها
  `Localnet_WlanBasicAd_WLANSSIDConf_lua.lua` و`..._EncryOption_lua.lua`،
  وبيوري مسار الملف داخل الفيرموير `basefilesystem/luapages/html//common_page/`).
- **S2** — عميل ZTE لراوترات Telecom Egypt (H168N **V3.1**، مش V3.5):
  <https://github.com/Ahmedfahmy8308/ZTE> —
  `app/H168n_toolkit/zte_toolkit/client.py`.
  بيوثّق: `logintoken_lua.lua`، و`getpage.lua?pid=1002&nextpage=Localnet_LanMgrIpv4_DHCPBasicCfg_t.lp`،
  وعقد الدخول بتاع V3.1 (TLS 1.0، و`sha256(password+salt)`، وحقول
  `action/Username/Password/Frm_Logintoken/UserRandomNum/_sessionTOKEN`).
  **عقد الدخول ده مش عقد V3.5**، فمش دليل على راوتره.
- **S3** — استغلال منشور لـH168N:
  <https://github.com/TasosY2K/zte-router-0day-rce> —
  `exploit/ZXHN-H168N/zte-zxhn-h168n-rce.py`.
  بيوثّق: `getpage.lua?pid=101&nextpage=ManagDiag_UsrCfgMgr_t.lp` (سطر 52)،
  `pid=123` مع `Menu3Location=0` (سطور 238، 259)، و`logout()` (سطر 15-25)،
  وLFI في `nextpage` (سطر 291: `nextpage=..%2f..%2f…%2fvar%2fuserlog.txt`).
- **S4** — عميل قراءة إحصائيات DSL لـZTE:
  <https://github.com/Ebenhoeh80/zte-h186> —
  `docs/en/Protocol.md` (تسلسل الطلبات) و`docs/REFERENCE_SPEC.md` §3.9 (شكل الرد)
  و§3.10 (الخروج من الجلسة)؛ و<https://github.com/unfokus/zte_vdsl_exporter> —
  `zte_exporter.py` (`parse_instance`، وقائمة حقول DSL وLAN).
- **S5** — userscript إحصائيات ZTE (الموديل مش مؤكد):
  <https://github.com/ucxn/ZTE-Stat_Max> — `new.user.js`.
  مصدره الوحيد لصفحتين: `Internet_WANInfo_lua.lua` (pid=1005، `OBJ_TOTALSPEED_ID`)
  و`Basic_clients_lua.lua` (pid=1005، `OBJ_CLIENTS_ID`)، وشكل الحقول
  `<ParaName>…</ParaName><ParaValue>…</ParaValue>` جوه `<Instance>`.

## عقد التنقّل

```
GET /getpage.lua?pid=<رقم>&nextpage=<Page>[_t].lp[&Menu3Location=<0-99>]
```

| البند | الدليل |
|---|---|
| `getpage.lua` هو نقطة التنقّل الوحيدة، وبياخد `pid` و`nextpage` | S3 سطور 52، 238، 259، 290؛ S4 `docs/en/Protocol.md` خطوة 4 |
| `pid` بيتغيّر حسب الصفحة: 101 و123 و1002 | S3 (101، 123)؛ S2 وS4 (1002، 123) |
| `Menu3Location` اختياري وبيظهر في روابط الفيرموير نفسه | S3 سطر 238 |
| بيانات الصفحة بتتجاب من `common_page/<name>_lua.lua` | S1 (مسار الملف داخل الفيرموير)؛ S4 `Protocol.md` خطوة 5 |
| لازم تفتح صفحة الحالة الأول، وبعدها تطلب `common_page` بنفس الجلسة وبنفس الصفحة كـReferer | S4 `docs/en/Protocol.md`: «Loading the status page between login and the data request is required» |
| `nextpage` معرّض لـLFI في الفيرموير ده | S3 سطر 291 |
| مسارات `.lp` عريانة (من غير `getpage.lua`) بترجع 404 على جهازه | تقرير 2.8.8: 48 مسار 404 بحجم 970 بايت |

## شكل الرد

| الشكل | الدليل |
|---|---|
| عناصر عادية: كل عنصر نصه مش فاضي = `اسم → نص` | S4 `REFERENCE_SPEC.md` §3.9 |
| سجلات `<Instance>` جواها `<ParaName>` و`<ParaValue>` بالتناوب | S4 §3.9 («Each Instance contributes ParaName -> ParaValue pairs»)، وS4 `zte_exporter.py` `parse_instance`، وS5 `new.user.js` سطور 334-339 |
| التكرار: القيمة الأخيرة بتغلب في عميل S4 | S4 §3.9 (F-12) |
| الجذر `<ajax_response_xml_root>` | S2 (`re.search` على نفس الجذر)؛ S4 §3.9 |

## الجلسة والخروج

| البند | الدليل | الحالة على جهازه |
|---|---|---|
| الراوتر بيدي **جلسة أدمن واحدة** | S4 `REFERENCE_SPEC.md` §3.10: «Free the modem's single admin session» | غير مثبت |
| الخروج: `POST /` بحقول `IF_LogOff=1` و`IF_LanguageSwitch=` | S4 §3.10؛ S3 `logout()` | غير مثبت — التطبيق ما بيبعتش خروج |
| التطبيق بيبعت `IF_LogOff` جوه نموذج الدخول نفسه | كود التطبيق: `RouterCore.Session` بيقرا الحقول من النموذج | مثبت في الكود، مش مثبت على الراوتر |

## الصفحات

| الصفحة | اللي بترجعه | قراءة/تغيير | المصدر | على جهازه |
|---|---|---|---|---|
| `Internet_AdminInternetStatus_DSL_t.lp` (pid 1002) | صفحة حالة DSL | قراءة | S4 `Protocol.md` خطوة 4 | **مثبت** (200) |
| `common_page/internet_dsl_interface_lua.lua` | XML فيه `OBJ_DSLINTERFACE_ID` | قراءة | S4 `Protocol.md` خطوة 5، `zte_exporter.py` | **مثبت** (200) |
| `Localnet_LocalnetStatusAd_t.lp` (pid 123) | صفحة حالة LAN | قراءة | S4 `zte_exporter.py` | **مثبت** (200) |
| `common_page/lanStatus_lua.lua` | XML فيه `OBJ_ETH_ID` | قراءة | S4 `zte_exporter.py` | **مثبت** (200) |
| `Localnet_LanMgrIpv4_DHCPBasicCfg_t.lp` (pid 1002) | إعدادات DHCP | قراءة/تغيير | S2 `get_lan_dhcp_info` | منشور فقط |
| `ManagDiag_UsrCfgMgr_t.lp` (pid 101) | تنزيل ملف الإعدادات (POST multipart) | قراءة | S3 سطر 52 | منشور فقط |
| `ManagDiag_LogManag_t.lp` (pid 123، `Menu3Location=0`) + `common_page/ManagDiag_LogManag_lua.lua` | سجل الراوتر؛ POST على نفس المسار بيغيّر المستوى/يمسح | قراءة + تغيير | S3 سطور 230-250 | منشور فقط |
| `ManagDiag_AccountManag_t.lp` (pid 123) + `common_page/accountManag_lua.lua` | إدارة الحساب؛ POST بيغيّر اسم/باسورد | قراءة + تغيير | S3 سطور 255-270 | منشور فقط |
| `ManagDiag_StatusManag_t.lp` (pid 123) | صفحة حالة عامة | قراءة | S3 سطر 290 | منشور فقط |
| `Localnet_WlanBasicAd_WLANSSIDConf_lua.lua` | إعداد SSID | تغيير | S1 | منشور فقط |
| `Localnet_WlanBasicAd_WLANSSIDConf_EncryOption_lua.lua` | إعداد التشفير | تغيير | S1 | منشور فقط |
| `Basic_clients_lua.lua` (pid 1005) | `OBJ_CLIENTS_ID` — قائمة المتصلين | قراءة | S5 سطر 138 | **404 على جهازه** |
| `Internet_WANInfo_lua.lua` (pid 1005) | `OBJ_TOTALSPEED_ID` — سرعات WAN | قراءة | S5 سطر 135 | **404 على جهازه** |
| `Internet_Dsl_t.lp` | صفحة DSL بديلة | قراءة | — (اسم من جرد التطبيق) | **404 على جهازه** |
| `Localnet_WlanBasicAd_t.lp` | صفحة الواي فاي | قراءة | — | **404 على جهازه** |
| `ManagDiag_DeviceManag_t.lp` | إدارة الجهاز (إعادة تشغيل) | تغيير | مرفوض في التطبيق | **404 على جهازه** |

## الحقول

| الحقل | الدليل | الحالة |
|---|---|---|
| حقول `OBJ_DSLINTERFACE_ID`: `Downstream_current_rate`, `Upstream_current_rate`, `Downstream_max_rate`, `Upstream_max_rate`, `Downstream_noise_margin`, `Upstream_noise_margin`, `Downstream_attenuation`, `Upstream_attenuation`, `CurrentProfile`, `Showtime_start`, `Fec_errors`, `DownCrc_errors`, `UpCrc_errors`, `Upstream_power`, `Downstream_power`, `DownInterleaveDelay`, `UpInterleaveDelay`, `Link_retrain`, `UpstreamInp`, `DownstreamInp`, `Status`, `_InstID` | S4 `zte_exporter.py` `dsl_metric_names` | **منشور فقط** — ما ظهرش ولا حقل على جهازه لسه |
| حقول `OBJ_ETH_ID`: `Status`, `LinkSpeed`, `BytesSent`, `BytesReceived`, `_InstID` | S4 `zte_exporter.py` `lan_metric_names` | **منشور فقط** |
| حقول `OBJ_CLIENTS_ID`: `MACAddress`, `IPAddress`, `HostName`, `AliasName`, `Interface`, `OnlineTime`, `OnlineTimes`, `LeaseTime`, `UploadSpeed`, `DownloadSpeed`, `BytesSend`, `BytesReceived`, `Rssi`, `DevName`, `DevMeshType`, `ParentDeviceMac`, `ParentDeviceName` | S5 سطور 334-338 | **غير متاح** — الصفحة نفسها 404 على جهازه |
| حقول `OBJ_TOTALSPEED_ID`: `TotalUpRate`, `TotalDownRate`, `DualWANEnable`, `WANUpRate`, `WANDownRate` | S5 سطور 135، 335 | **غير متاح** — الصفحة 404 |
| حقول `OBJ_HOME_BASICINFO_ID` | S5 سطر 388 | **غير متاح** — الصفحة مش في أي مصدر |

## غير متاح (مش هنخمنه)

- **صفحة الأجهزة المتصلة على فيرموير V3.5**: الصفحة الوحيدة اللي في مصدر
  (`Basic_clients_lua.lua`) بترجع 404 على جهازه. أي اسم تاني زي
  `Localnet_DeviceList…` تخمين.
- **صفحة WAN/الإنترنت وحالة الاتصال**: نفس الحكاية، `Internet_WANInfo_lua.lua` 404.
- **أي حقل جوه `OBJ_DSLINTERFACE_ID` أو `OBJ_ETH_ID`**: الصفحتين مثبتين على
  جهازه، لكن ما فيش تقرير لسه ورّى حقل واحد جواهم (2.8.8 رجّع
  `found:true` مع `fields:{}`). الحقول اللي فوق منشورة، ومش مثبتة على V3.5.
- **قيم من الراوتر** (سرعات، أجهزة، استهلاك، أسماء): مصدرها جهازه بس.
- **أي endpoint كتابة**: التطبيق ما بيبعتش أي طلب تغيير، وكل مسارات
  الكتابة فوق منشورة على موديلات/إصدارات تانية وما اتجربتش على V3.5.
