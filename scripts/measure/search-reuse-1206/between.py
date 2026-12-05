"""What happened between consecutive agent (model) roots of the same game, from logread-1205 text.
Per root: prev root (same turn or not), prev root type, same step or not, events in between:
opp_action (opponent casts / activates / plays / attacks / blocks / chooses), own_draw, shuffle, library_move
(cards leaving a library other than draws), reveal (a card revealed that was not our own play), stack (our action used
the stack, so the opponent got priority and passed), step_pass (the step changed with no opponent action: the opponent
passed with priority). Output: JSON list."""
import re, json, os, sys
DEC = re.compile(r'^\s+> D(\d+) P(\d) (.*?)\s+\[(.*)\]\s*$')
TURN = re.compile(r'^=== Turn (\d+)')
STEP = re.compile(r'^  -- (.*) --$')
L = 'E:/magicdosa-runs/metrics/logread-1205'
out = []
for path in open(f'{L}/picked.txt'):
    g = os.path.basename(path.strip()).replace('.pb.gz', '')
    turn = 0; step = None; prev = None; ev = []; agent = None
    for line in open(f'{L}/{g}.txt', encoding='utf-8'):
        line = line.rstrip('\n')
        m = re.match(r'^P(\d): .*\bagent\b', line)
        if m: agent = m.group(1)
        m = TURN.match(line)
        if m: turn = int(m.group(1)); ev.append('turn'); continue
        m = STEP.match(line)
        if m: step = m.group(1); ev.append('step'); continue
        m = DEC.match(line)
        if m:
            if m.group(4) == 'model':
                d = dict(game=g, id=int(m.group(1)), type=m.group(3).strip(), turn=turn, step=step,
                         prev=None if prev is None else prev['id'], prev_type=None if prev is None else prev['type'],
                         same_turn=prev is not None and prev['turn'] == turn,
                         same_step=prev is not None and prev['turn'] == turn and prev['step'] == step and 'step' not in ev,
                         events=sorted(set(e for e in ev if e not in ('turn', 'step'))))
                out.append(d); prev = d; ev = []
            elif m.group(2) != agent:
                ev.append('opp_decision')
            continue
        s = line.strip()
        if agent is None: continue
        opp = 'P' + ('1' if agent == '0' else '0')
        me = 'P' + agent
        if re.match(rf'^{opp} (casts|activates|plays|blocks|chooses)\b', s) or (s.startswith(f'{opp} attacks:') and 'none' not in s):
            ev.append('opp_action')
        if re.match(rf'^> {opp} ', s):
            ev.append('opp_decision')
        if s.startswith(f'{me} draws'): ev.append('own_draw')
        if s.startswith(f'{opp} draws'): ev.append('opp_draw')
        if 'shuffles' in s: ev.append('shuffle')
        if 'library ->' in s: ev.append('library_move')
        if 'revealed' in s and 'played from hidden' not in s: ev.append('reveal')
        if s.startswith(f'{me} casts') or (s.startswith(f'{me} activates') and 'ability' in s): ev.append('own_stack')
json.dump(out, open('E:/magicdosa-runs/metrics/search-reuse-1206/between.json', 'w'), indent=0)
from collections import Counter
print(len(out), Counter(tuple(d['events']) for d in out if d['same_turn']).most_common(15))
