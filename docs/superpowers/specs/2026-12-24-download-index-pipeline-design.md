# Strohhalm — downloading and indexing as a pipeline

**Date:** 2026-12-24
**Status:** implemented in `v0.8.0`; revised after the design check below
**Builds on:** `2026-07-26-sha256-mirror-engine-design.md` (the engine being
split) and `2026-07-25-strohhalm-design.md` (runner, foreground service, UI).

## Purpose

A sync of several repositories runs them strictly one after another, and each
one does two unlike things in turn: it receives a pack from the network, then
resolves that pack on the device. The first waits on the server and the link;
the second burns CPU and reads flash. While one repository is indexing, the
network sits idle, and while the next one downloads, the CPU does.

This makes the two stages overlap: once a repository's pack has arrived and
indexing begins, the next repository starts downloading. Wall-clock time
shrinks, and with it the time the radio and the wake state are held.

### Success criteria

- While repository A is being indexed, repository B's download is in flight.
- At no time are two downloads running, and at no time two indexings.
- A sync of a single repository behaves exactly as before.
- Each repository row shows its own phase; the notification summarises all of
  them.
- A mirror is never left with refs that point at objects not yet indexed, no
  matter where the process dies or the user stops it.
- `MirrorEndToEndTest` still passes: real `git fsck --strict` accepts the
  result.

### Not in scope

- **More than one download at a time.** Against the same forge it gains
  little and multiplies the failure cases.
- **More than one indexing at a time.** Total CPU work is the same either way;
  the energy effect on a phone is unknown and could go either direction, and
  memory doubles — the indexer's object table and delta cache exist once per
  running instance, which is the risk on the 1.9 GB repository. The lane count
  is a named constant so a later measurement (`dumpsys batterystats` over two
  runs) can change it.
- **Parallel delta resolution inside one indexing.**
- **Resuming a downloaded but unindexed pack after the process died.** The next
  sync downloads it again.

## What the design check changed

The design as first written was modelled in the system design language of
`~/Projects/bauaufsicht` and checked with `sdlint`; the model of the whole app
now lives in `design/`. The checker found three things in the first draft, and
writing the model showed a fourth. This document describes the design after
they were resolved.

- **Two writers of a mirror's refs** (`two-owners`). The download wrote refs
  when nothing was new, the indexing wrote them after resolving. The rule
  "refs only after indexing" had no single keeper. Now `MirrorRepository` is
  the one place refs are written, under one rule: only for a ref list confirmed
  against objects already held, or after the pack that brings the missing ones
  is indexed.
- **The row's status and the log entry were each derived twice** from the two
  lanes (`twin-facts`). Now one function concludes an attempt, whichever lane
  it ended in, and both records come from it.
- **A request was decided twice** (`derive-cycle` between the run flag and the
  scheduled request). `ScheduledSync` read `running` and then asked the runner,
  which reads it again. Now only the runner decides, and its answer
  (`SyncLaunch`) says whether a run started, one was in flight, or there was
  nothing to sync.
- **Three places deleted a temporary pack.** Now only the engine removes
  packs; the runner hands a queued pack back through `GitMirror.discard`.

A mirror depends on its own earlier state — a download reads the refs a later
indexing rewrites. The model states this as a record changed over time, and
the runner promises what makes it safe: one run at a time, each repository
attempted once per run.

Check the model with:

```bash
~/Projects/bauaufsicht/target/release/sdlint check design --deny-warnings --source .
```

## The engine seam

### `PackIndexer`

`consume` is replaced by its two halves, which already run back to back inside
`KotlinPackIndexer.consume`:

- `receive(pack, objectsDir, progress): ReceivedPack` writes the stream to the
  temporary `incoming-….pack` and returns its file and byte count. Network
  bound. It verifies nothing beyond what it does today while writing.
- `index(received, hash, objectsDir, progress): PackResult` scans, resolves
  deltas, writes the `.idx`, and moves the pack to its final name. CPU and disk
  bound.

`receive` followed by `index` must produce byte-identical `.pack` and `.idx`
files to the present `consume`. If `index` fails or is cancelled, it deletes
the temporary pack, as `consume` does now.

### `GitMirror`

`sync` is split the same way:

- `download(remoteUrl, destination, pinnedFingerprint, progress): DownloadOutcome`
  opens the SSH channel, reads the advertisement and the ref list, fetches the
  pack through `PackIndexer.receive`, and **closes the channel**. It returns
  one of:
  - `Finished(MirrorOutcome)` — nothing to index: the mirror was up to date
    (refs rewritten as today), the remote was empty, or the attempt failed.
  - `Downloaded(PendingIndex)` — the received pack, the object hash, the refs to
    write and the destination. To everything above the engine it is opaque.
    The refs as they were before are not carried: `index` reads them when it
    writes, which is when they count.
- `index(pending, progress): MirrorOutcome` runs `PackIndexer.index`, then
  writes the refs, then computes the same `Success` as today.
- `discard(pending)` gives up a downloaded pack that will not be indexed.
- `sync` remains as both stages back to back, for tests and single calls.

**Refs are written only after indexing succeeds.** This ordering is the whole
safety argument: anything that goes wrong between the stages leaves the old
mirror valid and an orphaned temporary pack. The existing rule in
`ProtocolMirror.mirror` — a destination without `HEAD` is removed before a
sync — continues to clean up a first clone that never finished. A leftover
`incoming-*.pack` in an existing mirror is deleted at the start of that
repository's next `download`.

The stderr harvest on failure stays inside `download`, where the channel is
still open. Failures in `index` are local and are mapped through
`SyncErrors.fromException` as today.

`JGitMirror`, still present and unused, extends `WholeSyncMirror`: its whole
sync counts as the download stage and returns `Finished`; its `index` is
unreachable and throws.

## The pipeline in `SyncRunner`

Two coroutines inside the one job `launch` already creates, joined by an
unbounded channel of `PendingIndex`:

- **The download lane** walks the repositories in the order `repos.all()`
  gives them. For each it marks the row syncing, calls `download`, and either
  finishes the repository on the spot (`Finished`) or hands it to the channel.
  When the list is exhausted it closes the channel.
- **The index lane** takes one pending pack at a time, calls `index`, and
  finishes the repository.

"Finishing" is one function, `conclude`, called from both lanes: `markSuccess`
or `markFailure`, and one `SyncEvent`.

The channel is unbounded because a waiting pack already sits in its mirror's
pack directory and costs no space beyond what the sync needs anyway.

Everything `launch` guards stays as it is and wraps both lanes: the `running`
flag, the mirror lock against archives, the foreground hold, and the release
order in `finally`.

`launchSyncOne` uses the same pipeline with a list of one.

### Failures

A failure belongs to its repository, as now. A failed download does not stop
later downloads or any indexing; a failed indexing does not stop downloads or
later indexings.

### Cancelling

`cancel()` cancels the job, and with it both lanes. Both `download` and `index`
run their blocking work under `runInterruptible`, as `sync` does today. Under
`NonCancellable`:

- the repository in the download lane and the one in the index lane are marked
  `CANCELLED` and logged;
- every repository still waiting in the channel is marked `CANCELLED`, logged,
  and its pack handed back to the engine with `discard`;
- repositories the download lane had not reached are untouched.

### Scheduled syncs

`ScheduledSync` asks the runner with `launchAll` and acts on the `SyncLaunch`
it gets back; it no longer reads `running` before asking. Once a run has
started it waits on `running` as before.

## Progress and display

### Model

`SyncRunner.progress` changes from `StateFlow<SyncProgress?>` to
`StateFlow<SyncRunProgress?>`, null when nothing runs:

- `total` — how many repositories this run covers;
- `finished` — how many have ended, in any outcome;
- `active: List<SyncProgress>` — every repository currently in a phase.

`SyncProgress` gains a `phase`:

- `DOWNLOADING` — from contacting the server until the pack has arrived;
- `QUEUED` — pack on disk, waiting for the index lane;
- `INDEXING` — being resolved.

`task`, `completed`, `total` and `startedAt` keep their meaning within a phase.

### Rows and detail screen

`RepoListViewModel` and `RepoDetailViewModel` look their repository up in
`active` instead of comparing one id. A row is "in progress" from the start of its
download to the end of its indexing; a `QUEUED` row says it is waiting to be
indexed.

### Notification

One notification, summarising: finished count of total, the repository being
downloaded, the repository being indexed — for example
"3 of 8 · downloading bauaufsicht · indexing yamiro". The progress bar follows
the index lane when it has a known total, otherwise the download lane.

`ForegroundSession` keeps its rule that nothing is posted after the session
finishes; "finished" stays "progress is null".

All new text goes through `strings.xml`.

### Activity log

Still one `SyncEvent` per repository per attempt. Its duration runs from the
start of the download to the end of the indexing and therefore includes time
spent queued.

## Testing

JVM unit tests, written first.

- **Pipeline, with a fake `GitMirror` whose stages block on test-controlled
  gates:**
  - B's download starts while A is indexing;
  - never two downloads, never two indexings;
  - a download failure in A lets B complete; an index failure in A lets B
    complete;
  - `Finished` repositories never reach the index lane;
  - cancel while A indexes, B waits and C downloads: all three end
    `CANCELLED`, B's and C's packs are gone, D is untouched;
  - `running` goes false, and the mirror lock is released, only after both
    lanes have ended;
  - progress lists the right phases and counts at each gate and is null at
    the end.
- **Indexer split:** `receive` then `index` yields the same `.pack` and `.idx`
  bytes as the fixtures expect today; a failed `index` leaves no temporary
  pack.
- **Engine:** the existing `ProtocolMirror` tests run through `download` then
  `index`; refs are unchanged on disk after `download` alone.
- **`MirrorEndToEndTest`** unchanged in what it asserts.
- **`ForegroundSessionTest`:** summary for one lane and for both lanes, and
  nothing posted once progress is null.

### To verify on hardware

- With the eight repositories, a full sync finishes sooner than before.
- Memory holds while the 1.9 GB repository indexes and another downloads.
- The notification shows both lanes and disappears at the end.
- Stop from the notification ends both lanes.
