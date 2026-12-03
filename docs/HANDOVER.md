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
- **Golden:** demo-lab captured `golden-plugin-kpi-20261203` (CURRENT, 2026-12-03, 9 min 22 s, 0 drift after):
  Showback 1.3.1 and Socket 1.2.2 inside. Undo: `lab-golden revert` to `golden-9dec-20261202`.
- **Defect (core UI, 9.1.0.3):** a report result has no reachable detail page. Clicking a row in
  Operations > Reports > Results does nothing — for our Socket Usage row and for built-in results alike —
  and no URL variant (`/operations/reports/results/<id>`, `?type=…`, `/reports/<id>`, …) opens it; all give
  404 or fall back to the list. Consequence: the plugin's report template is never rendered in this build,
  so the 1.2.2 CSS cannot be checked on screen. `GET /api/reports/download/<id>.csv` and `.json` work;
  `.xlsx`, `.pdf`, `.html` answer 200 with 0 bytes. Drafted as
  `docs/hpe/hpe-bug-report-report-result-page.md` (not sent, the owner sends it).
- **Open:** owner decision on the `Handover_Thomas` folder path for the screenshots. Screenshot of the results
  list with the new row: `.claude/screenshots/2026-12-03-socket-report-results-list.png`.
- **Not verified:** Socket report page rendering in the UI (the result detail page does not open in
  9.1.0.3, see the defect above); dark mode in both plugins.
- **How to roll back:** re-upload the previous jars (Instance Showback 1.3.0, Socket Usage Report 1.2.1)
  from their release tags, or revert the lab to the golden before this change.
- **Locks:** `plugin-build` released at the end of this session.
- **Next step:** check on 9.1.0.3 whether a report result page opens at all (built-in types too). The newest
  Socket Usage result (id 117, 2026-12-03 15:51) reads 26.400 sockets (15 hosts, 25 host sockets, 21 VMs
  without host at 1.4); CSV and JSON download, PDF/HTML/XLSX come back empty.
