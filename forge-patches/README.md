# Forge patches

The `forge` submodule is pinned to a **local-only commit**: upstream Card-Forge/forge `master` at the commit in `BASE`,
plus the patches in this folder, one commit each. No remote has this commit (it is not pushed to any fork), so
`git submodule update` alone cannot fetch it in a fresh clone. `.gitmodules` still points at upstream.

`scripts/install-forge.ps1` recreates it when it is missing: it fetches `BASE` from upstream, applies the patches with
`git am --committer-date-is-author-date`, using the patch author as committer, and checks that the result has the
pinned hash. `-CheckoutOnly` stops before the Maven install. By hand:

```powershell
git -C forge fetch --depth 1 origin <BASE>
git -C forge checkout --detach <BASE>
$env:GIT_COMMITTER_NAME = "sterilizedmilk"; $env:GIT_COMMITTER_EMAIL = "28434608+sterilizedmilk@users.noreply.github.com"
git -C forge am --committer-date-is-author-date (Get-ChildItem forge-patches\*.patch | Sort-Object Name).FullName   # every patch, in order
git -C forge rev-parse HEAD   # must equal the gitlink: git ls-tree HEAD forge
```

| Patch | What | Status |
| --- | --- | --- |
| `0001-Count-ability-IDs-per-game-and-keep-AiCache-per-game.patch` | Per-game ability/trigger/static/replacement/stack-instance ID counters and a per-game `forge.ai.AiCache`, so Forge games on several threads of one JVM play as they do alone (`docs/upstream-candidates.md` section 1) | Upstream PR draft, not yet submitted (2026-11-29) |
| `0002-AI-evaluate-on-the-calling-thread-instead-of-a-threa.patch` | Forge AI evaluates on the calling thread instead of a new `Game AI Eval` thread per priority decision and a pool of `availableProcessors()` threads per attack declaration. Behind `-Dforge.ai.evalOnCaller` (off by default, today's behaviour); our `GameCreation` turns it on (`docs/upstream-candidates.md` section 25) | Upstream PR candidate, not submitted (2026-12-01) |

When a patch is merged upstream, drop it here; when all are, pin the submodule to an upstream commit again and delete this folder.
A local Forge patch is allowed only in a form that can go upstream (decision 2026-12-01).
`*.patch -text` (`.gitattributes`) keeps the files byte-identical, which the hash check depends on.
