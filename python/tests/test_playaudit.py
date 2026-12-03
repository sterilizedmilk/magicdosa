"""Play audit metrics on small hand-built shards (only the columns the audit reads)."""

from typing import Dict, List

import pyarrow as pa
import pytest

from magicdosa import playaudit as pa_

STEPS = [f"step_{i}" for i in range(15)]
GLOBAL = (["turn", "my_turn"] + STEPS + ["combat_known", "my_atk_this_turn", "my_atk_lethal", "my_atk_approx",
          "opp_atk_max", "opp_atk_max_ratio", "opp_atk_min_ratio", "mana_known", "mana_total", "opp_mana_known", "opp_mana_total",
          "e10_my_reach_known", "e10_my_reach_lethal_confirmed", "e10_my_reach_approx", "e10_opp_reach_lethal_possible"])
TOKEN = ["mine", "life", "mulligans", "power", "zone_2", "zone_3"]
CAND = ["mana_ability", "keep", "cmb_known", "cmb_blockable", "cmb_attacker_dies", "cmb_blocker_dies", "cmb_approx",
        "after_known", "after_total", "e10_tgt_known", "e10_tgt_removed", "e10_tgt_bounced", "e10_tgt_damage",
        "e10_tgt_life", "e10_tgt_stopped", "e10_tgt_approx"]


@pytest.fixture(scope="module")
def names():
    return pa_.Names()


def card(names, name: str) -> int:
    return next(i for i, n in names.card.items() if n == name)


def players(me_life=20, opp_life=20) -> List[dict]:
    return [dict(kind=1, f=dict(mine=1, life=me_life / 20)), dict(kind=1, f=dict(mine=0, life=opp_life / 20))]


def row(seat, dec, dtype, turn, my_turn, step, tokens, cands, chosen, winner=0, g=None) -> dict:
    gl = dict(turn=turn / 40, my_turn=1.0 if my_turn else 0.0, **{f"step_{step}": 1.0})
    gl.update(g or {})
    return dict(seat=seat, dec=dec, dtype=dtype, g=gl, tokens=tokens, cands=cands, chosen=chosen,
                result=1.0 if seat == winner else 0.0)


def build(rows: List[dict], names) -> pa_.Game:
    cols: Dict[str, list] = {k: [] for k in ("game_id", "decision_id", "seat", "decision_type", "step", "decider",
                                              "chosen", "result", "is_draw", "global", "token_feat", "token_kind",
                                              "token_card", "cand_feat", "cand_kind", "cand_card", "cand_key",
                                              "cand_ref0", "attr_token", "attr_string")}
    for r in rows:
        cols["game_id"].append("t-0-g1")
        cols["decision_id"].append(r["dec"])
        cols["seat"].append(r["seat"])
        cols["decision_type"].append(r["dtype"])
        cols["step"].append(0)
        cols["decider"].append(2)
        cols["chosen"].append(r["chosen"])
        cols["result"].append(r["result"])
        cols["is_draw"].append(False)
        cols["global"].append([float(r["g"].get(n, 0.0)) for n in GLOBAL])
        cols["token_feat"].append([float(t.get("f", {}).get(n, 0.0)) for t in r["tokens"] for n in TOKEN])
        cols["token_kind"].append([t["kind"] for t in r["tokens"]])
        cols["token_card"].append([t.get("card", 0) for t in r["tokens"]])
        at, ast = [], []
        for i, t in enumerate(r["tokens"]):
            for s in t.get("attrs", ()):
                at.append(i)
                ast.append(names.string[s])
        cols["attr_token"].append(at)
        cols["attr_string"].append(ast)
        cols["cand_feat"].append([float(c.get("f", {}).get(n, 0.0)) for c in r["cands"] for n in CAND])
        cols["cand_kind"].append([c["kind"] for c in r["cands"]])
        cols["cand_card"].append([c.get("card", 0) for c in r["cands"]])
        cols["cand_key"].append([c.get("key", 0) for c in r["cands"]])
        cols["cand_ref0"].append([c.get("ref0", -1) for c in r["cands"]])
    floats = {"global", "token_feat", "cand_feat", "result"}
    arrays = {}
    for k, v in cols.items():
        if k in ("game_id",):
            arrays[k] = pa.array(v, pa.string())
        elif k == "is_draw":
            arrays[k] = pa.array(v, pa.bool_())
        elif k in floats:
            arrays[k] = pa.array(v, pa.list_(pa.float32()) if k != "result" else pa.float32())
        elif isinstance(v[0], list):
            arrays[k] = pa.array(v, pa.list_(pa.int32()))
        else:
            arrays[k] = pa.array(v, pa.int32())
    meta = {"global_features": ",".join(GLOBAL), "token_features": ",".join(TOKEN),
            "candidate_features": ",".join(CAND), "match_id": "t-0"}
    table = pa.table(arrays).replace_schema_metadata(meta)
    game = pa_.Game(table)
    game.table = table
    return game


PASS = dict(kind=pa_.K_PASS)


def audit(game, names) -> dict:
    a = pa_.Audit(names)
    a.add(game)
    return a.summary(min_offers=1)


def test_self_kill_by_shock_land(names):
    vents = card(names, "Steam Vents")
    rows = [row(1, 1, 1, 1, True, 5, players(), [PASS], 0, winner=1),
            row(0, 2, 1, 2, True, 5, players(2, 5), [PASS, dict(kind=pa_.K_PLAY_LAND, card=vents)], 1, winner=1)]
    s = audit(build(rows, names), names)
    assert s["self_kill"]["own_turn"] == 1
    assert s["self_kill"]["actions"] == {"play Steam Vents": 1}


def test_no_self_kill_when_combat_damage_follows(names):
    rows = [row(1, 1, 1, 1, True, 5, players(), [PASS], 0, winner=1),
            row(0, 2, 1, 2, False, 8, players(2, 5), [PASS, dict(kind=pa_.K_CAST, card=card(names, "Violent Urge"))], 1,
                winner=1)]
    assert audit(build(rows, names), names)["self_kill"]["own_turn"] == 0


def test_confirmed_kill_not_attacked_and_lost(names):
    swift = dict(kind=2, card=card(names, "Monastery Swiftspear"), f=dict(mine=1, power=0.3, zone_3=1),
                 attrs=["type:Creature"])
    lethal = dict(combat_known=1, my_atk_this_turn=1, my_atk_lethal=1, opp_mana_known=1)
    rows = [row(0, 1, 1, 1, True, 5, players(10, 3) + [swift], [PASS], 0, winner=1, g=lethal),
            row(0, 2, pa_.D_ATTACK, 1, True, 7, players(10, 3) + [swift],
                [dict(kind=pa_.K_ATTACK, ref0=2), dict(kind=pa_.K_DONE)], 1, winner=1, g=lethal),
            row(1, 3, 1, 2, True, 5, players(3, 10), [PASS], 0, winner=1)]
    s = audit(build(rows, names), names)
    d = s["lethal"]["combat.exact_tapped_out"]
    assert d["turns"] == 1 and d["lost"] == 1 and d["closed"] == 0
    assert d["missed_attack"]["none"] == 1
    assert s["examples"]["lethal_missed_combat"][0]["attackers_offered"] == 1


def test_confirmed_kill_closed(names):
    lethal = dict(combat_known=1, my_atk_this_turn=1, my_atk_lethal=1, opp_mana_known=1, opp_mana_total=0.2)
    rows = [row(1, 1, 1, 1, True, 5, players(), [PASS], 0, winner=0),
            row(0, 2, 1, 2, True, 5, players(10, 3), [PASS], 0, winner=0, g=lethal)]
    d = audit(build(rows, names), names)["lethal"]["combat.exact_open"]
    assert d["turns"] == 1 and d["closed"] == 1


def test_chump_and_free_block(names):
    bl = dict(kind=2, card=card(names, "Dragon's Rage Channeler"), f=dict(mine=1, power=0.1, zone_3=1))
    chump = dict(kind=pa_.K_BLOCK, ref0=2, f=dict(cmb_known=1, cmb_blockable=1, cmb_blocker_dies=1))
    free = dict(kind=pa_.K_BLOCK, ref0=2, f=dict(cmb_known=1, cmb_blockable=1, cmb_attacker_dies=1))
    rows = [row(1, 1, 1, 1, True, 5, players(), [PASS], 0),
            row(0, 2, pa_.D_BLOCK, 1, False, 8, players(18, 20) + [bl], [chump, dict(kind=pa_.K_DONE)], 0,
                g=dict(opp_atk_max=0.15, opp_atk_max_ratio=0.17)),
            row(0, 3, pa_.D_BLOCK, 3, False, 8, players(18, 20) + [bl], [free, dict(kind=pa_.K_DONE)], 1)]
    c = audit(build(rows, names), names)["combat"]
    assert c["chump_not_facing_lethal"] == 1 and c["chump_facing_lethal"] == 0
    assert c["free_block_chances"] == 1 and c["free_block_missed"] == 1


def test_sorcery_left_in_main2_and_card_use(names):
    pre = card(names, "Preordain")
    bauble = card(names, "Mishra's Bauble")
    hand = dict(kind=2, card=pre, f=dict(mine=1, zone_2=1), attrs=["type:Sorcery"])
    cands = [PASS, dict(kind=pa_.K_CAST, card=pre, ref0=2, f=dict(after_known=1, after_total=0.1)),
             dict(kind=pa_.K_CAST, card=bauble, f=dict(after_known=1, after_total=0.2))]
    g = dict(mana_known=1, mana_total=0.2)
    rows = [row(0, 1, 1, 1, True, 12, players() + [hand], cands, 0, g=g),
            row(1, 2, 1, 2, True, 5, players(), [PASS], 0)]
    s = audit(build(rows, names), names)
    assert s["mana"]["sorcery_speed_left"] == 1
    assert s["mana"]["left_castable_cards"] == {"Preordain": 1}   # the Bauble spends no mana
    use = {x["action"]: x for x in s["card_use"]}
    assert use["cast Mishra's Bauble"]["chosen"] == 0 and use["cast Mishra's Bauble"]["games_offered"] == 1


def test_mulligan_by_lands(names):
    land = dict(kind=2, f=dict(mine=1, zone_2=1), attrs=["type:Land"])
    spell = dict(kind=2, f=dict(mine=1, zone_2=1))
    keep = [dict(kind=pa_.K_KEEP, f=dict(keep=1)), dict(kind=pa_.K_KEEP)]
    rows = [row(0, 1, pa_.D_MULLIGAN, 0, True, 1, players() + [land] + [spell] * 6, keep, 0)]
    s = audit(build(rows, names), names)
    assert s["mulligan"]["by_hand"] == {"7cards_1lands": {"keep": 1}}
    assert s["mulligan"]["odd_keep"] == 1


def test_markdown_renders(names):
    rows = [row(0, 1, 1, 1, True, 5, players(), [PASS], 0)]
    text = pa_.markdown(audit(build(rows, names), names))
    assert text.startswith("# Play audit")


def test_declared_lethal_not_attacked(names):
    swift = dict(kind=2, card=card(names, "Monastery Swiftspear"), f=dict(mine=1, power=0.3, zone_3=1))
    lethal = dict(combat_known=1, my_atk_this_turn=1, my_atk_lethal=1)
    rows = [row(0, 1, pa_.D_ATTACK, 1, True, 7, players(10, 3) + [swift],
                [dict(kind=pa_.K_ATTACK, ref0=2), dict(kind=pa_.K_DONE)], 1, winner=1, g=lethal),
            row(1, 2, 1, 2, True, 5, players(3, 10), [PASS], 0, winner=1)]
    c = audit(build(rows, names), names)["combat"]
    assert c["decl_lethal"] == {"all": 0, "partial": 0, "none": 1}
    assert c["decl_lethal_missed"]["none"] == 1


def test_per_seat_shards_are_joined(names, tmp_path):
    """Self-play writes one shard per seat; the self-kill check must see the other seat's later decisions."""
    import pyarrow.ipc as ipc
    rows = [row(1, 1, 1, 1, True, 5, players(), [PASS], 0, winner=1),
            row(0, 2, 1, 2, True, 5, players(2, 5), [PASS, dict(kind=pa_.K_CAST, card=card(names, "Violent Urge"))], 1,
                winner=1),
            row(1, 3, 1, 2, False, 5, players(5, 2), [PASS], 0, winner=1)]
    paths = []
    for seat in (0, 1):
        t = build([r for r in rows if r["seat"] == seat], names).table
        t = t.replace_schema_metadata({**{k.decode(): v.decode() for k, v in t.schema.metadata.items()},
                                       "agent_seat": str(seat), "game_number": "1"})
        p = tmp_path / ("A" if seat == 0 else "B") / "t-0-g1.arrow"
        p.parent.mkdir()
        with ipc.new_file(p, t.schema) as w:
            w.write_table(t)
        paths.append(p)
    tables = [(ipc.open_file(p).read_all(), p) for p in paths]
    joined = pa_.pair_seats(tables)
    assert len(joined) == 1 and joined[0][0].column("decision_id").to_pylist() == [1, 2, 3]
    a = pa_.Audit(names)
    a.add(pa_.Game(joined[0][0]))
    assert a.summary(min_offers=1)["self_kill"]["own_turn"] == 0   # the opponent acted after the cast


def test_shock_land_at_two_life_is_not_a_missed_land_drop(names):
    vents = card(names, "Steam Vents")
    cands = [PASS, dict(kind=pa_.K_PLAY_LAND, card=vents)]
    rows = [row(0, 1, 1, 1, True, 12, players(2, 10), cands, 0),
            row(1, 2, 1, 2, True, 5, players(10, 2), [PASS], 0)]
    m = audit(build(rows, names), names)["mana"]
    assert m["land_not_played"] == 0 and m["land_withheld_shock_lethal"] == 1


def test_audit_seats_limits_the_audit_to_one_side(names):
    vents = card(names, "Steam Vents")
    rows = [row(1, 1, 1, 1, True, 5, players(), [PASS], 0, winner=1),
            row(0, 2, 1, 2, True, 5, players(2, 5), [PASS, dict(kind=pa_.K_PLAY_LAND, card=vents)], 1, winner=1)]
    for seats, kills in (({0}, 1), ({1}, 0)):
        game = build(rows, names)
        game.audit_seats = seats
        a = pa_.Audit(names)
        a.add(game)
        s = a.summary(min_offers=1)
        assert s["totals"]["seat_games"] == 1 and s["self_kill"]["own_turn"] == kills


def test_self_kill_needs_a_life_cost_of_at_least_the_life(names):
    """A plain action that is the loser's last decision is not a self-kill (R18); Mutagenic Growth at 2 life is."""
    urge = dict(kind=pa_.K_CAST, card=card(names, "Violent Urge"))
    growth = dict(kind=pa_.K_CAST, card=card(names, "Mutagenic Growth"))
    for cand, kills in ((urge, 0), (growth, 1)):
        rows = [row(1, 1, 1, 1, True, 5, players(), [PASS], 0, winner=1),
                row(0, 2, 1, 2, True, 5, players(2, 5), [PASS, cand], 1, winner=1)]
        s = audit(build(rows, names), names)["self_kill"]
        assert s["own_turn"] == kills


def test_self_burn_to_zero_is_a_self_kill(names):
    me = dict(kind=pa_.K_TARGET, ref0=0, f=dict(e10_tgt_known=1, e10_tgt_life=-0.3))
    opp = dict(kind=pa_.K_TARGET, ref0=1, f=dict(e10_tgt_known=1, e10_tgt_life=-0.3))
    rows = [row(1, 1, 1, 1, True, 5, players(), [PASS], 0, winner=1),
            row(0, 2, pa_.D_TARGET, 2, True, 5, players(3, 10), [opp, me], 1, winner=1)]
    s = audit(build(rows, names), names)["self_kill"]
    assert s["own_turn"] == 1 and s["actions"] == {"target self": 1}
