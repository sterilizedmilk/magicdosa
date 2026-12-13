"""The HeadToHead side a gate label names, for the helpers that read a run's shards (gate_stats.py, samples.py).

A gate's label (gen1, x4-lazy, e12start) is a name for the report; the runner names the sides after their settings
(x1, x4-A, x4-B) and writes each side's shards to <unit>/shards-<side>. Looking the shards up by the label found
nothing (audit-1214 L4: the tested side's search statistics read 0 decisions, log-samples were empty). The label is
the side's own name when such a folder exists; otherwise it means side B, whose name the units' summaries state
("HEAD TO HEAD <A> (A) vs <B> (B)")."""
import glob
import os
import re

HEAD = re.compile(r"^HEAD TO HEAD (\S+) \(A\) vs (\S+) \(B\)", re.M)


def units(root):
    """Unit and chunk folders (n0, c12, r3.1), without the copies of crashed ones (c6.crashed.1): a crashed chunk is
    run again under its own name, so its games would count twice."""
    return sorted(d for d in glob.glob(os.path.join(root, "[ncr][0-9]*"))
                  if os.path.isdir(d) and ".crashed." not in os.path.basename(d))


def shard_sides(root):
    """Side names that have a shards-<side> folder in some unit."""
    return sorted({os.path.basename(s)[len("shards-"):] for u in units(root) for s in glob.glob(os.path.join(u, "shards-*"))
                   if os.path.isdir(s)})


def names(root):
    """(side A, side B) as the first unit summary that states them, or (None, None)."""
    for u in units(root):
        f = os.path.join(u, "summary.txt")
        if os.path.exists(f):
            m = HEAD.search(open(f, encoding="utf-8", errors="replace").read())
            if m:
                return m.group(1), m.group(2)
    return None, None


def side(root, label):
    """The side a label names: the label itself when it has shards, else side B by the summaries; None if neither."""
    if label in shard_sides(root):
        return label
    return names(root)[1]


def other(root, label):
    """The side opposite the label's, if it has shards (a one-agent run against Forge AI has none): the other side the
    summaries name, else any other side with shards."""
    me, have = side(root, label), shard_sides(root)
    for s in list(names(root)) + have:
        if s is not None and s != me and s in have:
            return s
    return None
