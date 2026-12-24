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

The design model carries this as the component `Compactor` and the fact
`mirror_packs`, which `MirrorStore` alone owns (`design/engine.design`); the
places are marked `at unknown` until it is built.

### Open when this is picked up

- **This is the engine's first reader of local objects.** Until now it is
  built never to read them. Enumerating the objects of several packs and
  writing them into one is new ground, and its memory behaviour on the largest
  mirror has to be bounded the way the indexer's is.
- **How much comes from duplicates.** The engine declines thin packs and
  offers only ref tips as haves, so every fetch pack is self-contained and
  repeats objects the mirror already holds. If that is where the growth comes
  from, keeping each object once already gives most of the gain, without
  walking history to drop unreachable objects. This is a guess from the code,
  not a measurement; counting duplicate ids across the packs of a grown mirror
  would settle it.
- **Deltas.** An offset delta names its base by position within its own pack,
  so entries cannot be copied across packs unchanged.
- **What the user is shown first**: the number of packs and the current size,
  so the action is offered when it would help.
- **How the flip is made atomic** on the filesystems a backup folder can sit
  on, including a removable card.
