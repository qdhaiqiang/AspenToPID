"""Plot the editable model through bounded A1 viewports with paired match lines."""

from math import ceil

from ezdxf import bbox
from ezdxf.enums import TextEntityAlignment

PAPER = (841, 594)
VIEW_WIDTH, VIEW_HEIGHT = 752, 465
VIEW_X, VIEW_Y = PAPER[0] / 2, 314
LAYER = "ASPEN-PAPER"
PREFIX = "PLOT-"
MIN_SCALE = 0.43


def plot_signature(doc, tag_text=None):
    """Compare paper ink and the actual model views. Viewport IDs can be renumbered."""
    from dwg_verify import entity_signature

    result = []
    for sheet in sorted((s for s in doc.layouts if s.name.startswith(PREFIX)), key=lambda s: s.dxf.taborder):
        entities = []
        for e in sheet:
            if e.dxftype() == "VIEWPORT":
                if e.dxf.id == 1:  # special viewport displaying the sheet in the CAD editor
                    continue
                attrs = (
                    tuple(e.dxf.center),
                    e.dxf.width,
                    e.dxf.height,
                    tuple(e.dxf.view_center_point),
                    tuple(e.dxf.view_direction_vector),
                    e.dxf.view_height,
                    e.dxf.get("view_twist_angle", 0),
                    e.dxf.flags,
                    sorted(e.frozen_layers),
                )
                entities.append(("viewport", e.dxf.layer, attrs))
            else:
                ink=e
                if tag_text and (sheet.name,e.dxf.handle) in tag_text:
                    ink=e.copy()
                    ink.dxf.text=tag_text[(sheet.name,e.dxf.handle)]
                entities.append((e.dxftype(), entity_signature(ink, doc.dxfversion)))
        result.append(
            (
                sheet.name,
                sheet.dxf.paper_width,
                sheet.dxf.paper_height,
                sheet.dxf.plot_rotation,
                sheet.dxf.plot_paper_units,
                entities,
            )
        )
    for block in sorted((b for b in doc.blocks if b.name.startswith("ASPEN-STATION-")),key=lambda b:b.name):
        result.append(("station-symbol",block.name,[entity_signature(e,doc.dxfversion) for e in block]))
    return result


def bounds(entity):
    box = bbox.extents([entity], fast=True)
    if box.has_data:
        return [box.extmin.x, box.extmin.y, box.extmax.x, box.extmax.y]


def printable_entities(doc):
    for e in doc.modelspace():
        if e.dxf.layer in ("PID-SHEET", "PFD-META") or e.dxf.get("invisible", 0):
            continue
        yield e


def model_geometry(doc, read_identity):
    boxes, segments = [], []
    for e in printable_entities(doc):
        identity = read_identity(e)
        if identity and identity[0] in ("PID_PATH", "STREAM_PART", "STREAM", "SIGNAL", "LEADER"):
            key = identity[1]
            if identity[0] in ("STREAM", "STREAM_PART"):
                key = "stream:" + key
            elif identity[0] in ("SIGNAL", "LEADER"):
                key = ("signal:" if identity[0] == "SIGNAL" else "pid-lead:") + key
            if e.dxftype() == "SPLINE":
                # A match line must never cut a bridge or another curve.
                box = bounds(e)
                if box:
                    boxes.append(box)
                continue
            points = list(e.vertices_in_wcs()) if e.dxftype() == "LWPOLYLINE" else list(e.points())
            segments.extend((key, a.x, a.y, b.x, b.y) for a, b in zip(points, points[1:]))
        else:
            box = bounds(e)
            if box:
                boxes.append(box)
    return boxes, segments


def match_at(x, boxes, segments, ink_margin=12, allow_diagonal_leads=False):
    if any(left - ink_margin < x < right + ink_margin for left, _, right, _ in boxes):
        return None
    matches = []
    for key, ax, ay, bx, by in segments:
        if min(ax, bx) - 9 <= x <= max(ax, bx) + 9:
            if min(abs(ax - x), abs(bx - x)) < 9 or bx == ax:
                return None
            if abs(by - ay) > 0.06:
                if not (allow_diagonal_leads and key.startswith("pid-lead:")):
                    return None
                y = ay + (x - ax) * (by - ay) / (bx - ax)
            else:
                y = (ay + by) / 2
            matches.append((key, y, 1 if bx > ax else -1))
    matches.sort(key=lambda m: -m[1])
    if any(abs(a[1] - b[1]) < 5 for a, b in zip(matches, matches[1:])):
        return None
    return matches


def partition(boxes, segments, allow_diagonal_leads=False):
    all_x = [x for l, _, r, _ in boxes for x in (l, r)]
    all_x.extend(x for _, ax, _, bx, _ in segments for x in (ax, bx))
    if not all_x:
        return []
    left, right = min(all_x) - 16, max(all_x) + 16
    # Test a point in every free interval. Including object edges handles narrow
    # corridors that a fixed sampling grid would skip. Keep bends off the seam.
    events = {left, right}
    for l, _, r, _ in boxes:
        for margin in (4, 12):
            events.update((l - margin, r + margin))
    for _, ax, _, bx, _ in segments:
        for x in (ax, bx):
            events.update((x - 9, x + 9))
    ordered = sorted(x for x in events if left <= x <= right)
    candidates = {left: [], right: []}
    for a, b in zip(ordered, ordered[1:]):
        if b - a < 1:
            continue
        for i in range(ceil((b - a) / 180)):
            x = a + (i + 0.5) * (b - a) / ceil((b - a) / 180)
            # Narrow corridors can still split two groups of equipment without
            # clipping any text or symbol. Prefer a wider gutter at equal scale.
            matches = match_at(x, boxes, segments, ink_margin=4, allow_diagonal_leads=allow_diagonal_leads)
            if matches is not None and len(matches) <= 22:
                candidates[x] = matches
    xs = sorted(candidates)
    tight = {x for x in xs[1:-1] if any(l-12 < x < r+12 for l, _, r, _ in boxes)}
    ys = {}

    def area(a, b):
        values = [y for l, bot, r, top in boxes if l < b and r > a for y in (bot, top)]
        values.extend(
            y for _, ax, ay, bx, by in segments if min(ax, bx) < b and max(ax, bx) > a for y in (ay, by)
        )
        return (min(values) - 16, max(values) + 16) if values else None

    # Lexicographic cost keeps type legible before reducing sheet or seam count.
    best = {0: ((0.0, 0.0, 0.0), None)}
    for j, b in enumerate(xs[1:], 1):
        for i in range(j - 1, -1, -1):
            if i not in best:
                continue
            a = xs[i]
            if j in best and b - a > VIEW_WIDTH / MIN_SCALE * 1.8:
                break
            yr = area(a, b)
            if not yr:
                continue
            scale = min(VIEW_WIDTH / (b - a), VIEW_HEIGHT / (yr[1] - yr[0]), 0.55)
            deficit = round(max(0, MIN_SCALE - scale), 3)
            prev = best[i][0]
            cost = (
                max(prev[0], deficit),
                prev[1] + 1 + len(candidates[b]) * 0.09 + (0.15 if b in tight else 0),
                prev[2] + ((b - a) * scale / VIEW_WIDTH - 0.90) ** 2,
            )
            if j not in best or cost < best[j][0]:
                best[j] = (cost, i)
                ys[j] = (yr, scale)
    pages = []
    j = len(xs) - 1
    while j:
        if j not in best:
            raise ValueError("图面范围无法分幅")
        i = best[j][1]
        (bot, top), scale = ys[j]
        pages.append(
            dict(
                left=xs[i],
                right=xs[j],
                bottom=bot,
                top=top,
                scale=scale,
                left_matches=candidates[xs[i]],
                right_matches=candidates[xs[j]],
            )
        )
        j = i
    return list(reversed(pages))


def drawing_layout(doc, name):
    layout = doc.layouts.new(name)
    layout.page_setup(size=PAPER, margins=(0, 0, 0, 0), units="mm", scale=(1, 1))
    layout.dxf.plot_layout_flags |= 16  # plot with plot styles
    return layout


def line(layout, points):
    return layout.add_lwpolyline(points, dxfattribs={"layer": LAYER})


def label(layout, x, y, value, height=3.1, align=TextEntityAlignment.MIDDLE_LEFT):
    return layout.add_text(str(value), dxfattribs={"layer": LAYER, "height": height}).set_placement(
        (x, y), align=align
    )


def wrap(value, width, height):
    out, current, used = [], "", 0.0
    for ch in str(value):
        w = height * (1.35 if ord(ch) > 255 else 0.89)
        if current and (ch == "\n" or used + w > width):
            out.append(current)
            current, used = "", 0.0
        if ch != "\n":
            current += ch
            used += w
    if current:
        out.append(current)
    return out


def frame(layout, title, subtitle, sheet_no, total, case, version, kind):
    line(layout, [(10, 10), (831, 10), (831, 584), (10, 584), (10, 10)])
    line(layout, [(10, 550), (831, 550)])
    line(layout, [(10, 49), (831, 49)])
    for i, text in enumerate(wrap(title, 700, 5.2)):
        label(layout, 19, 574 - i * 8, text, 5.2)
    label(layout, 823, 569, f"{kind}-{sheet_no:03d}", 5.2, TextEntityAlignment.MIDDLE_RIGHT)
    label(layout, 19, 39, subtitle, 3.3)
    project = case["project"]
    sheet = case["sheet"]
    identity = "  ·  ".join(
        filter(
            None,
            [
                project.get("project_name"),
                project.get("project_number"),
                sheet.get("drawing_number"),
                sheet.get("revision"),
                case["title"],
            ],
        )
    )
    for n, text in enumerate(wrap(identity, 565, 3.0)):
        label(layout, 19, 24 - 5 * n, text, 3.0)
    audit = "  ".join(
        k + v
        for k, v in [
            ("绘制 ", sheet.get("drawn_by")),
            ("校核 ", sheet.get("checked_by")),
            ("审核 ", sheet.get("approved_by")),
        ]
        if v
    )
    if audit:
        label(layout, 822, 31, audit, 2.7, TextEntityAlignment.MIDDLE_RIGHT)
    source = "来源版本 V" + str(version) if version else "当前草稿"
    label(layout, 822, 39, "工程审核用   |   " + source, 3.4, TextEntityAlignment.MIDDLE_RIGHT)
    label(layout, 822, 22, f"A1   841 × 594 mm     {sheet_no} / {total}", 3.2, TextEntityAlignment.MIDDLE_RIGHT)


def add_markers(layout, page, index, key_text):
    x0 = (page["left"] + page["right"]) / 2
    y0 = (page["bottom"] + page["top"]) / 2
    scale = page["scale"]
    for side in ("left", "right"):
        right = side == "right"
        x = VIEW_X + (page[side] - x0) * scale
        boundary = index + 1 if right else index
        neighbor = index + (2 if right else 0)
        end = 824 if right else 17
        pin = x + (3 if right else -3)
        prev_y = 530
        for n, (key, source_y, flow) in enumerate(page[side + "_matches"], 1):
            y = VIEW_Y + (source_y - y0) * scale
            row_y = min(prev_y, y)
            prev_y = row_y - 9
            marker = f"{boundary}.{n}"
            tip = "至" if ((flow > 0) == right) else "自"
            # Matching identifiers and flow direction on both sides of every cut.
            line(layout, [(x, y), (pin, y), (pin + (5 if right else -5), row_y), (end, row_y)])
            align = TextEntityAlignment.MIDDLE_RIGHT if right else TextEntityAlignment.MIDDLE_LEFT
            label(layout, end, row_y + 2.7, f"{marker} {tip}{neighbor:02d}", 2.7, align)
            key_text.append((marker, key, neighbor, tip))


def register_rows(snapshot):
    case, pid = snapshot["case"], snapshot.get("pid") or {}
    units = {u["id"]: u for u in case["units"]}
    items = {i["id"]: i for i in pid.get("items", []) if i.get("status") != "rejected"}
    utilities = {u["id"]: u for u in pid.get("utilities", [])}
    streams = {s["id"]: s for s in case["streams"]}

    def equip(uid):
        return units.get(uid, {}).get("tag") or uid

    def stream(sid):
        if sid.startswith("utility:"):
            u = utilities.get(sid[8:], {})
            return (u.get("fluid_code", "") + " / " + equip(u.get("unit_id", ""))).strip(" /")
        return streams.get(sid, {}).get("tag") or sid

    def end(point):
        return equip(point["unit_id"]) + "/" + point["port_id"] if point else "界外"

    def fmt(v):
        return "待核" if v is None else f"{v:.5g}"

    rows = []
    for s in streams.values():
        parts = s.get("mass_fractions") or {}
        composition = "、".join(
            f"{next((c.get('name') for c in case['components'] if c['id'] == k), k)} {v * 100:.5g}%"
            for k, v in parts.items()
            if isinstance(v, (float, int))
        )
        rows.append(
            (
                "物流",
                s.get("tag") or s["id"],
                s["name"],
                end(s.get("from")) + " → " + end(s.get("to")),
                "  ".join(
                    filter(
                        None,
                        [
                            f"{fmt(s['mass_flow_kg_h'])} kg/h"
                            if s.get("mass_flow_kg_h") is not None
                            else "流量待核",
                            f"{fmt(s['temperature_k'])} K" if s.get("temperature_k") is not None else "",
                            f"{fmt(s['pressure_pa_abs'] / 1000)} kPa(a)"
                            if s.get("pressure_pa_abs") is not None
                            else "",
                            composition,
                        ],
                    )
                ),
            )
        )
    for spec in pid.get("lines", []):
        s=streams[spec["stream_id"]]
        rows.append(("管道",stream(s["id"]),spec.get("fluid_code") or s["name"],
                     end(s.get("from"))+" → "+end(s.get("to")),
                     " · ".join(x for x in [("DN"+str(spec["dn"])) if spec.get("dn") else "",
                                            spec.get("pipe_class"),spec.get("insulation"),spec["basis"]] if x)))
    for sig in pid.get("signals", []):
        if sig.get("state") != "draft":
            continue
        a, b = items[sig["source_id"]], items[sig["target_id"]]
        tap = a.get("equipment_anchor")
        measured = equip(tap["unit_id"]) if tap else stream(a["stream_id"])
        rows.append(
            (
                "控制",
                a.get("tag") or a["id"],
                a["function"],
                measured + " → " + (b.get("tag") or b["id"]) + " / " + stream(b["stream_id"]),
                b["function"] + "；" + (sig.get("details", {}).get("signal_type") or "信号类型待核"),
            )
        )
    for u in utilities.values():
        if u.get("kind") == "relief":
            rows.append(
                (
                    "泄放",
                    u.get("tag") or u["id"],
                    equip(u["unit_id"]),
                    "保护对象 → 安全阀 → "+(u.get("destination") or "去向待核"),
                    u["basis"],
                )
            )
        else:
            rows.append(
                (
                    "公用工程",
                    u["fluid_code"],
                    equip(u["unit_id"]),
                    {"supply": "供给", "return": "返回"}.get(u.get("direction"), "接管待核"),
                    "、".join(
                        i.get("tag") or i["function"]
                        for i in items.values()
                        if i["stream_id"] == "utility:" + u["id"]
                    )
                    or "附件未登记",
                )
            )
    return rows


def legend_entries(doc, snapshot):
    case = snapshot["case"]
    units = {u["id"]: u for u in case["units"]}
    symbols = {s["id"]: s for s in snapshot.get("symbols", [])}
    bindings = (case.get("drawing_rules") or {}).get("unit_symbols", {})
    pid = snapshot.get("pid") or {}
    items = {item["id"]: item for item in pid.get("items", [])}
    controlled = {sig["target_id"] for sig in pid.get("signals", []) if sig.get("state") == "draft"}
    seen, entries = set(), []
    for ins in doc.modelspace().query("INSERT"):
        oid = ins.get_attrib_text("OID", "")
        prefix, _, uid = oid.partition(":")
        if prefix == "unit" and uid in units:
            u = units[uid]
            sid = (bindings.get(uid) or {}).get("symbol_id") or snapshot.get("mapping", {}).get(u["type"])
            symbol = symbols.get(sid, {})
            key = ("unit", sid or u["type"])
            name, ref = symbol.get("name") or u["type"], symbol.get("source") or "本图设备符号"
            example = u.get("tag") or u["name"]
        elif prefix in ("pid", "pfd-control") and uid in items:
            item = items[uid]
            key = (
                item["kind"],
                item.get("symbol_code"),
                (item.get("symbol") or {}).get("name"),
                uid in controlled,
            )
            name = (
                ((item.get("symbol") or {}).get("name") or ("控制阀" if uid in controlled else "截止阀"))
                if item["kind"] == "valve"
                else item["function"]
            )
            ref = "本图阀体与执行机构示例" if uid in controlled else "本图已选符号"
            example = item.get("tag") or item["function"]
        elif prefix == "pid-relief":
            key, name, ref = ("relief",), "安全阀", "客户图例（一）"
            example = next(
                (u.get("tag") or "位号待核" for u in pid.get("utilities", []) if u["id"] == uid), "位号待核"
            )
        else:
            continue
        if key in seen:
            continue
        entities = [
            e
            for e in doc.blocks[ins.dxf.name]
            if e.dxftype() not in ("ATTDEF", "ATTRIB", "POINT") and not e.dxf.get("invisible", 0)
        ]
        box = bbox.extents(entities, fast=True)
        if not box.has_data:
            continue
        seen.add(key)
        entries.append((ins.dxf.name, box, name, example, ref))
    return entries


def draw_legend(layout, entries):
    for i, (block, box, name, example, ref) in enumerate(entries):
        x, y = 19 + (i % 4) * 201, 530 - (i // 4) * 97
        scale = min(1.0, 159 / max(box.size.x, 1), 44 / max(box.size.y, 1))
        center = box.center
        layout.add_blockref(
            block,
            (x + 96 - center.x * scale, y - 25 - center.y * scale),
            dxfattribs={"layer": LAYER, "xscale": scale, "yscale": scale, "zscale": scale},
        )
        label(layout, x + 96, y - 56, name, 3.6, TextEntityAlignment.MIDDLE_CENTER)
        label(layout, x + 96, y - 65, "图中示例  " + example, 3.0, TextEntityAlignment.MIDDLE_CENTER)
        for n, text in enumerate(wrap(ref, 188, 2.7)):
            label(layout, x + 96, y - 75 - 4 * n, text, 2.7, TextEntityAlignment.MIDDLE_CENTER)
        line(layout, [(x, y - 88), (x + 193, y - 88)])


def visible_text(doc):
    for entity in printable_entities(doc):
        labels = [entity]
        if entity.dxftype() == "INSERT":
            labels = list(entity.virtual_entities()) + list(entity.attribs)
        for e in labels:
            if (
                e.dxftype() not in ("TEXT", "ATTRIB")
                or not e.dxf.text.strip()
                or e.dxf.get("invisible", 0)
                or getattr(e, "is_invisible", False)
            ):
                continue
            yield e.dxf.insert.x, float(e.dxf.height)


def cause_pages(pid):
    rows = pid.get("interlocks") or []
    if not rows:
        return []
    columns = list(dict.fromkeys((e["kind"], e["id"], e["action"]) for row in rows for e in row["effects"]))
    bands = [columns[i : i + 6] for i in range(0, len(columns), 6)] or [[]]
    return [(rows[i : i + 10], cols) for i in range(0, len(rows), 10) for cols in bands]


def draw_matrix(layout, rows, columns, snapshot):
    from dxf_exchange import APP

    pid = snapshot["pid"]
    items = {i["id"]: i for i in pid["items"]}
    units = {u["id"]: u for u in snapshot["case"]["units"]}
    utilities = {u["id"]: u for u in pid["utilities"]}

    def equip(uid):
        u = units[uid]
        return u.get("tag") or u["name"]

    def source(row):
        if row["source_kind"] == "manual":
            return "现场操作站（候选）"
        sensor = items.get(row.get("sensor_id"), {})
        sensor_tag = (sensor.get("tag") or "") + " / " if sensor else ""
        if row["source_kind"] == "unit":
            return sensor_tag + equip(row["source_id"])
        u = utilities[row["source_id"]]
        return sensor_tag + u["fluid_code"] + " / " + equip(u["unit_id"])

    count = max(1, len(columns))
    width = 455 / count
    label(layout, 24, 522, "起因与最终动作", 5)
    label(layout, 25, 491, "起因位号", 3.8)
    label(layout, 109, 491, "触发条件", 3.8)
    label(layout, 246, 491, "关联对象", 3.8)
    for j, (kind, uid, action) in enumerate(columns):
        if kind == "pump":
            name = "停 " + equip(uid)
        else:
            valve = items[uid]
            name = (
                "关 "
                + (valve.get("tag") or valve["function"])
                + ("（阀门已否决）" if valve["status"] == "rejected" else "")
            )
        for k, s in enumerate(wrap(name, width - 4, 3.6)):
            label(layout, 368 + (j + 0.5) * width, 493 - k * 5, s, 3.6, TextEntityAlignment.MIDDLE_CENTER)
    bottom = 480 - 28 * len(rows)
    for x in [17, 100, 237, 368] + [368 + (i + 1) * width for i in range(count)]:
        line(layout, [(x, 507), (x, bottom)])
    for y in [507, 480] + [480 - (i + 1) * 28 for i in range(len(rows))]:
        line(layout, [(17, y), (823, y)])
    for n, row in enumerate(rows):
        y = 467 - n * 28
        for x, s in [(25, row["tag"]), (109, row["cause"]), (246, source(row))]:
            label(layout, x, y, s, 3.6)
        effects = {(e["kind"], e["id"], e["action"]) for e in row["effects"]}
        for j, key in enumerate(columns):
            cell = label(
                layout,
                368 + (j + 0.5) * width,
                y,
                "X" if key in effects else "—",
                4,
                TextEntityAlignment.MIDDLE_CENTER,
            )
            cell.set_xdata(APP, [(1000, v) for v in ("INTERLOCK_CELL", row["id"], *key)])
    notes = [
        "X 表示本案例提出的动作。空动作需在审核时核对。",
        "审核设定值、延时、复位、执行机构失效位置、测量独立性和安全排放去向。",
    ]
    if snapshot["case"].get("candidate_scheme"):
        tags = [row["tag"] for row in rows if row["source_kind"] != "manual"]
        if tags:
            notes.append("待核定设定值与单位　" + "、".join(tags))
    notes += list(dict.fromkeys(row["basis"] for row in rows))
    y = bottom - 17
    for note in notes:
        for s in wrap(note, 792, 3.4):
            label(layout, 24, y, s, 3.4)
            y -= 7


def draw_pump_station(layout, scene):
    from dxf_exchange import APP, customer_paths
    from ezdxf.path import render_hatches, render_splines_and_polylines
    from math import cos, sin, tau
    import copy

    def xy(x, y):
        return x + 20, 510 - y

    for path in scene["paths"]:
        if "bulges" in path:
            vertices = [(*xy(x, y), bulge) for (x, y), bulge in zip(path["points"], path["bulges"], strict=True)]
            entity = layout.add_lwpolyline(vertices, format="xyb", dxfattribs={"layer": LAYER})
        else:
            entity = line(layout, [xy(x, y) for x, y in path["points"]])
        entity.set_xdata(APP, [(1000, "STATION_PIPE"), (1000, scene["id"]), (1000, path["id"])])
    for x, y in scene["dots"]:
        # A solid dot denotes an actual tee. Independent lines have no common node.
        cx, cy = xy(x, y)
        hatch = layout.add_hatch(dxfattribs={"layer": LAYER})
        hatch.paths.add_polyline_path([(cx+1.3*cos(k*tau/16), cy+1.3*sin(k*tau/16)) for k in range(16)], is_closed=True)
    for device in scene["devices"]:
        glyph = scene["glyphs"][device["kind"]]
        name = "ASPEN-STATION-" + device["kind"]
        if name not in layout.doc.blocks:
            block = layout.doc.blocks.new(name)
            for ink in glyph["paths"]:
                paths = customer_paths(ink["d"])
                if ink["fill"] != "none":
                    filled = copy.deepcopy(paths)
                    for part in filled:
                        part.close()
                    render_hatches(block, filled, dxfattribs={"color": 7 if ink["fill"] == "ink" else 255})
                if ink["stroke"] == "ink":
                    render_splines_and_polylines(block, paths)
            for term in glyph["texts"]:
                block.add_text(term["text"], dxfattribs={"height":term["height"], "insert":(term["x"],-term["y"])})
        ref = layout.add_blockref(name, xy(device["x"],device["y"]), dxfattribs={"layer":LAYER, "rotation":-device["angle"]})
        ref.set_xdata(APP, [(1000,"STATION_DEVICE"),(1000,scene["id"]),(1000,device["id"]),(1000,device["pipe"])])
        x, y = xy(device["labelX"],device["labelY"])
        tag = label(layout,x,y,device["tag"],4.0,TextEntityAlignment.CENTER)
        tag.set_xdata(APP,[(1000,"STATION_TAG"),(1000,scene["id"]),(1000,device["id"])])
    for term in scene["labels"]:
        align={"start":TextEntityAlignment.LEFT,"middle":TextEntityAlignment.CENTER,"end":TextEntityAlignment.RIGHT}[term["align"]]
        label(layout,*xy(term["x"],term["y"]),term["text"],term["height"],align)
    y = 92
    for note in scene["notes"]:
        for text in wrap(note, 792, 3.6):
            label(layout, 25, y, text, 3.6)
            y -= 13


def add_plot_layouts(doc, snapshot, version, read_identity, kind, pump_stations=(), plot_format=1):
    boxes, segments = model_geometry(doc, read_identity)
    pages = partition(boxes, segments)
    if not pages:
        return []
    text_sizes = list(visible_text(doc))
    # Retain ordinary match lines where the small type is legible. On crowded
    # sheets a straight instrument lead may continue at a paired intersection.
    if plot_format >= 2 and any(p["scale"] * height < 2.3 for p in pages
                                for x, height in text_sizes if p["left"] <= x <= p["right"]):
        pages = partition(boxes, segments, allow_diagonal_leads=True)
    if LAYER not in doc.layers:
        doc.layers.new(LAYER, dxfattribs={"color": 7})
    vp_layer = "ASPEN-VIEWPORT"
    if vp_layer not in doc.layers:
        doc.layers.new(vp_layer, dxfattribs={"plot": 0})
    book = snapshot.get("drawing_book") or {}
    active = next((s for s in book.get("sheets", []) if s["id"] == book.get("active_id")), {})
    case = {**snapshot["case"], "sheet": active, "project": book.get("project") or {}}
    units = {u["id"]: u for u in case["units"]}
    positions = {}
    for ins in doc.modelspace().query("INSERT"):
        oid = ins.get_attrib_text("OID", "")
        if oid.startswith("unit:"):
            b = bounds(ins)
            if b:
                positions[oid[5:]] = (b[0] + b[2]) / 2
    legends = legend_entries(doc, snapshot)
    legend_pages = [legends[i : i + 16] for i in range(0, len(legends), 16)]
    index = {"stream:" + s["id"]: s.get("tag") or s["id"] for s in case["streams"]}
    pid = snapshot.get("pid") or {}
    items = {i["id"]: i.get("tag") or i["function"] for i in pid.get("items", [])}
    for u in pid.get("utilities", []):
        tag = units.get(u["unit_id"], {}).get("tag") or u["unit_id"]
        index["pid-util-pipe:" + u["id"]] = u["fluid_code"] + " / " + tag
        for prefix in ("pid-relief-in:", "pid-relief-out:"):
            index[prefix + u["id"]] = (u.get("tag") or "安全阀") + " / " + tag
    for sig in pid.get("signals", []):
        index["signal:" + sig["id"]] = (
            items.get(sig["source_id"], sig["source_id"])
            + " → "
            + items.get(sig["target_id"], sig["target_id"])
        )
    for uid, tag in items.items():
        index["pid-lead:" + uid] = tag

    causes = cause_pages(pid) if kind == "PID" else []
    rows = register_rows(snapshot) if kind == "PID" else [r for r in register_rows(snapshot) if r[0] == "物流"]
    for i, scene in enumerate(pump_stations, len(legend_pages) + len(pages) + 1):
        for device in scene["devices"]:
            rows.append(("泵组",device["tag"], device["name"],scene["title"]+" / "+device["train"]+" 支路",
                         f"{kind}-{i:03d}　"+scene["glyphs"][device["kind"]]["source"]))
    for i, page in enumerate(pages, len(legend_pages) + 1):
        for n, (key, _, flow) in enumerate(page["right_matches"], 1):
            here, there = (i, i + 1) if flow > 0 else (i + 1, i)
            rows.append(
                (
                    "跨页",
                    f"{i}.{n}",
                    index.get(key, key),
                    f"{kind}-{here:03d} → {kind}-{there:03d}",
                    "两幅接线使用同一编号",
                )
            )
    entries = []
    col = [17, 54, 156, 310, 542, 824]
    for row in rows:
        fields = [wrap(v, col[i + 1] - col[i] - 6, 3.0) for i, v in enumerate(row)]
        entries.append((fields, max(13, max(len(f) for f in fields) * 5 + 5)))
    tables = [[]]
    used = 0
    for entry in entries:
        if used + entry[1] > 450 and tables[-1]:
            tables.append([])
            used = 0
        tables[-1].append(entry)
        used += entry[1]
    total = len(legend_pages) + len(pages) + len(causes) + len(pump_stations) + len(tables)
    summaries = []
    for n, group in enumerate(legend_pages, 1):
        layout = drawing_layout(doc, PREFIX + kind + f"-{n:03d}")
        frame(layout, "图例与符号", "以下符号取自本版本实际使用的 CAD 图块。", n, total, case, version, kind)
        draw_legend(layout, group)
        summaries.append({"sheet": layout.name, "title": "图例与符号", "symbols": len(group)})
    for i, page in enumerate(pages, len(legend_pages)):
        layout = drawing_layout(doc, PREFIX + kind + f"-{i + 1:03d}")
        here = [
            units[uid] for uid, x in positions.items() if uid in units and page["left"] <= x <= page["right"]
        ]
        name = "、".join(u["name"].split("（")[0] for u in here) or "界区连接及图例"
        title = ("管道及仪表流程图" if kind == "PID" else "工艺流程图") + "  /  " + name
        frame(
            layout,
            title,
            "本幅设备  " + ("、".join(u.get("tag") or u["id"] for u in here) or "见相邻分幅"),
            i + 1,
            total,
            case,
            version,
            kind,
        )
        w = (page["right"] - page["left"]) * page["scale"]
        h = (page["top"] - page["bottom"]) * page["scale"]
        vp = layout.add_viewport(
            center=(VIEW_X, VIEW_Y),
            size=(w, h),
            view_center_point=((page["left"] + page["right"]) / 2, (page["bottom"] + page["top"]) / 2),
            view_height=page["top"] - page["bottom"],
            dxfattribs={"layer": vp_layer, "flags": 16384},
        )
        if "PID-SHEET" in doc.layers:
            vp.freeze("PID-SHEET")
        refs_on_sheet = [f'{units[s["id"]].get("tag") or s["id"]} 泵组配管见 {kind}-{j:03d}'
                         for j,s in enumerate(pump_stations,len(legend_pages)+len(pages)+1)
                         if s["id"] in positions and page["left"]<=positions[s["id"]]<=page["right"]]
        if kind=="PID" and any(str(s.get("basis","")).startswith("水力初估。") for s in pid.get("lines",[])):
            label(layout,822,76,"* DN 为试算规格，工况、假设和计算内径见管道索引。",3.2,TextEntityAlignment.MIDDLE_RIGHT)
        if refs_on_sheet:
            label(layout, 19, 76, "　/　".join(refs_on_sheet), 3.4)
        key_text = []
        add_markers(layout, page, i, key_text)
        refs = [
            f"{code}  {index.get(key, key)}  {direction}{dest:02d}" for code, key, dest, direction in key_text
        ]
        # A crowded seam index continues onto the register; the same code appears at its line.
        ref_lines = wrap("    /    ".join(refs), 800, 2.8)
        if len(ref_lines) > 4:
            ref_lines = ref_lines[:3] + ["全部跨页编号、物流与去向见本册索引。"]
        for j, row in enumerate(ref_lines):
            label(layout, 19, 68 - j * 5.5, row, 2.8)
        summaries.append(
            {
                "sheet": layout.name,
                "title": name,
                "scale": page["scale"],
                "cross_references": refs,
                "min_model_text_mm": round(
                    min((height for x, height in text_sizes if page["left"] <= x <= page["right"]), default=0)
                    * page["scale"],
                    3,
                ),
                "window": [page["left"], page["bottom"], page["right"], page["top"]],
            }
        )
    for scene in pump_stations:
        n = len(summaries) + 1
        layout = drawing_layout(doc, PREFIX + kind + f"-{n:03d}")
        frame(layout, scene["title"] + "　泵组配管详图", "物料接口与主图按同一物流编号索引。", n, total, case, version, kind)
        draw_pump_station(layout, scene)
        summaries.append({"sheet":layout.name, "title":scene["title"]+" 泵组配管详图","devices":len(scene["devices"]),
                          "station":scene["id"], "unit_tag":units[scene["id"]].get("tag"),
                          "edit_target": {"kind": "pump", "unit_id": scene["id"]}})
    for n, (cause_rows, columns) in enumerate(causes, len(summaries) + 1):
        layout = drawing_layout(doc, PREFIX + kind + f"-{n:03d}")
        frame(
            layout, "保护联锁因果矩阵（拟设）", "动作关联本版设备和紧急切断阀。", n, total, case, version, kind
        )
        draw_matrix(layout, cause_rows, columns, snapshot)
        summaries.append(
            {
                "sheet": layout.name,
                "title": "拟设联锁因果矩阵",
                "causes": len(cause_rows),
                "effects": len(columns),
                "edit_target": {"kind": "interlocks", "row_ids": [row["id"] for row in cause_rows],
                                "columns": columns},
            }
        )
    for idx, entries in enumerate(tables):
        n = len(legend_pages) + len(pages) + len(pump_stations) + len(causes) + idx + 1
        layout = drawing_layout(doc, PREFIX + kind + f"-{n:03d}")
        frame(
            layout,
            "物流、控制与公用工程索引" if kind == "PID" else "物流与组成表",
            "数据取自本次导出的图纸版本；质量组成采用 wt%。",
            n,
            total,
            case,
            version,
            kind,
        )
        y = 521
        for i, v in enumerate(
            ("类别", "位号 / 编号", "功能 / 对象", "来源 → 去向 / 被控对象", "工况 / 最终元件 / 需审核事项")
        ):
            label(layout, col[i] + 2, y + 5, v, 3.4)
        line(layout, [(17, y), (824, y)])
        for fields, height in entries:
            for i, lines in enumerate(fields):
                for j, txt in enumerate(lines):
                    label(layout, col[i] + 2, y - 5 - j * 5, txt, 3.0)
            y -= height
            line(layout, [(17, y), (824, y)])
        for x in col:
            line(layout, [(x, 533), (x, y)])
        summaries.append({"sheet": layout.name, "title": "索引", "rows": len(entries)})
    if "Layout1" in doc.layouts and not list(doc.layouts.get("Layout1").query("* !VIEWPORT")):
        doc.layouts.delete("Layout1")
    return summaries


def plot_page_images(doc):
    """Yield isolated vector images of native A1 layouts in CAD tab order."""
    from base64 import b64encode
    from ezdxf.addons.drawing import Frontend, RenderContext, config, layout, svg
    from ezdxf.fonts import fonts
    from ezdxf.math import BoundingBox2d

    ctx = RenderContext(doc, export_mode=True)
    preferred = (
        "Arial Unicode.ttf",
        "NotoSansCJKsc-Regular.otf",
        "NotoSansCJK-Regular.ttc",
        "msyh.ttc",
        "simsun.ttc",
        "DroidSansFallbackFull.ttf",
        "SourceHanSansSC-Regular.otf",
    )
    face = next((fonts.find_font_face(f) for f in preferred if fonts.font_manager.has_font(f)), None)
    if not face:
        raise ValueError("打印图册需要本机中文字体，可安装 Noto Sans CJK SC 后重试。")
    for name in ctx.fonts:
        ctx.fonts[name] = face
    # The ACadSharp DXF projection may serialize zero 3-D thickness explicitly.
    # ezdxf cannot normalize that zero vector during INSERT expansion.
    for entity in doc.entitydb.values():
        if entity.is_alive and entity.dxf.hasattr("thickness") and entity.dxf.thickness == 0:
            entity.dxf.discard("thickness")

    def plot_ink(entity, props):
        if entity.dxf.get("true_color", None) is not None:
            return
        props.color = {"PID-UTILITY": "#0e795c", "PID-RELIEF": "#985a16", "PFD-CONTROL-SIGNAL": "#714c86"}.get(
            props.layer, "#172638"
        )

    settings = layout.Settings(fit_page=False, scale=1, output_coordinate_space=84100)
    cfg = config.Configuration(background_policy=config.BackgroundPolicy.WHITE)
    for sheet in sorted((s for s in doc.layouts if s.name.startswith(PREFIX)), key=lambda s: s.dxf.taborder):
        page = layout.Page.from_dxf_layout(sheet)
        backend = svg.SVGBackend()
        front = Frontend(ctx, backend, config=cfg)
        front.push_property_override_function(plot_ink)
        front.draw_layout(sheet)
        drawing = backend.get_string(
            page, settings=settings, render_box=BoundingBox2d([(0, 0), PAPER]), xml_declaration=False
        )
        # Each SVG starts its own class sequence at C1. An inline SVG style
        # sheet would otherwise recolor or fill unrelated pipework on other pages.
        yield sheet.name, b64encode(drawing.encode("utf-8")).decode("ascii")


def printable_book(doc, title):
    """Render the same native paper viewports as standalone, offline A1 pages."""
    from html import escape

    regions = [
        '<section><img alt="' + escape(name, quote=True) + '" src="data:image/svg+xml;base64,' + encoded + '"></section>'
        for name, encoded in plot_page_images(doc)
    ]
    if not regions:
        raise ValueError("请重新打开并保存图页，再生成 A1 打印图册。")
    return (
        '<!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">'
        "<title>" + escape(title) + "</title><style>@page{size:841mm 594mm;margin:0}*{box-sizing:border-box}"
        "body{margin:0;background:#e4e8ec}section{max-width:1500px;margin:12px auto;background:white}"
        "img{display:block;width:100%;height:auto}@media print{body{background:white}section{width:841mm;height:594mm;"
        "max-width:none;margin:0;break-after:page}section:last-child{break-after:auto}}</style>"
        + "".join(regions)
        + "</html>"
    )
