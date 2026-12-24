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

Open when this is picked up:

- **How to compact.** The engine is built never to read local objects, so a
  real repack would be new ground. Mirroring afresh into a temporary folder
  and swapping it in once it verifies reuses what exists, at the cost of a
  full download.
- **What the user is shown first**: the number of packs and the current size,
  so the action is offered when it would help.
- **Safety**: the old mirror must stay intact until the new one is complete,
  and the free space for both must be checked beforehand.
