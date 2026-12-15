(ns aspen-to-pid.ai-edit.audit
  "Join short-lived release receipts to immutable drawing evidence at save time.
   The browser's journal is a reference, never a source of verified receipt data."
  (:require [aspen-to-pid.evidence :as evidence]))

(defonce ^:private receipts (atom {}))

(defn expire! [now]
  (swap! receipts #(into {} (remove (fn [[_ v]] (< (:expires_at v) now))) %)))

(defn expected [before after]
  (into {}
        (for [field ["case" "pid" "symbols" "mapping" "positions" "routes" "pid_routes" "label_offsets" "annotations"]
              :when (not= (get before field) (get after field))]
          [field (evidence/sha256 (get after field))])))

(defn register! [{:keys [receipt snapshot expected_fields rows] :as run}]
  (when (and receipt (seq expected_fields))
    (swap! receipts assoc receipt
           (assoc (select-keys run [:preview_digest :mode :base_version :drawing_id :trace :requests :expires_at :branch_step])
                  :sheet_id (get-in snapshot ["drawing_book" "active_id"])
                  :ops (mapv :op rows) :expected expected_fields))))

(defn- pages [snapshot]
  (if-let [sheets (get-in snapshot ["drawing_book" "sheets"])]
    (map (juxt #(get % "id") #(get % "snapshot")) sheets)
    [[nil snapshot]]))

(defn- referenced [snapshot]
  (for [[sheet page] (pages snapshot) entry (get page "edit_journal")
        :when (= ":edit-actions/apply" (get entry "event"))
        :let [receipt (second (re-find #"^AI ([0-9a-f-]{36}) · " (or (get entry "reason") "")))]
        :when receipt]
    [receipt sheet page]))

(defn approved-branch?
  "Only follow version-bound, released steps from the persisted baseline.
   Page-local geometry and journals remain subject to the regular save checks."
  [id version before after basis]
  (let [prior (set (map first (referenced before)))
        start (evidence/sha256 (basis before))
        goal (evidence/sha256 (basis after))
        steps (for [[rid sheet] (referenced after)
                    :let [r (get @receipts rid)]
                    :when (and (:branch_step r) (not (prior rid)) (= sheet (:sheet_id r))
                               (= id (:drawing_id r)) (= version (:base_version r))
                               (> (:expires_at r) (System/currentTimeMillis)))]
                (:branch_step r))
        links (group-by first steps)]
    (loop [todo [start] seen #{}]
      (if-let [here (peek todo)]
        (cond
          (= goal here) true
          (seen here) (recur (pop todo) seen)
          :else (recur (into (pop todo) (map second (links here))) (conj seen here)))
        false))))

(defn attach [report id parent before snapshot]
  (let [prior (set (map first (referenced before)))
        refs (for [[receipt sheet page] (referenced snapshot)
                   :when (not (prior receipt))
                   :let [r (get @receipts receipt)]
                   :when (and r (= sheet (:sheet_id r)) (= id (:drawing_id r)) (= parent (:base_version r))
                              (> (:expires_at r) (System/currentTimeMillis)))]
               (assoc (dissoc r :expires_at :expected :branch_step) :receipt receipt
                      :fields (into {} (for [[field expected] (:expected r)]
                                         [field (if (= expected (evidence/sha256 (get page field)))
                                                  "matches_preview" "changed_after_preview")]))))]
    (cond-> report (seq refs) (assoc :ai_edit_receipts (vec (distinct refs))))))
