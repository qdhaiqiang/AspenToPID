(ns aspen-to-pid.distillation-review-test
  (:require [aspen-to-pid.distillation-review :as r]
            [aspen-to-pid.engineering-library :as lib]
            [aspen-to-pid.contract :as contract]
            [aspen-to-pid.evidence :as evidence]
            [aspen-to-pid.pid-contract :as pid]
            [aspen-to-pid.pid :as server]
            [clojure.data.json :as json]
            [clojure.walk :as walk]
            [clojure.test :refer [deftest is]]))

(def catalog (mapv #(assoc % :active (assoc % :revision 1 :status "pending")) lib/builtins))
(def model (json/read-str (slurp "fixtures/synthetic/methanol-water-30-99-simulation.json") :key-fn keyword))
(def water {:tower "column-01" :actor "工程师" :source "试验条件 A" :method "DIST-PC-017"
            :cooling "water" :throttle "yes" :vapor "zero" :standards ["STD-01"]})
(def condensate (assoc water :method "DIST-PC-010" :area "yes" :gravity "yes" :equalize "yes"))
(defn- status [options id] (:status (first (filter #(= id (:id %)) options))))
(defn- profiled [p] (assoc model :schema_version "0.2.0" :engineering_basis {:review p}))

(deftest coverage
  (is (= 125 (count (set (map :id catalog)))))
  (is (= 19 (count (r/options catalog {}))))
  (doseq [[id rule] (map vector r/method-ids r/criteria)]
    (let [p (update-vals rule #(if (set? %) (first %) %))]
      (is (= (if (= id "DIST-PC-005") "manual" "candidate") (status (r/options catalog p) id)))
      (is (= "excluded" (status (r/options catalog (assoc p :vapor (if (= "zero" (:vapor p)) "positive" "zero"))) id)))))
  (is (= "missing" (status (r/options catalog (dissoc water :throttle)) "DIST-PC-017")))
  (is (= "excluded" (status (r/options catalog (assoc water :cooling "air")) "DIST-PC-017")))
  (is (= "candidate" (status (r/options catalog (assoc water :cooling "air")) "DIST-PC-018")))
  (is (= "disabled" (status (r/options (map #(if (= "DIST-PC-017" (:id %)) (assoc-in % [:active :status] "rejected") %) catalog) water) "DIST-PC-017"))))

(deftest contract-and-generation
  (is (contract/valid-case? (walk/stringify-keys (profiled water))))
  (doseq [invalid [(dissoc water :source) (assoc water :actor " " ) (assoc water :vapor true)
                   (assoc water :method "bogus") (assoc water :other "yes") (assoc water :standards ["STD-01" "STD-01"])]]
    (is (not (contract/valid-case? (walk/stringify-keys (profiled invalid))))))
  (let [m (profiled condensate) plan (r/plan m nil condensate)
        out (r/generate nil plan condensate "abc" 1)]
    (is (= ["overhead" "condensate"] (mapv :stream_id (:items out))))
    (is (pid/valid-pid? (walk/stringify-keys m) (walk/stringify-keys out)))
    (is (= "pass" (status (:checks (r/evaluate catalog m out "pfd")) "ENG-PC")))
    (is (= "missing" (status (:checks (r/evaluate catalog m out "pid")) "ISO-LOOP")))
    (is (:existing (r/plan m out condensate)))
    (is (= out (r/generate out (r/plan m out condensate) condensate "new" 2)))
    (is (:manual (r/plan (assoc-in m [:units 1 :ports 1 :phase] nil) nil condensate)))
    (is (:manual (r/plan m nil water)))
    (is (:manual (r/plan m nil (assoc water :method "DIST-PC-018"))))
    (is (= "conflict" (status (:checks (r/evaluate catalog m (assoc-in out [:items 1 :stream_id] "feed") "pid")) "ENG-PC")))))

(deftest version-gate
  (let [m (assoc-in (profiled water) [:units 0 :tag] nil)
        page (fn [id kind model] {:id id :kind kind :snapshot {:case model :symbols [] :mapping {}}})
        report (evidence/build nil (walk/stringify-keys {:drawing_book {:sheets [(page "A" "pfd" m)
                                                                               (page "B" "pid" (profiled condensate))]}}) nil nil nil catalog)
        blockers (set (map :code (filter #(= "blocker" (:severity %)) (:issues report))))]
    (is (blockers "REVIEW_METHOD_MISMATCH"))
    (is (blockers "REVIEW_ISO-EQ"))
    (is (blockers "REVIEW_ISO-LOOP"))
    (is (= "blocked" (:gate report)))
    (is (= 19 (count (get-in report [:pages 0 :engineering_review :choices]))))
    (is (some #(= "DIST-PC-017" (:id %)) (get-in report [:pages 0 :knowledge_usage])))))

(deftest pressure-selection-controls-server-proposals
  (let [version {:version 2 :snapshot {"case" (walk/stringify-keys (profiled condensate))}}
        generated (server/reviewed-proposals version catalog)]
    (is (= ["overhead" "condensate"] (mapv #(get % "stream_id") (get generated "items"))))
    (is (pid/valid-pid? (get-in version [:snapshot "case"]) generated))
    (is (thrown? clojure.lang.ExceptionInfo
                 (server/reviewed-proposals (assoc-in version [:snapshot "case"] (walk/stringify-keys (profiled water))) catalog)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (server/reviewed-proposals version (remove #(= "DIST-PC-010" (:id %)) catalog)))))
  (let [m (assoc-in (profiled (assoc water :method "DIST-PC-001" :vapor "positive" :gas "direct"))
                    [:streams 1 :to] nil)
        p (get-in m [:engineering_basis :review])]
    (is (:ready (r/preview-drawing catalog m nil p)))
    (is (not (:ready (r/preview-drawing catalog (assoc-in m [:units 0 :ports 3 :phase] "liquid") nil p)))))
  (is (r/inconsistency (assoc water :vent "yes")))
  (is (r/inconsistency (assoc water :condenser "none"))))

(deftest preserves-previous-signal
  (let [p {:items [{:id "overhead-pic" :stream_id "overhead" :kind "instrument" :symbol_code "PIC" :status "proposed"}
                   {:id "cws-control" :stream_id "utility:candidate-cws" :kind "valve" :function "冷却水调节阀" :status "proposed"}]
           :utilities [{:id "candidate-cws" :unit_id "condenser-01" :fluid_code "CWS" :direction "supply"}]
           :signals [{:id "overhead-pressure-control" :source_id "overhead-pic" :target_id "cws-control" :state "draft" :basis "原始"}]}
        plan (r/preview-drawing catalog model p condensate)
        out (r/generate p plan condensate "xyz" 3)]
    (is (:ready plan))
    (is (:withdraw plan))
    (is (= ["withdrawn" "draft"] (mapv :state (:signals out))))
    (is (= "原始" (get-in out [:signals 0 :basis])))
    (is (not (:ready (r/preview-drawing catalog model (assoc-in p [:items 0 :status] "confirmed") condensate))))
    (is (not (:ready (r/preview-drawing catalog model (assoc-in p [:signals 0 :details] {:basis "手工"}) condensate))))
    (is (= "conflict" (status (:checks (r/evaluate catalog (profiled (assoc water :cooling "air" :method "DIST-PC-018")) p "pfd")) "ENG-PC")))
    (is (= "pass" (status (:checks (r/evaluate catalog (profiled water) p "pid")) "ENG-PC")))
    (is (= "conflict" (status (:checks (r/evaluate catalog (assoc-in (profiled water) [:engineering_basis :utilities] "仅用空冷") p "pid")) "ENG-PC")))))
