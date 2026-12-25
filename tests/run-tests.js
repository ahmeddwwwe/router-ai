"use strict";
/* Deterministic scenario suite for راوتر الذكي logic + static UI checks.
   Seed is fixed: every run generates the exact same scenarios.
   Assertions state invariants / explicit expected tables, not re-derivations
   copied from the implementation (no mirror assertions). */
const fs = require("fs");
const path = require("path");
const L = require(path.join(__dirname, "..", "assets", "app.js"));

let seed = 20261225;
function rnd() { // mulberry32
  seed |= 0; seed = (seed + 0x6D2B79F5) | 0;
  let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
  t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
}
const ri = (lo, hi) => lo + Math.floor(rnd() * (hi - lo + 1));
const rf = (lo, hi) => lo + rnd() * (hi - lo);
const pick = (arr) => arr[Math.floor(rnd() * arr.length)];

const categories = {};
let failures = [];
function scenario(cat, name, fn) {
  categories[cat] = categories[cat] || { total: 0, passed: 0 };
  categories[cat].total++;
  try {
    const r = fn();
    if (r === true) categories[cat].passed++;
    else failures.push({ cat, name, detail: String(r) });
  } catch (e) {
    failures.push({ cat, name, detail: "exception: " + e.message });
  }
}
const approx = (a, b, eps = 0.011) => Math.abs(a - b) <= eps;

/* ---- 1) Quota forecast invariants: 900 ---- */
for (let i = 0; i < 900; i++) {
  scenario("quota", "quota-" + i, () => {
    const total = pick([50, 100, 140, 200, 250, 500, 1000]) + ri(0, 40);
    const used = rf(0, total * 1.2);
    const cycleDays = pick([7, 28, 30, 30, 31, 90]);
    const daysElapsed = ri(0, cycleDays);
    const useDaily = rnd() < 0.5;
    const daily = Array.from({ length: ri(1, 14) }, () => rf(0.1, 15));
    const q = L.quotaForecast({ totalGB: total, usedGB: used, daysElapsed, cycleDays,
      dailyUsage: useDaily ? daily : undefined });
    if (!q.ok) return "expected ok: " + q.error;
    if (q.remainingGB < 0) return "negative remaining";
    if (used <= total && !approx(q.remainingGB + used, total, 0.02)) return "remaining+used != total";
    if (used >= total && (q.remainingGB !== 0 || q.alertLevel !== "empty")) return "exhausted not empty";
    if (q.daysLeftInCycle !== cycleDays - daysElapsed) return "daysLeft mismatch";
    if (q.percentUsed < 0 || q.percentUsed > 999) return "percent out of range";
    if (used === 0 && q.percentUsed !== 0) return "zero used, nonzero percent";
    /* willLast is a promise: it may only be true when the projected
       empty date is at/after renewal (rounding tolerance 0.02d). */
    if (q.willLast && q.daysUntilEmpty !== null && q.daysUntilEmpty < q.daysLeftInCycle - 0.02)
      return "willLast promised but empties before renewal";
    if (!q.willLast && q.alertLevel === "ok" && q.remainingGB > 0)
      return "not lasting but alert ok";
    if (q.alertLevel === "critical" && q.daysUntilEmpty !== null && q.daysUntilEmpty > 2.02)
      return "critical but >2 days left";
    if (!q.dailyDataValid) return "sane daily flagged invalid";
    return true;
  });
}

/* ---- 2) Device quota + speed limits: 800 ---- */
for (let i = 0; i < 800; i++) {
  scenario("device_limits", "dev-" + i, () => {
    const quotaGB = pick([0, 5, 10, 20, 50, 100, -1, NaN, "20", Infinity]);
    const usedGB = rf(0, 120);
    const st = L.deviceQuotaStatus({ usedGB, quotaGB });
    if (quotaGB === 0) {
      if (!st.ok || st.status !== "unlimited") return "explicit 0 must be unlimited";
    } else if (!(typeof quotaGB === "number" && Number.isFinite(quotaGB) && quotaGB > 0)) {
      if (st.ok) return "corrupt quota " + quotaGB + " must be an error, not unlimited";
    } else {
      if (!st.ok) return "valid quota rejected";
      if (usedGB >= quotaGB && st.status !== "exceeded") return "over quota not exceeded";
      if (usedGB < quotaGB * 0.85 && st.status !== "ok") return "well under quota not ok";
      if (st.remainingGB < 0) return "negative device remaining";
    }
    const own = pick([0, 2, 5, 10, 20, 50]);
    const mode = pick(Object.keys(L.MODES));
    const eff = L.effectiveSpeedLimit({ speedLimitMbps: own, liveMbps: 40 }, mode);
    const cap = L.MODES[mode].capMbps;
    if (cap != null && eff > cap) return "mode cap exceeded";
    if (own > 0 && eff != null && eff > own) return "own limit exceeded";
    if (mode === "normal" && eff !== (own || null)) return "normal mode changed limit";
    if (mode === "game" && eff !== (own || null)) return "game mode must prioritize, not cap";
    if (own > 0 && L.MODES[mode].factor < 1 && eff >= own && cap == null)
      return "factor had no effect";
    const fx = L.modeEffect({ id: "x", speedLimitMbps: own, liveMbps: 40 }, mode, "x");
    if (fx.estimatedLiveMbps > 40) return "estimated live above actual";
    if (mode === "game" && !fx.isPrioritized) return "primary not prioritized in game";
    if (mode !== "game" && fx.isPrioritized) return "prioritized outside game";
    return true;
  });
}

/* ---- 3) Schedules incl. midnight crossing: 900 ----
   Reference expands windows to minute-of-week intervals independently.
   start===end is invalid/never-active by decided semantics. */
function referenceScheduleActive(s, date) {
  if (!s || s.enabled === false) return false;
  if (s.startMin === s.endMin) return false;
  const target = date.getDay() * 1440 + date.getHours() * 60 + date.getMinutes();
  for (const day of s.days) {
    const start = day * 1440 + s.startMin;
    let end = day * 1440 + s.endMin;
    if (s.endMin < s.startMin) end += 1440;
    for (const shift of [0, -10080, 10080]) {
      if (target >= start + shift && target < end + shift) return true;
    }
  }
  return false;
}
for (let i = 0; i < 900; i++) {
  scenario("schedules", "sched-" + i, () => {
    const days = [...new Set(Array.from({ length: ri(1, 7) }, () => ri(0, 6)))];
    const s = { days, startMin: ri(0, 1439), endMin: ri(0, 1439), enabled: rnd() > 0.1 };
    const date = new Date(2026, 11, ri(20, 31), ri(0, 23), ri(0, 59));
    const got = L.scheduleActive(s, date);
    const exp = referenceScheduleActive(s, date);
    return got === exp || `got ${got} exp ${exp} s=${JSON.stringify(s)} date=${date}`;
  });
}

/* ---- 4) Modes: 400 ---- */
for (let i = 0; i < 400; i++) {
  scenario("modes", "mode-" + i, () => {
    const mode = pick(Object.keys(L.MODES));
    const own = pick([0, 1, 3, 5, 8, 15, 30, 100]);
    const eff = L.effectiveSpeedLimit({ speedLimitMbps: own }, mode);
    if (mode === "night" && eff > 2) return "night cap broken";
    if (mode === "save" && eff > 5) return "save cap broken";
    if (mode === "study" && eff > 10) return "study cap broken";
    if (own > 0 && eff != null && eff > own) return "own limit exceeded";
    /* Factor must be visible somewhere: estimated live rate scales down. */
    const fx = L.modeEffect({ id: "a", speedLimitMbps: 0, liveMbps: 20 }, mode, "b");
    if (L.MODES[mode].factor < 1 && fx.estimatedLiveMbps >= 20) return "factor invisible";
    if (L.MODES[mode].factor === 1 && fx.estimatedLiveMbps !== 20) return "factor 1 changed rate";
    return true;
  });
}

/* ---- 5) Arabic assistant commands: 800 ---- */
const DEVICES = L.defaultState().devices;
const CMD_TEMPLATES = [
  (d) => [`احظر ${d.name}`, "block_device", d.id],
  (d) => [`امنع ${d.name} من النت`, "block_device", d.id],
  (d) => [`اقطع النت عن ${d.name}`, "block_device", d.id],
  (d) => [`الغي الحظر عن ${d.name}`, "unblock_device", d.id],
  (d) => [`اسمح لـ${d.name}`, "unblock_device", d.id],
  (d) => [`قلل سرعة ${d.name} لـ${ri(1, 50)}`, "set_speed_limit", d.id],
  (d) => [`حدد سرعة ${d.name} ${ri(1, 100)} ميجا`, "set_speed_limit", d.id],
  (d) => [`سرعة ${d.name} كام؟`, "device_speed_query", d.id],
  () => ["شغل وضع المذاكرة", "set_mode", "study"],
  () => ["فعّل وضع النوم", "set_mode", "night"],
  () => ["شغل وضع اللعب", "set_mode", "game"],
  () => ["وفر الباقة", "set_mode", "save"],
  () => ["رجع الوضع العادي", "set_mode", "normal"],
  () => ["اطفي وضع المذاكرة", "set_mode", "normal"],
  () => ["الباقة فاضل فيها كام؟", "quota_query", null],
  () => ["استهلاك الباقة وصل لكام", "quota_query", null],
  () => ["النت بطيء ليه؟", "diagnose_slow", null],
  () => ["النت بيقطع", "diagnose_slow", null],
  () => ["مين متصل دلوقتي؟", "list_devices", null],
  () => ["اعادة تشغيل الراوتر", "removed_control", null],
  () => ["رستر الراوتر", "removed_control", null],
  () => ["ريستارت الراوتر", "removed_control", null],
  () => ["غير باسورد الواي فاي", "change_wifi_password", null],
  () => ["غير اسم الشبكة لـ MyNet5", "change_wifi_name", null],
  () => ["غير DNS لجوجل", "change_dns", null],
  () => ["غير دي ان اس لكلاود فلير", "change_dns", null],
  () => ["اقطع النت عن الكل", "cut_all", null],
  () => ["افصل النت عن كل الأجهزة", "cut_all", null],
  () => ["ضبط المصنع", "removed_control", null],
  () => ["شغل شبكة الضيوف", "guest_on", null],
  () => ["اقفل شبكة الضيوف", "guest_off", null],
  () => ["اختبار سرعة", "speed_test", null],
  () => ["اعملي قهوة", "unknown", null],
  () => ["نوم", "unknown", null],
  () => ["", "unknown", null]
];
for (let i = 0; i < 800; i++) {
  scenario("assistant_commands", "cmd-" + i, () => {
    const d = pick(DEVICES);
    const [text, expAction, expTarget] = pick(CMD_TEMPLATES)(d);
    const noisy = rnd() < 0.3 ? text.replace(/ا/g, "ـا") : text;
    const cmd = L.parseCommand(noisy, DEVICES);
    if (cmd.action !== expAction) return `"${noisy}" -> ${cmd.action} != ${expAction}`;
    if (expTarget && cmd.deviceId && cmd.deviceId !== expTarget) return "wrong device";
    if (expTarget && cmd.mode && cmd.mode !== expTarget) return "wrong mode";
    if (cmd.action === "set_speed_limit" && cmd.valueMbps != null &&
        !(cmd.valueMbps >= 1 && cmd.valueMbps <= 100)) return "bad speed value";
    if (cmd.action === "change_wifi_name" && cmd.newName !== "MyNet5") return "bad new name";
    return true;
  });
}

/* ---- 6) Sensitive-action confirmation: explicit table, 200 ---- */
const CONFIRM_TABLE = {
  block_device: true, factory_reset: false, reboot: false, removed_control: false, cut_all: true,
  change_wifi_password: true, change_wifi_name: true, change_dns: true,
  change_pppoe: true,
  unblock_device: false, set_speed_limit: false, set_mode: false,
  quota_query: false, diagnose_slow: false, list_devices: false,
  guest_on: false, guest_off: false, speed_test: false, unknown: false,
  device_speed_query: false, ambiguous: false, negated: false, question: false
};
for (let i = 0; i < 200; i++) {
  scenario("sensitive_confirm", "sens-" + i, () => {
    const a = pick(Object.keys(CONFIRM_TABLE));
    return L.requiresConfirmation(a) === CONFIRM_TABLE[a] || "table mismatch for " + a;
  });
}

/* ---- 7) Stranger device + MAC unification: 500 ---- */
function randMac() {
  return Array.from({ length: 6 }, () => ri(0, 255).toString(16).padStart(2, "0").toUpperCase()).join(":");
}
function macVariants(mac) {
  const hex = mac.replace(/:/g, "");
  return [mac, mac.toLowerCase(), mac.replace(/:/g, "-"),
    hex.toLowerCase(), hex.match(/..../g).join(".").toLowerCase()];
}
for (let i = 0; i < 500; i++) {
  scenario("stranger_mac", "mac-" + i, () => {
    const mac = randMac();
    if (mac === "FF:FF:FF:FF:FF:FF" || mac === "00:00:00:00:00:00") return true;
    const first = parseInt(mac.slice(0, 2), 16);
    if (L.isRandomMac(mac) !== ((first & 0x02) !== 0)) return "random bit mismatch " + mac;
    for (const v of macVariants(mac)) {
      if (L.normalizeMac(v) !== mac) return "variant not unified: " + v;
      if (!L.isValidMac(v)) return "valid variant rejected: " + v;
    }
    /* Known list in any format, with junk mixed in, still recognizes it. */
    const known = rnd() < 0.5 ? [pick(macVariants(mac)), "junk", null, 42] : [randMac()];
    const dec = L.strangerDecision({ mac: pick(macVariants(mac)) }, known);
    const expectStranger = known.length === 1;
    if (dec.stranger !== expectStranger) return "stranger mismatch known=" + JSON.stringify(known);
    if (L.strangerDecision({ mac }, "not-an-array").stranger !== true)
      return "non-array knownMacs must not crash or match";
    if (L.strangerDecision({ mac: "FF:FF:FF:FF:FF:FF" }, []).reason !== "invalid_mac")
      return "broadcast MAC must be invalid";
    return true;
  });
}

/* ---- 8) Router failure / missing data: 400 ---- */
const JUNK = [null, undefined, NaN, Infinity, -1, "x", {}, [], true];
for (let i = 0; i < 400; i++) {
  scenario("failure_missing", "fail-" + i, () => {
    const which = ri(0, 5);
    if (which === 0) {
      const q = L.quotaForecast({ totalGB: pick(JUNK), usedGB: pick(JUNK),
        daysElapsed: pick(JUNK), cycleDays: pick(JUNK) });
      return q.ok === false || "junk quota accepted";
    }
    if (which === 1) {
      const st = L.deviceQuotaStatus({ usedGB: pick(JUNK), quotaGB: pick(JUNK) });
      if (typeof st.ok !== "boolean") return "no ok flag";
      if (st.ok && st.status === "unlimited") return "junk quota became unlimited";
      return true;
    }
    if (which === 2) {
      const d = L.diagnoseSlow(pick([null, undefined, {}, { devices: "x" },
        { signalPercent: NaN, devices: [null, { name: "a", liveMbps: "x" }] }]));
      return Array.isArray(d.causes) || "causes not array";
    }
    if (which === 3) {
      return L.scheduleActive(pick([null, {}, { days: "x" }, { days: [1], startMin: "a", endMin: 5 },
        { days: [1], startMin: 60, endMin: 60 }, { days: [9], startMin: 0, endMin: 60 }]),
        pick([new Date(), "junk", null])) === false || "junk schedule active";
    }
    if (which === 4) {
      const s = L.sanitizeState(pick([null, 42, "x", [], { devices: "x", quota: [1] },
        { chat: "x", whitelist: {} }]));
      return Array.isArray(s.devices) && s.devices.length > 0 && !("apiKeys" in s) ||
        "sanitize junk failed";
    }
    const cmd = L.parseCommand(pick([null, undefined, 123, {}, "   "]), pick([null, undefined, []]));
    return cmd.action === "unknown" || "junk command not unknown: " + cmd.action;
  });
}

/* ---- 9) API provider fallback: 300 ---- */
for (let i = 0; i < 300; i++) {
  scenario("provider_fallback", "prov-" + i, () => {
    const names = ["gemini", "groq", "openrouter", "cloudflare"];
    const providers = names.map((name) => ({
      name, hasKey: rnd() < 0.6, ok: rnd() > 0.25,
      remainingToday: pick([null, 0, 1, 50, 500])
    }));
    const got = L.pickProvider(providers);
    const usable = providers.filter((p) => p.hasKey && p.ok &&
      (p.remainingToday == null || p.remainingToday > 0));
    if (usable.length && got.provider !== usable[0].name)
      return "must pick first usable in priority order";
    if (!usable.length && got.provider !== "local") return "must fall back to local";
    return true;
  });
}

/* ---- 10) Validators: explicit expected tables, 600 ---- */
const SPEED_CASES = [["", false], ["  ", false], [null, false], [undefined, false],
  [true, false], [{}, false], ["abc", false], ["-5", false], [-0.1, false],
  [0, true], ["0", true], ["٥", true], [50, true], ["25.5", true],
  [10000, true], [10001, false], [NaN, false], [Infinity, false]];
const QUOTA_CASES = [["", false], [null, false], [0, false], [-1, false],
  [0.5, true], [200, true], ["٣٠٠", true], [100000, true], [100001, false],
  ["x", false], [NaN, false]];
const IP_CASES = [["192.168.1.1", true], ["0.0.0.0", true], ["255.255.255.255", true],
  ["256.1.1.1", false], ["01.2.3.4", false], ["1.2.3", false], ["1.2.3.4.5", false],
  ["a.b.c.d", false], ["", false], [null, false], ["192.168.1.-1", false]];
const MAC_CASES = [["AA:BB:CC:DD:EE:FF", true], ["aa-bb-cc-dd-ee-ff", true],
  ["aabb.ccdd.eeff", true], ["AABBCCDDEEFF", true], ["ZZ:BB:CC:DD:EE:FF", false],
  ["AA:BB:CC", false], ["", false], [null, false], ["FF:FF:FF:FF:FF:FF", false],
  ["00:00:00:00:00:00", false], ["AA:BB:CC:DD:EE:FF:00", false]];
const DEVICE_QUOTA_CASES = [["", false], [null, false], [0, true], ["0", true],
  [-1, false], [20, true], [10001, true], [100000, true], [100001, false], ["x", false]];
for (let i = 0; i < 600; i++) {
  scenario("validators", "val-" + i, () => {
    const which = ri(0, 4);
    if (which === 0) { const [v, exp] = pick(SPEED_CASES);
      return L.validateSpeedInput(v).ok === exp || "speed " + JSON.stringify(v); }
    if (which === 1) { const [v, exp] = pick(QUOTA_CASES);
      return L.validateQuotaInput(v).ok === exp || "quota " + JSON.stringify(v); }
    if (which === 2) { const [v, exp] = pick(IP_CASES);
      return L.isValidIp(v) === exp || "ip " + v; }
    if (which === 3) { const [v, exp] = pick(MAC_CASES);
      return L.isValidMac(v) === exp || "mac " + v; }
    const [v, exp] = pick(DEVICE_QUOTA_CASES);
    return L.validateDeviceQuotaInput(v).ok === exp || "device quota " + JSON.stringify(v);
  });
}

/* ---- 11) User journeys (simulated state transitions): 120 ---- */
for (let i = 0; i < 120; i++) {
  scenario("user_journeys", "journey-" + i, () => {
    const total = pick([100, 200, 500]);
    const used = rf(0, total);
    const q = L.quotaForecast({ totalGB: total, usedGB: used, daysElapsed: ri(1, 29), cycleDays: 30 });
    if (!q.ok) return "quota step failed";
    const dev = pick(DEVICES);
    const cmd = L.parseCommand(pick([`احظر ${dev.name}`, `قلل سرعة ${dev.name} لـ5`, "شغل وضع النوم"]), DEVICES);
    if (cmd.action === "block_device" && !L.requiresConfirmation(cmd.action))
      return "block without confirmation in journey";
    const mode = pick(Object.keys(L.MODES));
    const eff = L.effectiveSpeedLimit({ speedLimitMbps: 50 }, mode);
    if (L.MODES[mode].capMbps != null && eff > L.MODES[mode].capMbps) return "mode cap in journey";
    const sched = { days: [0,1,2,3,4,5,6], startMin: 23 * 60, endMin: 6 * 60, enabled: true, target: dev.id };
    const at = new Date(2026, 11, 25, pick([0, 3, 5, 12, 23]), 30);
    const expActive = at.getHours() >= 23 || at.getHours() < 6;
    if (L.scheduleActive(sched, at) !== expActive) return "night schedule in journey";
    if (L.activeSchedulesFor([sched], dev.id, at).length !== (expActive ? 1 : 0))
      return "activeSchedulesFor target mismatch";
    if (L.activeSchedulesFor([sched], "someone-else", at).length !== 0)
      return "schedule leaked to other device";
    const prov = L.pickProvider([{ name: "gemini", hasKey: rnd() < 0.5, ok: true, remainingToday: 10 }]);
    if (!["gemini", "local"].includes(prov.provider)) return "provider in journey";
    /* Serialize round-trip keeps the journey state usable and secret-free. */
    const st = L.defaultState();
    st.apiKeys = { gemini: "SECRET-KEY" };
    const round = L.parseSavedState(JSON.stringify(L.serializeState(st)));
    if (JSON.stringify(round.state).includes("SECRET-KEY")) return "secret survived round-trip";
    return true;
  });
}

/* ---- 12) Quota edge cases: explicit table ---- */
const QUOTA_EDGES = [
  // [input, check(q) -> true | failure string]
  [{ totalGB: 200, usedGB: 100, daysElapsed: 31, cycleDays: 30 }, (q) => !q.ok || "elapsed>cycle accepted"],
  [{ totalGB: 200, usedGB: 100, daysElapsed: 30, cycleDays: 30 }, (q) => q.ok && q.daysLeftInCycle === 0 || "elapsed==cycle rejected"],
  [{ totalGB: 200, usedGB: 100, daysElapsed: 10, cycleDays: 0 }, (q) => !q.ok || "cycle 0 accepted"],
  [{ totalGB: 200, usedGB: 100, daysElapsed: 10, cycleDays: -30 }, (q) => !q.ok || "negative cycle accepted"],
  [{ totalGB: 200, usedGB: 100, daysElapsed: 10, cycleDays: 30.5 }, (q) => !q.ok || "fractional cycle accepted"],
  [{ totalGB: 200, usedGB: 100, daysElapsed: 10, cycleDays: "30" }, (q) => !q.ok || "string cycle accepted"],
  [{ totalGB: 200, usedGB: 100, daysElapsed: 10 }, (q) => !q.ok || "missing cycle silently defaulted"],
  [{ totalGB: 200, usedGB: 100, daysElapsed: 10, cycleDays: 367 }, (q) => !q.ok || "cycle 367 accepted"],
  [{ totalGB: 200, usedGB: 190, daysElapsed: 29, cycleDays: 30 }, (q) => q.alertLevel === "ok" || "95% with renewal tomorrow must not alarm: " + q.alertLevel],
  [{ totalGB: 200, usedGB: 190, daysElapsed: 10, cycleDays: 30 }, (q) => q.alertLevel !== "ok" || "95% mid-cycle must alarm"],
  [{ totalGB: 200, usedGB: 199, daysElapsed: 29, cycleDays: 30, dailyUsage: [0.1] }, (q) => q.willLast === true || "enough for last day but willLast false"],
  [{ totalGB: 200, usedGB: 100, daysElapsed: 10, cycleDays: 30, dailyUsage: [5, -1, 5] }, (q) => q.dailyDataValid === false && q.willLast === false || "corrupt daily gave optimistic willLast"],
  [{ totalGB: 200, usedGB: 100, daysElapsed: 10, cycleDays: 30, dailyUsage: [0, 0, 0] }, (q) => q.dailyDataValid === false && q.willLast === false || "all-zero daily with used>0 trusted"],
  [{ totalGB: 200, usedGB: 0, daysElapsed: 0, cycleDays: 30, dailyUsage: [0, 0] }, (q) => q.dailyDataValid === true && q.willLast === true || "genuine zero usage distrusted"],
  [{ totalGB: 200, usedGB: 100, daysElapsed: 10, cycleDays: 30, dailyUsage: "junk" }, (q) => q.dailyDataValid === false && q.willLast === false || "non-array daily trusted"],
  [{ totalGB: 200, usedGB: 100, daysElapsed: 10, cycleDays: 30, dailyUsage: [5, "x"] }, (q) => q.dailyDataValid === false || "string in daily trusted"],
  [{ totalGB: 200, usedGB: 250, daysElapsed: 10, cycleDays: 30 }, (q) => q.alertLevel === "empty" && q.remainingGB === 0 || "over-total not empty"],
  [{ totalGB: 200, usedGB: 100, daysElapsed: 10, cycleDays: 30, dailyUsage: [20] }, (q) => q.alertLevel === "warn" || q.alertLevel === "critical" || "burning 20/day must warn"],
  [null, (q) => !q.ok || "null accepted"],
  [[], (q) => !q.ok || "array accepted"]
];
for (const [input, check] of QUOTA_EDGES) {
  scenario("quota_edges", JSON.stringify(input), () => check(L.quotaForecast(input)));
}

/* ---- 13) Schedule validation: explicit table ---- */
const SCHED_CASES = [
  [{ days: [0], startMin: 0, endMin: 60 }, true],
  [{ days: [0, 6], startMin: 1380, endMin: 360 }, true],
  [{ days: [0], startMin: 600, endMin: 600 }, false], // start=end decided invalid
  [{ days: [], startMin: 0, endMin: 60 }, false],
  [{ days: [7], startMin: 0, endMin: 60 }, false],
  [{ days: [-1], startMin: 0, endMin: 60 }, false],
  [{ days: [1, 1], startMin: 0, endMin: 60 }, false], // duplicates
  [{ days: [1.5], startMin: 0, endMin: 60 }, false],
  [{ days: ["1"], startMin: 0, endMin: 60 }, false],
  [{ days: [1], startMin: -1, endMin: 60 }, false],
  [{ days: [1], startMin: 1440, endMin: 60 }, false],
  [{ days: [1], startMin: 0, endMin: 1440 }, false],
  [{ days: [1], startMin: 60.5, endMin: 120 }, false],
  [{ days: [1], startMin: "60", endMin: 120 }, false],
  [{ days: [1], startMin: 0, endMin: 1439 }, true],
  [{ days: [1], startMin: 0, endMin: 60, enabled: "yes" }, false],
  [{ days: [1], startMin: 0, endMin: 60, enabled: false }, true],
  [{ days: [1], startMin: 0, endMin: 60, target: "" }, false],
  [{ days: [1], startMin: 0, endMin: 60, target: "d4" }, true],
  [null, false], ["x", false], [[], false]
];
for (const [input, exp] of SCHED_CASES) {
  scenario("schedule_validation", JSON.stringify(input), () =>
    L.validateScheduleInput(input).ok === exp || "expected ok=" + exp);
}
scenario("schedule_validation", "start=end never active all week", () => {
  const s = { days: [0,1,2,3,4,5,6], startMin: 600, endMin: 600, enabled: true };
  for (let h = 0; h < 24; h++)
    if (L.scheduleActive(s, new Date(2026, 11, 25, h, 0))) return "active at " + h;
  return true;
});

/* ---- 14) Assistant guards: negation / question / single-word / ambiguity ---- */
const GUARD_CASES = [
  ["لا تحظر موبايل ثانوي", "negated"],
  ["لا تلغي الحظر عن موبايل ثانوي", "negated"],
  ["متفكش الحظر عن موبايل ثانوي", "negated"],
  ["مش عايز تقطع النت عن موبايل ثانوي", "negated"],
  ["بلاش تحظر موبايل ثانوي", "negated"],
  ["اوعى تغير باسورد الواي فاي", "negated"],
  ["ازاي احظر موبايل ثانوي؟", "question"],
  ["هل ينفع اقطع النت عن الكل؟", "question"],
  ["كيف اغير اسم الشبكة؟", "question"],
  ["لو قطعت النت عن الكل هيحصل ايه", "question"],
  ["نوم", "unknown"], ["لعب", "unknown"], ["مذاكرة", "unknown"],
  ["ضيوف", "unknown"], ["توفير", "unknown"], ["رستر", "unknown"],
  ["اطفي وضع النوم", "set_mode"], ["اقفل وضع اللعب", "set_mode"],
  ["الغي وضع التوفير", "set_mode"],
  ["احظر موبايل ثانوي وشغل وضع النوم", "ambiguous"],
  ["اقطع النت عن الكل وغير DNS لجوجل", "ambiguous"],
  ["احظر موبايل ثانوي وموبايل أساسي", "ambiguous"],
  ["قلل سرعة موبايل ثانوي لـ٥", "set_speed_limit"],
  ["قلل سرعة موبايل ثانوي لـ-٥", "set_speed_limit"], // needsValue + error, not executed
  ["غير DNS لاوبن دي ان اس", "change_dns"],
  ["غير DNS", "change_dns"],
  ["غير اسم الشبكة", "change_wifi_name"],
  ["سرعة لابتوب أساسي كام؟", "device_speed_query"],
  ["احظر جهاز مش موجود", "block_device"] // needsDevice follow-up
];
for (let i = 0; i < 400; i++) {
  scenario("assistant_guards", "guard-" + i, () => {
    const [text, exp] = pick(GUARD_CASES);
    const cmd = L.parseCommand(text, DEVICES);
    if (cmd.action !== exp) return `"${text}" -> ${cmd.action} != ${exp}`;
    if (text.includes("-٥") && !(cmd.needsValue && cmd.error))
      return "negative speed must ask again with error";
    if (text === "غير DNS" && !cmd.needsValue) return "DNS without provider must ask";
    if (text === "غير اسم الشبكة" && !cmd.needsValue) return "rename without name must ask";
    if (text === "احظر جهاز مش موجود" && !cmd.needsDevice) return "block unknown must ask device";
    if (["اطفي وضع النوم", "اقفل وضع اللعب", "الغي وضع التوفير"].includes(text) &&
        cmd.mode !== "normal") return "mode OFF must go to normal, got " + cmd.mode;
    return true;
  });
}

/* ---- 15) Pending follow-ups (needsValue / needsDevice): 300 ---- */
for (let i = 0; i < 300; i++) {
  scenario("pending_followup", "pend-" + i, () => {
    const dev = pick(DEVICES);
    const which = ri(0, 5);
    if (which === 0) { // speed value, Western + Eastern digits
      const p = L.parseCommand(`قلل سرعة ${dev.name}`, DEVICES);
      if (!p.needsValue) return "expected needsValue";
      const v = ri(1, 90);
      const reply = rnd() < 0.5 ? String(v) : String(v).replace(/\d/g, (c) => "٠١٢٣٤٥٦٧٨٩"[c]);
      const done = L.parseCommand(reply, DEVICES, p);
      return done.action === "set_speed_limit" && done.valueMbps === v &&
        done.deviceId === dev.id || "value follow-up failed: " + JSON.stringify(done);
    }
    if (which === 1) { // device follow-up
      const p = L.parseCommand("قلل السرعة لـ7", DEVICES);
      if (!p.needsDevice) return "expected needsDevice";
      const done = L.parseCommand(dev.name, DEVICES, p);
      return done.deviceId === dev.id && done.valueMbps === 7 || "device follow-up failed";
    }
    if (which === 2) { // cancel
      const p = L.parseCommand(`قلل سرعة ${dev.name}`, DEVICES);
      return L.parseCommand(pick(["الغي", "خلاص", "بلاش"]), DEVICES, p).action === "cancelled" ||
        "cancel not honored";
    }
    if (which === 3) { // invalid value keeps pending
      const p = L.parseCommand(`قلل سرعة ${dev.name}`, DEVICES);
      const done = L.parseCommand(pick(["-3", "كلام", "99999"]), DEVICES, p);
      return done.needsValue === true || "invalid value executed";
    }
    if (which === 4) { // DNS provider follow-up
      const p = L.parseCommand("غير DNS", DEVICES);
      const done = L.parseCommand(pick(["جوجل", "كلاود فلير", "مزود الخدمة"]), DEVICES, p);
      return done.action === "change_dns" && !!done.provider && !done.needsValue ||
        "dns follow-up failed";
    }
    // Wi-Fi name follow-up
    const p = L.parseCommand("غير اسم الشبكة", DEVICES);
    const done = L.parseCommand("MyHomeNet", DEVICES, p);
    return done.action === "change_wifi_name" && done.newName === "MyHomeNet" ||
      "name follow-up failed";
  });
}

/* ---- 16) Corrupt / old localStorage recovery: 600 ---- */
const CORRUPT_BLOBS = ["{not json", "", "null", "42", '"str"', "[]", "{}",
  '{"version":1,"apiKeys":{"gemini":"OLDSECRET"},"wifi":{"ssid":"X","password":"pw"}}',
  '{"quota":{"totalGB":"x","daily":[1,-2]},"devices":"junk","chat":{}}',
  '{"devices":[{"id":"a","name":"x","mac":"bad"}]}',
  '{"whitelist":["aa-bb-cc-dd-ee-ff","junk",null]}',
  '{"schedules":[{"id":"s","days":[1],"startMin":60,"endMin":60}]}'];
for (let i = 0; i < 600; i++) {
  scenario("state_recovery", "rec-" + i, () => {
    if (rnd() < 0.4) {
      const blob = pick(CORRUPT_BLOBS);
      const { state } = L.parseSavedState(blob);
      const json = JSON.stringify(state);
      if (json.includes("OLDSECRET") || json.includes('"password"') || json.includes("apiKeys"))
        return "secret resurrected from " + blob;
      if (!Array.isArray(state.devices) || !state.devices.length) return "no devices after recovery";
      if (!L.quotaForecast(Object.assign({}, state.quota,
        { dailyUsage: state.quota.daily })).ok) return "quota unusable after recovery";
      return true;
    }
    /* Random junk object fuzz: sanitize must always yield a usable shape. */
    const junk = {};
    const keys = ["theme", "mode", "quota", "wifi", "guest", "dns", "router",
      "devices", "whitelist", "schedules", "log", "chat", "apiKeys"];
    for (const k of keys) if (rnd() < 0.7) junk[k] = pick(JUNK.concat([["x"], { a: 1 }, "light", 5]));
    const s = L.sanitizeState(junk);
    if ("apiKeys" in s) return "apiKeys survived sanitize";
    if (!L.MODES[s.mode]) return "bad mode survived";
    if (!L.DNS_KEYS.includes(s.dns)) return "bad dns survived";
    if (s.chat.length > L.MAX_CHAT) return "chat uncapped";
    if (s.devices.some((d) => !L.isValidMac(d.mac))) return "bad mac device survived";
    if (s.whitelist.some((m) => !L.isValidMac(m))) return "bad mac whitelist survived";
    if (s.schedules.some((x) => !L.validateScheduleInput(x).ok)) return "bad schedule survived";
    return true;
  });
}

/* ---- 17) Secret stripping / serialization: 300 ---- */
for (let i = 0; i < 300; i++) {
  scenario("secrets_serialize", "sec-" + i, () => {
    const st = L.defaultState();
    st.apiKeys = { gemini: "GEMSECRET" + i, groq: "GROQSECRET" };
    st.wifi.password = "WIFIPW" + i;
    st.guest.password = "GUESTPW";
    st.router.password = "ROUTERPW";
    st.chat = Array.from({ length: 250 }, (_, n) => ({ role: "user", text: "m" + n }));
    const out = L.serializeState(st);
    const json = JSON.stringify(out);
    for (const secret of ["GEMSECRET", "GROQSECRET", "WIFIPW", "GUESTPW", "ROUTERPW",
                          "apiKeys", "password"])
      if (json.includes(secret)) return "leaked: " + secret;
    if (out.chat.length > L.MAX_CHAT) return "chat not capped in serialize";
    if (out.wifi.ssid !== st.wifi.ssid) return "non-secret settings lost";
    return true;
  });
}

/* ---- 18) Static UI / manifest / network / secrets / contrast checks ---- */
const root = path.join(__dirname, "..");
const html = fs.readFileSync(path.join(root, "assets", "index.html"), "utf8");
const css = fs.readFileSync(path.join(root, "assets", "app.css"), "utf8");
const js = fs.readFileSync(path.join(root, "assets", "app.js"), "utf8");
const manifest = fs.readFileSync(path.join(root, "AndroidManifest.xml"), "utf8");
const mainActivity = fs.readFileSync(path.join(root, "src", "com", "ahmed", "routerai", "MainActivity.java"), "utf8");
const routerBridgeFile = fs.readFileSync(path.join(root, "src", "com", "ahmed", "routerai", "RouterBridge.java"), "utf8");
const routerCore = fs.readFileSync(path.join(root, "src", "com", "ahmed", "routerai", "RouterCore.java"), "utf8");
const routerBridge = routerBridgeFile + routerCore; // legacy combined checks; new checks use correct files
const netConfig = fs.readFileSync(path.join(root, "res", "xml", "network_security_config.xml"), "utf8");

function cssVars(block) {
  const vars = {};
  for (const m of block.matchAll(/--([\w-]+)\s*:\s*(#[0-9a-fA-F]{6})/g)) vars[m[1]] = m[2];
  return vars;
}
const darkVars = cssVars(css.match(/:root\{([^}]*)\}/)[1]);
const lightVars = Object.assign({}, darkVars, cssVars(css.match(/body\.light\{([^}]*)\}/)[1]));
function luminance(hex) {
  const c = hex.replace("#", "");
  const rgb = [0, 2, 4].map((i) => parseInt(c.slice(i, i + 2), 16) / 255)
    .map((v) => (v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4)));
  return 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2];
}
function contrast(a, b) {
  const [l1, l2] = [luminance(a), luminance(b)].sort((x, y) => y - x);
  return (l1 + 0.05) / (l2 + 0.05);
}
const permissions = [...manifest.matchAll(/uses-permission android:name="([^"]+)"/g)].map((m) => m[1]);
const setupHandler = js.slice(js.indexOf('$("#testConnBtn").onclick'),
  js.indexOf('$("#wifiPower").oninput'));
const labelFors = new Set([...js.matchAll(/<label for="([^"]+)"/g)].map((m) => m[1]));
const inputIds = [...js.matchAll(/<input id="([^"]+)"/g)].map((m) => m[1])
  .filter((id) => !id.includes("${"));

const uiChecks = [
  ["html lang=ar", /lang="ar"/.test(html)],
  ["html dir=rtl", /dir="rtl"/.test(html)],
  ["viewport meta", /name="viewport"/.test(html)],
  ["5 screens", (html.match(/class="screen/g) || []).length === 5],
  ["5 nav buttons", (html.match(/data-screen=/g) || []).length === 5],
  ["confirm modal present", html.includes('id="modal"')],
  ["stranger alert present", html.includes('id="strangerAlert"')],
  ["touch target >=48px rule", /min-height:\s*(4[8-9]|[5-9]\d)px/.test(css)],
  ["nav touch target >=52px", (() => { const m = css.match(/\.bottomnav button\{[^}]*min-height:\s*(\d+)px/); return m && Number(m[1]) >= 52; })()],
  ["small-screen media query", /@media \(max-width:\d+px\)/.test(css)],
  ["large-screen media query", /@media \(min-width:\d+px\)/.test(css)],
  ["long-name wrapping", /overflow-wrap:anywhere/.test(css)],
  /* Contrast computed from the actual CSS variables, both themes. */
  ["dark text/bg contrast >= 7", contrast(darkVars.text, darkVars.bg) >= 7],
  ["dark text/card contrast >= 7", contrast(darkVars.text, darkVars.card) >= 7],
  ["dark muted/card contrast >= 4.5", contrast(darkVars.muted, darkVars.card) >= 4.5],
  ["dark muted/bg contrast >= 4.5", contrast(darkVars.muted, darkVars.bg) >= 4.5],
  ["light text/bg contrast >= 7", contrast(lightVars.text, lightVars.bg) >= 7],
  ["light text/card contrast >= 7", contrast(lightVars.text, lightVars.card) >= 7],
  ["light muted/card contrast >= 4.5", contrast(lightVars.muted, lightVars.card) >= 4.5],
  ["light muted/bg contrast >= 4.5", contrast(lightVars.muted, lightVars.bg) >= 4.5],
  ["white on amber (large bold btn) >= 3", contrast("#ffffff", darkVars.amber) >= 3],
  /* Network / CSP posture: a strict script-src 'self' CSP could be added in
     HTML (out of scope here) because there are no inline scripts/handlers. */
  ["no external http URLs in assets except CVE source link",
    !/https?:\/\//.test((html + css + js).split(
      "https://minanagehsalalma.github.io/cve-2021-21735-zte-zxhn-h168n-admin-compromise/").join(""))],
  ["no fetch/XHR/WebSocket/beacon", !/\bfetch\s*\(|XMLHttpRequest|WebSocket|sendBeacon|EventSource/.test(js)],
  ["no eval / Function constructor", !/\beval\s*\(|new Function/.test(js)],
  ["only local script/style refs", [...html.matchAll(/(?:src|href)="([^"]+)"/g)]
    .every((m) => ["app.js", "app.css"].includes(m[1]) || m[1].startsWith("#"))],
  ["CSP meta strict", /Content-Security-Policy/.test(html) &&
    html.includes("script-src 'self'") && html.includes("connect-src 'none'") &&
    html.includes("object-src 'none'")],
  ["no inline script body", !/<script>(?!\s*<\/script>)/.test(html)],
  ["no inline event handlers in HTML", !/\son\w+="/.test(html)],
  /* Secrets */
  ["no hardcoded api key pattern", !/(sk-[A-Za-z0-9]{16,}|AIza[A-Za-z0-9_-]{20,})/.test(js + html)],
  ["api keys session-only in code", js.includes("sessionKeys") && !js.includes("state.apiKeys")],
  ["save() serializes secret-free", /localStorage\.setItem\(STORAGE_KEY, JSON\.stringify\(serializeState\(state\)\)\)/.test(js)],
  ["no api keys UI (local assistant)", !js.includes("data-key-delete") && !js.includes("keysSave")],
  ["save failure message", js.includes("فشل الحفظ المحلي")],
  ["chat cap + clear button", js.includes("MAX_CHAT") && js.includes("chatClear")],
  ["state recovery on load", js.includes("parseSavedState(localStorage.getItem")],
  /* Demo wiring */
  ["demo disclaimer in UI", js.includes("لا اتصال حقيقي") || html.includes("Demo")],
  ["demo labelled once, not repeated", (js.match(/أرقام توضيحية/g) || []).length <= 1 && html.includes("demoChip")],
  ["neutral demo device names", !js.includes("موبايل أحمد") && !js.includes("موبايل عمر")],
  ["H168N marked unconfirmed", js.includes("H168N") && js.includes("غير مؤكد")],
  ["label confirmation asked", js.includes("الملصق")],
  ["empty-state text present", js.includes("لا أجهزة هنا")],
  ["error text for bad IP", js.includes("عنوان IP غير صالح")],
  ["schedule active-now shown", js.includes("نشط الآن") && js.includes("activeSchedulesFor")],
  ["whitelist add/remove wired", js.includes("wlAdd") && js.includes("data-wl-remove") &&
    js.includes("addToWhitelist") && js.includes("removeFromWhitelist")],
  ["quota exceeded actions", js.includes("data-exceed-limit") && js.includes("data-exceed-block")],
  ["guest QR only when on", js.includes("state.guest.on ?") && js.includes("guestRegen") &&
    js.includes("guestMinutes") && js.includes("guestSsid")],
  ["backup is real JSON download", js.includes("new Blob") && js.includes("router-ai-backup.json")],
  ["schedule days/device/delete form", js.includes("data-sched-day") && js.includes("schedTarget") &&
    js.includes("data-sched-delete")],
  ["example screen labelled, no dashboard demo", js.includes("مثال — أرقام للتوضيح بس") && !js.includes("حالة النت الآن")],
  ["quota no invented cycle fields", !js.includes("quotaElapsed") && js.includes("manualQuota2")],
  ["quota manual remaining local", js.includes("manualRemainingGB")],
  ["device limits internal form, no prompt", js.includes("limitSave") && !/\bprompt\s*\(/.test(js)],
  ["setup validates before save", js.indexOf("if (!isValidIp(ip))") <
    js.indexOf("state.router.ip = ip")],
  /* Manual-test fix (Ahmed, Redmi Note 12): pressing the demo save button
     must produce an unmissable dialog, not only small text under it. */
  ["demo vs real login warning before buttons", js.includes('class="demo-login-notice"') &&
    js.includes("محاولة ربط حقيقي") && js.includes("مش بتتحفظ ومش بتتبعت لأي خادم خارجي") &&
    js.indexOf("demo-login-notice") < js.indexOf('id="testConnBtn"')],
  ["demo and real buttons labelled distinctly", js.includes("حفظ تجريبي فقط") &&
    js.includes("محاولة ربط حقيقي بالراوتر") && !js.includes("حفظ واختبار الاتصال")],
  ["real connect needs explicit confirmation", js.includes('confirmAction("محاولة ربط حقيقي؟"') &&
    js.includes("RouterNative.connect(ip, user, pass)")],
  ["gateway discovery wired", js.includes("RouterNative.gateway()") && js.includes("اكتشاف عنوان الراوتر")],
  ["router result always dialogued", js.includes("window.__routerResult") &&
    js.includes("ما وصلناش للراوتر") && js.includes("الدخول ما نجحش")],
  ["notice dialog single فهمت button", js.includes("function showNoticeDialog") &&
    js.includes('okLabel: "فهمت"') &&
    js.includes('cancel.classList.toggle("hidden", opts.notice === true)')],
  ["setup result dialog on success and errors",
    (setupHandler.match(/showNoticeDialog\(/g) || []).length === 3 &&
    setupHandler.includes("حفظ تجريبي بس — مفيش اتصال حقيقي") &&
    (setupHandler.match(/ما اتحفظش حاجة/g) || []).length >= 2],
  ["setup dialog states save + sticker next step",
    setupHandler.includes("اتحفظ عنوان الراوتر واسم المستخدم شكليًا") &&
    setupHandler.includes("بص على ملصق ضهر الراوتر") &&
    setupHandler.includes("ما حصلش تسجيل دخول")],
  ["router password cleared on press, never read or stored",
    setupHandler.indexOf('$("#routerPass").value = "";') >= 0 &&
    setupHandler.indexOf('$("#routerPass").value = "";') <
      setupHandler.indexOf("if (!isValidIp(ip))") &&
    !setupHandler.includes('$("#routerPass").value.trim') &&
    !setupHandler.includes("state.router.password") &&
    setupHandler.includes("مش اتحفظت ومش اتبعتت")],
  ["demo notice + result styles present", css.includes(".demo-login-notice{") &&
    css.includes(".conn-result{") && css.includes("white-space:pre-line")],
  ["manifest cleartext off by default + scoped config",
    manifest.includes('android:usesCleartextTraffic="false"') &&
    manifest.includes('android:networkSecurityConfig="@xml/network_security_config"') &&
    netConfig.includes('base-config cleartextTrafficPermitted="false"') &&
    netConfig.includes("192.168.1.1")],
  ["bridge rejects non-private addresses", routerBridge.includes("isPrivateIpv4") &&
    routerBridge.includes("o[0]==192 && o[1]==168") &&
    routerBridge.includes("مش عنوان شبكة محلية")],
  ["bridge stores only cert pins, never credentials", routerBridge.includes('getSharedPreferences("router-cert-pins"') && !/putString\([^)]*(pass|password|credential)/i.test(routerBridge) && (routerBridge.match(/FileOutputStream/g)||[]).length===3 && routerBridge.includes('new File(dir,"router-diagnostic.json")')],
  ["core https upgrade same host + TOFU pinning", routerBridge.includes("isHttpsUpgrade") && routerBridge.includes("spkiPin") && routerBridge.includes("pin mismatch")],
  ["bridge no config-changing endpoints", !/\/reboot|factory_reset|setValue|apply\.lua/i.test(routerBridge)],
  ["core evidence-driven token formula", routerBridge.includes("analyzeScripts") && routerBridge.includes("parseXmlToken") && routerBridge.includes("Proxy.NO_PROXY")],
  ["core exact-origin redirects", routerBridge.includes("sameOrigin") && routerBridge.includes("hop<6")],
  ["core safe diagnostics", routerBridge.includes("تشخيص آمن") && routerBridge.includes("safePath")],
  ["bridge decodes entity titles", routerBridge.includes("decodeEntities")],
  ["requiresConfirmation actually used", js.includes("if (!requiresConfirmation(cmd.action)) return true")],
  ["pendingCommand wired", js.includes("pendingCommand") && js.includes("parseCommand(text, state.devices, pendingCommand)")],
  ["stranger cancel re-shows alert", js.includes("showStrangerAlert();") &&
    js.includes("التنبيه لسه موجود")],
  /* Accessibility */
  ["modal Escape + focus trap", js.includes('"Escape"') && js.includes('"Tab"') &&
    js.includes("aria-labelledby")],
  ["toast aria-live", js.includes('t.setAttribute("aria-live", "polite")')],
  ["chat aria-live log", js.includes('role="log" aria-live="polite"')],
  ["nav aria-current", js.includes('setAttribute("aria-current", "page")')],
  ["tabs aria-selected", js.includes('role="tab"') && js.includes("aria-selected")],
  ["mode aria-pressed", js.includes("aria-pressed")],
  ["switch aria-labels", (js.match(/aria-label="(تشغيل شبكة الضيوف|تفعيل موعد)/g) || []).length >= 2],
  ["every static input has a label", inputIds.every((id) => labelFors.has(id) ||
    js.includes('aria-label=') && ["wifiPower"].includes(id))],
  ["focus/draft/scroll preserved", js.includes("preserveUi") && js.includes("selectionStart")],
  ["keyboard: Enter sends chat", js.includes('"Enter"')],
  ["aria labels in HTML", (html.match(/aria-label/g) || []).length >= 3],
  /* Manifest */
  ["manifest launcher activity", manifest.includes("android.intent.category.LAUNCHER")],
  ["manifest allowBackup=false", manifest.includes('android:allowBackup="false"')],
  ["manifest permissions subset of LAN set",
    permissions.every((p) => ["android.permission.ACCESS_NETWORK_STATE",
      "android.permission.ACCESS_WIFI_STATE",
      "android.permission.INTERNET","android.permission.PACKAGE_USAGE_STATS"].includes(p))],
  ["manifest no camera/mic/contacts/sms", !/CAMERA|RECORD_AUDIO|READ_CONTACTS|READ_SMS|ACCESS_FINE_LOCATION/.test(manifest)],
  ["manifest exported only launcher activity",
    (manifest.match(/android:exported="true"/g) || []).length === 1],
  /* WebView hardening, checked against the actual Java source. The comment
     mentions addJavascriptInterface by name, so require no call syntax. */
  ["webview bridge only RouterNative for bundled UI",
    (mainActivity.match(/\.addJavascriptInterface\s*\(/g) || []).length === 1 &&
    mainActivity.includes('addJavascriptInterface(new RouterBridge(this, webView), "RouterNative")')],
  ["webview file access off", mainActivity.includes("s.setAllowFileAccess(false)")],
  ["webview content access off", mainActivity.includes("s.setAllowContentAccess(false)")],
  ["webview file-url access off", mainActivity.includes("s.setAllowFileAccessFromFileURLs(false)")],
  ["webview universal file-url access off", mainActivity.includes("s.setAllowUniversalAccessFromFileURLs(false)")],
  ["webview exact asset allowlist", mainActivity.includes("ALLOWED_ASSETS") &&
    mainActivity.includes('ASSET_PREFIX + "index.html"') &&
    mainActivity.includes('ASSET_PREFIX + "app.css"') &&
    mainActivity.includes('ASSET_PREFIX + "app.js"')],
  ["webview navigation uses allowlist", mainActivity.includes("return !isAllowedAssetUrl(request.getUrl().toString())")],
  ["webview subresources use allowlist", mainActivity.includes("if (isAllowedAssetUrl(url))")],
  ["webview network loads blocked", mainActivity.includes("s.setBlockNetworkLoads(true)")],
  ["webview ssl errors cancelled", mainActivity.includes("handler.cancel()")],
  ["webview debugging off", mainActivity.includes("WebView.setWebContentsDebuggingEnabled(false)")]
];
for (const [name, ok] of uiChecks) scenario("static_text_checks", name, () => ok === true || "check failed");


/* NOTE: the former 1,200 H168N "simulation" scenarios were removed.
   They tested simulation functions defined inside this test file, not
   production RouterCore, so counting them inflated coverage. Protocol
   behaviour is proven only by MockRouterTest against production code. */

// Static adapter checks for the V3.5 flow (evidence-driven core)
for(const [name,ok] of [
  ["v35 lua endpoint evidence", routerBridge.includes("logintoken") && routerBridge.includes("tokenEndpoint")],
  ["v35 sha256 formula proof", routerBridge.includes("class Formula") && routerBridge.includes("tokenFirst")],
  ["v35 fake field proof required", routerBridge.includes("fakeValue==null")],
  ["v35 script fetch same-origin", routerBridge.includes("fetchScripts") && routerBridge.includes("sameOrigin(base,u)")],
  ["v35 session token literal only", routerBridge.includes("_sessionToken") && routerBridge.includes("assignments")],
  ["v35 frm fields in form parser", routerBridge.includes("Frm_Username") && routerBridge.includes("Frm_Password")],
  ["v35 actual form fields built", routerBridge.includes("buildFields") && routerBridge.includes("fieldSummary(fields)")],
  ["v35 no legacy substitution", !routerBridge.includes('fields.put("Username"') && !routerBridge.includes('fields.put("Password"')],
  ["v35 cooldown single-flight", routerBridge.includes("IN_FLIGHT") && routerBridge.includes("COOLDOWN_MS")],
  ["v35 sent-field names diagnostic", routerBridge.includes("الحقول (أسماء وأنواع فقط)")],
  ["v35 no send without proof", routerBridge.includes("unknown-form") && routerBridge.includes("ما بعتنا أي بيانات")],
  ["verdict word boundaries", routerBridge.includes("structural.size()>=2")],
  ["fake == not assignment", routerBridge.includes("(?!=)")],
  ["fetchScripts fail closed >12", routerBridge.includes("srcs.size()>12")],
  ["no Date.parse cookie", !routerBridge.includes("Date.parse(")],
  ["export redaction values+JsonCheck native refuses only", !routerBridgeFile.includes("redactExport") &&
    routerBridgeFile.includes("JsonCheck.isValid(payload)") && routerBridgeFile.includes("export-json-invalid") &&
    js.includes("serializeDiagnosticReport") && js.includes("JSON.parse(payload)")],
  ["chat session-only text", js.includes("المحادثة للجلسة الحالية فقط")],
  ["no misleading demo network text", !js.includes("من غير صلاحية شبكة")],
  ["core raw finally closes stream", routerCore.includes("} finally {") && routerCore.includes("in.close()") && routerCore.includes("c.disconnect()")],
  ["core no testLoopback/if(true)", !routerCore.includes("testLoopback") && !routerCore.includes("if(true)")],
  ["bridge LinkProperties gateway", routerBridgeFile.includes("getLinkProperties") && routerBridgeFile.includes("isDefaultRoute")],
  ["bridge assert synced xox+arabic comma", routerBridgeFile.includes("xox[baprs]") && routerBridgeFile.includes("،")],
  ["bridge saveExport reason", routerBridgeFile.includes("lastExportError") && js.includes("lastExportError()")],
  ["demo password crypto not Math.random", js.includes("crypto.getRandomValues") && !/generateDemoPassword[\s\S]{0,400}Math\.random/.test(js)],
  ["pushChat no save", !/function pushChat[\s\S]{0,200}save\(\);/.test(js)],
]) scenario("static_text_checks", name, () => ok === true || "check failed");

/* Review-fix + UI-journey static checks (add-only; still static text
   checks, counted only in static_text_checks). */
const fixtureDir = path.join(root, "tests", "fixtures");
const fixtureHtml = fs.existsSync(path.join(fixtureDir, "zte-zxhn-h168n-v3.5-login.html"))
  ? fs.readFileSync(path.join(fixtureDir, "zte-zxhn-h168n-v3.5-login.html"), "utf8") : "";
const fixtureScripts = fs.existsSync(path.join(fixtureDir, "zte-zxhn-h168n-v3.5-login-scripts.js"))
  ? fs.readFileSync(path.join(fixtureDir, "zte-zxhn-h168n-v3.5-login-scripts.js"), "utf8") : "";
const fixtureReadme = fs.existsSync(path.join(fixtureDir, "README.md"))
  ? fs.readFileSync(path.join(fixtureDir, "README.md"), "utf8") : "";
for (const [name, ok] of [
  ["D1 fixture files + provenance", fixtureHtml.includes("Frm_Username") &&
    fixtureHtml.includes("FakePasPassword") && fixtureScripts.includes("g_loginToken") &&
    fixtureScripts.includes("sha256(Password+xmlObj)") &&
    fixtureScripts.includes("webSubmitForm") && fixtureScripts.includes("action','login'") &&
    fixtureScripts.includes("logintoken_lua.lua") &&
    fixtureReadme.includes("2026-12-25") && fixtureReadme.includes("ZXHN H168N V3.5") &&
    fixtureHtml.includes("التقاط حقيقي") && fixtureScripts.includes("التقاط حقيقي") &&
    fixtureReadme.includes("التقاط حقيقي من راوتر أحمد") && fixtureReadme.includes("ملغاة كمصدر") &&
    fixtureReadme.includes("docs/hardware-proof.md") && !fixtureReadme.includes("بوابة G5 مفتوحة")],
  ["D2 classify reclassifies Frm_Password", routerCore.includes("isFrmPasswordExpr") &&
    routerCore.includes('sf.kind="hash"') && routerCore.includes("frmPasswordHashWritten") &&
    routerCore.includes("literalVars")],
  ["D3 isLoginForm verdict", routerCore.includes("boolean isLoginForm()") &&
    routerCore.includes("f.isLoginForm()")],
  ["D4 https upgrade any same-host port", routerCore.includes("boolean isHttpsUpgrade") &&
    !routerCore.includes("port(a)==80&&port(b)==443")],
  ["D5 deadline 45s + reserve", routerCore.includes("TOTAL_DEADLINE_MS = 45000") &&
    routerCore.includes("POST_RESERVE_MS") && routerCore.includes("scriptsReserveStopped")],
  ["D6 tls fail closed without store", routerCore.includes("cert pin store not configured")],
  ["D7 allowed gateway single source + UI", routerCore.includes("public static boolean isAllowedGateway") &&
    routerBridgeFile.includes("isAllowedGateway") && js.includes("RouterNative.isAllowedGateway")],
  ["D8 canExport bridge + UI asks first", routerBridgeFile.includes("public boolean canExport()") &&
    js.includes("RouterNative.canExport") && js.includes("أندرويد 10 أو أحدث")],
  ["D10 dead code removed", !routerCore.includes("steps0") &&
    !routerBridgeFile.includes("private static String esc")],
  ["UI home CTA to setup", js.includes('id="goSetupBtn"') && js.includes("ابدأ ربط الراوتر")],
  ["UI card primary button not sticky (no 360x740 overlap)",
    !/\.card\s*>\s*\.btn\.primary\s*\{[^}]*position\s*:\s*sticky/.test(css)],
  ["UI stranger alert compact after connect hero",
    html.includes("alert-compact") && html.includes('id="strangerToggle"') &&
    js.indexOf("connect-hero") < js.indexOf("strangerSlot") &&
    js.includes("slot.appendChild(alertEl)")],
  ["UI android back closes dialog/home", js.includes("window.__routerBack") &&
    mainActivity.includes("__routerBack")],
  ["UI cooldown re-applied on render", js.includes("function applyCooldown()") &&
    js.includes("applyCooldown();")],
  ["UI empty credentials blocked before network", js.includes("محتاجين بيانات الدخول الأول")],
  ["UI rejected tone is cause+next step", js.includes("ما كملناش المحاولة — وده لحمايتك") &&
    !js.includes("رفضنا المحاولة حماية لبياناتك")],
  ["UI result detail before steps", js.indexOf("اللي حصل بالترتيب") >
    js.indexOf("(detail ? detail")],
  ["UI assistant local rules heading", js.includes("المساعد — قواعد محلية")],
  ["UI badge nowrap + stat clamp + bdi", css.includes("white-space:nowrap") &&
    css.includes("clamp(.95rem,4.6vw,1.25rem)") && css.includes("bdi{unicode-bidi:isolate}") &&
    js.includes('<bdi dir="ltr">')],
  ["UI disabled button readable", css.includes(".btn:disabled{opacity:.78")],
  ["UI 2.2 type scale", css.includes("--fs-screen:1.5rem") && css.includes("--fs-card:1.1875rem") &&
    css.includes("--lh-body:1.7") && css.includes("--fs-label:.8125rem")],
  ["UI 2.2 two spacing vars", css.includes("--space-inner:16px") && css.includes("--space-card:24px")],
  ["UI 2.2 home connect first", js.indexOf("اربط راوترك") < js.indexOf("الباقة غير متاحة") &&
    js.includes("مش مربوط حقيقي لسه") && js.includes("demo-numbers")],
  ["tone cause+next+no-data", !routerCore.includes("رفضنا") && !routerCore.includes("حماية لبياناتك") &&
    routerCore.includes("الخطوة الجاية") && routerCore.includes("وما اتبعتش أي بيانات")],
  ["UI 2.2 journey steps+actions", js.includes('class="journey"') && js.includes("بيانات الملصق") &&
    js.includes('id="connBackBtn"') && js.includes('id="connCancelBtn"') && js.includes('id="connRetryBtn"')],
]) scenario("static_text_checks", name, () => ok === true || "check failed");


/* Diagnostic report: secret coverage extended to the export path. */
scenario("diagnostic", "report strips password/token/hash/cookie/url-query", () => {
  const hash = "a".repeat(64);
  const rep = L.buildDiagnosticReport({
    startedAt: "2026-12-25T10:00:00Z", verdict: "unknown-form",
    detail: "password=hunter2secret token=tok12345 cookie=sess99 sessionid=abc123 " + hash +
      " http://192.168.1.1/login?session=xyz&x=1 Frm_Username Frm_Password",
    steps: [{ at: "2026-12-25T10:00:01Z", stage: "page", message: "وصلنا Frm_Username password=hunter2secret" }]
  }, { appVersion: "2.5", build: "25", androidSdk: 34, deviceModel: "Redmi Note 12" });
  const s = JSON.stringify(rep);
  return !s.includes("hunter2secret") && !s.includes("tok12345") && !s.includes("sess99") &&
    !s.includes(hash) && !s.includes("session=xyz") && !s.includes("?") &&
    rep.attempt.verdict === "unknown-form" && rep.attempt.failedChecks.length === 1 &&
    rep.attempt.fieldNames.includes("Frm_Username") && rep.device.androidSdk === 34 &&
    rep.attempt.steps[0].at !== null || s;
});
scenario("diagnostic", "report carries every screen step in order with timings and all five fieldNames", () => {
  const screen = [
    "بنحاول نوصل لصفحة الراوتر على 192.168.1.1 …",
    "الراوتر رد (HTTP 200) — ZXHN H168N V3.5.",
    "تشخيص آمن: /، HTTP 200، نموذج دخول: POST /، حقول: IF_LogOff:hidden, _LuQUID_AccessDeviceRadio3:radio, Frm_Username:text, Frm_Password:password, FakePasPassword:password.",
    "أدلة السكريبتات: token endpoint مثبت.",
    "بنطلب توكن الدخول من الراوتر نفسه …",
    "رد التوكن: HTTP 200، بنية غير مثبتة."
  ];
  const timed = [
    { at: "2026-12-25T15:00:01Z", stage: "reachability", message: screen[0] },
    { at: "2026-12-25T15:00:03Z", stage: "extract-token", message: screen[4] }
  ];
  const merged = L.mergeDiagnosticSteps(timed, screen);
  const rep = L.buildDiagnosticReport({ verdict: "unknown-form", detail: "x", steps: merged }, {});
  return rep.attempt.steps.length === screen.length &&
    rep.attempt.steps.every((st, i) => st.message === screen[i]) &&
    rep.attempt.steps[0].at === "2026-12-25T15:00:01Z" &&
    rep.attempt.steps[4].at === "2026-12-25T15:00:03Z" &&
    JSON.stringify(rep.attempt.fieldNames) === JSON.stringify(
      ["IF_LogOff","_LuQUID_AccessDeviceRadio3","Frm_Username","Frm_Password","FakePasPassword"])
    || JSON.stringify(rep.attempt);
});
scenario("diagnostic", "activity ring 500 dropped count and report section has no secrets", () => {
  let a={entries:[],dropped:0};
  for(let i=0;i<505;i++) a=L.appendActivity(a,{type:i%2?"control":"screen",label:"زر "+i+" password=hunter2secret",detail:"token=tok12345 cookie=sess99 http://192.168.1.1/login?session=xyz",path:"/login?session=xyz",method:"GET",status:200,durationMs:12,bytes:345});
  const rep=L.buildDiagnosticReport({verdict:"unknown-form",detail:"x",steps:[]},{activity:a});
  const str=JSON.stringify(rep);
  return rep.activityLog.cap===500&&rep.activityLog.count===500&&rep.activityLog.dropped===5&&
    rep.activityLog.entries[0].label.includes("زر 5")&&rep.activityLog.entries[0].path==="/login"&&
    rep.activityLog.entries[0].status===200&&!str.includes("hunter2secret")&&!str.includes("tok12345")&&
    !str.includes("sess99")&&!str.includes("session=xyz")||str.slice(0,500);
});
scenario("diagnostic", "verdict markers and postLogin inventory sanitised", () => {
  const rep=L.buildDiagnosticReport({verdict:"login-ok",detail:"x",steps:[],
    verdictMarkers:[{type:"IF_LogOff",location:"hidden-input",sample:"<input name='IF_LogOff' value='hunter2secret'>"}],
    postLogin:{firmware:"V3.5.0_EG1T4_TE",firmwareSource:"/status",firmwareEvidence:"Software Version V3.5.0_EG1T4_TE",
      pagesFetched:2,checkedPaths:["/","/status?session=xyz"],
      pages:[{path:"/status?session=xyz",status:200,bytes:123,title:"Status",tables:1,rows:2,textPreview:"DSL password=<redacted>"}],
      pagesSkipped:[{path:"/reboot",reason:"مسار ممنوع: reboot"}]}},{});
  const str=JSON.stringify(rep);
  return rep.attempt.verdictMarkers[0].type==="IF_LogOff"&&rep.postLogin.firmware==="V3.5.0_EG1T4_TE"&&
    rep.postLogin.pagesFetched===2&&rep.postLogin.pages[0].path==="/status"&&
    rep.postLogin.pagesSkipped[0].reason.includes("reboot")&&
    !str.includes("hunter2secret")&&!str.includes("session=xyz")||str;
});
scenario("diagnostic", "export JSON strict: quote newline backslash arabic comma secret redacted punctuation kept", () => {
  const payload = L.serializeDiagnosticReport({
    verdict: "unknown-form", attemptId: "attempt-1",
    detail: "قال \"تمام\" \\ مسار\nسطر تاني، password=hunter2secret، وبعده كلام. token=tok12345.",
    steps: ["الإرسال: POST /، الحقول: Username:hidden، Password:hidden، action:hidden، _sessionTOKEN:hidden."]
  }, {});
  const rep = JSON.parse(payload);
  return rep.attempt.detail.includes('"تمام"') && rep.attempt.detail.includes("\\") &&
    rep.attempt.detail.includes("\n") && rep.attempt.detail.includes("، وبعده كلام.") &&
    rep.attempt.steps[0].message.endsWith("_sessionTOKEN:hidden.") &&
    !payload.includes("hunter2secret") && !payload.includes("tok12345") || payload;
});
scenario("diagnostic", "message ending :token with no trailing space stays valid JSON", () => {
  const payload = L.serializeDiagnosticReport({ verdict: "x", steps: [{ message: "آخرها:token" }] }, {});
  const rep = JSON.parse(payload);
  return rep.attempt.steps[0].message === "آخرها:token" || payload;
});
scenario("diagnostic", "structured fields five plus action and sentFields, at never null", () => {
  const fields = [
    {name:"IF_LogOff",type:"hidden"},{name:"_LuQUID_AccessDeviceRadio3",type:"radio"},
    {name:"Frm_Username",type:"text"},{name:"Frm_Password",type:"password"},
    {name:"FakePasPassword",type:"password"},{name:"action",type:"hidden"}];
  const rep = L.buildDiagnosticReport({ verdict:"login-ok", attemptId:"a9", fields,
    sentFields:["Username","Password","action","_sessionTOKEN"],
    steps:["خطوة من Java", {stage:"x", message:"تانية"}] }, {});
  return JSON.stringify(rep.attempt.fields) === JSON.stringify(fields) &&
    JSON.stringify(rep.attempt.sentFields) === JSON.stringify(["Username","Password","action","_sessionTOKEN"]) &&
    rep.attempt.fieldNames.includes("Frm_Password") && rep.attempt.fieldNames.includes("action") &&
    rep.attempt.steps.every((st) => st.at !== null && st.atSource === "received") || JSON.stringify(rep.attempt);
});
scenario("diagnostic", "two attempts router activity no duplicates attemptId each", () => {
  let a = {entries:[],dropped:0};
  const e1 = [{attemptId:"a1",at:"2026-12-25T16:01:00Z",method:"GET",path:"/",status:200,durationMs:5,bytes:10},
              {attemptId:"a1",at:"2026-12-25T16:01:01Z",method:"POST",path:"/",status:200,durationMs:6,bytes:20}];
  const e2 = [{attemptId:"a2",at:"2026-12-25T16:03:00Z",method:"GET",path:"/",status:200,durationMs:5,bytes:10}];
  a = L.appendRouterActivity(a, e1, "a1");
  a = L.appendRouterActivity(a, e1, "a1"); // same result delivered again
  a = L.appendRouterActivity(a, e2, "a2");
  const router = a.entries.filter((e) => e.type === "router");
  return router.length === 3 && router.filter((e) => e.method === "POST").length === 1 &&
    router.every((e) => e.attemptId) && router[2].attemptId === "a2" || JSON.stringify(router);
});
scenario("diagnostic", "postLogin full inventory preserved in export", () => {
  const rep = L.buildDiagnosticReport({verdict:"login-ok",steps:[],postLogin:{
    firmware:"",budgetMs:15000,budgetStop:true,queue:["/wan"],checkedPaths:["/","/devices"],
    pages:[{path:"/devices",status:200,bytes:99,contentType:"text/html",title:"Devices",tables:1,rows:2,
      forms:[{action:"/go?x=1",method:"POST",fields:[{name:"Frm_Password",type:"password"}]}],
      tablesDetail:[{rows:2,cols:2,headers:["MAC","IP"]}],
      links:[{path:"/wan?session=xyz",kind:"a",external:false,text:"WAN"}],
      looksLike:[{kind:"devices",heuristic:true,evidence:["mac-address"]}],
      dataKind:"json",dataKeys:["devices"],dataPreview:"{\"devices\":[]}",
      textPreview:"x".repeat(600)}],
    pagesSkipped:[{path:"/reboot",reason:"مسار ممنوع: reboot"}]}},{});
  const pg = rep.postLogin.pages[0];
  return rep.postLogin.budgetStop === true && rep.postLogin.queue[0] === "/wan" &&
    pg.forms[0].action === "/go" && pg.forms[0].fields[0].name === "Frm_Password" &&
    pg.tablesDetail[0].headers[0] === "MAC" && pg.links[0].path === "/wan" &&
    pg.looksLike[0].evidence[0] === "mac-address" && pg.dataKind === "json" &&
    pg.textPreview.length === 600 && !JSON.stringify(rep).includes("session=xyz") || JSON.stringify(rep.postLogin);
});
scenario("diagnostic", "firmware CVE security statuses and report section", () => {
  const cases = [["V3.5.0_EG1T2_TE","affected"],["V3.5.0_EG1T4_TE","affected"],
    ["V3.5.0_EG1T10_ETS","fixed"],["V3.5.0_EG1T12_ETS","fixed"],
    ["V3.5.0_EG1T7_TE","gap"],["V3.5","unproven"],["","unproven"]];
  const rep = L.buildDiagnosticReport({verdict:"login-ok",steps:[],postLogin:{
    firmware:"V3.5.0_EG1T2_TE",pagesFetched:1,pages:[{path:"/",status:200,bytes:10,
      structure:{frameset:1,frames:1,iframes:0,anchors:2,scripts:2,metaRefresh:1},
      linksFound:5,guessNote:"heuristic-from-labels",
      forms:[{action:"/go",method:"POST",hasPasswordField:true,
        fields:[{name:"a",type:"text",hasValue:true},{name:"b",type:"password",hasValue:false}]}],
      textPreview:"x"}],pagesSkipped:[]}}, {});
  const pg = rep.postLogin.pages[0];
  return cases.every(([b,st]) => L.firmwareSecurity(b).status === st) &&
    rep.security.cve === "CVE-2021-21735" && rep.security.build === "V3.5.0_EG1T2_TE" &&
    rep.security.status === "affected" &&
    rep.security.affectedAt === "V3.5.0_EG1T4_TE and earlier" &&
    rep.security.fixedIn === "V3.5.0_EG1T10_ETS" &&
    rep.security.source === "https://minanagehsalalma.github.io/cve-2021-21735-zte-zxhn-h168n-admin-compromise/" &&
    rep.postLogin.security.status === "affected" &&
    pg.structure.frameset === 1 && pg.structure.scripts === 2 && pg.linksFound === 5 &&
    pg.guessNote === "heuristic-from-labels" &&
    pg.forms[0].hasPasswordField === true && pg.forms[0].fields[0].hasValue === true &&
    pg.forms[0].fields[1].hasValue === false || JSON.stringify(rep.security);
});
scenario("diagnostic", "firmware security card UI text and source", () => {
  return js.includes('id="firmwareSecurity"') &&
    js.includes("متأثر بـCVE-2021-21735") &&
    js.includes("بيانات PPPoE واسم الشبكة وباسورد الواي فاي من غير تسجيل دخول") &&
    js.includes("حدّث الفيرموير من WE؛ النسخة اللي بتصلحه V3.5.0_EG1T10_ETS أو أحدث") &&
    js.includes("minanagehsalalma.github.io/cve-2021-21735") || "security card missing";
});
scenario("diagnostic", "postLogin candidate/cmapi/xhr diagnostics preserved sanitised", () => {
  const rep = L.buildDiagnosticReport({verdict:"login-ok",steps:[],postLogin:{
    firmware:"V3.5.0_EG1T2_TE",pagesFetched:1,pages:[{path:"/",status:200,bytes:10,
      linksFound:4,scriptSources:["/menu.js?session=xyz"],
      literalCandidates:["device_list.lp","wan_status.gch?session=xyz","home_t.lp"],
      rejected:[{candidate:"/wizard_page/wizard_wlan_config_lua.lua?session=xyz",kind:"script-literal",reason:"مسار ممنوع: wizard"}],
      cmapiErrors:[{label:"WAN",location:"html"},{label:"LAN",location:"script"}],
      xhrProbe:{attempted:true,status:200,bytes:99,elements:3,changed:true},
      whyNothing:"",textPreview:"home_t.lp"}],pagesSkipped:[]}}, {});
  const pg = rep.postLogin.pages[0];
  return pg.scriptSources[0] === "/menu.js" &&
    pg.literalCandidates.join(",") === "device_list.lp,wan_status.gch,home_t.lp" &&
    pg.rejected[0].candidate === "/wizard_page/wizard_wlan_config_lua.lua" &&
    pg.cmapiErrors[0].location === "html" && pg.cmapiErrors[1].location === "script" &&
    pg.xhrProbe.attempted === true && pg.xhrProbe.changed === true && pg.whyNothing === "" &&
    !JSON.stringify(rep).includes("session=xyz") || JSON.stringify(pg);
});
scenario("diagnostic", "removed reboot factory controls UI and sensitive", () => {
  return !js.includes('id="rebootBtn"') && !js.includes('id="factoryBtn"') &&
    !L.SENSITIVE_ACTIONS.has("reboot") && !L.SENSITIVE_ACTIONS.has("factory_reset") &&
    L.parseCommand("اعادة تشغيل الراوتر", []).action === "removed_control" &&
    L.parseCommand("ضبط المصنع", []).action === "removed_control" || "removed controls still present";
});
scenario("diagnostic", "report with no attempt is honest", () => {
  const rep = L.buildDiagnosticReport(null, {});
  return rep.attempt.verdict === "no-attempt-yet" && rep.attempt.steps.length === 0 || JSON.stringify(rep);
});
for (const [name, ok] of [
  ["diag button always in setup+more", js.includes('id="diagExportBtn"') && js.includes('id="diagExportBtn2"')],
  ["diag failure prompt prominent", js.includes('id="diagFailPrompt"') && js.includes("صدّر التقرير دلوقتي")],
  ["diag share via native ACTION_SEND", routerBridgeFile.includes("shareDiagnosticReport") &&
    routerBridgeFile.includes("Intent.ACTION_SEND") && routerBridgeFile.includes("FLAG_GRANT_READ_URI_PERMISSION")],
  ["diag provider manifest+paths", fs.readFileSync(path.join(root,"AndroidManifest.xml"),"utf8").includes("DiagnosticFileProvider") &&
    fs.existsSync(path.join(root,"res","xml","file_paths.xml"))],
]) scenario("static_text_checks", name, () => ok === true || "check failed");


for (const [name, ok] of [
  ["capture manual one-time core+bridge+ui", routerCore.includes("captureTo") &&
    routerBridgeFile.includes("captureDiagnostic") && js.includes('id="captureBtn"') && js.includes('id="captureFailBtn"')],
  ["quota unavailable + manual local", js.includes("الباقة غير متاحة") && js.includes("manualRemainingGB")],
  ["block removed", !js.includes("data-block=") && js.includes("الحظر مش متاح في التطبيق لسه")],
  ["status dot sentence folded details", js.includes("status-dot") && js.includes("تفاصيل الحالة")],
  ["assistant local no key answers app", js.includes("مساعد محلي بقواعد") && js.includes("مفيش مفتاح مطلوب")],
  ["actions fast+deep separate", fs.existsSync(path.join(root,".github","workflows","tests.yml")) &&
    fs.readFileSync(path.join(root,".github","workflows","tests.yml"),"utf8").includes("run-deep-tests")],
  ["changelog present", fs.existsSync(path.join(root,"CHANGELOG.md"))],
  ["quota WE not other carrier", js.includes("باقة WE") && js.includes("My WE") && !/orange|أورنج/i.test(js+css)],
  ["quota device-measured labelled", js.includes("مقاس على الجهاز ده") && routerBridgeFile.includes("NetworkStatsManager") && js.includes("الوصول لبيانات الاستخدام")],
]) scenario("static_text_checks", name, () => ok === true || "check failed");

/* ---- Report ----
   D12 honesty: static_text_checks are includes()/regex checks over file
   text, NOT behaviour. They are reported separately and never added into
   the scenario count. */
const staticCat = categories.static_text_checks || { total: 0, passed: 0 };
const behaviourCats = Object.fromEntries(
  Object.entries(categories).filter(([k]) => k !== "static_text_checks"));
const total = Object.values(behaviourCats).reduce((a, c) => a + c.total, 0);
const passed = Object.values(behaviourCats).reduce((a, c) => a + c.passed, 0);
const result = {
  generatedAt: new Date().toISOString(), seed: 20261225,
  total, passed, failed: total - passed,
  staticTotal: staticCat.total, staticPassed: staticCat.passed,
  staticFailed: staticCat.total - staticCat.passed,
  grandTotal: total + staticCat.total,
  categories,
  failures: failures.slice(0, 100)
};
const outDir = path.join(root, "..", "files");
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(path.join(outDir, "router-ai-test-results.json"), JSON.stringify(result, null, 2));
let md = "# نتائج اختبارات راوتر الذكي (آلية، بذرة ثابتة 20261225)\n\n";
md += `سيناريوهات سلوك: **${total}** — ناجح **${passed}** — فاشل **${total - passed}**\n\n`;
md += `فحوص نصية ثابتة (includes/regex على نص الملفات، ليست سلوكًا ولا تُحسب في السيناريوهات): **${staticCat.total}** — ناجح **${staticCat.passed}** — فاشل **${staticCat.total - staticCat.passed}**\n\n`;
md += "| الفئة | الإجمالي | الناجح | الفاشل |\n|---|---:|---:|---:|\n";
for (const [k, c] of Object.entries(categories))
  md += `| ${k} | ${c.total} | ${c.passed} | ${c.total - c.passed} |\n`;
md += "\n## الفاشل\n\n" + (failures.length
  ? failures.slice(0, 100).map((f) => `- [${f.cat}] ${f.name}: ${f.detail}`).join("\n")
  : "لا فشل في هذه التشغيلة.") + "\n";
fs.writeFileSync(path.join(outDir, "router-ai-test-results.md"), md);
console.log(md);
process.exit(failures.length ? 1 : 0);
