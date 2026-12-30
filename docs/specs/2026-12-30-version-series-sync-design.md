# Design — Version series sync between workstations

- Date: 2026-12-30
- Status: proposed (not implemented)
- Repos touched: `apigee_explorer` (app), `apigee-map-backend` (backend)

## Intent and why

The OAuth2 proxy `oauth-dev_01` is reworked in `~/IdeaProjects/apigee-oauth` as an ordered
series of versions (`versions/v001-… … v016-…`), each a full `apiproxy/` (and sometimes
`sharedflows/`) plus a per-version `CHANGES.md`, with a root `CHANGELOG.md` and
`VERSIONS-SUMMARY.md`. This work is done on two machines: a personal Mac and a corporate
Windows PC. The author wants moving versions between the two machines to be fluid.

Hard requirements:

1. **Opacity of the transfer via the key is preserved.** Nothing in clear on the wire; reuse
   the existing end-to-end encrypted protocol (DHKEM X25519 + HKDF-SHA256 + AES-256-GCM),
   because the corporate network does TLS inspection.
2. **Keep the features that don't have to go.** This is additive; the proxy list, Editor,
   Snapshots, Documentation, Simulator, Mock IdP stay as they are.
3. **The versions are tracked, not just moved.** The app must show the series (which versions
   exist, their order and base), and let the user transfer them.
4. **Selective sync.** The user chooses which versions to push and which to pull; "all" is one
   possible choice, not the only one.

Non-goals:

- No Management API, no cloud Apigee interaction (unchanged project rule).
- The app does **not** run its migration rules, analysis, fixes, Claude operations, or any
  backend AI operation on these versions. The Versions feature is transport + tracking + diff
  only. (Opening a version in the existing proxy/Editor view later is possible but out of scope
  here.)
- No git-based sync (the `apigee-oauth` project is "no git"; requirement 1 rules out a shared
  artifact anyway).

Anti-goal: a version imported on the other machine must be byte-identical to the source,
line endings included (the current base is LF). A sync that "mostly" reproduces a version is a
failure — the diffs that drive the whole project would become noise.

## The core problem: identity

The transport already exists — this is the Snapshots feature. The reason Snapshots cannot be
used as-is is **identity**:

- A snapshot is stored and re-imported by the proxy's *declared name*. Import "goes to the
  proxy of the proxies folder with the same declared name".
- **Every** version `v001…v016` declares the same proxy, `oauth-dev_01`. Importing them as
  snapshots would route them all to the same folder and overwrite each other. They would be
  confused, not tracked.

So the unit of identity for this feature is the **version folder name** `vNNN-<subject>`, under
a **series** (one logical proxy). That is the only genuinely new modelling; everything else is
reuse.

## Approaches considered

- **A — Versions as labelled snapshots.** Point a proxies root at `apigee-oauth/versions/`,
  send/import each `vNNN-*/apiproxy` with the existing Snapshots feature, label = folder name.
  Almost no code. Rejected as the primary design: name collisions must be worked around by hand,
  there is no notion of series/order/base, and `CHANGES.md` / `CHANGELOG.md` /
  `VERSIONS-SUMMARY.md` are not carried. It moves folders; it does not track versions
  (requirement 3).
- **B — A "version series" built on top of the snapshot transport (chosen).** Add a
  first-class series concept, but reuse the chunked encrypted transport unchanged. See below.
- **C — git / shared repo sync.** Rejected: conflicts with the "no git" rule of `apigee-oauth`
  and with requirement 1 (opacity, no shared artifact).

## Chosen design (B)

### Model

- **Series**: one logical proxy. Keyed by a stable series id (default derived from the declared
  proxy name `oauth-dev_01`; a short source tag lets two distinct series coexist if ever
  needed).
- **Version**: one entry in a series, keyed by its folder name `vNNN-<subject>`, carrying:
  - the bundle set exactly as on disk — `apiproxy/…` and, when present,
    `sharedflows/<name>/sharedflowbundle/…`, raw bytes (LF preserved);
  - its `CHANGES.md`;
  - `order` (from the numeric prefix) and `base` (parsed from the `Based on:` line of
    `CHANGES.md`);
  - a content `sha256` and `size`.
- **Series manifest**: small sealed JSON describing the series — its id, the proxy name, the
  ordered list of versions `[{name, order, base, sha256, size}]`, plus the root `CHANGELOG.md`
  and `VERSIONS-SUMMARY.md`. The manifest is light and holds **no bundle bytes**.

### Transport reuse (where the opacity comes from)

The heavy, already-deployed machinery is reused untouched:

- A **version blob** (the zip of one version's bundle set) travels exactly like a snapshot:
  parts of 750,000 bytes, ≤ 70 parts, each part sealed with `JobSeal.sealBytes`, re-assembled
  and verified by `sha256` on the backend. A 25 MB version ≈ 34 parts (well under the limit).
- The **manifest** is a single sealed document (< 900 KB), like a Library file description:
  paths and names are never in clear.
- Everything goes through `protocol/Envelope`, `Keys`, `Json` — identical in both repos. No new
  cryptography is introduced.

### Selective sync (requirement 4)

- The **manifest always syncs whole.** It is what lets a machine *see* that a version exists
  elsewhere before deciding to pull it; it is small, so this is cheap. Sent on page open and on
  Refresh only (no polling).
- **Version blobs are per-version, on demand.** Push only the ticked versions; pull only the
  ticked ones. Three granularities offered in the UI: one version, a range ("from vNNN"), or the
  whole series.
- Optimisation (not a new concept, uses the `sha256` already in the store): a version whose
  content hash already matches the backend is shown as *same* and skipped on push.

### App side (`apigee_explorer`)

- New setting: a **versions root** path (e.g. `…/apigee-oauth/versions`). Independent of the
  single-proxy workflow.
- New service `ui/VersionSeries` + page `#/versions`:
  - List `vNNN-*` folders under the root; parse each `CHANGES.md` header (title, base, date);
    read root `CHANGELOG.md` / `VERSIONS-SUMMARY.md`.
  - Compute a content `sha256` per version.
  - Fetch the backend manifest; show per-version state: **local only**, **remote only**,
    **same**, **differs**.
  - Actions: **Push selected**, **Pull selected**, **Diff two versions** (reuse the existing
    bundle diff), **Delete remote** (see Open questions).
  - Pull reconstructs `versions/<name>/` with raw bytes (LF preserved); the series and ordering
    come from the manifest.
- Honour the "minimum server calls" rule: manifest on open/Refresh only; blobs only on explicit
  push/pull; no freshness polling; poll long transfers at the existing 2-minute interval
  (`BackendClient.INTERVAL`).
- Plain wording only on the page ("Versions", "Push", "Pull", "Diff"): no mention of AI, Claude,
  model or tokens (existing rule).

### Backend side (`apigee-map-backend`)

- New operations, no Claude call:
  - `seriesManifestPut` / `seriesManifestGet` / `seriesList` — the sealed manifest (one document
    per series).
  - version blobs reuse the snapshot parts path. Two options (decide at build time):
    1. add optional `series` + `version` fields to `snapshotPut`/`snapshotList`, and let the
       Snapshots page filter out series-owned entries; or
    2. a thin parallel `seriesBlobPut`/`seriesBlobGet`/`seriesBlobDelete` wrapping the same
       `Snapshots`/`FirestoreSnapshotStore` parts code.
    Recommendation: option 2, so the existing Snapshots feature and its tests stay untouched.
- Team-wide visibility, like snapshots: every accepted token sees the series; `from` = first 12
  chars of the sender's token hash, `mine` tells the asker.
- Reuse `FirestoreSnapshotStore` (collections like `seriesManifests`, `seriesParts` with a TTL on
  `expires` until a version blob is complete, then `seriesBlobs`). `APIGEE_MAP_SNAPSHOT_STORE`
  gates it, as today.

## Delivery in two phases

1. **Transport of a series.** Manifest put/get/list + per-version push/pull (reusing the parts
   code) + a minimal Versions page with the four states and selective push/pull. Deployable
   quickly; this already makes Mac↔PC fluid.
2. **Tracking niceties.** Diff between two versions, range selection, delete remote, richer
   series view (base chain, which versions are postponed).

## Impact and risks

- Additive; no change to the proxy list, Editor, Snapshots, Documentation, Simulator, Mock IdP.
- Firestore footprint: pushing all 16 versions ≈ 240 MB (versions differ by only 2–3 files, so
  full-version blobs are wasteful but simple). Acceptable for v1; a content-addressed, per-file
  dedup is a possible later optimisation, noted as a tradeoff, not built now.
- Line endings / byte fidelity: blobs carry raw bytes, pull writes them verbatim → LF preserved.
- Protocol files must stay identical across both repos (`ProtocolVectorTest`).

## Actions outside the app

- [ ] (before use) Deploy the backend with the new operations — needs the author's explicit OK,
  as every production deploy does.
- [ ] (before use) Set the versions-root path on each machine.
- Firestore TTL/role reuse the existing snapshot setup; no new secret or token hash.

## Decisions (settled 2026-12-30)

1. **Delete semantics.** Deleting a version from the backend removes **both the blob and its
   manifest entry** — the version disappears from the series as seen by every machine. Any team
   token may delete, as with snapshots today. (A machine that still holds that version locally
   keeps it; it simply shows as *local only* afterwards.)
2. **Blob storage.** Option 2: a thin parallel `seriesBlobPut` / `seriesBlobGet` /
   `seriesBlobDelete` wrapping the existing `Snapshots` / `FirestoreSnapshotStore` parts code,
   so the Snapshots feature and its tests stay untouched.
3. **Series id.** Only `oauth-dev_01` for now; no source tag. The id derivation leaves room to
   add one later without a data migration (the manifest already carries the proxy name).

## Rollback

Feature is additive and gated by the versions-root setting and the backend ops; disabling the
setting / not deploying the ops leaves the app and backend exactly as today.
