(ns aspen-to-pid.edit-plan
  "Stable identities and grouping shared by browser and proposal verification.")
(defn item-id [token group kind]
  (str (if (= kind "instrument") "i-" "v-") token "-" group))

(defn groups [rows]
  (mapv (fn [pair] {:id (:key (first pair)) :rows (vec pair)}) (partition-by :key rows)))

(defn complete? [rows]
  (and (seq rows)
       (every? (fn [{:keys [rows]}]
                 (case (:op (first rows))
                   ("valve" "instrument") (and (= 2 (count rows)) (= "bind" (:op (second rows))))
                   "bind" false
                   (= 1 (count rows)))) (groups rows))))

(defn anchor-fields [row]
  (if (:anchor row) {:equipment_anchor (:anchor row)}
      {:pfd_anchor {:distance (:distance row) :offset (or (:offset row) 0)}}))
