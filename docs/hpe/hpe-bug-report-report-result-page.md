# Morpheus 9.1.0.3: a report result cannot be opened

## Summary

On HPE Morpheus Enterprise 9.1.0.3 the *Results* tab of **Operations > Reports** lists report
results, but no result opens. A click on any row does nothing. Every URL that names a result answers
the 404 page or falls back to the list. This happens for built-in report types (Tenant Cost, Cloud
Cost) and for a plugin-provided report type alike, so it is not tied to a specific report.

A freshly started report (`POST /api/reports`) ends `ready` and appears in the list with its rows.
The result is reachable over the API and as CSV/JSON; PDF, HTML and XLSX downloads answer HTTP 200
with 0 bytes. The result is therefore not readable in the UI and not exportable in a printable form.

## Environment

| | |
|---|---|
| Appliance | HPE Morpheus Enterprise 9.1.0.3 |
| Browser | Chrome (current), master tenant, all permissions |
| Report types tested | built-in *Tenant Cost* and *Cloud Cost*; a plugin report type (Socket Usage) |

## Steps to reproduce

1. Run any report, for example from **Operations > Reports > Report Types > Tenant Cost > Run Now**.
2. Open **Operations > Reports > Results**. The new result is listed with status *Ready*.
3. Click the row.
4. Alternatively open one of these URLs directly, with the result and type ids from
   `GET /api/reports`:
   - `/operations/reports/results/<resultId>`
   - `/operations/reports/results/<typeId>/<resultId>`
   - `/operations/reports/results/<resultId>?type=<typeId>`
   - `/operations/reports/<resultId>`
   - `/operations/reports/result/<resultId>`

## Expected

A detail page opens and shows the report rows, as in earlier releases, and the PDF/HTML export
produces a document.

## Actual

- **Click on a row:** nothing happens; the URL does not change, for every row and every report type.
- **Direct URLs:** "OOPS! Unable to find page, Error Code: 404", or the plain Results list when the
  path has no matching route.
- **`GET /api/reports/<resultId>`:** HTTP 200, includes `status: ready` and the full `rows` array.
- **`GET /api/reports/download/<resultId>.csv`:** HTTP 200 with the data (about 3.5 kB for 37 rows).
- **`GET /api/reports/download/<resultId>.json`:** HTTP 200 with the data (about 8.8 kB for 37 rows).
- **`GET /api/reports/download/<resultId>.pdf`, `.html`, `.xlsx`:** HTTP 200 with `Content-Length: 0`.

## Impact

Report results cannot be viewed in the UI. Plugins that provide report types have their templates
rendered nowhere, so a rendering error in such a plugin would also stay invisible. The only
workaround is the CSV/JSON download.

## Notes

- Not a size problem: a 2-row result behaves exactly like a 37-row result.
- The appliance is whitelabeled; the header counts and the route fallbacks look correct, only the
  result detail view is missing.
- Screenshots of the list and of the 404 page can be provided on request.
