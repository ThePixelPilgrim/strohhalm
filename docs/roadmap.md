# Strohhalm — roadmap

Ideas that are wanted but not scheduled. An item here has no spec yet; it gets
one in `docs/superpowers/specs/` when it is picked up.

## Compact a mirror on request

**Recorded:** 2026-12-24

A fresh sync of a large mirror into a new folder came out markedly smaller
than the mirror it replaced (reported as 1.2 GB before, 890 MB after). The
likely reason: every incremental fetch adds its own pack to the mirror and
nothing ever consolidates them, while a fresh mirror is one pack the server
has compressed as a whole. That is the effect `git gc` has on a normal clone.

Wanted: an explicit action the user triggers per repository — never
automatic — that brings a grown mirror back to that compact state.

### Decided (2026-12-24)

- **No new pull.** Compaction opens no connection. It reads the mirror's own
  packs on the device.
- **Copy, then flip.** A single pack holding every object is built beside the
  mirror, which stays untouched meanwhile. Only after the copy is verified does
  it take the place of the mirror's packs, in one step; the old packs are
  removed after that step, never before.
- **Verified means**: every object the old packs held is found in the copy,
  and every ref of the mirror resolves in it.
- **Anything else leaves the mirror as it was**: a failure, a stop, too little
  space, or a process that dies. After a death around the flip the mirror is
  found with either the old packs or the new one, complete.
- **Never during a sync or an archive**: it holds the same app-wide mirror
  lock.

### Built in v0.8.1

`PackCompactor` copies every object once into a single pack, leaving its
compressed bytes as they are and rewriting only a delta's reference to its
base; the indexer that indexes downloads then re-derives every id from content.
`MirrorRepository.adoptCompacted` is the flip. The repository page shows the
number of packs and offers the action from two packs on, and sharing a backup
asks first whether to compact.

Decided while building:

- **Unreachable objects are kept.** Dropping them means parsing commits and
  trees; the engine still interprets no object.
- **Deltas are not recomputed.** The result is as well compressed as the packs
  it came from, minus the repetition. A fresh mirror from the server can still
  be smaller.

### Still open

- **How much it saves on a real grown mirror** — not measured on a device.
- **A foreground hold.** A compaction the system stops in the background loses
  nothing but does not finish.
- **Recomputing deltas, and dropping unreachable objects**, if the measurement
  says the remaining gap to a fresh mirror is worth it.

