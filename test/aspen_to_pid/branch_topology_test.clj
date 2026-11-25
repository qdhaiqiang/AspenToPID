(ns aspen-to-pid.branch-topology-test
  (:require [aspen-to-pid.branch-topology :as topology]
            [aspen-to-pid.branch-layout :as branch-layout]
            [aspen-to-pid.contract :as contract]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is testing]]))

(defn- model []
  {"schema_version" "0.3.0"
   "units" [{"id" "feed-unit" "ports" [{"id" "out" "direction" "out"}]}
            {"id" "target-unit" "ports" [{"id" "in" "direction" "in"}]}]
   "junctions" [{"id" "j1" "name" "显式分支" "source" {"origin" "unknown" "source_reference" nil}
                 "ports" [{"id" "in" "direction" "in"} {"id" "out-a" "direction" "out"}
                          {"id" "out-b" "direction" "out"}]}]
   "streams" [{"id" "s1" "from" {"unit_id" "feed-unit" "port_id" "out"} "to" {"junction_id" "j1" "port_id" "in"}}
              {"id" "s2" "from" {"junction_id" "j1" "port_id" "out-a"} "to" {"unit_id" "target-unit" "port_id" "in"}}
              {"id" "s3" "from" {"junction_id" "j1" "port_id" "out-b"} "to" nil}]})

(defn- codes [value] (set (map :code (:issues (topology/check value)))))

(deftest explicit-branch-and-merge-references
  (let [split (model) report (topology/check split)
        merge-model {"schema_version" "0.3.0"
                     "units" [{"id" "target" "ports" [{"id" "in" "direction" "in"}]}]
                     "junctions" [{"id" "join" "name" "汇合点" "source" {"origin" "manual" "source_reference" "合成测试"}
                                   "ports" [{"id" "a" "direction" "in"} {"id" "b" "direction" "in"} {"id" "out" "direction" "out"}]}]
                     "streams" [{"id" "a" "from" nil "to" {"junction_id" "join" "port_id" "a"}}
                                {"id" "b" "from" nil "to" {"junction_id" "join" "port_id" "b"}}
                                {"id" "c" "from" {"junction_id" "join" "port_id" "out"} "to" {"unit_id" "target" "port_id" "in"}}]}]
    (is (:valid_topology report))
    (is (false? (:identity_ambiguous report)))
    (is (empty? (:issues report)))
    (is (:valid_topology (topology/check merge-model)))
    (is (= split (model)))
    (is (false? (contract/valid-case? split)))))

(deftest invalid-endpoints-and-occupation-are-rejected
  (let [base (model)]
    (doseq [endpoint [{"junction_id" "missing" "port_id" "in"}
                      {"junction_id" "j1" "port_id" "out-a"}
                      {"junction_id" "j1" "unit_id" "feed-unit" "port_id" "in"}
                      {"port_id" "in"} {} "j1"]]
      (is (contains? (codes (assoc-in base ["streams" 0 "to"] endpoint)) "INVALID_ENDPOINT")))
    (is (contains? (codes (assoc-in base ["streams" 2 "from"] {"junction_id" "j1" "port_id" "out-a"})) "PORT_OCCUPIED"))
    (is (contains? (codes (-> base (assoc-in ["streams" 2 "from"] nil) (assoc-in ["streams" 2 "to"] nil))) "TWO_BOUNDARIES"))
    (is (contains? (codes (assoc-in base ["junctions" 0 "unexpected"] true)) "TOPOLOGY_SHAPE"))
    (is (contains? (codes (assoc-in base ["junctions" 0 "ports" 0 "direction"] "unknown")) "TOPOLOGY_SHAPE"))
    (is (contains? (codes (assoc-in base ["junctions" 0 "source" "origin"] "guessed")) "TOPOLOGY_SHAPE"))))

(deftest identity-collisions-are-reported-by-scope
  (let [base (model)
        collision (update base "junctions" conj (assoc (first (get base "junctions")) "id" "J1"))
        duplicate (update base "junctions" conj (first (get base "junctions")))
        port-collision (update-in base ["junctions" 0 "ports"] conj {"id" "IN" "direction" "in"})
        separate (assoc-in base ["units" 0 "id"] "j1")]
    (is (:valid_topology (topology/check collision)))
    (is (:identity_ambiguous (topology/check collision)))
    (is (false? (:valid_topology (topology/check duplicate))))
    (is (:identity_ambiguous (topology/check port-collision)))
    (is (not (:identity_ambiguous (topology/check separate))))))

(deftest unconnected-junction-is-not-invented-or-claimed-balanced
  (let [unused (update (model) "junctions" conj {"id" "unused" "name" "待连接" "source" {"origin" "unknown" "source_reference" nil}
                                                  "ports" [{"id" "p" "direction" "in"}]})
        checked (topology/check unused)]
    (is (:valid_topology checked))
    (is (= [] (:issues checked)))
    (is (not (contains? checked :balanced)))
    (is (not (contains? checked :engineering_approved)))))

(deftest candidate-schema-is-still-rejected-by-the-current-production-contract
  (let [old (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        upgraded (assoc old "schema_version" "0.3.0" "junctions" [])]
    (is (contract/valid-case? old))
    (is (:valid_topology (topology/check upgraded)))
    (is (false? (contract/valid-case? upgraded)))))

(deftest duplicate-stream-and-same-scope-ports-are-not-silently-overwritten
  (let [base (model)
        duplicate-stream (update base "streams" conj (assoc (first (get base "streams")) "from" nil "to" {"unit_id" "target-unit" "port_id" "in"}))
        duplicate-port (update-in base ["junctions" 0 "ports"] conj {"id" "in" "direction" "in"})]
    (is (false? (:valid_topology (topology/check duplicate-stream))))
    (is (false? (:valid_topology (topology/check duplicate-port))))
    (is (some #(and (= "IDENTITY_COLLISION" (:code %)) (= "error" (:severity %))) (:issues (topology/check duplicate-port))))))

(deftest explicit-candidate-limits-and-unknown-junction-fields
  (let [base (model)]
    (doseq [invalid [(assoc base "junctions" (vec (repeat 101 (first (get base "junctions")))))
                     (assoc-in base ["junctions" 0 "ports"] (vec (repeat 41 {"id" "p" "direction" "in"})))
                     (assoc base "streams" (vec (repeat 301 (first (get base "streams")))))
                     (update-in base ["junctions" 0 "ports" 0] assoc "extra" true)
                     (update-in base ["junctions" 0 "source"] assoc "extra" true)
                     (assoc base "schema_version" "0.2.0")]]
      (is (= #{"TOPOLOGY_SHAPE"} (codes invalid))))))

(deftest legacy-upgrade-preview-preserves-every-other-field
  (let [old (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))]
    (doseq [version ["0.1.0" "0.2.0"]]
      (let [source (assoc old "schema_version" version)
            {:keys [candidate report]} (topology/preview-upgrade source)]
        (is (= "0.3.0" (get candidate "schema_version")))
        (is (= [] (get candidate "junctions")))
        (is (= (dissoc source "schema_version") (dissoc candidate "schema_version" "junctions")))
        (is (= 0 (:added_junctions report)))
        (is (= 0 (:inferred_connections report)))
        (is (= version (:source_version report)))
        (is (false? (contract/valid-case? candidate)))
        (is (= version (get source "schema_version")))))))

(deftest legacy-upgrade-rejects-invalid-or-unsupported-and-reports-ambiguous-ids
  (let [old (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        ambiguous (update-in old ["units" 0 "ports"] conj {"id" "FEED" "direction" "in"})
        result (topology/preview-upgrade ambiguous)]
    (is (contract/valid-case? ambiguous))
    (is (get-in result [:report :identity_ambiguous]))
    (is (some #(= "IDENTITY_COLLISION" (:code %)) (get-in result [:report :issues])))
    (doseq [bad [(assoc old "schema_version" "0.3.0") (assoc old "schema_version" "9.9.9")
                 (assoc old "unexpected" true) (assoc-in old ["streams" 0 "to" "port_id"] "missing")]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"未生成升级候选" (topology/preview-upgrade bad))))))

(defn- full-branch-model []
  (let [old (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        first-stream (first (get old "streams"))
        copied (assoc first-stream "id" "branch-to-column" "name" "显式连接测试" "tag" nil
                      "from" {"junction_id" "j1" "port_id" "out-a"})
        extra (assoc copied "id" "branch-to-boundary" "name" "另一支路测试" "to" nil
                     "from" {"junction_id" "j1" "port_id" "out-b"}
                     "mass_flow_kg_h" nil "mass_fractions" nil)]
    (-> old (assoc "schema_version" "0.3.0" "junctions" (get (model) "junctions"))
        (assoc-in ["streams" 0 "to"] {"junction_id" "j1" "port_id" "in"})
        (update "streams" into [copied extra]))))

(deftest junction-flow-summary-never-invents-or-certifies-values
  (let [base (-> (full-branch-model)
                 (assoc-in ["provenance" "origin"] "manual")
                 (assoc-in ["simulation" "run_status"] "unknown"))
        stream-flow (fn [model id value]
                      (update model "streams" #(mapv (fn [stream]
                                                       (if (= id (get stream "id"))
                                                         (assoc stream "mass_flow_kg_h" value) stream)) %)))
        incomplete (first (topology/junction-flow-summary base))
        complete (-> base (stream-flow "feed" 100) (stream-flow "branch-to-column" 60)
                     (stream-flow "branch-to-boundary" 35))
        report (first (topology/junction-flow-summary complete))
        zero (reduce #(stream-flow %1 %2 0) complete ["feed" "branch-to-column" "branch-to-boundary"])
        no-out (update complete "streams" #(filterv (fn [s] (not (contains? #{"branch-to-column" "branch-to-boundary"} (get s "id")))) %))]
    (is (false? (:complete incomplete)))
    (is (= ["branch-to-boundary"] (:missing_flow_streams incomplete)))
    (is (nil? (:difference_kg_h incomplete)))
    (is (= ["feed"] (:incoming_streams report)))
    (is (= ["branch-to-column" "branch-to-boundary"] (:outgoing_streams report)))
    (is (= [100 95 5] ((juxt :incoming_kg_h :outgoing_kg_h :difference_kg_h) report)))
    (is (not (contains? report :balanced)))
    (is (not (contains? report :engineering_approved)))
    (is (= 0 (:difference_kg_h (first (topology/junction-flow-summary zero)))))
    (is (false? (:complete (first (topology/junction-flow-summary no-out)))))
    (is (thrown? clojure.lang.ExceptionInfo (topology/junction-flow-summary (assoc-in complete ["streams" 0 "mass_flow_kg_h"] -1))))
    (is (nil? (get (last (get base "streams")) "mass_flow_kg_h")))))

(deftest explicit-component-flow-never-assumes-missing-fractions-are-zero
  (let [base (-> (full-branch-model) (assoc-in ["provenance" "origin"] "manual")
                 (assoc-in ["simulation" "run_status"] "unknown"))
        set-values (fn [model id flow fractions]
                     (update model "streams" #(mapv (fn [s] (if (= id (get s "id"))
                                                             (assoc s "mass_flow_kg_h" flow "mass_fractions" fractions) s)) %)))
        half {"methanol" 0.5 "water" 0.5}
        full (-> base (set-values "feed" 100 half) (set-values "branch-to-column" 60 half)
                 (set-values "branch-to-boundary" 35 half))
        rows (:component_summary (first (topology/junction-flow-summary full)))
        methanol (first rows)
        sparse (set-values full "branch-to-boundary" 35 {"methanol" 1.0})
        sparse-rows (:component_summary (first (topology/junction-flow-summary sparse)))
        water (first (filter #(= "water" (:component_id %)) sparse-rows))]
    (is (= ["methanol" "water"] (mapv :component_id rows)))
    (is (:complete methanol))
    (is (= [50.0 47.5 2.5] ((juxt :incoming_kg_h :outgoing_kg_h :difference_kg_h) methanol)))
    (is (false? (:complete water)))
    (is (= ["branch-to-boundary"] (:missing_streams water)))
    (is (nil? (:difference_kg_h water)))
    (is (not (contains? methanol :balanced)))
    (let [zero (set-values full "branch-to-boundary" 35 {"methanol" 1.0 "water" 0.0})
          row (second (:component_summary (first (topology/junction-flow-summary zero))))]
      (is (:complete row))
      (is (= 30.0 (:outgoing_kg_h row))))))

(deftest component-flow-does-not-turn-tiny-products-into-zero
  (let [base (-> (full-branch-model) (assoc-in ["provenance" "origin"] "manual")
                 (assoc-in ["simulation" "run_status"] "unknown"))
        set-values (fn [model id flow fractions]
                     (update model "streams" #(mapv (fn [s] (if (= id (get s "id"))
                                                             (assoc s "mass_flow_kg_h" flow "mass_fractions" fractions) s)) %)))
        complete (-> base (set-values "feed" Double/MIN_VALUE {"methanol" 0.5 "water" 0.5})
                     (set-values "branch-to-column" 0 {"methanol" 0.5 "water" 0.5})
                     (set-values "branch-to-boundary" 0 {"methanol" 0.5 "water" 0.5}))
        summary #(-> % topology/junction-flow-summary first :component_summary)
        row (first (summary complete))
        subnormal (first (summary (set-values complete "feed" Double/MIN_NORMAL {"methanol" 0.5 "water" 0.5})))
        zero-row (first (summary (set-values complete "feed" Double/MIN_VALUE {"methanol" 0.0 "water" 1.0})))
        normal-row (first (summary (set-values complete "feed" Double/MIN_NORMAL {"methanol" 1.0 "water" 0.0})))
        missing-row (second (summary (set-values complete "feed" Double/MIN_VALUE {"methanol" 1.0})))]
    (is (false? (:complete row)))
    (is (= ["feed"] (:precision_limited_streams row)))
    (is (nil? (:incoming_kg_h row)))
    (is (nil? (:difference_kg_h row)))
    (is (false? (:complete subnormal)))
    (is (= ["feed"] (:precision_limited_streams subnormal)))
    (is (:complete zero-row))
    (is (zero? (:incoming_kg_h zero-row)))
    (is (:complete normal-row))
    (is (= Double/MIN_NORMAL (:incoming_kg_h normal-row)))
    (is (= ["feed"] (:missing_streams missing-row)))
    (is (empty? (:precision_limited_streams missing-row)))))

(deftest complete-candidate-reuses-existing-field-and-balance-validation
  (let [base (full-branch-model) result (topology/check-complete-candidate base)]
    (is (:valid_topology result))
    (is (:valid_fields result))
    (is (:candidate_contract_ok result))
    (is (false? (contract/valid-case? base)))
    (is (nil? (get (last (get base "streams")) "mass_flow_kg_h")))
    (doseq [bad [(assoc-in base ["streams" 0 "temperature_k"] -1)
                 (assoc-in base ["streams" 0 "pressure_pa_abs"] -1)
                 (assoc-in base ["streams" 0 "mass_fractions"] {"unknown" 1})
                 (assoc-in base ["streams" 0 "name"] " ")
                 (assoc-in base ["simulation" "run_status"] "converged")
                 (assoc base "unknown_field" 42)
                 (assoc-in base ["streams" 1 "mass_flow_kg_h"] 12345)]]
      (let [checked (topology/check-complete-candidate bad)]
        (is (false? (:candidate_contract_ok checked)))
        (is (false? (:valid_fields checked)))))))

(deftest candidate-internal-virtual-ids-never-overwrite-real-unit-ids
  (let [base (full-branch-model)
        renamed (-> base (assoc-in ["units" 0 "id"] "candidate-junction-1")
                    (update "streams" #(mapv (fn [s] (reduce (fn [s side]
                      (if (= "column-01" (get-in s [side "unit_id"]))
                        (assoc-in s [side "unit_id"] "candidate-junction-1") s)) s ["from" "to"])) %)))]
    (is (:candidate_contract_ok (topology/check-complete-candidate renamed)))))

(deftest complete-candidate-blocks-component-and-junction-case-collisions
  (let [base (full-branch-model)
        component (assoc (first (get base "components")) "id" "METHANOL")
        same-component (update base "components" conj component)
        same-junction (update base "junctions" conj (assoc (first (get base "junctions")) "id" "J1"))]
    (doseq [candidate [same-component same-junction]]
      (let [result (topology/check-complete-candidate candidate)]
        (is (:valid_topology result))
        (is (:valid_fields result))
        (is (:identity_ambiguous result))
        (is (false? (:candidate_contract_ok result)))))))

(deftest upgrade-preview-reports-component-identity-ambiguity
  (let [old (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        ambiguous (update old "components" conj (assoc (first (get old "components")) "id" "METHANOL"))
        result (topology/preview-upgrade ambiguous)]
    (is (contract/valid-case? ambiguous))
    (is (get-in result [:report :identity_ambiguous]))
    (is (some #(= "components" (:scope %)) (get-in result [:report :issues])))))

(deftest candidate-diagnostics-use-junction-projection-without-false-endpoint-errors
  (let [candidate (assoc-in (full-branch-model) ["streams" 0 "temperature_k"] -1)
        result (topology/check-complete-candidate candidate)
        diagnostics (get-in result [:field_diagnostics :items])]
    (is (= ["/streams[id=feed]"] (mapv :path diagnostics)))
    (is (false? (:valid_fields result)))
    (is (false? (:candidate_contract_ok result)))))

(deftest preview-layout-keeps-only-streams-with-unchanged-explicit-endpoints
  (let [base {:case {:streams [{:id "same" :from {:unit_id "a" :port_id "out"} :to nil}
                               {:id "changed" :from nil :to {:unit_id "b" :port_id "in"}}]}
              :routes {"stream:same" [{:x 1 :y 2}] "stream:changed" [{:x 3 :y 4}] "stream:removed" []}
              :label_offsets {"stream:same" {:distance 0.4 :offset 35} "stream:changed" {:distance 0.5 :offset 20}}}
        candidate {:streams [{:id "same" :name "新名称" :from {:unit_id "a" :port_id "out"} :to nil}
                             {:id "changed" :from nil :to {:junction_id "j" :port_id "in"}}
                             {:id "new" :from nil :to {:unit_id "b" :port_id "in"}}]}]
    (is (= {"stream:same" [{:x 1 :y 2}]} (branch-layout/unchanged-stream-layout base candidate :routes)))
    (is (= {"stream:same" {:distance 0.4 :offset 35}} (branch-layout/unchanged-stream-layout base candidate :label_offsets)))
    (is (= {} (branch-layout/unchanged-stream-layout base candidate :missing)))
    (is (= [{:x 3 :y 4}] (get-in base [:routes "stream:changed"])))))
