/* 由 resources/knowledge/engineering-v1.json 生成。 */
module.exports = {
  "signals": {
    "DIST-LOOP-01": [
      "feed-flow-control",
      "feed-fic",
      "feed-valve"
    ],
    "DIST-LOOP-02": [
      "reflux-flow-control",
      "reflux-fic",
      "reflux-valve"
    ],
    "DIST-LOOP-03": [
      "drum-level-control",
      "drum-lic",
      "dist-valve"
    ],
    "DIST-LOOP-04": [
      "overhead-pressure-control",
      "overhead-pic",
      "cws-control"
    ],
    "DIST-LOOP-05": [
      "bottom-temperature-control",
      "bottom-tic",
      "steam-control"
    ],
    "DIST-LOOP-06": [
      "bottom-level-control",
      "bottom-lic",
      "bottom-valve"
    ],
    "DIST-LOOP-07": [
      "reboiler-steam-flow-control",
      "steam-fic",
      "steam-control"
    ],
    "DIST-LOOP-08": [
      "bottom-temperature-control",
      "bottom-tic",
      "steam-fic"
    ],
    "DIST-LOOP-09": [
      "preheat-temperature-control",
      "preheat-tic",
      "preheat-control"
    ],
    "DIST-LOOP-10": [
      "distillate-cooling-temperature-control",
      "distillate-cooling-tic",
      "distillate-cooling-control"
    ],
    "DIST-LOOP-11": [
      "bottoms-cooling-temperature-control",
      "bottoms-cooling-tic",
      "bottoms-cooling-control"
    ]
  },
  "trips": [
    [
      "column-pressure-hh",
      "PSHH",
      901,
      "塔顶压力高高",
      "unit",
      "tower",
      [
        0,
        1,
        2
      ]
    ],
    [
      "column-level-ll",
      "LSLL",
      902,
      "塔釜液位低低",
      "unit",
      "tower",
      [
        1
      ]
    ],
    [
      "drum-level-ll",
      "LSLL",
      903,
      "回流罐液位低低",
      "unit",
      "drum",
      [
        3
      ]
    ],
    [
      "cooling-flow-l",
      "FSL",
      904,
      "塔顶冷却水流量低",
      "utility",
      "cooling",
      [
        0,
        1,
        2
      ]
    ],
    [
      "manual-stop",
      "HS",
      905,
      "现场手动急停",
      "manual",
      null,
      [
        0,
        1,
        2,
        3
      ]
    ]
  ]
};
