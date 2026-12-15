(ns aspen-to-pid.session-store
  "会话消息、原件及所属图册。图例库独立于会话。"
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(def ^:private rows {:builder-fn rs/as-unqualified-lower-maps})
(defn- query [ds sql & args] (jdbc/execute! ds (into [sql] args) rows))
(defn- one [ds sql & args] (first (apply query ds sql args)))
(defn fail! [code message] (throw (ex-info message {:error/code code})))
(defn now [] (str (java.time.Instant/now)))

(defn require-session [ds id]
  (or (one ds "SELECT * FROM work_sessions WHERE id=?" id) (fail! :not-found "找不到该会话。")))

(defn list-sessions [{:keys [datasource]}]
  (query datasource "SELECT * FROM work_sessions ORDER BY updated_at DESC,id"))

(defn drawings [ds session]
  (query ds "SELECT id,name,kind,head_version,updated_at FROM assets WHERE kind='drawing' AND session_id=? ORDER BY updated_at DESC,id" session))

(defn- files [ds session cutoff]
  (query ds "SELECT f.id,f.message_seq,f.name,f.media_type,f.purpose,f.sha256,length(f.content) AS size
             FROM session_files f JOIN session_messages m ON f.message_seq=m.seq
             WHERE m.session_id=? AND m.seq<=? ORDER BY f.id" session cutoff))

(defn messages [ds session cutoff materials-only?]
  (let [by-seq (group-by :message_seq (files ds session cutoff))
        sql (str "SELECT seq,id,role,kind,text,source,created_at FROM session_messages WHERE session_id=? AND seq<=?"
                 (when materials-only? " AND kind IN ('opening','material','legacy')") " ORDER BY seq")]
    (mapv #(assoc % :files (get by-seq (:seq %) [])) (query ds sql session cutoff))))

(defn read-session [{:keys [datasource]} session]
  (jdbc/with-transaction [tx datasource]
    (let [items (messages tx session Long/MAX_VALUE false)
          legacy? (= "legacy" (:kind (first items)))
          first-model (when legacy? (one tx "SELECT json_extract(snapshot_json,'$.case.title') AS title,json_extract(snapshot_json,'$.case.case_id') AS case_id FROM asset_versions WHERE kind='drawing' AND asset_id=? AND version=1" session))
          sources (when legacy? (query tx "SELECT page_id,source_format FROM input_source_evidence WHERE drawing_id=? AND version=1 ORDER BY page_id" session))]
      (assoc (require-session tx session)
             :messages (if legacy? (update items 0 assoc :legacy_sources sources :legacy_model first-model) items)
             :drawings (drawings tx session)))))

(defn read-file [{:keys [datasource]} session file-id]
  (or (one datasource "SELECT f.* FROM session_files f JOIN session_messages m ON f.message_seq=m.seq WHERE m.session_id=? AND f.id=?" session file-id)
      (fail! :not-found "找不到该会话的附件。")))

(defn version-basis [ds id version]
  (when-let [basis (one ds "SELECT session_id,through_seq FROM session_version_basis WHERE drawing_id=? AND version=?" id version)]
    (assoc basis :materials (messages ds (:session_id basis) (:through_seq basis) true))))

(defn bind-drawing! [tx id title session time]
  (if session
    (require-session tx session)
    (do (query tx "INSERT INTO work_sessions VALUES(?,?,?,?)" id title time time)
        (query tx "INSERT INTO session_messages(id,session_id,role,kind,text,created_at) VALUES('legacy',?,'assistant','legacy',?,?)"
               id "以下为图纸第一版保存的工艺数据。" time)))
  (query tx "UPDATE assets SET session_id=? WHERE kind='drawing' AND id=?" (or session id) id))

(defn- message! [tx session {:keys [id role kind text source files]} time]
  (if-let [old (one tx "SELECT * FROM session_messages WHERE session_id=? AND id=?" session id)]
    (let [saved-files (query tx "SELECT name,media_type,purpose,sha256 FROM session_files WHERE message_seq=? ORDER BY id" (:seq old))]
      (when-not (and (= [role kind text source] ((juxt :role :kind :text :source) old))
                     (= saved-files (mapv #(select-keys % [:name :media_type :purpose :sha256]) files)))
        (fail! :conflict "这个消息编号已保存了不同内容，请重新提交。")))
    (do
      (query tx "INSERT INTO session_messages(id,session_id,role,kind,text,source,created_at) VALUES(?,?,?,?,?,?,?)"
             id session role kind text source time)
      (let [seq-id (:seq (one tx "SELECT seq FROM session_messages WHERE session_id=? AND id=?" session id))]
        (doseq [{:keys [name media_type purpose sha256 bytes]} files]
          (query tx "INSERT INTO session_files(message_seq,name,media_type,purpose,sha256,content) VALUES(?,?,?,?,?,?)"
                 seq-id name media_type purpose sha256 bytes)))
      (query tx "UPDATE work_sessions SET updated_at=? WHERE id=?" time session))))

(defn save-messages! [{:keys [lock datasource]} session title items]
  (locking lock
    (jdbc/with-transaction [tx datasource]
      (let [time (now)]
        (if title
          (do (query tx "INSERT INTO work_sessions VALUES(?,?,?,?) ON CONFLICT(id) DO NOTHING" session title time time)
              (when-let [first-id (:id (one tx "SELECT id FROM session_messages WHERE session_id=? ORDER BY seq LIMIT 1" session))]
                (when-not (= first-id (:id (first items))) (fail! :conflict "该会话已有首次输入。"))))
          (require-session tx session))
        (doseq [item items] (message! tx session item time))))))
