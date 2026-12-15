(ns aspen-to-pid.distillation-knowledge
  "对明确的设备及端口用途做有限的一致性初筛。"
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]))

(def ^:private knowledge-pack
  (json/read-str (slurp (io/resource "knowledge/distillation-rules-v1.json"))))

(def revision (str (get knowledge-pack "id") "/" (get knowledge-pack "version")))

(defn check
  "只比较显式字段；未知相态、其他方案及额外端口保持未知，不推断拓扑。"
  [model]
  (vec
   (mapcat (fn [unit]
             (mapcat (fn [rule]
                       (when (= (get unit "process_role") (get rule "unit_role"))
                         (mapcat (fn [port]
                                   (when (= (get port "process_role") (get rule "port_role"))
                                     (let [entity (str (get unit "id") "/" (get port "id"))
                                           make-issue (fn [suffix] {:severity "blocker" :code (str (get rule "id") suffix)
                                                                    :entity entity :message (get rule "recommendation")})
                                           phase (get port "phase") allowed (get rule "allowed_phases")]
                                       (cond-> []
                                         (not= (get port "direction") (get rule "direction")) (conj (make-issue "_DIRECTION"))
                                         (and allowed phase (not= phase "unknown") (not (some #{phase} allowed))) (conj (make-issue "_PHASE"))))))
                                 (get unit "ports"))))
                     (get knowledge-pack "rules")))
           (get model "units"))))
