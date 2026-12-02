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
git -C forge am --committer-date-is-author-date ..\forge-patches\0001-Count-ability-IDs-per-game-and-keep-AiCache-per-game.patch ..\forge-patches\0002-Skip-keyword-view-properties-in-DummyCardView.patch
git -C forge rev-parse HEAD   # must equal the gitlink: git ls-tree HEAD forge
```

| Patch | What | Status |
| --- | --- | --- |
| `0001-Count-ability-IDs-per-game-and-keep-AiCache-per-game.patch` | Per-game ability/trigger/static/replacement/stack-instance ID counters and a per-game `forge.ai.AiCache`, so Forge games on several threads of one JVM play as they do alone (`docs/upstream-candidates.md` section 1) | Upstream PR draft, not yet submitted (2026-11-29) |
| `0002-Skip-keyword-view-properties-in-DummyCardView.patch` | `DummyCardView` skips the keyword view properties (keywords, annihilator, ward, divide damage, mana colour background) that only a GUI reads; keeps the keyword cache. About 6% of a search simulation's CPU (`docs/upstream-candidates.md` section 25) | Local perf patch (2026-12-02); upstream PR candidate, extends #11780 |

When the patch is merged upstream, pin the submodule to an upstream commit again and delete this folder.
`*.patch -text` (`.gitattributes`) keeps the files byte-identical, which the hash check depends on.
