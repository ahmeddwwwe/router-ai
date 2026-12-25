// Runtime check that the diagnostic export actually carries what Java emits.
// app.js rebuilds postLogin with a fixed key list; a key missing there is
// silently dropped from the report (that is how pagesPriority/pagesInventory
// went null in 2.8.8). This test builds a real report object through the same
// code the app uses and inspects the serialized JSON.
const path = require('path');
const app = require(path.join(__dirname, '..', 'assets', 'app.js'));
let pass = 0, fail = 0; const notes = [];
function check(name, ok, note) { if (ok) pass++; else { fail++; notes.push(name + (note ? ': ' + note : '')); } }

const attempt = {
  verdict: 'captured', detail: '',
  steps: [{ at: '2026-12-25T18:00:00.000Z', atSource: 'recorded', stage: 'capture', message: 'التقاط كامل' }],
  postLogin: {
    firmware: 'V3.5.0_EG1T2_TE', pagesFetched: 52, pagesPriority: 6, pagesInventory: 40,
    budgetMs: 90000, budgetStop: false,
    navRequests: [
      { path: 'getpage.lua', params: ['nextpage'], pid: '', nextPage: 'ManagDiag_arpTable_t.lp', status: 404, bytes: 1154, origin: 'menu-retry' },
      { path: 'getpage.lua', params: ['pid', 'nextpage'], pid: '1002', nextPage: 'ManagDiag_dsl_t.lp', status: 200, bytes: 8300, origin: 'chain-probe' }
    ],
    probes: {
      dsl: { attempted: true, found: true, page: 'getpage.lua', pageStatus: 200, marker: 'WANMode',
             fields: { WANMode: 'DSL', WANStatus: 'Up', WANPassword: 'hunter2secret' }, fieldCount: 3,
             preview: 'OBJ_DSL_Entry WANMode=DSL' },
      lanPorts: { attempted: true, found: true, marker: 'OBJ_LAN', fields: { lanIp: '192.168.1.1' }, fieldCount: 1 }
    }
  }
};

const serialized = app.serializeDiagnosticReport(attempt, { appVersion: '2.9.0-debug', platform: 'android' });
let parsed = null; try { parsed = JSON.parse(serialized); } catch (e) { parsed = null; }
check('export parses as strict JSON', parsed !== null);
const pl = (parsed && parsed.postLogin) || {};
check('pagesPriority reaches the report', pl.pagesPriority === 6, String(pl.pagesPriority));
check('pagesInventory reaches the report', pl.pagesInventory === 40, String(pl.pagesInventory));
const nav = Array.isArray(pl.navRequests) ? pl.navRequests : [];
check('nav keeps both requests', nav.length === 2, String(nav.length));
check('nav keeps the pid the firmware served', nav.some((n) => n.pid === '1002'));
check('nav keeps the retry origin', nav.some((n) => n.origin === 'menu-retry'));
check('nav keeps an empty pid when none was served', nav.some((n) => n.pid === '' && n.origin === 'menu-retry'));
const probes = pl.probes || {};
const dsl = probes.dsl || {};
check('dsl probe keeps found', dsl.found === true);
check('dsl probe keeps the extracted field', (dsl.fields || {}).WANMode === 'DSL', JSON.stringify(dsl.fields));
check('dsl probe keeps fieldCount', dsl.fieldCount === 3, String(dsl.fieldCount));
check('dsl probe keeps the preview', String(dsl.preview || '').indexOf('WANMode=DSL') >= 0);
check('a secret-shaped field value never reaches the export', serialized.indexOf('hunter2secret') < 0);
check('no published-candidate probe block', !('named' in probes));

console.log(`ReportWiringTest: ${pass} passed, ${fail} failed`);
if (fail) { for (const n of notes) console.log(' - ' + n); process.exit(1); }
