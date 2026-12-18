(ns aspen-to-pid.professional-review-test
  (:require [aspen-to-pid.professional-review :as pro]
            [aspen-to-pid.distillation-review :as review]
            [aspen-to-pid.contract :as contract]
            [aspen-to-pid.engineering-library :as lib]
            [aspen-to-pid.evidence :as evidence]
            [clojure.data.json :as json]
            [clojure.walk :as walk]
            [clojure.test :refer [deftest is]]))

(def catalog (mapv #(assoc % :active (assoc % :revision 1 :status "pending")) lib/builtins))
(def model (json/read-str (slurp "fixtures/synthetic/methanol-water-30-99-simulation.json") :key-fn keyword))
(def profile {:tower "column-01" :actor "张" :source "模拟案例" :standards ["STD-11"]
              :professional {:date "2026-12-17" :industry "chemical" :stage "basic" :ratio 2 :tolerance 1 :heat "cascade"}})
(defn- check [analysis id] (first (filter #(= id (:id %)) (:checks analysis))))
(defn- task [analysis id] (first (filter #(= id (:rule %)) (:tasks analysis))))
(defn- run-check [p] (pro/evaluate catalog model nil p "pfd"))
(defn- evidence-record [t]
  (merge (select-keys t [:binding :rule :object])
         {:document "HZ-1" :edition "A" :locator "表5" :reviewer "王" :note "复核" :result "verified"}))

(deftest editions-and-contract
  (is (= 9 (count pro/editions)))
  (doseq [[id [number date]] pro/editions]
    (let [entry (first (filter #(= id (:id %)) catalog))
          item (fn [day] (check (run-check (-> profile (assoc :standards [id]) (assoc-in [:professional :industry] "fine") (assoc-in [:professional :date] day))) id))]
      (is (= date (:effective entry)))
      (is (.startsWith (:source entry) number))
      (is (= "conflict" (:status (item "2000-01-01"))))
      (is (= "manual" (:status (item date))))))
  (is (= "blocker" (:severity (check (run-check (assoc profile :standards ["STD-16"])) "STD-16"))))
  (doseq [p [{:stage "approved"} {:date "2027-02-29"} {:heat "x"} {:ratio 0} {:tolerance 101} {:unknown "yes"} {:records [{}]}]]
    (is (not (pro/valid? p))))
  (let [r (evidence-record (task (run-check profile) "CN-HAZOP"))]
    (is (pro/valid? {:date "2028-02-29" :records [r]}))
    (is (not (pro/valid? {:records [r r]})))
    (is (not (pro/valid-record? (assoc r :extra "deny"))))
    (is (contract/valid-case? (walk/stringify-keys
                               (assoc-in model [:engineering_basis :review] (assoc-in profile [:professional :records] [r])))))))

(deftest ratio-and-topology
  (let [calc (fn [m] (:ratio (pro/evaluate catalog m nil profile "pfd")))]
    (is (= 2.0 (:ratio (calc model))))
    (is (nil? (:ratio (calc (assoc-in model [:streams 3 :mass_flow_kg_h] Double/MIN_VALUE)))))
    (is (nil? (:reboiler (pro/paths (assoc-in model [:units 4 :ports 1 :phase] "liquid") "column-01"))))
    (is (= "reboiler-01" (:reboiler (pro/paths (-> model (assoc-in [:units 4 :ports 1 :phase] "mixed")
                                                    (assoc-in [:units 0 :ports 2 :phase] "mixed")) "column-01"))))
    (is (= "pass" (:state (calc model))))
    (is (= "conflict" (:state (calc (assoc-in model [:streams 5 :mass_flow_kg_h] 10)))))
    (is (= "manual" (:state (calc (assoc-in model [:streams 3 :mass_flow_kg_h] 0)))))
    (doseq [m [(assoc-in model [:streams 5 :mass_flow_kg_h] nil)
               (assoc-in model [:units 2 :ports 1 :phase] "vapor")
               (assoc-in model [:streams 5 :from :unit_id] "feed-pump-01")
               (update model :streams conj (assoc (nth (:streams model) 3) :id "extra"))]]
      (is (nil? (:ratio (calc m)))))
    (is (nil? (:reboiler (pro/paths (assoc-in model [:streams 7 :to :unit_id] "wrong") "column-01"))))
    (is (= "pass" (:status (check (pro/evaluate catalog (json/read-str (slurp "fixtures/project/t101-continuous.json") :key-fn keyword)
                                              nil {} "pfd") "CN-DUTY"))))))

(def pid
  {:items [{:id "t" :kind "instrument" :stream_id "bottoms" :status "proposed" :symbol_code "TIC"}
           {:id "f" :kind "instrument" :stream_id "utility:s" :status "proposed" :symbol_code "FIC"}
           {:id "v" :kind "valve" :stream_id "utility:s" :status "proposed" :function "蒸汽调节阀"}]
   :utilities [{:id "s" :unit_id "reboiler-01" :fluid_code "STM" :direction "supply"}
               {:id "r" :unit_id "reboiler-01" :fluid_code "COND" :direction "return"}]
   :signals [] :interlocks [{:id "trip" :tag "I-01" :source_kind "manual" :cause "测试"
                             :effects [{:kind "valve" :id "v" :action "close"} {:kind "pump" :id "p" :action "stop"}]}]})

(deftest heating-and-piping
  (let [run (fn [pid] (pro/evaluate catalog model pid profile "pid"))
        x (run pid) heat (get-in x [:heat :generate]) after (pro/append-heat pid heat profile "id")]
    (is (= [["t" "f"] ["f" "v"]] heat))
    (is (= "pass" (get-in (run after) [:heat :state])))
    (is (nil? (get-in (run after) [:heat :generate])))
    (is (nil? (get-in (run (assoc-in pid [:utilities 0 :unit_id] "feed-heater-01")) [:heat :generate])))
    (is (nil? (get-in (run (assoc-in pid [:items 2 :status] "rejected")) [:heat :generate])))
    (is (= "conflict" (get-in (run (assoc-in after [:signals 0 :target_id] "v")) [:heat :state])))
    (is (= "conflict" (get-in (pro/evaluate catalog model pid (assoc-in profile [:professional :heat] "other") "pid") [:heat :state])))
    (doseq [id ["CN-PUMP" "CN-DRAIN" "CN-LINE" "CN-VALVE" "CN-CAUSE" "CN-RELIEF" "CN-SIS" "CN-ALARM"]]
      (is (= "missing" (:status (check x id)))))))

(deftest safety-documents-and-stale-objects
  (let [run (fn [model pid profile] (pro/evaluate catalog model pid profile "pid"))
        x (run model pid profile)
        r (assoc (evidence-record (task x "CN-CAUSE")) :detail "p=stop，v=close")
        bound (assoc-in profile [:professional :records] [r])
        state (fn [data p] (:state (task (run model data p) "CN-CAUSE")))]
    (is (not (pro/valid-record? (dissoc r :detail))))
    (is (= "verified" (state pid bound)))
    (is (= "mismatch" (state pid (assoc-in bound [:professional :records 0 :detail] "p=stop"))))
    (is (= "stale" (state (assoc-in pid [:interlocks 0 :cause] "修改原因") bound)))
    (is (= "conflict" (:status (check (run model (assoc pid :interlocks []) bound) "CN-RECORD"))))
    (is (= "blocker" (:severity (check (run model pid (assoc-in profile [:professional :stage] "detail")) "CN-LINE"))))
    (let [m (assoc-in model [:engineering_basis :review] (assoc-in bound [:professional :records 0 :detail] "v=close"))
          report (evidence/build nil (walk/stringify-keys {:drawing_book {:sheets [{:id "B" :kind "pid"
                                      :snapshot {:case m :pid pid :symbols [] :mapping {}}}]}}) nil nil nil catalog)]
      (is (some #(and (= "REVIEW_CN-CAUSE" (:code %)) (= "blocker" (:severity %))) (:issues report)))
      (is (some #(= "CN-CAUSE" (:id %)) (get-in report [:pages 0 :knowledge_usage]))))))
