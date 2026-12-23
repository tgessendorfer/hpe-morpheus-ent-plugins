# Handover – hpe-morpheus-ent-plugins (status as of 2026-12-23)

Entry point for the next session. Newest block on top; older blocks stay below as history.
Rules: `/Volumes/hpe/Claude/Claude_Code/HPE-MacBookPro/.claude/notes/session-koordination.md`

## Session 2026-12-23: connection reuse measured on the appliance, no release

- **Measured on morph-ent 9.1.2.1 with the released Anthropic 1.6.6** (integration 2, default agent): two chat
  questions, six model rounds each, twelve requests in all. Sampling the appliance's sockets every 0.2 s showed
  **one** TCP connection to the Anthropic API, open for both questions; no second connection, no `TIME-WAIT`.
  The released plugins already reuse their connection on this appliance, so the premise of branch
  `perf-chat-connection-reuse` (a new TCP and TLS handshake per request) does not hold here.
- **Owner decision: no release.** The RC jars were not uploaded; no tag, no push. The branch stays on GitHub
  unmerged (`8d28841`); its drafted notes (1.6.7 / 0.2.6 / 0.2.1) are not valid as written. OpenRouter and
  OpenAI-compatible were not measured (no lab agent on those integrations).
- **Golden prune** (owner OK): `lab-golden prune --keep 3 --yes` on the demo lab; details in the demo-lab handover.

## Session 2026-12-22: docs library grown, chat token footer on, new golden, lab shut down

- **No plugin code changed, no release.** Branch `perf-chat-connection-reuse` is still waiting for the review and
  the owner's release decision.
- **Lab:** integration 2 shows the token footer ("Append token usage to answers", owner OK). Agents 2 and 10 got new
  descriptions (links in code blocks). MCP server `hpe-kb` offers 8 tools and serves the local docs library
  (50 sources: HPE manuals, HPESC docs, vendor docs, field notes; price and sales folders left out on purpose).
- **Chat suggestions** ("Suggested" questions in the chat) are hard-coded in Morpheus 9.1.2 core and cannot be changed.
- **Golden:** `golden-9121-clean-20261222` is CURRENT (owner order, no other lab session active). Checked after it:
  34 plugins `loaded`, integrations 2-8 and 25 `ok`, all 12 clouds `ok`, chat answer from the library with token footer.
- **Lab shut down** by owner order after the check.
- Details (hosts, paths, scripts): the local handover of the `hpe-kb-mcp` project.

## Session 2026-12-21: AI capabilities check, LLM plugin speed, docs library (nothing on the lab changed)

- **Lab (read only):** morph-ent runs **9.1.2.1**; all 11 own plugins `loaded`, LLM integrations 2-8 `ok`.
  AI Services now hold **2 agents**: *Morpheus Assistant* (default, claude-haiku-5-5, Nordwind AI Service)
  and *Docs Assistant* (claude-sonnet-5, read-only tools); MCP servers: built-in, `context7`, `hpe-kb`
  (rocky9, 0.1.2, 4 tools). Baseline: the default agent asked for the plugin API of 9.1.2 gave up after
  ~10 s ("couldn't find the answer"), because hpe-kb 0.1.2 only knows its configured release list.
- **SDK:** plugin API 1.5.0/1.5.1 change nothing on the LLM surface (javap/source diff of `LlmProvider`,
  `LlmChat*`, `LlmModel`, streaming handler: identical to 1.4.1). Only HTTP change: 1.5.1 drops the
  SNI-stripping `prepareSocket`. Recommendation: **no API bump** for the LLM plugins. 9.1.2 release notes
  and AI docs show no AI/MCP change and none of our `docs/hpe/` reports as fixed; dev-9.2 adds dynamic tool
  loading, an "AI Agentic Tools" role permission and `X-Mcp-Read-Only-Tools`.
  Note: `docs/hpe/hpe-bug-report-mcp-private-destinations.md:20` quotes a 9.1.0 release-note line that the
  archived 9.1.0 notes do not contain; check before sending.
- **Speed fix on branch `perf-chat-connection-reuse` (commit `8d28841`, pushed as a branch, not released; measured 2026-12-23: no gain, see above):** chat
  requests never reused HTTP connections (scope key never set, Morpheus passes none). Now one pooled client
  per integration, base URL and proxy, chat calls only (a pooled `HttpApiClient` bakes proxy and timeouts
  in at first use, so validation/refresh/model lists stay unpooled). Tests green locally: Anthropic 211,
  OpenRouter 179, OpenAI 254. Release notes drafted as 1.6.7 / 0.2.6 / 0.2.1 (versions not bumped).
  **Next:** owner runs `/code-review ultra` on the branch, then decides on a release; measure turn times
  on morph-ent before/after (log of TLS handshakes or chat timing).
- **Other speed levers found (not changed):** retry waits up to 30 s on 429/503 (OpenRouter/OpenAI
  `RETRY_WAITS_MS`), Anthropic cache breakpoint only on system+tools (not history), web fetch 3 x 25k tokens
  when web search is on, no OpenRouter `provider.sort`, reasoning effort defaults. Streaming exists in the
  plugins but Morpheus calls `generateResponse` only.
- **Docs library:** built in the `hpe-kb-mcp` project (branch `local-docs-library`, not pushed); handover
  there: `hpe-kb-mcp/.claude/HANDOVER.md`.
- **Locks:** `plugin-build` released; `git-hpe-morpheus-ent-plugins` released at the end of the session.

## Session 2026-12-07: multi-node Proxmox evaluation (read-only, nothing changed)

- **Question:** can a 2-node PVE cluster with a QDevice be added as a Proxmox cloud and tested?
- **Findings (code read):** the plugin syncs every node but was only ever tested on a single node; it has
  no quorum, PVE-HA or replication logic; login is password plus root SSH (no read-only mode); the
  HA-managed stop/delete path is unverified (README "not measured"). **Gap:** `stopWorkload`,
  `stopServer` and `removeWorkload` do not check `server.discovered`, so a stop/delete offered on a
  discovered guest would act on the real VM (`ProxmoxVeProvisionProvider.groovy:1049-1075`, `:1180-1200`).
- **Owner decision 2026-12-07:** nothing now. Later, when the lab is idle, build the same layout nested
  on lab hardware (2 PVE nodes + QDevice as VMs) and test multi-node, node loss, HA-managed VMs and
  replicated ZFS there. The owner's home cluster is not connected.
- **Lab constraint:** no writes on the appliance until after the partner workshop on 2026-12-10; a new
  cloud is drift against the current golden and needs an idempotent seed/teardown script.

## Session 2026-12-03 (later): instance-showback 1.3.2 released

- **Live state:** morph-ent 9.1.0.3, all 11 of our plugins `loaded`; Instance Showback 42 at **1.3.2**,
  Socket Usage Report 45 at 1.2.2, the other nine unchanged. Integrations 2-8 and 25 `ok`, all clouds `ok`.
- **Finished:** Costs tab of instance-showback improved (owner asked for it, all five points):
  heading *Month to date by resource* with a one-line explanation, stacked bar with legend for the four
  parts (widths fill exactly 100 %, rounding on the largest part), `*` on the forecast card matching the
  history, *History, last 4 months*, right-aligned money columns with tabular digits. 105 Spock tests
  green. Tag `instance-showback-v1.3.2` on `3fe4ede` (source commit `87fe5e4`), release run green.
- **Jar:** sha256 `005c5c461223d1e538dc4be2802433e8c905bc13f23c1d02c368786afee5f1dd`, CI jar in
  `.claude/releases/instance-showback-v1.3.2/`, uploaded and `loaded`; release body carries the digest.
  Screenshot: `Handover_Thomas/screenshots/2026-12-03-instance-showback-1.3.2-costs-tab.png`
  (also in `.claude/screenshots/`).
- **Golden:** `golden-plugin-showback132-20261203` is CURRENT since 2026-12-03 (title "9.1.0-3 with
  Instance Showback 1.3.2", 9 min 56 s, all steps `ok`, 0 drift after; demo-lab captured it with the
  owner's go). It holds Showback **1.3.2** and Socket 1.2.2; `golden-plugin-kpi-20261203` stays on disk
  as the rollback point with Showback 1.3.1. demo-lab also bumped `plugins/releases.lock` to 1.3.2
  (commit `132c3db`) and its handover is `d4c931e`.
  `lab-golden prune --dry-run` reported 114 snapshots to delete; **the owner ordered the prune**
  ("Delet them") on 2026-12-03 and demo-lab runs it (keeps the newest 3 per guest, the CURRENT and the
  undated pre_upgrade / pre-labreset snapshots on VM 9000). demo-lab holds `lab-write` for it and
  reports the result; no golden operation on this repo's side until it confirms.
- **Rollback:** re-upload `morpheus-instance-showback-plugin-1.3.1-all.jar` from its release tag, or revert
  to `golden-plugin-kpi-20261203` (holds 1.3.1).
- **Locks:** `plugin-build`, `lab-write`, `morph-ent-chrome` and `git-hpe-morpheus-ent-plugins` released at
  the end of this session.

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
