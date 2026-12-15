/* 由 resources/knowledge/distillation-rules-v1.json 生成；请修改源文件。 */
module.exports = {
  "id": "distillation-semantics",
  "version": "1.0.0",
  "description": "显式登记的设备及端口语义一致性检查；不是完整工艺设计，不推断接管、控制或设备内件。",
  "references": [
    {
      "id": "doe-distillation-overview",
      "title": "DOE: Distillation column configuration",
      "url": "https://www.energy.gov/cmei/ito/articles/new-software-will-enable-chemical-manufacturers-optimize-distillation-column",
      "usage": "说明精馏涉及蒸发与冷凝，不能单凭参考流程确定实际方案。"
    },
    {
      "id": "aspen-radfrac-training",
      "title": "AspenTech: Advanced Distillation with Aspen Plus",
      "url": "https://esupport.aspentech.com/UniversityCourse?Id=a3p0B0000004YoFQAU",
      "usage": "说明存在不同精馏配置、真实塔板或填料及不同再沸方案。"
    }
  ],
  "rules": [
    {
      "id": "CONDENSER_VAPOR_IN",
      "unit_role": "overhead-condenser",
      "port_role": "vapor-in",
      "direction": "in",
      "allowed_phases": [
        "vapor",
        "mixed"
      ],
      "recommendation": "核对塔顶冷凝器气相进口的方向及介质；若方案并非气相进口，请修改端口用途并填写依据。"
    },
    {
      "id": "CONDENSER_CONDENSATE_OUT",
      "unit_role": "overhead-condenser",
      "port_role": "condensate-out",
      "direction": "out",
      "allowed_phases": [
        "liquid",
        "mixed"
      ],
      "recommendation": "核对塔顶冷凝器冷凝物出口的方向及相态；部分冷凝方案须按实际工艺配置端口。"
    },
    {
      "id": "COLUMN_REFLUX_IN",
      "unit_role": "distillation-column",
      "port_role": "reflux-in",
      "direction": "in",
      "allowed_phases": [
        "liquid",
        "mixed"
      ],
      "recommendation": "核对精馏塔回流入口的方向与介质，并以工艺资料为准。"
    },
    {
      "id": "REBOILER_BOILUP_OUT",
      "unit_role": "reboiler",
      "port_role": "boilup-out",
      "direction": "out",
      "recommendation": "核对再沸器返回塔的出口方向及连接；返回物可能为气液混合，不自动假定相态。"
    }
  ]
};
