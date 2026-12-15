(ns aspen-to-pid.session-cases)

(def cases
  [{:value "t101-continuous" :label "T101 连续精馏（可编辑候选，待确认）"}
   {:value "t101-single-module" :label "T101 Aspen 单模块原始映射"}
   {:value "methanol-water-30-99-simulation" :label "甲醇水 30%至99%（模拟候选）"}
   {:value "continuous-methanol-water-demo" :label "连续精馏：甲醇 / 水（合成演示）"}
   {:value "fine-methanol-water" :label "精细化工：甲醇 / 水"}
   {:value "fine-ethanol-water" :label "精细化工：乙醇 / 水"}
   {:value "petrochemical-benzene-toluene" :label "石化：苯 / 甲苯"}
   {:value "petrochemical-propane-butane" :label "石化：丙烷 / 正丁烷"}])

(defn label [id] (some #(when (= id (:value %)) (:label %)) cases))
