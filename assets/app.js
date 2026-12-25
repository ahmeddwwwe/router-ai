"use strict";
/* راوتر الذكي — Demo build.
   Pure logic first (unit-testable in Node), browser UI after.
   No network calls are made anywhere in this build.
   Secrets policy: API keys and passwords live in memory for the session
   only. They are never written to localStorage (see serializeState). */

/* ============================ Pure logic ============================ */

function isNum(v) { return typeof v === "number" && Number.isFinite(v); }
function clamp(v, lo, hi) { return Math.min(hi, Math.max(lo, v)); }
function round2(v) { return Math.round(v * 100) / 100; }

/* Eastern-Arabic (٠-٩) and Persian (۰-۹) digits + Arabic decimal separator. */
function westernDigits(text) {
  return String(text == null ? "" : text)
    .replace(/[٠-٩]/g, (c) => String(c.charCodeAt(0) - 0x0660))
    .replace(/[۰-۹]/g, (c) => String(c.charCodeAt(0) - 0x06F0))
    .replace(/٫/g, ".").replace(/٬/g, "");
}

/* Strict numeric coercion for form/assistant input.
   Empty string, null, booleans and objects are NOT numbers here —
   Number("") === 0 silently accepting a blank field was a real bug. */
function coerceNumber(v) {
  if (isNum(v)) return v;
  if (typeof v !== "string") return NaN;
  const s = westernDigits(v).trim().replace(",", ".");
  if (!s || !/^[+-]?(\d+(\.\d+)?|\.\d+)$/.test(s)) return NaN;
  return Number(s);
}

function quotaForecast(input) {
  if (!input || typeof input !== "object" || Array.isArray(input))
    return { ok: false, error: "بيانات الباقة ناقصة" };
  const total = input.totalGB, used = input.usedGB;
  const daysElapsed = input.daysElapsed, cycleDays = input.cycleDays;
  if (!isNum(total) || total <= 0) return { ok: false, error: "حجم الباقة لازم يكون أكبر من صفر" };
  if (!isNum(used) || used < 0) return { ok: false, error: "الاستهلاك لا يمكن أن يكون سالبًا" };
  if (!Number.isInteger(cycleDays) || cycleDays < 1 || cycleDays > 366)
    return { ok: false, error: "مدة الدورة لازم تكون عدد أيام صحيح بين 1 و366" };
  if (!isNum(daysElapsed) || daysElapsed < 0) return { ok: false, error: "أيام منقضية غير صالحة" };
  if (daysElapsed > cycleDays)
    return { ok: false, error: "الأيام المنقضية أكبر من مدة الدورة؛ راجع تاريخ التجديد" };
  const remaining = Math.max(0, total - used);
  const percentUsed = clamp((used / total) * 100, 0, 999);

  /* Daily series: if supplied it must be entirely sane. A corrupt series
     (negatives, NaN, strings, or all-zero while used>0) must never produce
     an optimistic willLast — we fall back to the elapsed average for the
     displayed number but refuse to promise the quota will last. */
  let avgDaily, dailyDataValid = true;
  if (input.dailyUsage != null) {
    const d = input.dailyUsage;
    if (!Array.isArray(d) || d.some((x) => !isNum(x) || x < 0 || x > 100000) ||
        (d.length > 0 && d.every((x) => x === 0) && used > 0)) {
      dailyDataValid = false;
    }
    if (dailyDataValid && d.length) avgDaily = d.reduce((a, b) => a + b, 0) / d.length;
  }
  if (avgDaily == null) avgDaily = daysElapsed > 0 ? used / daysElapsed : 0;

  const daysLeftInCycle = cycleDays - daysElapsed;
  const daysUntilEmpty = avgDaily > 0 ? remaining / avgDaily : Infinity;
  const willLast = dailyDataValid && daysUntilEmpty >= daysLeftInCycle;
  /* Alert level respects proximity to renewal: 95% used with renewal
     tomorrow and enough left for that day is not "critical". */
  let alertLevel = "ok";
  if (remaining <= 0) alertLevel = "empty";
  else if (!willLast && daysUntilEmpty <= 2) alertLevel = "critical";
  else if (!dailyDataValid) alertLevel = "warn";
  else if (!willLast) alertLevel = "warn";
  else if (percentUsed >= 90 && daysLeftInCycle > 3) alertLevel = "warn";
  else if (percentUsed >= 75 && daysLeftInCycle > 7) alertLevel = "warn";
  return {
    ok: true, totalGB: total, usedGB: used, remainingGB: round2(remaining),
    percentUsed: round2(percentUsed), avgDailyGB: Math.round(avgDaily * 1000) / 1000,
    daysLeftInCycle, daysUntilEmpty: daysUntilEmpty === Infinity ? null : round2(daysUntilEmpty),
    willLast, alertLevel, dailyDataValid
  };
}

function deviceQuotaStatus(device) {
  if (!device || typeof device !== "object" || !isNum(device.usedGB) || device.usedGB < 0)
    return { ok: false, error: "بيانات جهاز غير صالحة" };
  const quota = device.quotaGB;
  /* Only an explicit 0 / null / undefined means "no limit". A corrupt quota
     (negative, NaN, string, Infinity) is an error, never silently unlimited. */
  if (quota === 0 || quota === null || quota === undefined)
    return { ok: true, status: "unlimited", percent: null, remainingGB: null };
  if (!isNum(quota) || quota < 0) return { ok: false, error: "حد استهلاك الجهاز غير صالح" };
  const percent = (device.usedGB / quota) * 100;
  const status = percent >= 100 ? "exceeded" : percent >= 85 ? "warn" : "ok";
  return { ok: true, status, percent: round2(percent), remainingGB: round2(Math.max(0, quota - device.usedGB)) };
}

const MODES = {
  normal: { label: "عادي", capMbps: null, factor: 1 },
  study:  { label: "مذاكرة", capMbps: 10, factor: 0.5 },
  night:  { label: "نوم", capMbps: 2, factor: 0.15 },
  game:   { label: "لعب", capMbps: null, factor: 1, prioritize: true },
  save:   { label: "توفير باقة", capMbps: 5, factor: 0.3 }
};
/* Mode effect is real and visible: factor scales a device's own limit
   (and its estimated live rate), cap is a hard ceiling, and game mode
   prioritizes the primary device instead of capping anything. */
function effectiveSpeedLimit(device, modeKey) {
  const mode = MODES[modeKey] || MODES.normal;
  const own = device && isNum(device.speedLimitMbps) && device.speedLimitMbps > 0
    ? device.speedLimitMbps : null;
  let eff = own;
  if (own != null && mode.factor < 1) eff = round2(own * mode.factor);
  if (mode.capMbps != null) eff = eff == null ? mode.capMbps : Math.min(eff, mode.capMbps);
  return eff;
}
function modeEffect(device, modeKey, primaryDeviceId) {
  const mode = MODES[modeKey] || MODES.normal;
  const live = device && isNum(device.liveMbps) && device.liveMbps >= 0 ? device.liveMbps : 0;
  const eff = effectiveSpeedLimit(device, modeKey);
  let estimatedLiveMbps = round2(live * mode.factor);
  if (eff != null) estimatedLiveMbps = Math.min(estimatedLiveMbps, eff);
  return {
    mode: MODES[modeKey] ? modeKey : "normal", label: mode.label,
    capMbps: mode.capMbps, factor: mode.factor,
    prioritize: !!mode.prioritize,
    isPrioritized: !!mode.prioritize && !!device && device.id === primaryDeviceId,
    effectiveLimitMbps: eff, estimatedLiveMbps
  };
}

/* Schedule semantics (decided + documented):
   - days: unique integers 0..6 (0=Sunday); startMin/endMin integers 0..1439.
   - endMin > startMin: same-day window [start, end).
   - endMin < startMin: crosses midnight; the window belongs to the listed
     start day and continues into the next day until endMin.
   - startMin === endMin: INVALID / never active. It used to mean "full day",
     which could silently cut a device for 24h from one typo; validation
     rejects it and scheduleActive returns false. Use 00:00→23:59 for ~full day. */
function validateScheduleInput(s) {
  if (!s || typeof s !== "object" || Array.isArray(s)) return { ok: false, error: "بيانات الموعد ناقصة" };
  if (!Array.isArray(s.days) || !s.days.length ||
      !s.days.every((d) => Number.isInteger(d) && d >= 0 && d <= 6) ||
      new Set(s.days).size !== s.days.length)
    return { ok: false, error: "اختر أيامًا صحيحة بدون تكرار" };
  if (!Number.isInteger(s.startMin) || s.startMin < 0 || s.startMin > 1439)
    return { ok: false, error: "وقت بداية غير صالح" };
  if (!Number.isInteger(s.endMin) || s.endMin < 0 || s.endMin > 1439)
    return { ok: false, error: "وقت نهاية غير صالح" };
  if (s.startMin === s.endMin)
    return { ok: false, error: "وقت البداية والنهاية متطابقان؛ الموعد كده غير محدد. اختر نهاية مختلفة" };
  if (s.enabled != null && typeof s.enabled !== "boolean")
    return { ok: false, error: "حالة تفعيل الموعد غير صالحة" };
  if (s.target != null && (typeof s.target !== "string" || !s.target))
    return { ok: false, error: "هدف الموعد غير صالح" };
  if (s.label != null && (typeof s.label !== "string" || s.label.length > 120))
    return { ok: false, error: "وصف الموعد غير صالح" };
  return { ok: true };
}
function scheduleActive(schedule, date) {
  if (!validateScheduleInput(schedule).ok) return false;
  if (schedule.enabled === false) return false;
  const d = date instanceof Date ? date : new Date(date);
  if (isNaN(d.getTime())) return false;
  const day = d.getDay();
  const mins = d.getHours() * 60 + d.getMinutes();
  const { startMin, endMin } = schedule;
  if (endMin > startMin)
    return schedule.days.includes(day) && mins >= startMin && mins < endMin;
  const prevDay = (day + 6) % 7;
  return (schedule.days.includes(day) && mins >= startMin) ||
         (schedule.days.includes(prevDay) && mins < endMin);
}
function activeSchedulesFor(schedules, deviceId, date) {
  if (!Array.isArray(schedules)) return [];
  return schedules.filter((s) => s && (s.target === "all" || s.target === deviceId) &&
    scheduleActive(s, date || new Date()));
}

function normalizeArabic(text) {
  return westernDigits(text)
    .replace(/[\u064B-\u0652\u0640]/g, "")
    .replace(/[إأآ]/g, "ا").replace(/ة/g, "ه").replace(/ى/g, "ي")
    .replace(/ؤ/g, "و").replace(/ئ/g, "ي")
    .replace(/\s+/g, " ").trim().toLowerCase();
}

const SENSITIVE_ACTIONS = new Set([
  "block_device", "change_wifi_password", "cut_all",
  "change_dns", "change_pppoe", "change_wifi_name"
]);
function requiresConfirmation(action) { return SENSITIVE_ACTIONS.has(action); }

function findDeviceByName(devices, text) {
  const t = normalizeArabic(text);
  if (!Array.isArray(devices) || !t) return null;
  let best = null;
  for (const dev of devices) {
    const name = normalizeArabic(dev && dev.name);
    if (name && t.includes(name) && (!best || name.length > normalizeArabic(best.name).length)) best = dev;
  }
  return best;
}
function findDevicesByName(devices, text) {
  const t = normalizeArabic(text);
  if (!Array.isArray(devices) || !t) return [];
  return devices.filter((dev) => {
    const name = normalizeArabic(dev && dev.name);
    return name && t.includes(name);
  });
}

/* ---------- Assistant command parsing ----------
   Guards, in order:
   1. pending follow-up (needsValue / needsDevice) consumes the reply.
   2. negation ("لا تحظر…", "مش عايز تقطع…") never executes.
   3. how/why/if questions about an action never execute it.
   4. turning a mode/guest OFF is checked before turning it ON.
   5. no single-word triggers: "نوم" or "لعب" alone is not a command.
   6. several distinct intents in one sentence => ambiguous, ask. */
const MODE_PATTERNS = [
  ["study", /(وضع|شغل|فعل|شغلي|فعلي|حط|خلي).{0,12}(المذاكره|مذاكره)|(المذاكره|مذاكره).{0,8}(وضع)/],
  ["night", /(وضع|شغل|فعل|شغلي|فعلي|حط|خلي).{0,12}(النوم|نوم)/],
  ["game", /(وضع|شغل|فعل|شغلي|فعلي|حط|خلي).{0,12}(اللعب|لعب|الجيمينج|جيمينج|القيمنق)/],
  ["save", /(وضع|شغل|فعل|شغلي|فعلي).{0,12}(التوفير|توفير)|وفر الباقه|وفري الباقه/]
];
const DNS_PROVIDERS = [
  ["cloudflare-family", /كلاود ?فلير|cloudflare/],
  ["opendns-family", /اوبن ?دي ?ان ?اس|opendns/],
  ["google", /جوجل|google/],
  ["isp", /مزود الخدمه|الافتراضي|بتاع الشركه|isp/]
];
function detectIntents(text, device) {
  const intents = [];
  const add = (a) => { if (!intents.includes(a)) intents.push(a); };
  if (/(غير|بدل|عدل).{0,16}(باسورد|كلمه المرور|كلمه السر)/.test(text)) add("change_wifi_password");
  if (/(غير|بدل|عدل).{0,16}اسم (الشبكه|الواي فاي)/.test(text)) add("change_wifi_name");
  if (/(غير|بدل|عدل|حط).{0,16}(dns|دي ان اس)/i.test(text)) add("change_dns");
  if (/(اقطع|قطعت|افصل|فصلت|اقفل|قفلت).{0,14}(النت )?(عن الكل|عن الجميع|عن كل الاجهزه|كله|الكل)/.test(text)) add("cut_all");
  if (/(احظر|تحظر|امنع|تمنع|بلوك|اقطع النت عن|تقطع النت عن|افصل النت عن)/.test(text) && device) add("block_device");
  if (/(الغي الحظر|تلغي الحظر|فك الحظر|تفك الحظر|متفكش الحظر|متلغيش الحظر|اسمح|رجع النت|شغل النت ل)/.test(text) && device) add("unblock_device");
  if (/(قلل|حدد|خلي|اجعل|زود|ارفع).{0,16}(سرعه|السرعه)/.test(text) && device) add("set_speed_limit");
  for (const [mode, re] of MODE_PATTERNS) if (re.test(text)) add("set_mode:" + mode);
  if (/(شبكه الضيوف|شبكه ضيوف)/.test(text)) add("guest");
  return intents;
}

function parseCommand(rawText, devices, pending) {
  const text = normalizeArabic(rawText);
  if (!text) return { action: "unknown", reason: "empty" };
  const device = findDeviceByName(devices, text);
  const numMatch = text.match(/(-?\d+(?:\.\d+)?)/);
  const num = numMatch ? parseFloat(numMatch[1]) : null;

  /* 1) Pending follow-up: the reply completes (or cancels) the last ask. */
  if (pending && (pending.needsValue || pending.needsDevice)) {
    if (/^(الغي|إلغاء|خلاص|سيبك|بلاش|وقف)$/.test(text) || /(الغي الامر|انس الموضوع)/.test(text))
      return { action: "cancelled", pendingAction: pending.action };
    if (pending.needsValue) {
      if (pending.action === "set_speed_limit") {
        if (num == null) return Object.assign({}, pending, { reason: "still_needs_value" });
        const v = validateSpeedInput(num);
        if (!v.ok) return Object.assign({}, pending, { reason: "invalid_value", error: v.error });
        return { action: "set_speed_limit", deviceId: pending.deviceId,
          deviceName: pending.deviceName, valueMbps: v.value };
      }
      if (pending.action === "change_wifi_name") {
        const name = String(rawText).trim();
        if (name.length < 1 || name.length > 32)
          return Object.assign({}, pending, { reason: "invalid_value", error: "اسم الشبكة من 1 لـ32 حرف" });
        return { action: "change_wifi_name", newName: name };
      }
      if (pending.action === "change_dns") {
        for (const [key, re] of DNS_PROVIDERS) if (re.test(text))
          return { action: "change_dns", provider: key };
        return Object.assign({}, pending, { reason: "still_needs_value" });
      }
    }
    if (pending.needsDevice) {
      const devs = findDevicesByName(devices, text);
      if (devs.length > 1) return { action: "ambiguous", reason: "multiple_devices",
        candidates: devs.map((d) => d.name) };
      if (devs.length === 1) {
        const d = devs[0];
        const value = num != null ? num : pending.valueMbps;
        if (value == null)
          return { action: pending.action, deviceId: d.id, deviceName: d.name,
            valueMbps: null, needsValue: true };
        const v = validateSpeedInput(value);
        if (!v.ok) return { action: pending.action, deviceId: d.id, deviceName: d.name,
          valueMbps: null, needsValue: true, error: v.error };
        return { action: pending.action, deviceId: d.id, deviceName: d.name, valueMbps: v.value };
      }
      return Object.assign({}, pending, { reason: "still_needs_device" });
    }
  }

  /* 2) Negation guard. "غير باسورد" is a change verb, not negation;
        "الغي الحظر" is an unblock, handled below, not a negation. */
  const negated = /(^|\s)(لا|مش|مات|مت|اوعي|بلاش)\s/.test(text) ||
    /(مش عايز|مش عاوز|ما تعملش|متعملش|متحظرش|متفكش|متلغيش|متقطعش|متقفلش|لا تحظر|لا تقطع|لا تقفل|لا تغير)/.test(text);
  const intents = detectIntents(text, device);
  if (negated && intents.length && !(/(الغي|تلغي|فك|تفك) الحظر/.test(text) && !/(لا|مش|ما|مت|بلاش|اوعي)\s*(تلغي|تفك|تسمح|ترجع)/.test(text)))
    return { action: "negated", reason: "negation_guard", candidates: intents };

  /* 3) Interrogative guard: asking how/if is not asking to do it.
        Plain information questions (quota, who is connected, why slow,
        a device's speed) are queries and pass through below. */
  const askingHow = /^(ازاي|كيف|هل|ماذا|ايه اللي|لو |ينفع|ممكن اعرف)/.test(text) ||
    /(هيحصل ايه|يحصل ايه|ايه اللي هيحصل)/.test(text);
  if (askingHow && intents.length)
    return { action: "question", reason: "interrogative_guard", candidates: intents };

  /* 6) Ambiguity: two different device targets, or several intents. */
  const namedDevices = findDevicesByName(devices, text);
  if (namedDevices.length > 1 && /(احظر|اقطع|افصل|قلل|حدد|امنع)/.test(text))
    return { action: "ambiguous", reason: "multiple_devices",
      candidates: namedDevices.map((d) => d.name) };
  if (intents.length > 1)
    return { action: "ambiguous", reason: "multiple_intents", candidates: intents };

  // Removed controls: recognised only to explain the removal. No
  // reboot/factory action exists in SENSITIVE_ACTIONS or executeCommand,
  // and no router write endpoint is guessed or called.
  if (/ضبط المصنع|فاكتوري ريسيت|تصفير الراوتر/.test(text))
    return { action: "removed_control", control: "factory_reset" };
  if (/(اعاده تشغيل|رستر|رستارت|ريستارت|شغل الراوتر من جديد|اطفي وشغل)/.test(text) &&
      /(الراوتر|النت|الجهاز)/.test(text))
    return { action: "removed_control", control: "reboot" };
  if (/(غير|بدل|عدل).{0,16}(باسورد|كلمه المرور|كلمه السر).{0,16}(واي فاي|الشبكه|الراوتر)?/.test(text) &&
      /(باسورد|كلمه)/.test(text)) return { action: "change_wifi_password" };
  if (/(غير|بدل|عدل).{0,16}اسم (الشبكه|الواي فاي)/.test(text)) {
    const m = String(rawText).match(/(?:^|\s)(?:لـ|الى|إلى)\s*(\S.{0,31})$/) || String(rawText).match(/\sل\s+(\S.{0,31})$/);
    const candidate = m ? m[1].trim() : "";
    /* Reject capturing the command's own tail ("الشبكة" etc.) as the name. */
    if (candidate && !/^(الشبكه|الواي فاي|اسم)$/.test(normalizeArabic(candidate)) &&
        normalizeArabic(candidate) !== text)
      return { action: "change_wifi_name", newName: candidate };
    return { action: "change_wifi_name", newName: null, needsValue: true };
  }
  if (/(غير|بدل|عدل|حط).{0,16}(dns|دي ان اس)/i.test(text)) {
    for (const [key, re] of DNS_PROVIDERS) if (re.test(text))
      return { action: "change_dns", provider: key };
    return { action: "change_dns", provider: null, needsValue: true };
  }
  if (/(اقطع|افصل|اقفل).{0,14}(النت )?(عن الكل|عن الجميع|عن كل الاجهزه|كله|الكل)/.test(text))
    return { action: "cut_all" };

  /* 4) OFF before ON for modes and guest network. */
  if (/(اطفي|اقفل|الغي|عطل|وقف).{0,14}(وضع|المذاكره|النوم|اللعب|التوفير)/.test(text) ||
      /(الوضع العادي|رجع الوضع|رجعي الوضع)/.test(text))
    return { action: "set_mode", mode: "normal" };
  if (/(شبكه الضيوف|شبكه ضيوف)/.test(text)) {
    if (/(اقفل|اطفي|عطل|وقف|الغي)/.test(text)) return { action: "guest_off" };
    if (/(شغل|فعل|افتح|شغلي|فعلي)/.test(text)) return { action: "guest_on" };
    return { action: "unknown", reason: "guest_needs_verb" };
  }

  if (/(الغي الحظر|تلغي الحظر|فك الحظر|تفك الحظر|متفكش الحظر|متلغيش الحظر|اسمح|رجع النت|شغل النت ل)/.test(text) && device)
    return { action: "unblock_device", deviceId: device.id, deviceName: device.name };
  if (/(احظر|امنع|بلوك|اقطع النت عن|افصل النت عن)/.test(text)) {
    if (device) return { action: "block_device", deviceId: device.id, deviceName: device.name };
    return { action: "block_device", deviceId: null, needsDevice: true };
  }
  /* Device speed query before speed setting. */
  if (device && /(سرعه|السرعه).{0,40}(كام|ايه|دلوقتي|الحاليه)/.test(text) ||
      device && /(كام سرعه|سرعته كام)/.test(text))
    return { action: "device_speed_query", deviceId: device.id, deviceName: device.name };
  if (/(قلل|حدد|خلي|اجعل|زود|ارفع).{0,16}(سرعه|السرعه)/.test(text) ||
      /سرعه .{0,30}(-?\d)/.test(text)) {
    if (device && num != null) {
      const v = validateSpeedInput(num);
      if (!v.ok) return { action: "set_speed_limit", deviceId: device.id,
        deviceName: device.name, valueMbps: null, needsValue: true, error: v.error };
      return { action: "set_speed_limit", deviceId: device.id, deviceName: device.name, valueMbps: v.value };
    }
    if (device) return { action: "set_speed_limit", deviceId: device.id, deviceName: device.name, valueMbps: null, needsValue: true };
    return { action: "set_speed_limit", deviceId: null, needsDevice: true, valueMbps: num };
  }
  for (const [mode, re] of MODE_PATTERNS) if (re.test(text)) return { action: "set_mode", mode };
  if (/(الباقه|استهلاك الباقه|فاضل كام|المتبقي من الباقه)/.test(text)) return { action: "quota_query" };
  if (/(النت بطيء|بطء النت|النت تقيل|بيقطع|النت ضعيف|بطيء ليه)/.test(text)) return { action: "diagnose_slow" };
  if (/(جهاز غريب|مين متصل|الاجهزه المتصله|مين على الشبكه)/.test(text)) return { action: "list_devices" };
  if (/(اختبار سرعه|قيس السرعه|السرعه كام)/.test(text)) return { action: "speed_test" };
  return { action: "unknown", reason: "no_match" };
}

/* ---------- MAC / IP / input validators ---------- */
/* One canonical form: AA:BB:CC:DD:EE:FF. Accepts colon, hyphen, Cisco dot
   and bare 12-hex input so the same device never looks like two devices. */
function normalizeMac(mac) {
  if (typeof mac !== "string") return null;
  const s = mac.trim();
  let hex = null;
  if (/^([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}$/.test(s)) hex = s.replace(/[:-]/g, "");
  else if (/^([0-9A-Fa-f]{4}\.){2}[0-9A-Fa-f]{4}$/.test(s)) hex = s.replace(/\./g, "");
  else if (/^[0-9A-Fa-f]{12}$/.test(s)) hex = s;
  else return null;
  hex = hex.toUpperCase();
  if (hex === "FFFFFFFFFFFF" || hex === "000000000000") return null; // broadcast / null
  return hex.match(/../g).join(":");
}
function isValidMac(mac) { return normalizeMac(mac) !== null; }
function isRandomMac(mac) {
  const n = normalizeMac(mac);
  if (!n) return false;
  return (parseInt(n.slice(0, 2), 16) & 0x02) !== 0; // locally administered bit
}
function isValidIp(ip) {
  if (typeof ip !== "string") return false;
  const parts = ip.trim().split(".");
  if (parts.length !== 4) return false;
  return parts.every((p) => /^\d{1,3}$/.test(p) && Number(p) >= 0 && Number(p) <= 255 &&
    (p === "0" || !p.startsWith("0")));
}
function validateSpeedInput(v) {
  const n = coerceNumber(v);
  if (!isNum(n)) return { ok: false, error: "السرعة لازم تكون رقمًا (الفاضي مش صفر)" };
  if (n < 0) return { ok: false, error: "السرعة لا يمكن أن تكون سالبة" };
  if (n > 10000) return { ok: false, error: "قيمة سرعة غير منطقية" };
  return { ok: true, value: n }; // explicit 0 = unlimited
}
function validateQuotaInput(v) {
  const n = coerceNumber(v);
  if (!isNum(n)) return { ok: false, error: "حجم الباقة لازم يكون رقمًا (الفاضي مش صفر)" };
  if (n <= 0) return { ok: false, error: "حجم الباقة لازم يكون أكبر من صفر" };
  if (n > 100000) return { ok: false, error: "قيمة باقة غير منطقية" };
  return { ok: true, value: n };
}
function validateDeviceQuotaInput(v) {
  const n = coerceNumber(v);
  if (!isNum(n)) return { ok: false, error: "حد الاستهلاك لازم يكون رقمًا (الفاضي مش صفر)" };
  if (n < 0) return { ok: false, error: "حد الاستهلاك لا يمكن أن يكون سالبًا" };
  if (n > 100000) return { ok: false, error: "قيمة حد استهلاك غير منطقية" };
  return { ok: true, value: n }; // explicit 0 = unlimited
}

/* providers: [{name, hasKey, ok, remainingToday}] in priority order */
function pickProvider(providers) {
  if (!Array.isArray(providers)) return { provider: "local", reason: "no_providers" };
  for (const p of providers) {
    if (p && p.hasKey && p.ok !== false && (p.remainingToday == null || p.remainingToday > 0))
      return { provider: p.name, reason: "available" };
  }
  const anyKey = providers.some((p) => p && p.hasKey);
  return { provider: "local", reason: anyKey ? "all_exhausted_or_down" : "no_key" };
}

function strangerDecision(device, knownMacs) {
  const mac = device && normalizeMac(device.mac);
  if (!mac) return { stranger: false, reason: "invalid_mac" };
  /* knownMacs is untrusted persisted data: non-arrays and junk entries are
     ignored (never crash, never match by accident), forms are unified. */
  const known = new Set((Array.isArray(knownMacs) ? knownMacs : [])
    .map(normalizeMac).filter(Boolean));
  if (known.has(mac)) return { stranger: false, reason: "known" };
  return { stranger: true, reason: isRandomMac(mac) ? "random_mac" : "unknown_mac" };
}

function diagnoseSlow(state) {
  const causes = [];
  if (!state || typeof state !== "object") return { ok: false, error: "بيانات ناقصة", causes };
  if (isNum(state.signalPercent) && state.signalPercent < 50) causes.push("إشارة الواي فاي ضعيفة");
  if (isNum(state.pingMs) && state.pingMs > 100) causes.push("زمن الاستجابة عالٍ");
  if (isNum(state.jitterMs) && state.jitterMs > 50) causes.push("تذبذب الاتصال عالٍ");
  if (Array.isArray(state.devices)) {
    const heavy = state.devices.filter((d) => d && isNum(d.liveMbps) && d.liveMbps >= 10);
    if (heavy.length) causes.push("جهاز أو أكثر يسحب سرعة عالية الآن: " +
      heavy.map((d) => String(d.name || "جهاز")).join("، "));
  }
  if (state.quotaAlert === "critical" || state.quotaAlert === "empty") causes.push("الباقة قربت تخلص أو خلصت");
  if (state.lineStatus && state.lineStatus !== "up") causes.push("حالة الخط غير مستقرة");
  if (!causes.length) causes.push("لا سبب واضح من الأرقام الحالية؛ جرّب اختبار سرعة وقارن وقت الذروة");
  return { ok: true, causes };
}

function formatGB(v) {
  if (!isNum(v)) return "—";
  return (v >= 100 ? v.toFixed(0) : v.toFixed(1)) + " جيجا";
}
function formatMbps(v) {
  if (!isNum(v)) return "—";
  return (v >= 100 ? v.toFixed(0) : v.toFixed(1)) + " ميجا/ث";
}

const CAPABILITIES = [
  { key: "devices", label: "عرض الأجهزة المتصلة", status: "expected" },
  { key: "wifi", label: "تعديل اسم وباسورد الواي فاي", status: "expected" },
  { key: "guest", label: "شبكة الضيوف", status: "unknown" },
  { key: "block", label: "حظر جهاز بالماك", status: "expected" },
  { key: "speed_limit", label: "تحديد سرعة لكل جهاز", status: "unknown" },
  { key: "per_device_usage", label: "استهلاك كل جهاز بالجيجا", status: "estimated" },
  { key: "schedules", label: "مواعيد قطع وتشغيل", status: "unknown" },
  { key: "dns", label: "تغيير DNS", status: "expected" },
  { key: "pppoe", label: "حساب الخدمة PPPoE", status: "expected" },
  { key: "dsl_stats", label: "بيانات خط DSL", status: "expected" },
  { key: "whitelist", label: "القائمة البيضاء", status: "unknown" }
];

/* ---------- Persisted-state schema, recovery, secret stripping ---------- */
const STATE_VERSION = 2;
const MAX_CHAT = 100, MAX_LOG = 100, MAX_ACTIVITY = 500, MAX_DEVICES = 200, MAX_SCHEDULES = 50;
const DNS_KEYS = ["isp", "opendns-family", "cloudflare-family", "google"];
const SECRET_KEY_RE = /(api[-_]?keys?|password|passwd|secret|token|pppoe)/i;

function defaultState() {
  return {
    version: STATE_VERSION,
    theme: "dark", mode: "normal", setupDone: false, strangerHandled: false,
    primaryDeviceId: "d2",
    quota: { totalGB: 200, usedGB: 132.4, daysElapsed: 18, cycleDays: 30,
      daily: [6.1, 7.4, 5.2, 8.9, 9.3, 4.8, 6.6, 7.1, 5.9, 8.2, 10.4, 6.8, 5.5, 7.7] },
    wifi: { ssid: "HomeNet", channel: "تلقائي", maxDevices: 32, signalPower: 100 },
    guest: { on: false, ssid: "HomeNet-Guest", minutes: 120 },
    dns: "isp",
    router: { modelGuess: "ZTE ZXHN H168N", modelConfirmed: false, ip: "192.168.1.1", username: "" },
    devices: [
      { id: "d1", name: "موبايل أساسي", type: "موبايل", ip: "192.168.1.10", mac: "A4:83:E7:11:22:33", usedGB: 48.2, liveMbps: 6.4, speedLimitMbps: 0, quotaGB: 0, status: "connected", known: true },
      { id: "d2", name: "لابتوب أساسي", type: "لابتوب", ip: "192.168.1.11", mac: "3C:22:FB:44:55:66", usedGB: 39.7, liveMbps: 11.8, speedLimitMbps: 0, quotaGB: 60, status: "connected", known: true },
      { id: "d3", name: "تلفزيون الصالة", type: "تلفزيون", ip: "192.168.1.12", mac: "70:2A:D5:77:88:99", usedGB: 31.5, liveMbps: 8.1, speedLimitMbps: 20, quotaGB: 0, status: "connected", known: true },
      { id: "d4", name: "موبايل ثانوي", type: "موبايل", ip: "192.168.1.13", mac: "8E:1B:2C:AA:BB:CC", usedGB: 12.9, liveMbps: 2.2, speedLimitMbps: 0, quotaGB: 20, status: "connected", known: true },
      { id: "d5", name: "جهاز غير معروف", type: "غير معروف", ip: "192.168.1.27", mac: "DE:AD:BE:EF:00:01", usedGB: 0.4, liveMbps: 0.3, speedLimitMbps: 0, quotaGB: 0, status: "connected", known: false },
      { id: "d6", name: "تابلت قديم", type: "تابلت", ip: "192.168.1.30", mac: "F0:18:98:12:34:56", usedGB: 3.1, liveMbps: 0, speedLimitMbps: 0, quotaGB: 0, status: "blocked", known: true }
    ],
    whitelist: ["A4:83:E7:11:22:33", "3C:22:FB:44:55:66"],
    schedules: [
      { id: "s1", label: "قطع النت عن الموبايل الثانوي ليلًا", days: [0,1,2,3,4,5,6], startMin: 23*60, endMin: 6*60, enabled: true, target: "d4" },
      { id: "s2", label: "وضع توفير وقت الذروة", days: [5,6], startMin: 20*60, endMin: 23*60, enabled: false, target: "all" }
    ],
    log: [], chat: [], activity: { entries: [], dropped: 0 }
  };
}

const str = (v, max) => (typeof v === "string" ? v.slice(0, max || 200) : null);
const numIn = (v, lo, hi) => (isNum(v) && v >= lo && v <= hi ? v : null);

/* Repair-or-default every field. Corrupt/old/partial saved state can never
   crash the UI or resurrect secrets: unknown keys are dropped, apiKeys and
   passwords from older builds are discarded, arrays are capped. */
function cleanActivityText(v,limit){return stripDiagnosticSecrets(v==null?"":v).replace(/\b[0-9a-f]{64}\b/gi,"<redacted-hash>").slice(0,limit||300);}
function cleanActivityPath(v){try{const u=new URL(String(v||""),location.href);return u.pathname.slice(0,500);}catch(e){return String(v||"").split(/[?#]/)[0].slice(0,500);}}
function appendActivity(activity,entry){
  const a=activity&&Array.isArray(activity.entries)?activity:{entries:[],dropped:0};
  const e=entry||{};
  a.entries.push({at:e.at||new Date().toISOString(),attemptId:e.attemptId==null?"":cleanActivityText(e.attemptId,80),type:cleanActivityText(e.type||"event",40),
    label:cleanActivityText(e.label||"",300),detail:cleanActivityText(e.detail||"",1000),
    path:cleanActivityPath(e.path||""),method:cleanActivityText(e.method||"",10),
    status:Number.isInteger(e.status)?e.status:null,
    durationMs:isNum(e.durationMs)?Math.max(0,Math.round(e.durationMs)):null,
    bytes:isNum(e.bytes)?Math.max(0,Math.round(e.bytes)):null});
  while(a.entries.length>MAX_ACTIVITY){a.entries.shift();a.dropped=(a.dropped||0)+1;}
  return a;
}
function appendRouterActivity(activity,entries,attemptId){
  let a=activity&&Array.isArray(activity.entries)?activity:{entries:[],dropped:0};
  const seen=new Set(a.entries.filter((e)=>e&&e.type==="router").map((e)=>[e.attemptId||"",e.at||"",e.method||"",e.path||"",e.status,e.durationMs,e.bytes].join("|")));
  for(const e of (Array.isArray(entries)?entries:[])){
    const id=e&&e.attemptId!=null?String(e.attemptId):(attemptId==null?"":String(attemptId));
    const key=[id,(e&&e.at)||"",(e&&e.method)||"",cleanActivityPath((e&&e.path)||""),e&&e.status,e&&e.durationMs,e&&e.bytes].join("|");
    if(seen.has(key)) continue; seen.add(key);
    a=appendActivity(a,Object.assign({},e,{attemptId:id,type:"router",label:((e&&e.method)||"")+" "+cleanActivityPath((e&&e.path)||""),detail:"تفاعل مع الراوتر"}));
  }
  return a;
}
function sanitizeState(raw) {
  const d = defaultState();
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return d;
  const out = d;
  if (raw.theme === "light" || raw.theme === "dark") out.theme = raw.theme;
  if (MODES[raw.mode]) out.mode = raw.mode;
  out.setupDone = raw.setupDone === true;
  out.strangerHandled = raw.strangerHandled === true;
  if (typeof raw.primaryDeviceId === "string") out.primaryDeviceId = raw.primaryDeviceId.slice(0, 64);

  if (raw.quota && typeof raw.quota === "object") {
    const q = raw.quota;
    const total = numIn(q.totalGB, 0.01, 100000), used = numIn(q.usedGB, 0, 1000000);
    const cycle = Number.isInteger(q.cycleDays) && q.cycleDays >= 1 && q.cycleDays <= 366 ? q.cycleDays : null;
    const elapsed = numIn(q.daysElapsed, 0, 366);
    if (total != null) out.quota.totalGB = total;
    if (used != null) out.quota.usedGB = used;
    if (cycle != null) out.quota.cycleDays = cycle;
    if (elapsed != null) out.quota.daysElapsed = Math.min(elapsed, out.quota.cycleDays);
    /* Daily series: keep only a fully-sane one, else reset to empty rather
       than letting corrupt points drive forecasts. */
    const dailySrc = Array.isArray(q.daily) ? q.daily : q.dailyUsage;
    out.quota.daily = Array.isArray(dailySrc) &&
      dailySrc.every((x) => isNum(x) && x >= 0 && x <= 100000)
      ? dailySrc.slice(-62) : [];
  }
  if (raw.wifi && typeof raw.wifi === "object") {
    const ssid = str(raw.wifi.ssid, 32);
    if (ssid && ssid.trim()) out.wifi.ssid = ssid;
    const power = numIn(raw.wifi.signalPower, 10, 100);
    if (power != null) out.wifi.signalPower = power;
    const maxD = numIn(raw.wifi.maxDevices, 1, 256);
    if (maxD != null) out.wifi.maxDevices = Math.round(maxD);
    /* wifi.password deliberately never restored. */
  }
  if (raw.guest && typeof raw.guest === "object") {
    out.guest.on = raw.guest.on === true;
    const gssid = str(raw.guest.ssid, 32);
    if (gssid && gssid.trim()) out.guest.ssid = gssid;
    const mins = numIn(raw.guest.minutes, 5, 10080);
    if (mins != null) out.guest.minutes = Math.round(mins);
  }
  if (DNS_KEYS.includes(raw.dns)) out.dns = raw.dns;
  if (raw.router && typeof raw.router === "object") {
    out.router.modelConfirmed = raw.router.modelConfirmed === true;
    if (isValidIp(raw.router.ip)) out.router.ip = raw.router.ip.trim();
    const user = str(raw.router.username, 64);
    if (user != null) out.router.username = user;
  }
  if (Array.isArray(raw.devices)) {
    const seen = new Set(), devs = [];
    for (const dev of raw.devices.slice(0, MAX_DEVICES)) {
      if (!dev || typeof dev !== "object") continue;
      const mac = normalizeMac(dev.mac);
      const id = str(dev.id, 64), name = str(dev.name, 80);
      if (!mac || !id || !name || seen.has(id)) continue;
      seen.add(id);
      devs.push({
        id, name, mac,
        type: str(dev.type, 40) || "جهاز",
        ip: isValidIp(dev.ip) ? dev.ip.trim() : "—",
        usedGB: numIn(dev.usedGB, 0, 1000000) ?? 0,
        liveMbps: numIn(dev.liveMbps, 0, 10000) ?? 0,
        speedLimitMbps: numIn(dev.speedLimitMbps, 0, 10000) ?? 0,
        quotaGB: numIn(dev.quotaGB, 0, 100000) ?? 0,
        status: dev.status === "blocked" ? "blocked" : "connected",
        known: dev.known === true
      });
    }
    if (devs.length) out.devices = devs;
  }
  if (Array.isArray(raw.whitelist)) {
    out.whitelist = [...new Set(raw.whitelist.map(normalizeMac).filter(Boolean))].slice(0, MAX_DEVICES);
    /* Whitelist and known flags stay in sync after recovery. */
    const wl = new Set(out.whitelist);
    for (const dev of out.devices) if (wl.has(dev.mac)) dev.known = true;
  }
  if (Array.isArray(raw.schedules)) {
    out.schedules = raw.schedules.slice(0, MAX_SCHEDULES)
      .filter((s) => s && validateScheduleInput(s).ok && typeof s.id === "string")
      .map((s) => ({ id: s.id.slice(0, 64), label: str(s.label, 120) || "موعد نت",
        days: [...s.days], startMin: s.startMin, endMin: s.endMin,
        enabled: s.enabled !== false, target: typeof s.target === "string" ? s.target : "all" }));
  }
  if (Array.isArray(raw.log)) {
    out.log = raw.log.slice(0, MAX_LOG)
      .filter((l) => l && typeof l.text === "string")
      .map((l) => ({ at: str(l.at, 40) || new Date(0).toISOString(),
        text: redactSecrets(l.text).slice(0, 300) }));
  }
  if (raw.activity && typeof raw.activity === "object") {
    const entries = Array.isArray(raw.activity.entries) ? raw.activity.entries : [];
    out.activity.entries = entries.slice(-MAX_ACTIVITY).filter((e)=>e&&typeof e==="object").map((e)=>({
      at:str(e.at,40)||new Date(0).toISOString(), attemptId:cleanActivityText(e.attemptId||"",80), type:cleanActivityText(e.type||"event",40),
      label:cleanActivityText(e.label||"",300), detail:cleanActivityText(e.detail||"",1000),
      path:cleanActivityPath(e.path||""), method:cleanActivityText(e.method||"",10),
      status:Number.isInteger(e.status)?e.status:null,
      durationMs:isNum(e.durationMs)?Math.max(0,Math.round(e.durationMs)):null,
      bytes:isNum(e.bytes)?Math.max(0,Math.round(e.bytes)):null }));
    out.activity.dropped = Math.max(0, Math.floor(isNum(raw.activity.dropped)?raw.activity.dropped:0)) + Math.max(0, entries.length-MAX_ACTIVITY);
  }
  /* Chat is session-only: user text may contain pasted secrets, so it is
     never restored from storage and never serialized/exported. */
  out.chat = [];
  if (!out.devices.some((dev) => dev.id === out.primaryDeviceId))
    out.primaryDeviceId = out.devices.length ? out.devices[0].id : null;
  return out;
}

/* Parse whatever localStorage held. Returns recovered=true when the saved
   blob was missing/corrupt/old so the UI can say so honestly. */
function parseSavedState(text) {
  if (text == null || text === "") return { state: defaultState(), recovered: false, reason: "empty" };
  let raw;
  try { raw = JSON.parse(text); }
  catch (e) { return { state: defaultState(), recovered: true, reason: "corrupt_json" }; }
  if (!raw || typeof raw !== "object" || Array.isArray(raw))
    return { state: defaultState(), recovered: true, reason: "not_an_object" };
  const hadSecrets = JSON.stringify(raw).match(SECRET_KEY_RE) !== null &&
    ("apiKeys" in raw || (raw.wifi && "password" in raw.wifi) ||
     (raw.router && "password" in raw.router) || (raw.guest && "password" in raw.guest));
  return { state: sanitizeState(raw), recovered: raw.version !== STATE_VERSION || !!hadSecrets,
    reason: hadSecrets ? "secrets_stripped" : raw.version !== STATE_VERSION ? "migrated" : "ok" };
}

/* The ONLY shape allowed into localStorage / backup export: sanitized,
   secret-free (recursively), chat/log capped. */
function redactSecrets(text) {
  return String(text == null ? "" : text)
    .replace(/(sk-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{10,}|ghp_[A-Za-z0-9]{10,}|xox[baprs]-[A-Za-z0-9-]{10,})/g, "<redacted>")
    .replace(/(Bearer\s+)[A-Za-z0-9._~+/=-]{8,}/gi, "$1<redacted>")
    .replace(/("(?:password|passwd|pwd|api[-_ ]?key|access[-_ ]?token|token|secret|cookie|session|frm_password|fakepaspassword)"\s*:\s*")[^"]*(")/gi, "$1<redacted>$2")
    .replace(/((?:password|passwd|pwd|api[-_ ]?key|access[-_ ]?token|token|secret|cookie|session|frm_password|fakepaspassword|باسورد|كلمة المرور)\s*[:=]\s*)(?!(?:password|text|hidden|radio|checkbox|submit|button)(?:[,.,،\s]|$))[^\s،,\"'<>]+/gi, "$1<redacted>");
}

/* Diagnostic report: names/steps/verdict only. Every string passes the
   same redaction as backup export, plus URL-query and hash stripping. */
function stripDiagnosticSecrets(text) {
  return redactSecrets(text)
    .replace(/(value\s*=\s*)"[^"]*"/gi, "$1<redacted>")
    .replace(/(value\s*=\s*)'[^']*'/gi, "$1<redacted>")
    .replace(/(https?:\/\/[^\s"'?]+)\?[^\s"']*/gi, "$1")
    .replace(/\b[0-9a-f]{64}\b/gi, "<redacted-hash>")
    .replace(/((?:cookie|session(?:id)?|_sessiontoken)\s*[:=]\s*)(?!(?:password|text|hidden|radio|checkbox|submit|button)(?:[,.,،\s]|$))[^\s،,"'<>]+/gi, "$1<redacted>");
}
/* Final native steps are the complete ordered screen list; stage
   callbacks are a timed subset. Merge so export loses neither. */
function mergeDiagnosticSteps(stageSteps, finalSteps) {
  const timed = Array.isArray(stageSteps) ? stageSteps : [];
  const finals = Array.isArray(finalSteps) ? finalSteps : [];
  if (!finals.length) return timed.slice();
  let cursor = 0;
  return finals.map((step) => {
    const message = typeof step === "string" ? step : (step && step.message) || "";
    let hit = null;
    for (let i = cursor; i < timed.length; i++) {
      const t = timed[i];
      if (t && typeof t.message === "string" && t.message === message) { hit = t; cursor = i + 1; break; }
    }
    if (hit && hit.at) return { at: hit.at, atSource: "stage", stage: hit.stage || "", message };
    const base = typeof step === "string" ? { stage: "", message } : Object.assign({}, step, { message });
    if (base.at) return Object.assign(base, { atSource: base.atSource || "recorded" });
    return Object.assign(base, { at: new Date().toISOString(), atSource: "received" });
  });
}

const CVE_SOURCE = "https://minanagehsalalma.github.io/cve-2021-21735-zte-zxhn-h168n-admin-compromise/";
/* CVE-2021-21735 verdict from the full EG1T build only: affected
   EG1T1..4, fixed EG1T10+, EG1T5..9 is an evidence gap (never
   called safe), anything else unproven. */
function firmwareSecurity(build) {
  const b = String(build == null ? "" : build).trim();
  const m = b.match(/^V(\d+)\.(\d+)\.(\d+)_EG1T(\d+)_(\w+)$/);
  let status = "unproven";
  if (m) {
    const n = parseInt(m[4], 10);
    if (n >= 1 && n <= 4) status = "affected";
    else if (n >= 10) status = "fixed";
    else if (n >= 5 && n <= 9) status = "gap";
  }
  return { cve: "CVE-2021-21735", build: b, status,
    affectedAt: "V3.5.0_EG1T4_TE and earlier", fixedIn: "V3.5.0_EG1T10_ETS",
    source: CVE_SOURCE };
}
function buildDiagnosticReport(attempt, meta) {
  const a = attempt || {}, m = meta || {};
  const clean = (v, limit) => stripDiagnosticSecrets(v == null ? "" : v).slice(0, limit || 2000);
  const receivedAt = new Date().toISOString();
  const steps = (Array.isArray(a.steps) ? a.steps : []).map((s) =>
    typeof s === "string" ? { at: receivedAt, atSource: "received", stage: "", message: clean(s, 20000) }
      : { at: s.at || receivedAt, atSource: s.at ? clean(s.atSource || "recorded") : "received",
          stage: clean(s.stage || ""), message: clean(s.message || "", 20000) });
  const verdict = clean(a.verdict || "no-attempt-yet");
  const detail = clean(a.detail || "");
  const knownFields = ["Frm_Username","Frm_Password","FakePasPassword","Username","Password","action","_sessionTOKEN","IF_LogOff"];
  const hay = steps.map((s) => s.message).join(" ") + " " + detail;
  // The form's own field list (name:type, ...) from diagnostics is
  // authoritative — including dynamic names a known-list would miss.
  // Structured fields from Java are authoritative (name/type are not
  // secrets and are never parsed back out of redacted step text).
  const fields = [];
  const addField = (name, type) => {
    const n = clean(name || ""), t = clean(type || "");
    if (n && !fields.some((f) => f.name === n && f.type === t)) fields.push({ name: n, type: t });
  };
  if (Array.isArray(a.fields)) for (const f of a.fields) addField(f && f.name, f && f.type);
  if (!fields.length) {
    const seg = hay.match(/حقول:\s*([^.]+)\./);
    if (seg) for (const mm of seg[1].matchAll(/([A-Za-z_][\w.-]*):(hidden|text|password|radio|checkbox|submit|button|email|number|tel|search|url|date|time|file|image|reset)\b/g))
      addField(mm[1], mm[2]);
    if (!fields.length) for (const f of knownFields) if (hay.includes(f)) addField(f, "");
  }
  const sentFields = [];
  if (Array.isArray(a.sentFields)) for (const f of a.sentFields) {
    const n = clean(typeof f === "string" ? f : (f && f.name) || "");
    if (n && !sentFields.includes(n)) sentFields.push(n);
  }
  const fieldNames = [...new Set(fields.map((f) => f.name))];
  const verdictMarkers = (Array.isArray(a.verdictMarkers) ? a.verdictMarkers : []).slice(0, 20)
    .map((x) => ({ type: clean(x && x.type || ""), location: clean(x && x.location || ""), sample: clean(x && x.sample || "", 300) }));
  const pl = (a.postLogin && typeof a.postLogin === "object") ? a.postLogin : {};
  const cleanPath = (v) => clean(String(v == null ? "" : v).split("?")[0]);
  const cleanFields = (arr) => (Array.isArray(arr) ? arr : []).slice(0, 50)
    .map((f) => ({ name: clean(f && f.name || ""), type: clean(f && f.type || ""),
        hasValue: !!(f && f.hasValue) }));
  const postLogin = {
    firmware: clean(pl.firmware || ""), firmwareSource: cleanPath(pl.firmwareSource || ""),
    firmwareEvidence: clean(pl.firmwareEvidence || "", 500),
    security: firmwareSecurity(clean(pl.firmware || "")),
    pagesFetched: Number.isInteger(pl.pagesFetched) ? pl.pagesFetched : 0,
    pagesPriority: Number.isInteger(pl.pagesPriority) ? pl.pagesPriority : 0,
    pagesInventory: Number.isInteger(pl.pagesInventory) ? pl.pagesInventory : 0,
    budgetMs: Number.isInteger(pl.budgetMs) ? pl.budgetMs : null,
    budgetStop: pl.budgetStop === true,
    queue: (Array.isArray(pl.queue) ? pl.queue : []).slice(0, 100).map(cleanPath),
    checkedPaths: (Array.isArray(pl.checkedPaths) ? pl.checkedPaths : []).slice(0, 200).map(cleanPath),
    queryCandidates: (Array.isArray(pl.queryCandidates) ? pl.queryCandidates : []).slice(0, 40).map((q) => clean(String(q == null ? "" : q), 120)),
    probes: (() => { const pr = (pl.probes) || {};
      // Firmware field blocks can carry WPA keys, PSKs or admin credentials.
      // Java already skips secret-shaped names; the report does not trust that
      // and drops them again here, on the name and on the value shape.
      const SECRET_NAME = /pass|passwd|psk|secret|token|key|wpa|pin|credential|auth/i;
      const cleanFields2 = (f) => { const out = {};
        if (!f || typeof f !== "object") return out;
        Object.keys(f).slice(0, 40).forEach((k) => {
          if (SECRET_NAME.test(String(k))) return;
          const v = clean(String(f[k] == null ? "" : f[k]), 40);
          if (!v || v !== String(f[k] == null ? "" : f[k]).slice(0, 40)) return;
          out[clean(k, 40)] = v;
        });
        return out; };
      const chain = (c) => { const o = (c || {});
        return { attempted: o.attempted === true, found: o.found === true,
          page: cleanPath(o.page || ""), pageStatus: Number.isInteger(o.pageStatus) ? o.pageStatus : null,
          dataPath: cleanPath(o.dataPath || ""), dataStatus: Number.isInteger(o.dataStatus) ? o.dataStatus : null,
          marker: clean(o.marker || "", 40), source: clean(o.source || "", 200),
          fields: cleanFields2(o.fields),
          fieldCount: Number.isInteger(o.fieldCount) ? o.fieldCount : 0,
          shape: clean(String(o.shape || ""), 240),
          nearbyBlocks: (Array.isArray(o.nearbyBlocks) ? o.nearbyBlocks : []).slice(0, 6)
            .map((x) => clean(String(x || ""), 40)),
          preview: clean(String(o.preview || ""), 420) }; };
      return { dsl: chain(pr.dsl), lanPorts: chain(pr.lanPorts) }; })(),
    navAllowed: (() => { const n = (pl.navAllowed) || {};
      return { endpoint: clean(n.endpoint || "", 40),
        params: (Array.isArray(n.params) ? n.params : []).slice(0, 4).map((x) => clean(x, 20)) }; })(),
    navRequests: (Array.isArray(pl.navRequests) ? pl.navRequests : []).slice(0, 90).map((n) => ({
      path: cleanPath(n && n.path || ""),
      params: (Array.isArray(n && n.params) ? n.params : []).slice(0, 4).map((x) => clean(x, 20)),
      pid: clean(String(n && n.pid || ""), 12),
      nextPage: clean(String(n && n.nextPage || ""), 120),
      status: Number.isInteger(n && n.status) ? n.status : null,
      bytes: Number.isInteger(n && n.bytes) ? n.bytes : null,
      origin: clean(n && n.origin || "", 30) })),
    pages: (Array.isArray(pl.pages) ? pl.pages : []).slice(0, 60).map((x) => ({
      path: cleanPath(x && x.path || ""), status: Number.isInteger(x && x.status) ? x.status : null,
      bytes: Number.isInteger(x && x.bytes) ? x.bytes : null,
      contentType: clean(x && x.contentType || ""), title: clean(x && x.title || ""),
      tables: Number.isInteger(x && x.tables) ? x.tables : 0,
      rows: Number.isInteger(x && x.rows) ? x.rows : 0,
      structure: (() => { const st = (x && x.structure) || {};
        const num = (v) => Number.isInteger(v) ? v : 0;
        return { frameset: num(st.frameset), frames: num(st.frames),
          iframes: num(st.iframes), anchors: num(st.anchors),
          scripts: num(st.scripts), metaRefresh: num(st.metaRefresh) }; })(),
      linksFound: Number.isInteger(x && x.linksFound) ? x.linksFound : 0,
      scriptSources: (Array.isArray(x && x.scriptSources) ? x.scriptSources : []).slice(0, 50).map(cleanPath),
      literalCandidates: (Array.isArray(x && x.literalCandidates) ? x.literalCandidates : []).slice(0, 40).map(cleanPath),
      rejected: (Array.isArray(x && x.rejected) ? x.rejected : []).slice(0, 100).map((r) => ({
        candidate: cleanPath(r && r.candidate || ""), kind: clean(r && r.kind || ""),
        reason: clean(r && r.reason || "") })),
      cmapiErrors: (Array.isArray(x && x.cmapiErrors) ? x.cmapiErrors : []).slice(0, 20).map((e) => ({
        label: clean(e && e.label || ""), location: clean(e && e.location || "") })),
      xhrProbe: (() => { const p = (x && x.xhrProbe) || {};
        return { attempted: p.attempted === true,
          status: Number.isInteger(p.status) ? p.status : null,
          bytes: Number.isInteger(p.bytes) ? p.bytes : null,
          elements: Number.isInteger(p.elements) ? p.elements : null,
          changed: p.changed === true,
          ...(p.reason ? { reason: clean(p.reason) } : {}),
          ...(p.error ? { error: clean(p.error) } : {}) }; })(),
      whyNothing: clean(x && x.whyNothing || "", 300),
      nav: (() => { const n = (x && x.nav) || null;
        if (!n) return null;
        return { params: (Array.isArray(n.params) ? n.params : []).slice(0, 4).map((v) => clean(v, 20)),
          nextPage: clean(String(n.nextPage || ""), 120) }; })(),
      guessNote: "heuristic-from-labels",
      forms: (Array.isArray(x && x.forms) ? x.forms : []).slice(0, 10).map((f) => ({
        action: cleanPath(f && f.action || ""), method: clean(f && f.method || ""),
        hasPasswordField: !!(f && f.hasPasswordField),
        fields: cleanFields(f && f.fields) })),
      tablesDetail: (Array.isArray(x && x.tablesDetail) ? x.tablesDetail : []).slice(0, 10).map((t) => ({
        rows: Number.isInteger(t && t.rows) ? t.rows : 0,
        cols: Number.isInteger(t && t.cols) ? t.cols : 0,
        headers: (Array.isArray(t && t.headers) ? t.headers : []).slice(0, 8).map((h) => clean(h, 100)) })),
      links: (Array.isArray(x && x.links) ? x.links : []).slice(0, 100).map((l) => ({
        path: cleanPath(l && l.path || ""), kind: clean(l && l.kind || ""),
        external: !!(l && l.external), text: clean(l && l.text || "", 120) })),
      looksLike: (Array.isArray(x && x.looksLike) ? x.looksLike : []).slice(0, 10).map((l) => ({
        kind: clean(l && l.kind || ""), heuristic: true,
        evidence: (Array.isArray(l && l.evidence) ? l.evidence : []).slice(0, 6).map((e) => clean(e, 100)) })),
      dataKind: clean(x && x.dataKind || ""),
      dataKeys: Array.isArray(x && x.dataKeys)
        ? x.dataKeys.slice(0, 30).map((k) => clean(k, 100)) : clean(x && x.dataKeys || "", 100),
      dataPreview: clean(x && x.dataPreview || "", 700),
      textPreview: clean(x && x.textPreview || "", 700) })),
    pagesSkipped: (Array.isArray(pl.pagesSkipped) ? pl.pagesSkipped : []).slice(0, 200).map((x) => ({
      path: cleanPath(x && x.path || ""), reason: clean(x && x.reason || "") }))
  };
  const failedChecks = verdict === "login-ok" ? [] :
    [{ check: verdict, reason: detail || (steps.length ? steps[steps.length-1].message : "لا محاولة بعد") }];
  return {
    report: "router-ai-diagnostic", generatedAt: new Date().toISOString(),
    app: { version: clean(m.appVersion || "unknown"), build: clean(m.build || "unknown") },
    device: { androidSdk: m.androidSdk || null, model: clean(m.deviceModel || "unknown") },
    attempt: { startedAt: a.startedAt || null, finishedAt: a.finishedAt || null,
      attemptId: clean(a.attemptId == null ? "" : a.attemptId), verdict, detail, steps, failedChecks, fields, sentFields, fieldNames, verdictMarkers },
    postLogin,
    security: postLogin.security,
    activityLog: (() => { const src=(m.activity&&Array.isArray(m.activity.entries))?m.activity:(a.activity||{entries:[],dropped:0});
      const all=Array.isArray(src.entries)?src.entries:[];
      const kept=all.slice(-MAX_ACTIVITY).map((e)=>({at:e.at||receivedAt,atSource:e.at?"recorded":"received",attemptId:clean(e.attemptId==null?"":e.attemptId),type:clean(e.type||"event"),label:clean(e.label||""),detail:clean(e.detail||"",1000),path:cleanActivityPath(e.path||""),method:clean(e.method||""),status:Number.isInteger(e.status)?e.status:null,durationMs:isNum(e.durationMs)?Math.round(e.durationMs):null,bytes:isNum(e.bytes)?Math.round(e.bytes):null}));
      return {cap:MAX_ACTIVITY,count:kept.length,dropped:Math.max(0,Math.floor(isNum(src.dropped)?src.dropped:0))+Math.max(0,all.length-MAX_ACTIVITY),entries:kept}; })(),
    note: "لا كلمة مرور ولا توكن ولا هاش ولا كوكي ولا رابط بباراميترات في هذا التقرير"
  };
}
/* Redaction happens on values inside buildDiagnosticReport; the object
   is stringified exactly once and strictly re-parsed before any native
   export. A parse failure is export-json-invalid and nothing is sent. */
function serializeDiagnosticReport(attempt, meta) {
  const payload = JSON.stringify(buildDiagnosticReport(attempt, meta), null, 2);
  try { JSON.parse(payload); }
  catch (e) { const err = new Error("export-json-invalid"); err.code = "export-json-invalid"; throw err; }
  return payload;
}
function serializeState(state) {
  const clean = sanitizeState(state);
  clean.chat = [];
  const strip = (v) => {
    if (Array.isArray(v)) return v.map(strip);
    if (v && typeof v === "object") {
      const o = {};
      for (const [k, val] of Object.entries(v)) if (!SECRET_KEY_RE.test(k)) o[k] = strip(val);
      return o;
    }
    if (typeof v === "string") return redactSecrets(v);
    return v;
  };
  return strip(clean);
}

function generateDemoPassword(rand) {
  const chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
  let out = "";
  if (typeof rand === "function") {
    for (let i = 0; i < 10; i++) out += chars[Math.floor(rand() * chars.length) % chars.length];
    return out;
  }
  const buf = new Uint32Array(10);
  crypto.getRandomValues(buf);
  for (let i = 0; i < 10; i++) out += chars[buf[i] % chars.length];
  return out;
}

if (typeof module !== "undefined" && module.exports) {
  module.exports = {
    quotaForecast, deviceQuotaStatus, effectiveSpeedLimit, modeEffect, MODES,
    scheduleActive, activeSchedulesFor, validateScheduleInput,
    normalizeArabic, westernDigits, coerceNumber, parseCommand,
    requiresConfirmation, SENSITIVE_ACTIONS, findDeviceByName, findDevicesByName,
    normalizeMac, isValidMac, isRandomMac, isValidIp, validateSpeedInput,
    validateQuotaInput, validateDeviceQuotaInput, pickProvider, strangerDecision,
    diagnoseSlow, formatGB, formatMbps, CAPABILITIES, clamp, isNum,
    defaultState, sanitizeState, parseSavedState, serializeState,
    generateDemoPassword, redactSecrets, appendActivity, appendRouterActivity, MAX_ACTIVITY, buildDiagnosticReport, serializeDiagnosticReport, firmwareSecurity, CVE_SOURCE, mergeDiagnosticSteps, stripDiagnosticSecrets, STATE_VERSION, MAX_CHAT, DNS_KEYS
  };
}

/* ============================ Browser UI ============================ */
if (typeof document !== "undefined") {
  const $ = (s, r) => (r || document).querySelector(s);
  const $$ = (s, r) => [...(r || document).querySelectorAll(s)];
  const esc = (s) => String(s == null ? "" : s).replace(/[&<>"'`]/g,
    (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;", "`": "&#96;" }[c]));
  const DAY_NAMES = ["الأحد", "الاثنين", "الثلاثاء", "الأربعاء", "الخميس", "الجمعة", "السبت"];
  const STORAGE_KEY = "routerai-state-v1";

  /* Session-only secrets: never in state, never persisted. */
  const sessionKeys = {}; window.__realSession = false;
  let guestSessionPassword = "";
  let guestExpiresAt = null;
  let pendingCommand = null;

  let state, recoveredNote = "";
  try {
    const parsed = parseSavedState(localStorage.getItem(STORAGE_KEY));
    state = parsed.state;
    if (parsed.recovered && parsed.reason !== "migrated")
      recoveredNote = "لقينا بيانات محفوظة تالفة أو فيها أسرار قديمة، فاستعدنا إعدادات آمنة وشلنا الأسرار.";
    else if (parsed.recovered)
      recoveredNote = "حدّثنا شكل البيانات المحفوظة للإصدار الجديد من غير ما نفقد إعداداتك.";
  } catch (e) { state = defaultState(); recoveredNote = "تعذر قراءة الحفظ المحلي؛ بدأنا ببيانات تجريبية آمنة."; }

  let saveWarned = false;
  function save() {
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify(serializeState(state)));
      saveWarned = false;
      return true;
    } catch (e) {
      if (!saveWarned) {
        saveWarned = true;
        toast("فشل الحفظ المحلي (مساحة ممتلئة أو الحفظ مقفول). تغييراتك شغالة للجلسة دي بس ومش هتفضل بعد الإغلاق.");
      }
      return false;
    }
  }
  function logAction(text) {
    state.log.unshift({ at: new Date().toISOString(), text });
    state.log = state.log.slice(0, MAX_LOG);
    save();
  }
  function recordActivity(type,label,detail,extra){
    try{ state.activity=appendActivity(state.activity,Object.assign({type,label,detail:detail||""},extra||{})); save(); }catch(e){}
  }
  window.__recordActivity=recordActivity;
  let toastTimer = null;
  function toast(msg) {
    const t = $("#toast");
    t.setAttribute("role", "status"); t.setAttribute("aria-live", "polite");
    t.textContent = msg; t.classList.remove("hidden");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => t.classList.add("hidden"), 4200);
  }

  /* Modal: focus trap, Escape to cancel, aria wiring, focus restored.
     The same dialog is also used for unmissable notices (single OK button),
     so a result the user must see is never only small text under a button. */
  let modalResolve = null, modalReturnFocus = null;
  function openModal(title, body, options) {
    const opts = options || {};
    return new Promise((resolve) => {
      if (modalResolve) modalResolve(false);
      modalResolve = resolve;
      modalReturnFocus = document.activeElement;
      const modal = $("#modal");
      const cancel = $("#modalCancel");
      const ok = $("#modalOk");
      modal.setAttribute("aria-labelledby", "modalTitle");
      modal.setAttribute("aria-describedby", "modalBody");
      $("#modalTitle").textContent = title;
      $("#modalBody").textContent = body;
      cancel.textContent = opts.cancelLabel || "إلغاء";
      ok.textContent = opts.okLabel || "تأكيد";
      cancel.classList.toggle("hidden", opts.notice === true);
      modal.classList.remove("hidden");
      (opts.notice ? ok : cancel).focus();
    });
  }
  function confirmAction(title, body) {
    return openModal(title, body, { notice: false });
  }
  function showNoticeDialog(title, body) {
    return openModal(title, body, { notice: true, okLabel: "فهمت" });
  }
  function closeModal(value) {
    $("#modal").classList.add("hidden");
    const resolve = modalResolve; modalResolve = null;
    if (modalReturnFocus && modalReturnFocus.focus) modalReturnFocus.focus();
    if (resolve) resolve(value);
  }
  $("#modalOk").onclick = () => closeModal(true);
  $("#modalCancel").onclick = () => closeModal(false);
  $("#modal").addEventListener("click", (e) => { if (e.target === e.currentTarget) closeModal(false); });
  document.addEventListener("keydown", (e) => {
    if ($("#modal").classList.contains("hidden")) return;
    if (e.key === "Escape") { e.preventDefault(); closeModal(false); }
    if (e.key === "Tab") {
      const btns = [$("#modalCancel"), $("#modalOk")]
        .filter((b) => !b.classList.contains("hidden"));
      const idx = btns.indexOf(document.activeElement);
      e.preventDefault();
      const next = idx < 0 ? (e.shiftKey ? btns.length - 1 : 0)
        : (idx + (e.shiftKey ? btns.length - 1 : 1)) % btns.length;
      btns[next].focus();
    }
  });

  /* Re-render without losing the user's place: focus, selection, scroll,
     and non-password input drafts survive renderAll(). */
  function preserveUi(fn) {
    const active = document.activeElement;
    const activeId = active && active.id ? active.id : null;
    const selStart = active && "selectionStart" in active ? active.selectionStart : null;
    const drafts = {};
    $$("input, select, textarea").forEach((el) => {
      if (!el.id || el.type === "password") return;
      drafts[el.id] = el.type === "checkbox" ? el.checked : el.value;
    });
    const scrollY = window.scrollY;
    fn();
    Object.entries(drafts).forEach(([id, v]) => {
      const el = document.getElementById(id);
      if (!el) return;
      if (el.type === "checkbox") el.checked = v; else if (el.value !== v) el.value = v;
    });
    if (activeId) {
      const el = document.getElementById(activeId);
      if (el && el.focus) {
        el.focus({ preventScroll: true });
        if (selStart != null && el.setSelectionRange) {
          try { el.setSelectionRange(selStart, selStart); } catch (e) {}
        }
      }
    }
    window.scrollTo(0, scrollY);
  }

  recordActivity("app-open","فتح التطبيق","الإصدار "+((window.RouterNative&&RouterNative.appVersion)?RouterNative.appVersion():"غير معروف"));
  document.addEventListener("click",(e)=>{
    const el=e.target&&e.target.closest?e.target.closest("button,a,[role=button],input[type=checkbox],input[type=radio],select"):null;
    if(!el)return;
    const label=(el.getAttribute("aria-label")||el.innerText||el.value||el.id||el.tagName||"عنصر تحكم").trim().replace(/\s+/g," ").slice(0,200);
    recordActivity("control",label,"استخدام عنصر تحكم");
  },true);
  document.addEventListener("change",(e)=>{
    const el=e.target; if(!el||!el.tagName)return;
    const name=el.getAttribute("aria-label")||el.name||el.id||el.tagName;
    const filled=el.type==="checkbox"||el.type==="radio" ? "اتغيرت حالته" : (el.value?"اتملى":"اتفضى");
    recordActivity("setting",name,"حقل "+filled+" (من غير القيمة)");
  },true);
  document.addEventListener("input",(e)=>{
    const el=e.target; if(!el||el.type!=="password")return;
    if(el.dataset.activityFilled!=="1"&&el.value){el.dataset.activityFilled="1";recordActivity("field",el.getAttribute("aria-label")||el.name||el.id||"حقل كلمة مرور","حقل اتملى (من غير القيمة)");}
    if(!el.value)el.dataset.activityFilled="";
  },true);
  const live = { down: 42.6, up: 8.3, signal: 86, ping: 24, jitter: 6 };
  setInterval(() => {
    live.down = clamp(live.down + (Math.random() - 0.5) * 14, 4, 92);
    live.up = clamp(live.up + (Math.random() - 0.5) * 3, 1, 18);
    live.signal = clamp(live.signal + (Math.random() - 0.5) * 4, 55, 99);
    const d = $("#liveDown"), u = $("#liveUp"), s = $("#liveSignal");
    if (d) d.textContent = formatMbps(live.down);
    if (u) u.textContent = formatMbps(live.up);
    if (s) s.textContent = Math.round(live.signal) + "%";
  }, 1600);

  function quota() {
    return quotaForecast(Object.assign({}, state.quota, { dailyUsage: state.quota.daily }));
  }
  function connectedDevices() { return state.devices.filter((d) => d.status === "connected"); }
  function deviceName(id) {
    if (id === "all") return "كل الأجهزة";
    const d = state.devices.find((x) => x.id === id);
    return d ? d.name : "جهاز محذوف";
  }
  function exceededDevices() {
    return state.devices.filter((d) => deviceQuotaStatus(d).status === "exceeded");
  }

  /* ---------- Home ---------- */
  function renderHome() {
    const q = quota();
    const alertBadge = !q.ok ? '<span class="badge bad">بيانات باقة غير صالحة</span>'
      : q.alertLevel === "ok" ? '<span class="badge ok">الباقة مطمئنة</span>'
      : q.alertLevel === "warn" ? '<span class="badge warn">انتبه للباقة</span>'
      : '<span class="badge bad">الباقة في خطر</span>';
    const now = new Date();
    const activeNow = state.schedules.filter((s) => scheduleActive(s, now));
    const exceeded = exceededDevices();
    const primary = state.devices.find((d) => d.id === state.primaryDeviceId);
    $("#screen-home").innerHTML = `
      <div class="card connect-hero">
        <h2>اربط راوترك</h2>
        <p class="status-line"><span class="status-dot ${window.__realSession ? "ok" : "warn"}" aria-hidden="true"></span>
          ${window.__realSession ? "مربوط بجلسة حقيقية." : "مش مربوط حقيقي لسه."}</p>
        <details class="conn-details"><summary>تفاصيل الحالة</summary>
          <p class="muted">${window.__realSession ? "الدخول نجح؛ القيم اللي الراوتر ما أثبتهاش هتظهر «غير متاح»." : "وضع تجريبي واحد: الأرقام مش قياس من راوتر."}</p></details>
        <p class="muted">الخطوات: عنوان الراوتر، بيانات الملصق، محاولة واحدة، وبعدها النتيجة. كلمة المرور للجلسة بس ومش بتتحفظ.</p>
        <button class="btn primary" id="goSetupBtn">ابدأ ربط الراوتر</button>
      </div>
      <div id="strangerSlot"></div>
      ${recoveredNote ? `<div class="card"><p class="muted" role="status">${esc(recoveredNote)}</p></div>` : ""}
      ${activeNow.length ? `<div class="card"><h2>مواعيد نشطة الآن</h2>
        ${activeNow.map((s) => `<div class="kv"><span>${esc(s.label)} — ${esc(deviceName(s.target))}
          <span class="badge warn">نشط الآن</span></span><span class="muted">لحد ${fmtMin(s.endMin)}</span></div>`).join("")}
        <p class="muted">الأجهزة المستهدفة باينة «مقطوعة بالموعد» في شاشة الأجهزة (تجريبي).</p></div>` : ""}
      ${exceeded.length ? `<div class="card"><h2>تجاوز حد الاستهلاك</h2>
        ${exceeded.map((d) => `<div class="kv"><span>${esc(d.name)} استهلك ${formatGB(d.usedGB)} من حد ${formatGB(d.quotaGB)}
          <span class="badge bad">تجاوز الحد</span></span>
          <span class="row"><button class="btn small" data-exceed-limit="${esc(d.id)}">تخفيض لـ1 ميجا</button></span></div>`).join("")}
        <p class="muted">اختار إجراء لكل جهاز؛ مفيش حظر تلقائي من غير قرارك.</p></div>` : ""}
      <div class="card">
        <div class="row between"><h2>باقة WE</h2></div>
        ${state.quota.manualRemainingGB != null
          ? `<div class="big">${formatGB(state.quota.manualRemainingGB)} <span class="muted" style="font-size:15px">متبقية — إدخال يدوي محلي</span></div>`
          : `<p class="muted">الباقة غير متاحة: مفيش مصدر موثق لسه، ومش هنختلق رقم. شوف المتبقي في My WE واكتبه في شاشة الباقة.</p>`}
      </div>
      <div class="card">
        <h2>أوضاع سريعة</h2>
        <div class="modes" role="group" aria-label="أوضاع سريعة">
          ${Object.keys(MODES).filter((k) => k !== "normal").map((k) => `
            <button class="mode ${state.mode === k ? "active" : ""}" data-mode="${k}"
              aria-pressed="${state.mode === k}">
              ${{study:"📚",night:"🌙",game:"🎮",save:"🪫"}[k]} ${MODES[k].label}
              <small>${MODES[k].prioritize ? "أولوية للجهاز الأساسي" :
                "سرعة × " + MODES[k].factor + " وبحد أقصى " + MODES[k].capMbps + " ميجا للجهاز"}</small>
            </button>`).join("")}
        </div>
        ${state.mode !== "normal" ? '<button class="btn ghost" id="modeOff" style="margin-top:12px;width:100%">إلغاء الوضع والرجوع للعادي</button>' : ""}
      </div>`;
    const goSetup = $("#goSetupBtn");
    if (goSetup) goSetup.onclick = () => {
      selectScreen("more");
      const card = $("#setupCard");
      if (card) card.scrollIntoView({ block: "start" });
      const ip = $("#routerIp"); if (ip) ip.focus({ preventScroll: true });
    };
    $$("[data-mode]").forEach((b) => b.onclick = () => setMode(b.dataset.mode));
    const off = $("#modeOff"); if (off) off.onclick = () => setMode("normal");
    $$("[data-exceed-limit]").forEach((b) => b.onclick = () => {
      const d = state.devices.find((x) => x.id === b.dataset.exceedLimit);
      if (!d) return;
      d.speedLimitMbps = 1; save();
      logAction("تخفيض سرعة " + d.name + " لـ1 ميجا بعد تجاوز حد الاستهلاك");
      toast("اتخفّضت سرعة " + d.name + " لـ1 ميجا (تجريبي)");
      renderAll();
    });
    $$("[data-exceed-block]").forEach((b) => { b.disabled = !window.__realSession; b.onclick = () => toggleBlock(b.dataset.exceedBlock); });
    const mq = $("#manualQuotaSave");
    if (mq) mq.onclick = () => {
      const v = Number($("#manualQuota").value);
      if (!Number.isFinite(v) || v < 0) { toast("اكتب رقم متبقي صالح"); return; }
      state.quota.manualRemainingGB = v; save(); toast("اتحفظ المتبقي يدويًا محليًا"); renderAll();
    };
  }
  function setMode(mode) {
    if (!MODES[mode]) return;
    state.mode = mode; save();
    logAction("تفعيل وضع: " + MODES[mode].label);
    toast("الوضع الحالي: " + MODES[mode].label);
    renderAll();
  }
  function fmtMin(m) {
    return String(Math.floor(m / 60)).padStart(2, "0") + ":" + String(m % 60).padStart(2, "0");
  }

  /* ---------- Devices ---------- */
  let deviceTab = "connected";
  let editingDeviceId = null;
  function renderDevices() {
    const list = deviceTab === "whitelist" ? [] :
      state.devices.filter((d) => d.status === deviceTab);
    $("#screen-devices").innerHTML = `
      <div class="tabs" role="tablist" aria-label="تصنيف الأجهزة">
        ${[["connected","متصلة"],["blocked","محظورة"],["whitelist","قائمة بيضاء"]].map(([k,label]) =>
          `<button role="tab" data-tab="${k}" aria-selected="${deviceTab===k}"
            class="${deviceTab===k?"active":""}">${label}</button>`).join("")}
      </div>
      <div class="card">
        ${deviceTab === "whitelist" ? `
          ${state.whitelist.length
            ? state.whitelist.map((m) => {
                const dev = state.devices.find((d) => d.mac === m);
                return `<div class="kv"><span dir="ltr">${esc(m)}</span>
                  <span>${dev ? esc(dev.name) + " " : ""}<span class="badge ok">مسموح دائمًا</span></span>
                  <button class="btn small danger" data-wl-remove="${esc(m)}" aria-label="حذف ${esc(m)} من القائمة البيضاء">حذف</button></div>`;
              }).join("")
            : '<p class="muted">القائمة البيضاء فاضية.</p>'}
          <h3>إضافة ماك يدويًا</h3>
          <label for="wlMac">عنوان MAC (أي صيغة: نقطتين أو شرطات)</label>
          <input id="wlMac" dir="ltr" autocomplete="off" placeholder="AA:BB:CC:DD:EE:FF">
          <button class="btn primary" id="wlAdd" style="margin-top:12px;width:100%">إضافة للقائمة البيضاء</button>`
          : (list.length ? list.map(deviceRow).join("") : '<p class="muted">لا أجهزة هنا الآن.</p>')}
      </div>
      <p class="muted">استهلاك الأجهزة غير متاح من مصدر موثق لسه.</p>`;
    $$("[data-tab]").forEach((b) => b.onclick = () => { deviceTab = b.dataset.tab; renderDevices(); });
    $$("[data-block]").forEach((b) => b.onclick = () => toggleBlock(b.dataset.block));
    $$("[data-limit]").forEach((b) => b.onclick = () => {
      editingDeviceId = editingDeviceId === b.dataset.limit ? null : b.dataset.limit;
      renderDevices();
      const el = $("#limitSpeed"); if (el) el.focus();
    });
    $$("[data-wl-toggle]").forEach((b) => b.onclick = () => toggleWhitelist(b.dataset.wlToggle));
    $$("[data-wl-remove]").forEach((b) => b.onclick = () => removeFromWhitelist(b.dataset.wlRemove));
    $$("[data-primary]").forEach((b) => b.onclick = () => {
      state.primaryDeviceId = b.dataset.primary; save();
      logAction("تعيين الجهاز الأساسي: " + deviceName(b.dataset.primary));
      toast("الجهاز الأساسي بقى: " + deviceName(b.dataset.primary));
      renderAll();
    });
    const wlAdd = $("#wlAdd");
    if (wlAdd) wlAdd.onclick = () => {
      const mac = normalizeMac($("#wlMac").value);
      if (!mac) { toast("عنوان MAC غير صالح"); $("#wlMac").focus(); return; }
      addToWhitelist(mac);
    };
    const saveLimits = $("#limitSave");
    if (saveLimits) saveLimits.onclick = saveDeviceLimits;
    const cancelLimits = $("#limitCancel");
    if (cancelLimits) cancelLimits.onclick = () => { editingDeviceId = null; renderDevices(); };
  }
  function addToWhitelist(mac) {
    const norm = normalizeMac(mac);
    if (!norm) { toast("عنوان MAC غير صالح"); return false; }
    if (!state.whitelist.includes(norm)) state.whitelist.push(norm);
    const dev = state.devices.find((d) => d.mac === norm);
    if (dev) dev.known = true;
    save(); logAction("إضافة للقائمة البيضاء: " + norm);
    toast("اتضاف للقائمة البيضاء" + (dev ? " وبقى معروفًا: " + dev.name : ""));
    renderAll();
    return true;
  }
  function removeFromWhitelist(mac) {
    const norm = normalizeMac(mac);
    state.whitelist = state.whitelist.filter((m) => m !== norm);
    const dev = state.devices.find((d) => d.mac === norm);
    if (dev) dev.known = false;
    save(); logAction("حذف من القائمة البيضاء: " + norm);
    toast("اتحذف من القائمة البيضاء" + (dev ? " و" + dev.name + " بقى غير معروف" : ""));
    renderAll();
  }
  function toggleWhitelist(deviceId) {
    const d = state.devices.find((x) => x.id === deviceId); if (!d) return;
    if (state.whitelist.includes(d.mac)) removeFromWhitelist(d.mac);
    else addToWhitelist(d.mac);
  }
  function deviceRow(d) {
    const qs = deviceQuotaStatus(d);
    const eff = modeEffect(d, state.mode, state.primaryDeviceId);
    const schedNow = activeSchedulesFor(state.schedules, d.id, new Date());
    const inWhitelist = state.whitelist.includes(d.mac);
    const editing = editingDeviceId === d.id;
    return `<div class="device">
      <div style="min-width:0;word-break:break-word">
        <div class="name">${esc(d.name)} ${d.known ? "" : '<span class="badge bad">غريب</span>'}
          ${isRandomMac(d.mac) ? '<span class="badge warn">ماك عشوائي</span>' : ""}
          ${inWhitelist ? '<span class="badge ok">قائمة بيضاء</span>' : ""}
          ${eff.isPrioritized ? '<span class="badge info">أولوية لعب</span>' : ""}
          ${schedNow.length && d.status === "connected" ? '<span class="badge warn">مقطوع بالموعد الآن</span>' : ""}</div>
        <div class="muted">${esc(d.type)} — <span dir="ltr">${esc(d.ip)}</span> — <span dir="ltr">${esc(d.mac)}</span></div>
        <div class="muted">الاستهلاك: ${formatGB(d.usedGB)}${qs.ok && qs.status !== "unlimited" ? " من حد " + formatGB(d.quotaGB) + " (" + qs.percent + "%)" : ""}
          — الآن: ${formatMbps(d.liveMbps)}${state.mode !== "normal" ? " ← تقديري في وضع " + esc(MODES[state.mode].label) + ": " + formatMbps(eff.estimatedLiveMbps) : ""}
          ${eff.effectiveLimitMbps ? " — حد السرعة الفعلي: " + eff.effectiveLimitMbps + " ميجا" : ""}</div>
        ${schedNow.length ? `<div class="muted">موعد نشط: ${schedNow.map((s) => esc(s.label)).join("، ")} لحد ${fmtMin(schedNow[0].endMin)}</div>` : ""}
        ${!qs.ok ? '<span class="badge bad">حد استهلاك غير صالح</span>' :
          qs.status === "exceeded" ? '<span class="badge bad">تجاوز حد الاستهلاك — راجع إجراء من الرئيسية</span>' :
          qs.status === "warn" ? '<span class="badge warn">قرب من حد الاستهلاك</span>' : ""}
        ${editing ? `<div class="card" style="margin-top:10px">
          <h3>حدود ${esc(d.name)}</h3>
          <label for="limitSpeed">حد السرعة بالميجا (0 صريح = بدون حد، الفاضي مرفوض)</label>
          <input id="limitSpeed" type="number" min="0" inputmode="decimal" value="${d.speedLimitMbps || 0}">
          <label for="limitQuota">حد الاستهلاك الشهري بالجيجا (0 صريح = بدون حد)</label>
          <input id="limitQuota" type="number" min="0" inputmode="decimal" value="${d.quotaGB || 0}">
          <div class="row" style="margin-top:12px">
            <button class="btn primary" id="limitSave">حفظ الحدود</button>
            <button class="btn ghost" id="limitCancel">إلغاء</button>
          </div></div>` : ""}
      </div>
      <div class="row" style="flex:none">
        <button class="btn small" data-limit="${esc(d.id)}" aria-expanded="${editing}">الحدود</button>
        <button class="btn small" data-wl-toggle="${esc(d.id)}">${inWhitelist ? "إزالة من البيضاء" : "قائمة بيضاء"}</button>
        ${state.primaryDeviceId !== d.id ? `<button class="btn small" data-primary="${esc(d.id)}">جعله الأساسي</button>` : ""}
      </div>
    </div>`;
  }
  async function toggleBlock(id) {
    const d = state.devices.find((x) => x.id === id); if (!d) return false;
    if (!window.__realSession || !d.known) { toast("الحظر مش متاح في التطبيق لسه"); return false; }
    if (d.status !== "blocked") {
      const ok = await confirmAction("حظر جهاز؟",
        "هيتم حظر «" + d.name + "» من الشبكة في النسخة التجريبية. تقدر ترجعه من تبويب المحظورة.");
      if (!ok) return false;
      d.status = "blocked"; logAction("حظر جهاز: " + d.name);
      toast("اتحظر: " + d.name);
    } else {
      d.status = "connected"; d.known = true; logAction("السماح لجهاز: " + d.name);
      toast("رجع للشبكة: " + d.name);
    }
    save(); renderAll();
    return true;
  }
  function saveDeviceLimits() {
    const d = state.devices.find((x) => x.id === editingDeviceId); if (!d) return;
    const sv = validateSpeedInput($("#limitSpeed").value);
    if (!sv.ok) { toast(sv.error); $("#limitSpeed").focus(); return; }
    const qv = validateDeviceQuotaInput($("#limitQuota").value);
    if (!qv.ok) { toast(qv.error); $("#limitQuota").focus(); return; }
    d.speedLimitMbps = sv.value; d.quotaGB = qv.value;
    editingDeviceId = null; save();
    logAction("تعديل حدود " + d.name + ": سرعة " + sv.value + "، استهلاك " + qv.value);
    toast("اتحفظت حدود " + d.name);
    renderAll();
  }

  /* ---------- Quota ---------- */
  function renderQuota() {
    const manual = state.quota.manualRemainingGB;
    let measured = null, hasAccess = false;
    try { hasAccess = !!(window.RouterNative && RouterNative.hasUsageAccess && RouterNative.hasUsageAccess()); } catch (e) {}
    if (hasAccess) { try { const b = RouterNative.wifiBytesMeasuredOnDevice(30); if (b >= 0) measured = b / 1073741824; } catch (e) {} }
    $("#screen-quota").innerHTML = `
      <div class="card">
        <h2>باقة WE</h2>
        <p class="muted">اشتراكك WE. إجمالي الباقة والمتبقي من حساب WE غير متاحين هنا، ومش هنخمنهم ولا ندّعي قراءة حسابك. عدّادات الراوتر غايبة لحد دليل التقاط يثبتها.</p>
        ${manual != null ? `<div class="big">${formatGB(manual)} <span class="muted" style="font-size:15px">متبقية — إدخال يدوي محلي</span></div>`
          : `<p class="muted">المتبقي غير متاح لسه. شوفه في My WE واكتبه هنا يدويًا.</p>`}
        <label for="manualQuota2">المتبقي من My WE بالجيجا (محلي بس)</label>
        <div class="row"><input id="manualQuota2" type="number" min="0" inputmode="decimal" style="flex:1"
          value="${manual == null ? "" : manual}">
        <button class="btn" id="manualQuotaSave2">حفظ</button></div>
        <button class="btn primary" id="myWeBtn" style="margin-top:12px;width:100%">افتح My WE</button>
      </div>
      <div class="card">
        <h2>مقاس على الجهاز ده</h2>
        ${measured != null
          ? `<div class="big">${formatGB(measured)}</div><p class="muted">بايتات واي فاي مقاسة على الجهاز ده آخر 30 يوم بس — مش إجمالي باقة WE ومش استهلاك البيت كله.</p>`
          : hasAccess
            ? `<p class="muted">لسه مفيش قياس متاح على الجهاز ده، فمش هنعرض رقم.</p>`
            : `<p class="muted">عشان نقيس بايتات الواي فاي على الجهاز ده بس، محتاجين إذن «الوصول لبيانات الاستخدام». من غيره مش هنعرض أي رقم.</p>
               <button class="btn" id="usageAccessBtn">فعّل إذن الوصول للاستخدام</button>
               <p class="muted">الخطوة: الإعدادات ← الوصول لبيانات الاستخدام ← راوتر الذكي ← سماح، وبعدين ارجع هنا.</p>`}
      </div>`;
    const mq2 = $("#manualQuotaSave2");
    if (mq2) mq2.onclick = () => {
      const v = Number($("#manualQuota2").value);
      if (!Number.isFinite(v) || v < 0) { toast("اكتب رقم متبقي صالح"); return; }
      state.quota.manualRemainingGB = v; save(); toast("اتحفظ المتبقي يدويًا محليًا"); renderAll();
    };
    const mw = $("#myWeBtn");
    if (mw) mw.onclick = () => {
      if (!(window.RouterNative && RouterNative.openMyWe && RouterNative.openMyWe()))
        toast("افتح تطبيق My WE بنفسك وشوف المتبقي");
    };
    const ua = $("#usageAccessBtn");
    if (ua) ua.onclick = () => {
      if (window.RouterNative && RouterNative.openUsageAccessSettings) RouterNative.openUsageAccessSettings();
      else toast("فعّل «الوصول لبيانات الاستخدام» من إعدادات أندرويد");
    };
  }
  function drawChart() {
    const c = $("#quotaChart"); if (!c || !state.quota.daily.length) return;
    const ctx = c.getContext("2d");
    const data = state.quota.daily;
    const max = Math.max.apply(null, data.concat([1]));
    const w = c.width, h = c.height, bw = w / data.length;
    ctx.clearRect(0, 0, w, h);
    data.forEach((v, i) => {
      const bh = (v / max) * (h - 28);
      ctx.fillStyle = i === data.length - 1 ? "#e17103" : "#3d5a80";
      const x = w - (i + 1) * bw + 4;
      ctx.beginPath();
      if (ctx.roundRect) ctx.roundRect(x, h - bh - 18, Math.max(2, bw - 8), bh, 5);
      else ctx.rect(x, h - bh - 18, Math.max(2, bw - 8), bh);
      ctx.fill();
      ctx.fillStyle = getComputedStyle(document.body).getPropertyValue("--muted");
      ctx.font = "11px system-ui"; ctx.textAlign = "center";
      ctx.fillText(String(v), x + (bw - 8) / 2, h - 4);
    });
  }

  /* ---------- Assistant ---------- */
  function providerStatus() {
    return pickProvider([
      { name: "gemini", hasKey: !!sessionKeys.gemini, ok: true, remainingToday: null },
      { name: "groq", hasKey: !!sessionKeys.groq, ok: true, remainingToday: null },
      { name: "openrouter", hasKey: !!sessionKeys.openrouter, ok: true, remainingToday: null },
      { name: "cloudflare", hasKey: !!sessionKeys.cloudflare, ok: true, remainingToday: null }
    ]);
  }
  function pushChat(role, text) {
    state.chat.push({ role, text });
    state.chat = state.chat.slice(-MAX_CHAT);
    // No save(): chat is session-only and serializeState strips it.
  }
  function renderExample() {
    const el = $("#screen-example"); if (!el) return;
    el.innerHTML = `
      <div class="card demo-numbers">
        <h2>مثال — أرقام للتوضيح بس</h2>
        <p class="muted">الشاشة دي مثال معلّم: الأرقام دي مش من راوترك ولا من حساب WE.</p>
        <div class="grid3">
          <div class="stat"><div class="v">${formatMbps(live.down)}</div><div class="l">تحميل مثال</div></div>
          <div class="stat"><div class="v">${formatMbps(live.up)}</div><div class="l">رفع مثال</div></div>
          <div class="stat"><div class="v num" dir="ltr">${Math.round(live.signal)}%</div><div class="l">إشارة مثال</div></div>
        </div>
      </div>`;
  }
  function renderAssistant() { const el=$("#screen-assistant"); if(!el) return;
    const p = providerStatus();
    const secondary = state.devices.find((d) => d.id === "d4") || state.devices[0];
    $("#screen-assistant").innerHTML = `
      <div class="card">
        <h2>المساعد — قواعد محلية</h2>
        <p class="muted">مساعد محلي بقواعد داخل التطبيق، من غير مفتاح ومن غير أي طلب خارجي. اسأله عن الربط والتقرير والباقة والحظر.</p>
        <div class="chips">
          ${["الباقة فاضل فيها كام؟", "النت بطيء ليه؟", "شغّل وضع المذاكرة", "مين متصل؟", "اختبار سرعة"].map(
            (c) => `<button class="chip" data-chip="${esc(c)}">${esc(c)}</button>`).join("")}
        </div>
        <div class="chat" id="chatBox" role="log" aria-live="polite" aria-label="محادثة المساعد">
          ${state.chat.map((m) => `<div class="msg ${m.role === "bot" ? "bot" : "user"}">${esc(m.text)}</div>`).join("") ||
            `<div class="msg bot">أهلًا بيك. جرّب تقولي: «قلل سرعة ${esc(secondary.name)} لـ5» أو «احظر الجهاز غير معروف» أو اسألني عن الباقة.</div>`}
        </div>
        ${pendingCommand ? `<p class="muted" role="status">مستني ردك على السؤال اللي فات — أو اكتب «الغي» للإلغاء.</p>` : ""}
        <div class="row">
          <label for="chatInput" class="muted" style="margin:0">أمرك للمساعد</label>
          <input id="chatInput" type="text" placeholder="اكتب أمرك بالعربي…" style="flex:1" autocomplete="off">
          <button class="btn primary" id="chatSend">إرسال</button>
          <button class="btn ghost" id="chatClear">مسح المحادثة</button>
        </div>
        <p class="muted">المحادثة للجلسة الحالية فقط ومش بتتحفظ ولا بتتصدر؛ ما تكتبش فيها كلمة مرور أو مفتاح.</p>
      </div>`;
    $$("[data-chip]").forEach((b) => b.onclick = () => sendChat(b.dataset.chip));
    $("#chatSend").onclick = () => { const v = $("#chatInput").value; $("#chatInput").value = ""; sendChat(v); };
    $("#chatClear").onclick = async () => {
      if (!state.chat.length) { toast("المحادثة فاضية أصلًا"); return; }
      if (!await confirmAction("مسح المحادثة؟", "هتتمسح رسائل المساعد المحفوظة محليًا.")) return;
      state.chat = []; pendingCommand = null; save();
      toast("اتمسحت المحادثة"); renderAssistant();
    };
    $("#chatInput").addEventListener("keydown", (e) => { if (e.key === "Enter") $("#chatSend").click(); });
    const box = $("#chatBox"); if (box) box.scrollTop = box.scrollHeight;
  }
  async function sendChat(raw) {
    const text = String(raw || "").trim();
    if (!text) return;
    const localAnswer = (() => {
      if (/تقرير|تشخيص/.test(text)) return "من «المزيد» اضغط «صدّر التقرير» في أي وقت، ولو محاولة فشلت هيظهر زرار بارز في شاشة الفشل. التقرير من غير كلمة مرور أو توكن.";
      if (/التقاط|capture/i.test(text)) return "الالتقاط اليدوي مرة واحدة من شاشة الإعداد أو الفشل: قراءة صفحة وسكريبتات وتوكن منقاة، من غير كلمة مرور ومن غير إرسال دخول.";
      if (/اربط|ربط|دخول/.test(text)) return "من الرئيسية «ابدأ ربط الراوتر»: العنوان، بيانات الملصق، محاولة واحدة، وبعدها النتيجة وفترة الانتظار.";
      if (/باقة|متبقي/.test(text)) return state.quota.manualRemainingGB != null
        ? "المتبقي اللي دخلته يدويًا: " + formatGB(state.quota.manualRemainingGB) + " (محلي بس)."
        : "الباقة غير متاحة من مصدر موثق لسه؛ تقدر تدخل المتبقي يدويًا من الرئيسية وهيتحفظ محليًا بس.";
      if (/حظر|احظر/.test(text)) return window.__realSession
        ? "الحظر متاح للأجهزة المعروفة بس بعد الجلسة الحقيقية."
        : "الحظر معطّل لحد ما تحصل جلسة حقيقية ويبقى الجهاز معروفًا.";
      if (/مفتاح|api/i.test(text)) return "مفيش مفتاح مطلوب؛ المساعد قواعد محلية داخل التطبيق.";
      return null;
    })();
    if (localAnswer) { pushChat("user", text); pushChat("bot", localAnswer); renderAll(); return; }
    pushChat("user", text);
    renderAssistant();
    const cmd = parseCommand(text, state.devices, pendingCommand);
    const reply = await executeCommand(cmd);
    pushChat("bot", reply);
    renderAll();
  }
  /* Every sensitive action actually goes through requiresConfirmation. */
  async function confirmSensitive(cmd, label) {
    if (!requiresConfirmation(cmd.action)) return true;
    return confirmAction("إجراء حساس: " + label,
      label + " إجراء حساس. في النسخة التجريبية لن يحدث اتصال حقيقي بالراوتر. أكمل كتجربة؟");
  }
  async function executeCommand(cmd) {
    if (cmd.needsValue || cmd.needsDevice) {
      pendingCommand = cmd;
      if (cmd.error) return cmd.error + ". جرّب قيمة تانية أو اكتب «الغي».";
      if (cmd.action === "set_speed_limit" && cmd.needsValue)
        return "أخلي سرعة «" + cmd.deviceName + "» كام ميجا؟ (رقم، أو 0 لبدون حد)";
      if (cmd.action === "set_speed_limit" && cmd.needsDevice)
        return "أي جهاز؟ اكتب اسمه" + (cmd.valueMbps != null ? " وهنخلي سرعته " + cmd.valueMbps + " ميجا." : ".");
      if (cmd.action === "block_device" && cmd.needsDevice) return "أحظر أي جهاز؟ اكتب اسمه بالظبط.";
      if (cmd.action === "change_wifi_name") return "اسم الشبكة الجديد يبقى إيه؟ (لحد 32 حرف)";
      if (cmd.action === "change_dns") return "أغيّر DNS لأي مزود؟ Google ولا Cloudflare ولا OpenDNS ولا مزود الخدمة؟";
      return "محتاج معلومة إضافية لإكمال الأمر، أو اكتب «الغي».";
    }
    pendingCommand = null;
    switch (cmd.action) {
      case "cancelled": return "تمام، لغيت الأمر اللي كان مستني.";
      case "negated": return "فهمت إنك بتقول ما أعملش كده، فما نفذتش حاجة. لو قصدك التنفيذ اكتبه بصيغة طلب مباشرة.";
      case "question": return "ده سؤال عن الإجراء مش طلب تنفيذ، فما نفذتش حاجة. لو عايز أنفذ اكتبه كأمر مباشر وهيتطلب تأكيدك لو حساس.";
      case "ambiguous":
        return cmd.reason === "multiple_devices"
          ? "فيه أكتر من جهاز مذكور (" + (cmd.candidates || []).join("، ") + "). حدد جهازًا واحدًا في كل أمر."
          : "الأمر فيه أكتر من طلب في نفس الجملة. ابعتهم واحد واحد عشان ما أغلطش.";
      case "quota_query": {
        const q = quota();
        if (!q.ok) return "بيانات الباقة غير صالحة: " + q.error;
        return "فاضل " + formatGB(q.remainingGB) + " من " + formatGB(q.totalGB) +
          "، ومتوسطك اليومي " + formatGB(q.avgDailyGB) +
          (q.daysUntilEmpty != null ? "، وتكفي حوالي " + q.daysUntilEmpty + " يوم" : "") +
          "، والتجديد بعد " + q.daysLeftInCycle + " يوم." +
          (q.dailyDataValid ? "" : " (بيانات يومية غير سليمة، فالتقدير مش مضمون.)");
      }
      case "diagnose_slow": {
        const d = diagnoseSlow({ signalPercent: live.signal, pingMs: live.ping, jitterMs: live.jitter,
          devices: connectedDevices(), quotaAlert: quota().alertLevel, lineStatus: "up" });
        return "أقرب أسباب من الأرقام التوضيحية الحالية:\n• " + d.causes.join("\n• ");
      }
      case "list_devices":
        return "المتصلين دلوقتي (تجريبي):\n" + connectedDevices().map((d) =>
          "• " + d.name + " — " + formatGB(d.usedGB) + (d.known ? "" : " (غريب!)")).join("\n");
      case "device_speed_query": {
        const d = state.devices.find((x) => x.id === cmd.deviceId);
        if (!d) return "الجهاز ده مش موجود في القائمة.";
        const eff = modeEffect(d, state.mode, state.primaryDeviceId);
        return "سرعة «" + d.name + "» اللحظية التوضيحية " + formatMbps(d.liveMbps) +
          (state.mode !== "normal" ? "، وتقديريًا في وضع " + MODES[state.mode].label + " تبقى " + formatMbps(eff.estimatedLiveMbps) : "") +
          (eff.effectiveLimitMbps ? "، وحدها الفعلي " + eff.effectiveLimitMbps + " ميجا." : "، ومن غير حد سرعة.");
      }
      case "set_mode":
        setMode(cmd.mode);
        return "تمام، فعّلت وضع " + MODES[cmd.mode].label + ".";
      case "block_device": {
        if (!await confirmSensitive(cmd, "حظر «" + cmd.deviceName + "»")) return "تمام، ما حظرتوش.";
        const d = state.devices.find((x) => x.id === cmd.deviceId);
        if (d) { d.status = "blocked"; save(); logAction("المساعد حظر: " + d.name); }
        return "اتحظر «" + cmd.deviceName + "» في النسخة التجريبية.";
      }
      case "unblock_device": {
        const d = state.devices.find((x) => x.id === cmd.deviceId);
        if (d) { d.status = "connected"; d.known = true; save(); logAction("المساعد سمح بـ: " + d.name); }
        return "رجّعت «" + cmd.deviceName + "» للشبكة.";
      }
      case "set_speed_limit": {
        const v = validateSpeedInput(cmd.valueMbps);
        if (!v.ok) return v.error;
        const d = state.devices.find((x) => x.id === cmd.deviceId);
        if (d) { d.speedLimitMbps = v.value; save(); logAction("المساعد حدد سرعة " + d.name + " بـ" + v.value); }
        return "تمام، حد سرعة «" + cmd.deviceName + "» بقى " +
          (v.value === 0 ? "بدون حد" : v.value + " ميجا") + ".";
      }
      case "guest_on": turnGuestOn(); return "شغّلت شبكة الضيوف (تجريبي) بباسورد مؤقت للجلسة؛ هتلاقيه وQR في المزيد.";
      case "guest_off": turnGuestOff(); return "قفّلت شبكة الضيوف واختفى QR والباسورد المؤقت.";
      case "change_dns": {
        if (!await confirmSensitive(cmd, "تغيير DNS")) return "تمام، ما غيّرتوش.";
        state.dns = cmd.provider; save(); logAction("المساعد غيّر DNS إلى " + cmd.provider);
        return "اتحفظ اختيار DNS: " + cmd.provider + " (تجريبي، لا اتصال حقيقي).";
      }
      case "change_wifi_name": {
        if (!await confirmSensitive(cmd, "تغيير اسم الشبكة إلى «" + cmd.newName + "»"))
          return "تمام، ما غيّرتوش.";
        state.wifi.ssid = cmd.newName; save(); logAction("المساعد غيّر اسم الشبكة (تجريبي)");
        return "اسم الشبكة بقى «" + cmd.newName + "» في النسخة التجريبية.";
      }
      case "speed_test":
        return "التحميل اللحظي التوضيحي دلوقتي " + formatMbps(live.down) +
          ". اختبار أطول من شاشة المزيد ← اختبار السرعة.";
      case "removed_control":
        return (cmd.control === "factory_reset" ? "ضبط المصنع" : "إعادة تشغيل الراوتر") +
          " اتشال من التطبيق: مفيش endpoint كتابة مثبت من صفحات الراوتر الحقيقية، ومش هنخمن مسار خطر على جهازك. لو احتجته اعمله من صفحة الراوتر نفسها بوعي كامل.";
      case "change_wifi_password": case "cut_all": {
        const labels = { change_wifi_password: "تغيير كلمة مرور الواي فاي", cut_all: "قطع النت عن الكل" };
        if (!await confirmSensitive(cmd, labels[cmd.action])) return "تمام، لغيت الإجراء.";
        logAction("إجراء حساس تجريبي: " + labels[cmd.action]);
        return "اتسجل «" + labels[cmd.action] + "» كإجراء تجريبي فقط، من غير أي اتصال حقيقي بالراوتر.";
      }
      default:
        return "مش فاهم الأمر ده لسه. جرّب: «الباقة فاضل فيها كام؟»، «قلل سرعة " +
          (state.devices[3] ? state.devices[3].name : "جهاز") + " لـ5»، «شغّل وضع النوم»، «مين متصل؟».";
    }
  }
  function turnGuestOn() {
    state.guest.on = true;
    if (!guestSessionPassword) guestSessionPassword = generateDemoPassword();
    guestExpiresAt = Date.now() + state.guest.minutes * 60000;
    save(); logAction("تشغيل شبكة الضيوف");
  }
  function turnGuestOff() {
    state.guest.on = false;
    guestSessionPassword = ""; guestExpiresAt = null;
    save(); logAction("إيقاف شبكة الضيوف");
  }

  /* ---------- More ---------- */
  function renderMore() {
    const capBadge = (s) => s === "expected" ? '<span class="badge ok">متوقع دعمه</span>'
      : s === "estimated" ? '<span class="badge warn">تقديري</span>'
      : '<span class="badge info">غير مؤكد</span>';
    const now = new Date();
    $("#screen-more").innerHTML = `
      <div class="card" id="setupCard">
        <h2>ربط الراوتر والإعداد التجريبي</h2>
        <ol class="journey" aria-label="خطوات ربط الراوتر">
          <li class="current"><b>1</b><span>عنوان الراوتر</span></li>
          <li><b>2</b><span>بيانات الملصق</span></li>
          <li><b>3</b><span>محاولة واحدة</span></li>
          <li><b>4</b><span>النتيجة والانتظار</span></li>
        </ol>
        <p class="muted">شكل راوترك مطابق غالبًا لـ <strong><bdi dir="ltr">ZTE ZXHN H168N</bdi></strong> بتاع <bdi dir="ltr">WE</bdi>، وده ترجيح من الشكل مش تأكيد.
        أكّد الموديل من الملصق اللي على ضهر الجهاز قبل أي ربط حقيقي.</p>
        <div class="demo-login-notice" role="note" aria-label="تنبيه: الفرق بين الحفظ التجريبي والربط الحقيقي">
          <strong>⚠ عندك اختيارين:</strong>
          «حفظ تجريبي» بيحفظ العنوان واسم المستخدم شكليًا من غير أي اتصال.
          و«محاولة ربط حقيقي» بيتصل بصفحة راوترك على الشبكة المحلية بس،
          وكلمة المرور <strong>للجلسة دي بس: بتروح للراوتر نفسه، ومش بتتحفظ ومش بتتبعت لأي خادم خارجي</strong>،
          ومش هنغيّر أي إعداد في الراوتر.
        </div>
        <label for="modelConfirmed"><input type="checkbox" id="modelConfirmed" ${state.router.modelConfirmed ? "checked" : ""} style="width:auto">
          أكّدت الموديل من ملصق الجهاز نفسه</label>
        <label for="routerIp">عنوان الراوتر (غالبًا 192.168.1.1)</label>
        <input id="routerIp" dir="ltr" inputmode="decimal" value="${esc(state.router.ip)}">
        <label for="routerUser">اسم مستخدم صفحة الراوتر</label>
        <input id="routerUser" dir="ltr" autocomplete="username" value="${esc(state.router.username)}" placeholder="admin غالبًا">
        <label for="routerPass">كلمة مرور إعدادات الراوتر — مش كلمة مرور الواي فاي (من الملصق غالبًا، للجلسة فقط ولا تُحفظ)</label>
        <div class="pass-row"><input id="routerPass" type="password" dir="ltr" autocomplete="off" autocorrect="off" autocapitalize="none" spellcheck="false" placeholder="Router admin password">
        <button type="button" class="btn ghost" id="toggleRouterPass" aria-pressed="false" aria-label="إظهار كلمة مرور إعدادات الراوتر">إظهار</button></div>
        <div class="row" style="margin-top:14px">
          <button class="btn" id="gatewayBtn">اكتشاف عنوان الراوتر</button>
          <button class="btn" id="scanBtn">📷 مسح باركود الملصق</button>
        </div>
        <div class="row" style="margin-top:10px">
          <button class="btn" id="testConnBtn" aria-describedby="connResult">حفظ تجريبي فقط</button>
          <button class="btn primary" id="realConnBtn" aria-describedby="connResult">محاولة ربط حقيقي بالراوتر</button>
        </div>
        <p class="conn-stage" id="connStage" role="status" aria-live="polite">المرحلة: جاهز</p>
        <p class="conn-result" id="connResult" role="status" aria-live="polite">لسه ما حصلش اتصال. وضع Demo شغال من غير اتصال بالراوتر، والربط الحقيقي اختياري بزر «محاولة ربط حقيقي».</p>
        <section class="post-login" id="postLoginData" aria-label="بيانات الراوتر بعد الدخول">
          <h3>بيانات الراوتر بعد الدخول</h3>
          <p class="muted" id="postLoginBody">غير متاح — لسه ما حصلش دخول ناجح وجرد صفحات ما بعد الدخول.</p>
          <div class="firmware-security hidden" id="firmwareSecurity" role="alert"></div>
        </section>
        <details class="conn-details"><summary>تفاصيل تقنية آمنة</summary><p id="connDetails">مفيش تشخيص لسه. التشخيص بيظهر أسماء الحقول والمسارات بس، من غير كلمة مرور أو توكن أو كوكيز.</p></details>
        <div class="conn-actions">
          <button type="button" class="btn ghost" id="connBackBtn">رجوع للرئيسية</button>
          <button type="button" class="btn ghost" id="connCancelBtn">إلغاء ومسح كلمة المرور</button>
          <button type="button" class="btn" id="connRetryBtn" disabled>إعادة المحاولة بعد الانتظار</button>
          <button type="button" class="btn" id="diagExportBtn">صدّر التقرير</button>
          <button type="button" class="btn" id="captureBtn">التقاط يدوي مرة واحدة</button>
        </div>
        <div class="diag-fail hidden" id="diagFailPrompt" role="alert">
          <strong>حصلت مشكلة في المحاولة.</strong>
          <span>صدّر تقرير تشخيصي آمن وابعته للمراجعة — من غير كلمة مرور أو توكن.</span>
          <button type="button" class="btn primary" id="diagExportFailBtn">صدّر التقرير دلوقتي</button>
          <button type="button" class="btn" id="captureFailBtn">التقاط يدوي مرة واحدة</button>
        </div>
      </div>

      <div class="card">
        <h2>الواي فاي</h2>
        <label for="ssid">اسم الشبكة (1–32 حرف)</label>
        <input id="ssid" maxlength="32" value="${esc(state.wifi.ssid)}">
        <label for="wifiPass">باسورد جديد (اتركه فاضي لو مش هتغير؛ 8 حروف على الأقل، ولا يُحفظ)</label>
        <input id="wifiPass" type="password" autocomplete="new-password" placeholder="••••••••">
        <label for="wifiPower">قوة الإشارة: <span id="wifiPowerVal" dir="ltr">${state.wifi.signalPower}%</span></label>
        <input id="wifiPower" type="range" min="10" max="100" step="5" value="${state.wifi.signalPower}"
          aria-label="قوة إشارة الواي فاي بالنسبة المئوية">
        <button class="btn primary" id="wifiSave" style="margin-top:12px;width:100%">حفظ إعدادات الواي فاي</button>
      </div>

      <div class="card">
        <div class="row between"><h2>شبكة الضيوف</h2>
          <label class="switch"><input type="checkbox" id="guestOn" ${state.guest.on ? "checked" : ""}
            aria-label="تشغيل شبكة الضيوف"><i></i></label></div>
        <label for="guestSsid">اسم شبكة الضيوف</label>
        <input id="guestSsid" maxlength="32" value="${esc(state.guest.ssid)}">
        <label for="guestMinutes">مدة الباسورد المؤقت بالدقائق (5–10080)</label>
        <input id="guestMinutes" type="number" min="5" max="10080" inputmode="numeric" value="${state.guest.minutes}">
        <button class="btn" id="guestSave" style="margin-top:12px;width:100%">حفظ إعدادات الضيوف</button>
        ${state.guest.on ? `
          <p class="muted">باسورد تجريبي للجلسة فقط (لا يُحفظ): <strong dir="ltr">${esc(guestSessionPassword || "—")}</strong>
          ${guestExpiresAt ? "— ينتهي حوالي " + esc(new Date(guestExpiresAt).toLocaleTimeString("ar-EG")) : ""}</p>
          <canvas class="qr" id="guestQr" width="168" height="168" role="img"
            aria-label="رمز QR تجريبي لشبكة الضيوف ${esc(state.guest.ssid)}"></canvas>
          <p class="muted" style="text-align:center">QR شكلي مولّد من اسم الشبكة والباسورد التجريبي للجلسة — مش QR اتصال حقيقي.</p>
          <button class="btn ghost" id="guestRegen" style="width:100%">توليد باسورد تجريبي جديد</button>`
        : '<p class="muted">شبكة الضيوف مقفولة: مفيش QR ولا باسورد ظاهر. شغّلها من المفتاح فوق.</p>'}
      </div>

      <div class="card">
        <h2>مواعيد النت</h2>
        ${state.schedules.length ? state.schedules.map((s) => {
          const active = scheduleActive(s, now);
          return `<div class="kv"><span>${esc(s.label)}<br>
            <span class="muted">${s.days.map((d) => DAY_NAMES[d]).join("، ")} — ${fmtMin(s.startMin)} ← ${fmtMin(s.endMin)}${s.endMin < s.startMin ? " (يعبر منتصف الليل)" : ""} — الهدف: ${esc(deviceName(s.target))}</span>
            ${active ? '<span class="badge warn">نشط الآن</span>' : s.enabled ? '<span class="badge info">غير نشط الآن</span>' : '<span class="badge">معطّل</span>'}</span>
            <span class="row">
              <label class="switch"><input type="checkbox" data-sched="${esc(s.id)}" ${s.enabled ? "checked" : ""}
                aria-label="تفعيل موعد ${esc(s.label)}"><i></i></label>
              <button class="btn small danger" data-sched-delete="${esc(s.id)}"
                aria-label="حذف موعد ${esc(s.label)}">حذف</button>
            </span></div>`;
        }).join("") : '<p class="muted">لا مواعيد بعد.</p>'}
        <h3>موعد جديد</h3>
        <label for="schedLabel">الوصف</label><input id="schedLabel" maxlength="120" placeholder="مثال: قطع النت ليلًا">
        <label for="schedTarget">الجهاز المستهدف</label>
        <select id="schedTarget">
          <option value="all">كل الأجهزة</option>
          ${state.devices.map((d) => `<option value="${esc(d.id)}">${esc(d.name)}</option>`).join("")}
        </select>
        <fieldset style="border:1px solid var(--border);border-radius:12px;margin-top:12px">
          <legend class="muted">أيام الموعد</legend>
          ${DAY_NAMES.map((name, i) => `<label for="schedDay${i}" style="display:inline-block;margin:6px">
            <input type="checkbox" id="schedDay${i}" data-sched-day="${i}" checked style="width:auto"> ${name}</label>`).join("")}
        </fieldset>
        <div class="grid2">
          <div><label for="schedStart">من</label><input id="schedStart" type="time" value="23:00"></div>
          <div><label for="schedEnd">إلى (مختلف عن البداية؛ الأصغر يعبر منتصف الليل)</label><input id="schedEnd" type="time" value="06:00"></div>
        </div>
        <button class="btn primary" id="schedAdd" style="margin-top:12px;width:100%">إضافة الموعد</button>
      </div>

      <div class="card">
        <h2>اختبار السرعة</h2>
        <div class="grid3">
          <div class="stat"><div class="v" id="stDown">—</div><div class="l">تحميل</div></div>
          <div class="stat"><div class="v" id="stUp">—</div><div class="l">رفع</div></div>
          <div class="stat"><div class="v" id="stPing">—</div><div class="l">Ping</div></div>
        </div>
        <button class="btn primary" id="speedTestBtn" style="margin-top:12px;width:100%">ابدأ اختبارًا تجريبيًا</button>
        <p class="muted">أرقام متحركة للتجربة فقط، مش قياس حقيقي لخطك.</p>
      </div>

      <div class="card">
        <h2>الحماية وDNS</h2>
        <label for="dnsSel">مزود DNS</label>
        <select id="dnsSel">
          <option value="isp" ${state.dns==="isp"?"selected":""}>مزود الخدمة (افتراضي)</option>
          <option value="opendns-family" ${state.dns==="opendns-family"?"selected":""}>OpenDNS Family — حجب محتوى ضار</option>
          <option value="cloudflare-family" ${state.dns==="cloudflare-family"?"selected":""}>Cloudflare Family — حجب محتوى ضار</option>
          <option value="google" ${state.dns==="google"?"selected":""}>Google DNS</option>
        </select>
        <button class="btn" id="secScanBtn" style="margin-top:12px;width:100%">فحص أمان تجريبي</button>
        <div id="secResult"></div>
      </div>

      <div class="card">
        <h2>قدرات الراوتر المتوقعة</h2>
        <p class="muted">للمحول المستهدف <bdi dir="ltr">ZTE H168N</bdi> (غير مؤكد). «متوقع» لا يعني مثبتًا على جهازك؛ التأكيد بعد قراءة الملصق والاتصال الفعلي.</p>
        ${CAPABILITIES.map((c) => `<div class="kv"><span>${esc(c.label)}</span>${capBadge(c.status)}</div>`).join("")}
        <div class="row" style="margin-top:14px">
          <button class="btn" id="backupBtn">تصدير نسخة احتياطية JSON</button>
          <button class="btn" id="diagExportBtn2">صدّر التقرير التشخيصي</button>
        </div>
        <p class="muted">التصدير ملف <bdi dir="ltr">JSON</bdi> فعلي بإعدادات التجربة، من غير أي مفاتيح أو كلمات مرور.</p>
        ${window.RouterNative && RouterNative.canExport && !RouterNative.canExport()
          ? '<p class="muted" role="note">التصدير لملف في «التنزيلات» محتاج أندرويد 10 أو أحدث؛ على نسختك الإعدادات محفوظة جوه التطبيق بس.</p>' : ""}
      </div>
<div class="card">
        <h2>سجل الإجراءات</h2>
        ${state.log.length ? '<ul class="log">' + state.log.slice(0, 20).map((l) =>
          "<li>" + esc(l.text) + ' <span class="muted">' + esc(new Date(l.at).toLocaleString("ar-EG")) + "</span></li>").join("") + "</ul>"
          : '<p class="muted">لسه مفيش إجراءات مسجلة.</p>'}
        <button class="btn ghost" id="resetDemo" style="width:100%">تصفير بيانات التجربة</button>
      </div>`;
    bindMore();
    if (state.guest.on) drawFakeQr();
  }
  function drawFakeQr() {
    const c = $("#guestQr"); if (!c) return;
    const ctx = c.getContext("2d"); const n = 21, cell = c.width / n;
    let seed = 42;
    const seedText = state.guest.ssid + "|" + guestSessionPassword;
    for (const ch of seedText) seed = (seed * 31 + ch.charCodeAt(0)) % 2147483648;
    const rnd = () => { seed = (seed * 1103515245 + 12345) % 2147483648; return seed / 2147483648; };
    ctx.fillStyle = "#fff"; ctx.fillRect(0, 0, c.width, c.height);
    ctx.fillStyle = "#12233d";
    for (let y = 0; y < n; y++) for (let x = 0; x < n; x++)
      if (rnd() > 0.52) ctx.fillRect(x * cell, y * cell, cell, cell);
    [[0,0],[n-7,0],[0,n-7]].forEach(([x,y]) => {
      ctx.fillStyle = "#12233d"; ctx.fillRect(x*cell, y*cell, 7*cell, 7*cell);
      ctx.fillStyle = "#fff"; ctx.fillRect((x+1)*cell, (y+1)*cell, 5*cell, 5*cell);
      ctx.fillStyle = "#12233d"; ctx.fillRect((x+2)*cell, (y+2)*cell, 3*cell, 3*cell);
    });
  }

  function bindMore() {
    const passEl = $("#routerPass"), toggleEl = $("#toggleRouterPass");
    if (toggleEl && passEl) toggleEl.onclick = () => {
      const show = passEl.type === "password";
      passEl.type = show ? "text" : "password";
      toggleEl.textContent = show ? "إخفاء" : "إظهار";
      toggleEl.setAttribute("aria-pressed", String(show));
    };
    if (!window.__passHideBound) { window.__passHideBound = true;
      document.addEventListener("visibilitychange", () => { if (document.hidden) {
        const p = document.querySelector("#routerPass"); if (p) { p.value = ""; p.type = "password"; }
      }});
    }
    $("#modelConfirmed").onchange = (e) => { state.router.modelConfirmed = e.target.checked; save(); };
    $("#scanBtn").onclick = () => toast("مسح الباركود واجهة توضيحية في النسخة التجريبية؛ أكّد الموديل من الملصق يدويًا.");
    $("#gatewayBtn").onclick = async () => {
      const r = $("#connResult");
      let gw = "";
      try { gw = window.RouterNative ? RouterNative.gateway() : ""; } catch (e) { gw = ""; }
      if (gw && isValidIp(gw) && window.RouterNative && RouterNative.isAllowedGateway &&
          !RouterNative.isAllowedGateway(gw)) {
        r.textContent = "بوابة الشبكة الحالية " + gw + " مش من العناوين اللي التطبيق بيسمح لها بـHTTP، فما حطيناهاش في الخانة.";
        await showNoticeDialog("عنوان الشبكة مش مدعوم في التطبيق",
          "بوابة شبكتك الحالية هي " + gw + ".\n\n" +
          "التطبيق بيسمح بـHTTP لعناوين بوابات معروفة بس (زي 192.168.1.1)، وده قيد أمني مقصود ومش بيتغير من جوه التطبيق.\n\n" +
          "الخطوة الجاية: لو راوترك على عنوان تاني معروف اكتبه يدويًا، ولو هو ده عنوانه فعلًا فمحتاج إصدار جديد يضيفه بعد مراجعة. ما اتبعتش أي بيانات.");
        return;
      }
      if (gw && isValidIp(gw)) {
        $("#routerIp").value = gw;
        r.textContent = "لقينا عنوان بوابة الشبكة الحالية: " + gw + " وحطيناه في خانة عنوان الراوتر. ده غالبًا راوترك لو إنت على واي فاي البيت.";
        await showNoticeDialog("لقينا عنوان الراوتر المحتمل",
          "عنوان بوابة الشبكة الحالية هو " + gw + "، وحطيناه في خانة عنوان الراوتر.\n\n" +
          "لو إنت على واي فاي البيت فده غالبًا راوترك. اكتب اسم المستخدم وكلمة المرور من الملصق وبعدين اضغط «محاولة ربط حقيقي».");
      } else {
        r.textContent = "ما عرفناش نكتشف عنوان الراوتر تلقائيًا. تأكد إنك على واي فاي البيت، أو اكتب العنوان يدويًا (غالبًا 192.168.1.1).";
        await showNoticeDialog("ما لقيناش العنوان تلقائيًا",
          "ممكن تكون على بيانات الموبايل أو الواي فاي مقفول.\n\n" +
          "اتصل بواي فاي البيت وحاول تاني، أو اكتب عنوان الراوتر يدويًا (غالبًا 192.168.1.1).");
      }
    };
    window.__diagAttempt = window.__diagAttempt || { startedAt: null, steps: [] };
    const shareDiagnostic = () => {
      recordActivity("export","صدّر التقرير","بدء تصدير التقرير التشخيصي"); const meta = { activity: state.activity, appVersion: "unknown", build: "unknown", androidSdk: null, deviceModel: "unknown" };
      try { if (window.RouterNative && RouterNative.appVersion) meta.appVersion = RouterNative.appVersion(); } catch (e) {}
      try { if (window.RouterNative && RouterNative.buildCode) meta.build = String(RouterNative.buildCode()); } catch (e) {}
      try { if (window.RouterNative && RouterNative.androidSdk) meta.androidSdk = RouterNative.androidSdk(); } catch (e) {}
      try { if (window.RouterNative && RouterNative.deviceModel) meta.deviceModel = RouterNative.deviceModel(); } catch (e) {}
      let payload;
      try { payload = serializeDiagnosticReport(window.__diagAttempt, meta); }
      catch (e) { recordActivity("export","export-json-invalid","التقرير ما اتصدّرش لأن JSON غير صالح"); toast("ما اتصدّرش التقرير: export-json-invalid"); return; }
      try {
        if (window.RouterNative && RouterNative.shareDiagnosticReport) {
          if (!RouterNative.shareDiagnosticReport(payload))
            throw new Error(RouterNative.lastExportError ? RouterNative.lastExportError() : "unknown");
          toast("اتجهز التقرير للمشاركة بعد تنقية الأسرار");
          return;
        }
        const blob = new Blob([payload], { type: "application/json" });
        const url = URL.createObjectURL(blob); const a = document.createElement("a");
        a.href = url; a.download = "router-diagnostic.json";
        document.body.appendChild(a); a.click(); a.remove();
        setTimeout(() => URL.revokeObjectURL(url), 1000);
      } catch (e) { toast("ما قدرناش نصدّر التقرير: " + (e && e.message ? e.message : "غير معروف")); }
    };
    window.__routerCapture = (json) => { recordActivity("capture","التقاط يدوي","اكتمل الالتقاط واتجهز للمشاركة");
      try { JSON.parse(json); } catch (e) { recordActivity("export","export-json-invalid","الالتقاط ما اتصدّرش لأن JSON غير صالح"); toast("ما اتصدّرش الالتقاط: export-json-invalid"); return; }
      try { if (window.RouterNative && RouterNative.shareDiagnosticReport) RouterNative.shareDiagnosticReport(json); }
      catch (e) { toast("ما قدرناش نشارك الالتقاط"); }
    };
    ["#captureBtn", "#captureFailBtn"].forEach((sel) => {
      const b = $(sel); if (!b) return;
      b.onclick = async () => {
        const ip = $("#routerIp").value.trim();
        if (!await confirmAction("التقاط يدوي مرة واحدة؟",
          "هنقرا صفحة الراوتر وسكريبتاتها ورد التوكن بس، من غير كلمة مرور ومن غير إرسال دخول، وهنجهز JSON منقى للمشاركة.")) return;
        recordActivity("capture","التقاط يدوي مرة واحدة","بدء الالتقاط"); if (window.RouterNative && RouterNative.captureDiagnostic) RouterNative.captureDiagnostic(ip);
        else toast("الالتقاط متاح من تطبيق أندرويد بس");
      };
    });
    ["#diagExportBtn", "#diagExportBtn2", "#diagExportFailBtn"].forEach((sel) => {
      const b = $(sel); if (b) b.onclick = shareDiagnostic;
    });
    window.__routerStage = (stage, message) => {
      window.__diagAttempt.steps.push({ at: new Date().toISOString(), stage, message });
      const el = $("#connStage"); if (el) el.textContent = "المرحلة: " + message;
      const d = $("#connDetails"); if (d) d.textContent = message;
    };
    window.__routerResult = async (res) => {
      const r = $("#connResult");
      const steps = (res && res.steps) || [];
      const detail = (res && res.detail) || "";
      const titles = {
        "login-ok": "الدخول نجح ✓",
        "login-failed": "الدخول ما نجحش",
        "unreachable": "ما وصلناش للراوتر",
        "no-login-form": "وصلنا لجهاز، لكن الدخول مش متاح برمجيًا",
        "need-credentials": "محتاجين بيانات الدخول",
        "rejected": "ما كملناش المحاولة — وده لحمايتك",
        "error": "حصل خطأ أثناء المحاولة",
        "unknown-form": "صفحة الدخول مش مطابقة للصيغة المثبتة",
        "unknown-session": "النتيجة غير مؤكدة",
        "connection-cut": "الاتصال انقطع قبل أي رد",
        "cooldown": "استنى قبل محاولة جديدة",
        "busy": "في محاولة شغالة"
      };
      window.__diagAttempt = { startedAt: window.__diagAttempt.startedAt,
        finishedAt: new Date().toISOString(), verdict: res && res.verdict, detail,
        steps: mergeDiagnosticSteps(window.__diagAttempt.steps, steps),
        attemptId: (res && res.attemptId) || "", fields: (res && res.fields) || [],
        sentFields: (res && res.sentFields) || [],
        verdictMarkers: (res && res.verdictMarkers) || [], postLogin: (res && res.postLogin) || {} };
      if (res && res.verdict === "login-ok") window.__realSession = true;
      const failPrompt = $("#diagFailPrompt");
      if (failPrompt) failPrompt.classList.toggle("hidden", !res || res.verdict === "login-ok");
      r.textContent = detail || steps[steps.length - 1] || "";
      const plEl = $("#postLoginBody");
      if (plEl) {
        const pl = (res && res.postLogin) || {};
        if (res && res.verdict === "login-ok") {
          const pages = Array.isArray(pl.pages) ? pl.pages : [];
          const pb = (pl.probes) || {};
          const dsl = pb.dsl || {}, lanP = pb.lanPorts || {};
          const df = dsl.fields || {}, lf = lanP.fields || {};
          const dslLine = dsl.found
            ? "DSL: نزول " + (df.Downstream_current_rate || "غير متاح") + " / صعود " + (df.Upstream_current_rate || "غير متاح") +
              " — هامش ضوضاء " + (df.Downstream_noise_margin || "غير متاح")
            : "DSL: غير متاح — الصفحة أو الحقول مش مثبتة على الفيرموير ده";
          const lanLine = lanP.found
            ? "منافذ الشبكة (مش قائمة أجهزة): " + Object.keys(lf).map((k) => k + "=" + lf[k]).join("، ")
            : "منافذ الشبكة (مش قائمة أجهزة): غير متاح";
          const clients = (pb.named || []).filter((n) => n && n.nextPage === "Basic_clients_lua.lua")[0];
          const clientsLine = clients && clients.found
            ? "صفحة المتصلين: موجودة (اتأكدت بعلامة OBJ_CLIENTS_ID) — الحقول لسه مش موصولة"
            : "قائمة الأجهزة المتصلة: غير متاح — مفيش صفحة متصلين مثبتة على الفيرموير ده";
          plEl.textContent = "إصدار الفيرموير: " + (pl.firmware || "غير متاح — ما ظهرش في الصفحات اللي اتفحصت") +
            " | صفحات اتجابت: " + (pl.pagesFetched || 0) +
            (pages.length ? " | " + pages.map((x) => x.path + " (HTTP " + x.status + (x.title ? "، " + x.title : "") + ")").join("؛ ") : "") +
            " | " + dslLine + " | " + lanLine + " | " + clientsLine;
        } else plEl.textContent = "غير متاح — لسه ما حصلش دخول ناجح وجرد صفحات ما بعد الدخول.";
        const secEl = $("#firmwareSecurity");
        if (secEl) {
          if (res && res.verdict === "login-ok") {
            const sec = firmwareSecurity(pl.firmware || "");
            secEl.className = "firmware-security " + sec.status;
            secEl.textContent = "";
            const title = document.createElement("strong");
            const line1 = document.createElement("p");
            const line2 = document.createElement("p");
            if (sec.status === "affected") {
              title.textContent = "الفيرموير: " + sec.build + " — متأثر بـCVE-2021-21735";
              line1.textContent = "الثغرة بتسرّب بيانات PPPoE واسم الشبكة وباسورد الواي فاي من غير تسجيل دخول.";
              line2.textContent = "حدّث الفيرموير من WE؛ النسخة اللي بتصلحه V3.5.0_EG1T10_ETS أو أحدث.";
            } else if (sec.status === "fixed") {
              title.textContent = "الفيرموير: " + sec.build + " — مصلَّح من CVE-2021-21735 حسب المصدر";
              line1.textContent = "المصدر بيقول الإصلاح في V3.5.0_EG1T10_ETS، ونسختك أحدث من كده أو زيها.";
            } else if (sec.status === "gap") {
              title.textContent = "الفيرموير: " + sec.build + " — فجوة دليل في CVE-2021-21735";
              line1.textContent = "المصدر يثبت التأثر لحد EG1T4 والإصلاح في EG1T10، فمش هنقول مأمّن ولا متأثر لنسختك.";
              line2.textContent = "الأأمن تحدّث الفيرموير من WE لنسخة V3.5.0_EG1T10_ETS أو أحدث.";
            } else {
              title.textContent = "حالة CVE-2021-21735 غير مثبتة";
              line1.textContent = sec.build
                ? "الـbuild الظاهر (" + sec.build + ") مش مطابق لنمط EG1T الكامل، فمش هنحكم عليه."
                : "build الفيرموير الكامل ما ظهرش في الصفحات اللي اتفحصت، فمش هنحكم من غير دليل.";
            }
            const src = document.createElement("a");
            src.href = sec.source; src.target = "_blank"; src.rel = "noopener noreferrer";
            src.textContent = "مصدر CVE-2021-21735";
            secEl.append(title, line1);
            if (line2.textContent) secEl.append(line2);
            secEl.append(src);
          } else { secEl.className = "firmware-security hidden"; secEl.textContent = ""; }
        }
      }
      const det = $("#connDetails"); if (det) det.textContent = steps.join(" ");
      const st = $("#connStage"); if (st) st.textContent = "المرحلة: خلصت المحاولة";
      recordActivity("attempt","محاولة ربط",(res&&res.verdict||"غير معروف")+" — "+detail,{attemptId:(res&&res.attemptId)||""});
      if(res&&Array.isArray(res.routerActivity)){ state.activity=appendRouterActivity(state.activity,res.routerActivity,res.attemptId); save(); }
      logAction("محاولة ربط حقيقي: " + ((res && res.verdict) || "غير معروف"));
      await showNoticeDialog(titles[res && res.verdict] || "نتيجة محاولة الربط",
        (detail ? detail + "\n\n" : "") +
        (steps.length ? "اللي حصل بالترتيب:\n" + steps.map((x) => "• " + x).join("\n") : ""));
      applyCooldown();
    };
    // Cooldown survives navigation/re-render: re-apply on every bind, so
    // leaving and returning never shows an enabled button too early.
    function applyCooldown() {
      const btn = $("#realConnBtn"); if (!btn) return;
      let cool = 0; try { cool = window.RouterNative && RouterNative.cooldownMs ? RouterNative.cooldownMs() : 0; } catch (e) {}
      const retry = $("#connRetryBtn");
      if (cool > 0) {
        btn.disabled = true;
        btn.textContent = "استنى " + Math.ceil(cool / 1000) + " ثانية قبل محاولة جديدة";
        if (retry) { retry.disabled = true; retry.textContent = "إعادة المحاولة بعد " + Math.ceil(cool / 1000) + " ثانية"; }
        setTimeout(applyCooldown, 1000);
      } else {
        btn.disabled = false;
        btn.textContent = "محاولة ربط حقيقي بالراوتر";
        if (retry) { retry.disabled = false; retry.textContent = "إعادة المحاولة"; }
      }
    }
    applyCooldown();
    const backBtn = $("#connBackBtn");
    if (backBtn) backBtn.onclick = () => { const p = $("#routerPass"); if (p) p.value = ""; selectScreen("home"); };
    const cancelBtn = $("#connCancelBtn");
    if (cancelBtn) cancelBtn.onclick = () => {
      const p = $("#routerPass"); if (p) { p.value = ""; p.type = "password"; }
      $("#connResult").textContent = "اتلغت المحاولة قبل ما تبدأ واتمسحت كلمة المرور من الخانة. لو المحاولة اتبعتت فعلًا ما ينفعش نلغيها، واستنى نتيجتها وفترة الانتظار.";
      $("#connStage").textContent = "المرحلة: جاهز";
    };
    const retryBtn = $("#connRetryBtn");
    if (retryBtn) retryBtn.onclick = () => { const b = $("#realConnBtn"); if (b && !b.disabled) b.click(); };
    $("#realConnBtn").onclick = async () => {
      const ip = $("#routerIp").value.trim();
      const user = $("#routerUser").value;
      const pass = $("#routerPass").value;
      const r = $("#connResult");
      if (!isValidIp(ip)) {
        r.textContent = "ما حصلش اتصال: عنوان IP غير صالح.";
        await showNoticeDialog("عنوان غير صالح",
          "اكتب عنوان الراوتر المحلي زي 192.168.1.1. جرّب زرار «اكتشاف عنوان الراوتر» لو مش متأكد.");
        $("#routerIp").focus(); return;
      }
      if (window.RouterNative && RouterNative.isAllowedGateway &&
          !RouterNative.isAllowedGateway(ip)) {
        r.textContent = "ما حصلش اتصال: العنوان " + ip + " مش من عناوين البوابات المسموحة في التطبيق.";
        await showNoticeDialog("العنوان ده مش مدعوم في التطبيق",
          "التطبيق بيسمح بـHTTP لعناوين بوابات معروفة بس (زي 192.168.1.1)، وده قيد أمني مقصود ومش بيتغير من جوه التطبيق.\n\n" +
          "الخطوة الجاية: جرّب «اكتشاف عنوان الراوتر» وانت على واي فاي البيت؛ لو راوترك فعلًا على " + ip +
          " فمحتاج إصدار جديد يضيفه بعد مراجعة. ما اتبعتش أي بيانات.");
        $("#routerIp").focus(); return;
      }
      if (!user.trim() || !pass) {
        r.textContent = "ما حصلش اتصال: اسم المستخدم أو كلمة المرور فاضية.";
        await showNoticeDialog("محتاجين بيانات الدخول الأول",
          "اكتب اسم مستخدم وكلمة مرور إعدادات الراوتر من الملصق اللي على ضهر الجهاز — مش كلمة مرور الواي فاي.\n\n" +
          "كلمة المرور للجلسة دي بس: بتروح للراوتر نفسه ومش بتتحفظ.");
        $(!user.trim() ? "#routerUser" : "#routerPass").focus(); return;
      }
      const ok = await confirmAction("محاولة ربط حقيقي؟",
        "هنتصل بصفحة الراوتر على " + ip + " من شبكتك المحلية، وهنبعت اسم المستخدم وكلمة المرور للراوتر نفسه بس.\n\n" +
        (state.router.modelConfirmed ? "" :
          "تنبيه: لسه ما أكدتش الموديل من ملصق الجهاز. لو مش متأكد إن العنوان ده راوترك، إلغاء واتأكد من الملصق الأول.\n\n") +
        "كلمة المرور مش هتتحفظ ومش هتتبعت لأي خادم خارجي، ومش هنغيّر أي إعداد في الراوتر. دي محاولة دخول واحدة وقراءة حالة بس، ولو اتبعتت ما ينفعش نلغيها في النص.");
      if (!ok) { r.textContent = "اتلغت محاولة الربط قبل ما تبدأ، وما اتبعتش أي بيانات."; return; }
      state.router.ip = ip; state.router.username = user; save();
      const btn = $("#realConnBtn");
      btn.disabled = true; btn.textContent = "جاري محاولة الربط… استنى النتيجة";
      r.textContent = "جاري محاولة الاتصال بالراوتر على " + ip + " … ما تقفلش التطبيق؛ لو اتبعت الدخول ما ينفعش نلغيه، والنتيجة هتظهر هنا.";
      if (!window.RouterNative) {
        btn.disabled = false; btn.textContent = "محاولة ربط حقيقي بالراوتر";
        r.textContent = "الربط الحقيقي متاح من تطبيق أندرويد بس، مش من المتصفح.";
        await showNoticeDialog("مش متاح هنا",
          "محاولة الربط الحقيقي بتشتغل من تطبيق أندرويد بس. وضع Demo شغال عادي من غير شبكة.");
        return;
      }
      window.__diagAttempt = { startedAt: new Date().toISOString(), steps: [] };
      try { RouterNative.connect(ip, user, pass); }
      catch (e) {
        btn.disabled = false; btn.textContent = "محاولة ربط حقيقي بالراوتر";
        r.textContent = "ما قدرناش نبدأ محاولة الربط: " + e.message;
        await showNoticeDialog("ما بدأتش المحاولة", "حصل خطأ قبل الاتصال: " + e.message + "\nما اتبعتش أي بيانات.");
      } finally { $("#routerPass").value = ""; }
    };
    $("#testConnBtn").onclick = async () => {
      /* Demo only: validate BEFORE saving anything, never read/send/store
         the password, and always show an unmissable result dialog. The
         small status line under the button is a record, not the result. */
      const ip = $("#routerIp").value.trim();
      const user = $("#routerUser").value.trim();
      const r = $("#connResult");
      $("#routerPass").value = "";
      if (!isValidIp(ip)) {
        r.textContent = "ما اتحفظش حاجة: عنوان IP غير صالح. ودي نسخة Demo من غير اتصال حقيقي بالراوتر.";
        await showNoticeDialog("ما اتحفظش حاجة",
          "عنوان IP غير صالح، فما حفظناش أي بيانات. الشكل المتوقع مثال: 192.168.1.1\n\n" +
          "ومهم تعرف: دي نسخة Demo، فحتى بعد الحفظ مش هيحصل تسجيل دخول ولا اتصال حقيقي بالراوتر.\n" +
          "كلمة المرور اتمسحت من الخانة، ومش اتحفظت ومش اتبعتت لأي مكان.");
        $("#routerIp").focus(); return;
      }
      if (user.length > 64 || /\s/.test(user)) {
        r.textContent = "ما اتحفظش حاجة: اسم المستخدم غير صالح. ودي نسخة Demo من غير اتصال حقيقي بالراوتر.";
        await showNoticeDialog("ما اتحفظش حاجة",
          "اسم المستخدم غير صالح (من غير مسافات، لحد 64 حرف)، فما حفظناش أي بيانات.\n\n" +
          "ومهم تعرف: دي نسخة Demo، فحتى بعد الحفظ مش هيحصل تسجيل دخول ولا اتصال حقيقي بالراوتر.\n" +
          "كلمة المرور اتمسحت من الخانة، ومش اتحفظت ومش اتبعتت لأي مكان.");
        $("#routerUser").focus(); return;
      }
      state.router.ip = ip; state.router.username = user;
      state.setupDone = state.router.modelConfirmed;
      const saved = save();
      const saveLine = saved
        ? "اتحفظ عنوان الراوتر واسم المستخدم شكليًا داخل التطبيق بس."
        : "الحفظ المحلي فشل، فالعنوان واسم المستخدم شغالين للجلسة دي بس ومش هيفضلوا بعد الإغلاق.";
      const nextStep = state.router.modelConfirmed
        ? "إنت معلّم إنك أكّدت الموديل من الملصق. الربط الحقيقي لسه خطوة تالية محتاجة تأكيد الفيرموير وبناء محول اتصال فعلي ومراجعته."
        : "الخطوة الجاية: بص على ملصق ضهر الراوتر وأكّد الموديل بنفسك، وعلّم على خانة التأكيد بس لو شفته فعلًا. من غير الخطوة دي مفيش ربط حقيقي.";
      r.textContent = saveLine + " مفيش تسجيل دخول ولا اتصال حقيقي حصل، وكلمة المرور اتمسحت ومش اتحفظت.";
      logAction("حفظ تجريبي لعنوان راوتر " + ip + " من غير اتصال حقيقي");
      await showNoticeDialog("حفظ تجريبي بس — مفيش اتصال حقيقي",
        saveLine + "\n\n" +
        "ما حصلش تسجيل دخول، وما اتصلناش بالراوتر؛ الزر ده حفظ شكلي بس ومش بيستخدم الشبكة.\n" +
        "كلمة المرور اتمسحت من الخانة، ومش اتحفظت ومش اتبعتت لأي مكان.\n\n" +
        nextStep);
    };
    $("#wifiPower").oninput = (e) => { $("#wifiPowerVal").textContent = e.target.value + "%"; };
    $("#wifiSave").onclick = async () => {
      const ssid = $("#ssid").value.trim();
      const pass = $("#wifiPass").value;
      const power = coerceNumber($("#wifiPower").value);
      if (!ssid || ssid.length > 32) { toast("اسم الشبكة من 1 لـ32 حرف"); $("#ssid").focus(); return; }
      if (pass && pass.length < 8) { toast("باسورد الواي فاي لازم 8 حروف على الأقل"); $("#wifiPass").focus(); return; }
      if (!isNum(power) || power < 10 || power > 100) { toast("قوة الإشارة بين 10 و100"); return; }
      if (pass) {
        if (!await confirmSensitive({ action: "change_wifi_password" }, "تغيير باسورد الواي فاي")) return;
        logAction("تغيير باسورد الواي فاي (تجريبي، الباسورد نفسه لا يُحفظ)");
      }
      state.wifi.ssid = ssid;
      state.wifi.signalPower = power;
      save(); logAction("حفظ إعدادات الواي فاي");
      toast("اتحفظت إعدادات الواي فاي (تجريبي)");
      renderAll();
    };
    $("#guestOn").onchange = (e) => {
      if (e.target.checked) turnGuestOn(); else turnGuestOff();
      toast(e.target.checked ? "شبكة الضيوف شغالة (تجريبي) بباسورد جلسة" : "شبكة الضيوف مقفولة");
      renderAll();
    };
    $("#guestSave").onclick = () => {
      const ssid = $("#guestSsid").value.trim();
      const minutes = coerceNumber($("#guestMinutes").value);
      if (!ssid || ssid.length > 32) { toast("اسم شبكة الضيوف من 1 لـ32 حرف"); $("#guestSsid").focus(); return; }
      if (!Number.isInteger(minutes) || minutes < 5 || minutes > 10080) {
        toast("مدة الضيوف عدد دقائق صحيح بين 5 و10080"); $("#guestMinutes").focus(); return;
      }
      state.guest.ssid = ssid; state.guest.minutes = minutes;
      if (state.guest.on) guestExpiresAt = Date.now() + minutes * 60000;
      save(); logAction("حفظ إعدادات شبكة الضيوف");
      toast("اتحفظت إعدادات الضيوف"); renderAll();
    };
    const regen = $("#guestRegen");
    if (regen) regen.onclick = () => {
      guestSessionPassword = generateDemoPassword();
      guestExpiresAt = Date.now() + state.guest.minutes * 60000;
      logAction("توليد باسورد ضيوف تجريبي جديد للجلسة");
      renderAll();
    };
    $$("[data-sched]").forEach((cb) => cb.onchange = () => {
      const s = state.schedules.find((x) => x.id === cb.dataset.sched);
      if (s) { s.enabled = cb.checked; save();
        logAction((cb.checked ? "تفعيل" : "تعطيل") + " موعد: " + s.label); renderAll(); }
    });
    $$("[data-sched-delete]").forEach((b) => b.onclick = async () => {
      const s = state.schedules.find((x) => x.id === b.dataset.schedDelete);
      if (!s) return;
      if (!await confirmAction("حذف موعد؟", "هيتم حذف «" + s.label + "» نهائيًا من التجربة.")) return;
      state.schedules = state.schedules.filter((x) => x.id !== s.id);
      save(); logAction("حذف موعد: " + s.label);
      toast("اتحذف الموعد"); renderAll();
    });
    $("#schedAdd").onclick = () => {
      const label = $("#schedLabel").value.trim() || "موعد نت";
      const days = $$("[data-sched-day]").filter((cb) => cb.checked)
        .map((cb) => Number(cb.dataset.schedDay));
      const parseTime = (v) => {
        const m = /^(\d{2}):(\d{2})$/.exec(v || "");
        if (!m) return NaN;
        const h = Number(m[1]), min = Number(m[2]);
        return h <= 23 && min <= 59 ? h * 60 + min : NaN;
      };
      const sched = { id: "s" + Date.now(), label, days,
        startMin: parseTime($("#schedStart").value), endMin: parseTime($("#schedEnd").value),
        enabled: true, target: $("#schedTarget").value };
      const v = validateScheduleInput(sched);
      if (!v.ok) { toast(v.error); return; }
      state.schedules.push(sched); save(); logAction("إضافة موعد: " + label);
      toast("اتضاف الموعد" + (scheduleActive(sched, new Date()) ? " وهو نشط الآن" : ""));
      renderAll();
    };
    $("#speedTestBtn").onclick = () => {
      let step = 0;
      const iv = setInterval(() => {
        step++;
        if (!$("#stDown")) { clearInterval(iv); return; }
        $("#stDown").textContent = formatMbps(clamp(20 + step * 7 + Math.random() * 8, 0, 94));
        $("#stUp").textContent = formatMbps(clamp(3 + step * 1.1 + Math.random() * 2, 0, 19));
        $("#stPing").textContent = Math.round(clamp(38 - step * 1.4 + Math.random() * 6, 9, 60)) + "ms";
        if (step >= 10) { clearInterval(iv); logAction("اختبار سرعة تجريبي"); toast("خلص الاختبار التجريبي"); }
      }, 220);
    };
    $("#dnsSel").onchange = async (e) => {
      const next = e.target.value;
      if (!DNS_KEYS.includes(next)) { e.target.value = state.dns; return; }
      if (!await confirmSensitive({ action: "change_dns" }, "تغيير DNS")) {
        e.target.value = state.dns; return;
      }
      state.dns = next; save(); logAction("تغيير DNS إلى " + state.dns);
      toast("اتحفظ اختيار DNS (تجريبي)");
    };
    $("#secScanBtn").onclick = () => {
      const issues = [];
      if (!state.router.modelConfirmed) issues.push("موديل الراوتر لسه غير مؤكد من الملصق");
      if (connectedDevices().some((d) => !d.known)) issues.push("فيه جهاز غريب متصل");
      if (state.guest.on) issues.push("شبكة الضيوف شغالة — راجع باسوردها المؤقت");
      if (exceededDevices().length) issues.push("فيه جهاز تجاوز حد استهلاكه");
      if (!issues.length) issues.push("لا ملحوظات واضحة في البيانات التجريبية");
      $("#secResult").innerHTML = '<ul class="log">' + issues.map((i) => "<li>" + esc(i) + "</li>").join("") + "</ul>";
      logAction("فحص أمان تجريبي");
    };
    $("#backupBtn").onclick = async () => {
      if (window.RouterNative && RouterNative.canExport && !RouterNative.canExport()) {
        await showNoticeDialog("التصدير غير متاح على النسخة دي",
          "تصدير الملف لـ«التنزيلات» محتاج أندرويد 10 أو أحدث.\n\n" +
          "على نسختك الإعدادات محفوظة جوه التطبيق بس، ومفيش حاجة اتصدّرت.");
        return;
      }
      /* Real JSON export of the sanitized, secret-free state. */
      const payload = JSON.stringify({
        app: "router-ai-demo", exportedAt: new Date().toISOString(),
        note: "إعدادات تجريبية بعد حذف حقول الأسرار وتنقية الأنماط المعروفة؛ راجع الملف قبل مشاركته",
        state: serializeState(state)
      }, null, 2);
      try { JSON.parse(payload); } catch (e) { recordActivity("export","export-json-invalid","النسخة ما اتصدّرتش لأن JSON غير صالح"); toast("ما اتصدّرتش النسخة: export-json-invalid"); return; }
      try {
        if (window.RouterNative && RouterNative.saveExport) {
          if (!RouterNative.saveExport(payload)) throw new Error("native export failed: " + (RouterNative.lastExportError ? RouterNative.lastExportError() : "unknown"));
          logAction("تصدير نسخة احتياطية JSON");
          toast("اتصدّرت نسخة JSON في التنزيلات بعد تنقية الأسرار المعروفة؛ راجعها قبل المشاركة");
          return;
        }
        const blob = new Blob([payload], { type: "application/json" });
        const url = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = url; a.download = "router-ai-backup.json";
        document.body.appendChild(a); a.click(); a.remove();
        setTimeout(() => URL.revokeObjectURL(url), 1000);
        logAction("تصدير نسخة احتياطية JSON");
        toast("اتصدّرت نسخة JSON بعد تنقية الأسرار المعروفة؛ راجعها قبل المشاركة");
      } catch (e) {
        toast("فشل التصدير (" + (e && e.message ? e.message : "غير معروف") + ")؛ جرّب من متصفح تاني.");
      }
    };
    $("#resetDemo").onclick = async () => {
      if (!await confirmAction("تصفير بيانات التجربة؟", "هترجع كل البيانات التجريبية لوضعها الأول .")) return;
      try { localStorage.removeItem(STORAGE_KEY); } catch (e) {}
      Object.keys(sessionKeys).forEach((k) => { sessionKeys[k] = ""; });
      guestSessionPassword = ""; guestExpiresAt = null; pendingCommand = null;
      state = defaultState(); save(); renderAll();
      toast("اتصفّرت بيانات التجربة");
    };
  }

  /* ---------- Shell ---------- */
  function renderAll() {
    preserveUi(() => {
      renderHome(); renderDevices(); renderQuota(); renderExample(); renderMore();
    });
  }
  let currentScreen = "home";
  function selectScreen(name) {
    currentScreen = name;
    const btn=document.querySelector('.bottomnav button[data-screen="'+name+'"]');
    recordActivity("screen",(btn&&(btn.innerText||btn.getAttribute("aria-label"))||name).trim(),"فتح شاشة");
    $$(".bottomnav button").forEach((x) => {
      const active = x.dataset.screen === name;
      x.classList.toggle("active", active);
      if (active) x.setAttribute("aria-current", "page");
      else x.removeAttribute("aria-current");
    });
    $$(".screen").forEach((s) => s.classList.toggle("active", s.id === "screen-" + name));
  }
  $$(".bottomnav button").forEach((b) => {
    b.onclick = () => { selectScreen(b.dataset.screen); window.scrollTo(0, 0); };
  });
  /* Android back: close an open dialog first (cancelling it), then return
     home; report false only on home with no dialog, so the app can exit. */
  window.__routerBack = () => {
    if (!$("#modal").classList.contains("hidden")) { closeModal(false); return true; }
    if (currentScreen !== "home") { selectScreen("home"); window.scrollTo(0, 0); return true; }
    return false;
  };
  function applyTheme() {
    document.body.classList.toggle("light", state.theme === "light");
    const btn = $("#themeBtn");
    btn.textContent = state.theme === "light" ? "☀️" : "🌙";
    btn.setAttribute("aria-label", state.theme === "light" ? "الوضع الليلي" : "الوضع النهاري");
    btn.setAttribute("aria-pressed", state.theme === "light");
  }
  $("#themeBtn").onclick = () => {
    state.theme = state.theme === "light" ? "dark" : "light"; save(); applyTheme();
  };

  if (state.guest.on && !guestSessionPassword) {
    /* Guest was on before reload: fresh session password, never restored. */
    guestSessionPassword = generateDemoPassword();
    guestExpiresAt = Date.now() + state.guest.minutes * 60000;
  }
  if (recoveredNote) save(); // purge corrupt/secret-bearing blob immediately
  applyTheme();
  const demoChip = $("#demoChip");
  if (demoChip) demoChip.onclick = () => {
    const d = $("#demoDetails"); const open = d.classList.toggle("hidden") === false;
    demoChip.setAttribute("aria-expanded", String(open));
  };
  selectScreen("home");
  renderAll();
  if (recoveredNote) toast(recoveredNote);

  /* Stranger-device alert (demo): cancelling the block confirmation keeps
     the alert and the unhandled state — it must not silently dismiss. */
  function showStrangerAlert() {
    const stranger = state.devices.find((d) =>
      d.status === "connected" &&
      strangerDecision(d, state.whitelist).stranger && !d.known);
    if (!stranger || state.strangerHandled) return;
    $("#strangerInfo").textContent = stranger.name + " — " + stranger.ip + " — " + stranger.mac +
      (isRandomMac(stranger.mac) ? " (ماك عشوائي)" : "");
    /* الترتيب: بطاقة الربط أولًا بعد البانر، والتحذير صف مضغوط بعدها */
    const slot = $("#strangerSlot"), alertEl = $("#strangerAlert");
    if (slot && alertEl.parentNode !== slot) slot.appendChild(alertEl);
    alertEl.classList.remove("hidden");
    const toggle = $("#strangerToggle"), details = $("#strangerDetails");
    if (toggle && details) toggle.onclick = () => {
      const open = details.classList.toggle("hidden") === false;
      toggle.setAttribute("aria-expanded", String(open));
      alertEl.classList.toggle("open", open);
    };
    const sb=$("#strangerBlock"); if(sb) sb.onclick = async () => {
      $("#strangerAlert").classList.add("hidden");
      const done = await toggleBlock(stranger.id);
      if (done) {
        state.strangerHandled = true; save();
      } else {
        toast("ما اتحظرش؛ التنبيه لسه موجود لحد ما تقرر");
        showStrangerAlert();
      }
    };
    $("#strangerAllow").onclick = () => {
      state.strangerHandled = true;
      $("#strangerAlert").classList.add("hidden");
      addToWhitelist(stranger.mac);
      logAction("السماح للجهاز الغريب وإضافته للقائمة البيضاء: " + stranger.name);
      toast("بقى جهازًا معروفًا وفي القائمة البيضاء");
    };
  }
  setTimeout(showStrangerAlert, 2500);
}
