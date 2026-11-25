(ns aspen-to-pid.t101-overlay-evidence
  "核对映射附件与特定图纸版本声明的来源；不证明工艺适用性。"
  (:require [clojure.string :as str]))

(defn- same-number? [a b]
  (and (number? a) (number? b) (Double/isFinite (double a)) (Double/isFinite (double b)) (== a b)))

(defn matches-version?
  ([model overlay digest] (matches-version? model overlay digest true))
  ([model overlay digest check-values?]
   (let [streams (get model "streams") entries (get overlay "stream_mapping")
         by-id (into {} (map (fn [stream] [(get stream "id") stream]) streams))
         required #{"FEED" "DIST" "BOTTOM"}
         units (get model "units")
         single? (and (= 1 (count units)) (= "T101CONT" (get-in model ["units" 0 "id"]))
                      (= required (set (keys by-id))) (= 3 (count streams)))
         candidate? (and (= "aspen-export" (get-in model ["provenance" "origin"]))
                         (str/includes? (or (get-in model ["provenance" "notes"]) "") "典型连续精馏候选（待确认）")
                         (= 1 (count (filter #(= "T101CONT" (get % "id")) units)))
                         (= (count streams) (count by-id))
                         (every? #(contains? by-id %) required))
         reference (str "sha256:" digest)]
     (boolean
      (and (string? digest) (re-matches #"[a-f0-9]{64}" digest)
           (= "T101-PFD-RUN-OVERLAY-1.0" (get overlay "schema"))
           (or single? candidate?)
           (map? entries) (= 3 (count entries))
           (= #{"FEED" "DIST" "BOTTOM"} (set (map #(get % "aspen_stream") (vals entries))))
           (some (fn [stream]
                   (some (fn [field]
                           (let [source (get-in stream ["field_provenance" field "source_reference"])]
                             (and (string? source) (str/includes? source reference))))
                         ["tag" "name"])) (map by-id ["FEED" "DIST" "BOTTOM"]))
           (every? (fn [[tag entry]]
                     (let [stream (get by-id (get entry "aspen_stream")) values (get entry "values")
                           components (get values "components") fractions (get stream "mass_fractions")]
                       (and (string? tag) (= tag (get stream "tag")) (map? values)
                            (or (not check-values?)
                                (and (same-number? (get stream "mass_flow_kg_h") (get values "mass_flow_kg_h"))
                                     (same-number? (get stream "pressure_pa_abs") (get values "pressure_pa"))
                                     (number? (get values "temperature_c"))
                                     (same-number? (get stream "temperature_k") (+ 273.15 (get values "temperature_c")))
                                     (map? components) (map? fractions) (= (set (keys components)) (set (keys fractions)))
                                     (every? (fn [[id component]] (same-number? (get fractions id) (get component "mass_fraction"))) components))))))
                   entries))))))
