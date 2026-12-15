(ns edit-benchmark
  "Opt-in comparison using synthetic data only. Never accepts a saved drawing."
  (:require [aspen-to-pid.ai-edit.worker :as worker]
            [clojure.java.shell :as shell]
            [clojure.data.json :as json]
            [clojure.string :as str]))

(defn prepare [suite]
  (let [{:keys [exit out]} (shell/sh "node" "scripts/edit-benchmark-fixture.cjs" suite)]
    (assert (zero? exit))
    (json/read-str out)))

(defn trial [base mode [clauses expected pipe code] index round]
  (let [t (System/currentTimeMillis)
        job (assoc base :marker (atom nil) :mode mode :clauses clauses :answers {} :excluded [])
        meta {:mode mode :case index :round round :expected expected}]
    (try
      (let [h (if (= mode "local") {} (worker/classify! job))
            {:keys [rows questions]} (worker/plan! (merge job h))
            result (if (seq questions) (str "?" (str/join "," (map :field questions))) (str/join "," (map :op rows)))]
        (merge meta (select-keys h [:requests :tokens :hints])
               {:calls (count (:trace h)) :ms (- (System/currentTimeMillis) t) :result result
                :ok (and (= expected result)
                         (if (seq questions) (empty? rows) true)
                         (or (nil? pipe) (= pipe (:stream (last rows))))
                         (or (nil? code) (= code (:code (first rows)))))}))
      (catch Exception e (assoc meta :ok false :error (ex-message e) :ms (- (System/currentTimeMillis) t))))))

(defn benchmark! [dir modes rounds suite]
  (let [[snap geometry cases] (prepare suite)
        base {:snapshot snap :geometry geometry :catalog [{"id" "h" "kind" "heat-exchanger" "name" "卧式换热器" "customer" true}]
              :positions {"unit:product-cooler-01" {"x" 200 "y" 100}}
              :selection {"kind" "unit" "id" "product-cooler-01"}}]
    (mapv (fn [mode]
            (future
              (let [file (str dir "/" mode ".jsonl")]
                (assert (.createNewFile (java.io.File. file)))
                (doseq [round (range 1 (inc rounds)) [i c] (map-indexed vector cases)]
                  (spit file (str (json/write-str (trial base mode c (inc i) round) :escape-unicode false) "\n") :append true)))))
          modes)))
