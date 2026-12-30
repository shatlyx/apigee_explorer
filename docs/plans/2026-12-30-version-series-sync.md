# Version series sync — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let `apigee_explorer` see, transfer and track the ordered proxy versions kept in `~/IdeaProjects/apigee-oauth/versions/` between two workstations, over the existing end-to-end encrypted channel, choosing which versions to push and pull.

**Architecture:** A new first-class concept, a *version series* (one logical proxy, many ordered versions keyed by folder name `vNNN-<subject>`), built on top of the already-deployed snapshot transport. A small **manifest** (version list + order + base + root `CHANGELOG.md`/`VERSIONS-SUMMARY.md`) always syncs whole; each version's **blob** (its folder, zipped, raw bytes) pushes/pulls on demand. Backend reuses `SnapshotStore` via its own collection pair, mirroring the `Library` feature. No new cryptography; `protocol/` stays identical across both repos.

**Tech Stack:** Java 21, JDK HTTP server, `protocol/Envelope`+`Keys`+`Json`, `JobSeal`, Firestore (`FirestoreSnapshotStore`), vanilla `app.js`/`app.css` (no build), JUnit 5.

**Spec:** `docs/specs/2026-12-30-version-series-sync-design.md`

## Global Constraints

- App UI, code, finding texts and README in **English**; the app (CLI/UI/README) never mentions AI, Claude, a model or LLM tokens. The Versions feature is pure transport — no backend AI operation.
- `protocol/Envelope`, `Keys`, `Json` stay **byte-identical** across `apigee_explorer` and `apigee-map-backend`; `ProtocolVectorTest` passes in both. This feature adds **no** protocol change.
- Keep server calls to the minimum: manifest fetched on page open and Refresh only; blobs only on an explicit push/pull; no polling, no call while typing, no automatic retry. Long transfers poll at the existing `BackendClient.INTERVAL` (2 minutes).
- No Java callouts in generated proxies, no Python in project code.
- Commit/push only when asked; commits authored `shatlyx <shatlyx@proton.me>` (repo-local config). A production backend deploy needs the user's explicit OK each time.
- Byte fidelity: a pulled version is byte-identical to the source, **LF line endings preserved**. Blobs carry raw bytes; pull writes them verbatim.
- Backend part sizes unchanged: `Snapshots.PART` = 750,000 bytes, `Snapshots.MAX_PARTS` = 70 (≈ 52 MiB; a 25 MB version ≈ 34 parts).
- Team-wide visibility, as snapshots: every accepted token sees every series; `from` = first 12 chars of the sender's token hash, `mine` tells the asker.
- Delete semantics (settled): deleting a version removes **both** its blob and its manifest entry, for the whole team, done atomically by the backend.

## Review Focus

- **Version larger than `MAX_PARTS`** (zip > ~52 MiB): push must refuse with a clear message before sending, like `SnapshotService.send` does (HTTP 413). Covered in Task 6.
- **Blob arrives corrupt / a part missing** on pull: reassembly must verify `size` + `sha256` and fail loudly, not write a half version. Covered in Tasks 2 and 7.
- **Concurrent manifest writes** (two workstations push to the same series): a stale manifest write must be refused (optimistic `base` guard, like `Library` `base`), not silently overwrite. Covered in Task 3.
- **Unsafe zip entry** (`..`, absolute path, backslashes) in a pulled blob: must be rejected before any file is written. Covered in Task 7 (reuse `SnapshotService.unzip` guards).
- **Versions root unset or not a directory**: the Versions page lists nothing and says so, and push/pull/scan never throw an uncaught error. Covered in Task 5.

---

## Phase 1 — Series transport (backend) + selective push/pull (app)

### Task 1: Backend `Series` feature skeleton and wiring

Mirror the `Library` feature exactly: a `final class Series` that `handles("series")`, a nullable field on `BackendServer`, and a store built in `BackendMain`.

**Files:**
- Create: `apigee-map-backend/src/main/java/dev/apigeemap/backend/Series.java`
- Modify: `apigee-map-backend/src/main/java/dev/apigeemap/backend/BackendServer.java` (field + constructor params + `start` overload + dispatch in `run`, alongside `Library`/`Snapshots` around lines 144–177, 211–221, 345–353)
- Modify: `apigee-map-backend/src/main/java/dev/apigeemap/backend/BackendMain.java` (add `seriesStore(env)` like `libraryStore`, lines 53–70; pass it into `BackendServer.start`, lines 90–93; extend the startup log line 100–102)
- Test: `apigee-map-backend/src/test/java/dev/apigeemap/backend/SeriesTest.java`

**Interfaces:**
- Consumes: `SnapshotStore` (unchanged), `JobSeal`, `Clock`, `Operations.Failure`, `Json`.
- Produces:
  - `static boolean Series.handles(String type)` → `type.startsWith("series")`
  - `Series(SnapshotStore store, JobSeal seal, Clock clock)`
  - `Object Series.handle(String type, Object body, String tokenHash) throws Operations.Failure` dispatching: `seriesManifestPut`, `seriesManifestGet`, `seriesList`, `seriesBlobPut`, `seriesBlobGet`, `seriesDelete`.
  - `BackendServer.start(config, operations, clock, pacing, port, wait, store, snapshots, library, series)` (new trailing `SnapshotStore series` param; keep the existing shorter overloads delegating with `null`).

- [ ] **Step 1: Write the failing test** — a `SeriesTest` that constructs `new Series(SnapshotStore.inMemory(), new JobSeal(keys.getPrivate()), Clock.systemUTC())` and asserts `Series.handles("seriesList")` is true and `handle("seriesList", Map.of(), token)` returns `{"series": []}` (empty). Follow `SnapshotsTest` setup (keys, token hashes).

```java
@Test
void listsNoSeriesOnAFreshStore() throws Exception {
    Map<?, ?> answer = (Map<?, ?>) series.handle("seriesList", Map.of(), alice);
    assertEquals(List.of(), answer.get("series"));
}
```

- [ ] **Step 2: Run it to verify it fails** — `mvn -o -s <settings> test -Dtest=SeriesTest`. Expected: compile error / class not found.
- [ ] **Step 3: Implement the skeleton** — `Series` with the `handles`/`handle` dispatch and empty-store `seriesList` returning `Map.of("series", List.of())`; other ops may throw `Operations.Failure("not yet")` until Tasks 2–3. Wire the nullable field and dispatch in `BackendServer.run` (`else if (Series.handles(type)) { if (series == null) throw new Operations.Failure("Series are not available on this backend"); reply.put("body", series.handle(type, body, tokenHash)); }`), the `start` overload, and `BackendMain.seriesStore(env)` using `new FirestoreSnapshotStore(db, "seriesParts", "series")` for `firestore`, `SnapshotStore.inMemory()` for `memory`, `null` for unset.
- [ ] **Step 4: Run tests to verify they pass** — `mvn -o -s <settings> test -Dtest=SeriesTest` + full `mvn -o -s <settings> test` (nothing else breaks).
- [ ] **Step 5: Commit** — `feat: add Series backend feature skeleton wired like Library`.

### Task 2: Version blobs (`seriesBlobPut` / `seriesBlobGet`)

Transfer a version's zip in parts, exactly like `snapshotPut`/`snapshotGet`, but tagged by `series` + `version` instead of `proxy`/`label`/`bundles`. The blob index entry carries `kind:"blob"` so it is told apart from manifests in the same collection.

**Files:**
- Modify: `apigee-map-backend/src/main/java/dev/apigeemap/backend/Series.java`
- Test: `SeriesTest.java`

**Interfaces:**
- Consumes: `SnapshotStore.putPart/getPart/keepPart/putIndex/getIndex`, `JobSeal.sealBytes/openBytes`, the `Snapshots.PART`/`MAX_PARTS`/`UNFINISHED` constants (reuse the `Snapshots` package-private constants directly).
- Produces, over the wire:
  - `seriesBlobPut {upload?, index, parts, data, series?, version?, size?, sha256?}` — part `index` of `parts`, base64; first part has no `upload`, gets one back; last part gives `series`, `version`, `size`, `sha256`; backend verifies the whole zip (size + sha256) and answers `{"blob": {id, series, version, size, sha256, parts, created, from, mine}}`.
  - `seriesBlobGet {id, index}` → `{"blob": <described>, "index", "data"}`.
  - Stored index meta includes `"kind": "blob"`, `"series"`, `"version"`, keyed by a fresh UUID; sealed context `"series-blob " + id + " " + index` for parts, `"series-blob " + id` for meta.

- [ ] **Step 1: Write the failing test** — round-trip a 2-part+remainder random zip through `seriesBlobPut` (as another workstation) and `seriesBlobGet`, assert the bytes come back identical and `blob.version`/`blob.series` survive; mirror `SnapshotsTest.keepsTheBytesAndGivesThemBackToAnyWorkstation`.

```java
@Test
void keepsAVersionBlobAndGivesItBackWhole() throws Exception {
    byte[] zip = new byte[Snapshots.PART + 321];
    new Random(5).nextBytes(zip);
    Map<?, ?> blob = uploadBlob(zip, "oauth-dev_01", "v016-remove-validate-flow", alice);
    String id = (String) blob.get("id");
    assertEquals("v016-remove-validate-flow", blob.get("version"));
    // get part 0..n, concat, assertArrayEquals(zip, back)
}
```

- [ ] **Step 2: Run it to verify it fails** — `-Dtest=SeriesTest`. Expected: FAIL ("not yet" / assertion).
- [ ] **Step 3: Implement `seriesBlobPut`/`seriesBlobGet`** — copy the `Snapshots.put`/`get` part logic (parts validation, `size`/`sha256` check over all parts, `keepPart`, `described` with `mine`). Replace `proxy`/`label`/`bundles` with `series`/`version` (validated as non-blank, ≤ `Snapshots.MAX_TEXT`), add `kind:"blob"` to the meta.
- [ ] **Step 4: Run tests to verify they pass** — `-Dtest=SeriesTest` then full `test`.
- [ ] **Step 5: Commit** — `feat: transfer version blobs in parts, tagged by series and version`.

### Task 3: Manifest (`seriesManifestPut` / `seriesManifestGet` / `seriesList`) with stale-write guard

The manifest is one small sealed document per series, keyed by the series id (e.g. `oauth-dev_01`, not a UUID, so it never collides with blob UUIDs in the same collection), with `kind:"manifest"`.

**Files:**
- Modify: `apigee-map-backend/src/main/java/dev/apigeemap/backend/Series.java`
- Test: `SeriesTest.java`

**Interfaces:**
- Produces, over the wire:
  - `seriesManifestPut {series, base?, versions, changelog?, versionsSummary?}` — `versions` is a list of `{name, order, base?, size?, sha256?, changes?}` (≤ ~500 entries, each field length-bounded; `name` ≤ `MAX_TEXT`). `base` is the sha256 of the manifest version this write is based on, absent for the first write. Refused with `Operations.Failure` when a manifest already exists and `base` does not match the stored one (409-style), mirroring `Library`'s `base` guard. Answers `{"manifest": {series, versions, changelog?, versionsSummary?, sha256, updated, from}}` where `sha256` is over the canonical manifest JSON.
  - `seriesManifestGet {series}` → `{"manifest": <described>}` or a `Failure` if none.
  - `seriesList {}` → `{"series": [{series, versions: <count>, updated, from, mine}]}` (summaries only; sorted most-recent first), reading only `kind:"manifest"` entries from `store.list()`.
- Consumes: `SnapshotStore.putIndex/getIndex/list/deleteIndex`, `JobSeal`, `Json`, `sha256`.

- [ ] **Step 1: Write the failing test** — put a manifest with two versions, get it back, assert the list and `sha256`; then a second put with a wrong `base` throws `Operations.Failure`, and with the right `base` succeeds.

```java
@Test
void refusesAStaleManifestWrite() throws Exception {
    Map<?, ?> first = put(manifest("oauth-dev_01", v("v015", 15), v("v016", 16)), null);
    String sha = (String) first.get("sha256");
    assertThrows(Operations.Failure.class, () -> put(manifest("oauth-dev_01", v("v016", 16)), "0".repeat(64)));
    put(manifest("oauth-dev_01", v("v016", 16)), sha); // right base: ok
}
```

- [ ] **Step 2: Run it to verify it fails** — `-Dtest=SeriesTest`. Expected: FAIL.
- [ ] **Step 3: Implement the three ops** — store the sealed canonical JSON via `putIndex(new Index(series, now, sealed))`; compute `sha256` over the canonical `Json.write` of the version list + roots; enforce the `base` guard in `seriesManifestPut`; filter `kind` in `seriesList`.
- [ ] **Step 4: Run tests to verify they pass** — `-Dtest=SeriesTest` then full `test`.
- [ ] **Step 5: Commit** — `feat: store a per-series manifest with an optimistic base guard`.

### Task 4: Atomic `seriesDelete` (blob + manifest entry)

Deleting a version removes its blob (index + parts) **and** drops its entry from the manifest, in one backend operation.

**Files:**
- Modify: `apigee-map-backend/src/main/java/dev/apigeemap/backend/Series.java`
- Test: `SeriesTest.java`

**Interfaces:**
- Produces: `seriesDelete {series, version}` → `{"deleted": version, "manifest": <described>}`. Finds the blob whose meta matches `(series, version)`, deletes its index + all parts, rewrites the manifest without that version (new `sha256`), and returns the updated manifest. A version that exists only in the manifest (no blob) is still dropped from the manifest. `Failure` if the series or version is unknown.

- [ ] **Step 1: Write the failing test** — push a manifest with v015+v016 and a blob for v016; `seriesDelete {series, version:"v016"}`; assert the returned manifest has only v015, `seriesBlobGet` on the old blob id now fails, and the parts are gone from the store.
- [ ] **Step 2: Run it to verify it fails** — `-Dtest=SeriesTest`. Expected: FAIL.
- [ ] **Step 3: Implement `seriesDelete`** — scan `store.list()` for the `kind:"blob"` entry matching `(series, version)`; `deleteIndex` + `deletePart` ×parts; rewrite the manifest via the same canonicalisation as Task 3.
- [ ] **Step 4: Run tests to verify they pass** — `-Dtest=SeriesTest` then full `test`. **Backend is now feature-complete; this is the deploy boundary (needs the user's OK).**
- [ ] **Step 5: Commit** — `feat: delete a version's blob and manifest entry atomically`.

### Task 5: App — versions root setting and series scan

Add a `versionsRoot` setting and a service that reads the local `versions/` tree without any backend call.

**Files:**
- Modify: `apigee_explorer/src/main/java/dev/apigeemap/ui/Settings.java` (add `versionsRoot` record component; update the canonical constructor normalisation line ~35, `fromJson` ~87, and confirm `Json.write(this)` serialises the new component)
- Create: `apigee_explorer/src/main/java/dev/apigeemap/ui/VersionSeriesService.java`
- Modify: `apigee_explorer/src/main/java/dev/apigeemap/ui/UiService.java` (expose `versionsRoot()` from settings; construct the service if useful)
- Test: `apigee_explorer/src/test/java/dev/apigeemap/ui/VersionSeriesTest.java`

**Interfaces:**
- Produces:
  - `Settings` gains `String versionsRoot` (trimmed, default `""`).
  - `record LocalVersion(String name, int order, String base, String date, String changes, Path folder)` — no fingerprint here; `size`/`sha256` are computed on demand by the Task 6 zipper, because the state comparison must hash the exact same zip bytes the backend hashes.
  - `VersionSeriesService(UiService service)`.
  - `List<LocalVersion> VersionSeriesService.scan() throws IOException` — lists immediate sub-folders of `versionsRoot` matching `^v(\d+)-.*`, parses each `CHANGES.md` header (`- Based on:` → `base`, `- Date:` → `date`, first `# vNNN — <title>` → used in the UI), reads the full `CHANGES.md` into `changes`. Root `CHANGELOG.md` / `VERSIONS-SUMMARY.md` are read by `roots()`. No fingerprint is computed here (see Task 6).
  - `Map<String,String> VersionSeriesService.roots() throws IOException` → `{changelog, versionsSummary}` (empty strings when absent).
  - `String VersionSeriesService.seriesId() throws IOException` — the proxy's declared name from any version's `apiproxy` descriptor (`oauth-dev_01`); no source tag (settled decision 3).

- [ ] **Step 1: Write the failing test** — point `versionsRoot` at a temp tree with `v015-x/CHANGES.md` (`- Based on: v014…`) and `v016-y/CHANGES.md`, assert `scan()` returns them ordered by number with the parsed `base` and `folder`, and `roots()` returns a `CHANGELOG.md` placed at the root. An unset/non-directory `versionsRoot` yields an empty list, no throw.
- [ ] **Step 2: Run it to verify it fails** — `mvn -o -s <settings> test -Dtest=VersionSeriesTest`. Expected: FAIL.
- [ ] **Step 3: Implement the setting + `scan`/`roots`/`seriesId`** — add the `Settings` component (touch `fromJson`, normalisation, and verify `GET/PUT /api/settings` round-trips it); implement the scan with tolerant `CHANGES.md` parsing.
- [ ] **Step 4: Run tests to verify they pass** — `-Dtest=VersionSeriesTest,SettingsTest` then full `test`.
- [ ] **Step 5: Commit** — `feat: read local proxy versions from a versions root`.

### Task 6: App — version zipper (byte-faithful) and push

Zip one version folder and push it as a blob; update the manifest. Reuse the snapshot entry layout and `sent()` filter so import stays shared.

**Files:**
- Modify: `apigee_explorer/src/main/java/dev/apigeemap/ui/VersionSeriesService.java`
- Test: `VersionSeriesTest.java`

**Interfaces:**
- Consumes: `SnapshotService.sent(String)` (reuse the NOISE/LEFT_OUT filter — make it package-visible), `SnapshotService.sha256(byte[])`, `service.backend()` (`BackendClient.call`), `Snapshots.PART`/`MAX_PARTS` mirrored as local constants (`SnapshotService.PART`/`MAX_PARTS` already exist).
- Produces:
  - `byte[] VersionSeriesService.zip(Path versionFolder) throws IOException` — entries `apiproxy/…`, `sharedflows/<name>/sharedflowbundle/…`, and top-level files of the version folder (e.g. `CHANGES.md`), raw bytes, sorted, `sent()`-filtered, last-modified times preserved. Refuses a zip over `PART*MAX_PARTS` with a `UiException(413,…)` message like `SnapshotService.send`.
  - `Map<String,Object> VersionSeriesService.push(String version) throws IOException` — zips the version, sends it with `seriesBlobPut` part-by-part (same loop as `SnapshotService.send`, with `series`/`version`/`size`/`sha256` on the last part), then rewrites the manifest with that version's `{name, order, base, size, sha256, changes}` via `seriesManifestPut` (sending the current manifest `base`). Skips the blob when the backend already holds an identical `sha256` for that version (optimisation), still updating the manifest. Returns `{version, size, parts, manifest}`.

- [ ] **Step 1: Write the failing test** — zip a small version folder, unzip with `SnapshotService.unzip`, assert bytes are byte-identical (LF preserved) and `CHANGES.md` is present at the top level; a crafted oversize folder makes `zip` throw 413.
- [ ] **Step 2: Run it to verify it fails** — `-Dtest=VersionSeriesTest`. Expected: FAIL.
- [ ] **Step 3: Implement `zip`/`push`** — reuse the `SnapshotService.send` part loop; keep the push offline-safe (one series, sequential).
- [ ] **Step 4: Run tests to verify they pass** — `-Dtest=VersionSeriesTest` then full `test`.
- [ ] **Step 5: Commit** — `feat: zip and push a selected version as a blob and manifest entry`.

### Task 7: App — list, pull selected, delete

Compare local scan with the backend manifest, pull chosen versions byte-faithfully into `versionsRoot`, and delete.

**Files:**
- Modify: `apigee_explorer/src/main/java/dev/apigeemap/ui/VersionSeriesService.java`
- Test: `VersionSeriesTest.java`

**Interfaces:**
- Produces:
  - `Map<String,Object> VersionSeriesService.list() throws IOException` — calls `seriesManifestGet` (one call), merges with `scan()`, fingerprints each local version with the Task 6 `zip` (local work, no call), returns `{series, versions:[{name, order, base, state, size, changes}], changelog, versionsSummary}` where `state` ∈ `localOnly | remoteOnly | same | differs` (compare local `sha256` with the manifest's). No backend call beyond the manifest get.
  - `List<String> VersionSeriesService.pull(List<String> versions) throws IOException` — for each: find its blob id from the manifest, fetch parts via `seriesBlobGet` (verify `size`+`sha256`), unzip with the same guards as `SnapshotService.unzip` (reject `..`/absolute/backslash), and write the folder verbatim under `versionsRoot/<name>/` (raw bytes, LF preserved, last-modified times from the zip). Writes a version whole; refuses to escape the version folder.
  - `Map<String,Object> VersionSeriesService.delete(String version) throws IOException` — calls `seriesDelete`, returns the updated manifest.

- [ ] **Step 1: Write the failing test** — against an in-memory backend fake (or a started `BackendServer` with `SnapshotStore.inMemory()` as in `SnapshotsTest.sendsFullPartsInRequestsUnderOneMebibyte`): push v016, then `pull(["v016"])` into a fresh `versionsRoot`, assert the folder reappears byte-identical; a tampered blob fails `pull` with no partial folder left.
- [ ] **Step 2: Run it to verify it fails** — `-Dtest=VersionSeriesTest`. Expected: FAIL.
- [ ] **Step 3: Implement `list`/`pull`/`delete`** — reuse `SnapshotService.unzip` (make it package-visible or factor a shared helper) for the safety guards; write under `versionsRoot` only.
- [ ] **Step 4: Run tests to verify they pass** — `-Dtest=VersionSeriesTest` then full `test`.
- [ ] **Step 5: Commit** — `feat: list, pull selected and delete versions of a series`.

### Task 8: App — routes and Versions page

Expose the service over HTTP and add the `#/versions` page, selective by checkbox.

**Files:**
- Modify: `apigee_explorer/src/main/java/dev/apigeemap/ui/UiServer.java` (register routes in `route(...)`, mirroring the snapshot/documentation cases ~line 139+; instantiate `VersionSeriesService` like `snapshots`/`documentation` ~line 54–59)
- Modify: `apigee_explorer/src/main/resources/ui/app.js` (nav entry + `#/versions` view: list with per-version checkboxes and state badge, Push selected / Pull selected / Delete / Refresh, a Diff-two link that reuses the existing bundle diff view)
- Modify: `apigee_explorer/src/main/resources/ui/app.css` (reuse snapshot/list styles)
- Test: `apigee_explorer/src/test/java/dev/apigeemap/ui/UiServerTest.java` (add route coverage)

**Interfaces:**
- Produces HTTP routes (all GET = read, manifest only; POST = explicit action):
  - `GET /api/versions` → `VersionSeriesService.list()`
  - `POST /api/versions/push` `{versions:[...]}` → push each, return the updated manifest
  - `POST /api/versions/pull` `{versions:[...]}` → `pull`, return written names
  - `POST /api/versions/delete` `{version}` → `delete`
- Consumes: the `VersionSeriesService` methods from Tasks 5–7.

- [ ] **Step 1: Write the failing test** — a `UiServerTest` case hitting `GET /api/versions` with a `versionsRoot` set to a temp tree and a fake backend, asserting the JSON shape (`series`, `versions[].state`). Follow the existing snapshot route test.
- [ ] **Step 2: Run it to verify it fails** — `-Dtest=UiServerTest`. Expected: FAIL (route unknown).
- [ ] **Step 3: Implement routes + page** — add the four `case` lines; add the `#/versions` view and nav entry in `app.js`, plain wording only (no AI/Claude/model words), checkboxes for selection, state badges, and a settings field for the versions root.
- [ ] **Step 4: Run tests to verify they pass** — `-Dtest=UiServerTest` then full `test`; then a manual check: `java -jar target/apigee-map.jar ui --port 8788 --settings <isolated copy>`, open `#/versions`, verify list/push/pull against a local `memory` backend.
- [ ] **Step 5: Commit** — `feat: Versions page with selective push and pull`.

## Phase 2 — tracking niceties (optional, after Phase 1 is in use)

### Task 9: Diff between two versions, range selection, richer series view

**Files:** `app.js`, `app.css`, possibly `VersionSeriesService` (a `diff(a,b)` helper reusing the existing bundle diff). 
- [ ] Diff two selected versions in the existing diff view.
- [ ] "From vNNN" range selection for push/pull.
- [ ] Show the base chain and which versions are postponed, from the manifest.
- [ ] Tests for `diff`; commit `feat: diff versions and range selection`.

## Documentation (fold into the task whose deliverable needs it)

- [ ] Update `apigee_explorer/CLAUDE.md` with a **Versions** section (service, routes, page, `versionsRoot` setting) — with Task 8.
- [ ] Update `apigee-map-backend/CLAUDE.md` with the `series*` operations and the `seriesParts`/`series` collections, plus a **State** entry on the deploy — with Task 4 and at deploy time.
- [ ] Note in both: this feature adds no protocol change; `ProtocolVectorTest` untouched.

## Actions outside the app

- [ ] (before use) Deploy the backend with the `Series` feature — **needs the user's explicit OK** (after Task 4). The existing Firestore TTL policy on `*Parts/expires` covers `seriesParts` once the collection name is added to the deploy script's TTL setup; confirm `deploy.sh` creates/keeps the TTL on `seriesParts`.
- [ ] (before use) Set the **versions root** on each workstation (Mac: `~/IdeaProjects/apigee-oauth/versions`; the corporate PC: its local checkout).
- No new secret or token hash; `APIGEE_MAP_SNAPSHOT_STORE` gates the series store as it does snapshots.

## Rollback

Feature is additive and gated: not deploying the backend ops, or leaving `versionsRoot` unset, leaves both the app and the backend exactly as today. Revert the commits to remove it entirely.
