"""Parse replay logs (replay.sh): per searched root, each arm's n, mean, sd and the paired probe values."""
import re
import sys

ARMS = re.compile(r'\[(.*?)\|n=(\d+)\|mean=(\S+?)\|sd=(\S+?)\]')
PROBE = re.compile(r'\[(.*?)\|(\S+?)\]')


def parse(path):
    """{(log file, decision id): dict(arms=[(key, n, mean, sd)], probes=[[v per arm]...])}"""
    out = {}
    game = None
    pending = None
    probes = []
    for line in open(path, encoding='utf-8', errors='replace'):
        if line.startswith('search arms:'):
            pending = [(k, int(n), float(m), float(s)) for k, n, m, s in ARMS.findall(line)]
            probes = []
        elif line.startswith('search probe '):
            probes.append([float(v) for _, v in PROBE.findall(line.split(':', 1)[1])])
        elif line.startswith('search debug: decision '):
            did = int(line.split()[3])
            if pending is not None:
                out[did] = dict(arms=pending, probes=probes)
            pending = None
        else:
            m = re.match(r'^(\S+\.pb\.gz): (seat|decisions)', line)
            if m and m.group(2) == 'seat':
                game = m.group(1)
                cur = {}
                out = out
            if m:
                game = m.group(1)
        if line.startswith('search debug: decision ') and game is not None:
            pass
    return out


def parse_by_game(path):
    """Split by the per-log header lines printed before each log ('<file>: seat ..., roots [...]')."""
    res = {}
    game = None
    pending = None
    probes = []
    for line in open(path, encoding='utf-8', errors='replace'):
        m = re.match(r'^(\S+?)\.pb\.gz: seat', line)
        if m:
            game = m.group(1)
            continue
        if line.startswith('search arms:'):
            pending = [(k, int(n), float(mn), float(s)) for k, n, mn, s in ARMS.findall(line)]
            probes = []
        elif line.startswith('search probe '):
            probes.append([float(v) for _, v in PROBE.findall(line.split(':', 1)[1])])
        elif line.startswith('search debug: decision ') and pending is not None:
            res[(game, int(line.split()[3]))] = dict(arms=pending, probes=probes)
            pending = None
    return res


if __name__ == '__main__':
    r = parse_by_game(sys.argv[1])
    for k, v in list(r.items())[:3]:
        print(k, v)
    print(len(r), 'roots')
