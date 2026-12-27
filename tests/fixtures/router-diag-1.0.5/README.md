# Fixture: one real router, sanitised

Source: the router-diag 1.0.5 report the user sent on 2026-12-27 16:12 (ZTE ZXHN
H168N V3.5, firmware V3.5.0_EG1T2_TE). Kept here as a test fixture only. It is
never sent to any team, form or person.

What was removed before it entered the repository:

- the device serial number (replaced with `<serial>`);
- every MAC address, including BSSIDs (replaced with `aa:bb:cc:dd:ee:00`);
- both SSIDs (replaced with `<SSID-1>` / `<SSID-2>`);
- session tokens and any long hex string such as the SID value (`<hex>`);
- cookie values were already masked in the report itself.

Kept on purpose: HTTP status codes, byte counts, page paths, data-handler names,
OBJ_ block names, field names and the router's own readings (rates, margins,
routes, DHCP settings), because those are what the tests assert on.

Files:

- `report.sanitized.json` — the whole report, sanitised.
- `dsl-data.xml` — the real `/common_page/internet_dsl_interface_lua.lua` body
  (`OBJ_DSLINTERFACE_ID`, 29 fields in one `<Instance>`).
- `arp-data.xml` — the real ARP table body (`OBJ_GETARPINST_ID`, two `<Instance>`
  rows; MACs replaced, IPs kept).
- `dns-data.xml` — the real DNS page body (`OBJ_DNS_ID`; no static DNS set).
- `managreg-data.xml` — the real device-info body (`OBJ_DEVINFO_ID`; serial replaced).

Provenance of the fixtures: every file here is a byte-for-byte copy of what the
router returned, with only the substitutions above.
