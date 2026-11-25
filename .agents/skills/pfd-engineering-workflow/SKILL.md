---
name: pfd-engineering-workflow
description: Prepare, modify, or review process-flow data and drawing bases for AspenToPID PFD work. Use for process topology, symbol bindings, provenance, and engineering review; not for generic flowcharts or independent mechanical design.
---

# PFD engineering workflow

Apply the repository `AGENTS.md` and use the project-local `pfd-generator` and `neqsim-pfd-layout-review` skills for the drawing and applicable layout checks. The instructions below complement them; they do not turn a conceptual diagram into an approved engineering drawing.

## Establish the basis

1. Identify the input, case/run, simulation status, original units, provenance and any previous human changes. Read `docs/设计题目与首期范围.md` and `docs/T-101样图分析与复用边界.md` when T-101 references are involved. The supplied T-101 reference is batch distillation: its internal equipment and topology do not establish the design of the continuous case.
2. Build from explicit equipment, declared ports and directed streams. Preserve stable identifiers, boundary connections and any supplied stream properties. Never infer an equipment tag, nozzle location, internal component, utility, control loop or process connection merely to fill a drawing. Record missing or ambiguous information as pending and identify assumptions and their sources.
3. Record each equipment-to-symbol binding and its source, applicable drawing type, asset version, license/distribution limits, CAD mapping and ports. The built-in graphics are unreviewed references; a matching ID or successful render is not proof of authorization, geometry equivalence or engineering approval. Do not import the old project's controlled blocks without confirming applicable permissions and checking each symbol and its ports against the actual source.
4. Review a drawing-basis projection from the same model. Include equipment, interfaces, streams, provenance, user-supplied utility and control notes, layout constraints and unresolved issues. Keep unstructured notes as notes rather than manufacturing structured engineering facts.

## Validate and render

- Run relevant schema, reference, direction, uniqueness and balance checks; check the actual equipment shapes, endpoints, routes and labels against the supplied data and applicable legend. The presence of a skill or test suite is not a validation result. Record what ran and what remains unchecked.
- Use the actual X6 layout check when available and inspect the rendered diagram. Handle crossings, overlaps, flow direction, label legibility and explicit ports; identify false positives and unsupported title/footer checks. The geometry check does not establish thermodynamic, control or engineering correctness.
- Distinguish layout changes from process changes. Preserve field-level sources and original values on manual changes, request explicit human review of semantic changes, invalidate affected previously reviewed P&ID candidates and save a new version.
- Treat CAD as a separate rendering of the same model. Check symbol geometry, identities, ports, labels and actual exported linework. DXF/ezdxf checks are not an AutoCAD or DWG round trip. Do not claim a test passed without performing it in the named environment.

For implementation details, see `docs/绘图依据与历史运行导入.md`, `docs/P0连续精馏PFD说明.md`, `docs/CAD同步接口草案.md`, `schema/aspen-result.schema.json` and the current code. The optional model assistant can propose only the operations the application validates; its output is untrusted and requires review.
