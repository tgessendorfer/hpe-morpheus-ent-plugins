# Handover – hpe-morpheus-ent-plugins (status as of 2026-12-03)

Entry point for the next session. Newest block on top; older blocks stay below as history.
Rules: `/Volumes/hpe/Claude/Claude_Code/HPE-MacBookPro/.claude/notes/session-koordination.md`

## Session closed 2026-12-03: instance-showback 1.3.1 and socket-report 1.2.2 released

- **Live state:** morph-ent 9.1.0.3, all 11 of our plugins `loaded`; Instance Showback 42 at 1.3.1,
  Socket Usage Report 45 at 1.2.2, the other nine unchanged at their 2026-10-29 versions.
  Integrations 2-8 and 25 `ok`, cloud 1 (Proxmox) and cloud 15 (AWS) `ok`.
- **Finished:** both plugins' report/tab headers moved from Morpheus' stat classes
  (`.count-stats`, `.stats-container`, `.big-stat`) to scoped `finops-kpi*` classes; the plan line
  moved out of the KPI row. Commits `9ce2819` (showback), `9fb623a` (socket plus digest/README work), tags
  both on `9fb623a`. Release tags `instance-showback-v1.3.1` and
  `socket-report-v1.2.2`, both release runs green; CI jars uploaded, sha256 `a9fae31b…` and
  `40d3186b…`, copies in `.claude/releases/<tag>/`. Release bodies carry the digests.
  Showback Costs tab checked in Chrome at 1600 and 1000 px (screenshot in
  `.claude/screenshots/2026-12-03-instance-showback-1.3.1-costs-tab.png`).
- **Open:** screenshot of the Socket Usage report page (the result page could not be opened by URL,
  Operations > Reports > Results > Socket Usage row did not navigate). Owner decision pending on the
  `Handover_Thomas` folder path for the screenshots. A new golden is captured by the demo-lab session (GO sent 2026-12-03);
  the CURRENT `golden-9dec-20261202` still holds 1.3.0 and 1.2.1.
- **Not verified:** Socket report page rendering in the UI (unit test covers the template and classes
  only); dark mode in both plugins.
- **How to roll back:** re-upload the previous jars (Instance Showback 1.3.0, Socket Usage Report 1.2.1)
  from their release tags, or revert the lab to the golden before this change.
- **Locks:** `plugin-build` released at the end of this session.
- **Next step:** open Operations > Reports > Results > Socket Usage on the lab, screenshot the page,
  compare totals with Administration > License (about 23.6 sockets on this lab).
