# Search-noise study 2026-12-05 (measurement scripts)

Report: E:/magicdosa-runs/metrics/search-noise-1205.md (data and logs in E:/magicdosa-runs/metrics/search-noise-1205/).
- convert.sh: LogText of every run M / F log; parse.py: searched roots and fetch resolutions to JSON
- analyze.py: the Gumbel final pick recomputed from the logged arm statistics (IsMcts.Halving.best)
- sample.py, replay.sh, replay_parse.py: replay a root sample with arm stats / paired probes (332dfb4 + overlay)
- patch_trace.py, classify.py: the SimTrace hooks applied to a source tree, and the zero-spread classification
- report.py: the report's tables; run.sh, summ.py: variant replays (qFloor) and their summary
- proof.sh, sprt-driver.sh: speed bench, search determinism and the SPRT of the fix
