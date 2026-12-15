"""Recalculate only the authorized synthetic 30/99 review fixture. No plant defaults."""

import argparse
import json
from pathlib import Path

PATH = Path(__file__).resolve().parents[1] / "fixtures/synthetic/methanol-water-30-99-simulation.json"
METHANOL, WATER = 32.0419, 18.0153
METHOD = "理想溶液拉乌尔定律；NIST Antoine 饱和蒸气压（甲醇 CAS 67-56-1、水 CAS 7732-18-5）"
SOURCE = "scripts/calculate-methanol-benchmark.py"


# NIST Chemistry WebBook SRD 69, Antoine parameters. Temperature in K, saturation pressure in bar.
# https://webbook.nist.gov/cgi/cbook.cgi?ID=C67561&Mask=4#Thermo-Phase
# https://webbook.nist.gov/cgi/cbook.cgi?ID=C7732185&Mask=4#Thermo-Phase
def vapor_pressures(t):
    if 334 <= t <= 353.5:
        methanol = (5.20409, 1581.341, -33.50)
    elif 353.5 < t <= 373:
        methanol = (5.15853, 1569.613, -34.846)
    else:
        raise ValueError("温度超出本案例采用的关联式区间")
    water = (5.0768, 1659.793, -45.854) if t <= 353.5 else (5.08354, 1663.125, -45.622)
    return tuple(100000 * 10 ** (a - b / (t + c)) for a, b, c in (methanol, water))


def mole_fraction(wt):
    return (wt / METHANOL) / (wt / METHANOL + (1 - wt) / WATER)


def temperature(wt, pressure, dew=False):
    x = mole_fraction(wt)

    def pressure_at(t):
        m, w = vapor_pressures(t)
        return 1 / (x / m + (1 - x) / w) if dew else x * m + (1 - x) * w

    low, high = 334.0, 373.0
    if not pressure_at(low) <= pressure <= pressure_at(high):
        raise ValueError("给定工况没有被验证区间内的解")
    for _ in range(50):
        mid = (low + high) / 2
        if pressure_at(mid) < pressure:
            low = mid
        else:
            high = mid
    return (low + high) / 2


def calculate(case):
    if case["case_id"] != "methanol-water-30-99-simulation" or case["provenance"]["origin"] != "synthetic":
        raise ValueError("仅适用于甲醇水 30/99 合成验收案例")
    streams = {s["id"]: s for s in case["streams"]}
    wt = [streams[key]["mass_fractions"]["methanol"] for key in ("feed", "distillate", "bottoms")]
    xf, xd, xb = wt
    feed = streams["feed"]["mass_flow_kg_h"]
    distillate = feed * (xf - xb) / (xd - xb)
    bottoms = feed - distillate
    circulation = 1000.0
    reflux = 2 * distillate
    top_p, drum_p, kettle_p = 99000, 98500, 100500
    dew_t, liquid_t, bottom_t = temperature(xd, top_p, True), temperature(xd, drum_p), temperature(xb, kettle_p)
    x = mole_fraction(xb)
    m, w = vapor_pressures(bottom_t)
    vapor_mass = x * m * METHANOL / (x * m * METHANOL + (1 - x) * w * WATER)
    draw = (circulation * vapor_mass + bottoms * xb) / (circulation + bottoms)
    data = {
        "feed": (feed, xf, 298.15, 101325),
        "feed-pumped": (feed, xf, 298.15, 180000),
        "feed-heated": (feed, xf, 333.15, 170000),
        "overhead": (distillate + reflux, xd, dew_t, top_p),
        "condensate": (distillate + reflux, xd, liquid_t, drum_p),
        "distillate": (distillate, xd, liquid_t, drum_p),
        "reflux-in": (reflux, xd, liquid_t, drum_p),
        "reflux": (reflux, xd, liquid_t, 140000),
        "bottom-draw": (circulation + bottoms, draw, None, kettle_p),
        "boilup": (circulation, vapor_mass, bottom_t, kettle_p),
        "bottoms": (bottoms, xb, bottom_t, kettle_p),
        "distillate-cooled": (distillate, xd, 308.15, 97500),
        "bottoms-cooled": (bottoms, xb, 308.15, 99500),
        "bottoms-export": (bottoms, xb, 308.15, 165000),
    }
    # The downward liquid entering a partial reboiler has its own bubble point.
    data["bottom-draw"] = (circulation + bottoms, draw, temperature(draw, kettle_p), kettle_p)
    if set(data) != set(streams):
        raise ValueError("工艺拓扑已更改，不能套用该演算")
    units = {unit["id"]: unit for unit in case["units"]}
    for key, (flow, frac, t, p) in data.items():
        stream = streams[key]
        for endpoint in filter(None, (stream.get("from"), stream.get("to"))):
            port = next(port for port in units[endpoint["unit_id"]]["ports"] if port["id"] == endpoint["port_id"])
            port["phase"] = "vapor" if key in ("overhead", "boilup") else "liquid"
            port.setdefault("field_provenance", {})["phase"] = {"origin":"assumption",
                "source_reference":SOURCE+" / 全凝、部分再沸的单相支路假设，法兰处实际相态待核。"}
        stream.update(
            mass_flow_kg_h=flow,
            mass_fractions={"methanol": frac, "water": 1 - frac},
            temperature_k=round(t, 2),
            pressure_pa_abs=p,
        )
        fixed = key in ("feed", "feed-pumped", "feed-heated", "distillate-cooled", "bottoms-cooled", "bottoms-export")
        provenance = stream.setdefault("field_provenance", {})
        for field, origin, basis in [
            (
                "temperature_k",
                "assumption" if fixed else "calculation",
                "给定进料、预热或冷却出口温度" if fixed else "等压露点/泡点；回流泵按等温近似",
            ),
            ("pressure_pa_abs", "assumption", "案例给定的绝对压力及管路压降"),
            (
                "mass_fractions",
                "calculation" if key in ("boilup", "bottom-draw") else "assumption",
                "再沸器汽液平衡与组分守恒"
                if key in ("boilup", "bottom-draw")
                else "进料或产品质量分数；全凝器与分流保持组成",
            ),
            (
                "mass_flow_kg_h",
                "assumption" if key in ("feed", "boilup") else "calculation",
                "进料、再沸循环或回流比与稳态物料衡算",
            ),
        ]:
            provenance[field] = {"origin": origin, "source_reference": SOURCE + " / " + basis}
    case["simulation"]["property_method"] = METHOD
    case["provenance"].update(
        source_reference=SOURCE,
        notes="合成审图案例。进料1000 kg/h、甲醇30 wt%，塔顶99 wt%，塔底0.5 wt%，质量回流比2，再沸蒸汽返回1000 kg/h。常压附近的绝对压力、末端温度及压降为模拟假设。冷却后的塔底水以 165 kPa(a) 送出界区，外送泵按等温近似；表内为主流程净流量。全凝器及部分再沸器按理想气液平衡估算，未进行逐级塔计算。",
    )
    return case


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--write", action="store_true", help="更新合成验收案例")
    args = parser.parse_args()
    previous = json.loads(PATH.read_text())
    result = calculate(json.loads(PATH.read_text()))
    if args.write:
        PATH.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
    elif previous != result:
        raise SystemExit("合成案例与计算结果不同")
